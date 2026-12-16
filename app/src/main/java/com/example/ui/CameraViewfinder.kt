package com.example.ui

import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.util.Size
import android.view.TextureView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.camera.PeakingFrame
import com.example.ui.theme.OpticalMint
import com.example.ui.theme.PrecisionAmber
import com.example.ui.theme.VoidBlack
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/**
 * Aspect-ratio-accurate Camera2 TextureView viewfinder layered with:
 * - Real-time Sobel focus peaking overlay
 * - Rule-of-thirds cinema frame grid
 * - Electronic gravity spirit level
 * - Tap-to-focus optical reticle
 * - Shutter capture curtain flash
 */
@Composable
fun CameraViewfinder(
    previewSize: Size,
    sensorOrientation: Int,
    targetAspectPortrait: Float,
    peakingFrame: PeakingFrame?,
    showGrid: Boolean,
    showLevel: Boolean,
    tiltDegreesFlow: StateFlow<Float>,
    focusTapPoint: Pair<Float, Float>?,
    isCapturingStill: Boolean,
    onSurfaceTextureAvailable: (SurfaceTexture) -> Unit,
    onSurfaceTextureDestroyed: () -> Unit,
    onTapToFocus: (Float, Float) -> Unit,
    modifier: Modifier = Modifier
) {
    var lastTransformKey by remember { mutableStateOf<String?>(null) }

    val flashAlpha by animateFloatAsState(
        targetValue = if (isCapturingStill) 0.48f else 0f,
        animationSpec = tween(durationMillis = 120),
        label = "shutter_flash"
    )
    val safeAspect = targetAspectPortrait.coerceIn(0.45f, 1.0f)

    // Elastic liquid droplet reticle bloom & expanding focus ripple
    val reticleScale = remember { Animatable(1f) }
    val rippleProgress = remember { Animatable(1f) }
    LaunchedEffect(focusTapPoint) {
        if (focusTapPoint != null) {
            reticleScale.snapTo(1.55f)
            rippleProgress.snapTo(0f)
            launch { reticleScale.animateTo(1.0f, animationSpec = LiquidSprings.bouncyFloat) }
            launch { rippleProgress.animateTo(1.0f, animationSpec = tween(durationMillis = 520)) }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(VoidBlack),
        contentAlignment = Alignment.Center
    ) {
        val containerAspect = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else safeAspect
        val fittedWidth = if (containerAspect > safeAspect) maxHeight * safeAspect else maxWidth
        val fittedHeight = if (containerAspect > safeAspect) maxHeight else maxWidth / safeAspect

        Box(
            modifier = Modifier
                .width(fittedWidth)
                .height(fittedHeight)
                .testTag("camera_viewfinder_surface")
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (size.width > 0 && size.height > 0) {
                            onTapToFocus(
                                (offset.x / size.width.toFloat()).coerceIn(0f, 1f),
                                (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                            )
                        }
                    }
                }
        ) {
            AndroidView(
                factory = { ctx ->
                    TextureView(ctx).apply {
                        isOpaque = false
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(
                                surface: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                configureTextureTransform(this@apply, width, height, previewSize, sensorOrientation)
                                lastTransformKey = "${width}x${height}_${previewSize.width}x${previewSize.height}_$sensorOrientation"
                                onSurfaceTextureAvailable(surface)
                            }

                            override fun onSurfaceTextureSizeChanged(
                                surface: SurfaceTexture,
                                width: Int,
                                height: Int
                            ) {
                                configureTextureTransform(this@apply, width, height, previewSize, sensorOrientation)
                                lastTransformKey = "${width}x${height}_${previewSize.width}x${previewSize.height}_$sensorOrientation"
                            }

                            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                onSurfaceTextureDestroyed()
                                return true
                            }

                            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                        }
                    }
                },
                update = { view ->
                    if (view.width > 0 && view.height > 0) {
                        val key = "${view.width}x${view.height}_${previewSize.width}x${previewSize.height}_$sensorOrientation"
                        if (lastTransformKey != key) {
                            lastTransformKey = key
                            configureTextureTransform(view, view.width, view.height, previewSize, sensorOrientation)
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            // Real-time Sobel Focus Peaking Overlay
            if (peakingFrame != null) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val imgBitmap = peakingFrame.bitmap.asImageBitmap()
                    val rot = peakingFrame.rotationDegrees.toFloat()
                    val scaleX = if (peakingFrame.isMirrored) -1f else 1f
                    scale(scaleX = scaleX, scaleY = 1f, pivot = center) {
                        rotate(degrees = rot, pivot = center) {
                            val drawW = if (peakingFrame.rotationDegrees % 180 != 0) size.height else size.width
                            val drawH = if (peakingFrame.rotationDegrees % 180 != 0) size.width else size.height
                            val left = ((size.width - drawW) / 2f).toInt()
                            val top = ((size.height - drawH) / 2f).toInt()
                            drawImage(
                                image = imgBitmap,
                                dstOffset = IntOffset(left, top),
                                dstSize = IntSize(drawW.toInt().coerceAtLeast(1), drawH.toInt().coerceAtLeast(1))
                            )
                        }
                    }
                }
            }

            // Composition Grid, Cinema Corner Brackets, Spirit Level & Tap-to-Focus Reticle
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height

                if (showGrid) {
                    val gridColor = Color.White.copy(alpha = 0.22f)
                    val strokePx = 1.dp.toPx()
                    drawLine(gridColor, Offset(w / 3f, 0f), Offset(w / 3f, h), strokeWidth = strokePx)
                    drawLine(gridColor, Offset(2f * w / 3f, 0f), Offset(2f * w / 3f, h), strokeWidth = strokePx)
                    drawLine(gridColor, Offset(0f, h / 3f), Offset(w, h / 3f), strokeWidth = strokePx)
                    drawLine(gridColor, Offset(0f, 2f * h / 3f), Offset(w, 2f * h / 3f), strokeWidth = strokePx)

                    // Subtle cinema corner brackets
                    val bracketLen = 14.dp.toPx()
                    val inset = 8.dp.toPx()
                    val bracketColor = Color.White.copy(alpha = 0.42f)
                    val bStroke = 1.5.dp.toPx()
                    // Top-left
                    drawLine(bracketColor, Offset(inset, inset), Offset(inset + bracketLen, inset), bStroke)
                    drawLine(bracketColor, Offset(inset, inset), Offset(inset, inset + bracketLen), bStroke)
                    // Top-right
                    drawLine(bracketColor, Offset(w - inset, inset), Offset(w - inset - bracketLen, inset), bStroke)
                    drawLine(bracketColor, Offset(w - inset, inset), Offset(w - inset, inset + bracketLen), bStroke)
                    // Bottom-left
                    drawLine(bracketColor, Offset(inset, h - inset), Offset(inset + bracketLen, h - inset), bStroke)
                    drawLine(bracketColor, Offset(inset, h - inset), Offset(inset, h - inset - bracketLen), bStroke)
                    // Bottom-right
                    drawLine(bracketColor, Offset(w - inset, h - inset), Offset(w - inset - bracketLen, h - inset), bStroke)
                    drawLine(bracketColor, Offset(w - inset, h - inset), Offset(w - inset, h - inset - bracketLen), bStroke)
                }

                if (focusTapPoint != null) {
                    val fx = focusTapPoint.first * w
                    val fy = focusTapPoint.second * h
                    val r = 28.dp.toPx() * reticleScale.value
                    val reticleColor = PrecisionAmber

                    // Expanding translucent liquid focus ripple wave
                    val rp = rippleProgress.value
                    if (rp < 0.99f) {
                        val rippleR = 24.dp.toPx() + rp * 42.dp.toPx()
                        drawCircle(
                            color = reticleColor.copy(alpha = (1f - rp) * 0.45f),
                            radius = rippleR,
                            center = Offset(fx, fy),
                            style = Stroke(width = (2.2.dp * (1f - rp * 0.6f)).toPx())
                        )
                    }

                    drawRoundRect(
                        color = reticleColor,
                        topLeft = Offset(fx - r, fy - r),
                        size = androidx.compose.ui.geometry.Size(r * 2f, r * 2f),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx(), 10.dp.toPx()),
                        style = Stroke(width = 1.8.dp.toPx())
                    )
                    val tick = 7.dp.toPx()
                    drawLine(reticleColor, Offset(fx, fy - r), Offset(fx, fy - r + tick), 1.8.dp.toPx())
                    drawLine(reticleColor, Offset(fx, fy + r), Offset(fx, fy + r - tick), 1.8.dp.toPx())
                    drawLine(reticleColor, Offset(fx - r, fy), Offset(fx - r + tick, fy), 1.8.dp.toPx())
                    drawLine(reticleColor, Offset(fx + r, fy), Offset(fx + r - tick, fy), 1.8.dp.toPx())
                }
            }

            if (showLevel) {
                SpiritLevelOverlay(
                    tiltDegreesFlow = tiltDegreesFlow,
                    modifier = Modifier.fillMaxSize()
                )
            }

            if (flashAlpha > 0.01f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.onBackground.copy(alpha = flashAlpha))
                )
            }
        }
    }
}

