package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.camera.CaptureMode
import com.example.camera.ColorAndTonemapUtils
import com.example.camera.LiveTelemetry
import com.example.camera.ManualCameraSettings
import com.example.camera.ManualControlTab
import com.example.camera.SensorCapabilities
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.HudGlass
import com.example.ui.theme.OpticalMint
import com.example.ui.theme.PrecisionAmber
import com.example.ui.theme.PrecisionAmberContainer
import com.example.ui.theme.SlateElevated
import kotlin.math.roundToInt

/**
 * Cinema-grade manual exposure, focus, and Kelvin WB strip with expandable precision sliders.
 */
@Composable
fun ManualControlsPanel(
    capabilities: SensorCapabilities,
    settings: ManualCameraSettings,
    telemetry: LiveTelemetry,
    activeTab: ManualControlTab?,
    onSelectTab: (ManualControlTab) -> Unit,
    onSetShutterAuto: (Boolean) -> Unit,
    onSetShutterNs: (Long) -> Unit,
    onSetIsoAuto: (Boolean) -> Unit,
    onSetIso: (Int) -> Unit,
    onSetFocusAuto: (Boolean) -> Unit,
    onSetFocusDistance: (Float) -> Unit,
    onSetWbAuto: (Boolean) -> Unit,
    onSetKelvinWb: (Int) -> Unit,
    onCyclePeakingColor: () -> Unit,
    onResetAllAuto: () -> Unit,
    modifier: Modifier = Modifier
) {
    val hasAnyManual = !settings.shutterAuto || !settings.isoAuto || !settings.focusAuto || !settings.wbAuto

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Expandable Precision Slider Drawer (Liquid Spring Rise)
        AnimatedVisibility(
            visible = activeTab != null,
            enter = fadeIn() +
                expandVertically(animationSpec = LiquidSprings.fluidIntSize, expandFrom = Alignment.Bottom) +
                scaleIn(initialScale = 0.94f, animationSpec = LiquidSprings.bouncyFloat),
            exit = fadeOut() +
                shrinkVertically(animationSpec = LiquidSprings.fluidIntSize, shrinkTowards = Alignment.Bottom) +
                scaleOut(targetScale = 0.95f)
        ) {
            if (activeTab != null) {
                androidx.compose.foundation.layout.Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .liquidGlass(
                            shape = RoundedCornerShape(18.dp),
                            accentColor = PrecisionAmber,
                            isActive = false
                        )
                ) {
                    when (activeTab) {
                        ManualControlTab.SHUTTER -> ShutterSliderDrawer(
                            capabilities = capabilities,
                            settings = settings,
                            telemetry = telemetry,
                            onSetAuto = onSetShutterAuto,
                            onSetShutterNs = onSetShutterNs
                        )
                        ManualControlTab.ISO -> IsoSliderDrawer(
                            capabilities = capabilities,
                            settings = settings,
                            telemetry = telemetry,
                            onSetAuto = onSetIsoAuto,
                            onSetIso = onSetIso
                        )
                        ManualControlTab.FOCUS -> FocusSliderDrawer(
                            capabilities = capabilities,
                            settings = settings,
                            telemetry = telemetry,
                            onSetAuto = onSetFocusAuto,
                            onSetFocusDistance = onSetFocusDistance,
                            onCyclePeakingColor = onCyclePeakingColor
                        )
                        ManualControlTab.WB -> WhiteBalanceSliderDrawer(
                            settings = settings,
                            onSetAuto = onSetWbAuto,
                            onSetKelvin = onSetKelvinWb
                        )
                    }
                }
            }
        }

        // 4-Parameter Telemetry Selector Bar (Liquid Frosted Capsule)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .liquidGlass(
                    shape = RoundedCornerShape(16.dp),
                    accentColor = PrecisionAmber,
                    isActive = hasAnyManual
                )
                .padding(horizontal = 6.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val shutterText = ColorAndTonemapUtils.formatShutterSpeed(
                if (settings.shutterAuto) telemetry.exposureTimeNs else settings.shutterSpeedNs
            )
            val isoText = (if (settings.isoAuto) telemetry.iso else settings.iso).toString()
            val focusText = if (settings.focusAuto) {
                telemetry.afStateLabel
            } else {
                ColorAndTonemapUtils.formatFocusDistance(settings.focusDistanceDiopters)
            }
            val wbText = if (settings.wbAuto) "AWB" else "${settings.kelvinWb}K"

            ManualParamCell(
                label = "S",
                value = shutterText,
                isManual = !settings.shutterAuto,
                isSelected = activeTab == ManualControlTab.SHUTTER,
                testTag = "manual_tab_shutter",
                onClick = { onSelectTab(ManualControlTab.SHUTTER) },
                modifier = Modifier.weight(1f)
            )
            ManualParamCell(
                label = "ISO",
                value = isoText,
                isManual = !settings.isoAuto,
                isSelected = activeTab == ManualControlTab.ISO,
                testTag = "manual_tab_iso",
                onClick = { onSelectTab(ManualControlTab.ISO) },
                modifier = Modifier.weight(1f)
            )
            ManualParamCell(
                label = "MF",
                value = focusText,
                isManual = !settings.focusAuto,
                isSelected = activeTab == ManualControlTab.FOCUS,
                testTag = "manual_tab_focus",
                onClick = { onSelectTab(ManualControlTab.FOCUS) },
                modifier = Modifier.weight(1f)
            )
            ManualParamCell(
                label = "WB",
                value = wbText,
                isManual = !settings.wbAuto,
                isSelected = activeTab == ManualControlTab.WB,
                testTag = "manual_tab_wb",
                onClick = { onSelectTab(ManualControlTab.WB) },
                modifier = Modifier.weight(1f)
            )

            if (hasAnyManual) {
                IconButton(
                    onClick = onResetAllAuto,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("manual_reset_auto_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = stringResource(R.string.cd_reset_manual),
                        tint = PrecisionAmber
                    )
                }
            }
        }
    }
}

