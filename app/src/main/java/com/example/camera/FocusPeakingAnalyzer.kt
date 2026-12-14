package com.example.camera

import android.graphics.Bitmap
import android.media.Image
import kotlin.math.abs

/**
 * Real-time Sobel edge-magnitude Focus Peaking analyzer operating directly on the
 * YUV_420_888 luma (Y) plane of Camera2 preview analysis frames.
 */
class FocusPeakingAnalyzer {

    private var cachedYBytes = ByteArray(0)
    private var cachedPixels = IntArray(0)

    /**
     * Computes a transparent ARGB bitmap highlighting sharp in-focus high-contrast edges.
     * Caller owns the returned Bitmap; frame rate is naturally throttled by analyzer cadence.
     */
    fun analyze(
        image: Image,
        threshold: Int,
        peakingArgb: Int,
        rotationDegrees: Int,
        isMirrored: Boolean
    ): PeakingFrame? {
        val width = image.width
        val height = image.height
        if (width < 4 || height < 4) return null

        val yPlane = image.planes.firstOrNull() ?: return null
        val yBuffer = yPlane.buffer
        val rowStride = yPlane.rowStride
        val pixelStride = yPlane.pixelStride

        val requiredY = width * height
        if (cachedYBytes.size != requiredY) {
            cachedYBytes = ByteArray(requiredY)
        }
        if (cachedPixels.size != requiredY) {
            cachedPixels = IntArray(requiredY)
        } else {
            cachedPixels.fill(0)
        }

        // Copy Y-plane into tightly packed contiguous array respecting row/pixel stride
        if (pixelStride == 1 && rowStride == width) {
            yBuffer.rewind()
            yBuffer.get(cachedYBytes, 0, requiredY)
        } else {
            val rowData = ByteArray(rowStride)
            for (y in 0 until height) {
                val rowStart = y * rowStride
                val available = yBuffer.limit() - rowStart
                if (available <= 0) break
                val toRead = minOf(rowStride, available)
                yBuffer.position(rowStart)
                yBuffer.get(rowData, 0, toRead)
                val destRow = y * width
                for (x in 0 until width) {
                    val srcIdx = x * pixelStride
                    cachedYBytes[destRow + x] = if (srcIdx < toRead) rowData[srcIdx] else 0
                }
            }
        }

        // Fast 3x3 Sobel gradient magnitude |Gx| + |Gy|
        val edgeCutoff = (threshold * 4).coerceIn(60, 420)
        for (y in 1 until height - 1) {
            val rPrev = (y - 1) * width
            val rCurr = y * width
            val rNext = (y + 1) * width
            for (x in 1 until width - 1) {
                val tl = cachedYBytes[rPrev + x - 1].toInt() and 0xFF
                val tc = cachedYBytes[rPrev + x].toInt() and 0xFF
                val tr = cachedYBytes[rPrev + x + 1].toInt() and 0xFF
                val ml = cachedYBytes[rCurr + x - 1].toInt() and 0xFF
                val mr = cachedYBytes[rCurr + x + 1].toInt() and 0xFF
                val bl = cachedYBytes[rNext + x - 1].toInt() and 0xFF
                val bc = cachedYBytes[rNext + x].toInt() and 0xFF
                val br = cachedYBytes[rNext + x + 1].toInt() and 0xFF

                val gx = -tl + tr - (ml shl 1) + (mr shl 1) - bl + br
                val gy = -tl - (tc shl 1) - tr + bl + (bc shl 1) + br
                val mag = abs(gx) + abs(gy)

                if (mag >= edgeCutoff) {
                    cachedPixels[rCurr + x] = peakingArgb
                }
            }
        }

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(cachedPixels, 0, width, 0, 0, width, height)
        return PeakingFrame(
            bitmap = bitmap,
            rotationDegrees = rotationDegrees,
            isMirrored = isMirrored
        )
    }
}
