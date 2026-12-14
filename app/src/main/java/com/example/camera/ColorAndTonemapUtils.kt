package com.example.camera

import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.TonemapCurve
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Optical color science, Kelvin white-balance matrix math, and logarithmic flat
 * tonemap curve generation for Camera2 MANUAL_POST_PROCESSING pipelines.
 */
object ColorAndTonemapUtils {

    /**
     * Identity 3x3 rational matrix required by strict LEVEL_3 Qualcomm/Snapdragon Camera2 HALs
     * whenever COLOR_CORRECTION_MODE_TRANSFORM_MATRIX is active.
     */
    val IDENTITY_COLOR_TRANSFORM: ColorSpaceTransform = ColorSpaceTransform(
        intArrayOf(
            1, 1, 0, 1, 0, 1,
            0, 1, 1, 1, 0, 1,
            0, 1, 0, 1, 1, 1
        )
    )

    /**
     * Converts a Kelvin color temperature (2000K..10000K) to Camera2 RGGB channel gains.
     *
     * Setting a higher Kelvin value (e.g., 7500K shade) tells the ISP the ambient light is cool,
     * boosting red gain and tempering blue gain for warmer rendering. Setting a lower Kelvin value
     * (e.g., 2800K tungsten) boosts blue gain and tempers red gain to neutralize warm tungsten light.
     */
    fun kelvinToRggbChannelVector(kelvin: Int): RggbChannelVector {
        val clamped = kelvin.coerceIn(2000, 10000)
        val temp = clamped / 100.0

        val redEmit: Double = if (temp <= 66.0) {
            255.0
        } else {
            (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(0.0, 255.0)
        }

        val greenEmit: Double = if (temp <= 66.0) {
            (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(0.0, 255.0)
        } else {
            (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(0.0, 255.0)
        }

        val blueEmit: Double = when {
            temp >= 66.0 -> 255.0
            temp <= 19.0 -> 0.0
            else -> (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(0.0, 255.0)
        }

        // Normalize illuminant relative to 5500K nominal daylight and invert to get compensation gains
        val rNorm = (redEmit / 255.0).coerceAtLeast(0.15)
        val gNorm = (greenEmit / 255.0).coerceAtLeast(0.15)
        val bNorm = (blueEmit / 255.0).coerceAtLeast(0.15)

        // Calibrate against nominal sensor daylight (~1.55 R, 1.0 G, 1.55 B)
        val rGain = ((gNorm / rNorm) * 1.52).toFloat().coerceIn(0.65f, 3.8f)
        val gGain = 1.0f
        val bGain = ((gNorm / bNorm) * 1.52).toFloat().coerceIn(0.65f, 3.8f)

        return RggbChannelVector(rGain, gGain, gGain, bGain)
    }

    /**
     * Generates a custom flattened logarithmic gamma curve for Camera2
     * TONEMAP_MODE_CONTRAST_CURVE.
     *
     * Characteristics:
     * - Lifts shadow floor (~0.068) to protect deep shadow micro-detail from codec quantization.
     * - Applies a smooth logarithmic midtone transfer (S-Log/V-Log style) for linear exposure latitude.
     * - Softly rolls off highlights below clipping (~0.955) to preserve sky/specular roll-off for grading.
     */
    fun buildFlatLogTonemapCurve(maxPoints: Int = 64): TonemapCurve {
        val pointCount = maxPoints.coerceIn(2, 64)
        val curve = FloatArray(pointCount * 2)

        val shadowLift = 0.068
        val highlightCeiling = 0.955
        val logStrength = 14.5
        val logDenom = ln(1.0 + logStrength)

        var prevY = 0.0f
        for (i in 0 until pointCount) {
            val x = i.toDouble() / (pointCount - 1).toDouble()

            // Logarithmic lift across shadows and midtones
            val logVal = ln(1.0 + logStrength * x) / logDenom
            // Soft highlight shoulder compression above 0.72 input
            val shoulder = if (x > 0.72) {
                val t = (x - 0.72) / 0.28
                1.0 - 0.035 * t * t
            } else {
                1.0
            }

            val rawY = (shadowLift + (highlightCeiling - shadowLift) * logVal * shoulder)
                .toFloat()
                .coerceIn(0.0f, 1.0f)

            // Enforce strict monotonicity required by Camera2 TonemapCurve
            val monotonicY = if (i == 0) rawY else maxOf(prevY, rawY)
            prevY = monotonicY

            curve[i * 2] = x.toFloat()
            curve[i * 2 + 1] = monotonicY
        }

        return TonemapCurve(curve, curve, curve)
    }

    /**
     * Formats shutter exposure time in nanoseconds to classic camera notation (e.g., 1/1000s, 0.5s).
     */
    fun formatShutterSpeed(exposureNs: Long): String {
        if (exposureNs <= 0L) return "AUTO"
        val seconds = exposureNs / 1_000_000_000.0
        return when {
            seconds >= 0.3 -> String.format("%.1fs", seconds)
            else -> {
                val denom = (1.0 / seconds).roundToInt().coerceAtLeast(1)
                "1/${denom}s"
            }
        }
    }

    /**
     * Formats nanoseconds as compact milliseconds for precision technical readout.
     */
    fun formatShutterMs(exposureNs: Long): String {
        val ms = exposureNs / 1_000_000.0
        return if (ms < 1.0) String.format("%.2fms", ms) else String.format("%.1fms", ms)
    }

    /**
     * Formats lens focus distance in diopters (1/meters) to human-readable distance.
     */
    fun formatFocusDistance(diopters: Float): String {
        return when {
            diopters <= 0.05f -> "∞"
            diopters < 1.0f -> String.format("%.1fm", 1.0f / diopters)
            else -> {
                val cm = (100.0f / diopters).roundToInt()
                "${cm}cm"
            }
        }
    }

    /**
     * Maps normalized slider value [0f..1f] logarithmically into exposure nanoseconds [minNs..maxNs].
     */
    fun sliderToExposureNs(fraction: Float, minNs: Long, maxNs: Long): Long {
        val safeMin = minNs.coerceAtLeast(10_000L).toDouble()
        val safeMax = maxNs.coerceAtLeast(minNs + 10_000L).toDouble()
        val logMin = ln(safeMin)
        val logMax = ln(safeMax)
        val value = kotlin.math.exp(logMin + fraction.coerceIn(0f, 1f) * (logMax - logMin))
        return value.toLong().coerceIn(minNs, maxNs)
    }

    /**
     * Maps exposure nanoseconds [minNs..maxNs] logarithmically to slider value [0f..1f].
     */
    fun exposureNsToSlider(exposureNs: Long, minNs: Long, maxNs: Long): Float {
        val safeMin = minNs.coerceAtLeast(10_000L).toDouble()
        val safeMax = maxNs.coerceAtLeast(minNs + 10_000L).toDouble()
        val clamped = exposureNs.coerceIn(minNs, maxNs).toDouble()
        val denom = ln(safeMax) - ln(safeMin)
        if (abs(denom) < 1e-6) return 0.5f
        return ((ln(clamped) - ln(safeMin)) / denom).toFloat().coerceIn(0f, 1f)
    }

    /**
     * Maps normalized slider value [0f..1f] logarithmically into photographic ISO sensitivity.
     * Gives fine control across ISO 50..800 instead of cramping low ISOs into the left 5%.
     */
    fun sliderToIso(fraction: Float, minIso: Int, maxIso: Int): Int {
        val safeMin = minIso.coerceAtLeast(25).toDouble()
        val safeMax = maxIso.coerceAtLeast(minIso + 25).toDouble()
        val raw = kotlin.math.exp(ln(safeMin) + fraction.coerceIn(0f, 1f) * (ln(safeMax) - ln(safeMin)))
        val step = when {
            raw < 200.0 -> 10
            raw < 800.0 -> 25
            raw < 3200.0 -> 50
            else -> 100
        }
        val quantized = ((raw / step).roundToInt() * step)
        return quantized.coerceIn(minIso, maxIso)
    }

    /**
     * Maps ISO sensitivity [minIso..maxIso] logarithmically to slider value [0f..1f].
     */
    fun isoToSlider(iso: Int, minIso: Int, maxIso: Int): Float {
        val safeMin = minIso.coerceAtLeast(25).toDouble()
        val safeMax = maxIso.coerceAtLeast(minIso + 25).toDouble()
        val clamped = iso.coerceIn(minIso, maxIso).toDouble()
        val denom = ln(safeMax) - ln(safeMin)
        if (abs(denom) < 1e-6) return 0f
        return ((ln(clamped) - ln(safeMin)) / denom).toFloat().coerceIn(0f, 1f)
    }
}
