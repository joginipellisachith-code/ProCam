package com.example.ui

import android.graphics.SurfaceTexture
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.CenterFocusStrong
import androidx.compose.material.icons.rounded.GridOn
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.camera.CameraUiState
import com.example.camera.CaptureMode
import com.example.camera.CapturedMediaItem
import com.example.camera.ManualControlTab
import com.example.camera.PeakingFrame
import com.example.camera.VideoAudioFormat
import com.example.camera.VideoFrameRate
import com.example.camera.VideoResolution
import com.example.ui.theme.ChalkWhite
import com.example.ui.theme.CinemaCrimson
import com.example.ui.theme.CinemaCrimsonContainer
import com.example.ui.theme.GunmetalDeck
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.HudGlass
import com.example.ui.theme.OpticalMint
import com.example.ui.theme.OpticalMintContainer
import com.example.ui.theme.PrecisionAmber
import com.example.ui.theme.PrecisionAmberContainer
import com.example.ui.theme.SlateElevated
import com.example.ui.theme.TitaniumMuted
import com.example.ui.theme.VoidBlack
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

@Composable
fun CameraScreen(
    uiState: CameraUiState,
    peakingFrame: PeakingFrame?,
    tiltDegreesFlow: StateFlow<Float>,
    onSurfaceTextureAvailable: (SurfaceTexture) -> Unit,
    onSurfaceTextureDestroyed: () -> Unit,
    onTapToFocus: (Float, Float) -> Unit,
    onSelectMode: (CaptureMode) -> Unit,
    onToggleOis: () -> Unit,
    onToggleRawDng: () -> Unit,
    onToggleFlatLog: () -> Unit,
    onToggleVideoDenoise: () -> Unit,
    onToggleVideoResolution: () -> Unit,
    onToggleVideoFrameRate: () -> Unit,
    onToggleVideoAudioFormat: () -> Unit,
    onToggleFocusPeaking: () -> Unit,
    onCyclePeakingColor: () -> Unit,
    onToggleGrid: () -> Unit,
    onToggleAudioMute: () -> Unit,
    onSelectManualTab: (ManualControlTab?) -> Unit,
    onSetShutterAuto: (Boolean) -> Unit,
    onSetShutterNs: (Long) -> Unit,
    onSetIsoAuto: (Boolean) -> Unit,
    onSetIso: (Int) -> Unit,
    onSetFocusAuto: (Boolean) -> Unit,
    onSetFocusDistance: (Float) -> Unit,
    onSetWbAuto: (Boolean) -> Unit,
    onSetKelvinWb: (Int) -> Unit,
    onResetAllAuto: () -> Unit,
    onShutterPressed: () -> Unit,
    onCycleLens: () -> Unit,
    onSelectLens: (String) -> Unit,
    onOpenInspector: () -> Unit,
    onDismissInspector: () -> Unit,
    onOpenMedia: (CapturedMediaItem) -> Unit,
    onClearError: () -> Unit
) {
    val portraitAspect = when (uiState.settings.mode) {
        CaptureMode.PHOTO_RAW -> 3f / 4f
        CaptureMode.VIDEO_PRO -> when (uiState.settings.videoResolution) {
            VideoResolution.UHD_4K -> 9f / 16f
            VideoResolution.OPEN_GATE_4_3 -> 3f / 4f
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(VoidBlack)
    ) {
        // 1. Live Optical Viewfinder + Focus Peaking + Grid + Level
        CameraViewfinder(
            previewSize = uiState.telemetry.previewSize,
            sensorOrientation = uiState.capabilities.sensorOrientation,
            targetAspectPortrait = portraitAspect,
            peakingFrame = peakingFrame,
            showGrid = uiState.settings.gridEnabled,
            showLevel = uiState.settings.levelEnabled,
            tiltDegreesFlow = tiltDegreesFlow,
            focusTapPoint = uiState.focusTapPoint,
            isCapturingStill = uiState.isCapturingStill,
            onSurfaceTextureAvailable = onSurfaceTextureAvailable,
            onSurfaceTextureDestroyed = onSurfaceTextureDestroyed,
            onTapToFocus = onTapToFocus,
            modifier = Modifier.fillMaxSize()
        )

        // Top subtle scrim for crisp telemetry legibility
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(156.dp)
                .align(Alignment.TopCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(VoidBlack.copy(alpha = 0.88f), Color.Transparent)
                    )
                )
        )

        // Bottom subtle scrim for manual dials and shutter deck
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(270.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, VoidBlack.copy(alpha = 0.94f))
                    )
                )
        )

        // 2. Top Cinema Telemetry & Pipeline Controls
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 8.dp, start = 12.dp, end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Primary Hardware Status Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Hardware Inspector Trigger Badge
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = HudGlass,
                    border = BorderStroke(
                        1.dp,
                        if (uiState.capabilities.isLevel3) OpticalMint.copy(alpha = 0.65f) else HairlineBorder
                    ),
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onOpenInspector)
                        .testTag("sensor_inspector_button")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Memory,
                            contentDescription = stringResource(R.string.cd_sensor_inspector),
                            tint = if (uiState.capabilities.isLevel3) OpticalMint else PrecisionAmber,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "${uiState.capabilities.hardwareLevelName} • ${uiState.telemetry.activePipelineTag}",
                            style = MaterialTheme.typography.labelSmall,
                            color = ChalkWhite
                        )
                    }
                }

                // Right Quick HUD Icon Toggles (Focus Peaking, Grid, Mic)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onToggleFocusPeaking,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("toggle_focus_peaking_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CenterFocusStrong,
                            contentDescription = stringResource(R.string.cd_toggle_peaking),
                            tint = if (uiState.settings.focusPeakingEnabled) OpticalMint else TitaniumMuted
                        )
                    }
                    IconButton(
                        onClick = onToggleGrid,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("toggle_grid_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.GridOn,
                            contentDescription = stringResource(R.string.cd_toggle_grid),
                            tint = if (uiState.settings.gridEnabled) PrecisionAmber else TitaniumMuted
                        )
                    }
                    if (uiState.settings.mode == CaptureMode.VIDEO_PRO) {
                        IconButton(
                            onClick = onToggleAudioMute,
                            enabled = !uiState.isRecordingVideo,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("toggle_audio_button")
                        ) {
                            Icon(
                                imageVector = if (uiState.settings.audioMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                contentDescription = stringResource(R.string.cd_toggle_audio),
                                tint = if (uiState.settings.audioMuted) CinemaCrimson else ChalkWhite
                            )
                        }
                    }
                }
            }

            // Secondary Mode-Specific Optical Pipeline Strip
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (uiState.settings.mode == CaptureMode.PHOTO_RAW) {
                    PipelineToggleChip(
                        label = if (uiState.settings.rawDngEnabled && uiState.capabilities.supportsRawSensor) {
                            "${stringResource(R.string.label_raw_dng)} ${uiState.capabilities.rawSize.width}×${uiState.capabilities.rawSize.height}"
                        } else {
                            "${stringResource(R.string.label_jpg_only)} ${uiState.capabilities.jpegSize.width}×${uiState.capabilities.jpegSize.height}"
                        },
                        active = uiState.settings.rawDngEnabled && uiState.capabilities.supportsRawSensor,
                        activeColor = PrecisionAmber,
                        activeContainer = PrecisionAmberContainer,
                        testTag = "toggle_raw_dng_chip",
                        onClick = onToggleRawDng
                    )
                } else {
                    // Pro Video Resolution Toggle (4K UHD vs Open-Gate 4:3)
                    val res = uiState.settings.videoResolution
                    PipelineToggleChip(
                        label = "${res.shortLabel} ${res.detailLabel}",
                        active = res == VideoResolution.OPEN_GATE_4_3,
                        activeColor = PrecisionAmber,
                        activeContainer = PrecisionAmberContainer,
                        enabled = !uiState.isRecordingVideo,
                        testTag = "toggle_video_resolution_chip",
                        onClick = onToggleVideoResolution
                    )

                    // 30 FPS / 60 FPS Toggle (4K UHD 60fps when hardware-supported)
                    val is60Fps = uiState.settings.videoFrameRate == VideoFrameRate.FPS_60 &&
                        uiState.settings.videoResolution == VideoResolution.UHD_4K &&
                        uiState.capabilities.supports4k60
                    PipelineToggleChip(
                        label = if (is60Fps) {
                            stringResource(R.string.label_fps_60)
                        } else {
                            stringResource(R.string.label_fps_30)
                        },
                        active = is60Fps,
                        activeColor = PrecisionAmber,
                        activeContainer = PrecisionAmberContainer,
                        enabled = !uiState.isRecordingVideo,
                        testTag = "toggle_video_fps_chip",
                        onClick = onToggleVideoFrameRate
                    )

                    // Flat / Log Profile Toggle
                    PipelineToggleChip(
                        label = if (uiState.settings.flatLogEnabled) {
                            stringResource(R.string.label_flat_log)
                        } else {
                            stringResource(R.string.label_hq_clarity)
                        },
                        active = uiState.settings.flatLogEnabled,
                        activeColor = OpticalMint,
                        activeContainer = OpticalMintContainer,
                        enabled = !uiState.isRecordingVideo,
                        testTag = "toggle_flat_log_chip",
                        onClick = onToggleFlatLog
                    )

                    // Video Noise Reduction Toggle (NR CLEAN vs NR MIN when shooting Rear Flat/Log)
                    if (!uiState.capabilities.isFrontFacing && uiState.settings.flatLogEnabled) {
                        PipelineToggleChip(
                            label = if (uiState.settings.videoCleanDenoiseEnabled) {
                                stringResource(R.string.label_nr_clean)
                            } else {
                                stringResource(R.string.label_nr_min)
                            },
                            active = uiState.settings.videoCleanDenoiseEnabled,
                            activeColor = OpticalMint,
                            activeContainer = OpticalMintContainer,
                            testTag = "toggle_video_denoise_chip",
                            onClick = onToggleVideoDenoise
                        )
                    }

                    // Pro Audio Format Toggle (320 kbps AAC 48kHz vs Uncompressed PCM/WAV 48kHz)
                    if (!uiState.settings.audioMuted) {
                        val isPcmWav = uiState.settings.videoAudioFormat == VideoAudioFormat.PCM_WAV
                        PipelineToggleChip(
                            label = if (isPcmWav) {
                                stringResource(R.string.label_audio_pcm_wav)
                            } else {
                                stringResource(R.string.label_audio_aac_320k)
                            },
                            active = isPcmWav,
                            activeColor = PrecisionAmber,
                            activeContainer = PrecisionAmberContainer,
                            enabled = !uiState.isRecordingVideo,
                            testTag = "toggle_audio_format_chip",
                            onClick = onToggleVideoAudioFormat
                        )
                    }

                    // Active 10-Bit Bitrate Readout Pill
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = HudGlass,
                        border = BorderStroke(1.dp, HairlineBorder)
                    ) {
                        Text(
                            text = uiState.telemetry.activeVideoProfileTag,
                            style = MaterialTheme.typography.labelSmall,
                            color = ChalkWhite,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                        )
                    }
                }

                // Optical Image Stabilization (OIS) Toggle
                PipelineToggleChip(
                    label = if (uiState.settings.oisEnabled && uiState.capabilities.supportsOis) {
                        "OIS ON"
                    } else if (uiState.capabilities.supportsOis) {
                        "OIS OFF"
                    } else {
                        "NO OIS"
                    },
                    active = uiState.settings.oisEnabled && uiState.capabilities.supportsOis,
                    activeColor = OpticalMint,
                    activeContainer = OpticalMintContainer,
                    testTag = "toggle_ois_chip",
                    onClick = onToggleOis
                )
            }

            // Live Recording Timecode Banner
            AnimatedVisibility(
                visible = uiState.isRecordingVideo,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = CinemaCrimsonContainer,
                        border = BorderStroke(1.dp, CinemaCrimson)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(CinemaCrimson)
                            )
                            Text(
                                text = "REC ${formatTimecode(uiState.recordingElapsedSec)}",
                                style = MaterialTheme.typography.labelLarge,
                                color = ChalkWhite,
                                modifier = Modifier.testTag("recording_timecode_text")
                            )
                        }
                    }
                }
            }

            // Transient Status / Save Confirmation Toast Banner
            AnimatedVisibility(
                visible = uiState.statusBanner != null,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                uiState.statusBanner?.let { banner ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = HudGlass,
                            border = BorderStroke(1.dp, OpticalMint.copy(alpha = 0.6f))
                        ) {
                            Text(
                                text = banner,
                                style = MaterialTheme.typography.labelMedium,
                                color = OpticalMint,
                                modifier = Modifier
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                                    .testTag("status_banner_text")
                            )
                        }
                    }
                }
            }

            // Error Notification Banner
            AnimatedVisibility(
                visible = uiState.errorMessage != null,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                uiState.errorMessage?.let { err ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = CinemaCrimsonContainer,
                        border = BorderStroke(1.dp, CinemaCrimson),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onClearError)
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelMedium,
                            color = ChalkWhite,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                        )
                    }
                }
            }
        }

        // 3. Bottom Manual Controls + Mode Switcher + Shutter Deck
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            ManualControlsPanel(
                capabilities = uiState.capabilities,
                settings = uiState.settings,
                telemetry = uiState.telemetry,
                activeTab = uiState.activeManualTab,
                onSelectTab = onSelectManualTab,
                onSetShutterAuto = onSetShutterAuto,
                onSetShutterNs = onSetShutterNs,
                onSetIsoAuto = onSetIsoAuto,
                onSetIso = onSetIso,
                onSetFocusAuto = onSetFocusAuto,
                onSetFocusDistance = onSetFocusDistance,
                onSetWbAuto = onSetWbAuto,
                onSetKelvinWb = onSetKelvinWb,
                onCyclePeakingColor = onCyclePeakingColor,
                onResetAllAuto = onResetAllAuto
            )

            // Mode Switcher Pill (RAW PHOTO | PRO VIDEO)
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(22.dp))
                    .background(HudGlass)
                    .border(1.dp, HairlineBorder, RoundedCornerShape(22.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ModePillButton(
                    label = stringResource(R.string.mode_photo_raw),
                    selected = uiState.settings.mode == CaptureMode.PHOTO_RAW,
                    enabled = !uiState.isRecordingVideo,
                    testTag = "mode_photo_raw_button",
                    onClick = { onSelectMode(CaptureMode.PHOTO_RAW) }
                )
                ModePillButton(
                    label = stringResource(R.string.mode_video_pro),
                    selected = uiState.settings.mode == CaptureMode.VIDEO_PRO,
                    enabled = !uiState.isRecordingVideo,
                    testTag = "mode_video_pro_button",
                    onClick = { onSelectMode(CaptureMode.VIDEO_PRO) }
                )
            }

            // Shutter & Lens Action Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Left: Last Captured Media Thumbnail
                GalleryThumbnailButton(
                    lastMedia = uiState.lastCapturedMedia,
                    onClick = {
                        uiState.lastCapturedMedia?.let(onOpenMedia)
                    }
                )

                // Center: Precision Cinema Shutter / Record Trigger
                CinemaShutterButton(
                    mode = uiState.settings.mode,
                    isRecording = uiState.isRecordingVideo,
                    isCapturing = uiState.isCapturingStill,
                    enabled = uiState.isCameraReady,
                    onClick = onShutterPressed
                )

                // Right: Lens Switcher Button
                LensSwitchButton(
                    focalLengthMm = uiState.capabilities.focalLengthMm,
                    isFront = uiState.capabilities.isFrontFacing,
                    enabled = !uiState.isRecordingVideo && uiState.capabilities.availableLenses.size > 1,
                    onClick = onCycleLens
                )
            }
        }
    }

    if (uiState.showInspectorSheet) {
        SensorInspectorSheet(
            capabilities = uiState.capabilities,
            onSelectLens = onSelectLens,
            onDismiss = onDismissInspector
        )
    }
}

