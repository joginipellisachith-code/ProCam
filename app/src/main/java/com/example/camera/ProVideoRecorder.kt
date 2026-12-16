package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Hardware-accelerated 10-bit HEVC (H.265 Main10) Pro Video Recorder built directly on
 * MediaCodec + MediaMuxer + AudioRecord for explicit 120 Mbps bitrate, 4K UHD (3840x2160)
 * and Open-Gate 4:3 (4096x3072) support, and clean MediaStore DCIM output.
 */
class ProVideoRecorder(
    private val context: Context
) {
    companion object {
        private const val TAG = "OptixProVideoRecorder"
        const val TARGET_BITRATE_BPS = 120_000_000 // 120 Mbps
        private const val AUDIO_SAMPLE_RATE = 48_000
        private const val AUDIO_BITRATE_320K_BPS = 320_000
        private const val AUDIO_BITRATE_FALLBACK_BPS = 256_000
        private const val AUDIO_CHANNEL_COUNT = 2
        private const val AUDIO_BITS_PER_SAMPLE = 16
        private const val DRAIN_TIMEOUT_US = 10_000L

        data class HevcEncoderCapabilities(
            val encoderName: String?,
            val supportsHevc: Boolean,
            val supportsMain10: Boolean,
            val maxBitrateBps: Int,
            val supports4kUhd: Boolean,
            val supports4k60: Boolean,
            val supportsOpenGate4096x3072: Boolean
        )

        /**
         * Builds a standards-compliant 44-byte RIFF/WAVE Linear PCM header (little-endian).
         */
        fun buildWavHeader(
            pcmDataSize: Long,
            sampleRate: Int = AUDIO_SAMPLE_RATE,
            channels: Int = AUDIO_CHANNEL_COUNT,
            bitsPerSample: Int = AUDIO_BITS_PER_SAMPLE
        ): ByteArray {
            val safeDataSize = pcmDataSize.coerceIn(0L, 0xFFFFFFFFL - 36L)
            val riffChunkSize = (36L + safeDataSize).toInt()
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            val blockAlign = (channels * (bitsPerSample / 8)).toShort()

            return ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put('R'.code.toByte())
                put('I'.code.toByte())
                put('F'.code.toByte())
                put('F'.code.toByte())
                putInt(riffChunkSize)
                put('W'.code.toByte())
                put('A'.code.toByte())
                put('V'.code.toByte())
                put('E'.code.toByte())
                put('f'.code.toByte())
                put('m'.code.toByte())
                put('t'.code.toByte())
                put(' '.code.toByte())
                putInt(16) // PCM fmt subchunk size
                putShort(1) // AudioFormat = 1 (uncompressed Linear PCM)
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign)
                putShort(bitsPerSample.toShort())
                put('d'.code.toByte())
                put('a'.code.toByte())
                put('t'.code.toByte())
                put('a'.code.toByte())
                putInt(safeDataSize.toInt())
            }.array()
        }

        fun probeHevcCapabilities(): HevcEncoderCapabilities {
            val codecList = MediaCodecList(MediaCodecList.REGULAR_CODECS)
            var bestName: String? = null
            var supportsHevc = false
            var supportsMain10 = false
            var maxBitrate = 50_000_000
            var supports4k = false
            var supports4k60 = false
            var supportsOpenGate = false

            for (info in codecList.codecInfos) {
                if (!info.isEncoder) continue
                if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }) {
                    continue
                }
                val isHardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    !info.name.startsWith("OMX.google.", ignoreCase = true) &&
                        !info.name.startsWith("c2.android.", ignoreCase = true)
                }

                val caps = try {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                } catch (_: Exception) {
                    continue
                }

                val hasMain10 = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                }
                val vCaps = caps.videoCapabilities
                val bitrateUpper = vCaps?.bitrateRange?.upper ?: 50_000_000
                val can4k = vCaps?.isSizeSupported(3840, 2160) == true
                val can4k60 = vCaps?.areSizeAndRateSupported(3840, 2160, 60.0) == true
                val canOpenGate = vCaps?.isSizeSupported(4096, 3072) == true

                val isBetter = bestName == null ||
                    (isHardware && !supportsMain10 && hasMain10) ||
                    (isHardware && bitrateUpper > maxBitrate)

                if (isBetter) {
                    bestName = info.name
                    supportsHevc = true
                    supportsMain10 = hasMain10
                    maxBitrate = bitrateUpper
                    supports4k = can4k
                    supports4k60 = can4k60
                    supportsOpenGate = canOpenGate
                }
            }

            return HevcEncoderCapabilities(
                encoderName = bestName,
                supportsHevc = supportsHevc,
                supportsMain10 = supportsMain10,
                maxBitrateBps = maxBitrate,
                supports4kUhd = supports4k,
                supports4k60 = supports4k60,
                supportsOpenGate4096x3072 = supportsOpenGate
            )
        }

        /**
         * Returns the minimum ITU-T H.265 Main-Tier level covering [pixelCount] and [fps]:
         *  - Open-Gate 4096x3072 (12.58M pixels > Level 5.1's 8.91M cap) -> Level 6.0
         *  - 4K UHD @ 60fps -> Level 5.2
         *  - 4K UHD @ 30fps -> Level 5.1
         */
        fun selectRequiredHevcLevel(pixelCount: Long, fps: Int): Int {
            return when {
                pixelCount > 8_912_896L -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel6
                fps >= 60 && pixelCount >= 8_000_000L -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52
                else -> MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
            }
        }
    }

    data class ActiveSessionInfo(
        val inputSurface: Surface,
        val encodedSize: Size,
        val actualFps: Int,
        val is10BitMain10: Boolean,
        val bitrateMbps: Int,
        val codecLabel: String,
        val displayName: String,
        val audioLabel: String
    )

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var mediaMuxer: MediaMuxer? = null
    private var outputPfd: ParcelFileDescriptor? = null
    private var outputUri: Uri? = null
    private var outputFallbackFile: File? = null
    private var wavPfd: ParcelFileDescriptor? = null
    private var wavUri: Uri? = null
    private var wavFos: FileOutputStream? = null
    private var wavChannel: FileChannel? = null
    @Volatile private var wavPcmBytesWritten: Long = 0L
    private var currentAudioBitrateKbps: Int = 320
    private var currentDisplayName: String = ""
    private var currentCodecLabel: String = ""
    private var currentSize: Size = Size(3840, 2160)
    private var currentBitrateMbps: Int = 120
    private var currentFps: Int = 30

    private var videoInputSurface: Surface? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var audioEnabled = false
    private val audioTrackAbandoned = AtomicBoolean(false)
    private val videoFramesMuxed = AtomicInteger(0)
    private val muxerLock = ReentrantLock()
    private val muxerReadyCondition = muxerLock.newCondition()
    @Volatile private var muxerStarted = false
    private val isRecording = AtomicBoolean(false)
    private var videoDrainThread: Thread? = null
    private var audioCaptureThread: Thread? = null
    private var audioDrainThread: Thread? = null

    /**
     * Prepares the 10-bit HEVC MediaCodec encoder, optional AAC audio pipeline, and MediaStore MP4
     * destination, returning the Surface to bind to Camera2 CameraCaptureSession.
     */
    @SuppressLint("MissingPermission")
    fun prepare(
        requestedSize: Size,
        targetFps: Int,
        orientationDegrees: Int,
        flatLogEnabled: Boolean,
        enableAudio: Boolean,
        audioFormat: VideoAudioFormat,
        use10BitHlgMetadata: Boolean
    ): ActiveSessionInfo {
        releaseInternal()

        val hevcCaps = probeHevcCapabilities()
        var mimeType = if (hevcCaps.supportsHevc) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }

        val configured = try {
            createConfiguredVideoEncoder(
                mimeType = mimeType,
                hevcCaps = hevcCaps,
                requestedSize = requestedSize,
                targetFps = targetFps,
                use10BitHlgMetadata = use10BitHlgMetadata
            )
        } catch (hevcError: Exception) {
            if (mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                Log.w(TAG, "HEVC encoder failed (${hevcError.message}); falling back to H.264 AVC")
                mimeType = MediaFormat.MIMETYPE_VIDEO_AVC
                createConfiguredVideoEncoder(
                    mimeType = mimeType,
                    hevcCaps = hevcCaps,
                    requestedSize = requestedSize,
                    targetFps = targetFps,
                    use10BitHlgMetadata = false
                )
            } else {
                throw hevcError
            }
        }

        videoEncoder = configured.codec
        currentSize = configured.size
        currentFps = configured.fps
        currentBitrateMbps = (configured.bitrateBps / 1_000_000).coerceAtLeast(1)
        val profileTag = when {
            mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC && configured.isMain10 -> "HEVC 10-BIT"
            mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC 8-BIT"
            else -> "H.264"
        }
        currentCodecLabel = "$profileTag • ${currentFps}P • ${currentBitrateMbps}M"

        val surface = configured.codec.createInputSurface()
        videoInputSurface = surface

        // Prepare MediaStore MP4 output (and paired 48kHz uncompressed WAV if PCM_WAV selected)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val tag = when {
            flatLogEnabled -> "LOG"
            use10BitHlgMetadata && configured.isMain10 -> "HLG10"
            else -> "HQ_HDR"
        }
        val resTag = if (configured.size.width >= 4096) {
            "OG43_${currentFps}P"
        } else {
            "${configured.size.height}P${currentFps}"
        }
        val baseName = "OPTIX_${resTag}_${tag}_${timestamp}"
        val displayName = "$baseName.mp4"
        currentDisplayName = displayName

        val muxer = createMediaStoreMuxer(displayName, orientationDegrees)
        mediaMuxer = muxer

        audioEnabled = false
        if (enableAudio) {
            setupAudioPipeline(audioFormat = audioFormat, wavDisplayName = "$baseName.wav")
        }

        val audioLabel = when {
            !audioEnabled -> "MUTE"
            audioFormat == VideoAudioFormat.PCM_WAV && wavChannel != null -> "PCM WAV 48kHz"
            else -> "AAC ${currentAudioBitrateKbps}k 48kHz"
        }

        return ActiveSessionInfo(
            inputSurface = surface,
            encodedSize = configured.size,
            actualFps = configured.fps,
            is10BitMain10 = configured.isMain10,
            bitrateMbps = currentBitrateMbps,
            codecLabel = currentCodecLabel,
            displayName = displayName,
            audioLabel = audioLabel
        )
    }

    fun start() {
        val vEncoder = videoEncoder ?: return
        if (isRecording.getAndSet(true)) return

        videoTrackIndex = -1
        audioTrackIndex = -1
        muxerStarted = false
        audioTrackAbandoned.set(false)
        videoFramesMuxed.set(0)

        vEncoder.start()
        if (audioEnabled) {
            try {
                audioEncoder?.start()
                audioRecord?.startRecording()
            } catch (e: Exception) {
                Log.w(TAG, "Audio pipeline start failed, continuing video-only", e)
                audioEnabled = false
                audioTrackAbandoned.set(true)
                try {
                    audioEncoder?.stop()
                } catch (_: Exception) {
                }
                try {
                    audioEncoder?.release()
                } catch (_: Exception) {
                }
                audioEncoder = null
                try {
                    audioRecord?.release()
                } catch (_: Exception) {
                }
                audioRecord = null
                closeWavHandles()
                val staleWav = wavUri
                wavUri = null
                if (staleWav != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    try {
                        context.contentResolver.delete(staleWav, null, null)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        videoDrainThread = Thread({ drainVideoLoop() }, "OptixVideoDrain").apply { start() }
        if (audioEnabled) {
            audioCaptureThread = Thread({ captureAudioLoop() }, "OptixAudioCap").apply { start() }
            audioDrainThread = Thread({ drainAudioLoop() }, "OptixAudioDrain").apply { start() }
        }
    }

    fun stopAndFinalize(): CapturedMediaItem? {
        if (!isRecording.getAndSet(false)) {
            releaseInternal()
            return null
        }

        // Stop AudioRecord first so blocking read() in captureAudioLoop exits immediately
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            videoEncoder?.signalEndOfInputStream()
        } catch (e: Exception) {
            Log.w(TAG, "Error signaling video EOS", e)
        }
        muxerLock.withLock {
            muxerReadyCondition.signalAll()
        }

        try {
            audioCaptureThread?.join(1500)
        } catch (_: InterruptedException) {
        }
        try {
            audioDrainThread?.join(1500)
        } catch (_: InterruptedException) {
        }
        try {
            videoDrainThread?.join(3000)
        } catch (_: InterruptedException) {
        }

        val finalizedUri = outputUri
        val fallbackFile = outputFallbackFile
        val pendingWavUri = wavUri
        val hadMuxedFrames = muxerStarted && videoFramesMuxed.get() > 0
        val wavSaved = finalizeWavOutput(hadAudioData = hadMuxedFrames && wavPcmBytesWritten > 0L)
        val name = currentDisplayName
        val audioBadge = when {
            !audioEnabled -> ""
            wavSaved -> " + PCM WAV 48kHz"
            else -> " • AAC ${currentAudioBitrateKbps}k"
        }
        val summary = "${currentSize.width}×${currentSize.height} $currentCodecLabel$audioBadge"

        releaseInternal()

        if (pendingWavUri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (wavSaved && hadMuxedFrames) {
                val wavValues = ContentValues().apply {
                    put(MediaStore.Audio.Media.IS_PENDING, 0)
                }
                try {
                    context.contentResolver.update(pendingWavUri, wavValues, null, null)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to clear IS_PENDING on WAV", e)
                }
            } else {
                try {
                    context.contentResolver.delete(pendingWavUri, null, null)
                } catch (_: Exception) {
                }
            }
        }

        if (finalizedUri != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (hadMuxedFrames) {
                    val values = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    try {
                        context.contentResolver.update(finalizedUri, values, null, null)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to clear IS_PENDING on video", e)
                    }
                } else {
                    try {
                        context.contentResolver.delete(finalizedUri, null, null)
                    } catch (_: Exception) {
                    }
                    return null
                }
            }
            return CapturedMediaItem(
                uri = finalizedUri,
                displayName = name,
                mimeType = "video/mp4",
                summary = summary
            )
        } else if (fallbackFile != null && fallbackFile.exists() && hadMuxedFrames) {
            return CapturedMediaItem(
                uri = Uri.fromFile(fallbackFile),
                displayName = name,
                mimeType = "video/mp4",
                summary = summary
            )
        }
        return null
    }

    fun abortAndRelease() {
        isRecording.set(false)
        val uriToDelete = outputUri
        val wavUriToDelete = wavUri
        releaseInternal()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (uriToDelete != null) {
                try {
                    context.contentResolver.delete(uriToDelete, null, null)
                } catch (_: Exception) {
                }
            }
            if (wavUriToDelete != null) {
                try {
                    context.contentResolver.delete(wavUriToDelete, null, null)
                } catch (_: Exception) {
                }
            }
        }
    }

    private data class ConfiguredEncoder(
        val codec: MediaCodec,
        val size: Size,
        val fps: Int,
        val isMain10: Boolean,
        val bitrateBps: Int
    )

    private fun createConfiguredVideoEncoder(
        mimeType: String,
        hevcCaps: HevcEncoderCapabilities,
        requestedSize: Size,
        targetFps: Int,
        use10BitHlgMetadata: Boolean
    ): ConfiguredEncoder {
        // Build ordered fallback candidates preserving requested aspect (Open-Gate 4:3 vs 4K 16:9)
        val isOpenGateRequest = requestedSize.width >= 3000 &&
            (requestedSize.width.toFloat() / requestedSize.height.toFloat().coerceAtLeast(1f)) < 1.5f
        val candidateSizes = buildList {
            add(requestedSize)
            if (isOpenGateRequest) {
                if (requestedSize.width != 3264 || requestedSize.height != 2448) add(Size(3264, 2448))
                if (requestedSize.width != 2560 || requestedSize.height != 1920) add(Size(2560, 1920))
            }
            if (requestedSize.width != 3840 || requestedSize.height != 2160) {
                add(Size(3840, 2160))
            }
            add(Size(1920, 1080))
            add(Size(1280, 720))
        }.distinct()

        val candidateFps = if (targetFps >= 60) listOf(60, 30) else listOf(30)

        val tryMain10Options = if (mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC && hevcCaps.supportsMain10) {
            listOf(true, false)
        } else {
            listOf(false)
        }

        var lastError: Exception? = null
        for (size in candidateSizes) {
            for (fps in candidateFps) {
                for (want10Bit in tryMain10Options) {
                    val codec = try {
                        if (mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC && hevcCaps.encoderName != null) {
                            MediaCodec.createByCodecName(hevcCaps.encoderName)
                        } else {
                            MediaCodec.createEncoderByType(mimeType)
                        }
                    } catch (e: Exception) {
                        lastError = e
                        continue
                    }

                    try {
                        val codecCaps = codec.codecInfo.getCapabilitiesForType(mimeType)
                        val vCaps = codecCaps.videoCapabilities
                        val supportedAtRate = if (vCaps != null) {
                            if (fps > 30) {
                                vCaps.areSizeAndRateSupported(size.width, size.height, fps.toDouble())
                            } else {
                                vCaps.isSizeSupported(size.width, size.height)
                            }
                        } else {
                            true
                        }
                        if (!supportedAtRate) {
                            codec.release()
                            continue
                        }

                        val upperBitrate = vCaps?.bitrateRange?.upper ?: TARGET_BITRATE_BPS
                        val targetBitrate = minOf(TARGET_BITRATE_BPS, upperBitrate)
                            .coerceAtLeast(8_000_000)

                        val format = MediaFormat.createVideoFormat(mimeType, size.width, size.height).apply {
                            setInteger(
                                MediaFormat.KEY_COLOR_FORMAT,
                                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                            )
                            setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                            setInteger(MediaFormat.KEY_PRIORITY, 0)

                            if (mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                                val chosenProfile = if (want10Bit) {
                                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                                } else {
                                    MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
                                }
                                setInteger(MediaFormat.KEY_PROFILE, chosenProfile)

                                // Only set KEY_LEVEL when the encoder explicitly advertises a level
                                // covering the pixel count (4096x3072 = 12.58M > Level 5.1's 8.9M cap -> Level 6.0!).
                                // Otherwise omit KEY_LEVEL so Snapdragon C2 auto-selects cleanly.
                                val pixelCount = size.width.toLong() * size.height.toLong()
                                val minRequiredLevel = selectRequiredHevcLevel(pixelCount, fps)
                                val matchedLevel = codecCaps.profileLevels
                                    .filter { it.profile == chosenProfile && it.level >= minRequiredLevel }
                                    .minByOrNull { it.level }
                                    ?.level
                                if (matchedLevel != null) {
                                    setInteger(MediaFormat.KEY_LEVEL, matchedLevel)
                                }

                                if (want10Bit && use10BitHlgMetadata) {
                                    setInteger(
                                        MediaFormat.KEY_COLOR_STANDARD,
                                        MediaFormat.COLOR_STANDARD_BT2020
                                    )
                                    setInteger(
                                        MediaFormat.KEY_COLOR_TRANSFER,
                                        MediaFormat.COLOR_TRANSFER_HLG
                                    )
                                } else {
                                    setInteger(
                                        MediaFormat.KEY_COLOR_STANDARD,
                                        MediaFormat.COLOR_STANDARD_BT709
                                    )
                                    setInteger(
                                        MediaFormat.KEY_COLOR_TRANSFER,
                                        MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                                    )
                                }
                                setInteger(
                                    MediaFormat.KEY_COLOR_RANGE,
                                    MediaFormat.COLOR_RANGE_LIMITED
                                )
                            }
                        }

                        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        Log.i(
                            TAG,
                            "Configured $mimeType ${size.width}x${size.height}@${fps}fps main10=$want10Bit bitrate=${targetBitrate / 1_000_000}Mbps"
                        )
                        return ConfiguredEncoder(
                            codec = codec,
                            size = size,
                            fps = fps,
                            isMain10 = want10Bit,
                            bitrateBps = targetBitrate
                        )
                    } catch (e: Exception) {
                        lastError = e
                        Log.w(TAG, "Encoder config rejected (${size.width}x${size.height}@${fps}fps, 10bit=$want10Bit): ${e.message}")
                        try {
                            codec.release()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        throw IllegalStateException("No compatible HEVC/AVC encoder available on device", lastError)
    }

    private fun createMediaStoreMuxer(displayName: String, orientationDegrees: Int): MediaMuxer {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/OptixRaw")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = context.contentResolver.insert(collection, values)
                ?: throw IllegalStateException("Unable to create MediaStore video entry")
            val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("Unable to open MediaStore video file descriptor")
            outputUri = uri
            outputPfd = pfd
            return MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                setOrientationHint(orientationDegrees)
            }
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
            val file = File(dir, displayName)
            outputFallbackFile = file
            return MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                setOrientationHint(orientationDegrees)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioPipeline(
        audioFormat: VideoAudioFormat,
        wavDisplayName: String
    ) {
        try {
            val channelConfig = AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return

            val recordBufSize = maxOf(minBuf * 4, 16_384)
            val record = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_SAMPLE_RATE,
                channelConfig,
                AudioFormat.ENCODING_PCM_16BIT,
                recordBufSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                return
            }

            // Configure 320 kbps 48kHz stereo AAC-LC for MP4 playback (fallback 256k only if rejected)
            val (codec, actualBitrateBps) = createConfiguredAacEncoder(recordBufSize)
            if (codec == null) {
                record.release()
                return
            }

            if (audioFormat == VideoAudioFormat.PCM_WAV) {
                setupMediaStoreWavOutput(wavDisplayName)
            }

            audioRecord = record
            audioEncoder = codec
            currentAudioBitrateKbps = actualBitrateBps / 1000
            audioEnabled = true
        } catch (e: Exception) {
            Log.w(TAG, "Audio setup unavailable, recording video-only: ${e.message}")
            audioEnabled = false
        }
    }

    private fun createConfiguredAacEncoder(maxInputSize: Int): Pair<MediaCodec?, Int> {
        for (bitrate in listOf(AUDIO_BITRATE_320K_BPS, AUDIO_BITRATE_FALLBACK_BPS)) {
            val codec = try {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            } catch (_: Exception) {
                return null to 0
            }
            try {
                val aFormat = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC,
                    AUDIO_SAMPLE_RATE,
                    AUDIO_CHANNEL_COUNT
                ).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInputSize)
                }
                codec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(TAG, "Configured 48kHz stereo AAC-LC @ ${bitrate / 1000} kbps")
                return codec to bitrate
            } catch (e: Exception) {
                Log.w(TAG, "AAC ${bitrate / 1000}k rejected: ${e.message}")
                try {
                    codec.release()
                } catch (_: Exception) {
                }
            }
        }
        return null to 0
    }

    private fun setupMediaStoreWavOutput(displayName: String) {
        wavPcmBytesWritten = 0L
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val primaryDir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    "${Environment.DIRECTORY_RECORDINGS}/OptixRaw"
                } else {
                    "${Environment.DIRECTORY_MUSIC}/OptixRaw"
                }
                // Try canonical Android WAV MIME ("audio/x-wav") first, with OEM-safe fallbacks
                val candidates = listOf(
                    primaryDir to "audio/x-wav",
                    "${Environment.DIRECTORY_MUSIC}/OptixRaw" to "audio/x-wav",
                    "${Environment.DIRECTORY_MUSIC}/OptixRaw" to "audio/wav"
                )
                var insertedUri: Uri? = null
                for ((dir, mime) in candidates) {
                    try {
                        val values = ContentValues().apply {
                            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                            put(MediaStore.Audio.Media.MIME_TYPE, mime)
                            put(MediaStore.Audio.Media.RELATIVE_PATH, dir)
                            put(MediaStore.Audio.Media.IS_PENDING, 1)
                        }
                        insertedUri = context.contentResolver.insert(collection, values)
                        if (insertedUri != null) break
                    } catch (e: Exception) {
                        Log.w(TAG, "WAV MediaStore insert rejected ($dir, $mime): ${e.message}")
                    }
                }
                val uri = insertedUri ?: return
                val pfd = context.contentResolver.openFileDescriptor(uri, "rw") ?: run {
                    context.contentResolver.delete(uri, null, null)
                    return
                }
                val fos = FileOutputStream(pfd.fileDescriptor)
                val channel = fos.channel
                channel.write(ByteBuffer.wrap(buildWavHeader(0L)))
                wavUri = uri
                wavPfd = pfd
                wavFos = fos
                wavChannel = channel
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
                val file = File(dir, displayName)
                val fos = FileOutputStream(file)
                val channel = fos.channel
                channel.write(ByteBuffer.wrap(buildWavHeader(0L)))
                wavFos = fos
                wavChannel = channel
            }
            Log.i(TAG, "Prepared 48kHz 16-bit Stereo PCM WAV output: $displayName")
        } catch (e: Exception) {
            Log.w(TAG, "Unable to open WAV output stream, continuing with 320k AAC: ${e.message}")
            closeWavHandles()
        }
    }

    private fun finalizeWavOutput(hadAudioData: Boolean): Boolean {
        val channel = wavChannel ?: return false
        var finalized = false
        try {
            if (hadAudioData) {
                channel.position(0L)
                channel.write(ByteBuffer.wrap(buildWavHeader(wavPcmBytesWritten)))
                channel.force(true)
                finalized = true
                Log.i(TAG, "Finalized uncompressed PCM WAV (${wavPcmBytesWritten} bytes @ 48kHz 16-bit stereo)")
            }
        } catch (e: Exception) {
            Log.w(TAG, "WAV header finalization warning: ${e.message}")
        } finally {
            closeWavHandles()
        }
        return finalized
    }

    private fun closeWavHandles() {
        try {
            wavChannel?.close()
        } catch (_: Exception) {
        }
        wavChannel = null
        try {
            wavFos?.close()
        } catch (_: Exception) {
        }
        wavFos = null
        try {
            wavPfd?.close()
        } catch (_: Exception) {
        }
        wavPfd = null
    }

    private fun tryStartMuxerLocked() {
        if (muxerStarted) return
        val ready = videoTrackIndex >= 0 && (!audioEnabled || audioTrackIndex >= 0 || audioTrackAbandoned.get())
        if (ready) {
            try {
                mediaMuxer?.start()
                muxerStarted = true
            } catch (e: Exception) {
                Log.e(TAG, "MediaMuxer start failed: ${e.message}")
            }
            muxerReadyCondition.signalAll()
        }
    }

    private fun drainVideoLoop() {
        val encoder = videoEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var firstPtsUs = -1L
        var lastVideoPtsUs = -1L
        var postStopEmptyPolls = 0

        while (true) {
            val index = try {
                encoder.dequeueOutputBuffer(bufferInfo, DRAIN_TIMEOUT_US)
            } catch (e: Exception) {
                Log.w(TAG, "Video dequeue stopped: ${e.message}")
                break
            }

            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!isRecording.get()) {
                    postStopEmptyPolls++
                    if (postStopEmptyPolls >= 80) break
                }
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                postStopEmptyPolls = 0
                muxerLock.withLock {
                    if (videoTrackIndex < 0) {
                        videoTrackIndex = mediaMuxer?.addTrack(encoder.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (index >= 0) {
                postStopEmptyPolls = 0
                val encodedData = encoder.getOutputBuffer(index)
                val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                if (encodedData != null && bufferInfo.size > 0 && !isConfig) {
                    muxerLock.withLock {
                        var waitSteps = 0
                        while (!muxerStarted && isRecording.get() && waitSteps < 35) {
                            try {
                                muxerReadyCondition.await(30, TimeUnit.MILLISECONDS)
                            } catch (_: InterruptedException) {
                                break
                            }
                            waitSteps++
                        }
                        // Never drop the initial IDR keyframe if audio encoder is slow to initialize
                        if (!muxerStarted && videoTrackIndex >= 0) {
                            audioTrackAbandoned.set(true)
                            tryStartMuxerLocked()
                        }
                        if (muxerStarted && videoTrackIndex >= 0) {
                            if (firstPtsUs < 0L) {
                                firstPtsUs = bufferInfo.presentationTimeUs
                            }
                            var normalizedPts = (bufferInfo.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                            if (lastVideoPtsUs >= 0L && normalizedPts <= lastVideoPtsUs) {
                                normalizedPts = lastVideoPtsUs + 1L
                            }
                            lastVideoPtsUs = normalizedPts
                            bufferInfo.presentationTimeUs = normalizedPts
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            try {
                                mediaMuxer?.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                                videoFramesMuxed.incrementAndGet()
                            } catch (e: Exception) {
                                Log.w(TAG, "Video mux write failed: ${e.message}")
                            }
                        }
                    }
                }
                encoder.releaseOutputBuffer(index, false)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break
                }
            }
        }
    }

    private fun captureAudioLoop() {
        val record = audioRecord ?: return
        val encoder = audioEncoder ?: return
        val pcmBuffer = ByteArray(4096)
        val bytesPerSecond = AUDIO_SAMPLE_RATE * AUDIO_CHANNEL_COUNT * (AUDIO_BITS_PER_SAMPLE / 8)
        var totalPcmBytesQueued = 0L

        while (isRecording.get()) {
            val readBytes = try {
                record.read(pcmBuffer, 0, pcmBuffer.size)
            } catch (_: Exception) {
                break
            }
            if (readBytes <= 0) {
                if (!isRecording.get()) break
                continue
            }

            // Write bit-exact uncompressed 48kHz 16-bit stereo PCM straight to paired WAV if active
            wavChannel?.let { channel ->
                try {
                    val buf = ByteBuffer.wrap(pcmBuffer, 0, readBytes)
                    while (buf.hasRemaining()) {
                        channel.write(buf)
                    }
                    wavPcmBytesWritten += readBytes
                } catch (e: Exception) {
                    Log.w(TAG, "WAV PCM write interrupted: ${e.message}")
                    closeWavHandles()
                }
            }

            // Chunk full PCM buffer across AAC input buffers so zero samples are ever dropped
            var offset = 0
            while (offset < readBytes) {
                val inputIdx = try {
                    encoder.dequeueInputBuffer(DRAIN_TIMEOUT_US)
                } catch (_: Exception) {
                    offset = readBytes
                    break
                }
                if (inputIdx < 0) {
                    if (!isRecording.get()) break
                    continue
                }
                val inputBuf = encoder.getInputBuffer(inputIdx) ?: break
                inputBuf.clear()
                val toCopy = minOf(readBytes - offset, inputBuf.remaining())
                if (toCopy <= 0) break
                inputBuf.put(pcmBuffer, offset, toCopy)
                val ptsUs = (totalPcmBytesQueued * 1_000_000L) / bytesPerSecond
                totalPcmBytesQueued += toCopy
                offset += toCopy
                try {
                    encoder.queueInputBuffer(inputIdx, 0, toCopy, ptsUs, 0)
                } catch (_: Exception) {
                    offset = readBytes
                    break
                }
            }
        }

        // Send audio EOS
        try {
            val inputIdx = encoder.dequeueInputBuffer(50_000L)
            if (inputIdx >= 0) {
                val ptsUs = (totalPcmBytesQueued * 1_000_000L) / bytesPerSecond
                encoder.queueInputBuffer(inputIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        } catch (_: Exception) {
        }
    }

    private fun drainAudioLoop() {
        val encoder = audioEncoder ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var lastPtsUs = -1L
        var postStopEmptyPolls = 0

        try {
            while (true) {
                val index = try {
                    encoder.dequeueOutputBuffer(bufferInfo, DRAIN_TIMEOUT_US)
                } catch (_: Exception) {
                    break
                }

                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!isRecording.get()) {
                        postStopEmptyPolls++
                        if (postStopEmptyPolls >= 60) break
                    }
                } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    postStopEmptyPolls = 0
                    muxerLock.withLock {
                        if (audioTrackIndex < 0) {
                            audioTrackIndex = mediaMuxer?.addTrack(encoder.outputFormat) ?: -1
                            tryStartMuxerLocked()
                        }
                    }
                } else if (index >= 0) {
                    postStopEmptyPolls = 0
                    val encodedData = encoder.getOutputBuffer(index)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (encodedData != null && bufferInfo.size > 0 && !isConfig) {
                        if (lastPtsUs >= 0L && bufferInfo.presentationTimeUs <= lastPtsUs) {
                            bufferInfo.presentationTimeUs = lastPtsUs + 1L
                        }
                        lastPtsUs = bufferInfo.presentationTimeUs
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        muxerLock.withLock {
                            if (muxerStarted && audioTrackIndex >= 0) {
                                try {
                                    mediaMuxer?.writeSampleData(audioTrackIndex, encodedData, bufferInfo)
                                } catch (e: Exception) {
                                    Log.w(TAG, "Audio mux write failed: ${e.message}")
                                }
                            }
                        }
                    }
                    encoder.releaseOutputBuffer(index, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        } finally {
            // If audio ended without adding a track (e.g. instant stop), unblock video muxer start
            muxerLock.withLock {
                if (audioTrackIndex < 0) {
                    audioTrackAbandoned.set(true)
                    tryStartMuxerLocked()
                }
            }
        }
    }

    private fun releaseInternal() {
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        try {
            audioRecord?.release()
        } catch (_: Exception) {
        }
        audioRecord = null

        try {
            audioEncoder?.stop()
        } catch (_: Exception) {
        }
        try {
            audioEncoder?.release()
        } catch (_: Exception) {
        }
        audioEncoder = null

        try {
            videoEncoder?.stop()
        } catch (_: Exception) {
        }
        try {
            videoEncoder?.release()
        } catch (_: Exception) {
        }
        videoEncoder = null

        try {
            videoInputSurface?.release()
        } catch (_: Exception) {
        }
        videoInputSurface = null

        muxerLock.withLock {
            if (muxerStarted) {
                try {
                    mediaMuxer?.stop()
                } catch (e: Exception) {
                    Log.w(TAG, "Muxer stop warning: ${e.message}")
                }
            }
            try {
                mediaMuxer?.release()
            } catch (_: Exception) {
            }
            mediaMuxer = null
            muxerStarted = false
        }

        closeWavHandles()
        wavUri = null
        wavPcmBytesWritten = 0L

        try {
            outputPfd?.close()
        } catch (_: Exception) {
        }
        outputPfd = null
        outputUri = null
        outputFallbackFile = null
    }
}