@Composable
private fun SpiritLevelOverlay(
    tiltDegreesFlow: StateFlow<Float>,
    modifier: Modifier = Modifier
) {
    val tiltDegrees by tiltDegreesFlow.collectAsStateWithLifecycle()
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val isLevelLocked = abs(tiltDegrees) <= 1.2f
        val levelColor = if (isLevelLocked) OpticalMint else Color.White.copy(alpha = 0.55f)
        val cx = w / 2f
        val cy = h / 2f
        val tickOuter = 54.dp.toPx()
        val tickInner = 34.dp.toPx()
        val barHalf = 26.dp.toPx()

        drawLine(
            color = Color.White.copy(alpha = 0.35f),
            start = Offset(cx - tickOuter, cy),
            end = Offset(cx - tickInner, cy),
            strokeWidth = 1.5.dp.toPx()
        )
        drawLine(
            color = Color.White.copy(alpha = 0.35f),
            start = Offset(cx + tickInner, cy),
            end = Offset(cx + tickOuter, cy),
            strokeWidth = 1.5.dp.toPx()
        )

        rotate(degrees = -tiltDegrees, pivot = Offset(cx, cy)) {
            drawLine(
                color = levelColor,
                start = Offset(cx - barHalf, cy),
                end = Offset(cx + barHalf, cy),
                strokeWidth = if (isLevelLocked) 2.2.dp.toPx() else 1.5.dp.toPx()
            )
        }
    }
}

/**
 * Applies a center-crop aspect-ratio-preserving matrix transform to TextureView so the
 * Camera2 preview buffer fills the viewfinder cleanly without stretching.
 */
private fun configureTextureTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    previewSize: Size,
    sensorOrientation: Int
) {
    if (viewWidth <= 0 || viewHeight <= 0 || previewSize.width <= 0 || previewSize.height <= 0) return
    val matrix = Matrix()
    val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
    val isPortraitSensor = sensorOrientation == 90 || sensorOrientation == 270
    val bufferW = if (isPortraitSensor) previewSize.height.toFloat() else previewSize.width.toFloat()
    val bufferH = if (isPortraitSensor) previewSize.width.toFloat() else previewSize.height.toFloat()

    val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
    val bufferRatio = bufferW / bufferH

    var scaleX = 1f
    var scaleY = 1f
    if (bufferRatio > viewRatio) {
        scaleX = bufferRatio / viewRatio
    } else {
        scaleY = viewRatio / bufferRatio
    }

    matrix.setScale(scaleX, scaleY, viewRect.centerX(), viewRect.centerY())
    textureView.setTransform(matrix)
}