@Composable
private fun PipelineToggleChip(
    label: String,
    active: Boolean,
    activeColor: Color,
    activeContainer: Color,
    testTag: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (active) activeContainer else HudGlass,
        border = BorderStroke(1.dp, if (active) activeColor else HairlineBorder),
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.45f)
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .testTag(testTag)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) activeColor else TitaniumMuted,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun ModePillButton(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    val bg by animateColorAsState(
        targetValue = if (selected) PrecisionAmber else Color.Transparent,
        label = "mode_pill_bg"
    )
    val fg by animateColorAsState(
        targetValue = if (selected) VoidBlack else TitaniumMuted,
        label = "mode_pill_fg"
    )
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(18.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 9.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = fg
        )
    }
}

@Composable
private fun CinemaShutterButton(
    mode: CaptureMode,
    isRecording: Boolean,
    isCapturing: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val innerSize by animateDpAsState(
        targetValue = when {
            isRecording -> 28.dp
            isCapturing -> 50.dp
            else -> 58.dp
        },
        label = "shutter_inner_size"
    )
    val innerRadius by animateDpAsState(
        targetValue = if (isRecording) 8.dp else 29.dp,
        label = "shutter_inner_radius"
    )
    val innerColor by animateColorAsState(
        targetValue = when {
            mode == CaptureMode.VIDEO_PRO -> CinemaCrimson
            isCapturing -> PrecisionAmber
            else -> ChalkWhite
        },
        label = "shutter_inner_color"
    )
    val cd = when {
        mode == CaptureMode.PHOTO_RAW -> stringResource(R.string.cd_shutter_capture)
        isRecording -> stringResource(R.string.cd_record_stop)
        else -> stringResource(R.string.cd_record_start)
    }

    Box(
        modifier = Modifier
            .size(76.dp)
            .clip(CircleShape)
            .border(
                width = 3.5.dp,
                color = if (isRecording) CinemaCrimson else ChalkWhite.copy(alpha = 0.9f),
                shape = CircleShape
            )
            .background(VoidBlack.copy(alpha = 0.35f))
            .clickable(enabled = enabled, onClickLabel = cd, onClick = onClick)
            .testTag("primary_shutter_button"),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(innerSize)
                .clip(RoundedCornerShape(innerRadius))
                .background(innerColor)
        )
    }
}

