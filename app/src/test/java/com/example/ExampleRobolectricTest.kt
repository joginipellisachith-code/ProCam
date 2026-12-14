package com.example

import android.content.Context
import android.hardware.camera2.params.TonemapCurve
import androidx.test.core.app.ApplicationProvider
import com.example.camera.ColorAndTonemapUtils
import com.example.camera.ProVideoRecorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `app name matches Optix Raw`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Optix Raw", appName)
    }

    @Test
    fun `flat log tonemap curve lifts shadows and remains monotonic`() {
        val curve = ColorAndTonemapUtils.buildFlatLogTonemapCurve(64)
        val count = curve.getPointCount(TonemapCurve.CHANNEL_RED)
        assertEquals(64, count)

        val first = curve.getPoint(TonemapCurve.CHANNEL_RED, 0)
        val last = curve.getPoint(TonemapCurve.CHANNEL_RED, count - 1)
        assertTrue("Shadows should be lifted above 0.05", first.y >= 0.05f)
        assertTrue("Highlights should roll off below 1.0", last.y <= 0.98f)

        var prevY = -1f
        for (i in 0 until count) {
            val pt = curve.getPoint(TonemapCurve.CHANNEL_RED, i)
            assertTrue("Curve must be monotonic non-decreasing at $i", pt.y >= prevY)
            prevY = pt.y
        }
    }

    @Test
    fun `kelvin white balance produces valid rggb gains across range`() {
        val tungsten = ColorAndTonemapUtils.kelvinToRggbChannelVector(2800)
        val shade = ColorAndTonemapUtils.kelvinToRggbChannelVector(8000)

        assertTrue("Tungsten should boost blue gain over red", tungsten.blue > tungsten.red)
        assertTrue("Shade should boost red gain over blue", shade.red > shade.blue)
        assertEquals(1.0f, tungsten.greenEven, 0.001f)
        assertEquals(1.0f, shade.greenOdd, 0.001f)
    }

    @Test
    fun `logarithmic shutter slider round-trips cleanly`() {
        val minNs = 100_000L
        val maxNs = 500_000_000L
        val target = 8_333_333L // 1/120s
        val slider = ColorAndTonemapUtils.exposureNsToSlider(target, minNs, maxNs)
        val restored = ColorAndTonemapUtils.sliderToExposureNs(slider, minNs, maxNs)
        assertTrue(kotlin.math.abs(restored - target) < 250_000L)
        assertEquals("1/120s", ColorAndTonemapUtils.formatShutterSpeed(target))
    }

    @Test
    fun `logarithmic iso slider spreads low iso range smoothly`() {
        val minIso = 50
        val maxIso = 6400
        val iso400Pos = ColorAndTonemapUtils.isoToSlider(400, minIso, maxIso)
        // Logarithmic midpoint between 50 and 6400 is ~565, so ISO 400 sits comfortably around ~43%
        assertTrue("ISO 400 should be near middle of slider, got $iso400Pos", iso400Pos in 0.35f..0.52f)
        val restored = ColorAndTonemapUtils.sliderToIso(iso400Pos, minIso, maxIso)
        assertEquals(400, restored)
    }

    @Test
    fun `wav header builds valid 48kHz 16-bit stereo linear PCM RIFF header`() {
        val oneSecondPcmBytes = 192_000L // 48000 Hz * 2 ch * 2 bytes
        val header = ProVideoRecorder.buildWavHeader(oneSecondPcmBytes)
        assertEquals(44, header.size)

        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(header, 0, 4))
        assertEquals(192_036, buf.getInt(4))
        assertEquals("WAVE", String(header, 8, 4))
        assertEquals("fmt ", String(header, 12, 4))
        assertEquals(16, buf.getInt(16))
        assertEquals(1.toShort(), buf.getShort(20)) // Linear PCM
        assertEquals(2.toShort(), buf.getShort(22)) // Stereo
        assertEquals(48_000, buf.getInt(24)) // 48 kHz
        assertEquals(192_000, buf.getInt(28)) // ByteRate = 1536 kbps
        assertEquals(4.toShort(), buf.getShort(32)) // BlockAlign
        assertEquals(16.toShort(), buf.getShort(34)) // 16-bit
        assertEquals("data", String(header, 36, 4))
        assertEquals(192_000, buf.getInt(40))
    }
}
