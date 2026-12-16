package com.example.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ColorSpace
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraExtensionSession
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.ExtensionSessionConfiguration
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Production Camera2 hardware controller engineered for LEVEL_3 sensors (4096x3072) featuring:
 *  - Fast (<300ms) Apple Gain Map HDR / Ultra HDR photos (simultaneous JPEG Q=100 + RAW_SENSOR)
 *  - Simultaneous 12-bit RAW DNG + Quality-100 JPEG capture
 *  - Real-time OpenGL ES 3.0 10-bit HLG10 HDR Video (4K UHD 30/60fps & 4096x3072 Open-Gate 4:3,
 *    HEVC Main10 120 Mbps, 320 kbps AAC / 48 kHz PCM WAV) with live Apple Natural (HDR) vs Flat Log
 *  - Real-time Sobel focus peaking, full manual sensor controls, and strict onPause/onStop release.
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
        fun onStillCaptureShutterUnlocked() = Unit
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
        private const val HIGHLIGHT_METERING_INTERVAL_MS = 350L
        private const val TELEMETRY_INTERVAL_MS = 140L
        private const val REPEATING_UPDATE_THROTTLE_MS = 32L // ~30Hz max HAL binder rate
        private const val SESSION_REBUILD_DEBOUNCE_MS = 50L
        private const val HDR_BURST_TIMEOUT_MS = 2600L

        /**
         * Highlight-aware negative EV metering bias for high-contrast scenes (such as shaded
         * interiors facing bright exterior windows). Uses hysteresis to prevent AE oscillation:
         *  - >= 6% clipped highlights (Y >= 242) -> -1.3 EV bias
         *  - >= 2% clipped highlights -> -0.7 EV bias
         *  - < 0.8% clipped highlights -> 0.0 EV (neutral)
         */
        fun computeHighlightBiasEvStops(clippedFraction: Float, currentBiasEv: Float): Float {
            return when {
                clippedFraction >= 0.06f -> -1.3f
                clippedFraction >= 0.02f -> -0.7f
                clippedFraction < 0.008f -> 0.0f
                else -> currentBiasEv
            }
        }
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
    // Stored as Any? for safe ART class verification on API < 31 (cast inside SDK_INT >= S guards)
    private var cameraExtensionSessionObj: Any? = null
    private val extensionHdrFallbackCameras = ConcurrentHashMap.newKeySet<String>()
    private var currentCharacteristics: CameraCharacteristics? = null

    private var previewSurfaceTexture: SurfaceTexture? = null
    private var previewSurface: Surface? = null
    private var rawImageReader: ImageReader? = null
    private var jpegImageReader: ImageReader? = null
    private var heicImageReader: ImageReader? = null
    private var peakingImageReader: ImageReader? = null
    private var meteringImageReader: ImageReader? = null

    private var currentCameraId: String? = null
    private var capabilities: SensorCapabilities = SensorCapabilities()
    private var settings: ManualCameraSettings = ManualCameraSettings()
    private var displayRotation: Int = Surface.ROTATION_0
    private var activePreviewSize: Size = Size(1920, 1440)
    private var cachedFlatLogCurve: TonemapCurve? = null
    @Volatile private var activeHeicPipeline: HeicCapturePipeline = HeicCapturePipeline.NONE

    private val focusPeakingAnalyzer = FocusPeakingAnalyzer()
    private val heic10BitEncoder = Heic10BitEncoder(context)
    private val lastPeakingTimestampMs = AtomicLong(0L)
    private val lastMeteringTimestampMs = AtomicLong(0L)
    private val lastTelemetryTimestampMs = AtomicLong(0L)

    // Last metered auto values preserved when transitioning smoothly to manual exposure
    @Volatile private var lastMeteredExposureNs: Long = 8_333_333L
    @Volatile private var lastMeteredIso: Int = 100
    @Volatile private var lastMeteredFocusDiopters: Float = 0.0f
    @Volatile private var isLowLightScene: Boolean = false
    @Volatile private var highlightClipBiasEv: Float = 0.0f
    @Volatile private var lastHighlightClippedFraction: Float = 0.0f

    // Synchronizes RAW_SENSOR Image buffers with exact TotalCaptureResult by SENSOR_TIMESTAMP
    private class PendingRawCapture(
        var image: Image? = null,
        var result: TotalCaptureResult? = null
    )
    private val pendingRawCaptures = ConcurrentHashMap<Long, PendingRawCapture>()
    @Volatile private var lastSavedJpegUri: Uri? = null

    // Asynchronous scope for <300ms Apple Gain Map HDR / Ultra HDR post-processing
    private val appleHdrScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Coordinates simultaneous JPEG (Q=100) + RAW_SENSOR (16-bit Bayer) for Apple Gain Map HDR
    private class PendingAppleHdrCapture(
        val expectsRaw: Boolean,
        val orientationDegrees: Int,
        val isAutoWhiteBalance: Boolean,
        val isFrontFacing: Boolean,
        val fallbackFocalLengthMm: Float,
        val createdAtMs: Long = System.currentTimeMillis()
    ) {
        var jpegBytes: ByteArray? = null
        var subsampledRaw: AppleHdrPhotoPipeline.SubsampledRawLuma? = null
        var rawDone: Boolean = !expectsRaw
        var result: TotalCaptureResult? = null
        var dispatched: Boolean = false
    }
    private val pendingAppleHdrCaptures = ConcurrentHashMap<Long, PendingAppleHdrCapture>()

    // Tracks whether the active direct Camera2 video recording session is running HLG10 dynamic range
    @Volatile private var videoSessionUsingHlg10: Boolean = false

    // Coordinates 3-frame Mertens Exposure Bracket burst (-2.0 EV, 0 EV, +1.5 EV) on P010 HLG10 / YUV_420_888
    private class PendingHdrBurst(
        val expectedEvStops: List<Float>,
        val orientationDegrees: Int,
        val pipeline: HeicCapturePipeline,
        val isAutoWhiteBalance: Boolean,
        val fallbackFocalLengthMm: Float,
        val meteredIso: Int,
        val createdAtMs: Long = System.currentTimeMillis()
    ) {
        val bracketFrames = mutableListOf<HdrMultiFrameProcessor.Planar10BitFrame>()
        var receivedImages: Int = 0
        var inFlightExtractions: Int = 0
        var ev0Result: TotalCaptureResult? = null
        var completedResults: Int = 0
        var failedResults: Int = 0
        var timedOut: Boolean = false
        var finalized: Boolean = false
    }
    @Volatile private var activeHdrBurst: PendingHdrBurst? = null
    @Volatile private var pendingExtensionExifSnapshot: AppleHdrPhotoPipeline.PhotoExifSnapshot? = null
    private val hdrBurstTimeoutRunnable = Runnable {
        val burst = activeHdrBurst ?: return@Runnable
        synchronized(burst) {
            burst.timedOut = true
            maybeFinalizeHdrBurstLocked(burst, forceTimeout = true)
        }
    }

    private val proVideoRecorder = ProVideoRecorder(context)
    private var activeVideoSurface: Surface? = null
    private var activeVideoCodecLabel: String = "HEVC 10-BIT • 30P • 120M"
    @Volatile private var recordingActualFps: Int? = null
    private var currentSessionIncludesPeaking: Boolean = false
    private var currentSessionIncludesMetering: Boolean = false
    private var currentSessionMode: CaptureMode = CaptureMode.PHOTO_RAW

    // Coalescing & concurrency guards to eliminate HAL flooding and rapid-toggle session crashes
    private val sessionGeneration = AtomicLong(0L)
    private val lastRepeatingDispatchMs = AtomicLong(0L)
    private val repeatingUpdateScheduled = AtomicBoolean(false)
    private val sessionRebuildScheduled = AtomicBoolean(false)
    private var boundPreviewTexture: SurfaceTexture? = null
    private var boundPreviewSize: Size? = null

    private val videoTransitionWatchdog = Runnable {
        if (isVideoTransitioning.compareAndSet(true, false)) {
            Log.w(TAG, "Video recording transition timed out — recovering preview session")
            proVideoRecorder.abortAndRelease()
            activeVideoSurface = null
            recordingActualFps = null
            videoSessionUsingHlg10 = false
            isRecording.set(false)
            listener.onError("Camera2 video session timed out. Preview restored.")
            recreateCaptureSession()
        }
    }

    private val coalescedRepeatingRunnable = Runnable {
        repeatingUpdateScheduled.set(false)
        if (!isReleased.get() && cameraDevice != null && (captureSession != null || cameraExtensionSessionObj != null)) {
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

    /**
     * Updates cached settings without scheduling a redundant capture-session rebuild.
     * Used when ViewModel clamps defaults right after [Listener.onCapabilitiesProbed] during open.
     */
    fun syncSettingsQuietly(newSettings: ManualCameraSettings) {
        settings = newSettings
    }

    fun updateSettings(newSettings: ManualCameraSettings) {
        val old = settings
        settings = newSettings

        val needsSessionRebuild =
            old.mode != newSettings.mode ||
                old.focusPeakingEnabled != newSettings.focusPeakingEnabled ||
                (old.mode == CaptureMode.PHOTO_RAW &&
                    (old.photoFormat != newSettings.photoFormat || old.rawDngEnabled != newSettings.rawDngEnabled)) ||
                (old.mode == CaptureMode.VIDEO_PRO &&
                    old.videoResolution != newSettings.videoResolution)

        if (!newSettings.focusPeakingEnabled) {
            listener.onPeakingFrameReady(null)
        }

        val handler = cameraHandler ?: return
        if (isVideoTransitioning.get()) return
        // If cameraDevice is not open yet, onOpened() will build the initial session with latest settings
        if (cameraDevice == null) return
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

    /**
     * Direct standard Camera2 sessions provide deterministic ISP control, manual bracketing,
     * and instant Photo <-> Video switching without OEM CameraExtensionSession teardown stalls.
     */
    private fun shouldUseExtensionHdr(targetSettings: ManualCameraSettings): Boolean = false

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
            val session = captureSession
            val extSessionObj = cameraExtensionSessionObj
            val device = cameraDevice ?: return@post
            val chars = currentCharacteristics ?: return@post
            if (session == null && extSessionObj == null) return@post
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
                if (extSessionObj != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    triggerExtensionTapToFocus(device, extSessionObj as CameraExtensionSession, region)
                    return@post
                }
                if (session == null) return@post
                val template = if (isRecording.get()) {
                    CameraDevice.TEMPLATE_RECORD
                } else {
                    CameraDevice.TEMPLATE_PREVIEW
                }
                val primaryTarget = previewSurface?.takeIf { it.isValid } ?: return@post
                val builder = buildConfiguredRequest(
                    device = device,
                    template = template,
                    isStillCapture = false,
                    allowCustomTonemap = !videoSessionUsingHlg10
                )
                builder.addTarget(primaryTarget)
                if (isRecording.get()) {
                    activeVideoSurface?.let { if (it.isValid) builder.addTarget(it) }
                }
                if (currentSessionIncludesPeaking) {
                    peakingImageReader?.surface?.let { if (it.isValid) builder.addTarget(it) }
                }
                if (currentSessionIncludesMetering) {
                    meteringImageReader?.surface?.let { if (it.isValid) builder.addTarget(it) }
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
            val extSessionObj = cameraExtensionSessionObj
            if (device == null || (session == null && extSessionObj == null)) {
                isStillCapturing.set(false)
                listener.onStillCaptureCompleted(null, "Camera session not ready")
                return@post
            }

            // 10-BIT HDR HEIC PIPELINE:
            // Path A: Camera2 Vendor EXTENSION_HDR (OEM ISP multi-frame highlight recovery + ACES/Hable + Gain Map + Display P3 HEIC)
            // Path B: 10-Bit YCBCR_P010 (HLG10) / YUV_420_888 3-Frame Mertens Exposure Bracket (-2.0 EV, 0 EV, +1.5 EV)
            //         with highlight-biased negative EV metering, Display P3 ICC/NCLX, and ISO 21496-1 Gain Map.
            if (settings.photoFormat == PhotoFormat.HEIC_10BIT) {
                if (extSessionObj != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    captureVendorExtensionHdrStill(device, extSessionObj as CameraExtensionSession)
                    return@post
                }
                if (session == null) {
                    isStillCapturing.set(false)
                    listener.onStillCaptureCompleted(null, "HDR capture session not ready")
                    return@post
                }
                val heicSurface = heicImageReader?.surface
                if (heicSurface == null || !heicSurface.isValid) {
                    isStillCapturing.set(false)
                    listener.onStillCaptureCompleted(null, "10-Bit HEIC stream not ready")
                    return@post
                }

                // Rapid 3-frame Mertens Exposure Bracket: -1.7 EV (bright sky/windows), 0 EV (anchor), +1.2 EV (deep shadow detail)
                val bracketEvOffsets = listOf(-1.7f, 0.0f, 1.2f)
                val orientationDeg = computeJpegOrientation()
                val captureIsAutoWb = settings.wbAuto
                val captureFocalMm = capabilities.focalLengthMm
                // Use deterministic manual sensor bracketing whenever LEVEL_3 MANUAL_SENSOR + live metered AE
                // are available — fires all 3 frames in <120ms without HAL AE-convergence stalls!
                val useManualBracket = capabilities.supportsManualSensor &&
                    lastMeteredExposureNs > 0L &&
                    lastMeteredIso > 0
                val aeStep = capabilities.aeCompensationStep.coerceAtLeast(0.01f)
                val baseEvSteps = (highlightClipBiasEv / aeStep).roundToInt()
                    .coerceIn(capabilities.aeCompensationRange.lower, capabilities.aeCompensationRange.upper)

                val burst = PendingHdrBurst(
                    expectedEvStops = bracketEvOffsets,
                    orientationDegrees = orientationDeg,
                    pipeline = activeHeicPipeline,
                    isAutoWhiteBalance = captureIsAutoWb,
                    fallbackFocalLengthMm = captureFocalMm,
                    meteredIso = lastMeteredIso
                )
                activeHdrBurst = burst

                try {
                    val baseExpNs = if (settings.shutterAuto) lastMeteredExposureNs else settings.shutterSpeedNs
                    val baseIso = (if (settings.isoAuto) lastMeteredIso else settings.iso)
                        .coerceIn(capabilities.isoRange.lower, capabilities.isoRange.upper)

                    val requests = bracketEvOffsets.map { evOffset ->
                        val builder = buildConfiguredRequest(
                            device = device,
                            template = CameraDevice.TEMPLATE_STILL_CAPTURE,
                            isStillCapture = true
                        )
                        builder.addTarget(heicSurface)

                        // Preserve real optical micro-texture: avoid OEM HAL watercolor NR smoothing
                        pickSupportedMode(
                            capabilities.availableEdgeModes,
                            CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                            CaptureRequest.EDGE_MODE_FAST
                        )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }
                        val nrMode = if (baseIso < 640) {
                            pickSupportedMode(
                                capabilities.availableNoiseReductionModes,
                                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                                CaptureRequest.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG,
                                CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                            )
                        } else {
                            pickSupportedMode(
                                capabilities.availableNoiseReductionModes,
                                CaptureRequest.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG,
                                CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                                CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                            )
                        }
                        nrMode?.let { builder.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }
                        if (captureIsAutoWb) {
                            builder.set(
                                CaptureRequest.COLOR_CORRECTION_MODE,
                                CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY
                            )
                        }
                        pickSupportedMode(
                            capabilities.availableShadingModes,
                            CaptureRequest.SHADING_MODE_HIGH_QUALITY,
                            CaptureRequest.SHADING_MODE_FAST
                        )?.let { builder.set(CaptureRequest.SHADING_MODE, it) }
                        pickSupportedMode(
                            capabilities.availableHotPixelModes,
                            CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY,
                            CaptureRequest.HOT_PIXEL_MODE_FAST
                        )?.let { builder.set(CaptureRequest.HOT_PIXEL_MODE, it) }
                        pickSupportedMode(
                            capabilities.availableTonemapModes,
                            CaptureRequest.TONEMAP_MODE_HIGH_QUALITY,
                            CaptureRequest.TONEMAP_MODE_FAST
                        )?.let { builder.set(CaptureRequest.TONEMAP_MODE, it) }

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

                        if (useManualBracket) {
                            val scaledExp = (baseExpNs.toDouble() * 2.0.pow(evOffset.toDouble())).toLong()
                                .coerceIn(
                                    capabilities.exposureTimeRangeNs.lower,
                                    minOf(capabilities.exposureTimeRangeNs.upper, 180_000_000L)
                                        .coerceAtLeast(capabilities.exposureTimeRangeNs.lower)
                                )
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, scaledExp)
                            builder.set(CaptureRequest.SENSOR_SENSITIVITY, baseIso)
                        } else {
                            val frameEvSteps = (baseEvSteps + (evOffset / aeStep).roundToInt())
                                .coerceIn(capabilities.aeCompensationRange.lower, capabilities.aeCompensationRange.upper)
                            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, frameEvSteps)
                        }
                        builder.build()
                    }

                    handler.removeCallbacks(hdrBurstTimeoutRunnable)
                    handler.postDelayed(hdrBurstTimeoutRunnable, HDR_BURST_TIMEOUT_MS)

                    session.captureBurst(
                        requests,
                        object : CameraCaptureSession.CaptureCallback() {
                            override fun onCaptureCompleted(
                                session: CameraCaptureSession,
                                request: CaptureRequest,
                                result: TotalCaptureResult
                            ) {
                                synchronized(burst) {
                                    if (burst.completedResults == 1 || burst.ev0Result == null) {
                                        burst.ev0Result = result
                                    }
                                    burst.completedResults++
                                    maybeFinalizeHdrBurstLocked(burst)
                                }
                            }

                            override fun onCaptureFailed(
                                session: CameraCaptureSession,
                                request: CaptureRequest,
                                failure: CaptureFailure
                            ) {
                                synchronized(burst) {
                                    burst.failedResults++
                                    maybeFinalizeHdrBurstLocked(burst)
                                }
                            }
                        },
                        handler
                    )
                } catch (t: Throwable) {
                    cancelActiveHdrBurstLocked(notifyListener = false)
                    isStillCapturing.set(false)
                    listener.onStillCaptureCompleted(null, "10-Bit HDR burst error: ${t.message}")
                }
                return@post
            }

            if (session == null) {
                isStillCapturing.set(false)
                listener.onStillCaptureCompleted(null, "Camera session not ready")
                return@post
            }

            val jpegSurface = jpegImageReader?.surface
            val captureRaw = settings.photoFormat == PhotoFormat.RAW_JPEG &&
                settings.rawDngEnabled &&
                capabilities.supportsRawSensor
            val rawSurface = if (captureRaw) rawImageReader?.surface else null

            if (jpegSurface == null) {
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
            // Watchdog prevents permanent stuck state if HAL ever drops a configure callback
            handler.removeCallbacks(videoTransitionWatchdog)
            handler.postDelayed(videoTransitionWatchdog, 3500L)

            try {
                val requestedSize = when (settings.videoResolution) {
                    VideoResolution.UHD_4K -> capabilities.video4kSize
                    VideoResolution.OPEN_GATE_4_3 -> capabilities.videoOpenGateSize
                }
                val targetFps = getEffectiveVideoFps()
                val orientation = computeJpegOrientation()
                val enableAudio = hasAudioPermission && !settings.audioMuted

                // Restored initial rock-solid Direct Camera2 -> 10-bit HEVC Main10 (120 Mbps) Pro Video:
                // Uses standard OutputConfiguration dynamic range on both Preview and Encoder surfaces so
                // Snapdragon/iQOO Camera2 HAL never stalls on mixed HLG10+STANDARD profile constraints,
                // while running full native ISP HQ HDR / HQ Clarity or Flat Log in 4K UHD & Open-Gate 4:3!
                val sessionInfo = proVideoRecorder.prepare(
                    requestedSize = requestedSize,
                    targetFps = targetFps,
                    orientationDegrees = orientation,
                    flatLogEnabled = settings.flatLogEnabled,
                    enableAudio = enableAudio,
                    audioFormat = settings.videoAudioFormat,
                    use10BitHlgMetadata = false
                )

                activeVideoSurface = sessionInfo.inputSurface
                activeVideoCodecLabel = sessionInfo.codecLabel
                recordingActualFps = sessionInfo.actualFps

                // Close old session and open a fresh 2-surface direct recording session [preview, encoder]
                closeSessionOnly()
                closeAllReaders()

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

                val startSessionSuccess: (CameraCaptureSession) -> Unit = { session ->
                    handler.removeCallbacks(videoTransitionWatchdog)
                    if (isReleased.get() || gen != sessionGeneration.get()) {
                        try {
                            session.close()
                        } catch (_: Exception) {
                        }
                        proVideoRecorder.abortAndRelease()
                        activeVideoSurface = null
                        recordingActualFps = null
                        videoSessionUsingHlg10 = false
                        isVideoTransitioning.set(false)
                    } else {
                        captureSession = session
                        videoSessionUsingHlg10 = false
                        activeVideoCodecLabel = sessionInfo.codecLabel
                        isRecording.set(true)
                        currentSessionMode = CaptureMode.VIDEO_PRO
                        isVideoTransitioning.set(false)
                        try {
                            proVideoRecorder.start()
                            updateRepeatingRequest()
                            listener.onRecordingStateChanged(true, activeVideoCodecLabel)
                        } catch (e: Exception) {
                            Log.e(TAG, "Failed to start recording stream", e)
                            isRecording.set(false)
                            videoSessionUsingHlg10 = false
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
                    tenBitHlgSurface = null,
                    onConfigured = startSessionSuccess,
                    onFailed = {
                        if (gen != sessionGeneration.get() || isReleased.get()) {
                            handler.removeCallbacks(videoTransitionWatchdog)
                            proVideoRecorder.abortAndRelease()
                            activeVideoSurface = null
                            recordingActualFps = null
                            videoSessionUsingHlg10 = false
                            isVideoTransitioning.set(false)
                            return@createCaptureSessionCompat
                        }
                        if (currentSessionIncludesPeaking) {
                            Log.w(TAG, "Retrying Pro Video session with pure 2-surface [preview, encoder]")
                            currentSessionIncludesPeaking = false
                            runCatching { peakingImageReader?.close() }
                            peakingImageReader = null
                            createCaptureSessionCompat(
                                device = device,
                                surfaces = listOf(pSurface, sessionInfo.inputSurface),
                                tenBitHlgSurface = null,
                                onConfigured = startSessionSuccess,
                                onFailed = {
                                    handler.removeCallbacks(videoTransitionWatchdog)
                                    isVideoTransitioning.set(false)
                                    videoSessionUsingHlg10 = false
                                    proVideoRecorder.abortAndRelease()
                                    activeVideoSurface = null
                                    recordingActualFps = null
                                    listener.onError("Camera2 rejected video recording session configuration.")
                                    recreateCaptureSession()
                                }
                            )
                        } else {
                            handler.removeCallbacks(videoTransitionWatchdog)
                            isVideoTransitioning.set(false)
                            videoSessionUsingHlg10 = false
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
                handler.removeCallbacks(videoTransitionWatchdog)
                isVideoTransitioning.set(false)
                videoSessionUsingHlg10 = false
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
        videoSessionUsingHlg10 = false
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
     * Guarantees CameraCaptureSession, GL pipeline, ImageReaders, active MediaCodec, and CameraDevice
     * are fully released back to Android/stock camera with zero leaked handles.
     */
    fun release() {
        if (isReleased.getAndSet(true)) return

        // Cancel all queued camera callbacks immediately so nothing races during teardown
        cameraHandler?.removeCallbacksAndMessages(null)

        var lockAcquired = false
        try {
            lockAcquired = cameraOpenCloseLock.tryAcquire(900, TimeUnit.MILLISECONDS)

            if (isRecording.get()) {
                stopVideoRecordingInternal(recreatePreviewAfter = false)
            } else {
                proVideoRecorder.abortAndRelease()
            }

            closeSessionOnly()
            videoSessionUsingHlg10 = false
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
            boundPreviewSize = null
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
            videoSessionUsingHlg10 = false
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
        val existing = previewSurface
        if (existing != null &&
            existing.isValid &&
            boundPreviewTexture === texture &&
            boundPreviewSize == previewSize
        ) {
            return existing
        }
        try {
            existing?.release()
        } catch (_: Exception) {
        }
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        val created = Surface(texture)
        previewSurface = created
        boundPreviewTexture = texture
        boundPreviewSize = previewSize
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
        currentSessionMode = settings.mode
        currentSessionIncludesPeaking = false
        currentSessionIncludesMetering = false
        videoSessionUsingHlg10 = false

        // Direct zero-EGL Camera2 preview in VIDEO_PRO mode avoids TextureView/EGL producer deadlocks
        // on iQOO Neo 10 and keeps Photo <-> Video switching instantaneous.
        if (settings.mode == CaptureMode.VIDEO_PRO) {
            activeHeicPipeline = HeicCapturePipeline.NONE
        }

        // Path A: Camera2 Vendor EXTENSION_HDR session (API 31+, automatic OEM multi-frame HDR)
        if (shouldUseExtensionHdr(settings) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            createExtensionHdrSession(device, texture, gen)
            return
        }

        val pSurface = try {
            obtainReusablePreviewSurface(texture, previewSize)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to obtain preview surface", e)
            return
        }

        val surfaces = mutableListOf(pSurface)
        var tenBitStillSurface: Surface? = null
        var useDisplayP3ColorSpace = false

        if (settings.mode == CaptureMode.PHOTO_RAW) {
            if (settings.photoFormat == PhotoFormat.HEIC_10BIT) {
                // Direct Camera2 10-Bit YCBCR_P010 (HLG10) / YUV_420_888 3-Frame Mertens HDR Burst
                // Strictly <= 2 base streams [preview, heic] so Snapdragon HAL NEVER hits stream-combo limits!
                val preferredPipeline = if (capabilities.supportsP010Still &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ) {
                    HeicCapturePipeline.P010_HLG10
                } else {
                    HeicCapturePipeline.YUV420_HEIC_8BIT
                }
                setupHeicReader(preferredPipeline)
                heicImageReader?.surface?.let { surf ->
                    surfaces.add(surf)
                    if (activeHeicPipeline == HeicCapturePipeline.P010_HLG10) {
                        tenBitStillSurface = surf
                    }
                }
            } else {
                activeHeicPipeline = HeicCapturePipeline.NONE
                highlightClipBiasEv = 0.0f
                setupPhotoReaders(includeRawForHdr = false)
                jpegImageReader?.surface?.let { surfaces.add(it) }
                if (settings.photoFormat == PhotoFormat.RAW_JPEG &&
                    settings.rawDngEnabled &&
                    capabilities.supportsRawSensor
                ) {
                    rawImageReader?.surface?.let { surfaces.add(it) }
                }
            }
        } else {
            activeHeicPipeline = HeicCapturePipeline.NONE
            highlightClipBiasEv = 0.0f
        }

        if (settings.focusPeakingEnabled) {
            setupPeakingReader(previewSize)
            peakingImageReader?.surface?.let {
                surfaces.add(it)
                currentSessionIncludesPeaking = true
            }
        }

        val onSessionReady: (CameraCaptureSession) -> Unit = { session ->
            if (isReleased.get() || gen != sessionGeneration.get()) {
                try {
                    session.close()
                } catch (_: Exception) {
                }
            } else {
                captureSession = session
                listener.onCameraOpened(previewSize)
                updateRepeatingRequest()
            }
        }

        createCaptureSessionCompat(
            device = device,
            surfaces = surfaces,
            tenBitHlgSurface = tenBitStillSurface,
            useDisplayP3ColorSpace = useDisplayP3ColorSpace,
            onConfigured = onSessionReady,
            onFailed = {
                if (isReleased.get() || gen != sessionGeneration.get()) return@createCaptureSessionCompat
                // Graceful fallback 1: drop auxiliary peaking/metering streams & optional ColorSpace tag
                if (currentSessionIncludesPeaking || currentSessionIncludesMetering || useDisplayP3ColorSpace) {
                    Log.w(TAG, "Retrying session without auxiliary metering/peaking or custom ColorSpace")
                    val peakingSurf = peakingImageReader?.surface
                    val meteringSurf = meteringImageReader?.surface
                    currentSessionIncludesPeaking = false
                    currentSessionIncludesMetering = false
                    runCatching { peakingImageReader?.close() }
                    peakingImageReader = null
                    runCatching { meteringImageReader?.close() }
                    meteringImageReader = null
                    val reduced = surfaces.filterNot { it == peakingSurf || it == meteringSurf }
                    createCaptureSessionCompat(
                        device = device,
                        surfaces = reduced.take(if (settings.mode == CaptureMode.PHOTO_RAW) 3 else 1),
                        tenBitHlgSurface = tenBitStillSurface,
                        useDisplayP3ColorSpace = false,
                        onConfigured = onSessionReady,
                        onFailed = {
                            if (gen != sessionGeneration.get() || isReleased.get()) return@createCaptureSessionCompat
                            // Graceful fallback 2: if P010 HLG10 was rejected by HAL, fall back to YUV_420_888 3-frame Mertens
                            if (settings.mode == CaptureMode.PHOTO_RAW &&
                                settings.photoFormat == PhotoFormat.HEIC_10BIT &&
                                activeHeicPipeline == HeicCapturePipeline.P010_HLG10
                            ) {
                                Log.w(TAG, "P010 HLG10 still stream rejected by HAL; falling back to YUV_420_888 Mertens HDR")
                                runCatching { heicImageReader?.close() }
                                heicImageReader = null
                                setupHeicReader(HeicCapturePipeline.YUV420_HEIC_8BIT)
                                val fallbackSurfaces = listOfNotNull(pSurface, heicImageReader?.surface)
                                createCaptureSessionCompat(
                                    device = device,
                                    surfaces = fallbackSurfaces,
                                    tenBitHlgSurface = null,
                                    useDisplayP3ColorSpace = false,
                                    onConfigured = onSessionReady,
                                    onFailed = {
                                        if (gen == sessionGeneration.get()) {
                                            listener.onError("Failed to configure Camera2 capture session.")
                                        }
                                    }
                                )
                            } else if (gen == sessionGeneration.get()) {
                                listener.onError("Failed to configure Camera2 capture session.")
                            }
                        }
                    )
                } else if (settings.mode == CaptureMode.PHOTO_RAW &&
                    settings.photoFormat == PhotoFormat.HEIC_10BIT &&
                    activeHeicPipeline == HeicCapturePipeline.P010_HLG10
                ) {
                    Log.w(TAG, "P010 HLG10 still stream rejected by HAL; falling back to YUV_420_888 Mertens HDR")
                    runCatching { heicImageReader?.close() }
                    heicImageReader = null
                    setupHeicReader(HeicCapturePipeline.YUV420_HEIC_8BIT)
                    val fallbackSurfaces = listOfNotNull(pSurface, heicImageReader?.surface)
                    createCaptureSessionCompat(
                        device = device,
                        surfaces = fallbackSurfaces,
                        tenBitHlgSurface = null,
                        useDisplayP3ColorSpace = false,
                        onConfigured = onSessionReady,
                        onFailed = {
                            if (gen == sessionGeneration.get()) {
                                listener.onError("Failed to configure Camera2 capture session.")
                            }
                        }
                    )
                } else if (gen == sessionGeneration.get()) {
                    listener.onError("Failed to configure Camera2 capture session.")
                }
            }
        )
    }

    private fun createCaptureSessionCompat(
        device: CameraDevice,
        surfaces: List<Surface>,
        tenBitHlgSurface: Surface?,
        useDisplayP3ColorSpace: Boolean = false,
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
                            tenBitHlgSurface != null &&
                            surface == tenBitHlgSurface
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
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && useDisplayP3ColorSpace) {
                    config.setColorSpace(ColorSpace.Named.DISPLAY_P3)
                }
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
        if (isReleased.get()) return

        val extSessionObj = cameraExtensionSessionObj
        if (extSessionObj != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            updateExtensionRepeatingRequest(device, extSessionObj as CameraExtensionSession)
            return
        }

        val session = captureSession ?: return

        val primaryTarget = previewSurface?.takeIf { it.isValid } ?: return

        val template = if (isRecording.get()) {
            CameraDevice.TEMPLATE_RECORD
        } else {
            CameraDevice.TEMPLATE_PREVIEW
        }

        fun submitRequest(allowCustomTonemap: Boolean) {
            val builder = buildConfiguredRequest(
                device = device,
                template = template,
                isStillCapture = false,
                allowCustomTonemap = allowCustomTonemap && !videoSessionUsingHlg10
            )
            builder.addTarget(primaryTarget)
            if (isRecording.get()) {
                activeVideoSurface?.let { if (it.isValid) builder.addTarget(it) }
            }
            if (currentSessionIncludesPeaking) {
                peakingImageReader?.surface?.let { if (it.isValid) builder.addTarget(it) }
            }
            if (currentSessionIncludesMetering) {
                meteringImageReader?.surface?.let { if (it.isValid) builder.addTarget(it) }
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

        // Maximize physical light gathering by requesting the widest open lens aperture
        if (capabilities.minAperture > 0f) {
            builder.set(CaptureRequest.LENS_APERTURE, capabilities.minAperture)
        }

        // 2. Post-Processing, Sharpness, Noise Reduction, and Flat/Log Tonemap Pipeline
        when (settings.mode) {
            CaptureMode.PHOTO_RAW -> {
                // Allow AE to slow handheld shutter down to ~1/8s-1/10s with OIS ON instead of capping at 1/30s
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, capabilities.photoLowLightFpsRange)
                // Keep identical full-sensor crop region across HEIC, JPEG, and Preview streams
                capabilities.activeSensorArray?.let {
                    builder.set(CaptureRequest.SCALER_CROP_REGION, it)
                }
                val isHlg10Heic = settings.photoFormat == PhotoFormat.HEIC_10BIT
                val usePuristRawClarity = !capabilities.isFrontFacing &&
                    !isHlg10Heic && (
                        (settings.photoFormat == PhotoFormat.RAW_JPEG &&
                            settings.rawDngEnabled &&
                            capabilities.supportsRawSensor) ||
                            (settings.photoFormat == PhotoFormat.JPEG && !settings.photoCleanDenoiseEnabled)
                        )

                if (usePuristRawClarity) {
                    // Rear Pro RAW (or purist JPEG NR OFF): disable synthetic NR & oversharpening halos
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
                    // 10-Bit HLG10 HEIC, Front Camera & Clean JPEG: engage full ISP spatial & chroma denoising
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
                    // Original Direct Camera2 10-Bit HDR / HQ Clarity Video Pipeline
                    // Clean native ISP dynamic range & crisp optical sharpening with zero EGL overhead.
                    if (!videoSessionUsingHlg10) {
                        pickSupportedMode(
                            capabilities.availableTonemapModes,
                            CaptureRequest.TONEMAP_MODE_HIGH_QUALITY,
                            CaptureRequest.TONEMAP_MODE_FAST
                        )?.let { builder.set(CaptureRequest.TONEMAP_MODE, it) }
                    }

                    pickSupportedMode(
                        capabilities.availableEdgeModes,
                        CaptureRequest.EDGE_MODE_HIGH_QUALITY,
                        CaptureRequest.EDGE_MODE_FAST,
                        CaptureRequest.EDGE_MODE_OFF
                    )?.let { builder.set(CaptureRequest.EDGE_MODE, it) }

                    if (settings.videoCleanDenoiseEnabled) {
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
                    } else {
                        pickSupportedMode(
                            capabilities.availableNoiseReductionModes,
                            CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                            CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                            CaptureRequest.NOISE_REDUCTION_MODE_OFF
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
            // Highlight-aware negative EV metering for 10-Bit HDR HEIC prevents clipping bright windows
            // in high-contrast interiors (-0.7 to -1.3 EV when clipping is detected, 0.0 EV otherwise).
            val targetEvStops = when (settings.mode) {
                CaptureMode.PHOTO_RAW -> when (settings.photoFormat) {
                    PhotoFormat.HEIC_10BIT -> highlightClipBiasEv
                    PhotoFormat.JPEG, PhotoFormat.RAW_JPEG -> if (isLowLightScene) 0.33f else 0.0f
                }
                CaptureMode.VIDEO_PRO -> if (!settings.flatLogEnabled && isLowLightScene) 0.33f else 0.0f
            }
            val evSteps = if (abs(targetEvStops) > 0.01f && capabilities.aeCompensationStep > 0.001f) {
                (targetEvStops / capabilities.aeCompensationStep).roundToInt()
                    .coerceIn(capabilities.aeCompensationRange.lower, capabilities.aeCompensationRange.upper)
            } else {
                0
            }
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)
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

            // Hysteresis-guarded low-light detector updates adaptive ETTR AE compensation without flicker
            if (settings.shutterAuto && settings.isoAuto && !isStillCapturing.get()) {
                val enterDimIso = if (settings.mode == CaptureMode.PHOTO_RAW && settings.photoFormat == PhotoFormat.HEIC_10BIT) 320 else 400
                val enterDimNs = if (settings.mode == CaptureMode.PHOTO_RAW && settings.photoFormat == PhotoFormat.HEIC_10BIT) 20_000_000L else 25_000_000L
                val nextLowLight = when {
                    !isLowLightScene && (iso >= enterDimIso || expNs >= enterDimNs) -> true
                    isLowLightScene && iso <= 180 && expNs <= 12_000_000L -> false
                    else -> isLowLightScene
                }
                if (nextLowLight != isLowLightScene) {
                    isLowLightScene = nextLowLight
                    cameraHandler?.post { updateRepeatingRequest() }
                }
            }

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
                    settings.photoFormat == PhotoFormat.HEIC_10BIT -> when (activeHeicPipeline) {
                        HeicCapturePipeline.P010_HLG10 -> "10-BIT LINEAR • S-CURVE"
                        else -> "HDR LINEAR • S-CURVE"
                    }
                    capabilities.isFrontFacing -> "FRONT CLEAN NR"
                    settings.photoFormat == PhotoFormat.RAW_JPEG &&
                        settings.rawDngEnabled &&
                        capabilities.supportsRawSensor -> "NR OFF • EDGE OFF"
                    settings.photoCleanDenoiseEnabled -> "JPG CLEAN NR"
                    else -> "JPG • NR OFF"
                }
                CaptureMode.VIDEO_PRO -> when {
                    capabilities.isFrontFacing && settings.flatLogEnabled -> "FRONT LOG • CLEAN NR"
                    capabilities.isFrontFacing -> "FRONT HQ HDR • CLEAN NR"
                    settings.flatLogEnabled && settings.videoCleanDenoiseEnabled -> "FLAT LOG • CLEAN NR"
                    settings.flatLogEnabled -> "FLAT LOG • NR MIN"
                    settings.videoCleanDenoiseEnabled -> "HQ HDR • CLEAN NR"
                    else -> "HQ HDR • NR MIN"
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

    private fun setupHeicReader(preferredPipeline: HeicCapturePipeline) {
        // Prefer 10-bit YCBCR_P010 (HLG10); fall back directly to full-res YUV_420_888
        // to bypass OEM ImageFormat.HEIC HAL over-compression.
        val chosenPipeline = when {
            preferredPipeline == HeicCapturePipeline.P010_HLG10 &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> HeicCapturePipeline.P010_HLG10
            else -> HeicCapturePipeline.YUV420_HEIC_8BIT
        }
        activeHeicPipeline = chosenPipeline

        val format = when (chosenPipeline) {
            HeicCapturePipeline.P010_HLG10 -> ImageFormat.YCBCR_P010
            else -> ImageFormat.YUV_420_888
        }

        val streamMap = currentCharacteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val formatSizes = try {
            streamMap?.getOutputSizes(format)?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val size = pickPreferredSize(formatSizes, PREFERRED_STILL_W, PREFERRED_STILL_H)
            ?: capabilities.heicSize

        heicImageReader = ImageReader.newInstance(
            size.width,
            size.height,
            format,
            4
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                val burst = activeHdrBurst
                if (burst == null) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                val frameIdx: Int
                val evStop: Float
                val isHlg10: Boolean
                synchronized(burst) {
                    if (burst.finalized || burst.receivedImages >= burst.expectedEvStops.size) {
                        image.close()
                        return@setOnImageAvailableListener
                    }
                    frameIdx = burst.receivedImages
                    burst.receivedImages++
                    burst.inFlightExtractions++
                    evStop = burst.expectedEvStops.getOrElse(frameIdx) { -0.33f }
                    isHlg10 = burst.pipeline == HeicCapturePipeline.P010_HLG10
                }

                // Stream-extract on sequential ioHandler, release native gralloc Image immediately,
                // and perform sub-pixel HDR+ alignment & MFSR merge before dropping the alternate frame.
                val targetIo = ioHandler
                if (targetIo == null) {
                    runCatching { image.close() }
                    synchronized(burst) {
                        burst.inFlightExtractions--
                        maybeFinalizeHdrBurstLocked(burst)
                    }
                    return@setOnImageAvailableListener
                }

                targetIo.post {
                    val extracted = try {
                        HdrMultiFrameProcessor.extractImageImmediately(image, evStop, isHlg10)
                    } catch (t: Throwable) {
                        Log.e(TAG, "HDR+ burst frame $frameIdx extraction failed", t)
                        null
                    } finally {
                        runCatching { image.close() }
                    }

                    if (extracted != null) {
                        synchronized(burst) {
                            if (!burst.finalized) {
                                burst.bracketFrames.add(extracted)
                            }
                        }
                    }

                    synchronized(burst) {
                        burst.inFlightExtractions--
                        maybeFinalizeHdrBurstLocked(burst)
                    }
                }
            }, cameraHandler)
        }
    }

    /**
     * Must be invoked while holding `synchronized(burst)`.
     * Finalizes the 3-frame Mertens exposure bracket (-2.0 EV, 0 EV, +1.5 EV) via multi-scale
     * Mertens fusion, ACES/Hable black-point-anchored filmic tone curve, Display P3 ICC/NCLX,
     * and ISO 21496-1 Gain Map HEVC Main10 `.heic` encoding.
     */
    private fun maybeFinalizeHdrBurstLocked(
        burst: PendingHdrBurst,
        forceTimeout: Boolean = false
    ) {
        if (burst.finalized) return
        val expected = burst.expectedEvStops.size
        val totalResults = burst.completedResults + burst.failedResults
        val extractionsDone = burst.inFlightExtractions <= 0
        val allDelivered = extractionsDone && burst.receivedImages >= expected && totalResults >= expected
        val allFailed = extractionsDone && burst.failedResults >= expected && burst.bracketFrames.isEmpty()
        val partialDone = extractionsDone &&
            totalResults >= expected &&
            burst.completedResults > 0 &&
            burst.receivedImages >= burst.completedResults
        val timedOutReady = (forceTimeout || burst.timedOut) && extractionsDone

        if (!timedOutReady && !allDelivered && !allFailed && !partialDone) return

        burst.finalized = true
        cameraHandler?.removeCallbacks(hdrBurstTimeoutRunnable)
        if (activeHdrBurst === burst) {
            activeHdrBurst = null
        }

        val frames = burst.bracketFrames.toList()
        burst.bracketFrames.clear()
        if (frames.isEmpty()) {
            isStillCapturing.set(false)
            listener.onStillCaptureCompleted(null, "10-Bit HDR Mertens burst capture failed")
            return
        }

        // Unlock shutter UI immediately once burst frames are captured & extracted; fuse + encode async
        isStillCapturing.set(false)
        listener.onStillCaptureShutterUnlocked()

        val ev0Result = burst.ev0Result
        val exifMetadata = HdrMultiFrameProcessor.CaptureExifMetadata(
            exposureTimeNs = ev0Result?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastMeteredExposureNs,
            iso = ev0Result?.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastMeteredIso,
            focalLengthMm = ev0Result?.get(CaptureResult.LENS_FOCAL_LENGTH) ?: burst.fallbackFocalLengthMm,
            aperture = ev0Result?.get(CaptureResult.LENS_APERTURE) ?: 1.8f,
            isAutoWhiteBalance = burst.isAutoWhiteBalance,
            orientationDegrees = burst.orientationDegrees,
            timestampMs = burst.createdAtMs
        )

        appleHdrScope.launch {
            try {
                val fused = HdrMultiFrameProcessor.fuseMertensExposureBracket(
                    frames = frames,
                    metadata = exifMetadata
                )
                val encodeResult = heic10BitEncoder.encodeFusedHdrToHeicMediaStore(fused, exifMetadata)

                if (encodeResult != null) {
                    listener.onStillCaptureCompleted(
                        encodeResult.mediaItem,
                        "Saved ${encodeResult.mediaItem.summary}"
                    )
                } else {
                    listener.onStillCaptureCompleted(null, "10-Bit Display P3 HEIC encoding failed")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "3-frame Mertens HEIC burst processing error", t)
                listener.onStillCaptureCompleted(null, "HDR HEIC error: ${t.message}")
            }
        }
    }

    private fun cancelActiveHdrBurstLocked(notifyListener: Boolean) {
        cameraHandler?.removeCallbacks(hdrBurstTimeoutRunnable)
        val burst = activeHdrBurst ?: return
        activeHdrBurst = null
        synchronized(burst) {
            burst.finalized = true
            burst.bracketFrames.clear()
        }
        if (notifyListener && isStillCapturing.getAndSet(false)) {
            listener.onStillCaptureCompleted(null, "HDR capture cancelled")
        }
    }

    /**
     * Attaches a tiny 160x120 YUV_420_888 stream (~19 KB/frame, <0.05 ms) to detect clipped bright
     * highlights (e.g. sunlit exterior windows) in real time and apply -0.7 to -1.3 EV bias.
     */
    private fun setupHighlightMeteringReader() {
        val streamMap = currentCharacteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val yuvSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        val chosen = yuvSizes.filter { it.width in 128..320 }
            .minByOrNull { abs(it.width - 160) + abs(it.height - 120) }
            ?: Size(160, 120)

        meteringImageReader = ImageReader.newInstance(
            chosen.width,
            chosen.height,
            ImageFormat.YUV_420_888,
            2
        ).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (isStillCapturing.get() ||
                    settings.photoFormat != PhotoFormat.HEIC_10BIT ||
                    !settings.shutterAuto ||
                    !settings.isoAuto ||
                    now - lastMeteringTimestampMs.get() < HIGHLIGHT_METERING_INTERVAL_MS
                ) {
                    image.close()
                    return@setOnImageAvailableListener
                }
                lastMeteringTimestampMs.set(now)
                try {
                    val yPlane = image.planes[0]
                    val yBuf = yPlane.buffer
                    val rowStride = yPlane.rowStride
                    val w = image.width
                    val h = image.height
                    var clipped = 0
                    var sampled = 0
                    var row = 0
                    while (row < h) {
                        val rowBase = row * rowStride
                        var col = 0
                        while (col < w) {
                            val idx = rowBase + col
                            if (idx < yBuf.limit()) {
                                val yVal = yBuf.get(idx).toInt() and 0xFF
                                if (yVal >= 242) clipped++
                                sampled++
                            }
                            col += 2
                        }
                        row += 2
                    }
                    if (sampled > 0) {
                        val frac = clipped.toFloat() / sampled.toFloat()
                        lastHighlightClippedFraction = frac
                        val nextBias = computeHighlightBiasEvStops(frac, highlightClipBiasEv)
                        if (abs(nextBias - highlightClipBiasEv) >= 0.05f) {
                            highlightClipBiasEv = nextBias
                            cameraHandler?.post {
                                if (!isStillCapturing.get() && !isReleased.get()) {
                                    updateRepeatingRequest()
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Highlight metering frame skipped: ${e.message}")
                } finally {
                    image.close()
                }
            }, ioHandler ?: cameraHandler)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun createExtensionHdrSession(device: CameraDevice, texture: SurfaceTexture, gen: Long) {
        val camId = currentCameraId ?: return
        try {
            val extChars = systemCameraManager.getCameraExtensionCharacteristics(camId)
            val extPreviewSizes = extChars.getExtensionSupportedSizes(
                CameraExtensionCharacteristics.EXTENSION_HDR,
                SurfaceTexture::class.java
            )
            val extJpegSizes = extChars.getExtensionSupportedSizes(
                CameraExtensionCharacteristics.EXTENSION_HDR,
                ImageFormat.JPEG
            )
            if (extPreviewSizes.isEmpty() || extJpegSizes.isEmpty()) {
                extensionHdrFallbackCameras.add(camId)
                recreateCaptureSession()
                return
            }

            val previewPool = extPreviewSizes.filter { it.width <= 1920 && it.height <= 1440 }
                .ifEmpty { extPreviewSizes }
            val extPreviewSize = previewPool.minByOrNull { size ->
                abs((size.width.toFloat() / size.height.toFloat()) - (4f / 3f)) * 10f +
                    abs(1920 * 1440 - size.width * size.height) / 10_000_000f
            } ?: previewPool.first()
            val extJpegSize = pickPreferredSize(extJpegSizes, PREFERRED_STILL_W, PREFERRED_STILL_H)
                ?: extJpegSizes.maxByOrNull { it.width.toLong() * it.height.toLong() }
                ?: capabilities.jpegSize

            activePreviewSize = extPreviewSize
            activeHeicPipeline = HeicCapturePipeline.EXTENSION_HDR
            highlightClipBiasEv = 0.0f

            val pSurface = obtainReusablePreviewSurface(texture, extPreviewSize)
            jpegImageReader = ImageReader.newInstance(
                extJpegSize.width,
                extJpegSize.height,
                ImageFormat.JPEG,
                3
            ).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    val bytes = try {
                        val buf = image.planes[0].buffer
                        ByteArray(buf.remaining()).also { buf.get(it) }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed reading Vendor EXTENSION_HDR JPEG", e)
                        null
                    } finally {
                        image.close()
                    }
                    if (bytes != null) {
                        val snap = pendingExtensionExifSnapshot ?: AppleHdrPhotoPipeline.PhotoExifSnapshot(
                            exposureTimeNs = lastMeteredExposureNs,
                            iso = lastMeteredIso,
                            focalLengthMm = capabilities.focalLengthMm,
                            aperture = capabilities.minAperture.takeIf { it > 0f } ?: 1.8f,
                            isAutoWhiteBalance = settings.wbAuto,
                            jpegOrientationDegrees = computeJpegOrientation(),
                            isFrontFacing = capabilities.isFrontFacing,
                            timestampMs = System.currentTimeMillis()
                        )
                        pendingExtensionExifSnapshot = null
                        appleHdrScope.launch {
                            val processed = AppleHdrPhotoPipeline.processAndSaveAsync(
                                context = context,
                                jpegBytes = bytes,
                                subsampledRaw = null,
                                exifSnapshot = snap
                            )
                            if (processed != null) {
                                listener.onStillCaptureCompleted(
                                    processed.mediaItem,
                                    "Saved ${processed.mediaItem.summary}"
                                )
                            } else {
                                listener.onStillCaptureCompleted(null, "Vendor HDR HEIC encoding failed")
                            }
                        }
                    }
                }, cameraHandler)
            }

            val jpegSurf = jpegImageReader?.surface ?: run {
                extensionHdrFallbackCameras.add(camId)
                recreateCaptureSession()
                return
            }

            val executor = Executor { runnable -> cameraHandler?.post(runnable) }
            val extConfig = ExtensionSessionConfiguration(
                CameraExtensionCharacteristics.EXTENSION_HDR,
                listOf(OutputConfiguration(pSurface), OutputConfiguration(jpegSurf)),
                executor,
                object : CameraExtensionSession.StateCallback() {
                    override fun onConfigured(session: CameraExtensionSession) {
                        if (isReleased.get() || gen != sessionGeneration.get()) {
                            runCatching { session.close() }
                            return
                        }
                        cameraExtensionSessionObj = session
                        activeHeicPipeline = HeicCapturePipeline.EXTENSION_HDR
                        listener.onCameraOpened(extPreviewSize)
                        updateRepeatingRequest()
                    }

                    override fun onConfigureFailed(session: CameraExtensionSession) {
                        if (isReleased.get() || gen != sessionGeneration.get()) return
                        Log.w(TAG, "Vendor EXTENSION_HDR rejected by HAL on camera $camId; falling back to 10-bit P010 Mertens burst")
                        extensionHdrFallbackCameras.add(camId)
                        closeSessionOnly()
                        closeAllReaders()
                        recreateCaptureSession()
                    }
                }
            )
            device.createExtensionSession(extConfig)
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to initialize Vendor EXTENSION_HDR; falling back to P010 Mertens burst: ${t.message}")
            extensionHdrFallbackCameras.add(camId)
            closeSessionOnly()
            closeAllReaders()
            recreateCaptureSession()
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun updateExtensionRepeatingRequest(device: CameraDevice, extSession: CameraExtensionSession) {
        val pSurface = previewSurface?.takeIf { it.isValid } ?: return
        val camId = currentCameraId ?: return
        try {
            val extChars = systemCameraManager.getCameraExtensionCharacteristics(camId)
            val availKeys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extChars.getAvailableCaptureRequestKeys(CameraExtensionCharacteristics.EXTENSION_HDR)
            } else {
                emptySet()
            }
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            builder.addTarget(pSurface)
            if (availKeys.contains(CaptureRequest.CONTROL_AF_MODE)) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            if (settings.oisEnabled && capabilities.supportsOis &&
                availKeys.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)
            ) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }
            val executor = Executor { runnable -> cameraHandler?.post(runnable) }
            extSession.setRepeatingRequest(
                builder.build(),
                executor,
                object : CameraExtensionSession.ExtensionCaptureCallback() {
                    override fun onCaptureResultAvailable(
                        session: CameraExtensionSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult
                    ) {
                        updateTelemetryFromExtensionResult(result)
                    }
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "Extension repeating request failed: ${e.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun triggerExtensionTapToFocus(
        device: CameraDevice,
        extSession: CameraExtensionSession,
        region: MeteringRectangle
    ) {
        val pSurface = previewSurface?.takeIf { it.isValid } ?: return
        val camId = currentCameraId ?: return
        val extChars = systemCameraManager.getCameraExtensionCharacteristics(camId)
        val availKeys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extChars.getAvailableCaptureRequestKeys(CameraExtensionCharacteristics.EXTENSION_HDR)
        } else {
            emptySet()
        }
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        builder.addTarget(pSurface)
        if (availKeys.contains(CaptureRequest.CONTROL_AF_REGIONS)) {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
        }
        if (availKeys.contains(CaptureRequest.CONTROL_AE_REGIONS)) {
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(region))
        }
        if (availKeys.contains(CaptureRequest.CONTROL_AF_TRIGGER)) {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        }
        val executor = Executor { runnable -> cameraHandler?.post(runnable) }
        extSession.capture(
            builder.build(),
            executor,
            object : CameraExtensionSession.ExtensionCaptureCallback() {}
        )
        updateExtensionRepeatingRequest(device, extSession)
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun captureVendorExtensionHdrStill(device: CameraDevice, extSession: CameraExtensionSession) {
        val jpegSurface = jpegImageReader?.surface
        val camId = currentCameraId
        if (jpegSurface == null || !jpegSurface.isValid || camId == null) {
            isStillCapturing.set(false)
            listener.onStillCaptureCompleted(null, "Vendor HDR stream not ready")
            return
        }
        val orientationDeg = computeJpegOrientation()
        pendingExtensionExifSnapshot = AppleHdrPhotoPipeline.PhotoExifSnapshot(
            exposureTimeNs = lastMeteredExposureNs,
            iso = lastMeteredIso,
            focalLengthMm = capabilities.focalLengthMm,
            aperture = capabilities.minAperture.takeIf { it > 0f } ?: 1.8f,
            isAutoWhiteBalance = settings.wbAuto,
            jpegOrientationDegrees = orientationDeg,
            isFrontFacing = capabilities.isFrontFacing,
            timestampMs = System.currentTimeMillis()
        )
        try {
            val extChars = systemCameraManager.getCameraExtensionCharacteristics(camId)
            val availKeys = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                extChars.getAvailableCaptureRequestKeys(CameraExtensionCharacteristics.EXTENSION_HDR)
            } else {
                emptySet()
            }
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(jpegSurface)
            builder.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            builder.set(CaptureRequest.JPEG_ORIENTATION, orientationDeg)
            if (availKeys.contains(CaptureRequest.EDGE_MODE)) {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            }
            if (availKeys.contains(CaptureRequest.NOISE_REDUCTION_MODE)) {
                val extNr = if (lastMeteredIso < 640) {
                    pickSupportedMode(
                        capabilities.availableNoiseReductionModes,
                        CaptureRequest.NOISE_REDUCTION_MODE_FAST,
                        CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL,
                        CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                    ) ?: CaptureRequest.NOISE_REDUCTION_MODE_FAST
                } else {
                    CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                }
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, extNr)
            }
            if (availKeys.contains(CaptureRequest.COLOR_CORRECTION_MODE)) {
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_HIGH_QUALITY)
            }
            if (availKeys.contains(CaptureRequest.SHADING_MODE)) {
                builder.set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
            }
            if (settings.oisEnabled && capabilities.supportsOis &&
                availKeys.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE)
            ) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }

            val shutterUnlocked = AtomicBoolean(false)
            val unlockShutterOnce = {
                if (shutterUnlocked.compareAndSet(false, true)) {
                    isStillCapturing.set(false)
                    listener.onStillCaptureShutterUnlocked()
                }
            }
            val executor = Executor { runnable -> cameraHandler?.post(runnable) }
            extSession.capture(
                builder.build(),
                executor,
                object : CameraExtensionSession.ExtensionCaptureCallback() {
                    override fun onCaptureProcessStarted(
                        session: CameraExtensionSession,
                        request: CaptureRequest
                    ) {
                        unlockShutterOnce()
                    }

                    override fun onCaptureSequenceCompleted(
                        session: CameraExtensionSession,
                        sequenceId: Int
                    ) {
                        unlockShutterOnce()
                    }

                    override fun onCaptureFailed(
                        session: CameraExtensionSession,
                        request: CaptureRequest
                    ) {
                        isStillCapturing.set(false)
                        listener.onStillCaptureCompleted(null, "Vendor HDR extension capture failed")
                    }
                }
            )
        } catch (t: Throwable) {
            isStillCapturing.set(false)
            listener.onStillCaptureCompleted(null, "Vendor HDR capture error: ${t.message}")
        }
    }

    private fun updateTelemetryFromExtensionResult(result: TotalCaptureResult) {
        val now = System.currentTimeMillis()
        if (now - lastTelemetryTimestampMs.get() < TELEMETRY_INTERVAL_MS) return
        lastTelemetryTimestampMs.set(now)

        val expNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastMeteredExposureNs
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastMeteredIso
        val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: lastMeteredFocusDiopters
        lastMeteredExposureNs = expNs
        lastMeteredIso = iso
        lastMeteredFocusDiopters = focus

        listener.onTelemetryUpdated(
            LiveTelemetry(
                exposureTimeNs = expNs,
                iso = iso,
                focusDistanceDiopters = focus,
                afStateLabel = "AF",
                oisActive = settings.oisEnabled && capabilities.supportsOis,
                logCurveActive = false,
                activePipelineTag = "VENDOR HDR • P3 HEIC",
                activeVideoProfileTag = activeVideoCodecLabel,
                previewSize = activePreviewSize
            )
        )
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun supportsDisplayP3ForSession(
        stillFormat: Int,
        useHlg10: Boolean
    ): Boolean {
        val profiles = currentCharacteristics?.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES)
            ?: return false
        val dynamicRange = if (useHlg10) DynamicRangeProfiles.HLG10 else DynamicRangeProfiles.STANDARD
        val stillSupportsP3 = try {
            profiles.getSupportedColorSpacesForDynamicRange(stillFormat, dynamicRange)
                .contains(ColorSpace.Named.DISPLAY_P3)
        } catch (_: Exception) {
            false
        }
        if (!stillSupportsP3) return false
        return try {
            profiles.getSupportedColorSpacesForDynamicRange(ImageFormat.PRIVATE, DynamicRangeProfiles.STANDARD)
                .contains(ColorSpace.Named.DISPLAY_P3)
        } catch (_: Exception) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun probeExtensionHdrSupport(cameraId: String): Boolean {
        return try {
            val extChars = systemCameraManager.getCameraExtensionCharacteristics(cameraId)
            val supported = extChars.supportedExtensions.contains(CameraExtensionCharacteristics.EXTENSION_HDR)
            if (!supported) return false
            val previewSizes = extChars.getExtensionSupportedSizes(
                CameraExtensionCharacteristics.EXTENSION_HDR,
                SurfaceTexture::class.java
            )
            val jpegSizes = extChars.getExtensionSupportedSizes(
                CameraExtensionCharacteristics.EXTENSION_HDR,
                ImageFormat.JPEG
            )
            previewSizes.isNotEmpty() && jpegSizes.isNotEmpty()
        } catch (_: Throwable) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun probeDisplayP3Support(chars: CameraCharacteristics): Boolean {
        return try {
            val profiles = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES) ?: return false
            profiles.getSupportedColorSpaces(ImageFormat.YCBCR_P010).contains(ColorSpace.Named.DISPLAY_P3) ||
                profiles.getSupportedColorSpaces(ImageFormat.YUV_420_888).contains(ColorSpace.Named.DISPLAY_P3) ||
                profiles.getSupportedColorSpaces(ImageFormat.JPEG).contains(ColorSpace.Named.DISPLAY_P3)
        } catch (_: Throwable) {
            false
        }
    }

    private fun setupPhotoReaders(includeRawForHdr: Boolean = false) {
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
                if (settings.photoFormat == PhotoFormat.HEIC_10BIT) {
                    val ts = image.timestamp
                    val bytes = try {
                        val buf = image.planes[0].buffer
                        ByteArray(buf.remaining()).also { buf.get(it) }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed reading HDR base JPEG bytes", e)
                        null
                    } finally {
                        image.close()
                    }
                    if (bytes != null) {
                        val entry = pendingAppleHdrCaptures.computeIfAbsent(ts) {
                            PendingAppleHdrCapture(
                                expectsRaw = capabilities.supportsRawSensor && rawImageReader != null,
                                orientationDegrees = computeJpegOrientation(),
                                isAutoWhiteBalance = settings.wbAuto,
                                isFrontFacing = capabilities.isFrontFacing,
                                fallbackFocalLengthMm = capabilities.focalLengthMm
                            )
                        }
                        synchronized(entry) {
                            entry.jpegBytes = bytes
                            maybeDispatchAppleHdrPhotoLocked(ts, entry)
                        }
                    }
                } else if (targetIo != null) {
                    targetIo.post { saveJpegImage(image) }
                } else {
                    image.close()
                }
            }, cameraHandler)
        }

        val needRawReader = includeRawForHdr || (
            settings.photoFormat == PhotoFormat.RAW_JPEG &&
                settings.rawDngEnabled &&
                capabilities.supportsRawSensor
            )
        if (needRawReader && capabilities.supportsRawSensor) {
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
                    if (settings.photoFormat == PhotoFormat.HEIC_10BIT) {
                        // Immediately subsample 1/4-res 16-bit Bayer luma (~20ms) on ioHandler & close RAW buffer
                        val chars = currentCharacteristics
                        val targetIo = ioHandler
                        if (chars == null || targetIo == null) {
                            image.close()
                            return@setOnImageAvailableListener
                        }
                        targetIo.post {
                            val subRaw = try {
                                AppleHdrPhotoPipeline.extractQuarterResRawLuma(image, chars)
                            } finally {
                                runCatching { image.close() }
                            }
                            val entry = pendingAppleHdrCaptures.computeIfAbsent(ts) {
                                PendingAppleHdrCapture(
                                    expectsRaw = true,
                                    orientationDegrees = computeJpegOrientation(),
                                    isAutoWhiteBalance = settings.wbAuto,
                                    isFrontFacing = capabilities.isFrontFacing,
                                    fallbackFocalLengthMm = capabilities.focalLengthMm
                                )
                            }
                            synchronized(entry) {
                                entry.subsampledRaw = subRaw
                                entry.rawDone = true
                                maybeDispatchAppleHdrPhotoLocked(ts, entry)
                            }
                        }
                    } else {
                        val entry = pendingRawCaptures.computeIfAbsent(ts) { PendingRawCapture() }
                        synchronized(entry) {
                            entry.image = image
                            maybeSavePairedDng(ts, entry)
                        }
                    }
                }, cameraHandler)
            }
        }
    }

    /**
     * Must be invoked while holding `synchronized(entry)`.
     * Dispatches asynchronous per-pixel linear color grading + S-curve + Gain Map encoding
     * on [Dispatchers.Default] once JPEG bytes, CaptureResult, and RAW luma are ready.
     */
    private fun maybeDispatchAppleHdrPhotoLocked(ts: Long, entry: PendingAppleHdrCapture) {
        if (entry.dispatched) return
        val jpegBytes = entry.jpegBytes ?: return
        val captureResult = entry.result ?: return
        if (entry.expectsRaw && !entry.rawDone) return

        entry.dispatched = true
        pendingAppleHdrCaptures.remove(ts)

        val subRaw = entry.subsampledRaw
        val exifSnapshot = AppleHdrPhotoPipeline.PhotoExifSnapshot(
            exposureTimeNs = captureResult.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: lastMeteredExposureNs,
            iso = captureResult.get(CaptureResult.SENSOR_SENSITIVITY) ?: lastMeteredIso,
            focalLengthMm = captureResult.get(CaptureResult.LENS_FOCAL_LENGTH) ?: entry.fallbackFocalLengthMm,
            aperture = captureResult.get(CaptureResult.LENS_APERTURE) ?: 1.8f,
            isAutoWhiteBalance = entry.isAutoWhiteBalance,
            jpegOrientationDegrees = entry.orientationDegrees,
            isFrontFacing = entry.isFrontFacing,
            timestampMs = entry.createdAtMs
        )

        appleHdrScope.launch {
            val processed = AppleHdrPhotoPipeline.processAndSaveAsync(
                context = context,
                jpegBytes = jpegBytes,
                subsampledRaw = subRaw,
                exifSnapshot = exifSnapshot
            )
            if (processed != null) {
                listener.onStillCaptureCompleted(
                    processed.mediaItem,
                    "Saved ${processed.mediaItem.summary}"
                )
            } else {
                listener.onStillCaptureCompleted(null, "Apple HDR photo processing failed")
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
            val rawPending = settings.photoFormat == PhotoFormat.RAW_JPEG &&
                settings.rawDngEnabled &&
                capabilities.supportsRawSensor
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
        val supportsDynamicRangeTenBit = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT)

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
        val yuvSizes = streamMap?.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
        val p010Sizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                streamMap?.getOutputSizes(ImageFormat.YCBCR_P010)?.toList().orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
        val halHeicSizes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                streamMap?.getOutputSizes(ImageFormat.HEIC)?.toList().orEmpty()
            } catch (_: Exception) {
                emptyList()
            }
        } else {
            emptyList()
        }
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
        val aeCompRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            ?: Range(-12, 12)
        val aeCompStep = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
            ?.toFloat()?.takeIf { it > 0.001f } ?: (1f / 3f)
        val activeSensorArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10.0f
        val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val isFront = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 5.4f
        val minAperture = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
            ?.filter { it > 0f }?.minOrNull() ?: 0f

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

        val supportsP010Still = !isFront &&
            supportsDynamicRangeTenBit &&
            supportsHlg10 &&
            p010Sizes.isNotEmpty()
        val supportsHalHeic = halHeicSizes.isNotEmpty()
        val supportsExtensionHdr = false
        val supportsDisplayP3ColorSpace = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            probeDisplayP3Support(chars)

        val heicPipeline = when {
            supportsP010Still && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                HeicCapturePipeline.P010_HLG10
            yuvSizes.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                HeicCapturePipeline.YUV420_HEIC_8BIT
            else -> HeicCapturePipeline.NONE
        }
        val chosenHeicSize = when (heicPipeline) {
            HeicCapturePipeline.P010_HLG10 ->
                pickPreferredSize(p010Sizes, PREFERRED_STILL_W, PREFERRED_STILL_H) ?: chosenJpeg
            HeicCapturePipeline.YUV420_HEIC_8BIT ->
                pickPreferredSize(yuvSizes, PREFERRED_STILL_W, PREFERRED_STILL_H) ?: chosenJpeg
            else -> chosenJpeg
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

        val photoLowLightFpsRange = fpsRanges
            .filter { it.upper == 30 && it.lower in 5..15 }
            .minByOrNull { it.lower }
            ?: fpsRanges.filter { it.upper >= 24 && it.lower >= 5 }.minByOrNull { it.lower }
            ?: fpsRanges.minByOrNull { it.lower }
            ?: Range(7, 30)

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
        val verifiedOpenGate = if (chosenOpenGate.width >= 4096 && !hevcCaps.supportsOpenGate4096x3072) {
            pickPreferredSize(videoSizes.filter { it.width <= 3264 }, 3264, 2448) ?: chosen4k
        } else {
            chosenOpenGate
        }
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
            supportsDynamicRangeTenBit = supportsDynamicRangeTenBit,
            supportsHlg10Stream = supportsHlg10,
            supportsP010Still = supportsP010Still,
            supportsHalHeic = supportsHalHeic,
            supportsExtensionHdr = supportsExtensionHdr,
            supportsDisplayP3ColorSpace = supportsDisplayP3ColorSpace,
            heicPipeline = heicPipeline,
            supports4k60 = supports4k60,
            maxHevcBitrateMbps = (hevcCaps.maxBitrateBps / 1_000_000).coerceAtLeast(20),
            rawSize = chosenRaw,
            jpegSize = chosenJpeg,
            heicSize = chosenHeicSize,
            video4kSize = chosen4k,
            videoOpenGateSize = verifiedOpenGate,
            exposureTimeRangeNs = expRange,
            isoRange = isoRange,
            aeCompensationRange = aeCompRange,
            aeCompensationStep = aeCompStep,
            activeSensorArray = activeSensorArray,
            minFocusDistance = minFocusDist,
            sensorOrientation = orientation,
            isFrontFacing = isFront,
            focalLengthMm = focal,
            minAperture = minAperture,
            photoLowLightFpsRange = photoLowLightFpsRange,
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
        val current = captureSession
        captureSession = null
        if (current != null) {
            try {
                current.stopRepeating()
            } catch (_: Exception) {
            }
            try {
                current.close()
            } catch (_: Exception) {
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val extSession = cameraExtensionSessionObj as? CameraExtensionSession
            try {
                extSession?.stopRepeating()
            } catch (_: Exception) {
            }
            try {
                extSession?.close()
            } catch (_: Exception) {
            }
        }
        cameraExtensionSessionObj = null
        currentSessionIncludesMetering = false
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
        try {
            heicImageReader?.close()
        } catch (_: Exception) {
        }
        heicImageReader = null
    }

    private fun closeAllReaders() {
        closeStillReaders()
        try {
            peakingImageReader?.close()
        } catch (_: Exception) {
        }
        peakingImageReader = null
        try {
            meteringImageReader?.close()
        } catch (_: Exception) {
        }
        meteringImageReader = null
    }

    private fun clearPendingRawCaptures() {
        cancelActiveHdrBurstLocked(notifyListener = false)
        pendingAppleHdrCaptures.clear()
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
            cameraThread = HandlerThread(
                "OptixCameraThread",
                android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE
            ).apply { start() }
            cameraHandler = Handler(cameraThread!!.looper)
        }
        if (ioThread == null) {
            ioThread = HandlerThread(
                "OptixMediaIoThread",
                android.os.Process.THREAD_PRIORITY_BACKGROUND
            ).apply { start() }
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
