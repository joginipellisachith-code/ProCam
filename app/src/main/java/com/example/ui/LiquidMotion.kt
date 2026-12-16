package com.example.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.example.ui.theme.HudGlass
import com.example.ui.theme.PrecisionAmber
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Physics-calibrated spring specs for fluidic, liquid-optics camera UI motion.
 */
object LiquidSprings {
    val bouncyFloat = spring<Float>(
        dampingRatio = 0.56f,
        stiffness = Spring.StiffnessMediumLow
    )
    val softFloat = spring<Float>(
        dampingRatio = 0.72f,
        stiffness = 320f
    )
    val fluidDp = spring<Dp>(
        dampingRatio = 0.66f,
        stiffness = 380f
    )
    val fluidColor = spring<Color>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = 360f
    )
    val fluidIntSize = spring<IntSize>(
        dampingRatio = 0.70f,
        stiffness = 360f
    )
    val fluidIntOffset = spring<IntOffset>(
        dampingRatio = 0.66f,
        stiffness = 380f
    )
}

/**
 * Applies elastic, jelly-like liquid press physics (`scaleX`/`scaleY` spring deformation)
 * combined with a subtle ripple and full touch accessibility.
 */
fun Modifier.liquidClickable(
    enabled: Boolean = true,
    pressedScale: Float = 0.92f,
    rippleColor: Color = Color.White,
    onClick: () -> Unit
): Modifier = composed {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (isPressed && enabled) pressedScale else 1f,
        animationSpec = LiquidSprings.bouncyFloat,
        label = "liquid_press_scale"
    )
    this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .clickable(
            interactionSource = interactionSource,
            indication = ripple(color = rippleColor.copy(alpha = 0.25f)),
            enabled = enabled,
            onClick = onClick
        )
}

/**
 * Renders a layered frosted liquid-glass surface with a directional specular meniscus rim
 * that shifts subtly toward [accentColor] when [isActive] is true.
 */
fun Modifier.liquidGlass(
    shape: Shape = RoundedCornerShape(14.dp),
    baseColor: Color = HudGlass,
    accentColor: Color = PrecisionAmber,
    isActive: Boolean = false
): Modifier = composed {
    val surfaceTint by animateColorAsState(
        targetValue = if (isActive) accentColor.copy(alpha = 0.16f) else baseColor,
        animationSpec = LiquidSprings.fluidColor,
        label = "liquid_glass_bg"
    )
    val topRim by animateColorAsState(
        targetValue = if (isActive) accentColor.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.24f),
        animationSpec = LiquidSprings.fluidColor,
        label = "liquid_glass_top_rim"
    )
    val bottomRim by animateColorAsState(
        targetValue = if (isActive) accentColor.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.06f),
        animationSpec = LiquidSprings.fluidColor,
        label = "liquid_glass_bottom_rim"
    )

    this
        .clip(shape)
        .background(
            brush = Brush.verticalGradient(
                colors = listOf(
                    surfaceTint.copy(alpha = (surfaceTint.alpha + 0.08f).coerceAtMost(0.92f)),
                    surfaceTint
                )
            )
        )
        .border(
            width = 1.dp,
            brush = Brush.linearGradient(
                colors = listOf(topRim, bottomRim, topRim.copy(alpha = 0.35f))
            ),
            shape = shape
        )
}

data class LiquidPillOption(
    val label: String,
    val testTag: String
)

/**
 * Fluid sliding segmented capsule where a luminous liquid droplet glides and stretches
 * smoothly between segments with spring meniscus physics.
 */
