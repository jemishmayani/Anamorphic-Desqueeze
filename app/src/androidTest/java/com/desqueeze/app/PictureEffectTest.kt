package com.desqueeze.app

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ColorSpace
import android.opengl.GLES30
import androidx.annotation.OptIn
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.DefaultGlObjectsProvider
import androidx.media3.effect.GlShaderProgram
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/** The export's own picture step on this device's graphics: HDR with a LUT, and the sharper stretch. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PictureEffectTest {
    private var read = ""
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    /** Runs [fx] on one [w] x [h] picture of light values (r, g, b per pixel) and returns the result's pixels. */
    private fun run(fx: PictureEffect, w: Int, h: Int, px: FloatArray, hdr: Boolean): Pair<IntArray, FloatArray> {
        val display = GlUtil.getDefaultEglDisplay()
        val gl = GlUtil.createEglContext(android.opengl.EGL14.EGL_NO_CONTEXT, display, 3, GlUtil.EGL_CONFIG_ATTRIBUTES_RGBA_8888)
        GlUtil.createFocusedPlaceholderEglSurface(gl, display)
        try {
            val ext = GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: ""
            assumeTrue("no float pictures here", "EXT_color_buffer_float" in ext || "EXT_color_buffer_half_float" in ext)
            val t = IntArray(1); GLES30.glGenTextures(1, t, 0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
            val data = ByteBuffer.allocateDirect(w * h * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in 0 until w * h) { data.put(px, i * 3, 3); data.put(1f) }; data.position(0)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, data)
            for ((k, v) in listOf(GLES30.GL_TEXTURE_MIN_FILTER to GLES30.GL_LINEAR, GLES30.GL_TEXTURE_MAG_FILTER to GLES30.GL_LINEAR,
                GLES30.GL_TEXTURE_WRAP_S to GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_TEXTURE_WRAP_T to GLES30.GL_CLAMP_TO_EDGE)) GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, k, v)
            val p = fx.toGlShaderProgram(ctx, hdr)
            var size = intArrayOf(); var out = FloatArray(0); var error: Exception? = null
            p.setErrorListener({ it.run() }) { e -> error = e }
            p.setInputListener(object : GlShaderProgram.InputListener {})
            p.setOutputListener(object : GlShaderProgram.OutputListener {
                override fun onOutputFrameAvailable(o: GlTextureInfo, us: Long) {
                    size = intArrayOf(o.width, o.height)
                    GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, o.fboId)
                    out = FloatArray(o.width * o.height * 4)
                    if (hdr) { val b = ByteBuffer.allocateDirect(out.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                        GLES30.glGetError(); GLES30.glReadPixels(0, 0, o.width, o.height, GLES30.GL_RGBA, GLES30.GL_FLOAT, b); b.get(out)
                        val i = IntArray(2); val e = GLES30.glGetError(); GLES30.glGetIntegerv(GLES30.GL_IMPLEMENTATION_COLOR_READ_TYPE, i, 0); GLES30.glGetIntegerv(GLES30.GL_IMPLEMENTATION_COLOR_READ_FORMAT, i, 1)
                        read = "read error $e, status ${GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)}, native ${i[1]}/${i[0]}, all ${out.toList()}"
                    } else { val b = ByteBuffer.allocateDirect(out.size)
                        GLES30.glReadPixels(0, 0, o.width, o.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, b); for (i in out.indices) out[i] = (b.get(i).toInt() and 255) / 255f }
                }
            })
            p.queueInputFrame(DefaultGlObjectsProvider(), GlTextureInfo(t[0], -1, -1, w, h), 0)
            error?.let { throw it }
            p.release()
            return size to out
        } finally { GlUtil.destroyEglContext(display, gl) }
    }

    private fun hlg(v: Double) = if (v <= .5) v * v / 3 else (.28466892 + exp((v - .55991073) / .17883277)) / 12
    private fun pq(v: Double): Double { val t = v.pow(1 / 78.84375); return 10 * (maxOf(t - .8359375, 0.0) / (18.8515625 - 18.6875 * t)).pow(1 / .1593017578125) }

    /** Swaps red and blue and halves green: easy to tell from any mistake in the conversions around it. */
    private fun swap(n: Int = 17) = FloatArray(n * n * n * 3).also { d ->
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) { val i = (r + g * n + b * n * n) * 3
            d[i] = b / (n - 1f); d[i + 1] = g / (n - 1f) / 2; d[i + 2] = r / (n - 1f) } }.let { LutManager.CubeLut(n, it) }

    @Test fun aLookOnHdrWorksOnItsSignal() {
        for ((isPq, light) in listOf<Pair<Boolean, (Double) -> Double>>(false to ::hlg, true to ::pq)) {
            val signals = listOf(doubleArrayOf(.1, .5, .75), doubleArrayOf(.7, .3, .55), doubleArrayOf(.45, .45, .45), doubleArrayOf(0.0, .6, .2))
            val px = FloatArray(12) { light(signals[it / 3][it % 3]).toFloat() }
            run(PictureEffect(null, isPq), 4, 1, px, true); val bare = read
            val (size, got) = run(PictureEffect(swap(), isPq), 4, 1, px, true)
            assertEquals(4, size[0])
            signals.forEachIndexed { i, s ->
                val want = doubleArrayOf(light(s[2]), light(s[1] / 2), light(s[0]))
                for (c in 0..2) assertEquals("pq=$isPq colour $i channel $c ($read; without a look: $bare)", want[c], got[i * 4 + c].toDouble(), maxOf(want[c] * .025, 4e-4))
            }
        }
    }

    @Test fun theStretchKeepsSizeColourAndDetail() {
        // Fine stripes: about 4.4 pixels each, stretched to twice the width.
        val w = 64; val h = 8
        fun wave(x: Double) = .5 + .4 * sin(x * 2 * Math.PI / 4.4)
        val px = FloatArray(w * h * 3) { wave((it / 3 % w).toDouble()).toFloat() }
        val (size, got) = run(PictureEffect(null, false, 128, 8), w, h, px, false)
        assertEquals(128, size[0]); assertEquals(8, size[1])
        var ours = 0.0; var plain = 0.0
        for (x in 16 until 112) {
            val at = (x + .5) / 2 - .5; val i = at.toInt(); val f = at - i
            ours += abs(got[(4 * 128 + x) * 4] - wave(at)); plain += abs(wave(i.toDouble()) * (1 - f) + wave(i + 1.0) * f - wave(at))
        }
        assertTrue("error $ours, two-pixel blend $plain", ours < plain * .6)
        // A flat picture stays exactly what it was, and a crop only takes the edges away.
        val flat = run(PictureEffect(null, false, 100, 8, .1f), w, h, FloatArray(w * h * 3) { floatArrayOf(.2f, .6f, .8f)[it % 3] }, false).second
        for (i in 0 until 800) for (c in 0..2) assertEquals(floatArrayOf(.2f, .6f, .8f)[c], flat[i * 4 + c], .003f)
        val half = run(PictureEffect(null, false, 96, 8, .25f), w, h, FloatArray(w * h * 3) { if (it / 3 % w < 32) 0f else 1f }, false).second
        assertEquals(0f, half[(4 * 96 + 30) * 4], .01f); assertEquals(1f, half[(4 * 96 + 66) * 4], .01f)
    }

    @Test fun photosStretchSharperAndKeepTheirColours() {
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val src = Bitmap.createBitmap(60, 40, Bitmap.Config.ARGB_8888, true, p3)
        val row = IntArray(60) { x -> (128 + 100 * sin(x * 2 * Math.PI / 4.4)).toInt().let { Color.rgb(it, it, it) } }
        for (y in 0 until 40) src.setPixels(if (y < 30) row else IntArray(60) { Color.RED }, 0, 60, 0, y, 60, 1)
        for ((w, h) in listOf(120 to 40, 60 to 80)) {
            val s = PhotoStretch.scale(src, w, h)
            assertEquals(w, s.width); assertEquals(h, s.height); assertEquals(p3, s.colorSpace)
            for (c in 0..2) assertEquals(src.getColor(10, 35).getComponent(c), s.getColor(w / 2, h - 2).getComponent(c), .005f)
        }
        val ours = PhotoStretch.scale(src, 120, 40); val plain = Bitmap.createScaledBitmap(src, 120, 40, true)
        fun off(b: Bitmap) = (16 until 104).sumOf { x -> abs(Color.red(b.getPixel(x, 10)) - (128 + 100 * sin(((x + .5) / 2 - .5) * 2 * Math.PI / 4.4))) }
        assertTrue("error ${off(ours)}, Android's own ${off(plain)}", off(ours) < off(plain) * .6)
        // See-through edges don't get a bright or dark rim.
        val a = Bitmap.createBitmap(40, 10, Bitmap.Config.ARGB_8888); for (y in 0 until 10) for (x in 20 until 40) a.setPixel(x, y, Color.WHITE)
        val s = PhotoStretch.scale(a, 80, 10); for (x in 0 until 80) if (Color.alpha(s.getPixel(x, 5)) > 8) assertEquals(255, Color.red(s.getPixel(x, 5)), 3)
    }
    private fun assertEquals(want: Int, got: Int, tolerance: Int) = assertTrue("$got, expected $want", abs(want - got) <= tolerance)
}
