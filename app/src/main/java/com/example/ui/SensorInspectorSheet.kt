package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.camera.ColorAndTonemapUtils
import com.example.camera.SensorCapabilities
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.OpticalMint
import com.example.ui.theme.OpticalMintContainer
import com.example.ui.theme.PrecisionAmber
import com.example.ui.theme.PrecisionAmberContainer
import com.example.ui.theme.SlateElevated
import com.example.ui.theme.TitaniumMuted

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SensorInspectorSheet(
    capabilities: SensorCapabilities,
    onSelectLens: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ObsidianSurface,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.inspector_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "CAMERA ID ${capabilities.cameraId} • ${capabilities.hardwareLevelName}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (capabilities.isLevel3) OpticalMint else PrecisionAmber
                    )
                }
                CapabilityStatusBadge(
                    label = capabilities.hardwareLevelName,
                    enabled = capabilities.isLevel3
                )
            }

            // Verified Capability Badges
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CapabilityStatusBadge("RAW_SENSOR", capabilities.supportsRawSensor)
                CapabilityStatusBadge("MANUAL_SENSOR", capabilities.supportsManualSensor)
                CapabilityStatusBadge("MANUAL_POST", capabilities.supportsManualPostProcessing)
                CapabilityStatusBadge("BURST", capabilities.supportsBurstCapture)
                CapabilityStatusBadge("OIS", capabilities.supportsOis)
                CapabilityStatusBadge("LOG CURVE", capabilities.supportsTonemapContrastCurve)
                CapabilityStatusBadge("HEVC 10-BIT", capabilities.supportsHevcMain10)
                CapabilityStatusBadge("4K 60FPS", capabilities.supports4k60)
                CapabilityStatusBadge("10-BIT HDR", capabilities.supportsDynamicRangeTenBit)
                CapabilityStatusBadge("P010 STILL", capabilities.supportsP010Still)
                CapabilityStatusBadge("HLG10 STREAM", capabilities.supportsHlg10Stream)
                CapabilityStatusBadge("EXTENSION HDR", capabilities.supportsExtensionHdr)
                CapabilityStatusBadge("DISPLAY P3", capabilities.supportsDisplayP3ColorSpace)
            }

            HorizontalDivider(color = HairlineBorder)

            // Sensor Spec Rows
            SpecRow("RAW DNG Output", "${capabilities.rawSize.width} × ${capabilities.rawSize.height}")
            SpecRow("JPEG (Q=100) Output", "${capabilities.jpegSize.width} × ${capabilities.jpegSize.height}")
            SpecRow(
                "10-Bit HEIC Output",
                "${capabilities.heicSize.width} × ${capabilities.heicSize.height} (${capabilities.heicPipeline.label})"
            )
            SpecRow(
                "4K UHD Video",
                "${capabilities.video4kSize.width} × ${capabilities.video4kSize.height} @ ${if (capabilities.supports4k60) "30 / 60fps" else "30fps"}"
            )
            SpecRow("Open-Gate 4:3 Video", "${capabilities.videoOpenGateSize.width} × ${capabilities.videoOpenGateSize.height} @ 30fps")
            SpecRow("Pro Audio Capture", "48 kHz PCM/WAV (1536k) & 320 kbps AAC")
            SpecRow("Max HEVC Bitrate", "${minOf(120, capabilities.maxHevcBitrateMbps)} Mbps (Cap ${capabilities.maxHevcBitrateMbps} Mbps)")
            SpecRow(
                "Shutter Range",
                "${ColorAndTonemapUtils.formatShutterSpeed(capabilities.exposureTimeRangeNs.lower)} – ${
                    ColorAndTonemapUtils.formatShutterSpeed(capabilities.exposureTimeRangeNs.upper)
                }"
            )
            SpecRow("ISO Sensitivity Range", "ISO ${capabilities.isoRange.lower} – ${capabilities.isoRange.upper}")
            SpecRow(
                "Focus Range",
                "∞ – ${ColorAndTonemapUtils.formatFocusDistance(capabilities.minFocusDistance)} (${String.format("%.1fD", capabilities.minFocusDistance)})"
            )
            SpecRow("Tonemap Curve Points", "${capabilities.maxTonemapCurvePoints} pts / channel")

            if (capabilities.availableLenses.isNotEmpty()) {
                HorizontalDivider(color = HairlineBorder)
                Text(
                    text = "DETECTED CAMERA LENSES",
                    style = MaterialTheme.typography.labelMedium,
                    color = TitaniumMuted
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    capabilities.availableLenses.forEach { lens ->
                        val isActive = lens.cameraId == capabilities.cameraId
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isActive) PrecisionAmberContainer else SlateElevated,
                            border = BorderStroke(
                                1.dp,
                                if (isActive) PrecisionAmber else HairlineBorder
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onSelectLens(lens.cameraId) }
                                .testTag("lens_select_${lens.cameraId}")
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = lens.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isActive) PrecisionAmber else MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "ID ${lens.cameraId} • ${lens.hardwareLevelLabel}${if (lens.supportsRaw) " • RAW" else ""}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TitaniumMuted
                                )
                            }
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

@Composable
private fun CapabilityStatusBadge(label: String, enabled: Boolean) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (enabled) OpticalMintContainer else SlateElevated,
        border = BorderStroke(1.dp, if (enabled) OpticalMint.copy(alpha = 0.65f) else HairlineBorder)
    ) {
        Text(
            text = if (enabled) "● $label" else "○ $label",
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) OpticalMint else TitaniumMuted,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun SpecRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = TitaniumMuted
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