@Composable
private fun GalleryThumbnailButton(
    lastMedia: CapturedMediaItem?,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(54.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(GunmetalDeck)
            .border(1.2.dp, HairlineBorder, RoundedCornerShape(14.dp))
            .clickable(enabled = lastMedia != null, onClick = onClick)
            .testTag("gallery_thumbnail_button"),
        contentAlignment = Alignment.Center
    ) {
        if (lastMedia != null && lastMedia.mimeType.startsWith("image/")) {
            AsyncImage(
                model = lastMedia.thumbnailUri,
                contentDescription = stringResource(R.string.cd_open_gallery),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (lastMedia.mimeType.contains("dng")) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(VoidBlack.copy(alpha = 0.7f))
                        .padding(vertical = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "DNG",
                        style = MaterialTheme.typography.labelSmall,
                        color = PrecisionAmber
                    )
                }
            }
        } else if (lastMedia != null && lastMedia.mimeType.startsWith("video/")) {
            Icon(
                imageVector = Icons.Rounded.PlayArrow,
                contentDescription = stringResource(R.string.cd_open_gallery),
                tint = CinemaCrimson,
                modifier = Modifier.size(28.dp)
            )
        } else {
            Icon(
                imageVector = Icons.Rounded.PhotoLibrary,
                contentDescription = stringResource(R.string.cd_open_gallery),
                tint = TitaniumMuted,
                modifier = Modifier.size(22.dp)
            )
        }
    }
}

@Composable
private fun LensSwitchButton(
    focalLengthMm: Float,
    isFront: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = GunmetalDeck,
        border = BorderStroke(1.2.dp, HairlineBorder),
        modifier = Modifier
            .size(54.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .testTag("lens_switch_button")
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Rounded.Cameraswitch,
                contentDescription = stringResource(R.string.cd_switch_lens),
                tint = if (enabled) ChalkWhite else TitaniumMuted,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = if (isFront) "FRONT" else String.format(Locale.US, "%.1fmm", focalLengthMm),
                style = MaterialTheme.typography.labelSmall,
                color = PrecisionAmber
            )
        }
    }
}

private fun formatTimecode(totalSeconds: Long): String {
    val hrs = totalSeconds / 3600
    val mins = (totalSeconds % 3600) / 60
    val secs = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
}