@Composable
private fun ManualParamCell(
    label: String,
    value: String,
    isManual: Boolean,
    isSelected: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bg by animateColorAsState(
        targetValue = if (isSelected) PrecisionAmberContainer else androidx.compose.ui.graphics.Color.Transparent,
        animationSpec = LiquidSprings.fluidColor,
        label = "manual_cell_bg_$testTag"
    )
    val valueColor by animateColorAsState(
        targetValue = if (isSelected || isManual) PrecisionAmber else MaterialTheme.colorScheme.onSurface,
        animationSpec = LiquidSprings.fluidColor,
        label = "manual_cell_fg_$testTag"
    )

    Column(
        modifier = modifier
            .clip(RoundedCornerShape(11.dp))
            .background(bg)
            .liquidClickable(
                pressedScale = 0.92f,
                rippleColor = PrecisionAmber,
                onClick = onClick
            )
            .padding(vertical = 8.dp, horizontal = 4.dp)
            .testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (isManual) PrecisionAmber else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = valueColor,
            maxLines = 1
        )
    }
}

@Composable
private fun ShutterSliderDrawer(
    capabilities: SensorCapabilities,
    settings: ManualCameraSettings,
    telemetry: LiveTelemetry,
    onSetAuto: (Boolean) -> Unit,
    onSetShutterNs: (Long) -> Unit
) {
    val minNs = capabilities.exposureTimeRangeNs.lower.coerceAtLeast(100_000L)
    val maxNs = if (settings.mode == CaptureMode.VIDEO_PRO) {
        minOf(capabilities.exposureTimeRangeNs.upper, 33_333_333L).coerceAtLeast(minNs + 10_000L)
    } else {
        minOf(capabilities.exposureTimeRangeNs.upper, 4_000_000_000L).coerceAtLeast(minNs + 10_000L)
    }
    val activeNs = if (settings.shutterAuto) telemetry.exposureTimeNs else settings.shutterSpeedNs
    val externalPos = ColorAndTonemapUtils.exposureNsToSlider(activeNs, minNs, maxNs)

    var isDragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(externalPos) }
    val displayPos = if (isDragging) dragPos else externalPos
    val displayNs = if (isDragging) ColorAndTonemapUtils.sliderToExposureNs(dragPos, minNs, maxNs) else activeNs

    Column(modifier = Modifier.padding(12.dp)) {
        DrawerHeader(
            title = stringResource(R.string.label_shutter),
            readout = "${ColorAndTonemapUtils.formatShutterSpeed(displayNs)} (${ColorAndTonemapUtils.formatShutterMs(displayNs)})",
            isAuto = settings.shutterAuto && !isDragging,
            autoTag = "shutter_auto_toggle",
            onToggleAuto = {
                isDragging = false
                onSetAuto(!settings.shutterAuto)
            }
        )
        Slider(
            value = displayPos,
            onValueChange = { frac ->
                isDragging = true
                dragPos = frac
                onSetShutterNs(ColorAndTonemapUtils.sliderToExposureNs(frac, minNs, maxNs))
            },
            onValueChangeFinished = {
                isDragging = false
            },
            colors = SliderDefaults.colors(
                thumbColor = PrecisionAmber,
                activeTrackColor = PrecisionAmber,
                inactiveTrackColor = SlateElevated
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("shutter_speed_slider")
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val presets = if (settings.mode == CaptureMode.VIDEO_PRO) {
                listOf(
                    "1/2000" to 500_000L,
                    "1/500" to 2_000_000L,
                    "1/120" to 8_333_333L,
                    "1/60" to 16_666_667L,
                    "1/30" to 33_333_333L
                )
            } else {
                listOf(
                    "1/1000" to 1_000_000L,
                    "1/250" to 4_000_000L,
                    "1/60" to 16_666_667L,
                    "1/30" to 33_333_333L,
                    "1/10" to 100_000_000L
                )
            }
            presets.forEach { (label, ns) ->
                if (ns in minNs..maxNs) {
                    PresetChip(
                        label = label,
                        selected = !settings.shutterAuto && kotlin.math.abs(settings.shutterSpeedNs - ns) < ns * 0.12,
                        onClick = {
                            isDragging = false
                            onSetShutterNs(ns)
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun IsoSliderDrawer(
    capabilities: SensorCapabilities,
    settings: ManualCameraSettings,
    telemetry: LiveTelemetry,
    onSetAuto: (Boolean) -> Unit,
    onSetIso: (Int) -> Unit
) {
    val minIso = capabilities.isoRange.lower
    val maxIso = capabilities.isoRange.upper.coerceAtLeast(minIso + 100)
    val activeIso = (if (settings.isoAuto) telemetry.iso else settings.iso).coerceIn(minIso, maxIso)
    val externalPos = ColorAndTonemapUtils.isoToSlider(activeIso, minIso, maxIso)

    var isDragging by remember { mutableStateOf(false) }
    var dragPos by remember { mutableFloatStateOf(externalPos) }
    val displayPos = if (isDragging) dragPos else externalPos
    val displayIso = if (isDragging) ColorAndTonemapUtils.sliderToIso(dragPos, minIso, maxIso) else activeIso

    Column(modifier = Modifier.padding(12.dp)) {
        DrawerHeader(
            title = stringResource(R.string.label_iso),
            readout = "ISO $displayIso",
            isAuto = settings.isoAuto && !isDragging,
            autoTag = "iso_auto_toggle",
            onToggleAuto = {
                isDragging = false
                onSetAuto(!settings.isoAuto)
            }
        )
        Slider(
            value = displayPos,
            valueRange = 0f..1f,
            onValueChange = { frac ->
                isDragging = true
                dragPos = frac
                val quantized = ColorAndTonemapUtils.sliderToIso(frac, minIso, maxIso)
                onSetIso(quantized)
            },
            onValueChangeFinished = {
                isDragging = false
            },
            colors = SliderDefaults.colors(
                thumbColor = PrecisionAmber,
                activeTrackColor = PrecisionAmber,
                inactiveTrackColor = SlateElevated
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("iso_slider")
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(50, 100, 200, 400, 800, 1600).filter {
                it in minIso..maxIso
            }.take(5).forEach { isoVal ->
                PresetChip(
                    label = "$isoVal",
                    selected = !settings.isoAuto && settings.iso == isoVal,
                    onClick = {
                        isDragging = false
                        onSetIso(isoVal)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun FocusSliderDrawer(
    capabilities: SensorCapabilities,
    settings: ManualCameraSettings,
    telemetry: LiveTelemetry,
    onSetAuto: (Boolean) -> Unit,
    onSetFocusDistance: (Float) -> Unit,
    onCyclePeakingColor: () -> Unit
) {
    val maxD = capabilities.minFocusDistance.coerceAtLeast(1.0f)
    val activeD = (if (settings.focusAuto) telemetry.focusDistanceDiopters else settings.focusDistanceDiopters)
        .coerceIn(0f, maxD)

    var isDragging by remember { mutableStateOf(false) }
    var dragD by remember { mutableFloatStateOf(activeD) }
    val displayD = if (isDragging) dragD else activeD

    Column(modifier = Modifier.padding(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = stringResource(R.string.label_focus),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "${ColorAndTonemapUtils.formatFocusDistance(displayD)} (${String.format("%.2fD", displayD)})",
                    style = MaterialTheme.typography.labelLarge,
                    color = if (settings.focusAuto && !isDragging) MaterialTheme.colorScheme.onSurface else PrecisionAmber
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = SlateElevated,
                    border = BorderStroke(1.dp, if (settings.focusPeakingEnabled) OpticalMint else HairlineBorder),
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onCyclePeakingColor)
                        .testTag("peaking_color_chip")
                ) {
                    Text(
                        text = "PEAK ${settings.peakingColor.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (settings.focusPeakingEnabled) OpticalMint else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
                AutoTogglePill(
                    isAuto = settings.focusAuto && !isDragging,
                    tag = "focus_auto_toggle",
                    onClick = {
                        isDragging = false
                        onSetAuto(!settings.focusAuto)
                    }
                )
            }
        }
        Slider(
            value = displayD,
            valueRange = 0f..maxD,
            onValueChange = { d ->
                isDragging = true
                dragD = d
                onSetFocusDistance(d)
            },
            onValueChangeFinished = {
                isDragging = false
            },
            colors = SliderDefaults.colors(
                thumbColor = PrecisionAmber,
                activeTrackColor = PrecisionAmber,
                inactiveTrackColor = SlateElevated
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("focus_distance_slider")
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "∞" to 0.0f,
                "3m" to 0.33f,
                "1m" to 1.0f,
                "30cm" to 3.3f,
                "MACRO" to maxD
            ).filter { it.second <= maxD + 0.01f }.forEach { (label, diopters) ->
                val clamped = diopters.coerceAtMost(maxD)
                PresetChip(
                    label = label,
                    selected = !settings.focusAuto && kotlin.math.abs(settings.focusDistanceDiopters - clamped) < 0.15f,
                    onClick = {
                        isDragging = false
                        onSetFocusDistance(clamped)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun WhiteBalanceSliderDrawer(
    settings: ManualCameraSettings,
    onSetAuto: (Boolean) -> Unit,
    onSetKelvin: (Int) -> Unit
) {
    var isDragging by remember { mutableStateOf(false) }
    var dragKelvin by remember { mutableFloatStateOf(settings.kelvinWb.toFloat()) }
    val displayKelvin = if (isDragging) ((dragKelvin / 100f).roundToInt() * 100).coerceIn(2000, 10000) else settings.kelvinWb

    Column(modifier = Modifier.padding(12.dp)) {
        DrawerHeader(
            title = stringResource(R.string.label_wb),
            readout = if (settings.wbAuto && !isDragging) "AUTO WB" else "${displayKelvin}K",
            isAuto = settings.wbAuto && !isDragging,
            autoTag = "wb_auto_toggle",
            onToggleAuto = {
                isDragging = false
                onSetAuto(!settings.wbAuto)
            }
        )
        Slider(
            value = if (isDragging) dragKelvin else settings.kelvinWb.toFloat(),
            valueRange = 2000f..10000f,
            onValueChange = { value ->
                isDragging = true
                dragKelvin = value
                val snapped = ((value / 100f).roundToInt() * 100).coerceIn(2000, 10000)
                onSetKelvin(snapped)
            },
            onValueChangeFinished = {
                isDragging = false
            },
            colors = SliderDefaults.colors(
                thumbColor = PrecisionAmber,
                activeTrackColor = PrecisionAmber,
                inactiveTrackColor = SlateElevated
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("kelvin_wb_slider")
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(
                "3200K" to 3200,
                "4400K" to 4400,
                "5600K" to 5600,
                "6500K" to 6500,
                "8000K" to 8000
            ).forEach { (label, k) ->
                PresetChip(
                    label = label,
                    selected = !settings.wbAuto && settings.kelvinWb == k,
                    onClick = {
                        isDragging = false
                        onSetKelvin(k)
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun DrawerHeader(
    title: String,
    readout: String,
    isAuto: Boolean,
    autoTag: String,
    onToggleAuto: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = readout,
                style = MaterialTheme.typography.labelLarge,
                color = if (isAuto) MaterialTheme.colorScheme.onSurface else PrecisionAmber
            )
        }
        AutoTogglePill(isAuto = isAuto, tag = autoTag, onClick = onToggleAuto)
    }
}

@Composable
private fun AutoTogglePill(
    isAuto: Boolean,
    tag: String,
    onClick: () -> Unit
) {
    androidx.compose.foundation.layout.Box(
        modifier = Modifier
            .liquidGlass(
                shape = RoundedCornerShape(10.dp),
                baseColor = if (isAuto) PrecisionAmberContainer else SlateElevated,
                accentColor = PrecisionAmber,
                isActive = isAuto
            )
            .liquidClickable(
                pressedScale = 0.91f,
                rippleColor = PrecisionAmber,
                onClick = onClick
            )
            .testTag(tag)
    ) {
        Text(
            text = if (isAuto) stringResource(R.string.label_auto) else stringResource(R.string.label_manual),
            style = MaterialTheme.typography.labelMedium,
            color = if (isAuto) PrecisionAmber else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun PresetChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    androidx.compose.foundation.layout.Box(
        modifier = modifier
            .liquidGlass(
                shape = RoundedCornerShape(10.dp),
                baseColor = if (selected) PrecisionAmberContainer else SlateElevated,
                accentColor = PrecisionAmber,
                isActive = selected
            )
            .liquidClickable(
                pressedScale = 0.91f,
                rippleColor = PrecisionAmber,
                onClick = onClick
            )
    ) {
        BoxCenteredText(
            text = label,
            color = if (selected) PrecisionAmber else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun BoxCenteredText(text: String, color: androidx.compose.ui.graphics.Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 7.dp),
        horizontalArrangement = Arrangement.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            maxLines = 1
        )
    }
}
