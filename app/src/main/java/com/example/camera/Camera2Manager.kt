package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Production Camera2 hardware controller engineered for LEVEL_3 sensors (e.g., iQOO Neo 10)
 * featuring simultaneous RAW_SENSOR (4096x3072) DNG + Quality-100 JPEG capture,
 * 10-bit HEVC Main10 120 Mbps Pro Video (4K UHD & 4096x3072 Open-Gate 4:3) with
 * custom Flat/Log TonemapCurve, real-time Sobel focus peaking, full manual sensor controls,
 * and strict lock-guarded onPause/onStop hardware release.
 */
class Camera2Manager(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onCapabilitiesProbed(capabilities: SensorCapabilities)
        fun onCameraOpened(previewSize: Size)
        fun onTelemetryUpdated(telemetry: LiveTelemetry)
        fun onPeakingFrameReady(frame: PeakingFrame?)
        fun onStillCaptureStarted()
        fun onStillCaptureCompleted(item: CapturedMediaItem?, message: String)
        fun onRecordingStateChanged(isRecording: Boolean, activeCodecLabel: String?)
        fun onVideoFinalized(item: CapturedMediaItem?, message: String)
        fun onError(message: String)
    }

    companion object {
        private const val TAG = "OptixCamera2Manager"
        private const val PREFERRED_STILL_W = 4096
        private const val PREFERRED_STILL_H = 3072
        private const val PEAKING_MAX_W = 320
        private const val PEAKING_MAX_H = 240
        private const val PEAKING_INTERVAL_MS = 65L // ~15 fps edge peaking overlay
        private const val TELEMETRY_INTERVAL_MS = 140L
        private const val REPEATING_UPDATE_THROTTLE_MS = 32L // ~30Hz max HAL binder rate
        private const val SESSION_REBUILD_DEBOUNCE_MS = 50L
    }

    private val systemCameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private val cameraOpenCloseLock = Semaphore(1)
    private val isReleased = AtomicBoolean(false)
    private val isStillCapturing = AtomicBoolean(false)
    private val isRecording = AtomicBoolean(false)
    private val isVideoTransitioning = AtomicBoolean(false)

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null
    private var ioThread: HandlerThread? = null
    private var ioHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var currentCharacteristics: CameraCharacteristics? = null

    private var previewSurfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var rawImageReader: ImageReader? = null
    private var jpegImageReader: ImageReader? = null
    private var peakingImageReader: ImageReader? = null

    private var currentCameraId: String? = null
    private var capabilities: SensorCapabilities = SensorCapabilities()
    private var settings: ManualCameraSettings = ManualCameraSettings()
    private var displayRotation: Int = Surface.ROTATION_0
    private var activePreviewSize: Size = Size(1920, 1440)
    private var cachedFlatLogCurve: TonemapCurve? = null

    private val focusPeakingAnalyzer = FocusPeakingAnalyzer()
    private val lastPeakingTimestampMs = AtomicLong(0L)
    private val lastTelemetryTimestampMs = AtomicLong(0L)

    // Last metered auto values preserved when transitioning smoothly to manual exposure
    @Volatile private var lastMeteredExposureNs: Long = 8_333_333L
    @Volatile private var lastMeteredIso: Int = 100
    @Volatile private var lastMeteredFocusDiopters: Float = 0.0f

    // Synchronizes RAW_SENSOR Image buffers with exact TotalCaptureResult by SENSOR_TIMESTAMP
    private class PendingRawCapture(
        var image: Image? = null,
        var result: TotalCaptureResult? = null
    )
    private val pendingRawCaptures = ConcurrentHashMap<Long, PendingRawCapture>()
    @Volatile private var lastSavedJpegUri: Uri? = null

    private val proVideoRecorder = ProVideoRecorder(context)
    private var activeVideoSurface: Surface? = null
    private var activeVideoCodecLabel: String = "HEVC 10-BIT • 30P • 120M"
    @Volatile private var recordingActualFps: Int? = null
    private var currentSessionIncludesPeaking: Boolean = false
    private var currentSessionMode: CaptureMode = CaptureMode.PHOTO_RAW

    // Coalescing & concurrency guards to eliminate HAL flooding and rapid-toggle session crashes
    private val sessionGeneration = AtomicLong(0L)
    private val lastRepeatingDispatchMs = AtomicLong(0L)
    private val repeatingUpdateScheduled = AtomicBoolean(false)
    private val sessionRebuildScheduled = AtomicBoolean(false)
    private var boundPreviewTexture: SurfaceTexture? = null

    private val coalescedRepeatingRunnable = Runnable {
        repeatingUpdateScheduled.set(false)
        if (!isReleased.get() && cameraDevice != null && captureSession != null) {
            lastRepeatingDispatchMs.set(System.currentTimeMillis())
            updateRepeatingRequest()
        }
    }

    private val coalescedSessionRebuildRunnable = Runnable {
        sessionRebuildScheduled.set(false)
        if (!isReleased.get() && cameraDevice != null && !isRecording.get() && !isVideoTransitioning.get()) {
            recreateCaptureSession()
        }
    }

    fun setDisplayRotation(rotation: Int) {
        displayRotation = rotation
    }

    fun getCurrentCapabilities(): SensorCapabilities = capabilities

    fun isPeakingAttachedToSession(): Boolean = currentSessionIncludesPeaking

    fun isVideoBusy(): Boolean = isRecording.get() || isVideoTransitioning.get()

    fun updateSettings(newSettings: ManualCameraSettings) {
        val old = settings
        settings = newSettings

        val needsSessionRebuild =
            old.mode != newSettings.mode ||
                old.focusPeakingEnabled != newSettings.focusPeakingEnabled ||
                (old.mode == CaptureMode.PHOTO_RAW && old.rawDngEnabled != newSettings.rawDngEnabled) ||
                (old.mode == CaptureMode.VIDEO_PRO && old.videoResolution != newSettings.videoResolution)

        if (!newSettings.focusPeakingEnabled) {
            listener.onPeakingFrameReady(null)
        }

        val handler = cameraHandler ?: return
        if (isVideoTransitioning.get()) return
        if (needsSessionRebuild && !isRecording.get()) {
            // Cancel any pending repeating request and debounce rapid resolution/mode taps
            handler.removeCallbacks(coalescedRepeatingRunnable)
            repeatingUpdateScheduled.set(false)
            handler.removeCallbacks(coalescedSessionRebuildRunnable)
            sessionRebuildScheduled.set(true)
            handler.postDelayed(coalescedSessionRebuildRunnable, SESSION_REBUILD_DEBOUNCE_MS)
        } else {
            scheduleCoalescedRepeatingUpdate(handler)
        }
    }

    private fun scheduleCoalescedRepeatingUpdate(handler: Handler) {
        if (sessionRebuildScheduled.get()) return
        val now = System.currentTimeMillis()
        val elapsed = now - lastRepeatingDispatchMs.get()
        if (elapsed >= REPEATING_UPDATE_THROTTLE_MS && repeatingUpdateScheduled.compareAndSet(false, true)) {
            handler.post(coalescedRepeatingRunnable)
        } else if (repeatingUpdateScheduled.compareAndSet(false, true)) {
            val waitMs = (REPEATING_UPDATE_THROTTLE_MS - elapsed).coerceIn(8L, REPEATING_UPDATE_THROTTLE_MS)
            handler.postDelayed(coalescedRepeatingRunnable, waitMs)
        }
    }

    /**
     * Opens the selected (or optimal LEVEL_3 + RAW_SENSOR) camera and binds to the provided
     * SurfaceTexture. Safe to invoke on Activity onResume() and TextureView availability.
     */
    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture, preferredCameraId: String? = null) {
        isReleased.set(false)
        previewSurfaceTexture = surfaceTexture
        ensureBackgroundThreads()

        val handler = cameraHandler ?: return
        handler.post {
            if (isReleased.get()) return@post
            try {
                val targetId = preferredCameraId ?: currentCameraId ?: selectOptimalCameraId()
                if (targetId == null) {
                    listener.onError("No compatible Camera2 hardware detected on this device.")
                    return@post
                }
                if (cameraDevice != null && currentCameraId == targetId) {
                    return@post
                }
                currentCameraId = targetId
                val chars = systemCameraManager.getCameraCharacteristics(targetId)
                currentCharacteristics = chars
                val probed = probeSensorCapabilities(targetId, chars)
                capabilities = probed
                cachedFlatLogCurve = ColorAndTonemapUtils.buildFlatLogTonemapCurve(probed.maxTonemapCurvePoints)
                listener.onCapabilitiesProbed(probed)

                if (!cameraOpenCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)) {
                    listener.onError("Camera hardware lock timed out. Retrying...")
                    return@post
                }

                if (isReleased.get()) {
                    cameraOpenCloseLock.release()
                    return@post
                }

                systemCameraManager.openCamera(targetId, deviceStateCallback, handler)
            } catch (e: SecurityException) {
                safeReleaseLock()
                listener.onError("Camera permission not granted.")
            } catch (e: CameraAccessException) {
                safeReleaseLock()
                listener.onError("Camera2 access error: ${e.message}")
            } catch (e: Exception) {
                safeReleaseLock()
                listener.onError("Unable to initialize camera: ${e.message}")
            }
        }
    }

    fun switchCameraLens(cameraId: String) {
        if (isRecording.get() || isVideoTransitioning.get() || cameraId == currentCameraId) return
        val texture = previewSurfaceTexture ?: return
        val handler = cameraHandler ?: return
        handler.post {
            if (isRecording.get() || isVideoTransitioning.get()) return@post
            closeCameraOnly()
            openCamera(texture, cameraId)
        }
    }

    fun cycleNextLens() {
        val lenses = capabilities.availableLenses
        if (lenses.size <= 1 || isRecording.get() || isVideoTransitioning.get()) return
        val idx = lenses.indexOfFirst { it.cameraId == currentCameraId }.coerceAtLeast(0)
        val next = lenses[(idx + 1) % lenses.size]
        switchCameraLens(next.cameraId)
    }

    /**
     * Triggers tap-to-focus & AE metering on the active sensor array at normalized viewfinder coords.
     */
    fun triggerTapToFocus(normX: Float, normY: Float) {
        val handler = cameraHandler ?: return
        handler.post {
            val session = captureSession ?: return@post
            val device = cameraDevice ?: return@post
            val chars = currentCharacteristics ?: return@post
            if (!settings.focusAuto && !settings.shutterAuto && !settings.isoAuto) return@post

            val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            // Map portrait viewfinder coordinates to landscape sensor coordinates
            val sensorX: Int
            val sensorY: Int
            when (capabilities.sensorOrientation) {
                90 -> {
                    sensorX = (normY.coerceIn(0f, 1f) * activeRect.width()).toInt()
                    sensorY = ((1f - normX.coerceIn(0f, 1f)) * activeRect.height()).toInt()
                }
                270 -> {
                    sensorX = ((1f - normY.coerceIn(0f, 1f)) * activeRect.width()).toInt()
                    sensorY = (normX.coerceIn(0f, 1f) * activeRect.height()).toInt()
                }
                else -> {
                    sensorX = (normX.coerceIn(0f, 1f) * activeRect.width()).toInt()
                    sensorY = (normY.coerceIn(0f, 1f) * activeRect.height()).toInt()
                }
            }

            val halfW = (activeRect.width() * 0.08f).toInt().coerceAtLeast(64)
            val halfH = (activeRect.height() * 0.08f).toInt().coerceAtLeast(64)
            val region = MeteringRectangle(
                (sensorX - halfW).coerceIn(0, activeRect.width() - 1),
                (sensorY - halfH).coerceIn(0, activeRect.height() - 1),
                (halfW * 2).coerceAtMost(activeRect.width()),
                (halfH * 2).coerceAtMost(activeRect.height()),
                MeteringRectangle.METERING_WEIGHT_MAX - 1
            )

            try {
                val template = if (isRecording.get()) {
                    CameraDevice.TEMPLATE_RECORD
                } else {
                    CameraDevice.TEMPLATE_PREVIEW
                }
                val builder = buildConfiguredRequest(device, template, isStillCapture = false)
                previewSurface?.let { builder.addTarget(it) }
                if (isRecording.get()) {
                    activeVideoSurface?.let { builder.addTarget(it) }
                }
                if (currentSessionIncludesPeaking) {
                    peakingImageReader?.surface?.let { builder.addTarget(it) }
                }

                val maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
                val maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
                if (settings.focusAuto && maxAfRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                    builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                }
                if (settings.shutterAuto && settings.isoAuto && maxAeRegions > 0) {
                    builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
                }
                session.capture(builder.build(), repeatingCaptureCallback, handler)
                // Immediately resume repeating request without AF_TRIGGER_START stuck
                updateRepeatingRequest()
            } catch (e: Exception) {
                Log.w(TAG, "Tap-to-focus skipped: ${e.message}")
            }
        }
    }

    /**
     * Captures simultaneous RAW_SENSOR (.DNG via DngCreator) + Quality-100 JPEG with
     * NOISE_REDUCTION_MODE = OFF, EDGE_MODE = OFF, and OIS = ON for maximum optical clarity.
     */
    fun captureStillPhoto() {
        val handler = cameraHandler ?: return
        if (settings.mode != CaptureMode.PHOTO_RAW || isRecording.get()) return
        if (!isStillCapturing.compareAndSet(false, true)) return

        listener.onStillCaptureStarted()
        handler.post {
            val device = cameraDevice
            val session = captureSession
            val jpegSurface = jpegImageReader?.surface
            val rawSurface = if (settings.rawDngEnabled && capabilities.supportsRawSensor) {
                rawImageReader?.surface
            } else {
                null
            }

            if (device == null || session == null || jpegSurface == null) {
                isStillCapturing.set(false)
                listener.onStillCaptureCompleted(null, "Camera session not ready")
                return@post
            }

            try {
                val builder = buildConfiguredRequest(
                    device = device,
                    template = CameraDevice.TEMPLATE_STILL_CAPTURE,
                    isStillCapture = true
                )
                builder.addTarget(jpegSurface)
                if (rawSurface != null) {
                    builder.addTarget(rawSurface)
                }

                // Maximum Quality JPEG + Orientation (NR & Edge modes are applied per-lens in buildConfiguredRequest)
                builder.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                builder.set(CaptureRequest.JPEG_ORIENTATION, computeJpegOrientation())

                if (settings.oisEnabled && capabilities.supportsOis) {
                    builder.set(
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                        CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                    )
                    builder.set(
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                    )
                }

                session.capture(
                    builder.build(),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            result: TotalCaptureResult
                        ) {
                            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
                            if (rawSurface != null && ts != null) {
                                val entry = pendingRawCaptures.computeIfAbsent(ts) { PendingRawCapture() }
                                synchronized(entry) {
                                    entry.result = result
                                    maybeSavePairedDng(ts, entry)
                                }
                            } else {
                                isStillCapturing.set(false)
                            }
                        }

                        override fun onCaptureFailed(
                            session: CameraCaptureSession,
                            request: CaptureRequest,
                            failure: CaptureFailure
                        ) {
                            isStillCapturing.set(false)
                            listener.onStillCaptureCompleted(null, "Still capture failed (${failure.reason})")
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                isStillCapturing.set(false)
                listener.onStillCaptureCompleted(null, "Capture error: ${e.message}")
            }
        }
    }

    /**
     * Starts 10-bit HEVC Main10 120 Mbps Pro Video recording at 4K UHD (3840x2160) or
     * Open-Gate 4:3 (4096x3072) with active Flat/Log tonemap curve or High-Quality clarity.
     */
    fun startVideoRecording(hasAudioPermission: Boolean) {
        val handler = cameraHandler ?: return
        if (settings.mode != CaptureMode.VIDEO_PRO || isRecording.get()) return
        if (!isVideoTransitioning.compareAndSet(false, true)) return

        // Cancel any pending debounced session rebuilds so they cannot race with encoder binding
        handler.removeCallbacks(coalescedSessionRebuildRunnable)
        sessionRebuildScheduled.set(false)
        handler.removeCallbacks(coalescedRepeatingRunnable)
        repeatingUpdateScheduled.set(false)

        handler.post {
            val device = cameraDevice
            val texture = previewSurfaceTexture
            if (device == null || texture == null || isReleased.get()) {
                isVideoTransitioning.set(false)
                return@post
            }
            try {
                val requestedSize = when (settings.videoResolution) {
                    VideoResolution.UHD_4K -> capabilities.video4kSize
                    VideoResolution.OPEN_GATE_4_3 -> capabilities.videoOpenGateSize
                }
                val targetFps = getEffectiveVideoFps()
                val orientation = computeJpegOrientation()
                val enableAudio = hasAudioPermission && !settings.audioMuted
                val useHlg10Metadata = !capabilities.isFrontFacing &&
                    !settings.flatLogEnabled &&
                    capabilities.supportsHlg10Stream &&
                    capabilities.supportsHevcMain10
                val sessionInfo = proVideoRecorder.prepare(
                    requestedSize = requestedSize,
                    targetFps = targetFps,
                    orientationDegrees = orientation,
                    flatLogEnabled = settings.flatLogEnabled,
                    enableAudio = enableAudio,
                    audioFormat = settings.videoAudioFormat,
                    use10BitHlgMetadata = useHlg10Metadata
                )

                activeVideoSurface = sessionInfo.inputSurface
                activeVideoCodecLabel = sessionInfo.codecLabel
                recordingActualFps = sessionInfo.actualFps

                // Close old session and open a fresh recording session including encoder inputSurface
                closeSessionOnly()
                closeStillReaders()

                val previewSize = chooseOptimalPreviewSize(
                    targetAspect = sessionInfo.encodedSize.width.toFloat() / sessionInfo.encodedSize.height.toFloat()
                )
                activePreviewSize = previewSize
                val pSurface = obtainReusablePreviewSurface(texture, previewSize)

                val surfaces = mutableListOf<Surface>(pSurface, sessionInfo.inputSurface)
                val gen = sessionGeneration.incrementAndGet()

                currentSessionIncludesPeaking = false
                if (settings.focusPeakingEnabled) {
                    setupPeakingReader(previewSize)
                    peakingImageReader?.surface?.let {
                        surfaces.add(it)
                        currentSessionIncludesPeaking = true
                    }
                }

                val useHlg10Profile = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    useHlg10Metadata &&
                    sessionInfo.is10BitMain10

                val startSessionSuccess: (CameraCaptureSession) -> Unit = { session ->
                    if (isReleased.get() || gen != sessionGeneration.get()) {
                        try {
                            session.close()
                        } catch (_: Exception) {
                        }
                        proVideoRecorder.abortAndRelease()
                        activeVideoSurface = null
                        recordingActualFps = null
                        isVideoTransitioning.set(false)
                    } else {
                        captureSession = session
                        isRecording.set(true)
                        currentSessionMode = CaptureMode.VIDEO_PRO
                        isVideoTransitioning.set(false)
                        try {
                            proVideoRecorder.start()
                            updateRepeatingRequest()
                            listener.onRecordingStateChanged(true, sessionInfo.codecLabel)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to start recording stream", e)
                            isRecording.set(false)
                            proVideoRecorder.abortAndRelease()
                            activeVideoSurface = null
                            recordingActualFps = null
                            listener.onError("Unable to start video encoder: ${e.message}")
                            recreateCaptureSession()
                        }
                    }
                }

                createCaptureSessionCompat(
                    device = device,
                    surfaces = surfaces,
                    videoSurfaceFor10Bit = if (useHlg10Profile) sessionInfo.inputSurface else null,
                    onConfigured = startSessionSuccess,
                    onFailed = {
                        if (gen != sessionGeneration.get() || isReleased.get()) {
                            proVideoRecorder.abortAndRelease()
                            activeVideoSurface = null
                            recordingActualFps = null
                            isVideoTransitioning.set(false)
                            return@createCaptureSessionCompat
                        }
                        // Retry cleanly with pure 2-surface [preview, encoder] and standard dynamic range
                        if (useHlg10Profile || currentSessionIncludesPeaking) {
                            Log.w(TAG, "Retrying Pro Video session with 2-surface standard fallback")
                            currentSessionIncludesPeaking = false
                            try {
                                peakingImageReader?.close()
                            } catch (_: Exception) {
                            }
                            peakingImageReader = null
                            createCaptureSessionCompat(
                                device = device,
                                surfaces = listOf(pSurface, sessionInfo.inputSurface),
                                videoSurfaceFor10Bit = null,
                                onConfigured = startSessionSuccess,
                                onFailed = {
                                    isVideoTransitioning.set(false)
                                    proVideoRecorder.abortAndRelease()
                                    activeVideoSurface = null
                                    recordingActualFps = null
                                    listener.onError("Camera2 rejected video recording session configuration.")
                                    recreateCaptureSession()
                                }
                            )
                        } else {
                            isVideoTransitioning.set(false)
                            proVideoRecorder.abortAndRelease()
                            activeVideoSurface = null
                            recordingActualFps = null
                            listener.onError("Camera2 rejected video recording session configuration.")
                            recreateCaptureSession()
                        }
                    }
                )
            } catch (e: Exception) {
                Log.e(TAG, "Video recording setup error", e)
                isVideoTransitioning.set(false)
                proVideoRecorder.abortAndRelease()
                activeVideoSurface = null
                recordingActualFps = null
                listener.onError("Pro Video setup failed: ${e.message}")
                recreateCaptureSession()
            }
        }
    }

    fun stopVideoRecording() {
        val handler = cameraHandler ?: return
        if (!isRecording.get()) return

        handler.post {
            stopVideoRecordingInternal(recreatePreviewAfter = !isReleased.get())
        }
    }

    private fun stopVideoRecordingInternal(recreatePreviewAfter: Boolean) {
        if (!isRecording.getAndSet(false)) return
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            captureSession?.abortCaptures()
        } catch (_: Exception) {
        }
        closeSessionOnly()

        val savedVideo = proVideoRecorder.stopAndFinalize()
        activeVideoSurface = null
        recordingActualFps = null
        listener.onRecordingStateChanged(false, activeVideoCodecLabel)
        if (savedVideo != null) {
            listener.onVideoFinalized(savedVideo, "Saved ${savedVideo.summary}")
        } else {
            listener.onVideoFinalized(null, "Recording stopped")
        }

        if (recreatePreviewAfter && cameraDevice != null && !isReleased.get()) {
            recreateCaptureSession()
        }
    }

    /**
     * Strict, immediate hardware cleanup invoked from Activity onPause() and onStop().
     * Guarantees CameraCaptureSession, ImageReaders, active MediaCodec, and CameraDevice
     * are fully released back to Android/stock camera with zero leaked handles.
     */
    fun release() {
        if (isReleased.getAndSet(true)) return

        // Execute synchronously on camera thread if running, with bounded lock timeout
        var lockAcquired = false
        try {
            lockAcquired = cameraOpenCloseLock.tryAcquire(2500, TimeUnit.MILLISECONDS)

            if (isRecording.get()) {
                stopVideoRecordingInternal(recreatePreviewAfter = false)
            } else {
                proVideoRecorder.abortAndRelease()
            }

            closeSessionOnly()
            closeAllReaders()
            clearPendingRawCaptures()

            try {
                cameraDevice?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error closing CameraDevice: ${e.message}")
            }
            cameraDevice = null

            try {
                previewSurface?.release()
            } catch (_: Exception) {
            }
            previewSurface = null
            boundPreviewTexture = null
            activeVideoSurface = null
            recordingActualFps = null
            isVideoTransitioning.set(false)
            repeatingUpdateScheduled.set(false)
            sessionRebuildScheduled.set(false)
        } catch (e: InterruptedException) {
            Log.w(TAG, "Interrupted while releasing camera lock")
        } finally {
            if (lockAcquired) {
                cameraOpenCloseLock.release()
            }
            stopBackgroundThreads()
        }
    }

    private fun closeCameraOnly() {
        var lockAcquired = false
        try {
            lockAcquired = cameraOpenCloseLock.tryAcquire(2000, TimeUnit.MILLISECONDS)
            if (isRecording.get()) {
                stopVideoRecordingInternal(recreatePreviewAfter = false)
            }
            closeSessionOnly()
            closeAllReaders()
            clearPendingRawCaptures()
            try {
                cameraDevice?.close()
            } catch (_: Exception) {
            }
            cameraDevice = null
        } catch (_: InterruptedException) {
        } finally {
            if (lockAcquired) {
                cameraOpenCloseLock.release()
            }
        }
    }

    private val deviceStateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            cameraOpenCloseLock.release()
            if (isReleased.get()) {
                camera.close()
                return
            }
            cameraDevice = camera
            recreateCaptureSession()
        }

        override fun onDisconnected(camera: CameraDevice) {
            safeReleaseLock()
            camera.close()
            cameraDevice = null
            listener.onError("Camera disconnected by system.")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            safeReleaseLock()
            camera.close()
            cameraDevice = null
            listener.onError("Camera2 hardware error code $error")
        }
    }

    private fun obtainReusablePreviewSurface(texture: SurfaceTexture, previewSize: Size): Surface {
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val existing = previewSurface
        if (existing != null && existing.isValid && boundPreviewTexture === texture) {
            return existing
        }
        try {
            existing?.release()
        } catch (_: Exception) {
        }
        val created = Surface(texture)
        previewSurface = created
        boundPreviewTexture = texture
        return created
    }

    private fun recreateCaptureSession() {
        val device = cameraDevice ?: return
        val texture = previewSurfaceTexture ?: return
        if (isReleased.get()) return

        val gen = sessionGeneration.incrementAndGet()

        // Gracefully stop repeating on the old session without detaching preview SurfaceTexture
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        closeSessionOnly()
        closeAllReaders()
        clearPendingRawCaptures()

        val targetAspect = when (settings.mode) {
            CaptureMode.PHOTO_RAW -> 4f / 3f
            CaptureMode.VIDEO_PRO -> when (settings.videoResolution) {
                VideoResolution.UHD_4K -> 16f / 9f
                VideoResolution.OPEN_GATE_4_3 -> 4f / 3f
            }
        }

        val previewSize = chooseOptimalPreviewSize(targetAspect)
        activePreviewSize = previewSize
        val pSurface = try {
            obtainReusablePreviewSurface(texture, previewSize)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to obtain preview surface", e)
            return
        }

        val surfaces = mutableListOf(pSurface)
        currentSessionMode = settings.mode
        currentSessionIncludesPeaking = false

        if (settings.mode == CaptureMode.PHOTO_RAW) {
            setupPhotoReaders()
            jpegImageReader?.surface?.let { surfaces.add(it) }
            if (settings.rawDngEnabled && capabilities.supportsRawSensor) {
                rawImageReader?.surface?.let { surfaces.add(it) }
            }
        }

        if (settings.focusPeakingEnabled) {
            setupPeakingReader(previewSize)
            peakingImageReader?.surface?.let {
                surfaces.add(it)
                currentSessionIncludesPeaking = true
            }
        }

        createCaptureSessionCompat(
            device = device,
            surfaces = surfaces,
            videoSurfaceFor10Bit = null,
            onConfigured = { session ->
                if (isReleased.get() || gen != sessionGeneration.get()) {
                    try {
                        session.close()
                    } catch (_: Exception) {
                    }
                    return@createCaptureSessionCompat
                }
                captureSession = session
                listener.onCameraOpened(previewSize)
                updateRepeatingRequest()
            },
            onFailed = {
                if (isReleased.get() || gen != sessionGeneration.get()) return@createCaptureSessionCompat
                // Graceful fallback: if 4-surface combo (Preview + RAW + JPEG + Peaking YUV)
                // is rejected on a device, retry cleanly without the peaking surface.
                if (currentSessionIncludesPeaking) {
                    Log.w(TAG, "Retrying session without peaking YUV surface for stream-combo compatibility")
                    currentSessionIncludesPeaking = false
                    val peakingSurf = peakingImageReader?.surface
                    try {
                        peakingImageReader?.close()
                    } catch (_: Exception) {
                    }
                    peakingImageReader = null
                    val reduced = surfaces.filterNot { it == peakingSurf }
                    createCaptureSessionCompat(
                        device = device,
                        surfaces = reduced.take(if (settings.mode == CaptureMode.PHOTO_RAW) 3 else 1),
                        videoSurfaceFor10Bit = null,
                        onConfigured = { fallbackSession ->
                            if (isReleased.get() || gen != sessionGeneration.get()) {
                                try {
                                    fallbackSession.close()
                                } catch (_: Exception) {
                                }
                                return@createCaptureSessionCompat
                            }
                            captureSession = fallbackSession
                            listener.onCameraOpened(previewSize)
                            updateRepeatingRequest()
                        },
                        onFailed = {
                            if (gen == sessionGeneration.get()) {
                                listener.onError("Failed to configure Camera2 capture session.")
                            }
                        }
                    )
                } else {
                    listener.onError("Failed to configure Camera2 capture session.")
                }
            }
        )
    }

    private fun createCaptureSessionCompat(
        device: CameraDevice,
        surfaces: List<Surface>,
        videoSurfaceFor10Bit: Surface?,
        onConfigured: (CameraCaptureSession) -> Unit,
        onFailed: () -> Unit
    ) {
        val stateCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) = onConfigured(session)
            override fun onConfigureFailed(session: CameraCaptureSession) = onFailed()
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val outputConfigs = surfaces.map { surface ->
                    OutputConfiguration(surface).apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            videoSurfaceFor10Bit != null &&
                            surface == videoSurfaceFor10Bit
                        ) {
                            dynamicRangeProfile = DynamicRangeProfiles.HLG10
                        }
                    }
                }
                val executor = Executor { runnable -> cameraHandler?.post(runnable) }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outputConfigs,
                    executor,
                    stateCallback
                )
                device.createCaptureSession(config)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(surfaces, stateCallback, cameraHandler)
            }
        } catch (e: Exception) {
            Log.e(TAG, "createCaptureSession exception", e)
            onFailed()
        }
    }

    private fun updateRepeatingRequest() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val pSurface = previewSurface ?: return
        if (isReleased.get() || !pSurface.isValid) return

        val template = if (isRecording.get() || settings.mode == CaptureMode.VIDEO_PRO) {
            CameraDevice.TEMPLATE_RECORD
        } else {
            CameraDevice.TEMPLATE_PREVIEW
        }

        fun submitRequest(allowCustomTonemap: Boolean) {
            val builder = buildConfiguredRequest(
                device = device,
                template = template,
                isStillCapture = false,
                allowCustomTonemap = allowCustomTonemap
            )
            builder.addTarget(pSurface)
            if (isRecording.get()) {
                activeVideoSurface?.let { if (it.isValid) builder.addTarget(it) }
            }
            if (currentSessionIncludesPeaking) {
                peakingImageReader?.surface?.let { if (it.isValid) builder.addTarget(it) }
            }
            session.setRepeatingRequest(builder.build(), repeatingCaptureCallback, cameraHandler)
        }

        try {
            submitRequest(allowCustomTonemap = true)
        } catch (e: Exception) {
            Log.w(TAG, "Repeating request rejected (flatLog=${settings.flatLogEnabled}): ${e.message}")
            if (settings.flatLogEnabled) {
                try {
                    submitRequest(allowCustomTonemap = false)
                } catch (fallbackErr: Exception) {
                    Log.w(TAG, "Fallback repeating request skipped: ${fallbackErr.message}")
                }
            }
        }
    }

    private fun pickSupportedMode(available: Set<Int>, vararg preferred: Int): Int? {
        if (available.isEmpty()) return preferred.firstOrNull()
        for (mode in preferred) {
            if (available.contains(mode)) return mode
        }
        return available.firstOrNull()
    }

    /**
     * Central CaptureRequest configurator applying:
     * 1. Optical Image Stabilization (OIS)
     * 2. Photo RAW Clarity (NR=OFF, EDGE=OFF) vs Pro Video Flat/Log TonemapCurve (TONEMAP_MODE=CONTRAST_CURVE,
     *    EDGE=OFF, NR=MINIMAL) vs Pro Video HQ Clarity (EDGE=HIGH_QUALITY, NR=HIGH_QUALITY)
     * 3. Manual Shutter Speed (ns), Manual ISO, Manual Focus Distance, and Kelvin White Balance
     */
    private fun buildConfiguredRequest(
        device: CameraDevice,
        template: Int,
        isStillCapture: Boolean,
        allowCustomTonemap: Boolean = true
    ): CaptureRequest.Builder {
        val builder = device.createCaptureRequest(template)
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
        builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)

        // Hardware ISP defect, flicker & shading suppression (prevents hot-pixel speckles,
        // indoor LED banding noise, and corner shadow chroma noise on front & rear sensors)
        pickSupportedMode(
            capabilities.availableAntibandingModes,
            CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO
        )?.let { builder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, it) }

        pickSupportedMode(
            capabilities.availableHotPixelModes,
            CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
            CaptureRequest.HOT_PIXEL_MODE_FAST
        )?.let { builder.set(CaptureRequest.HOT_PIXEL_MODE, it) }

        pickSupportedMode(
            capabilities.availableShadingModes,
            CaptureRequest.SHADING_MODE_HIGH_QUALITY,
            CaptureRequest.SHADING_MODE_FAST
        )?.let { builder.set(CaptureRequest.SHADING_MODE, it) }

        pickSupportedMode(
            capabilities.availableAberrationModes,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY,
            CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST
        )?.let { builder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, it) }

        // 1. Optical Image Stabilization (OIS)
        if (capabilities.supportsOis) {
            if (settings.oisEnabled) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
                builder.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                )
            } else {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
            }
        }

        // 2. Post-Processing, Sharpness, Noise Reduction, and Flat/Log Tonemap Pipeline
        when (settings.mode) {
            CaptureMode.PHOTO_RAW -> {
                val usePuristRawClarity = !capabilities.isFrontFacing &&
                    settings.rawDngEnabled &&
                    capabilities.supportsRawSensor

                if (usePuristRawClarity) {
                    // Rear Pro RAW Maximum Optical Clarity: disable synthetic NR & oversharpening halos
                    pickSupportedMode(
                        capabilities.availableNoiseReductionModes,
                        CaptureRequest.NOISE_REDUCTION_MODE_OFF,
                        CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                        CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    )?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }

                    pickSupportedMode(
                        capabilities.availableEdgeModes,
                        CaptureRequest.EDGE_MODE_OFF,
                        CaptureRequest.EDGE_MODE_FAST
                    )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
                } else {
                    // Front Camera & JPEG-Only Photos: engage full ISP spatial & chroma denoising
                    pickSupportedMode(
                        capabilities.availableNoiseReductionModes,
                        CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                        CaptureRequest.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG,
                        CaptureRequest.NOISE_REDUCTION_MODE_FAST
                    )?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }

                    if (isStillCapture) {
                        pickSupportedMode(
                            capabilities.availableEdgeModes,
                            CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                            CaptureRequest.EDGE_MODE_FAST
                        )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
                    } else {
                        pickSupportedMode(
                            capabilities.availableEdgeModes,
                            CaptureRequest.EDGE_MODE_FAST,
                            CaptureRequest.EDGE_MODE_HIGH_QUALITY
                        )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
                    }
                }

                pickSupportedMode(
                    capabilities.availableTonemapModes,
                    CaptureRequest.TONEMAP_MODE_HIGH_QUALITY,
                    CaptureRequest.TONEMAP_MODE_FAST
                )?.let { builder.set(CaptureRequest.TONEMAP_MODE, it) }
            }

            CaptureMode.VIDEO_PRO -> {
                val effectiveFps = getEffectiveVideoFps()
                val targetRange = if (effectiveFps >= 60 && capabilities.videoFpsRange60 != null) {
                    capabilities.videoFpsRange60!!
                } else {
                    capabilities.videoFpsRange
                }
                if (!isStillCapture) {
                    builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, targetRange)
                }
                val canApplyLogCurve = allowCustomTonemap &&
                    settings.flatLogEnabled &&
                    capabilities.supportsTonemapContrastCurve &&
                    capabilities.maxTonemapCurvePoints >= 2 &&
                    cachedFlatLogCurve != null

                if (capabilities.isFrontFacing) {
                    // Front camera small-pixel sensor: always keep strong ISP denoising active
                    // and avoid aggressive edge sharpening that turns high-ISO grain into harsh speckle.
                    if (canApplyLogCurve) {
                        builder.set(
                            CaptureRequest.TONEMAP_MODE,
                            CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE
                        )
                        builder.set(CaptureRequest.TONEMAP_CURVE, cachedFlatLogCurve!!)
                    } else {
                        pickSupportedMode(
                            capabilities.availableTonemapModes,
                            CaptureRequest.TONEMAP_MODE_HIGH_QUALITY,
                            CaptureRequest.TONEMAP_MODE_FAST
                        )?.let { builder.set(CaptureRequest.TONEMAP_MODE, it) }
                    }

                    if (effectiveFps >= 60) {
                        pickSupportedMode(
                            capabilities.availableNoiseReductionModes,
                            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                        )?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                    } else {
                        pickSupportedMode(
                            capabilities.availableNoiseReductionModes,
                            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                            CaptureRequest.NOISE_REDUCTION_MODE_FAST
                        )?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                    }

                    pickSupportedMode(
                        capabilities.availableEdgeModes,
                        CaptureRequest.EDGE_MODE_FAST,
                        CaptureRequest.EDGE_MODE_OFF,
                        CaptureRequest.EDGE_MODE_HIGH_QUALITY
                    )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
                } else if (canApplyLogCurve) {
                    // Rear Flat / Log Cinema Profile: lifted shadows + rolled-off highlights, zero edge halos
                    builder.set(
                        CaptureRequest.TONEMAP_MODE,
                        CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE
                    )
                    builder.set(CaptureRequest.TONEMAP_CURVE, cachedFlatLogCurve!!)

                    pickSupportedMode(
                        capabilities.availableEdgeModes,
                        CaptureRequest.EDGE_MODE_OFF,
                        CaptureRequest.EDGE_MODE_FAST
                    )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }

                    if (settings.videoCleanDenoiseEnabled) {
                        // Real-time hardware 3D temporal denoising (MCTF) prevents shadow grain in Log video
                        pickSupportedMode(
                            capabilities.availableNoiseReductionModes,
                            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                        )?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                    } else {
                        pickSupportedMode(
                            capabilities.availableNoiseReductionModes,
                            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                            CaptureRequest.NOISE_REDUCTION_MODE_OFF,
                            CaptureRequest.NOISE_REDUCTION_MODE_FAST
                        )?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                    }
                } else {
                    // Rear Out-of-Camera Maximum Clarity Video Profile
                    pickSupportedMode(
                        capabilities.availableTonemapModes,
                        CaptureRequest.TONEMAP_MODE_HIGH_QUALITY,
                        CaptureRequest.TONEMAP_MODE_FAST
                    )?.let { builder.set(CaptureRequest.TONEMAP_MODE, it) }

                    if (effectiveFps >= 60) {
                        // At 60fps (16.6ms frame budget), FAST guarantees locked 60fps real-time 3D MCTF without stalls
                        pickSupportedMode(
                            capabilities.availableEdgeModes,
                            CaptureRequest.EDGE_MODE_FAST,
                            CaptureRequest.EDGE_MODE_HIGH_QUALITY
                        )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }

                        pickSupportedMode(
                            capabilities.availableNoiseReductionModes,
                            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                        )?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                    } else {
                        pickSupportedMode(
                            capabilities.availableEdgeModes,
                            CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                            CaptureRequest.EDGE_MODE_FAST
                        )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }

                        pickSupportedMode(
                            capabilities.availableNoiseReductionModes,
                            CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY,
                            CaptureRequest.NOISE_REDUCTION_MODE_FAST
                        )?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                    }
                }
            }
        }

        // 3. Manual Shutter Speed (ns) & ISO
        val manualExposureRequested = (!settings.shutterAuto || !settings.isoAuto) &&
            capabilities.supportsManualSensor
        if (manualExposureRequested) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val maxVideoShutterNs = if (getEffectiveVideoFps() >= 60) {
                16_666_666L // cap at 1/60s to preserve locked 60fps
            } else {
                33_333_333L // cap at 1/30s to preserve 30fps
            }
            val rawExposure = if (settings.shutterAuto) lastMeteredExposureNs else settings.shutterSpeedNs
            val clampedMax = if (settings.mode == CaptureMode.VIDEO_PRO) {
                minOf(capabilities.exposureTimeRangeNs.upper, maxVideoShutterNs)
            } else {
                capabilities.exposureTimeRangeNs.upper
            }
            val safeExposure = rawExposure.coerceIn(
                capabilities.exposureTimeRangeNs.lower,
                clampedMax.coerceAtLeast(capabilities.exposureTimeRangeNs.lower)
            )
            val rawIso = if (settings.isoAuto) lastMeteredIso else settings.iso
            val safeIso = rawIso.coerceIn(capabilities.isoRange.lower, capabilities.isoRange.upper)

            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeExposure)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, safeIso)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
        }

        // 4. Manual Focus Distance (Diopters)
        if (!settings.focusAuto && capabilities.minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            val safeFocus = settings.focusDistanceDiopters.coerceIn(0f, capabilities.minFocusDistance)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, safeFocus)
        } else {
            val afMode = if (settings.mode == CaptureMode.VIDEO_PRO) {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            } else {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
            builder.set(CaptureRequest.CONTROL_AF_MODE, afMode)
        }

        // 5. Manual Kelvin White Balance (2000K..10000K)
        if (!settings.wbAuto && capabilities.supportsManualPostProcessing) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
            )
            builder.set(
                CaptureRequest.COLOR_CORRECTION_GAINS,
                ColorAndTonemapUtils.kelvinToRggbChannelVector(settings.kelvinWb)
            )
            builder.set(
                CaptureRequest.COLOR_CORRECTION_TRANSFORM,
                ColorAndTonemapUtils.IDENTITY_COLOR_TRANSFORM
            )
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(
                CaptureRequest.COLOR_CORRECTION_MODE,
                CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY
            )
        }

        return builder
    }

    private val repeatingCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val now = System.currentTimeMillis()
            if (now - lastTelemetryTimestampMs.get() < TELEMETRY_INTERVAL_MS) return
            lastTelemetryTimestampMs.set(now)

            val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastMeteredExposureNs
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastMeteredIso
            val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: lastMeteredFocusDiopters
            if (settings.shutterAuto) lastMeteredExposureNs = expNs
            if (settings.isoAuto) lastMeteredIso = iso
            if (settings.focusAuto) lastMeteredFocusDiopters = focus

            val afState = when (result.get(CaptureResult.CONTROL_AF_STATE)) {
                CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
                CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED -> "LOCK"
                CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN,
                CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN -> "SCAN"
                else -> if (settings.focusAuto) "AF" else "MF"
            }

            val oisMode = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
            val oisActive = oisMode == CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            val tonemapMode = result.get(CaptureResult.TONEMAP_MODE)
            val logActive = tonemapMode == CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE && settings.flatLogEnabled

            val pipelineTag = when (settings.mode) {
                CaptureMode.PHOTO_RAW -> when {
                    capabilities.isFrontFacing -> "FRONT CLEAN NR"
                    settings.rawDngEnabled && capabilities.supportsRawSensor -> "NR OFF • EDGE OFF"
                    else -> "JPG CLEAN NR"
                }
                CaptureMode.VIDEO_PRO -> when {
                    capabilities.isFrontFacing && settings.flatLogEnabled -> "FRONT LOG • CLEAN NR"
                    capabilities.isFrontFacing -> "FRONT CLEAN NR"
                    settings.flatLogEnabled && settings.videoCleanDenoiseEnabled -> "LOG • CLEAN NR"
                    settings.flatLogEnabled -> "LOG • NR MIN"
                    else -> "HQ CLARITY • NR HQ"
                }
            }

            val effectiveFps = getEffectiveVideoFps()
            val videoProfileTag = if (isRecording.get()) {
                activeVideoCodecLabel
            } else {
                val codecPrefix = if (capabilities.supportsHevcMain10) "HEVC 10-BIT" else "HEVC"
                "$codecPrefix • ${effectiveFps}P • ${minOf(120, capabilities.maxHevcBitrateMbps)}M"
            }

            listener.onTelemetryUpdated(
                LiveTelemetry(
                    exposureTimeNs = expNs,
                    iso = iso,
                    focusDistanceDiopters = focus,
                    afStateLabel = afState,
                    oisActive = oisActive,
                    logCurveActive = logActive,
                    activePipelineTag = pipelineTag,
                    activeVideoProfileTag = videoProfileTag,
                    previewSize = activePreviewSize
                )
            )
        }
    }

    private fun getEffectiveVideoFps(): Int {
        recordingActualFps?.let { return it }
        val wants60 = settings.mode == CaptureMode.VIDEO_PRO &&
            settings.videoResolution == VideoResolution.UHD_4K &&
            settings.videoFrameRate == VideoFrameRate.FPS_60 &&
            capabilities.supports4k60 &&
            capabilities.videoFpsRange60 != null
        return if (wants60) 60 else 30
    }

    private fun setupPhotoReaders() {
        val jpegSize = capabilities.jpegSize
        jpegImageReader = ImageReader.newInstance(
            jpegSize.width,
            jpegSize.height,
            ImageFormat.JPEG,
            3
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                val targetIo = ioHandler
                if (targetIo != null) {
                    targetIo.post { saveJpegImage(image) }
                } else {
                    image.close()
                }
            }, cameraHandler)
        }

        if (settings.rawDngEnabled && capabilities.supportsRawSensor) {
            val rawSize = capabilities.rawSize
            rawImageReader = ImageReader.newInstance(
                rawSize.width,
                rawSize.height,
                ImageFormat.RAW_SENSOR,
                3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val ts = image.timestamp
                    val entry = pendingRawCaptures.computeIfAbsent(ts) { PendingRawCapture() }
                    synchronized(entry) {
                        entry.image = image
                        maybeSavePairedDng(ts, entry)
                    }
                }, cameraHandler)
            }
        }
    }

    private fun setupPeakingReader(previewSize: Size) {
        val chosenSize = chooseOptimalPeakingYuvSize(previewSize)
        peakingImageReader = ImageReader.newInstance(
            chosenSize.width,
            chosenSize.height,
            ImageFormat.YUV_420_888,
            2
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (!settings.focusPeakingEnabled || now - lastPeakingTimestampMs.get() < PEAKING_INTERVAL_MS) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                lastPeakingTimestampMs.set(now)
                try {
                    val frame = focusPeakingAnalyzer.analyze(
                        image = image,
                        threshold = settings.peakingThreshold,
                        peakingArgb = settings.peakingColor.argb,
                        rotationDegrees = capabilities.sensorOrientation,
                        isMirrored = capabilities.isFrontFacing
                    )
                    listener.onPeakingFrameReady(frame)
                } catch (e: Exception) {
                    Log.w(TAG, "Focus peaking frame skipped: ${e.message}")
                } finally {
                    image.close()
                }
            }, ioHandler ?: cameraHandler)
        }
    }

    private fun saveJpegImage(image: Image) {
        try {
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)

            val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val filename = "OPTIX_$ts.jpg"

            val savedUri = writeImageBytesToMediaStore(
                bytes = bytes,
                displayName = filename,
                mimeType = "image/jpeg"
            )
            if (savedUri != null) {
                lastSavedJpegUri = savedUri
            }
            val width = image.width
            val height = image.height
            val rawPending = settings.rawDngEnabled && capabilities.supportsRawSensor
            if (!rawPending) {
                isStillCapturing.set(false)
            }
            if (savedUri != null) {
                val summary = if (rawPending) {
                    "RAW DNG + JPG 100 (${width}×${height})"
                } else {
                    "JPG 100 (${width}×${height})"
                }
                listener.onStillCaptureCompleted(
                    CapturedMediaItem(
                        uri = savedUri,
                        displayName = filename,
                        mimeType = "image/jpeg",
                        summary = summary,
                        thumbnailUri = savedUri
                    ),
                    if (rawPending) "Captured JPEG 100 — writing RAW DNG..." else "Saved $summary"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed saving JPEG", e)
            if (!settings.rawDngEnabled) isStillCapturing.set(false)
            listener.onStillCaptureCompleted(null, "JPEG save error: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun maybeSavePairedDng(timestamp: Long, entry: PendingRawCapture) {
        val rawImage = entry.image ?: return
        val captureResult = entry.result ?: return
        pendingRawCaptures.remove(timestamp)

        val chars = currentCharacteristics
        val targetIo = ioHandler
        if (chars == null || targetIo == null) {
            rawImage.close()
            isStillCapturing.set(false)
            return
        }

        targetIo.post {
            try {
                val ts = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
                val filename = "OPTIX_RAW_$ts.dng"
                val savedUri = writeDngToMediaStore(chars, captureResult, rawImage, filename)
                val summary = "RAW DNG (${rawImage.width}×${rawImage.height}) + JPG 100"
                isStillCapturing.set(false)
                if (savedUri != null) {
                    listener.onStillCaptureCompleted(
                        CapturedMediaItem(
                            uri = savedUri,
                            displayName = filename,
                            mimeType = "image/x-adobe-dng",
                            summary = summary,
                            thumbnailUri = lastSavedJpegUri ?: savedUri
                        ),
                        "Saved $summary"
                    )
                } else {
                    listener.onStillCaptureCompleted(null, "RAW DNG write failed")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed writing DNG via DngCreator", e)
                isStillCapturing.set(false)
                listener.onStillCaptureCompleted(null, "DNG error: ${e.message}")
            } finally {
                rawImage.close()
            }
        }
    }

    private fun writeDngToMediaStore(
        characteristics: CameraCharacteristics,
        captureResult: TotalCaptureResult,
        rawImage: Image,
        displayName: String
    ): Uri? {
        val dngCreator = DngCreator(characteristics, captureResult)
        val exifOrientation = when (computeJpegOrientation()) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        dngCreator.setOrientation(exifOrientation)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/OptixRaw")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
                val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val uri = context.contentResolver.insert(collection, values) ?: return null
                try {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        dngCreator.writeImage(out, rawImage)
                    } ?: throw IllegalStateException("Null OutputStream for DNG URI")
                    val finish = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    context.contentResolver.update(uri, finish, null, null)
                    uri
                } catch (e: Exception) {
                    try {
                        context.contentResolver.delete(uri, null, null)
                    } catch (_: Exception) {
                    }
                    throw e
                }
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir
                val file = File(dir, displayName)
                FileOutputStream(file).use { out ->
                    dngCreator.writeImage(out, rawImage)
                }
                Uri.fromFile(file)
            }
        } finally {
            dngCreator.close()
        }
    }

    private fun writeImageBytesToMediaStore(
        bytes: ByteArray,
        displayName: String,
        mimeType: String
    ): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/OptixRaw")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = context.contentResolver.insert(collection, values) ?: return null
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(bytes)
                } ?: throw IllegalStateException("Null OutputStream for JPEG URI")
                val finish = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, finish, null, null)
                uri
            } catch (e: Exception) {
                try {
                    context.contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                throw e
            }
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir
            val file = File(dir, displayName)
            FileOutputStream(file).use { it.write(bytes) }
            Uri.fromFile(file)
        }
    }

    private fun selectOptimalCameraId(): String? {
        var bestId: String? = null
        var bestScore = -1
        for (id in systemCameraManager.cameraIdList) {
            val chars = try {
                systemCameraManager.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
            val level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: 0
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val hasRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val hasManual = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

            var score = 0
            if (facing == CameraCharacteristics.LENS_FACING_BACK) score += 100
            if (level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3) score += 50
            else if (level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL) score += 30
            if (hasRaw) score += 40
            if (hasManual) score += 20

            if (score > bestScore) {
                bestScore = score
                bestId = id
            }
        }
        return bestId
    }

    private fun probeSensorCapabilities(cameraId: String, chars: CameraCharacteristics): SensorCapabilities {
        val level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
            ?: CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED
        val levelName = when (level) {
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
            CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
            else -> "LEGACY"
        }

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val supportsManualPost = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING)
        val supportsBurst = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE)

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        val supportsOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val tonemapModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0)
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: IntArray(0)
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: IntArray(0)
        val hotPixelModes = chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: IntArray(0)
        val shadingModes = chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: IntArray(0)
        val antibandingModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: IntArray(0)
        val aberrationModes = chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: IntArray(0)
        val supportsContrastCurve = tonemapModes.contains(CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
        val maxCurvePoints = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 64

        val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSizes = streamMap?.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList().orEmpty()
        val jpegSizes = streamMap?.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
        val videoSizes = streamMap?.getOutputSizes(MediaCodec::class.java)?.toList().orEmpty()

        val chosenRaw = pickPreferredSize(rawSizes, PREFERRED_STILL_W, PREFERRED_STILL_H)
            ?: Size(PREFERRED_STILL_W, PREFERRED_STILL_H)
        val chosenJpeg = pickPreferredSize(jpegSizes, PREFERRED_STILL_W, PREFERRED_STILL_H)
            ?: Size(PREFERRED_STILL_W, PREFERRED_STILL_H)
        val chosen4k = pickPreferredSize(videoSizes, 3840, 2160) ?: Size(1920, 1080)
        val chosenOpenGate = pickPreferredSize(videoSizes, 4096, 3072) ?: chosen4k

        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(100_000L, 500_000_000L)
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            ?: Range(50, 6400)
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 5.4f

        val supportsHlg10 = if (!isFront && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
            if (profiles?.supportedProfiles?.contains(DynamicRangeProfiles.HLG10) == true) {
                val constraints = profiles.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10)
                constraints.isEmpty() || constraints.contains(DynamicRangeProfiles.STANDARD)
            } else {
                false
            }
        } else {
            false
        }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList().orEmpty()
        val videoFpsRange = if (isFront) {
            // Flexible low-light FPS range on front camera lets AE extend shutter instead of spiking ISO
            fpsRanges.filter { it.upper == 30 && it.lower in 10..24 }.minByOrNull { abs(it.lower - 15) }
                ?: fpsRanges.filter { it.upper == 30 }.minByOrNull { it.lower }
                ?: fpsRanges.minByOrNull { abs(it.upper - 30) }
                ?: Range(15, 30)
        } else {
            fpsRanges.firstOrNull { it.lower == 30 && it.upper == 30 }
                ?: fpsRanges.filter { it.upper == 30 }.maxByOrNull { it.lower }
                ?: fpsRanges.minByOrNull { abs(it.upper - 30) }
                ?: Range(30, 30)
        }

        val videoFpsRange60 = fpsRanges.firstOrNull { it.lower == 60 && it.upper == 60 }
            ?: fpsRanges.filter { it.upper == 60 }.maxByOrNull { it.lower }
            ?: fpsRanges.filter { it.upper >= 60 }.minByOrNull { it.upper }

        val min4kFrameDurationNs = try {
            streamMap?.getOutputMinFrameDuration(MediaCodec::class.java, chosen4k) ?: 0L
        } catch (_: Exception) {
            0L
        }
        val sensorSupports4k60 = chosen4k.width >= 3840 &&
            videoFpsRange60 != null &&
            (min4kFrameDurationNs == 0L || min4kFrameDurationNs <= 17_500_000L)

        val hevcCaps = ProVideoRecorder.probeHevcCapabilities()
        val supports4k60 = sensorSupports4k60 && hevcCaps.supports4k60
        val lenses = discoverAvailableLenses()

        return SensorCapabilities(
            cameraId = cameraId,
            hardwareLevelName = levelName,
            isLevel3 = level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3,
            supportsRawSensor = supportsRaw && rawSizes.isNotEmpty(),
            supportsManualSensor = supportsManualSensor,
            supportsManualPostProcessing = supportsManualPost,
            supportsBurstCapture = supportsBurst,
            supportsOis = supportsOis,
            supportsTonemapContrastCurve = supportsContrastCurve,
            maxTonemapCurvePoints = maxCurvePoints,
            supportsHevcMain10 = hevcCaps.supportsMain10,
            supportsHlg10Stream = supportsHlg10,
            supports4k60 = supports4k60,
            maxHevcBitrateMbps = (hevcCaps.maxBitrateBps / 1_000_000).coerceAtLeast(20),
            rawSize = chosenRaw,
            jpegSize = chosenJpeg,
            video4kSize = chosen4k,
            videoOpenGateSize = chosenOpenGate,
            exposureTimeRangeNs = expRange,
            isoRange = isoRange,
            minFocusDistance = minFocusDist,
            sensorOrientation = orientation,
            isFrontFacing = isFront,
            focalLengthMm = focal,
            videoFpsRange = videoFpsRange,
            videoFpsRange60 = videoFpsRange60,
            availableNoiseReductionModes = nrModes.toSet(),
            availableEdgeModes = edgeModes.toSet(),
            availableTonemapModes = tonemapModes.toSet(),
            availableHotPixelModes = hotPixelModes.toSet(),
            availableShadingModes = shadingModes.toSet(),
            availableAntibandingModes = antibandingModes.toSet(),
            availableAberrationModes = aberrationModes.toSet(),
            availableLenses = lenses
        )
    }

    private fun discoverAvailableLenses(): List<CameraLensInfo> {
        val result = mutableListOf<CameraLensInfo>()
        for (id in systemCameraManager.cameraIdList) {
            val c = try {
                systemCameraManager.getCameraCharacteristics(id)
            } catch (_: Exception) {
                continue
            }
            val facing = c.get(CameraCharacteristics.LENS_FACING) ?: continue
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 4.0f
            val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: 0
            val levelTag = when (level) {
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "L3"
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
                else -> "LIM"
            }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val hasRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val isFront = facing == CameraCharacteristics.LENS_FACING_FRONT
            val label = if (isFront) {
                "FRONT"
            } else {
                String.format(Locale.US, "%.1fmm", focal)
            }
            result.add(
                CameraLensInfo(
                    cameraId = id,
                    label = label,
                    focalLengthMm = focal,
                    isFrontFacing = isFront,
                    hardwareLevelLabel = levelTag,
                    supportsRaw = hasRaw
                )
            )
        }
        return result
    }

    private fun pickPreferredSize(sizes: List<Size>, preferredW: Int, preferredH: Int): Size? {
        if (sizes.isEmpty()) return null
        sizes.firstOrNull { it.width == preferredW && it.height == preferredH }?.let { return it }
        val targetRatio = preferredW.toFloat() / preferredH.toFloat()
        return sizes.sortedWith(
            compareBy<Size> { abs((it.width.toFloat() / it.height.toFloat()) - targetRatio) > 0.08f }
                .thenByDescending { it.width.toLong() * it.height.toLong() }
        ).firstOrNull()
    }

    private fun chooseOptimalPreviewSize(targetAspect: Float): Size {
        val streamMap = currentCharacteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return Size(1920, 1440)
        val choices = streamMap.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
        if (choices.isEmpty()) return Size(1920, 1440)

        val capped = choices.filter { it.width <= 1920 && it.height <= 1440 }
        val basePool = capped.ifEmpty { choices }
        val pool = if (getEffectiveVideoFps() >= 60) {
            basePool.filter { size ->
                val minDur = try {
                    streamMap.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
                } catch (_: Exception) {
                    0L
                }
                minDur == 0L || minDur <= 17_500_000L
            }.ifEmpty { basePool }
        } else {
            basePool
        }
        return pool.minByOrNull { size ->
            val ratioDiff = abs((size.width.toFloat() / size.height.toFloat()) - targetAspect)
            val areaPenalty = abs(1920 * 1080 - size.width * size.height) / 10_000_000f
            ratioDiff * 10f + areaPenalty
        } ?: pool.first()
    }

    private fun chooseOptimalPeakingYuvSize(previewSize: Size): Size {
        val streamMap = currentCharacteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val yuvSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        if (yuvSizes.isEmpty()) return Size(PEAKING_MAX_W, PEAKING_MAX_H)

        val targetAspect = previewSize.width.toFloat() / previewSize.height.toFloat().coerceAtLeast(1f)
        val smallPool = yuvSizes.filter { it.width in 160..640 }.ifEmpty { yuvSizes }
        return smallPool.minByOrNull { size ->
            val ratioDiff = abs((size.width.toFloat() / size.height.toFloat()) - targetAspect)
            val widthDiff = abs(size.width - PEAKING_MAX_W) / 640f
            ratioDiff * 6f + widthDiff
        } ?: Size(PEAKING_MAX_W, PEAKING_MAX_H)
    }

    private fun computeJpegOrientation(): Int {
        val deviceDegrees = when (displayRotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        val sensorOrientation = capabilities.sensorOrientation
        return if (capabilities.isFrontFacing) {
            (sensorOrientation + deviceDegrees) % 360
        } else {
            (sensorOrientation - deviceDegrees + 360) % 360
        }
    }

    private fun closeSessionOnly() {
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null
    }

    private fun closeStillReaders() {
        try {
            rawImageReader?.close()
        } catch (_: Exception) {
        }
        rawImageReader = null
        try {
            jpegImageReader?.close()
        } catch (_: Exception) {
        }
        jpegImageReader = null
    }

    private fun closeAllReaders() {
        closeStillReaders()
        try {
            peakingImageReader?.close()
        } catch (_: Exception) {
        }
        peakingImageReader = null
    }

    private fun clearPendingRawCaptures() {
        for ((_, pending) in pendingRawCaptures) {
            synchronized(pending) {
                try {
                    pending.image?.close()
                } catch (_: Exception) {
                }
                pending.image = null
            }
        }
        pendingRawCaptures.clear()
        if (isStillCapturing.getAndSet(false)) {
            listener.onStillCaptureCompleted(null, "Still capture cancelled")
        }
    }

    private fun ensureBackgroundThreads() {
        if (cameraThread == null) {
            cameraThread = HandlerThread("OptixCameraThread").apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        if (ioThread == null) {
            ioThread = HandlerThread("OptixMediaIoThread").apply { start() }
            ioHandler = Handler(ioThread!!.looper)
        }
    }

    private fun stopBackgroundThreads() {
        cameraThread?.quitSafely()
        try {
            cameraThread?.join(500)
        } catch (_: InterruptedException) {
        }
        cameraThread = null
        cameraHandler = null

        ioThread?.quitSafely()
        try {
            ioThread?.join(500)
        } catch (_: InterruptedException) {
        }
        ioThread = null
        ioHandler = null
    }

    private fun safeReleaseLock() {
        if (cameraOpenCloseLock.availablePermits() == 0) {
            cameraOpenCloseLock.release()
        }
    }
}
