package com.example

import android.media.MediaCodecInfo
import com.example.camera.AppleHdrPhotoPipeline
import com.example.camera.Camera2Manager
import com.example.camera.ColorGradeEngine
import com.example.camera.HdrMultiFrameProcessor
import com.example.camera.HdrPlusAlignmentEngine
import com.example.camera.Heic10BitEncoder
import com.example.camera.HeifIsobmffWriter
import com.example.camera.ManualCameraSettings
import com.example.camera.PhotoFormat
import com.example.camera.ProVideoRecorder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Pure JVM unit tests for 10-Bit HEIC P010 packing, 3-frame HDR fusion,
 * asymmetric chroma/luma denoising, midtone S-curve, and Display P3 + Gainmap HEIF container output.
 */
class ExampleUnitTest {

    @Test
    fun p010SampleToUint8_roundsUpper10BitsCorrectly() {
        // 0x0000 -> 0
        assertEquals(0, Heic10BitEncoder.p010SampleToUint8(0x00, 0x00).toInt() and 0xFF)
        // 0xFFC0 (max 10-bit = 1023 << 6) -> 255
        assertEquals(255, Heic10BitEncoder.p010SampleToUint8(0xC0.toByte(), 0xFF.toByte()).toInt() and 0xFF)
        // 0x8000 (mid-gray 512 << 6) -> 128
        assertEquals(128, Heic10BitEncoder.p010SampleToUint8(0x00, 0x80.toByte()).toInt() and 0xFF)
    }

    @Test
    fun copyP010Row_unpacksInterleavedPixelStride4ToContiguous() {
        // Interleaved P010 UV plane: [U0_lo, U0_hi, V0_lo, V0_hi, U1_lo, U1_hi, V1_lo, V1_hi]
        val src = byteArrayOf(0x40, 0x7F, 0x00, 0x80.toByte(), 0xC0.toByte(), 0x10, 0x00, 0x20)
        val dst = ByteArray(4)
        Heic10BitEncoder.copyP010Row(
            src = src,
            srcOffset = 0,
            srcPixelStride = 4,
            dst = dst,
            dstOffset = 0,
            dstPixelStride = 2,
            sampleCount = 2
        )
        assertArrayEquals(byteArrayOf(0x40, 0x7F, 0xC0.toByte(), 0x10), dst)
    }

    @Test
    fun heicGridAndAlignmentMath_matches4096x3072() {
        assertEquals(8 to 6, Heic10BitEncoder.computeTileGrid(4096, 3072, 512))
        assertEquals(4096, Heic10BitEncoder.alignUp(4096, 16))
        assertEquals(3072, Heic10BitEncoder.alignUp(3072, 16))
        assertEquals(1088, Heic10BitEncoder.alignUp(1080, 16))
    }

    @Test
    fun defaultManualSettings_preservesRawAndJpegDefault() {
        val defaults = ManualCameraSettings()
        assertEquals(PhotoFormat.RAW_JPEG, defaults.photoFormat)
        assertEquals(true, defaults.rawDngEnabled)
    }

    @Test
    fun midtoneSCurveLut_isMonotonicAndPreservesEndpoints() {
        val lut = HdrMultiFrameProcessor.buildMidtoneSCurveLut()
        assertEquals(1024, lut.size)
        assertEquals(0, lut[0].toInt())
        assertEquals(1023, lut[1023].toInt())
        for (i in 1 until lut.size) {
            assertTrue("LUT must be non-decreasing at $i", lut[i].toInt() >= lut[i - 1].toInt())
        }
    }

    @Test
    fun hdrFourFrameBurstFusion_averagesBaseNoiseLiftsShadowsAndBuildsGainmap() {
        val w = 64
        val h = 64
        val uvW = w / 2
        val uvH = h / 2

        fun makeFrame(evScale: Float, lumaOffset: Int, chromaNoiseAmp: Int): Triple<ShortArray, ShortArray, ShortArray> {
            val y = ShortArray(w * h)
            val u = ShortArray(uvW * uvH)
            val v = ShortArray(uvW * uvH)
            for (row in 0 until h) {
                for (col in 0 until w) {
                    // Left half = dark shadow (< 45 in 8-bit -> ~100 in 10-bit), right half = highlight (> 210 in 8-bit -> ~960 in 10-bit)
                    val baseY = if (col < w / 2) 100f else 960f
                    y[row * w + col] = (baseY * evScale + lumaOffset).toInt().coerceIn(0, 1023).toShort()
                }
            }
            for (row in 0 until uvH) {
                for (col in 0 until uvW) {
                    val sign = if (((row + col) and 1) == 0) 1 else -1
                    u[row * uvW + col] = (512 + sign * chromaNoiseAmp).coerceIn(0, 1023).toShort()
                    v[row * uvW + col] = (512 - sign * chromaNoiseAmp).coerceIn(0, 1023).toShort()
                }
            }
            return Triple(y, u, v)
        }

        val frameBase1 = makeFrame(evScale = 1.0f, lumaOffset = +10, chromaNoiseAmp = 24)
        val frameBase2 = makeFrame(evScale = 1.0f, lumaOffset = -10, chromaNoiseAmp = -24)
        val frameDark = makeFrame(evScale = 0.25f, lumaOffset = 0, chromaNoiseAmp = 12)
        val frameBright = makeFrame(evScale = 2.52f, lumaOffset = 0, chromaNoiseAmp = 12)

        val fused = HdrMultiFrameProcessor.fuseRaw10BitArraysForTest(
            width = w,
            height = h,
            frames = listOf(frameBase1, frameBase2, frameDark, frameBright),
            evStops = listOf(0.0f, 0.0f, -2.0f, 1.33f),
            isAutoWb = true,
            iso = 800,
            isHlg10Bt2020 = true
        )

        assertEquals(4, fused.frameCountFused)
        assertEquals(w * h, fused.y10.size)
        assertEquals(uvW * uvH, fused.u10.size)
        assertEquals(uvW * uvH, fused.v10.size)

        // All 10-bit samples stay strictly within [0..1023]
        for (sample in fused.y10) assertTrue(sample.toInt() in 0..1023)
        for (sample in fused.u10) assertTrue(sample.toInt() in 0..1023)
        for (sample in fused.v10) assertTrue(sample.toInt() in 0..1023)

        // Shadow interior (left half) lifted cleanly above dark floor without clipping
        val shadowSample = fused.y10[(h / 2) * w + (w / 4)].toInt()
        assertTrue("Shadow pixel ($shadowSample) should be lifted cleanly", shadowSample > 110)

        // Asymmetric chroma denoising + dual base averaging eliminates checkerboard chroma noise
        val uLeft = fused.u10[(uvH / 2) * uvW + (uvW / 4)].toInt()
        val uRight = fused.u10[(uvH / 2) * uvW + (uvW / 4) + 1].toInt()
        assertTrue(
            "Chroma checkerboard delta (${kotlin.math.abs(uLeft - uRight)}) should drop sharply",
            kotlin.math.abs(uLeft - uRight) < 12
        )

        // Gainmap carries authentic HDR highlight headroom (>= 1 stop) and highlights > shadows
        assertTrue("Gainmap max log2 should be >= 1.0", fused.gainmapMaxLog2 >= 1.0f)
        val gmShadow = fused.gainmapLuma8[(fused.gainmapHeight / 2) * fused.gainmapWidth + (fused.gainmapWidth / 4)].toInt() and 0xFF
        val gmHighlight = fused.gainmapLuma8[(fused.gainmapHeight / 2) * fused.gainmapWidth + (fused.gainmapWidth * 3 / 4)].toInt() and 0xFF
        assertTrue("Highlight gainmap ($gmHighlight) must exceed shadow gainmap ($gmShadow)", gmHighlight > gmShadow)
    }

