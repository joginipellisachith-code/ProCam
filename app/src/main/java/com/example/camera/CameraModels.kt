package com.example.camera

import android.graphics.Bitmap
import android.net.Uri
import android.util.Range
import android.util.Size

enum class CaptureMode {
    PHOTO_RAW,
    VIDEO_PRO
}

enum class PhotoFormat(
    val shortLabel: String,
    val detailLabel: String
) {
    JPEG("JPEG", "JPEG Q=100"),
    HEIC_10BIT("10-Bit HEIC", "10-Bit HDR HEIC (HLG10)"),
    RAW_JPEG("RAW + JPEG", "12-Bit RAW DNG + JPEG Q=100")
}

enum class HeicCapturePipeline(val label: String) {
    EXTENSION_HDR("Vendor HDR Extension (10-Bit HEIC)"),
    P010_HLG10("10-Bit P010 HLG10 + Mertens HDR"),
    HAL_HEIC_8BIT("8-Bit HAL HEIC"),
    YUV420_HEIC_8BIT("8-Bit YUV + Mertens HDR"),
    NONE("Unavailable")
}

enum class VideoResolution(
    val shortLabel: String,
    val detailLabel: String,
    val targetWidth: Int,
    val targetHeight: Int,
    val aspectLabel: String
) {
    UHD_4K(
        shortLabel = "4K UHD",
        detailLabel = "3840×2160",
        targetWidth = 3840,
        targetHeight = 2160,
        aspectLabel = "16:9"
    ),
    OPEN_GATE_4_3(
        shortLabel = "OPEN-GATE",
        detailLabel = "4096×3072",
        targetWidth = 4096,
        targetHeight = 3072,
        aspectLabel = "4:3"
    )
}

enum class VideoFrameRate(
    val fps: Int,
    val shortLabel: String
) {
    FPS_30(30, "30 FPS"),
    FPS_60(60, "60 FPS")
}

enum class VideoAudioFormat(
    val shortLabel: String,
    val detailLabel: String
) {
    AAC_320K("AAC 320K", "320 kbps AAC • 48 kHz"),
    PCM_WAV("PCM WAV", "Uncompressed PCM/WAV • 48 kHz")
}

enum class ManualControlTab(val shortLabel: String) {
    SHUTTER("S"),
    ISO("ISO"),
    FOCUS("MF"),
    WB("WB")
}

enum class PeakingColor(val label: String, val argb: Int) {
    MINT("MINT", 0xEE2EE59D.toInt()),
    CRIMSON("RED", 0xEEE63946.toInt()),
    AMBER("AMBER", 0xEEF5A623.toInt())
}

data class CameraLensInfo(
    val cameraId: String,
    val label: String,
    val focalLengthMm: Float,
    val isFrontFacing: Boolean,
    val hardwareLevelLabel: String,
    val supportsRaw: Boolean
)

data class SensorCapabilities(
    val cameraId: String = "0",
    val hardwareLevelName: String = "PROBING",
    val isLevel3: Boolean = false,
    val supportsRawSensor: Boolean = false,
    val supportsManualSensor: Boolean = false,
    val supportsManualPostProcessing: Boolean = false,
    val supportsBurstCapture: Boolean = false,
    val supportsOis: Boolean = false,
    val supportsTonemapContrastCurve: Boolean = false,
    val maxTonemapCurvePoints: Int = 64,
    val supportsHevcMain10: Boolean = false,
    val supportsDynamicRangeTenBit: Boolean = false,
    val supportsHlg10Stream: Boolean = false,
    val supportsP010Still: Boolean = false,
    val supportsHalHeic: Boolean = false,
    val supportsExtensionHdr: Boolean = false,
    val supportsDisplayP3ColorSpace: Boolean = false,
    val heicPipeline: HeicCapturePipeline = HeicCapturePipeline.NONE,
    val supports4k60: Boolean = false,
    val maxHevcBitrateMbps: Int = 120,
    val rawSize: Size = Size(4096, 3072),
    val jpegSize: Size = Size(4096, 3072),
    val heicSize: Size = Size(4096, 3072),
    val video4kSize: Size = Size(3840, 2160),
    val videoOpenGateSize: Size = Size(4096, 3072),
    val exposureTimeRangeNs: Range<Long> = Range(100_000L, 500_000_000L),
    val isoRange: Range<Int> = Range(50, 6400),
    val aeCompensationRange: Range<Int> = Range(-12, 12),
    val aeCompensationStep: Float = 1f / 3f,
    val activeSensorArray: android.graphics.Rect? = null,
    val minFocusDistance: Float = 10.0f,
    val sensorOrientation: Int = 90,
    val isFrontFacing: Boolean = false,
    val focalLengthMm: Float = 5.4f,
    val minAperture: Float = 0f,
    val photoLowLightFpsRange: Range<Int> = Range(7, 30),
    val videoFpsRange: Range<Int> = Range(30, 30),
    val videoFpsRange60: Range<Int>? = null,
    val availableNoiseReductionModes: Set<Int> = emptySet(),
    val availableEdgeModes: Set<Int> = emptySet(),
    val availableTonemapModes: Set<Int> = emptySet(),
    val availableHotPixelModes: Set<Int> = emptySet(),
    val availableShadingModes: Set<Int> = emptySet(),
    val availableAntibandingModes: Set<Int> = emptySet(),
    val availableAberrationModes: Set<Int> = emptySet(),
    val availableLenses: List<CameraLensInfo> = emptyList()
)

