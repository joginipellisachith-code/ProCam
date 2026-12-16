package com.example.camera

import android.app.Application
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.util.Size
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.atan2
import kotlin.math.roundToInt

class CameraViewModel(application: Application) : AndroidViewModel(application),
    Camera2Manager.Listener,
    SensorEventListener {

    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private val _peakingFrame = MutableStateFlow<PeakingFrame?>(null)
    val peakingFrame: StateFlow<PeakingFrame?> = _peakingFrame.asStateFlow()

    private val _tiltDegrees = MutableStateFlow(0f)
    val tiltDegrees: StateFlow<Float> = _tiltDegrees.asStateFlow()

    val camera2Manager: Camera2Manager = Camera2Manager(application.applicationContext, this)

    private val sensorManager: SensorManager? =
        application.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val gravitySensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    private var currentSurfaceTexture: SurfaceTexture? = null
    private var isHostActive = false
    private var recordingTimerJob: Job? = null
    private var bannerDismissJob: Job? = null
    private var focusReticleJob: Job? = null
    private var smoothedTilt = 0f
    private var lastVideoTriggerMs = 0L

    fun updatePermissions(hasCamera: Boolean, hasAudio: Boolean) {
        _uiState.update {
            it.copy(
                hasCameraPermission = hasCamera,
                hasAudioPermission = hasAudio,
                errorMessage = if (hasCamera) null else it.errorMessage
            )
        }
        if (hasCamera && isHostActive) {
            currentSurfaceTexture?.let { openCameraIfReady(it) }
        }
    }

    fun setDisplayRotation(rotation: Int) {
        camera2Manager.setDisplayRotation(rotation)
    }

    fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture) {
        currentSurfaceTexture = surfaceTexture
        if (isHostActive && _uiState.value.hasCameraPermission) {
            openCameraIfReady(surfaceTexture)
        }
    }

    fun onSurfaceTextureDestroyed() {
        currentSurfaceTexture = null
    }

    fun onHostResume() {
        isHostActive = true
        registerLevelSensor()
        if (_uiState.value.hasCameraPermission) {
            currentSurfaceTexture?.let { openCameraIfReady(it) }
        }
    }

    /**
     * Strictly invoked from MainActivity.onPause() and MainActivity.onStop() to immediately
     * tear down CameraCaptureSession, active encoders, and CameraDevice hardware handles.
     */
    fun onHostPauseOrStop() {
        isHostActive = false
        unregisterLevelSensor()
        stopRecordingTimer()
        _peakingFrame.value = null
        camera2Manager.release()
        _uiState.update {
            it.copy(
                isCameraReady = false,
                isCapturingStill = false,
                isRecordingVideo = false,
                recordingElapsedSec = 0L
            )
        }
    }

    private fun openCameraIfReady(texture: SurfaceTexture) {
        camera2Manager.syncSettingsQuietly(_uiState.value.settings)
        camera2Manager.openCamera(texture)
    }

    fun selectCaptureMode(mode: CaptureMode) {
        val state = _uiState.value
        if (state.isRecordingVideo || state.isCapturingStill || camera2Manager.isVideoBusy()) return
        updateSettings { it.copy(mode = mode) }
    }

    fun toggleOis() {
        if (!_uiState.value.capabilities.supportsOis) {
            showBanner("OIS not reported by active lens")
            return
        }
        updateSettings { it.copy(oisEnabled = !it.oisEnabled) }
    }

    fun selectPhotoFormat(format: PhotoFormat) {
        val state = _uiState.value
        if (state.isCapturingStill || state.isRecordingVideo || camera2Manager.isVideoBusy()) return
        val caps = state.capabilities
        if (format == PhotoFormat.RAW_JPEG && !caps.supportsRawSensor) {
            showBanner("RAW_SENSOR unavailable on this lens")
            return
        }
        if (format == PhotoFormat.HEIC_10BIT && caps.heicPipeline == HeicCapturePipeline.NONE) {
            showBanner("HEIC encoding requires Android 9+ hardware encoder")
            return
        }
        updateSettings {
            it.copy(
                photoFormat = format,
                rawDngEnabled = format == PhotoFormat.RAW_JPEG
            )
        }
        val msg = when (format) {
            PhotoFormat.JPEG -> "JPEG Q=100 (${caps.jpegSize.width}×${caps.jpegSize.height})"
            PhotoFormat.HEIC_10BIT -> when (caps.heicPipeline) {
                HeicCapturePipeline.P010_HLG10 ->
                    "10-Bit P010 HDR (${caps.heicSize.width}×${caps.heicSize.height}) • Linear Grade + S-Curve"
                else ->
                    "10-Bit HEIC HDR (${caps.heicSize.width}×${caps.heicSize.height}) • Linear Grade + S-Curve"
            }
            PhotoFormat.RAW_JPEG -> "RAW 12-Bit DNG + JPEG Q=100 (${caps.rawSize.width}×${caps.rawSize.height}) • NR/Edge OFF"
        }
        showBanner(msg)
    }

    fun togglePhotoDenoise() {
        val state = _uiState.value
        if (state.isCapturingStill) return
        if (state.capabilities.isFrontFacing) {
            showBanner("Front camera keeps Clean NR locked ON")
            return
        }
        if (state.settings.photoFormat == PhotoFormat.HEIC_10BIT) {
            showBanner("Direct Per-Pixel Linear Grading + S-Curve active for 10-Bit HEIC")
            return
        }
        if (state.settings.photoFormat == PhotoFormat.RAW_JPEG) {
            showBanner("RAW + JPEG keeps NR OFF for true sensor micro-contrast")
            return
        }
        val next = !state.settings.photoCleanDenoiseEnabled
        updateSettings { it.copy(photoCleanDenoiseEnabled = next) }
        showBanner(if (next) "JPEG Denoise CLEAN (ISP NR HQ)" else "JPEG Denoise OFF (Purist Clarity)")
    }

    fun toggleRawDng() {
        val nextFormat = if (_uiState.value.settings.photoFormat == PhotoFormat.RAW_JPEG) {
            PhotoFormat.JPEG
        } else {
            PhotoFormat.RAW_JPEG
        }
        selectPhotoFormat(nextFormat)
    }

    fun toggleFlatLogProfile() {
        if (_uiState.value.isRecordingVideo || camera2Manager.isVideoBusy()) {
            showBanner("Stop recording to switch HQ HDR / Flat Log profile")
            return
        }
        val next = !_uiState.value.settings.flatLogEnabled
        if (next && !_uiState.value.capabilities.supportsTonemapContrastCurve) {
            showBanner("Contrast curve tonemapping unsupported on this sensor")
            return
        }
        updateSettings { it.copy(flatLogEnabled = next) }
        val cleanNr = _uiState.value.settings.videoCleanDenoiseEnabled || _uiState.value.capabilities.isFrontFacing
        showBanner(
            if (next) {
                if (cleanNr) "FLAT LOG ON (10-Bit HEVC • Flat Curve • Clean NR)"
                else "FLAT LOG ON (10-Bit HEVC • Flat Curve • NR Min)"
            } else {
                if (cleanNr) "HQ HDR ON (10-Bit HEVC • Native ISP HDR • Clean NR)"
                else "HQ HDR ON (10-Bit HEVC • Native ISP HDR • NR Min)"
            }
        )
    }

    fun toggleVideoDenoise() {
        if (_uiState.value.capabilities.isFrontFacing) {
            showBanner("Front camera keeps Clean NR locked ON")
            return
        }
        val next = !_uiState.value.settings.videoCleanDenoiseEnabled
        updateSettings { it.copy(videoCleanDenoiseEnabled = next) }
        showBanner(
            if (next) "Video Denoise CLEAN (Night / Low-Light NR HQ)"
            else "Video Denoise MINIMAL (Daylight Crisp)"
        )
    }

    fun toggleVideoResolution() {
        if (_uiState.value.isRecordingVideo || camera2Manager.isVideoBusy()) return
        val next = when (_uiState.value.settings.videoResolution) {
            VideoResolution.UHD_4K -> VideoResolution.OPEN_GATE_4_3
            VideoResolution.OPEN_GATE_4_3 -> VideoResolution.UHD_4K
        }
        val nextFps = if (next == VideoResolution.OPEN_GATE_4_3) {
            VideoFrameRate.FPS_30
        } else {
            _uiState.value.settings.videoFrameRate
        }
        updateSettings { it.copy(videoResolution = next, videoFrameRate = nextFps) }
        showBanner("${next.shortLabel} (${next.detailLabel}) • ${nextFps.fps}fps • 120 Mbps")
    }

    fun toggleVideoFrameRate() {
        if (_uiState.value.isRecordingVideo || camera2Manager.isVideoBusy()) return
        val caps = _uiState.value.capabilities
        val current = _uiState.value.settings
        if (current.videoFrameRate == VideoFrameRate.FPS_30) {
            if (!caps.supports4k60) {
                showBanner("4K 60fps unsupported on active lens")
                return
            }
            updateSettings {
                it.copy(
                    videoResolution = VideoResolution.UHD_4K,
                    videoFrameRate = VideoFrameRate.FPS_60
                )
            }
            showBanner("4K UHD 60 FPS ON (HEVC Main10 L5.2 • 120 Mbps)")
        } else {
            updateSettings { it.copy(videoFrameRate = VideoFrameRate.FPS_30) }
            showBanner("Video Frame Rate set to 30 FPS")
        }
    }

    fun toggleVideoAudioFormat() {
        if (_uiState.value.isRecordingVideo || camera2Manager.isVideoBusy()) return
        val next = when (_uiState.value.settings.videoAudioFormat) {
            VideoAudioFormat.AAC_320K -> VideoAudioFormat.PCM_WAV
            VideoAudioFormat.PCM_WAV -> VideoAudioFormat.AAC_320K
        }
        updateSettings { it.copy(videoAudioFormat = next, audioMuted = false) }
        showBanner(
            when (next) {
                VideoAudioFormat.PCM_WAV -> "Audio: Uncompressed PCM/WAV 48kHz (+ 320k MP4 track)"
                VideoAudioFormat.AAC_320K -> "Audio: 320 kbps AAC-LC • 48 kHz Stereo"
            }
        )
    }

    fun toggleFocusPeaking() {
        val state = _uiState.value
        if (state.isCapturingStill) return
        if ((state.isRecordingVideo || camera2Manager.isVideoBusy()) && !camera2Manager.isPeakingAttachedToSession()) {
            showBanner("Stop recording to enable focus peaking")
            return
        }
        val next = !state.settings.focusPeakingEnabled
        updateSettings { it.copy(focusPeakingEnabled = next) }
        if (!next) _peakingFrame.value = null
    }

    fun cyclePeakingColor() {
        val values = PeakingColor.entries
        val next = values[(_uiState.value.settings.peakingColor.ordinal + 1) % values.size]
        updateSettings { it.copy(peakingColor = next) }
    }

    fun toggleGrid() {
        updateSettings { it.copy(gridEnabled = !it.gridEnabled) }
    }

    fun toggleAudioMute() {
        if (_uiState.value.isRecordingVideo || camera2Manager.isVideoBusy()) return
        updateSettings { it.copy(audioMuted = !it.audioMuted) }
    }

    fun selectManualTab(tab: ManualControlTab?) {
        _uiState.update { state ->
            val next = if (state.activeManualTab == tab) null else tab
            state.copy(activeManualTab = next)
        }
    }

    fun setShutterAuto(auto: Boolean) {
        val currentMetered = _uiState.value.telemetry.exposureTimeNs
        updateSettings {
            it.copy(
                shutterAuto = auto,
                shutterSpeedNs = if (!auto && it.shutterAuto) currentMetered else it.shutterSpeedNs
            )
        }
    }

    fun setShutterSpeedNs(ns: Long) {
        val current = _uiState.value.settings
        if (!current.shutterAuto && current.shutterSpeedNs == ns) return
        updateSettings { it.copy(shutterAuto = false, shutterSpeedNs = ns) }
    }

    fun setIsoAuto(auto: Boolean) {
        val currentMetered = _uiState.value.telemetry.iso
        updateSettings {
            it.copy(
                isoAuto = auto,
                iso = if (!auto && it.isoAuto) currentMetered else it.iso
            )
        }
    }

    fun setIso(iso: Int) {
        val current = _uiState.value.settings
        if (!current.isoAuto && current.iso == iso) return
        updateSettings { it.copy(isoAuto = false, iso = iso) }
    }

    fun setFocusAuto(auto: Boolean) {
        val currentMetered = _uiState.value.telemetry.focusDistanceDiopters
        updateSettings {
            it.copy(
                focusAuto = auto,
                focusDistanceDiopters = if (!auto && it.focusAuto) currentMetered else it.focusDistanceDiopters
            )
        }
    }

    fun setFocusDistance(diopters: Float) {
        val state = _uiState.value
        val current = state.settings
        if (!current.focusAuto && kotlin.math.abs(current.focusDistanceDiopters - diopters) < 0.02f) return
        val canAutoEnablePeaking = (!state.isRecordingVideo && !camera2Manager.isVideoBusy()) ||
            camera2Manager.isPeakingAttachedToSession()
        updateSettings {
            it.copy(
                focusAuto = false,
                focusDistanceDiopters = diopters,
                focusPeakingEnabled = if (canAutoEnablePeaking) true else it.focusPeakingEnabled
            )
        }
    }

    fun setWbAuto(auto: Boolean) {
        updateSettings { it.copy(wbAuto = auto) }
    }

    fun setKelvinWb(kelvin: Int) {
        val clamped = kelvin.coerceIn(2000, 10000)
        val current = _uiState.value.settings
        if (!current.wbAuto && current.kelvinWb == clamped) return
        updateSettings { it.copy(wbAuto = false, kelvinWb = clamped) }
    }

    fun resetAllManualToAuto() {
        updateSettings {
            it.copy(
                shutterAuto = true,
                isoAuto = true,
                focusAuto = true,
                wbAuto = true
            )
        }
        showBanner("Exposure, Focus & WB reset to AUTO")
    }

    fun onTapToFocus(normX: Float, normY: Float) {
        _uiState.update { it.copy(focusTapPoint = normX to normY) }
        camera2Manager.triggerTapToFocus(normX, normY)
        focusReticleJob?.cancel()
        focusReticleJob = viewModelScope.launch {
            delay(1200)
            _uiState.update { it.copy(focusTapPoint = null) }
        }
    }

    fun onPrimaryShutterPressed() {
        val state = _uiState.value
        if (!state.isCameraReady) return
        when (state.settings.mode) {
            CaptureMode.PHOTO_RAW -> {
                if (!state.isCapturingStill) {
                    camera2Manager.captureStillPhoto()
                }
            }
            CaptureMode.VIDEO_PRO -> {
                val now = System.currentTimeMillis()
                if (now - lastVideoTriggerMs < 400L) return
                lastVideoTriggerMs = now
                if (state.isRecordingVideo) {
                    camera2Manager.stopVideoRecording()
                } else if (!camera2Manager.isVideoBusy()) {
                    camera2Manager.startVideoRecording(hasAudioPermission = state.hasAudioPermission)
                }
            }
        }
    }

    fun cycleCameraLens() {
        val state = _uiState.value
        if (state.isRecordingVideo || state.isCapturingStill || camera2Manager.isVideoBusy()) return
        camera2Manager.cycleNextLens()
    }

    fun selectCameraLens(cameraId: String) {
        val state = _uiState.value
        if (state.isRecordingVideo || state.isCapturingStill || camera2Manager.isVideoBusy()) return
        _uiState.update { it.copy(showInspectorSheet = false) }
        camera2Manager.switchCameraLens(cameraId)
    }

    fun setInspectorSheetVisible(visible: Boolean) {
        _uiState.update { it.copy(showInspectorSheet = visible) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    private fun updateSettings(transform: (ManualCameraSettings) -> ManualCameraSettings) {
        var updated: ManualCameraSettings? = null
        _uiState.update { state ->
            val next = transform(state.settings)
            updated = next
            state.copy(settings = next)
        }
        updated?.let { camera2Manager.updateSettings(it) }
    }

    private fun showBanner(message: String) {
        _uiState.update { it.copy(statusBanner = message) }
        bannerDismissJob?.cancel()
        bannerDismissJob = viewModelScope.launch {
            delay(2600)
            _uiState.update { it.copy(statusBanner = null) }
        }
    }

    private fun startRecordingTimer() {
        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            var sec = 0L
            while (true) {
                _uiState.update { it.copy(recordingElapsedSec = sec) }
                delay(1000)
                sec += 1
            }
        }
    }

    private fun stopRecordingTimer() {
        recordingTimerJob?.cancel()
        recordingTimerJob = null
    }

    // --- Camera2Manager.Listener ---

    override fun onCapabilitiesProbed(capabilities: SensorCapabilities) {
        var adjustedSettings: ManualCameraSettings? = null
        _uiState.update { state ->
            val clampedIso = state.settings.iso.coerceIn(
                capabilities.isoRange.lower,
                capabilities.isoRange.upper
            )
            val clampedExp = state.settings.shutterSpeedNs.coerceIn(
                capabilities.exposureTimeRangeNs.lower,
                capabilities.exposureTimeRangeNs.upper
            )
            val clampedFocus = state.settings.focusDistanceDiopters.coerceIn(
                0f,
                capabilities.minFocusDistance.coerceAtLeast(0f)
            )
            val safeFps = if (!capabilities.supports4k60) {
                VideoFrameRate.FPS_30
            } else {
                state.settings.videoFrameRate
            }
            val safePhotoFormat = when {
                state.settings.photoFormat == PhotoFormat.RAW_JPEG && !capabilities.supportsRawSensor ->
                    PhotoFormat.JPEG
                state.settings.photoFormat == PhotoFormat.HEIC_10BIT &&
                    capabilities.heicPipeline == HeicCapturePipeline.NONE ->
                    PhotoFormat.JPEG
                else -> state.settings.photoFormat
            }
            val nextSettings = state.settings.copy(
                iso = clampedIso,
                shutterSpeedNs = clampedExp,
                focusDistanceDiopters = clampedFocus,
                videoFrameRate = safeFps,
                photoFormat = safePhotoFormat,
                rawDngEnabled = safePhotoFormat == PhotoFormat.RAW_JPEG
            )
            adjustedSettings = nextSettings
            state.copy(
                capabilities = capabilities,
                settings = nextSettings
            )
        }
        adjustedSettings?.let { camera2Manager.syncSettingsQuietly(it) }
    }

    override fun onCameraOpened(previewSize: Size) {
        _uiState.update {
            it.copy(
                isCameraReady = true,
                errorMessage = null,
                telemetry = it.telemetry.copy(previewSize = previewSize)
            )
        }
    }

    override fun onTelemetryUpdated(telemetry: LiveTelemetry) {
        _uiState.update { state ->
            state.copy(telemetry = telemetry)
        }
    }

    override fun onPeakingFrameReady(frame: PeakingFrame?) {
        _peakingFrame.value = frame
    }

    override fun onStillCaptureStarted() {
        _uiState.update { it.copy(isCapturingStill = true) }
    }

    override fun onStillCaptureShutterUnlocked() {
        _uiState.update { it.copy(isCapturingStill = false) }
    }

    override fun onStillCaptureCompleted(item: CapturedMediaItem?, message: String) {
        _uiState.update { state ->
            state.copy(
                isCapturingStill = false,
                lastCapturedMedia = item ?: state.lastCapturedMedia,
                captureCountSession = if (item != null) state.captureCountSession + 1 else state.captureCountSession
            )
        }
        showBanner(message)
    }

    override fun onRecordingStateChanged(isRecording: Boolean, activeCodecLabel: String?) {
        _uiState.update { state ->
            state.copy(
                isRecordingVideo = isRecording,
                recordingElapsedSec = if (isRecording) 0L else state.recordingElapsedSec,
                telemetry = if (activeCodecLabel != null) {
                    state.telemetry.copy(activeVideoProfileTag = activeCodecLabel)
                } else {
                    state.telemetry
                }
            )
        }
        if (isRecording) {
            startRecordingTimer()
        } else {
            stopRecordingTimer()
        }
    }

    override fun onVideoFinalized(item: CapturedMediaItem?, message: String) {
        _uiState.update { state ->
            state.copy(
                isRecordingVideo = false,
                recordingElapsedSec = 0L,
                lastCapturedMedia = item ?: state.lastCapturedMedia,
                captureCountSession = if (item != null) state.captureCountSession + 1 else state.captureCountSession
            )
        }
        showBanner(message)
    }

    override fun onError(message: String) {
        _uiState.update { it.copy(errorMessage = message) }
    }

    // --- Spirit Level Sensor ---

    private fun registerLevelSensor() {
        gravitySensor?.let {
            sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    private fun unregisterLevelSensor() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event == null || event.values.size < 2) return
        val gx = event.values[0]
        val gy = event.values[1]
        val angleRad = atan2(gx.toDouble(), gy.toDouble())
        val angleDeg = Math.toDegrees(angleRad).toFloat().coerceIn(-45f, 45f)
        smoothedTilt = smoothedTilt * 0.82f + angleDeg * 0.18f
        val rounded = (smoothedTilt * 10f).roundToInt() / 10f
        if (kotlin.math.abs(_tiltDegrees.value - rounded) >= 0.3f) {
            _tiltDegrees.value = rounded
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onCleared() {
        super.onCleared()
        onHostPauseOrStop()
    }
}