    @Test
    fun hdrFastTwoFrameBurst_keepsNaturalNonOversaturatedColorsAndRecoversHighlights() {
        val w = 64
        val h = 64
        val uvW = w / 2
        val uvH = h / 2

        fun makeNaturalScene(evScale: Float): Triple<ShortArray, ShortArray, ShortArray> {
            val y = ShortArray(w * h)
            val u = ShortArray(uvW * uvH) { 612 } // moderate blue-green chroma (+100 from 512)
            val v = ShortArray(uvW * uvH) { 612 } // moderate red chroma (+100 from 512)
            for (row in 0 until h) {
                for (col in 0 until w) {
                    val baseY = if (col < w / 2) 480f else 980f
                    y[row * w + col] = (baseY * evScale).toInt().coerceIn(0, 1023).toShort()
                }
            }
            return Triple(y, u, v)
        }

        val baseFrame = makeNaturalScene(1.0f)
        val darkShield = makeNaturalScene(0.31f) // -1.67 EV highlight/anti-glare shield

        val fused = HdrMultiFrameProcessor.fuseRaw10BitArraysForTest(
            width = w,
            height = h,
            frames = listOf(baseFrame, darkShield),
            evStops = listOf(0.0f, -1.67f),
            isAutoWb = true,
            iso = 200,
            isHlg10Bt2020 = true
        )

        assertEquals(2, fused.frameCountFused)
        // Verify natural chroma is NOT over-saturated (must stay at or below moderate natural range)
        val midU = fused.u10[(uvH / 2) * uvW + (uvW / 4)].toInt()
        val midV = fused.v10[(uvH / 2) * uvW + (uvW / 4)].toInt()
        assertTrue("U chroma ($midU) must not be oversaturated above 660", midU in 480..660)
        assertTrue("V chroma ($midV) must not be oversaturated above 660", midV in 480..660)
        assertTrue("Gainmap headroom preserved in 2-frame burst", fused.gainmapMaxLog2 >= 1.0f)
    }