data class ManualCameraSettings(
    val mode: CaptureMode = CaptureMode.PHOTO_RAW,
    val photoFormat: PhotoFormat = PhotoFormat.RAW_JPEG,
    val photoCleanDenoiseEnabled: Boolean = true,
    val shutterAuto: Boolean = true,
    val shutterSpeedNs: Long = 8_333_333L, // 1/120s
    val isoAuto: Boolean = true,
    val iso: Int = 100,
    val focusAuto: Boolean = true,
    val focusDistanceDiopters: Float = 0.5f,
    val wbAuto: Boolean = true,
    val kelvinWb: Int = 5500,
    val oisEnabled: Boolean = true,
    val rawDngEnabled: Boolean = true,
    val flatLogEnabled: Boolean = false,
    val videoCleanDenoiseEnabled: Boolean = true,
    val videoResolution: VideoResolution = VideoResolution.UHD_4K,
    val videoFrameRate: VideoFrameRate = VideoFrameRate.FPS_30,
    val videoAudioFormat: VideoAudioFormat = VideoAudioFormat.AAC_320K,
    val focusPeakingEnabled: Boolean = false,
    val peakingColor: PeakingColor = PeakingColor.MINT,
    val peakingThreshold: Int = 46,
    val gridEnabled: Boolean = true,
    val levelEnabled: Boolean = true,
    val audioMuted: Boolean = false
)

data class LiveTelemetry(
    val exposureTimeNs: Long = 8_333_333L,
    val iso: Int = 100,
    val focusDistanceDiopters: Float = 0.0f,
    val afStateLabel: String = "AF",
    val oisActive: Boolean = false,
    val logCurveActive: Boolean = false,
    val activePipelineTag: String = "NR/EDGE OFF",
    val activeVideoProfileTag: String = "HEVC 10-BIT • 120M",
    val tiltDegrees: Float = 0f,
    val previewSize: Size = Size(1920, 1440)
)

data class CapturedMediaItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val summary: String,
    val thumbnailUri: Uri = uri,
    val timestampMs: Long = System.currentTimeMillis()
)

data class PeakingFrame(
    val bitmap: Bitmap,
    val rotationDegrees: Int,
    val isMirrored: Boolean
)

data class CameraUiState(
    val hasCameraPermission: Boolean = false,
    val hasAudioPermission: Boolean = false,
    val isCameraReady: Boolean = false,
    val isCapturingStill: Boolean = false,
    val isRecordingVideo: Boolean = false,
    val recordingElapsedSec: Long = 0L,
    val capabilities: SensorCapabilities = SensorCapabilities(),
    val settings: ManualCameraSettings = ManualCameraSettings(),
    val telemetry: LiveTelemetry = LiveTelemetry(),
    val activeManualTab: ManualControlTab? = null,
    val showInspectorSheet: Boolean = false,
    val lastCapturedMedia: CapturedMediaItem? = null,
    val captureCountSession: Int = 0,
    val statusBanner: String? = null,
    val errorMessage: String? = null,
    val focusTapPoint: Pair<Float, Float>? = null
)
