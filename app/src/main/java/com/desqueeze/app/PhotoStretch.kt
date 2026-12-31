package com.desqueeze.app

import android.graphics.Bitmap
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Paint
import java.nio.ByteBuffer
import java.util.stream.IntStream
import kotlin.math.floor

/**
 * Resizes a photo. Along an axis that grows (the de-squeeze) each new pixel is weighed from four neighbours (Catmull-Rom)
 * instead of Android's two, which keeps clearly more of the fine detail. Anything else is Android's own scaling.
 */
object PhotoStretch {
    fun scale(src: Bitmap, outW: Int, outH: Int): Bitmap {
        if (outW == src.width && outH == src.height) return src
        val wider = outW > src.width; val taller = outH > src.height
        // Only for a plain stretch: one axis grows, the other one stays.
        if (src.config != Bitmap.Config.ARGB_8888 || (wider && outH != src.height) || (taller && outW != src.width) || (!wider && !taller))
            return Bitmap.createScaledBitmap(src, outW, outH, true)
        return try { stretch(src, outW, outH, wider) } catch (e: Throwable) {   // out of memory, or a colour profile Android can't copy
            Bitmap.createScaledBitmap(src, outW, outH, true) }
    }

    /** Four source positions (clamped to the picture) and their weights for each of [out] pixels along an axis of [size]. */
    class Taps(size: Int, out: Int) {
        val at = IntArray(out * 4); val weight = FloatArray(out * 4)
        init {
            for (o in 0 until out) {
                val p = (o + 0.5f) * size / out - 0.5f; val i = floor(p).toInt(); val f = p - i
                val w = floatArrayOf(f * (-0.5f + f * (1f - 0.5f * f)), 1f + f * f * (1.5f * f - 2.5f), f * (0.5f + f * (2f - 1.5f * f)), f * f * (0.5f * f - 0.5f))
                for (k in 0..3) { at[o * 4 + k] = (i + k - 1).coerceIn(0, size - 1); weight[o * 4 + k] = w[k] }
            }
        }
    }

    /** In strips, on the bitmap's own bytes, so wide-gamut photos keep their colours and memory stays low. */
    private fun stretch(src: Bitmap, outW: Int, outH: Int, wider: Boolean): Bitmap {
        val space = src.colorSpace ?: android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888, src.hasAlpha(), space)
        val canvas = Canvas(out); val copy = Paint().apply { blendMode = BlendMode.SRC; isDither = false; isFilterBitmap = false }
        val taps = if (wider) Taps(src.width, outW) else Taps(src.height, outH)
        val band = maxOf(1, 2_000_000 / outW)
        var y = 0
        while (y < outH) {
            val rows = minOf(band, outH - y)
            // The source rows this strip needs.
            val from = if (wider) y else taps.at[y * 4]; val to = if (wider) y + rows - 1 else taps.at[(y + rows - 1) * 4 + 3]
            val part = Bitmap.createBitmap(src, 0, from, src.width, to - from + 1)
            val stride = part.rowBytes
            val inp = ByteArray(stride * part.height).also { part.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
            if (part !== src) part.recycle()
            val res = ByteArray(outW * rows * 4)
            val y0 = y
            IntStream.range(0, rows).parallel().forEach { r ->
                val t = if (wider) 0 else (y0 + r) * 4
                for (x in 0 until outW) {
                    val o = (r * outW + x) * 4; val q = if (wider) x * 4 else t
                    val step = if (wider) 4 else stride
                    val base = if (wider) r * stride else x * 4 - from * stride
                    val a0 = base + taps.at[q] * step; val a1 = base + taps.at[q + 1] * step; val a2 = base + taps.at[q + 2] * step; val a3 = base + taps.at[q + 3] * step
                    val w0 = taps.weight[q]; val w1 = taps.weight[q + 1]; val w2 = taps.weight[q + 2]; val w3 = taps.weight[q + 3]
                    // Bytes are R, G, B, A with the colours already multiplied by alpha, so none may end up above it.
                    var limit = 255
                    for (c in 3 downTo 0) {
                        val v = ((inp[a0 + c].toInt() and 255) * w0 + (inp[a1 + c].toInt() and 255) * w1 + (inp[a2 + c].toInt() and 255) * w2 +
                            (inp[a3 + c].toInt() and 255) * w3 + 0.5f).toInt().coerceIn(0, limit)
                        res[o + c] = v.toByte()
                        if (c == 3) limit = v
                    }
                }
            }
            val strip = Bitmap.createBitmap(outW, rows, Bitmap.Config.ARGB_8888, src.hasAlpha(), space)
            strip.copyPixelsFromBuffer(ByteBuffer.wrap(res))
            canvas.drawBitmap(strip, 0f, y.toFloat(), copy)
            strip.recycle()
            y += rows
        }
        return out
    }
}