    @Test
    fun hdrPlusAlignment_recoversSubPixelMotionAndRejectsMovingGhosts() {
        val w = 128
        val h = 128
        val uvW = w / 2
        val uvH = h / 2

        // Continuous analytic 2D scene so we can sample exact sub-pixel shifted frames
        fun evalScene(fx: Double, fy: Double): Int {
            val s1 = kotlin.math.sin(fx * 0.28) * kotlin.math.cos(fy * 0.24)
            val s2 = kotlin.math.sin((fx + fy) * 0.17)
            val edge = if (fx > 64.0) 1.0 else -1.0
            val v = 512.0 + 180.0 * s1 + 90.0 * s2 + 80.0 * edge
            return v.toInt().coerceIn(40, 980)
        }

        val trueDx = 2.35f
        val trueDy = -1.25f

        val refY = ShortArray(w * h)
        val altY = ShortArray(w * h)
        val ghostY = ShortArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                refY[idx] = evalScene(x.toDouble(), y.toDouble()).toShort()
                // alt(x + trueDx, y + trueDy) == ref(x, y) -> alt(u, v) = evalScene(u - trueDx, v - trueDy)
                altY[idx] = evalScene(x - trueDx.toDouble(), y - trueDy.toDouble()).toShort()
                // Frame 2 is aligned at (0, 0) except a bright moving ghost block in [20..36, 20..36]
                val isGhost = x in 20..36 && y in 20..36
                ghostY[idx] = if (isGhost) 960.toShort() else refY[idx]
            }
        }

        // 1. Verify hierarchical alignment + 2D parabolic fit recovers (trueDx, trueDy) accurately
        val refPyr = HdrPlusAlignmentEngine.buildLumaPyramid(refY, w, h)
        val altPyr = HdrPlusAlignmentEngine.buildLumaPyramid(altY, w, h)
        val field = HdrPlusAlignmentEngine.alignFramesHierarchical(refPyr, altPyr, refY, altY)

        val centerTileIdx = (field.tilesY / 2) * field.tilesX + (field.tilesX / 2)
        val estDx = field.dx[centerTileIdx]
        val estDy = field.dy[centerTileIdx]
        assertTrue(
            "Estimated sub-pixel dx ($estDx) must be within 0.25 px of $trueDx",
            kotlin.math.abs(estDx - trueDx) < 0.25f
        )
        assertTrue(
            "Estimated sub-pixel dy ($estDy) must be within 0.25 px of $trueDy",
            kotlin.math.abs(estDy - trueDy) < 0.25f
        )

        // 2. Verify streaming MFSR merge aligns altY cleanly & rejects the bright moving ghost
        val neutralU = ShortArray(uvW * uvH) { 512 }
        val neutralV = ShortArray(uvW * uvH) { 512 }
        val refFrame = HdrMultiFrameProcessor.Planar10BitFrame(
            w, h, refY.copyOf(), neutralU.copyOf(), neutralV.copyOf(), -0.33f, false
        )
        val altFrame = HdrMultiFrameProcessor.Planar10BitFrame(
            w, h, altY, neutralU.copyOf(), neutralV.copyOf(), -0.33f, false
        )
        val ghostFrame = HdrMultiFrameProcessor.Planar10BitFrame(
            w, h, ghostY, neutralU.copyOf(), neutralV.copyOf(), -0.33f, false
        )

        val session = HdrMultiFrameProcessor.createStreamingMfsrSession(refFrame, iso = 200)
        session.mergeBaseFrame(altFrame)
        session.mergeBaseFrame(ghostFrame)
        val merged = session.finalizeMergedFrame()

        assertEquals(3, merged.frameCountMerged)
        // Inside the moving ghost block (28, 28), robust merge must reject the 960 ghost pixel
        val refGhostCenter = refY[28 * w + 28].toInt()
        val mergedGhostCenter = merged.y10[28 * w + 28].toInt()
        assertTrue(
            "Ghost block pixel ($mergedGhostCenter) must stay close to ref ($refGhostCenter), not jump toward 960",
            kotlin.math.abs(mergedGhostCenter - refGhostCenter) < 45
        )

        // At static textured interior (72, 64), aligned sub-pixel merge stays faithful to true ref value
        val refStatic = refY[64 * w + 72].toInt()
        val mergedStatic = merged.y10[64 * w + 72].toInt()
        assertTrue(
            "Aligned MFSR pixel ($mergedStatic) must accurately match ref ($refStatic)",
            kotlin.math.abs(mergedStatic - refStatic) < 35
        )
    }

    @Test
    fun unsharpMaskAndVibranceBoost_increaseOpticalEdgeContrastAndRichnessWithoutClipping() {
        val w = 32
        val h = 32
        val y10 = ShortArray(w * h) { idx ->
            val col = idx % w
            if (col < w / 2) 320.toShort() else 620.toShort()
        }
        val beforeEdgeDiff = y10[16 * w + 16].toInt() - y10[16 * w + 15].toInt()
        HdrMultiFrameProcessor.applyUnsharpMask(y10, w, h, amount = 0.45f)
        val afterEdgeDiff = y10[16 * w + 16].toInt() - y10[16 * w + 15].toInt()
        assertTrue("Unsharp mask should sharpen step edge ($afterEdgeDiff > $beforeEdgeDiff)", afterEdgeDiff > beforeEdgeDiff)
        // Flat interior far from edge remains unchanged (no noise amplification)
        assertEquals(320, y10[16 * w + 2].toInt())
        assertEquals(620, y10[16 * w + 28].toInt())

        // Adaptive 1.12x vibrance boost enriches natural chroma centered at 512 without clipping
        val u10 = shortArrayOf(612, 412, 512)
        val v10 = shortArrayOf(612, 412, 512)
        HdrMultiFrameProcessor.applyAdaptiveVibranceBoost(u10, v10, boost = 1.12f)
        assertTrue("Natural positive chroma should boost ~1.12x (${u10[0]})", u10[0].toInt() in 620..628)
        assertTrue("Natural negative chroma should boost ~1.12x (${u10[1]})", u10[1].toInt() in 396..404)
        assertEquals("Neutral gray stays exactly 512", 512, u10[2].toInt())
    }

    @Test
    fun artificialLightAntiGlaze_removesVeilingHaloAndFringeWhilePreservingCoreAndFarPixels() {
        val w = 128
        val h = 128
        val uvW = w / 2
        val uvH = h / 2
        val y10 = ShortArray(w * h) { 120 } // dark indoor/night background
        val u10 = ShortArray(uvW * uvH) { 512 }
        val v10 = ShortArray(uvW * uvH) { 512 }

        // Place a bright localized artificial light bulb at (64, 64) with a milky glare skirt around it
        for (row in 48..80) {
            for (col in 48..80) {
                val dx = col - 64
                val dy = row - 64
                val distSq = dx * dx + dy * dy
                val idx = row * w + col
                when {
                    distSq <= 16 -> y10[idx] = 1020 // intense LED core
                    distSq <= 225 -> y10[idx] = 420 // milky veiling glare skirt around bulb
                }
            }
        }
        // Inject colored glare fringe right next to the bright lamp core (y > 0.75)
        y10[64 * w + 68] = 880
        u10[32 * uvW + 34] = 680
        v10[32 * uvW + 34] = 660

        val glareField = HdrMultiFrameProcessor.computeArtificialLightGlareField(y10, null, w, h)
        assertTrue("Localized artificial light must activate glare field", glareField.active)

        val skirtBefore = y10[64 * w + 74].toInt()
        val farBefore = y10[4 * w + 4].toInt()
        HdrMultiFrameProcessor.applyArtificialLightAntiGlaze(y10, u10, v10, w, h, glareField)

        val coreAfter = y10[64 * w + 64].toInt()
        val skirtAfter = y10[64 * w + 74].toInt()
        val farAfter = y10[4 * w + 4].toInt()

        assertTrue("Lamp core ($coreAfter) stays luminous white", coreAfter >= 990)
        assertTrue("Milky glare skirt ($skirtAfter) must be reduced below $skirtBefore", skirtAfter < skirtBefore - 15)
        assertEquals("Far dark background pixel untouched", farBefore, farAfter)
        assertTrue("Chromatic glare fringe U (${u10[32 * uvW + 34]}) reduced toward neutral 512", u10[32 * uvW + 34].toInt() < 670)
    }

    @Test
    fun heifIsobmffWriter_buildsValidDisplayP3Main10ContainerWithGainmapAndExif() {
        // Synthetic HEVC Annex-B parameter sets: VPS (nalType=32 -> 0x40), SPS (nalType=33 -> 0x42), PPS (nalType=34 -> 0x44)
        val syntheticCsd = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0C, 0x01, 0xFF.toByte(), 0xFF.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x42, 0x01, 0x01, 0x02, 0x20, 0x00, 0x00, 0x03, 0x00, 0x90.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xC1.toByte(), 0x72, 0xB4.toByte(), 0x62
        )
        // Synthetic HEVC IDR slice (nalType=19 -> 0x26)
        val syntheticIdr = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0xAF.toByte(), 0x10, 0x20, 0x30, 0x40, 0x50
        )

        val primary = HeifIsobmffWriter.EncodedHevcImage(
            width = 4096,
            height = 3072,
            is10Bit = true,
            csd0AnnexB = syntheticCsd,
            frameAnnexB = syntheticIdr
        )
        val gainmap = HeifIsobmffWriter.EncodedHevcImage(
            width = 1024,
            height = 768,
            is10Bit = false,
            csd0AnnexB = syntheticCsd,
            frameAnnexB = syntheticIdr
        )
        val metadata = HdrMultiFrameProcessor.CaptureExifMetadata(
            exposureTimeNs = 10_000_000L,
            iso = 200,
            focalLengthMm = 5.4f,
            aperture = 1.8f,
            isAutoWhiteBalance = true,
            orientationDegrees = 90
        )

        val heicBytes = HeifIsobmffWriter.buildHeicContainer(
            HeifIsobmffWriter.HeifBuildInput(
                primary = primary,
                gainmap = gainmap,
                gainmapMaxLog2 = 2.0f,
                metadata = metadata
            )
        )
        assertNotNull("HEIF container bytes must not be null", heicBytes)
        val bytes = heicBytes!!

        // Walk top-level ISOBMFF boxes: must be ftyp -> meta -> mdat summing exactly to bytes.size
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val topBoxes = mutableListOf<String>()
        var offset = 0
        while (offset + 8 <= bytes.size) {
            val boxSize = bb.getInt(offset)
            val boxType = String(bytes, offset + 4, 4, StandardCharsets.US_ASCII)
            assertTrue("Box $boxType size ($boxSize) must be >= 8", boxSize >= 8)
            topBoxes.add(boxType)
            offset += boxSize
        }
        assertEquals(bytes.size, offset)
        assertEquals(listOf("ftyp", "meta", "mdat"), topBoxes)

        // Verify ftyp major brand = heic and compatible brand = mif1
        val ascii = String(bytes, StandardCharsets.ISO_8859_1)
        assertEquals("heic", String(bytes, 8, 4, StandardCharsets.US_ASCII))
        assertTrue("ftyp must include mif1 brand", ascii.contains("mif1"))

        // Verify Display P3 NCLX colr box (primaries=12, transfer=13, matrix=1, fullRange=0x80)
        val nclxPattern = byteArrayOf(
            'n'.code.toByte(), 'c'.code.toByte(), 'l'.code.toByte(), 'x'.code.toByte(),
            0x00, 0x0C, // colour_primaries = 12 (Display P3)
            0x00, 0x0D, // transfer_characteristics = 13 (sRGB)
            0x00, 0x01, // matrix_coefficients = 1 (BT.709)
            0x80.toByte() // full_range_flag = 1
        )
        assertTrue("Must contain Display P3 nclx colr payload", indexOfBytes(bytes, nclxPattern) >= 0)

        // Verify embedded Display P3 ICC v4.3.0 profile in colr(prof) box
        assertTrue("Must contain colr prof ICC profile box", ascii.contains("prof"))
        assertTrue("Must contain ICC profile header signature acsp", ascii.contains("acsp"))
        assertTrue("Must contain Display P3 ICC primaries (rXYZ/gXYZ/bXYZ)", ascii.contains("rXYZ") && ascii.contains("gXYZ") && ascii.contains("bXYZ"))

        // Verify hvcC, auxC Apple/ISO gainmap URN, hdrgm XMP, and Big-Endian TIFF Exif header ("MM" + 42)
        assertTrue("Must contain hvcC box", ascii.contains("hvcC"))
        assertTrue("Must contain HDR gainmap auxC URN", ascii.contains(HeifIsobmffWriter.GAINMAP_AUX_URN))
        assertTrue("Must contain ISO 21496-1 hdrgm XMP", ascii.contains("hdrgm:GainMapMax=\"2.0000\""))
        val tiffMagic = byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0x00, 0x2A)
        assertTrue("Must contain TIFF Big-Endian EXIF header", indexOfBytes(bytes, tiffMagic) >= 0)
    }

    @Test
    fun appleWarmNeutralColorMatrix_preservesNeutralGrayAndMatchesSpec() {
        val m = AppleHdrPhotoPipeline.APPLE_WARM_NEUTRAL_COLOR_MATRIX_4X5
        assertEquals(20, m.size)
        // Verify exact row coefficients and unit row sums so neutral grays stay neutral
        val rSum = m[0] + m[1] + m[2]
        val gSum = m[5] + m[6] + m[7]
        val bSum = m[10] + m[11] + m[12]
        assertEquals(1.06f, m[0], 1e-4f)
        assertEquals(-0.04f, m[1], 1e-4f)
        assertEquals(-0.02f, m[2], 1e-4f)
        assertEquals(1.03f, m[6], 1e-4f)
        assertEquals(1.06f, m[12], 1e-4f)
        assertEquals(1.0f, rSum, 1e-4f)
        assertEquals(1.0f, gSum, 1e-4f)
        assertEquals(1.0f, bSum, 1e-4f)
    }

    @Test
    fun appleFilmicSCurveLut_anchorsBlackFloorAndRollsOffHighlightsMonotonically() {
        val lut = AppleHdrPhotoPipeline.buildFilmicSCurveLut()
        assertEquals(256, lut.size)
        // Proper black-point clamp anchors true black at 0 and keeps shaded walls deep (no milky haze)
        assertEquals("Black floor must stay anchored at 0", 0, lut[0])
        assertTrue("Dark wall shadow (${lut[30]}) must stay deep (< 30), not lifted hazy grey", lut[30] < 30)
        // Midtone ACES contrast remains lively above neutral 128
        assertTrue("Midtone contrast (${lut[128]}) should exceed 128", lut[128] > 128)
        // Smooth highlight roll-off capped at 0.982 (~251/255)
        assertTrue("Highlight roll-off (${lut[255]}) should cap <= 251", lut[255] <= 251)
        assertTrue("Highlight roll-off (${lut[255]}) should remain bright >= 245", lut[255] >= 245)
        for (i in 1..255) {
            assertTrue("Filmic LUT must be non-decreasing at $i", lut[i] >= lut[i - 1])
        }
    }

    @Test
    fun mertensThreeFrameBracket_recoversBrightWindowAndIndoorShadowSimultaneously() {
        val w = 64
        val h = 64
        val uvW = w / 2
        val uvH = h / 2

        // Simulate high-contrast indoor room (left half shaded wall) + sunlit exterior window (right half clipped in 0EV & +1.5EV)
        fun makeBracketFrame(evStop: Float): HdrMultiFrameProcessor.Planar10BitFrame {
            val y = ShortArray(w * h)
            val u = ShortArray(uvW * uvH) { 512 }
            val v = ShortArray(uvW * uvH) { 512 }
            for (row in 0 until h) {
                for (col in 0 until w) {
                    val idx = row * w + col
                    val sample = if (col < w / 2) {
                        // Shaded indoor wall with subtle texture
                        val tex = if ((row and 3) < 2) 15 else -15
                        when {
                            evStop < -1.0f -> (50 + tex / 2)
                            evStop > 0.5f -> (310 + tex)
                            else -> (140 + tex)
                        }
                    } else {
                        // Sunlit exterior window foliage: blown out to 1023 in 0 EV & +1.5 EV, richly detailed in -2.0 EV!
                        val foliage = if (((row + col) and 3) < 2) 60 else -60
                        when {
                            evStop < -1.0f -> (640 + foliage)
                            else -> 1023
                        }
                    }
                    y[idx] = sample.coerceIn(0, 1023).toShort()
                }
            }
            // Add natural green foliage chroma in the -2.0 EV window region
            if (evStop < -1.0f) {
                for (row in 0 until uvH) {
                    for (col in (uvW / 2) until uvW) {
                        u[row * uvW + col] = 440
                        v[row * uvW + col] = 450
                    }
                }
            }
            return HdrMultiFrameProcessor.Planar10BitFrame(
                width = w,
                height = h,
                y10 = y,
                u10 = u,
                v10 = v,
                evStop = evStop,
                isHlg10Bt2020 = false
            )
        }

        val metadata = HdrMultiFrameProcessor.CaptureExifMetadata(
            exposureTimeNs = 16_000_000L,
            iso = 250,
            focalLengthMm = 5.4f,
            aperture = 1.8f,
            isAutoWhiteBalance = true,
            orientationDegrees = 90
        )

        val fused = HdrMultiFrameProcessor.fuseMertensExposureBracket(
            frames = listOf(makeBracketFrame(-2.0f), makeBracketFrame(0.0f), makeBracketFrame(1.5f)),
            metadata = metadata
        )

        assertEquals(3, fused.frameCountFused)
        // Bright exterior window (right half) must NOT clip to pure white (1023) — recovered from -2.0 EV frame!
        val windowSample = fused.y10[(h / 2) * w + (w * 3 / 4)].toInt()
        assertTrue("Exterior window ($windowSample) must recover below pure white 970", windowSample < 970)
        assertTrue("Exterior window ($windowSample) must remain bright above 450", windowSample > 450)
        // Shaded indoor wall (left half) retains shadow visibility without crushing to 0
        val shadowSample = fused.y10[(h / 2) * w + (w / 4)].toInt()
        assertTrue("Shaded indoor wall ($shadowSample) should preserve crisp shadow detail in 120..420", shadowSample in 120..420)
        // Gainmap preserves authentic HDR headroom for bright exterior window
        assertTrue("Mertens Gainmap headroom >= 1.0 stop", fused.gainmapMaxLog2 >= 1.0f)
    }

    @Test
    fun highlightClippingBias_appliesNegativeEvForBrightWindowsAndZeroForCleanScenes() {
        // Clean interior/evenly lit scene (< 0.8% clipped) -> neutral 0.0 EV
        assertEquals(0.0f, Camera2Manager.computeHighlightBiasEvStops(0.002f, 0.0f), 1e-4f)
        // Moderate window clipping (2%..6%) -> -0.7 EV negative bias
        assertEquals(-0.7f, Camera2Manager.computeHighlightBiasEvStops(0.035f, 0.0f), 1e-4f)
        // Heavy bright window clipping (>= 6%) -> -1.3 EV negative bias
        assertEquals(-1.3f, Camera2Manager.computeHighlightBiasEvStops(0.08f, -0.7f), 1e-4f)
        // Hysteresis band (0.8%..2%) holds current bias to avoid AE hunting
        assertEquals(-0.7f, Camera2Manager.computeHighlightBiasEvStops(0.012f, -0.7f), 1e-4f)
        // Drops cleanly back to 0.0 EV when highlights clear (< 0.8%)
        assertEquals(0.0f, Camera2Manager.computeHighlightBiasEvStops(0.004f, -0.7f), 1e-4f)
    }

    @Test
    fun appleGainmapHeadroom_computesLog2RatioSuppressesShadowsAndBlursSmoothly() {
        val w = 32
        val h = 32
        val sdr = FloatArray(w * h)
        val hdr = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val idx = y * w + x
                if (x < w / 2) {
                    // Dark shadow region: low SDR & low HDR -> gainmap stays suppressed near 0
                    sdr[idx] = 0.05f
                    hdr[idx] = 0.05f
                } else {
                    // Bright highlight region: 4x HDR headroom (2 stops above SDR)
                    sdr[idx] = 0.80f
                    hdr[idx] = 3.20f
                }
            }
        }
        val alpha = AppleHdrPhotoPipeline.computeGainmapAlphaBytes(hdr, sdr, w, h)
        assertEquals(w * h, alpha.size)

        val shadowVal = alpha[(h / 2) * w + 4].toInt() and 0xFF
        val highlightVal = alpha[(h / 2) * w + (w - 4)].toInt() and 0xFF
        val boundaryVal = alpha[(h / 2) * w + (w / 2)].toInt() and 0xFF

        assertEquals("Dark shadow gainmap must stay 0", 0, shadowVal)
        assertTrue("Highlight gainmap ($highlightVal) must strongly exceed shadow ($shadowVal)", highlightVal > 160)
        assertTrue(
            "3x3 box blur should create smooth boundary transition ($boundaryVal between 0 and $highlightVal)",
            boundaryVal in 1 until highlightVal
        )
    }

    @Test
    fun appleFilmicSCurveAndFineUsm_sharpensStepEdgeWithoutModifyingFlatInteriors() {
        val w = 32
        val h = 32
        val pixels = IntArray(w * h) { idx ->
            val col = idx % w
            val v = if (col < w / 2) 70 else 185
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }

        val lut = AppleHdrPhotoPipeline.buildFilmicSCurveLut()
        val expectedDarkFlat = lut[70]
        val expectedBrightFlat = lut[185]

        AppleHdrPhotoPipeline.applyFilmicSCurveAndFineUsmInPlace(pixels, w, h)

        val darkFlat = (pixels[16 * w + 3] ushr 16) and 0xFF
        val brightFlat = (pixels[16 * w + 28] ushr 16) and 0xFF
        val edgeLeft = (pixels[16 * w + 15] ushr 16) and 0xFF
        val edgeRight = (pixels[16 * w + 16] ushr 16) and 0xFF

        assertEquals("Flat dark interior follows exact Filmic LUT", expectedDarkFlat, darkFlat)
        assertEquals("Flat bright interior follows exact Filmic LUT", expectedBrightFlat, brightFlat)
        assertTrue(
            "Fine-radius USM must boost edge contrast (${edgeRight - edgeLeft} > ${expectedBrightFlat - expectedDarkFlat})",
            (edgeRight - edgeLeft) > (expectedBrightFlat - expectedDarkFlat)
        )
    }

    @Test
    fun proVideoHevcLevelSelection_picksLevel6ForOpenGateAndLevel52For4k60() {
        // Open-Gate 4096x3072 = 12,582,912 pixels > Level 5.1/5.2 max (8,912,896) -> MUST pick Level 6.0!
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel6,
            ProVideoRecorder.selectRequiredHevcLevel(4096L * 3072L, 30)
        )
        // 4K UHD 3840x2160 @ 60fps -> Level 5.2
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel52,
            ProVideoRecorder.selectRequiredHevcLevel(3840L * 2160L, 60)
        )
        // 4K UHD 3840x2160 @ 30fps -> Level 5.1
        assertEquals(
            MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51,
            ProVideoRecorder.selectRequiredHevcLevel(3840L * 2160L, 30)
        )
    }

    @Test
    fun appleSceneMatchedHdrLuma_keepsMidtonesNaturalAndExpandsRawHighlights() {
        // 64 pixels: 48 midtone skin/gray pixels (RAW=0.15, SDR=0.24) + 16 bright sunlit highlights (RAW=0.95, SDR=0.88)
        val raw = FloatArray(64) { if (it < 48) 0.15f else 0.95f }
        val sdr = FloatArray(64) { if (it < 48) 0.24f else 0.88f }
        val matched = AppleHdrPhotoPipeline.computeSceneMatchedHdrLuma(raw, sdr)

        // Midtones align cleanly to SDR (~0.24) so faces never glow unnaturally
        assertEquals(0.24f, matched[10], 0.03f)
        // True 12-bit RAW highlight expands strongly above SDR (2+ stops of HDR headroom)
        assertTrue("RAW highlight (${matched[56]}) must strongly exceed SDR 0.88", matched[56] > 3.0f)
        assertTrue("RAW highlight (${matched[56]}) stays clamped <= ratioMax 6.0", matched[56] <= 6.0f)
    }

    @Test
    fun appleExifApp1Splice_preservesMpfRelativeOffsetAndSecondaryGainmapBytes() {
        // Construct a synthetic Ultra HDR MPF JPEG:
        // [SOI FF D8] [APP2 MPF\0 + body] [Primary EOI FF D9] [Secondary Gainmap SOI FF D8 ... FF D9]
        val mpfMarker = byteArrayOf(
            0xFF.toByte(), 0xE2.toByte(), 0x00, 0x10,
            'M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0x00,
            0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08, 0x00, 0x00
        )
        val primaryScanAndEoi = byteArrayOf(0x11, 0x22, 0x33, 0xFF.toByte(), 0xD9.toByte())
        val secondaryGainmap = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xAA.toByte(), 0xBB.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val original = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + mpfMarker + primaryScanAndEoi + secondaryGainmap

        val origMpfIdx = indexOfBytes(original, byteArrayOf('M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0x00))
        val origSecondaryIdx = indexOfBytes(original, secondaryGainmap)
        val origRelativeOffset = origSecondaryIdx - origMpfIdx

        val snapshot = AppleHdrPhotoPipeline.PhotoExifSnapshot(
            exposureTimeNs = 10_000_000L,
            iso = 100,
            focalLengthMm = 5.4f,
            aperture = 1.8f,
            isAutoWhiteBalance = true,
            jpegOrientationDegrees = 90,
            isFrontFacing = false,
            timestampMs = 1_700_000_000_000L
        )
        val spliced = AppleHdrPhotoPipeline.injectExifApp1PreservingGainmap(original, snapshot)

        // 1. Starts with SOI FF D8 followed immediately by APP1 FF E1 + "Exif\0\0" + Big-Endian TIFF "MM\0*"
        assertEquals(0xFF.toByte(), spliced[0])
        assertEquals(0xD8.toByte(), spliced[1])
        assertEquals(0xFF.toByte(), spliced[2])
        assertEquals(0xE1.toByte(), spliced[3])
        assertTrue(
            "Spliced JPEG must contain Big-Endian EXIF TIFF header",
            indexOfBytes(spliced, byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0, 0, 'M'.code.toByte(), 'M'.code.toByte(), 0, 42)) == 6
        )

        // 2. Relative distance from MPF\0 to Secondary Gainmap JPEG is 100% bit-exact unchanged!
        val newMpfIdx = indexOfBytes(spliced, byteArrayOf('M'.code.toByte(), 'P'.code.toByte(), 'F'.code.toByte(), 0x00))
        val newSecondaryIdx = indexOfBytes(spliced, secondaryGainmap)
        assertTrue("MPF marker preserved", newMpfIdx > 10)
        assertTrue("Secondary Gainmap JPEG preserved", newSecondaryIdx > newMpfIdx)
        assertEquals("MPF relative offset to Gainmap must be bit-exact", origRelativeOffset, newSecondaryIdx - newMpfIdx)
    }

    @Test
    fun argbToPlanar10BitYuv_mapsBlackGrayWhiteAndRedAccuratelyForHeicMain10() {
        // 4x2 image: col 0..1 top=black, bottom=neutral gray(128); col 2..3 top=white, bottom=pure red
        val w = 4
        val h = 2
        val black = (0xFF shl 24)
        val gray = (0xFF shl 24) or (128 shl 16) or (128 shl 8) or 128
        val white = (0xFF shl 24) or (255 shl 16) or (255 shl 8) or 255
        val red = (0xFF shl 24) or (255 shl 16)

        val pixels = intArrayOf(
            black, black, white, white,
            black, black, white, white
        )
        val (y10, u10, v10) = AppleHdrPhotoPipeline.argbToPlanar10BitYuv(pixels, w, h)
        assertEquals(w * h, y10.size)
        assertEquals((w / 2) * (h / 2), u10.size)
        assertEquals(0, y10[0].toInt())
        assertEquals(1023, y10[2].toInt())
        assertEquals(512, u10[0].toInt())
        assertEquals(512, v10[0].toInt())
        assertEquals(512, u10[1].toInt())
        assertEquals(512, v10[1].toInt())

        val colorPixels = intArrayOf(
            gray, gray, red, red,
            gray, gray, red, red
        )
        val (cy, cu, cv) = AppleHdrPhotoPipeline.argbToPlanar10BitYuv(colorPixels, w, h)
        assertEquals("Neutral gray U must be exact 512", 512, cu[0].toInt())
        assertEquals("Neutral gray V must be exact 512", 512, cv[0].toInt())
        assertTrue("Neutral gray Y (${cy[0]}) near mid-scale 514", cy[0].toInt() in 510..518)
        assertTrue("Saturated red V (${cv[1]}) must exceed 900", cv[1].toInt() > 900)
        assertTrue("Saturated red U (${cu[1]}) must drop below 420", cu[1].toInt() < 420)
    }

    @Test
    fun grainMapAnalysis_distinguishesCleanAndNoisyFramesAndScalesSharpnessAndCoring() {
        val w = 64
        val h = 64
        val cleanY = ShortArray(w * h) { 500.toShort() }
        val cleanU = ShortArray((w / 2) * (h / 2)) { 512.toShort() }
        val cleanV = ShortArray((w / 2) * (h / 2)) { 512.toShort() }

        // Inject synthetic isotropic sensor grain (±16 in 10-bit) into flat background
        val noisyY = ShortArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            val grain = if (((x + y) and 1) == 0) 16 else -16
            (500 + grain).toShort()
        }

        val cleanMap = ColorGradeEngine.analyzePlanar10BitGrainMap(cleanY, cleanU, cleanV, w, h)
        val noisyMap = ColorGradeEngine.analyzePlanar10BitGrainMap(noisyY, cleanU, cleanV, w, h)

        assertTrue(
            "Noisy frame globalGrain (${noisyMap.globalGrain}) must significantly exceed clean (${cleanMap.globalGrain})",
            noisyMap.globalGrain > cleanMap.globalGrain + 0.35f
        )

        val cleanRecipe = ColorGradeEngine.resolveLinearGradeRecipe(
            grainMap = cleanMap,
            iso = 100
        )
        val noisyRecipe = ColorGradeEngine.resolveLinearGradeRecipe(
            grainMap = noisyMap,
            iso = 1600
        )

        assertTrue(
            "Clean scene fineSharpness (${cleanRecipe.fineSharpness}) must exceed noisy (${noisyRecipe.fineSharpness})",
            cleanRecipe.fineSharpness > noisyRecipe.fineSharpness + 0.12f
        )
        assertTrue(
            "Noisy scene baseNoiseCore10Bit (${noisyRecipe.baseNoiseCore10Bit}) must exceed clean (${cleanRecipe.baseNoiseCore10Bit})",
            noisyRecipe.baseNoiseCore10Bit > cleanRecipe.baseNoiseCore10Bit
        )
        assertTrue(
            "Noisy scene chromaDenoiseRange10Bit (${noisyRecipe.chromaDenoiseRange10Bit}) must exceed clean (${cleanRecipe.chromaDenoiseRange10Bit})",
            noisyRecipe.chromaDenoiseRange10Bit > cleanRecipe.chromaDenoiseRange10Bit
        )
    }

    @Test
    fun perPixelLinearColorGrading_locksNeutralGraysRollsOffHighlightsAndShapesChroma() {
        val dummyMap = ColorGradeEngine.GrainMapAnalysis(
            gridW = ColorGradeEngine.GRID_W,
            gridH = ColorGradeEngine.GRID_H,
            localGrain = FloatArray(ColorGradeEngine.GRID_W * ColorGradeEngine.GRID_H) { 0.08f },
            localMeanLuma = FloatArray(ColorGradeEngine.GRID_W * ColorGradeEngine.GRID_H) { 0.45f },
            globalGrain = 0.08f,
            shadowGrain = 0.10f,
            midtoneMean = 0.45f,
            darkFraction = 0.15f,
            highlightFraction = 0.08f,
            dynamicRangeSpread = 0.58f,
            chromaMean = 0.18f,
            warmthIndex = 0.0f,
            textureDensity = 0.20f
        )
        val recipe = ColorGradeEngine.resolveLinearGradeRecipe(dummyMap, iso = 100)
        val out = FloatArray(3)

        // 1. Neutral mid-gray in linear light stays 100% cast-free (R == G == B)
        ColorGradeEngine.gradePixelLinearRgb(0.22f, 0.22f, 0.22f, 0.08f, 0.47f, recipe, out)
        assertEquals("Neutral gray R == G", out[0], out[1], 1e-4f)
        assertEquals("Neutral gray G == B", out[1], out[2], 1e-4f)

        // 2. Clean foliage green stays richly separated without neon clipping
        ColorGradeEngine.gradePixelLinearRgb(0.08f, 0.34f, 0.10f, 0.06f, 0.50f, recipe, out)
        assertTrue("Foliage green dominates red and blue (${out.joinToString()})", out[1] > out[0] * 3.0f && out[1] > out[2] * 2.5f)

        // 3. Super-bright highlight above 0.82 rolls off smoothly inside [0.82 .. LINEAR_LUT_MAX_RADIANCE]
        ColorGradeEngine.gradePixelLinearRgb(1.35f, 1.15f, 0.95f, 0.05f, 0.70f, recipe, out)
        assertTrue("Bright highlight compressed smoothly <= 1.45 (${out[0]})", out[0] in 0.85f..1.45f)
        assertTrue("Hue order R > G > B preserved through highlight shoulder", out[0] > out[1] && out[1] > out[2])

        // 4. Deep dark shadow suppresses chroma noise cleanly
        val darkOut = FloatArray(3)
        ColorGradeEngine.gradePixelLinearRgb(0.008f, 0.004f, 0.004f, 0.70f, 0.10f, recipe, darkOut)
        val inRatio = 0.008f / 0.004f
        val outRatio = darkOut[0] / darkOut[1].coerceAtLeast(1e-6f)
        assertTrue("Deep noisy shadow chroma ratio ($outRatio) suppressed below input ($inRatio)", outRatio < inRatio)
    }

    @Test
    fun linearToSCurveDisplayLut_isMonotonicWithExponentialPureBlackFloor() {
        val dummyMap = ColorGradeEngine.GrainMapAnalysis(
            gridW = ColorGradeEngine.GRID_W,
            gridH = ColorGradeEngine.GRID_H,
            localGrain = FloatArray(ColorGradeEngine.GRID_W * ColorGradeEngine.GRID_H) { 0.12f },
            localMeanLuma = FloatArray(ColorGradeEngine.GRID_W * ColorGradeEngine.GRID_H) { 0.45f },
            globalGrain = 0.12f,
            shadowGrain = 0.15f,
            midtoneMean = 0.45f,
            darkFraction = 0.20f,
            highlightFraction = 0.08f,
            dynamicRangeSpread = 0.55f,
            chromaMean = 0.15f,
            warmthIndex = 0.0f,
            textureDensity = 0.15f
        )
        val recipe = ColorGradeEngine.resolveLinearGradeRecipe(dummyMap, iso = 100)
        val lut10 = ColorGradeEngine.buildLinearToSCurveLut10Bit(recipe)
        val lut8 = ColorGradeEngine.buildLinearToSCurveLut8Bit(recipe)

        assertEquals(ColorGradeEngine.LINEAR_LUT_SIZE, lut10.size)
        assertEquals(ColorGradeEngine.LINEAR_LUT_SIZE, lut8.size)
        assertEquals(0, lut10[0].toInt())
        assertEquals(1023, lut10[lut10.lastIndex].toInt())
        assertEquals(0, lut8[0])

        for (i in 1 until lut10.size) {
            assertTrue("10-bit linear S-curve LUT monotonic at $i", lut10[i] >= lut10[i - 1])
            assertTrue("8-bit linear S-curve LUT monotonic at $i", lut8[i] >= lut8[i - 1])
        }

        // Deep near-black linear radiance (0.002 -> index ~5) plunges to exact pure black (<= 2 in 10-bit)
        assertTrue("Deep linear shadow plunges to pure black (${lut10[5]})", lut10[5].toInt() <= 2)
        // 18% middle gray linear radiance (0.18 -> index ~491) maps cleanly to lively midtones (~440..620)
        val midIdx = (0.18f / ColorGradeEngine.LINEAR_LUT_MAX_RADIANCE * (ColorGradeEngine.LINEAR_LUT_SIZE - 1)).toInt()
        assertTrue("18% linear mid-gray maps cleanly to midtone (${lut10[midIdx]})", lut10[midIdx].toInt() in 430..640)
    }

    @Test
    fun exponentialPureBlackCurve_plungesDarkShadowsExponentiallyToZeroWhilePreservingMidtones() {
        val lut10 = ColorGradeEngine.buildDefaultExponentialBlackLut10Bit()
        val lut8 = ColorGradeEngine.buildDefaultExponentialBlackLut8Bit()

        assertEquals("10-bit black anchor must be exact 0", 0, lut10[0].toInt())
        assertEquals("10-bit white anchor must be exact 1023", 1023, lut10[1023].toInt())
        assertEquals("8-bit black anchor must be exact 0", 0, lut8[0])

        // Strict monotonicity
        for (i in 1..1023) {
            assertTrue("10-bit LUT monotonic at $i", lut10[i] >= lut10[i - 1])
        }
        for (i in 1..255) {
            assertTrue("8-bit LUT monotonic at $i", lut8[i] >= lut8[i - 1])
        }

        // Exponential pure-black compression in deep shadows (no milky lifted grey!)
        assertTrue("Very dark 10-bit shadow lut[24] (${lut10[24]}) must plunge near pure black (<= 4)", lut10[24].toInt() <= 4)
        assertTrue("Dark 10-bit shadow lut[60] (${lut10[60]}) must be deeply compressed (< 22)", lut10[60].toInt() < 22)
        assertTrue("Very dark 8-bit shadow lut[6] (${lut8[6]}) must plunge to pure black (<= 1)", lut8[6] <= 1)

        // Midtones remain crisp and well-exposed
        assertTrue("10-bit midtone lut[512] (${lut10[512]}) preserved", lut10[512].toInt() in 460..590)
        assertTrue("8-bit midtone lut[128] (${lut8[128]}) preserved", lut8[128] in 115..148)
    }

    @Test
    fun alignedMertensThreeFrameBracket_preservesSharpEdgeAcrossShiftedBracketFrames() {
        val w = 64
        val h = 64
        val uvLen = (w / 2) * (h / 2)

        fun buildShiftedScene(shiftX: Int, shiftY: Int, scale: Float): Triple<ShortArray, ShortArray, ShortArray> {
            val y = ShortArray(w * h)
            for (py in 0 until h) {
                for (px in 0 until w) {
                    val sx = (px - shiftX).coerceIn(0, w - 1)
                    val sy = (py - shiftY).coerceIn(0, h - 1)
                    // Sharp vertical step edge at x=32 with horizontal texture bar so 2D alignment locks accurately
                    val base = when {
                        sx >= 32 && sy in 12..52 -> 760f
                        sx >= 32 -> 640f
                        sy in 12..52 -> 280f
                        else -> 220f
                    }
                    y[py * w + px] = (base * scale).toInt().coerceIn(0, 1023).toShort()
                }
            }
            val u = ShortArray(uvLen) { 512.toShort() }
            val v = ShortArray(uvLen) { 512.toShort() }
            return Triple(y, u, v)
        }

        // Simulate handheld shake: -2 EV shifted by (+2, -1), +1.5 EV shifted by (-2, +1)
        val darkFrame = buildShiftedScene(shiftX = 2, shiftY = -1, scale = 0.28f)
        val baseFrame = buildShiftedScene(shiftX = 0, shiftY = 0, scale = 1.0f)
        val brightFrame = buildShiftedScene(shiftX = -2, shiftY = 1, scale = 2.4f)

        val fused = HdrMultiFrameProcessor.fuseRaw10BitArraysForTest(
            width = w,
            height = h,
            frames = listOf(darkFrame, baseFrame, brightFrame),
            evStops = listOf(-2.0f, 0.0f, 1.5f),
            iso = 100
        )

        val row = 32 * w
        val leftSide = fused.y10[row + 30].toInt() and 0x3FF
        val rightSide = fused.y10[row + 33].toInt() and 0x3FF
        val edgeStep = rightSide - leftSide
        assertTrue(
            "Sub-pixel aligned 3-frame Mertens bracket must keep crisp edge step ($edgeStep > 360, left=$leftSide, right=$rightSide)",
            edgeStep > 360
        )
    }

    @Test
    fun tiledHeicGridPlan_computesExact512GridFor12MpAndEdgePaddedSizes() {
        val plan12Mp = Heic10BitEncoder.buildTiledHeicGridPlan(4096, 3072, 512)
        assertEquals(512, plan12Mp.tileSize)
        assertEquals(8, plan12Mp.cols)
        assertEquals(6, plan12Mp.rows)
        assertEquals(48, plan12Mp.totalTiles)

        val planNonMultiple = Heic10BitEncoder.buildTiledHeicGridPlan(4000, 3000, 512)
        assertEquals(8, planNonMultiple.cols)
        assertEquals(6, planNonMultiple.rows)
        assertEquals(48, planNonMultiple.totalTiles)
    }

    @Test
    fun clampInputBufferSize_neverExceedsCodecBufferCapacity() {
        assertEquals(37_748_736, Heic10BitEncoder.clampInputBufferSize(40_000_000, 37_748_736))
        assertEquals(18_874_368, Heic10BitEncoder.clampInputBufferSize(18_874_368, 20_000_000))
        assertEquals(0, Heic10BitEncoder.clampInputBufferSize(0, 20_000_000))
        assertEquals(1024, Heic10BitEncoder.clampInputBufferSize(1024, 0))
    }

    @Test
    fun perPixelLinearGrading10Bit_deliversPureBlacksNeutralWhitesCrispEdgesAndNaturalChroma() {
        val w = 64
        val h = 64
        val uvW = w / 2
        val uvH = h / 2
        val y = ShortArray(w * h)
        val u = ShortArray(uvW * uvH)
        val v = ShortArray(uvW * uvH)

        // Compose a single multi-zone frame:
        //  - Top-left quadrant: deep dark shadow (Y=36) -> should plunge exponentially to pure black
        //  - Top-right quadrant: neutral gray wall (Y=540, U=512, V=512) -> must stay achromatic neutral
        //  - Bottom-left quadrant: cool sunlit foliage/sky (Y=520, U=620, V=440) -> clean linear chroma
        //  - Bottom-right quadrant: sharp vertical edge (Y=320 vs Y=760) -> must stay ultra-crisp
        for (py in 0 until h) {
            for (px in 0 until w) {
                y[py * w + px] = when {
                    py < 32 && px < 32 -> 36.toShort()
                    py < 32 && px >= 32 -> 540.toShort()
                    py >= 32 && px < 32 -> 520.toShort()
                    else -> if (px < 48) 320.toShort() else 760.toShort()
                }
            }
        }
        for (cy in 0 until uvH) {
            for (cx in 0 until uvW) {
                val idx = cy * uvW + cx
                if (cy >= 16 && cx < 16) {
                    u[idx] = 620.toShort()
                    v[idx] = 440.toShort()
                } else {
                    u[idx] = 512.toShort()
                    v[idx] = 512.toShort()
                }
            }
        }

        val fused = HdrMultiFrameProcessor.fuseRaw10BitArraysForTest(
            width = w,
            height = h,
            frames = listOf(Triple(y, u, v)),
            evStops = listOf(0.0f),
            iso = 100
        )

        assertEquals("LINEAR S-CURVE", fused.appliedGradeLabel)

        val darkY = fused.y10[16 * w + 16].toInt() and 0x3FF
        assertTrue("Per-pixel Linear S-Curve must plunge deep shadow ($darkY) exponentially near pure black (<= 12)", darkY <= 12)

        val neutralU = fused.u10[8 * uvW + 24].toInt() and 0x3FF
        val neutralV = fused.v10[8 * uvW + 24].toInt() and 0x3FF
        assertTrue(
            "Per-pixel Linear S-Curve must lock neutral gray wall to achromatic U/V=512 (got U=$neutralU, V=$neutralV)",
            kotlin.math.abs(neutralU - 512) <= 2 && kotlin.math.abs(neutralV - 512) <= 2
        )

        val vividU = fused.u10[24 * uvW + 8].toInt() and 0x3FF
        assertTrue("Per-pixel Linear S-Curve must preserve rich clean cool chroma U ($vividU > 600)", vividU > 600)

        val edgeLeft = fused.y10[48 * w + 46].toInt() and 0x3FF
        val edgeRight = fused.y10[48 * w + 49].toInt() and 0x3FF
        assertTrue(
            "Per-pixel Linear S-Curve must preserve crisp optical edge contrast (${edgeRight - edgeLeft} > 380)",
            (edgeRight - edgeLeft) > 380
        )
    }

    @Test
    fun perPixelLinearGradingArgb_locksNeutralGraysDeepensShadowsAndBoostsCleanFoliage() {
        val w = 64
        val h = 64
        val pixels = IntArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            when {
                y < 32 && x < 32 -> (0xFF shl 24) or (8 shl 16) or (8 shl 8) or 8           // deep shadow
                y < 32 && x >= 32 -> (0xFF shl 24) or (140 shl 16) or (140 shl 8) or 140   // neutral gray
                y >= 32 && x < 32 -> (0xFF shl 24) or (60 shl 16) or (165 shl 8) or 75     // foliage green
                else -> (0xFF shl 24) or (205 shl 16) or (155 shl 8) or 95                 // warm golden wood
            }
        }

        val grainMap = ColorGradeEngine.analyzeArgbGrainMap(pixels, w, h)
        val recipe = ColorGradeEngine.resolveLinearGradeRecipe(
            grainMap = grainMap,
            iso = 100
        )
        assertEquals("LINEAR S-CURVE", recipe.summaryTag)

        AppleHdrPhotoPipeline.applyAdaptiveGradeAndDualScaleSharpeningInPlace(pixels, w, h, recipe)

        // 1. Deep shadow plunged to pure black
        val darkP = pixels[16 * w + 16]
        val darkR = (darkP ushr 16) and 0xFF
        assertTrue("ARGB linear S-curve deep shadow ($darkR) must plunge to pure black (<= 2)", darkR <= 2)

        // 2. Neutral gray stays neutral (|R-G| <= 2 and |G-B| <= 2)
        val neutP = pixels[16 * w + 48]
        val nr = (neutP ushr 16) and 0xFF
        val ng = (neutP ushr 8) and 0xFF
        val nb = neutP and 0xFF
        assertTrue(
            "ARGB linear S-curve neutral gray must stay neutral (R=$nr, G=$ng, B=$nb)",
            kotlin.math.abs(nr - ng) <= 2 && kotlin.math.abs(ng - nb) <= 2
        )

        // 3. Sunlit foliage green retains rich green dominance
        val leafP = pixels[48 * w + 16]
        val lr = (leafP ushr 16) and 0xFF
        val lg = (leafP ushr 8) and 0xFF
        val lb = leafP and 0xFF
        assertTrue(
            "ARGB linear S-curve foliage green must remain crisp and vivid (R=$lr, G=$lg, B=$lb)",
            lg > lr + 95 && lg > lb + 80
        )

        // 4. Warm golden wood retains warm R > G > B richness
        val warmP = pixels[48 * w + 48]
        val wr = (warmP ushr 16) and 0xFF
        val wg = (warmP ushr 8) and 0xFF
        val wb = warmP and 0xFF
        assertTrue(
            "ARGB linear S-curve warm wood must preserve golden R > G > B warmth (R=$wr, G=$wg, B=$wb)",
            wr > wg + 35 && wg > wb + 45
        )
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..(haystack.size - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }
}
