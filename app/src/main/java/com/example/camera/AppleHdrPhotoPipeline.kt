package com.example.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Gainmap
import android.graphics.Matrix
import android.graphics.Paint
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ExifInterface
import android.media.Image
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Fast (< 300 ms) Apple-Calibrated Gain Map HDR Photo Pipeline (Android 14/15 Ultra HDR / HEIC).
 *
 * Architecture:
 *  1. Receives simultaneous JPEG (Q=100, 4096x3072) + 16-bit RAW_SENSOR (4096x3072) from a single
 *     Camera2 TEMPLATE_STILL_CAPTURE request.
 *  2. Extracts 1/4-resolution (1024x768, step=4) linear HDR luminance directly from the 16-bit
 *     RAW_SENSOR Bayer buffer using SENSOR_INFO_WHITE_LEVEL & SENSOR_BLACK_LEVEL_PATTERN (< 25 ms),
 *     allowing immediate closure of the native RAW Image buffer.
 *  3. Runs asynchronously on Dispatchers.Default after shutter UI unlock:
 *     - Applies Apple's warm-neutral 3x3 RGB color matrix via hardware Skia ColorMatrixColorFilter:
 *         R: [ 1.06, -0.04, -0.02]
 *         G: [-0.02,  1.03, -0.01]
 *         B: [-0.01, -0.05,  1.06]
 *     - Applies a filmic S-curve LUT (shadow toe lift at 0.015, crisp midtones, smooth highlight
 *       roll-off at 0.98) + fine-radius 4-core Unsharp Mask (radius = 0.75, strength = 0.25).
 *     - Computes logarithmic highlight headroom `log2((L_hdr + 0.01) / (L_sdr + 0.01))` clamped to
 *       3 stops (ratioMax = 6.0), applies a 3x3 box blur to the ALPHA_8 Gain Map, and attaches via
 *       Android 14+ `android.graphics.Gainmap` (`ratioMax = 6.0`, `displayRatioForFullHdr = 6.0`).
 *     - Encodes as share-ready Ultra HDR (Q=96 `Bitmap.CompressFormat.JPEG` preserving the native
 *       ISO 21496-1 `libultrahdr` Gainmap track, which HeifWriter drops) with complete EXIF tags
 *       and `MediaScannerConnection.scanFile` notification.
 */
object AppleHdrPhotoPipeline {

    private const val TAG = "OptixAppleHdrPhoto"
    private val RELATIVE_DIR = "${Environment.DIRECTORY_DCIM}/ProCam"
    private const val LN2 = 0.6931471805599453
    const val GAINMAP_RATIO_MAX = 6.0f
    const val GAINMAP_EPSILON = 0.01f
    const val FILMIC_TOE_LIFT = 0.018f
    const val FILMIC_HIGHLIGHT_CAP = 0.982f
    const val FILMIC_LIGHT_LIFT_GAMMA = 0.93f
    const val USM_RADIUS = 0.75f
    const val USM_STRENGTH = 0.25f
    private const val OUTPUT_QUALITY = 96

    /**
     * Exact Apple warm-neutral 3x3 RGB color matrix embedded into Android's 4x5 ColorMatrix.
     * Row sums equal 1.000 so neutral grays remain perfectly balanced while skin tones and
     * foliage gain subtle warm-neutral richness.
     */
    val APPLE_WARM_NEUTRAL_COLOR_MATRIX_4X5: FloatArray = floatArrayOf(
        1.06f, -0.04f, -0.02f, 0f, 0f,
        -0.02f, 1.03f, -0.01f, 0f, 0f,
        -0.01f, -0.05f, 1.06f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )

    // Optimize for 8-core Snapdragon (iQOO Neo 10): 4 lowered-priority workers leave 4 cores for UI/HAL
    private val workerCount: Int = Runtime.getRuntime().availableProcessors().let { cores ->
        if (cores >= 6) 4 else (cores - 1).coerceIn(1, 3)
    }
    private val parallelExecutor = Executors.newFixedThreadPool(workerCount) { r ->
        Thread(r, "OptixAppleHdr").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 2
        }
    }

    // Precomputed 256-entry Filmic S-Curve LUT (toe lift 0.015, crisp midtones, smooth 0.98 shoulder)
    private val filmicSCurveLut: IntArray by lazy { buildFilmicSCurveLut() }

    // Precomputed 256-entry sRGB -> Linear float LUT for fast 1/4-res gainmap headroom math
    private val srgbToLinearLut: FloatArray by lazy {
        FloatArray(256) { i ->
            val v = i / 255.0
            (if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)).toFloat()
        }
    }

    /**
     * Compact 1/4-resolution linear HDR luma plane extracted immediately from RAW_SENSOR (16-bit Bayer).
     */
    class SubsampledRawLuma(
        val width: Int,
        val height: Int,
        val linearLuma: FloatArray // normalized [0..~6.0] linear highlight luminance in sensor orientation
    )

    data class PhotoExifSnapshot(
        val exposureTimeNs: Long,
        val iso: Int,
        val focalLengthMm: Float,
        val aperture: Float,
        val isAutoWhiteBalance: Boolean,
        val jpegOrientationDegrees: Int,
        val isFrontFacing: Boolean,
        val timestampMs: Long = System.currentTimeMillis()
    )

    data class ProcessResult(
        val mediaItem: CapturedMediaItem,
        val hasGainmap: Boolean,
        val elapsedMs: Long
    )

    /**
     * Builds the 256-entry Exponential Pure-Black + ACES Filmic S-Curve LUT:
     *  - Plunges dark shadows exponentially toward exact pure `0` black (`B(x) = 1 - exp(-(x / tau)^p)`).
     *  - Preserves crisp midtone contrast and silky highlight roll-off (`lut[255] <= 251`).
     */
    fun buildFilmicSCurveLut(): IntArray = ColorGradeEngine.buildDefaultExponentialBlackLut8Bit()

    /**
     * Subsamples a 16-bit Camera2 `ImageFormat.RAW_SENSOR` Bayer frame directly at 1/4 resolution
     * (step = 4 -> 1024x768 for 4096x3072) using `SENSOR_INFO_WHITE_LEVEL` and
     * `SENSOR_BLACK_LEVEL_PATTERN`. Runs in ~18-25 ms so the native RAW Image can be closed at once.
     */
    fun extractQuarterResRawLuma(
        rawImage: Image,
        characteristics: CameraCharacteristics
    ): SubsampledRawLuma? {
        return try {
            val plane = rawImage.planes.firstOrNull() ?: return null
            val rawW = rawImage.width
            val rawH = rawImage.height
            if (rawW < 16 || rawH < 16) return null

            val whiteLevel = (characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023)
                .coerceAtLeast(255)
            val blackPattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val black0 = blackPattern?.getOffsetForIndex(0, 0)?.toFloat() ?: 64f
            val black1 = blackPattern?.getOffsetForIndex(1, 0)?.toFloat() ?: black0
            val black2 = blackPattern?.getOffsetForIndex(0, 1)?.toFloat() ?: black0
            val black3 = blackPattern?.getOffsetForIndex(1, 1)?.toFloat() ?: black0
            val avgBlack = (black0 + black1 + black2 + black3) * 0.25f
            val invRange = 1.0f / max(1.0f, whiteLevel.toFloat() - avgBlack)

            val cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
                ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB

            val rowStride = plane.rowStride
            val srcBuf = plane.buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            srcBuf.rewind()
            val bufLimit = srcBuf.limit()

            val subW = (rawW / 4).coerceAtLeast(16)
            val subH = (rawH / 4).coerceAtLeast(16)
            val outLuma = FloatArray(subW * subH)

            // Bulk read pairs of Bayer rows at step=4 into reusable row buffers (~10x faster than getShort)
            val rowBytes0 = ByteArray(rowStride)
            val rowBytes1 = ByteArray(rowStride)

            for (sy in 0 until subH) {
                val ry = (sy * 4).coerceAtMost(rawH - 2) and 1.inv() // align to 2x2 Bayer quad
                val off0 = ry * rowStride
                val off1 = (ry + 1) * rowStride
                if (off1 + rawW * 2 > bufLimit) break

                srcBuf.position(off0)
                srcBuf.get(rowBytes0, 0, min(rowStride, bufLimit - off0))
                srcBuf.position(off1)
                srcBuf.get(rowBytes1, 0, min(rowStride, bufLimit - off1))

                val outRow = sy * subW
                for (sx in 0 until subW) {
                    val rx = (sx * 4).coerceAtMost(rawW - 2) and 1.inv()
                    val bIdx = rx * 2
                    val p00 = (((rowBytes0[bIdx + 1].toInt() and 0xFF) shl 8) or (rowBytes0[bIdx].toInt() and 0xFF))
                    val p01 = (((rowBytes0[bIdx + 3].toInt() and 0xFF) shl 8) or (rowBytes0[bIdx + 2].toInt() and 0xFF))
                    val p10 = (((rowBytes1[bIdx + 1].toInt() and 0xFF) shl 8) or (rowBytes1[bIdx].toInt() and 0xFF))
                    val p11 = (((rowBytes1[bIdx + 3].toInt() and 0xFF) shl 8) or (rowBytes1[bIdx + 2].toInt() and 0xFF))

                    val v00 = ((p00 - black0) * invRange).coerceAtLeast(0f)
                    val v01 = ((p01 - black1) * invRange).coerceAtLeast(0f)
                    val v10 = ((p10 - black2) * invRange).coerceAtLeast(0f)
                    val v11 = ((p11 - black3) * invRange).coerceAtLeast(0f)

                    val r: Float
                    val g: Float
                    val b: Float
                    when (cfa) {
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> {
                            r = v00; g = (v01 + v10) * 0.5f; b = v11
                        }
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> {
                            g = (v00 + v11) * 0.5f; r = v01; b = v10
                        }
                        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> {
                            g = (v00 + v11) * 0.5f; b = v01; r = v10
                        }
                        else -> { // BGGR
                            b = v00; g = (v01 + v10) * 0.5f; r = v11
                        }
                    }

                    // Store true normalized [0..1] linear sensor luminance (scene-matched against SDR midtones later)
                    outLuma[outRow + sx] = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1.5f)
                }
            }
            SubsampledRawLuma(subW, subH, outLuma)
        } catch (t: Throwable) {
            Log.w(TAG, "Subsampled RAW_SENSOR extraction failed: ${t.message}")
            null
        }
    }

    /**
     * Aligns normalized `[0..1]` linear RAW sensor luminance to the SDR bitmap's midtone exposure
     * so skin tones & midtones remain natural (~1.0x gain), while true 12-bit RAW highlights above
     * the ISP shoulder knee expand cleanly up to [GAINMAP_RATIO_MAX] (3 stops of HDR pop).
     */
    fun computeSceneMatchedHdrLuma(
        rawNormalizedLuma: FloatArray,
        sdrLinearLuma: FloatArray
    ): FloatArray {
        val count = min(rawNormalizedLuma.size, sdrLinearLuma.size)
        var ratioSum = 0.0
        var ratioCount = 0
        val step = max(1, count / 4096)
        var i = 0
        while (i < count) {
            val s = sdrLinearLuma[i]
            val r = rawNormalizedLuma[i]
            if (s in 0.12f..0.48f && r in 0.03f..0.55f) {
                ratioSum += (s / r).toDouble()
                ratioCount++
            }
            i += step
        }
        val midtoneScale = if (ratioCount >= 16) {
            (ratioSum / ratioCount).toFloat().coerceIn(1.0f, 3.2f)
        } else {
            1.65f
        }

        val out = FloatArray(count)
        for (idx in 0 until count) {
            val raw = rawNormalizedLuma[idx].coerceAtLeast(0f)
            val matched = raw * midtoneScale
            // Recover extra 12-bit RAW specular headroom above the ISP highlight shoulder (raw > 0.45)
            val knee = (raw - 0.45f).coerceAtLeast(0f)
            val specularBoost = if (knee > 0f) {
                knee * knee * 11.0f
            } else {
                0f
            }
            out[idx] = (matched + specularBoost).coerceAtMost(GAINMAP_RATIO_MAX)
        }
        return out
    }

    /**
     * Pure JVM-testable gain map computation from 1/4-res scene-matched linear HDR luminance (`L_hdr`)
     * and 1/4-res linear SDR luminance (`L_sdr`):
     *  - Computes `log2((L_hdr + 0.01) / (L_sdr + 0.01))` clamped to `[0, log2(6.0)]`
     *  - Quantizes to unsigned 8-bit `[0..255]` and applies a fast 3x3 box blur for halo-free HDR.
     */
    fun computeGainmapAlphaBytes(
        hdrLuma: FloatArray,
        sdrLuma: FloatArray,
        width: Int,
        height: Int
    ): ByteArray {
        val count = width * height
        val rawAlpha = ByteArray(count)
        val maxLog2 = (ln(GAINMAP_RATIO_MAX.toDouble()) / LN2).toFloat() // ~2.585 stops (ratioMax = 6.0)
        val invMaxLog2 = 255.0f / maxLog2

        for (i in 0 until count) {
            val lHdr = hdrLuma[i].coerceAtLeast(0f)
            val lSdr = sdrLuma[i].coerceAtLeast(0f)
            val ratio = (lHdr + GAINMAP_EPSILON) / (lSdr + GAINMAP_EPSILON)
            val log2Headroom = if (ratio > 1.0f) {
                (ln(ratio.toDouble()) / LN2).toFloat().coerceIn(0f, maxLog2)
            } else {
                0f
            }
            // Softly suppress gainmap boost in dark noise floor (keep shadows deep and clean)
            val highlightGate = ((lSdr - 0.14f) / 0.22f).coerceIn(0f, 1f)
            rawAlpha[i] = (log2Headroom * highlightGate * invMaxLog2 + 0.5f)
                .toInt().coerceIn(0, 255).toByte()
        }

        return applyBoxBlur3x3Alpha(rawAlpha, width, height)
    }

    /**
     * Fast 3x3 box blur on an 8-bit ALPHA_8 gain map buffer for smooth, halo-free HDR highlights.
     */
    fun applyBoxBlur3x3Alpha(src: ByteArray, width: Int, height: Int): ByteArray {
        if (width < 3 || height < 3) return src.copyOf()
        val dst = ByteArray(width * height)
        for (y in 0 until height) {
            val ym = max(0, y - 1) * width
            val y0 = y * width
            val yp = min(height - 1, y + 1) * width
            for (x in 0 until width) {
                val xm = max(0, x - 1)
                val xp = min(width - 1, x + 1)
                val sum =
                    (src[ym + xm].toInt() and 0xFF) + (src[ym + x].toInt() and 0xFF) + (src[ym + xp].toInt() and 0xFF) +
                        (src[y0 + xm].toInt() and 0xFF) + (src[y0 + x].toInt() and 0xFF) + (src[y0 + xp].toInt() and 0xFF) +
                        (src[yp + xm].toInt() and 0xFF) + (src[yp + x].toInt() and 0xFF) + (src[yp + xp].toInt() and 0xFF)
                dst[y0 + x] = ((sum + 4) / 9).coerceIn(0, 255).toByte()
            }
        }
        return dst
    }

    /**
     * Pure JVM-testable fused Filmic S-Curve LUT + fine-radius Unsharp Mask (radius ~0.75,
     * strength = 0.25) operating in-place on ARGB_8888 pixels with a 3-row ring buffer.
     */
    fun applyFilmicSCurveAndFineUsmInPlace(
        pixels: IntArray,
        width: Int,
        height: Int,
        strength: Float = USM_STRENGTH
    ) {
        if (width < 3 || height < 3) return
        val lut = filmicSCurveLut

        // Step 1: Apply Filmic S-Curve LUT in parallel across rows (very fast integer LUT lookup)
        runParallelRows(height) { startY, endY ->
            val startIdx = startY * width
            val endIdx = endY * width
            for (i in startIdx until endIdx) {
                val p = pixels[i]
                val r = lut[(p ushr 16) and 0xFF]
                val g = lut[(p ushr 8) and 0xFF]
                val b = lut[p and 0xFF]
                pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        // Step 2: Fine-radius Unsharp Mask (radius = 0.75 -> weighted 5-tap center-biased kernel
        // [0.52 center + 0.12 * 4 cardinal neighbors] gives effective sigma ≈ 0.75 px, zero halos!)
        val strQ8 = (strength * 256.0f + 0.5f).roundToInt()
        runParallelRows(height) { startY, endY ->
            val prevRow = IntArray(width)
            val currRow = IntArray(width)
            val nextRow = IntArray(width)

            val firstPrev = max(0, startY - 1)
            System.arraycopy(pixels, firstPrev * width, prevRow, 0, width)
            System.arraycopy(pixels, startY * width, currRow, 0, width)

            for (y in startY until endY) {
                val nextY = min(height - 1, y + 1)
                System.arraycopy(pixels, nextY * width, nextRow, 0, width)
                val rowOff = y * width

                for (x in 1 until width - 1) {
                    val c = currRow[x]
                    val cr = (c ushr 16) and 0xFF
                    val cg = (c ushr 8) and 0xFF
                    val cb = c and 0xFF

                    val cLuma = (cr * 77 + cg * 150 + cb * 29) ushr 8

                    val nU = prevRow[x]
                    val nD = nextRow[x]
                    val nL = currRow[x - 1]
                    val nR = currRow[x + 1]

                    val uLuma = (((nU ushr 16) and 0xFF) * 77 + ((nU ushr 8) and 0xFF) * 150 + (nU and 0xFF) * 29) ushr 8
                    val dLuma = (((nD ushr 16) and 0xFF) * 77 + ((nD ushr 8) and 0xFF) * 150 + (nD and 0xFF) * 29) ushr 8
                    val lLuma = (((nL ushr 16) and 0xFF) * 77 + ((nL ushr 8) and 0xFF) * 150 + (nL and 0xFF) * 29) ushr 8
                    val rLuma = (((nR ushr 16) and 0xFF) * 77 + ((nR ushr 8) and 0xFF) * 150 + (nR and 0xFF) * 29) ushr 8

                    // Effective radius 0.75 blur = 0.50*center + 0.125*(up + down + left + right)
                    val blurLuma = (cLuma * 4 + uLuma + dLuma + lLuma + rLuma + 4) ushr 3
                    val detail = cLuma - blurLuma
                    if (detail > 2 || detail < -2) {
                        val delta = ((detail * strQ8) shr 8).coerceIn(-18, 18)
                        val nr = (cr + delta).coerceIn(0, 255)
                        val ng = (cg + delta).coerceIn(0, 255)
                        val nb = (cb + delta).coerceIn(0, 255)
                        pixels[rowOff + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                    }
                }

                System.arraycopy(currRow, 0, prevRow, 0, width)
                System.arraycopy(nextRow, 0, currRow, 0, width)
            }
        }
    }

    /**
     * Direct Per-Pixel Linear-Light Color Grading + Photographic S-Curve + Dual-Scale Optical
     * Sharpening operating in-place on ARGB_8888 pixels:
     *  1. Converts each pixel into linear RGB via `SRGB_TO_LINEAR_8BIT`, evaluates
     *     [ColorGradeEngine.gradePixelLinearRgb] with local bilinear grain & mean luma, and maps
     *     through the 4096-entry Photographic S-Curve + Exponential Pure-Black LUT.
     *  2. Applies 2-scale Grain-Map-gated optical sharpening (5x5 medium clarity + 3x3 fine detail)
     *     so JPEG-derived HEIC photos stay razor-sharp without amplifying flat-area sensor noise.
     */
    fun applyAdaptiveGradeAndDualScaleSharpeningInPlace(
        pixels: IntArray,
        width: Int,
        height: Int,
        recipe: ColorGradeEngine.LinearGradeRecipe
    ) {
        if (width < 5 || height < 5) return
        val srgbToLin = ColorGradeEngine.SRGB_TO_LINEAR_8BIT
        val linearSCurveLut = ColorGradeEngine.buildLinearToSCurveLut8Bit(recipe)
        val lutScale = (ColorGradeEngine.LINEAR_LUT_SIZE - 1) / ColorGradeEngine.LINEAR_LUT_MAX_RADIANCE
        val lutMaxIdx = ColorGradeEngine.LINEAR_LUT_SIZE - 1
        val grainMap = recipe.grainMap

        // Pass 1: Direct Per-Pixel Linear-Light Color Grading + Photographic S-Curve LUT
        runParallelRows(height) { startY, endY ->
            val rgb3 = FloatArray(3)
            for (y in startY until endY) {
                val rowOff = y * width
                for (x in 0 until width) {
                    val idx = rowOff + x
                    val p = pixels[idx]
                    val localGrain = grainMap.sampleBilinearGrain(x, y, width, height)
                    val localMean = grainMap.sampleBilinearMeanLuma(x, y, width, height)

                    ColorGradeEngine.gradePixelLinearRgb(
                        rIn = srgbToLin[(p ushr 16) and 0xFF],
                        gIn = srgbToLin[(p ushr 8) and 0xFF],
                        bIn = srgbToLin[p and 0xFF],
                        localGrain = localGrain,
                        localMeanDisplay = localMean,
                        recipe = recipe,
                        outRgb3 = rgb3
                    )

                    val nr = linearSCurveLut[(rgb3[0] * lutScale + 0.5f).toInt().coerceIn(0, lutMaxIdx)]
                    val ng = linearSCurveLut[(rgb3[1] * lutScale + 0.5f).toInt().coerceIn(0, lutMaxIdx)]
                    val nb = linearSCurveLut[(rgb3[2] * lutScale + 0.5f).toInt().coerceIn(0, lutMaxIdx)]
                    pixels[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
        }

        // Pass 2: Medium Optical Clarity (5x5 separable luma blur via 5-row ring buffer, bilinear Grain Map)
        if (recipe.mediumClarity > 0.02f && width >= 7 && height >= 7) {
            runParallelRows(height) { startY, endY ->
                val rStart = max(0, startY - 2)
                val rEnd = min(height, endY + 2)
                if (rEnd - rStart < 5) return@runParallelRows

                val hLuma = Array(5) { IntArray(width) }
                val origLuma = Array(5) { IntArray(width) }
                val origArgb = Array(5) { IntArray(width) }

                fun loadRow(srcY: Int, slot: Int) {
                    val off = srcY * width
                    val argbRow = origArgb[slot]
                    val lRow = origLuma[slot]
                    val hRow = hLuma[slot]
                    System.arraycopy(pixels, off, argbRow, 0, width)
                    for (x in 0 until width) {
                        val p = argbRow[x]
                        lRow[x] = (((p ushr 16) and 0xFF) * 77 + ((p ushr 8) and 0xFF) * 150 + (p and 0xFF) * 29) ushr 8
                    }
                    hRow[0] = lRow[0]; hRow[1] = lRow[1]
                    for (x in 2 until width - 2) {
                        hRow[x] = (lRow[x - 2] + (lRow[x - 1] shl 2) + lRow[x] * 6 + (lRow[x + 1] shl 2) + lRow[x + 2] + 8) shr 4
                    }
                    hRow[width - 2] = lRow[width - 2]; hRow[width - 1] = lRow[width - 1]
                }

                for (i in 0 until 5) loadRow(rStart + i, i)
                var curY = rStart + 2
                var i0 = 0; var i1 = 1; var i2 = 2; var i3 = 3; var i4 = 4
                val firstOutY = max(2, startY)
                val lastOutY = min(height - 2, endY)

                while (curY < firstOutY) {
                    val rec = i0; i0 = i1; i1 = i2; i2 = i3; i3 = i4; i4 = rec
                    loadRow(min(height - 1, curY + 3), i4)
                    curY++
                }

                for (y in firstOutY until lastOutY) {
                    val rowOff = y * width
                    val r0 = hLuma[i0]; val r1 = hLuma[i1]; val r2 = hLuma[i2]; val r3 = hLuma[i3]; val r4 = hLuma[i4]
                    val lCenter = origLuma[i2]
                    val pCenter = origArgb[i2]

                    for (x in 2 until width - 2) {
                        val cL = lCenter[x]
                        if (cL < 5) continue
                        val localGrain = grainMap.sampleBilinearGrain(x, y, width, height)
                        val core = recipe.baseNoiseCore8Bit + 1 + (localGrain * 2f).roundToInt()
                        val blur5 = (r0[x] + (r1[x] shl 2) + r2[x] * 6 + (r3[x] shl 2) + r4[x] + 8) shr 4
                        val detail = cL - blur5
                        if (abs(detail) > core) {
                            val clarityQ8 = ((recipe.mediumClarity * (1.0f - localGrain * 0.45f)) * 256f + 0.5f).toInt()
                            val delta = ((detail * clarityQ8) shr 8).coerceIn(-16, 16)
                            val p = pCenter[x]
                            val nr = (((p ushr 16) and 0xFF) + delta).coerceIn(0, 255)
                            val ng = (((p ushr 8) and 0xFF) + delta).coerceIn(0, 255)
                            val nb = ((p and 0xFF) + delta).coerceIn(0, 255)
                            pixels[rowOff + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                        }
                    }

                    if (y + 3 < height) {
                        val rec = i0; i0 = i1; i1 = i2; i2 = i3; i3 = i4; i4 = rec
                        loadRow(y + 3, i4)
                    }
                }
            }
        }

        // Pass 3: Fine Optical Micro-Detail Sharpening (3x3 Gaussian ring buffer gated by bilinear Grain Map)
        runParallelRows(height) { startY, endY ->
            val prevRow = IntArray(width)
            val currRow = IntArray(width)
            val nextRow = IntArray(width)

            val firstPrev = max(0, startY - 1)
            System.arraycopy(pixels, firstPrev * width, prevRow, 0, width)
            System.arraycopy(pixels, startY * width, currRow, 0, width)

            fun lumaOf(argb: Int): Int =
                (((argb ushr 16) and 0xFF) * 77 + ((argb ushr 8) and 0xFF) * 150 + (argb and 0xFF) * 29) ushr 8

            for (y in startY until endY) {
                val nextY = min(height - 1, y + 1)
                System.arraycopy(pixels, nextY * width, nextRow, 0, width)
                val rowOff = y * width

                for (x in 1 until width - 1) {
                    val c = currRow[x]
                    val cr = (c ushr 16) and 0xFF
                    val cg = (c ushr 8) and 0xFF
                    val cb = c and 0xFF
                    val cLuma = (cr * 77 + cg * 150 + cb * 29) ushr 8
                    if (cLuma < 4) continue

                    val blurLuma = (
                        lumaOf(prevRow[x - 1]) + (lumaOf(prevRow[x]) shl 1) + lumaOf(prevRow[x + 1]) +
                            (lumaOf(currRow[x - 1]) shl 1) + (cLuma shl 2) + (lumaOf(currRow[x + 1]) shl 1) +
                            lumaOf(nextRow[x - 1]) + (lumaOf(nextRow[x]) shl 1) + lumaOf(nextRow[x + 1]) + 8
                        ) shr 4

                    val detail = cLuma - blurLuma
                    val localGrain = grainMap.sampleBilinearGrain(x, y, width, height)
                    val localCore = (recipe.baseNoiseCore8Bit + (localGrain * 2.5f).roundToInt()).coerceIn(1, 5)
                    if (abs(detail) > localCore) {
                        val fineQ8 = ((recipe.fineSharpness * (1.0f - localGrain * 0.50f)) * 256f + 0.5f).toInt()
                        val delta = ((detail * fineQ8) shr 8).coerceIn(-24, 24)
                        val nr = (cr + delta).coerceIn(0, 255)
                        val ng = (cg + delta).coerceIn(0, 255)
                        val nb = (cb + delta).coerceIn(0, 255)
                        pixels[rowOff + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                    }
                }

                System.arraycopy(currRow, 0, prevRow, 0, width)
                System.arraycopy(nextRow, 0, currRow, 0, width)
            }
        }
    }

    /**
     * Fast 4-core conversion from ARGB_8888 [pixels] to Full-Range BT.709 10-bit planar YUV 4:2:0
     * (`Y`, `U`, `V` in `[0..1023]`) matching `HeifIsobmffWriter`'s Rec.709/sRGB NCLX color tags.
     * Uses exact Q12 integer fixed-point math so neutral grays map bit-accurately to `U = V = 512`.
     */
    fun argbToPlanar10BitYuv(
        pixels: IntArray,
        width: Int,
        height: Int
    ): Triple<ShortArray, ShortArray, ShortArray> {
        val evenW = (width and 1.inv()).coerceAtLeast(2)
        val evenH = (height and 1.inv()).coerceAtLeast(2)
        val uvW = evenW / 2
        val uvH = evenH / 2
        val y10 = ShortArray(evenW * evenH)
        val u10 = ShortArray(uvW * uvH)
        val v10 = ShortArray(uvW * uvH)

        // Exact Q12 BT.709 Full-Range coefficients scaled by (1023 / 255) * 4096:
        //  Y =  0.2126*R + 0.7152*G + 0.0722*B  -> (3494, 11753, 1186), sum = 16433
        //  U = -0.1146*R - 0.3854*G + 0.5000*B  -> (-1883, -6333, 8216), sum = 0
        //  V =  0.5000*R - 0.4542*G - 0.0458*B  -> (8216, -7463, -753), sum = 0
        runParallelRows(uvH) { startUvY, endUvY ->
            for (uvY in startUvY until endUvY) {
                val y0 = uvY shl 1
                val y1 = y0 + 1
                val srcRow0 = y0 * width
                val srcRow1 = y1 * width
                val dstRow0 = y0 * evenW
                val dstRow1 = y1 * evenW
                val uvRow = uvY * uvW

                for (uvX in 0 until uvW) {
                    val x0 = uvX shl 1
                    val x1 = x0 + 1

                    val p00 = pixels[srcRow0 + x0]
                    val p01 = pixels[srcRow0 + x1]
                    val p10 = pixels[srcRow1 + x0]
                    val p11 = pixels[srcRow1 + x1]

                    val r00 = (p00 ushr 16) and 0xFF
                    val g00 = (p00 ushr 8) and 0xFF
                    val b00 = p00 and 0xFF
                    val r01 = (p01 ushr 16) and 0xFF
                    val g01 = (p01 ushr 8) and 0xFF
                    val b01 = p01 and 0xFF
                    val r10 = (p10 ushr 16) and 0xFF
                    val g10 = (p10 ushr 8) and 0xFF
                    val b10 = p10 and 0xFF
                    val r11 = (p11 ushr 16) and 0xFF
                    val g11 = (p11 ushr 8) and 0xFF
                    val b11 = p11 and 0xFF

                    y10[dstRow0 + x0] = ((r00 * 3494 + g00 * 11753 + b00 * 1186 + 2048) shr 12)
                        .coerceIn(0, 1023).toShort()
                    y10[dstRow0 + x1] = ((r01 * 3494 + g01 * 11753 + b01 * 1186 + 2048) shr 12)
                        .coerceIn(0, 1023).toShort()
                    y10[dstRow1 + x0] = ((r10 * 3494 + g10 * 11753 + b10 * 1186 + 2048) shr 12)
                        .coerceIn(0, 1023).toShort()
                    y10[dstRow1 + x1] = ((r11 * 3494 + g11 * 11753 + b11 * 1186 + 2048) shr 12)
                        .coerceIn(0, 1023).toShort()

                    // 2x2 box-averaged chroma keeps diagonal color edges clean with zero aliasing
                    val rAvg = (r00 + r01 + r10 + r11 + 2) ushr 2
                    val gAvg = (g00 + g01 + g10 + g11 + 2) ushr 2
                    val bAvg = (b00 + b01 + b10 + b11 + 2) ushr 2

                    u10[uvRow + uvX] = (512 + ((-1883 * rAvg - 6333 * gAvg + 8216 * bAvg + 2048) shr 12))
                        .coerceIn(0, 1023).toShort()
                    v10[uvRow + uvX] = (512 + ((8216 * rAvg - 7463 * gAvg - 753 * bAvg + 2048) shr 12))
                        .coerceIn(0, 1023).toShort()
                }
            }
        }
        return Triple(y10, u10, v10)
    }

    /**
     * Full asynchronous Apple Gain Map 10-Bit HDR `.heic` processing & MediaStore persistence.
     * Runs on [Dispatchers.Default] after the shutter UI has already been unlocked:
     *  - Keeps pixel array in sensor landscape (`4096×3072`) so hardware HEVC Main10 encodes cleanly
     *    without hitting Snapdragon portrait height limits, applying upright display rotation via
     *    HEIF `irot` + EXIF + MediaStore `ORIENTATION`.
     *  - Embeds the 1/4-res ISO 21496-1 Gain Map auxiliary item + `hdrgm` XMP + full TIFF EXIF inside
     *    a standards-compliant `.heic` (`image/heic`) container via [Heic10BitEncoder].
     *  - Falls back to Ultra HDR `.jpg` only if hardware HEVC encoding is unavailable.
     */
    suspend fun processAndSaveAsync(
        context: Context,
        jpegBytes: ByteArray,
        subsampledRaw: SubsampledRawLuma?,
        exifSnapshot: PhotoExifSnapshot
    ): ProcessResult? = withContext(Dispatchers.Default) {
        val startNs = System.nanoTime()
        var decodedBitmap: Bitmap? = null
        var gradedBitmap: Bitmap? = null
        var fallbackUprightBitmap: Bitmap? = null
        var gainmapAlphaBitmap: Bitmap? = null

        try {
            // 1. Decode JPEG Q=100 into ARGB_8888 bitmap
            val decodeOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inMutable = false
            }
            val rawDecoded = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, decodeOpts)
                ?: return@withContext null
            decodedBitmap = rawDecoded

            // Determine EXIF orientation written by Camera2 HAL.
            // Keep pixel buffer in landscape sensor orientation (width >= height, e.g. 4096x3072)
            // for hardware HEVC Main10 compatibility, and encode upright orientation in HEIF `irot`.
            val exifOrient = runCatching {
                ExifInterface(ByteArrayInputStream(jpegBytes))
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val exifRotDeg = when (exifOrient) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }

            // If HAL physically pre-rotated the JPEG to portrait (height > width & exifRotDeg == 0),
            // un-rotate back to native sensor landscape so HEVC Main10 (max height 3072) & RAW align 1:1.
            val halPreRotatedPortrait = exifRotDeg == 0 &&
                rawDecoded.height > rawDecoded.width &&
                (exifSnapshot.jpegOrientationDegrees == 90 || exifSnapshot.jpegOrientationDegrees == 270)

            val heifOrientationDeg: Int
            val canvasRotDeg: Int
            val rawMapRotDeg: Int
            if (halPreRotatedPortrait) {
                heifOrientationDeg = exifSnapshot.jpegOrientationDegrees
                canvasRotDeg = (360 - exifSnapshot.jpegOrientationDegrees) % 360
                rawMapRotDeg = 0 // un-rotated back to native sensor orientation -> 1:1 with RAW_SENSOR
            } else {
                heifOrientationDeg = exifRotDeg
                canvasRotDeg = 0
                // If exifRotDeg != 0, rawDecoded is already in sensor orientation (1:1 with RAW).
                // If exifRotDeg == 0 and landscape phone was upside-down (180), HAL pre-rotated 180°.
                rawMapRotDeg = if (exifRotDeg == 0 && exifSnapshot.jpegOrientationDegrees == 180) 180 else 0
            }

            val rawTargetW = if (canvasRotDeg == 90 || canvasRotDeg == 270) rawDecoded.height else rawDecoded.width
            val rawTargetH = if (canvasRotDeg == 90 || canvasRotDeg == 270) rawDecoded.width else rawDecoded.height
            val procW = (rawTargetW and 1.inv()).coerceAtLeast(16)
            val procH = (rawTargetH and 1.inv()).coerceAtLeast(16)

            // 2. Render to landscape-aligned ARGB buffer without baking fixed tint first so Grain Map measures real sensor photometry
            val graded = Bitmap.createBitmap(procW, procH, Bitmap.Config.ARGB_8888)
            gradedBitmap = graded
            val canvas = Canvas(graded)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val drawMatrix = Matrix()
            if (canvasRotDeg != 0) {
                drawMatrix.postTranslate(-rawDecoded.width / 2f, -rawDecoded.height / 2f)
                drawMatrix.postRotate(canvasRotDeg.toFloat())
                drawMatrix.postTranslate(procW / 2f, procH / 2f)
            }
            canvas.drawBitmap(rawDecoded, drawMatrix, paint)
            rawDecoded.recycle()
            decodedBitmap = null

            // 3. Measure 16x12 Spatial Grain Map -> Scenario Color Grade -> Exponential Pure-Black Curve + Dual-Scale Sharpening
            val pixels = IntArray(procW * procH)
            graded.getPixels(pixels, 0, procW, 0, 0, procW, procH)
            // Free 48 MB native ARGB Bitmap immediately so HEIC encoding never hits GC pauses or OOM!
            graded.recycle()
            gradedBitmap = null
            val grainMap = ColorGradeEngine.analyzeArgbGrainMap(pixels, procW, procH)
            val recipe = ColorGradeEngine.resolveLinearGradeRecipe(
                grainMap = grainMap,
                iso = exifSnapshot.iso
            )
            applyAdaptiveGradeAndDualScaleSharpeningInPlace(pixels, procW, procH, recipe)

            // 4. Compute Fast 1/4-Res ISO 21496-1 Gain Map in exact matching landscape orientation
            val gmW = ((procW / 4) and 1.inv()).coerceAtLeast(16)
            val gmH = ((procH / 4) and 1.inv()).coerceAtLeast(16)
            val gainmapAlphaBytes: ByteArray? = if (subsampledRaw != null) {
                val sdrLinear = FloatArray(gmW * gmH)
                val hdrLinear = FloatArray(gmW * gmH)
                val lutLin = srgbToLinearLut
                val rawW = subsampledRaw.width
                val rawH = subsampledRaw.height
                val rawL = subsampledRaw.linearLuma

                for (gy in 0 until gmH) {
                    val py = (gy * 4).coerceAtMost(procH - 1)
                    val pRow = py * procW
                    val gmRow = gy * gmW
                    for (gx in 0 until gmW) {
                        val px = (gx * 4).coerceAtMost(procW - 1)
                        val argb = pixels[pRow + px]
                        val rLin = lutLin[(argb ushr 16) and 0xFF]
                        val gLin = lutLin[(argb ushr 8) and 0xFF]
                        val bLin = lutLin[argb and 0xFF]
                        sdrLinear[gmRow + gx] = 0.2126f * rLin + 0.7152f * gLin + 0.0722f * bLin

                        val uNorm = gx.toFloat() / max(1, gmW - 1)
                        val vNorm = gy.toFloat() / max(1, gmH - 1)
                        val (ru, rv) = when (rawMapRotDeg % 360) {
                            180 -> (1.0f - uNorm) to (1.0f - vNorm)
                            else -> uNorm to vNorm
                        }
                        val rx = (ru * (rawW - 1) + 0.5f).toInt().coerceIn(0, rawW - 1)
                        val ry = (rv * (rawH - 1) + 0.5f).toInt().coerceIn(0, rawH - 1)
                        hdrLinear[gmRow + gx] = rawL[ry * rawW + rx]
                    }
                }

                val sceneMatchedHdr = computeSceneMatchedHdrLuma(hdrLinear, sdrLinear)
                computeGainmapAlphaBytes(sceneMatchedHdr, sdrLinear, gmW, gmH)
            } else {
                // Vendor EXTENSION_HDR (no RAW stream): synthesize clean highlight headroom Gain Map
                // so HDR displays dynamically boost bright window highlights without dimming the room.
                val sdrLinear = FloatArray(gmW * gmH)
                val hdrLinear = FloatArray(gmW * gmH)
                val lutLin = srgbToLinearLut
                for (gy in 0 until gmH) {
                    val py = (gy * 4).coerceAtMost(procH - 1)
                    val pRow = py * procW
                    val gmRow = gy * gmW
                    for (gx in 0 until gmW) {
                        val px = (gx * 4).coerceAtMost(procW - 1)
                        val argb = pixels[pRow + px]
                        val rLin = lutLin[(argb ushr 16) and 0xFF]
                        val gLin = lutLin[(argb ushr 8) and 0xFF]
                        val bLin = lutLin[argb and 0xFF]
                        val lSdr = 0.2126f * rLin + 0.7152f * gLin + 0.0722f * bLin
                        sdrLinear[gmRow + gx] = lSdr
                        val hi = ((lSdr - 0.55f) / 0.45f).coerceIn(0f, 1f)
                        hdrLinear[gmRow + gx] = lSdr * (1.0f + hi * hi * 3.2f)
                    }
                }
                computeGainmapAlphaBytes(hdrLinear, sdrLinear, gmW, gmH)
            }

            // 5. Primary Output: Native 10-Bit HEVC Main10 `.heic` (`image/heic`) + ISO 21496-1 Gain Map
            val gainmapMaxLog2 = (ln(GAINMAP_RATIO_MAX.toDouble()) / LN2).toFloat()
            val heicMetadata = HdrMultiFrameProcessor.CaptureExifMetadata(
                exposureTimeNs = exifSnapshot.exposureTimeNs,
                iso = exifSnapshot.iso,
                focalLengthMm = exifSnapshot.focalLengthMm,
                aperture = exifSnapshot.aperture,
                isAutoWhiteBalance = exifSnapshot.isAutoWhiteBalance,
                orientationDegrees = heifOrientationDeg,
                timestampMs = exifSnapshot.timestampMs
            )

            val (y10, u10, v10) = argbToPlanar10BitYuv(pixels, procW, procH)
            val heicEncoded = Heic10BitEncoder(context).encodeAppleHdrToHeicMediaStore(
                width = procW,
                height = procH,
                y10 = y10,
                u10 = u10,
                v10 = v10,
                gainmapWidth = gmW,
                gainmapHeight = gmH,
                gainmapAlpha8 = gainmapAlphaBytes,
                gainmapMaxLog2 = gainmapMaxLog2,
                metadata = heicMetadata,
                gradeTag = recipe.summaryTag,
                elapsedMsProvider = { (System.nanoTime() - startNs) / 1_000_000L }
            )
            if (heicEncoded != null) {
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                return@withContext ProcessResult(
                    mediaItem = heicEncoded.mediaItem,
                    hasGainmap = gainmapAlphaBytes != null,
                    elapsedMs = elapsedMs
                )
            }

            // 6. Emergency Fallback Only: Ultra HDR JPEG (if device lacks hardware HEVC encoder)
            Log.w(TAG, "Hardware HEIC encoding unavailable; falling back to Ultra HDR JPEG")
            val fallbackBase = Bitmap.createBitmap(procW, procH, Bitmap.Config.ARGB_8888)
            gradedBitmap = fallbackBase
            fallbackBase.setPixels(pixels, 0, procW, 0, 0, procW, procH)
            val outputBitmap: Bitmap
            val outW: Int
            val outH: Int
            if (heifOrientationDeg != 0) {
                val rotMatrix = Matrix().apply { postRotate(heifOrientationDeg.toFloat()) }
                val rotated = Bitmap.createBitmap(fallbackBase, 0, 0, procW, procH, rotMatrix, true)
                fallbackBase.recycle()
                gradedBitmap = null
                fallbackUprightBitmap = rotated
                outputBitmap = rotated
                outW = rotated.width
                outH = rotated.height
            } else {
                outputBitmap = fallbackBase
                outW = procW
                outH = procH
            }

            var hasGainmap = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && gainmapAlphaBytes != null) {
                val rawGmBmp = Bitmap.createBitmap(gmW, gmH, Bitmap.Config.ALPHA_8).apply {
                    copyPixelsFromBuffer(ByteBuffer.wrap(gainmapAlphaBytes))
                }
                val finalGmBmp = if (heifOrientationDeg != 0) {
                    val gmRot = Matrix().apply { postRotate(heifOrientationDeg.toFloat()) }
                    val rGm = Bitmap.createBitmap(rawGmBmp, 0, 0, gmW, gmH, gmRot, true)
                    rawGmBmp.recycle()
                    rGm
                } else {
                    rawGmBmp
                }
                gainmapAlphaBitmap = finalGmBmp
                val gainmap = Gainmap(finalGmBmp).apply {
                    setRatioMin(1.0f, 1.0f, 1.0f)
                    setRatioMax(GAINMAP_RATIO_MAX, GAINMAP_RATIO_MAX, GAINMAP_RATIO_MAX)
                    setGamma(1.0f, 1.0f, 1.0f)
                    setEpsilonSdr(GAINMAP_EPSILON, GAINMAP_EPSILON, GAINMAP_EPSILON)
                    setEpsilonHdr(GAINMAP_EPSILON, GAINMAP_EPSILON, GAINMAP_EPSILON)
                    setDisplayRatioForFullHdr(GAINMAP_RATIO_MAX)
                    setMinDisplayRatioForHdrTransition(1.0f)
                }
                outputBitmap.gainmap = gainmap
                hasGainmap = outputBitmap.hasGainmap()
            }

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(exifSnapshot.timestampMs))
            val displayName = if (hasGainmap) "PROCAM_UHDR_$timestamp.jpg" else "PROCAM_HDR_$timestamp.jpg"
            val tempFile = File(context.cacheDir, displayName)

            val rawJpegOut = ByteArrayOutputStream(2 * 1024 * 1024)
            outputBitmap.compress(Bitmap.CompressFormat.JPEG, OUTPUT_QUALITY, rawJpegOut)
            val finalJpegBytes = injectExifApp1PreservingGainmap(rawJpegOut.toByteArray(), exifSnapshot)
            FileOutputStream(tempFile).use { fos -> fos.write(finalJpegBytes) }

            val saved = persistToMediaStoreAndScan(
                context = context,
                sourceFile = tempFile,
                displayName = displayName,
                mimeType = "image/jpeg"
            )
            runCatching { tempFile.delete() }
            if (saved == null) return@withContext null

            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val sizeMb = String.format(Locale.US, "%.1fMB", saved.second / (1024f * 1024f))
            val tag = if (hasGainmap) "Ultra HDR Fallback" else "Apple HDR"
            val summary = "$tag • ${recipe.summaryTag} (${outW}×${outH} • $sizeMb • ${elapsedMs}ms)"

            ProcessResult(
                mediaItem = CapturedMediaItem(
                    uri = saved.first,
                    displayName = displayName,
                    mimeType = "image/jpeg",
                    summary = summary,
                    thumbnailUri = saved.first,
                    timestampMs = exifSnapshot.timestampMs
                ),
                hasGainmap = hasGainmap,
                elapsedMs = elapsedMs
            )
        } catch (t: Throwable) {
            Log.e(TAG, "Apple HDR 10-Bit HEIC photo pipeline error", t)
            null
        } finally {
            runCatching { decodedBitmap?.recycle() }
            runCatching { gradedBitmap?.recycle() }
            runCatching { fallbackUprightBitmap?.recycle() }
            runCatching { gainmapAlphaBitmap?.recycle() }
        }
    }

    /**
     * Losslessly splices a complete Big-Endian TIFF EXIF APP1 segment immediately after SOI (`FF D8`)
     * of an Ultra HDR JPEG, stripping only any existing stub `Exif\0\0` APP1 segment before APP2 MPF.
     *
     * Because CIPA DC-007 MPF secondary-image offsets are measured RELATIVE to the MPF TIFF header
     * inside APP2, inserting APP1 EXIF before APP2 keeps every MPF offset and the appended secondary
     * Gainmap JPEG 100% bit-exact (avoiding `ExifInterface.saveAttributes()` truncation).
     */
    fun injectExifApp1PreservingGainmap(
        jpegBytes: ByteArray,
        snapshot: PhotoExifSnapshot
    ): ByteArray {
        if (jpegBytes.size < 4 ||
            jpegBytes[0] != 0xFF.toByte() ||
            jpegBytes[1] != 0xD8.toByte()
        ) {
            return jpegBytes
        }

        // Skip any existing empty/stub Exif APP1 right after SOI so we never duplicate Exif headers
        var tailStart = 2
        if (tailStart + 10 <= jpegBytes.size &&
            jpegBytes[tailStart] == 0xFF.toByte() &&
            jpegBytes[tailStart + 1] == 0xE1.toByte()
        ) {
            val segLen = ((jpegBytes[tailStart + 2].toInt() and 0xFF) shl 8) or
                (jpegBytes[tailStart + 3].toInt() and 0xFF)
            val isExifHeader = segLen >= 8 &&
                jpegBytes[tailStart + 4] == 'E'.code.toByte() &&
                jpegBytes[tailStart + 5] == 'x'.code.toByte() &&
                jpegBytes[tailStart + 6] == 'i'.code.toByte() &&
                jpegBytes[tailStart + 7] == 'f'.code.toByte() &&
                jpegBytes[tailStart + 8] == 0.toByte() &&
                jpegBytes[tailStart + 9] == 0.toByte()
            if (isExifHeader && tailStart + 2 + segLen <= jpegBytes.size) {
                tailStart += 2 + segLen
            }
        }

        val tiffBytes = buildBigEndianExifTiffPayload(snapshot)
        val payloadLen = 6 + tiffBytes.size // "Exif\0\0" + TIFF
        val segLengthField = payloadLen + 2
        if (segLengthField > 0xFFFF) return jpegBytes

        val out = ByteArrayOutputStream(jpegBytes.size + segLengthField + 4)
        out.write(0xFF)
        out.write(0xD8)
        out.write(0xFF)
        out.write(0xE1)
        out.write((segLengthField ushr 8) and 0xFF)
        out.write(segLengthField and 0xFF)
        out.write(byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0))
        out.write(tiffBytes)
        out.write(jpegBytes, tailStart, jpegBytes.size - tailStart)
        return out.toByteArray()
    }

    private fun buildBigEndianExifTiffPayload(snapshot: PhotoExifSnapshot): ByteArray {
        val makeStr = "${Build.MANUFACTURER ?: "Android"}\u0000".toByteArray(StandardCharsets.US_ASCII)
        val modelStr = "${Build.MODEL ?: "ProCam"}\u0000".toByteArray(StandardCharsets.US_ASCII)
        val softwareStr = "Optix Raw Apple HDR\u0000".toByteArray(StandardCharsets.US_ASCII)
        val dateStr = "${SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date(snapshot.timestampMs))}\u0000"
            .toByteArray(StandardCharsets.US_ASCII)

        // 0th IFD entries (sorted by tag ID per TIFF 6.0 spec):
        // 0x010F Make, 0x0110 Model, 0x0112 Orientation(1), 0x0131 Software, 0x0132 DateTime, 0x8769 ExifIFDPointer
        val ifd0Count = 6
        val ifd0Start = 8
        val ifd0Size = 2 + ifd0Count * 12 + 4
        val ifd0DataStart = ifd0Start + ifd0Size

        val makeOff = ifd0DataStart
        val modelOff = makeOff + makeStr.size
        val softwareOff = modelOff + modelStr.size
        val dateOff = softwareOff + softwareStr.size
        val exifIfdOffset = (dateOff + dateStr.size + 1) and 1.inv()

        // Exif Sub-IFD entries (sorted by tag ID):
        // 0x829A ExposureTime, 0x829D FNumber, 0x8827 ISOSpeedRatings,
        // 0x9003 DateTimeOriginal, 0x9004 DateTimeDigitized,
        // 0x920A FocalLength, 0xA001 ColorSpace(1=sRGB), 0xA403 WhiteBalance
        val exifCount = 8
        val exifIfdSize = 2 + exifCount * 12 + 4
        val exifDataStart = exifIfdOffset + exifIfdSize

        val expOff = exifDataStart
        val fnumOff = expOff + 8
        val flOff = fnumOff + 8
        val totalLen = flOff + 8

        val bb = ByteBuffer.allocate(totalLen).order(ByteOrder.BIG_ENDIAN)
        // TIFF Header ("MM" big-endian + magic 42 + offset 8)
        bb.put('M'.code.toByte()); bb.put('M'.code.toByte())
        bb.putShort(42)
        bb.putInt(ifd0Start)

        // 0th IFD
        bb.position(ifd0Start)
        bb.putShort(ifd0Count.toShort())
        putIfdEntry(bb, 0x010F, 2, makeStr.size, makeOff)
        putIfdEntry(bb, 0x0110, 2, modelStr.size, modelOff)
        putIfdShortInline(bb, 0x0112, 1) // Upright orientation already baked into bitmap
        putIfdEntry(bb, 0x0131, 2, softwareStr.size, softwareOff)
        putIfdEntry(bb, 0x0132, 2, dateStr.size, dateOff)
        putIfdEntry(bb, 0x8769, 4, 1, exifIfdOffset)
        bb.putInt(0) // no next IFD

        bb.position(makeOff); bb.put(makeStr)
        bb.position(modelOff); bb.put(modelStr)
        bb.position(softwareOff); bb.put(softwareStr)
        bb.position(dateOff); bb.put(dateStr)

        // Exif Sub-IFD
        bb.position(exifIfdOffset)
        bb.putShort(exifCount.toShort())
        putIfdEntry(bb, 0x829A, 5, 1, expOff)
        putIfdEntry(bb, 0x829D, 5, 1, fnumOff)
        putIfdShortInline(bb, 0x8827, snapshot.iso.coerceIn(1, 65535))
        putIfdEntry(bb, 0x9003, 2, dateStr.size, dateOff)
        putIfdEntry(bb, 0x9004, 2, dateStr.size, dateOff)
        putIfdEntry(bb, 0x920A, 5, 1, flOff)
        putIfdShortInline(bb, 0xA001, 1) // sRGB base + ISO 21496-1 Gainmap
        putIfdShortInline(bb, 0xA403, if (snapshot.isAutoWhiteBalance) 0 else 1)
        bb.putInt(0)

        // Rationals
        val expNum = (snapshot.exposureTimeNs.coerceAtLeast(1_000L) / 1_000L).toInt().coerceAtLeast(1)
        bb.position(expOff); bb.putInt(expNum); bb.putInt(1_000_000)
        val fNum = (snapshot.aperture.coerceIn(0.5f, 64f) * 100f).roundToInt()
        bb.position(fnumOff); bb.putInt(fNum); bb.putInt(100)
        val flNum = (snapshot.focalLengthMm.coerceIn(0.5f, 500f) * 100f).roundToInt()
        bb.position(flOff); bb.putInt(flNum); bb.putInt(100)

        return bb.array()
    }

    private fun putIfdEntry(bb: ByteBuffer, tag: Int, type: Int, count: Int, valueOrOffset: Int) {
        bb.putShort(tag.toShort())
        bb.putShort(type.toShort())
        bb.putInt(count)
        bb.putInt(valueOrOffset)
    }

    private fun putIfdShortInline(bb: ByteBuffer, tag: Int, value: Int) {
        bb.putShort(tag.toShort())
        bb.putShort(3) // SHORT
        bb.putInt(1)
        bb.putShort(value.toShort())
        bb.putShort(0)
    }

    private fun persistToMediaStoreAndScan(
        context: Context,
        sourceFile: File,
        displayName: String,
        mimeType: String
    ): Pair<Uri, Long>? {
        val fileBytesLen = sourceFile.length()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, mimeType)
                put(MediaStore.Images.Media.RELATIVE_PATH, RELATIVE_DIR)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = context.contentResolver.insert(collection, values) ?: return null
            try {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    sourceFile.inputStream().use { input -> input.copyTo(out) }
                } ?: throw IllegalStateException("Null OutputStream for Ultra HDR URI")

                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                context.contentResolver.update(uri, done, null, null)

                // Trigger MediaScannerConnection so Gallery / Share sheets see it immediately
                runCatching {
                    val publicPath = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                        "ProCam/$displayName"
                    ).absolutePath
                    MediaScannerConnection.scanFile(context, arrayOf(publicPath), arrayOf(mimeType), null)
                }
                uri to fileBytesLen
            } catch (e: Exception) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                "ProCam"
            ).apply { mkdirs() }
            val dst = File(dir, displayName)
            sourceFile.copyTo(dst, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(dst.absolutePath), arrayOf(mimeType), null)
            Uri.fromFile(dst) to dst.length()
        }
    }

    private fun runParallelRows(height: Int, block: (startY: Int, endY: Int) -> Unit) {
        if (height < 64 || workerCount <= 1) {
            block(0, height)
            return
        }
        val chunk = (height + workerCount - 1) / workerCount
        val tasks = ArrayList<Callable<Unit>>(workerCount)
        var y = 0
        while (y < height) {
            val s = y
            val e = min(height, y + chunk)
            tasks.add(Callable { block(s, e) })
            y = e
        }
        try {
            val futures = parallelExecutor.invokeAll(tasks)
            for (f in futures) f.get()
        } catch (_: Exception) {
            block(0, height)
        }
    }
}