@Composable
fun LiquidSlidingSegmentedPill(
    options: List<LiquidPillOption>,
    selectedIndex: Int,
    enabled: Boolean,
    accentColor: Color,
    activeContainer: Color,
    pillHeight: Dp = 36.dp,
    cornerRadius: Dp = 18.dp,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    if (options.isEmpty()) return
    val clampedIndex = selectedIndex.coerceIn(0, options.lastIndex)
    val outerShape = RoundedCornerShape(cornerRadius)
    val innerShape = RoundedCornerShape((cornerRadius - 3.dp).coerceAtLeast(8.dp))

    // Brief horizontal liquid stretch whenever the selected index changes
    var stretchTarget by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(clampedIndex) {
        stretchTarget = 1.09f
        delay(90)
        stretchTarget = 1f
    }
    val stretchX by animateFloatAsState(
        targetValue = stretchTarget,
        animationSpec = LiquidSprings.bouncyFloat,
        label = "liquid_droplet_stretch"
    )

    BoxWithConstraints(
        modifier = modifier
            .height(pillHeight)
            .liquidGlass(shape = outerShape, accentColor = accentColor, isActive = false)
            .padding(3.dp)
    ) {
        val slotWidth = maxWidth / options.size
        val indicatorOffset by animateDpAsState(
            targetValue = slotWidth * clampedIndex,
            animationSpec = LiquidSprings.fluidDp,
            label = "liquid_indicator_offset"
        )

        // Sliding liquid droplet indicator
        Box(
            modifier = Modifier
                .offset(x = indicatorOffset)
                .width(slotWidth)
                .fillMaxHeight()
                .graphicsLayer {
                    scaleX = stretchX
                    scaleY = 1f / (1f + (stretchX - 1f) * 0.45f)
                }
                .clip(innerShape)
                .background(
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            activeContainer.copy(alpha = 0.96f),
                            activeContainer.copy(alpha = 0.72f)
                        )
                    )
                )
                .border(
                    width = 1.dp,
                    brush = Brush.linearGradient(
                        colors = listOf(
                            accentColor.copy(alpha = 0.85f),
                            accentColor.copy(alpha = 0.28f)
                        )
                    ),
                    shape = innerShape
                )
        )

        Row(modifier = Modifier.fillMaxSize()) {
            options.forEachIndexed { idx, opt ->
                val isSelected = idx == clampedIndex
                val textColor by animateColorAsState(
                    targetValue = if (isSelected) accentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                    animationSpec = LiquidSprings.fluidColor,
                    label = "liquid_seg_text_$idx"
                )
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(innerShape)
                        .liquidClickable(
                            enabled = enabled,
                            pressedScale = 0.94f,
                            rippleColor = accentColor,
                            onClick = { onSelect(idx) }
                        )
                        .testTag(opt.testTag),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = opt.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = textColor,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * Organic liquid breathing aura and fluid specular wave rendered behind the Cinema Shutter button.
 * Gently undulates when idle, ripples brightly during still capture, and orbits smoothly while recording.
 */
@Composable
fun LiquidWaveShutterHalo(
    accentColor: Color,
    isActive: Boolean,
    isCapturing: Boolean,
    modifier: Modifier = Modifier
) {
    val infiniteTransition = rememberInfiniteTransition(label = "liquid_shutter_halo")
    val orbitPhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isActive) 1800 else 5200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "halo_orbit"
    )
    val breathe by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (isActive) 1100 else 2600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "halo_breathe"
    )
    val captureBurstScale by animateFloatAsState(
        targetValue = if (isCapturing) 1.24f else 1.0f,
        animationSpec = LiquidSprings.bouncyFloat,
        label = "capture_burst_scale"
    )
    val activeAlpha by animateFloatAsState(
        targetValue = when {
            isCapturing -> 0.85f
            isActive -> 0.72f
            else -> 0.28f
        },
        animationSpec = LiquidSprings.softFloat,
        label = "halo_alpha"
    )

    Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val baseR = size.minDimension * 0.44f
        val radPhase = orbitPhase * (PI.toFloat() / 180f)

        // Organic liquid glow wobble (two offset soft translucent radial droplets)
        val drift = (if (isActive) 3.5.dp else 1.8.dp).toPx()
        val glowCenter1 = Offset(cx + cos(radPhase) * drift, cy + sin(radPhase) * drift)
        val glowCenter2 = Offset(cx - cos(radPhase * 1.3f) * drift, cy - sin(radPhase * 1.3f) * drift)

        val outerR = baseR * (1.06f + breathe * 0.08f) * captureBurstScale
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    accentColor.copy(alpha = activeAlpha * 0.34f),
                    accentColor.copy(alpha = 0f)
                ),
                center = glowCenter1,
                radius = outerR
            ),
            radius = outerR,
            center = glowCenter1
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.White.copy(alpha = activeAlpha * 0.16f),
                    Color.Transparent
                ),
                center = glowCenter2,
                radius = outerR * 0.92f
            ),
            radius = outerR * 0.92f,
            center = glowCenter2
        )

        // Flowing liquid specular meniscus arc orbiting the shutter rim
        val arcR = baseR * (1.01f + breathe * 0.025f) * captureBurstScale
        drawArc(
            brush = Brush.sweepGradient(
                colors = listOf(
                    Color.Transparent,
                    accentColor.copy(alpha = activeAlpha * 0.85f),
                    Color.White.copy(alpha = activeAlpha * 0.65f),
                    Color.Transparent
                )
            ),
            startAngle = orbitPhase,
            sweepAngle = if (isActive || isCapturing) 160f else 95f,
            useCenter = false,
            topLeft = Offset(cx - arcR, cy - arcR),
            size = androidx.compose.ui.geometry.Size(arcR * 2f, arcR * 2f),
            style = Stroke(width = (if (isActive || isCapturing) 2.5.dp else 1.5.dp).toPx(), cap = StrokeCap.Round)
        )
    }
}
