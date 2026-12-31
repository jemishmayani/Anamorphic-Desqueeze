package com.desqueeze.app

import android.graphics.SurfaceTexture
import android.graphics.Bitmap
import android.graphics.Matrix
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.coroutines.resume

/**
 * Live preview of the look, drawn by our own GPU shader between the video player and the on-screen view.
 *
 * The player keeps decoding into [input] the whole time; a new LUT or strength is just a new texture or number for
 * the shader, so the look changes instantly (even while paused) instead of rebuilding the player for each change,
 * which took a second or more, flashed black and could fail on some phones.
 *
 * Everything GL runs on one private thread. [onInput] and [onError] are called on the main thread.
 */
class LookRenderer(
    private val out: SurfaceTexture, w: Int, h: Int,
    /**
     * HDR clips: 1 = HLG, 2 = PQ, 0 = normal video. The frame's HDR signal is read as it is and turned into normal video for
     * the screen. [lookOnHdr]: the look goes on the HDR signal (the export stays HDR), otherwise on the normal picture
     * (Keep HDR off), so the preview shows what the export will hold.
     */
    private val hdr: Int, private val lookOnHdr: Boolean,
    private val onInput: (Surface) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private val thread = HandlerThread("look-preview").apply { start() }
    private val gl = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    private var outW = w; private var outH = h
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var oesTex = 0; private var lutTex = 0; private var prog = 0
    private var st: SurfaceTexture? = null
    var input: Surface? = null; private set
    private val stMatrix = FloatArray(16)
    /** Whether the player has delivered a picture yet (written on the GL thread). */
    @Volatile var hasFrame = false; private set
    /** Set on the main thread, read on the GL thread: after it, nothing is drawn. */
    @Volatile private var released = false

    // Look state (GL thread).
    private var lutN = 0f; private var strength = 1f; private var lutOn = false
    private var uploaded: LutManager.CubeLut? = null

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)); position(0)
    }

    init { gl.post { try { setUp() } catch (e: Throwable) { fail(e) } } }

    private fun fail(e: Throwable) {
        Diag.step("Look preview: ${e.javaClass.simpleName}: ${e.message?.take(160)}")
        main.post { if (!released) onError(e) }
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(display, intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE), 0, cfgs, 0, 1, n, 0)
        val cfg = cfgs[0] ?: error("No GLES 3 config")
        context = EGL14.eglCreateContext(display, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "No GLES 3 context" }
        surface = EGL14.eglCreateWindowSurface(display, cfg, out, intArrayOf(EGL14.EGL_NONE), 0)
        check(surface != EGL14.EGL_NO_SURFACE) { "Window surface refused (EGL ${EGL14.eglGetError()})" }
        check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "eglMakeCurrent" }

        val t = IntArray(2); GLES30.glGenTextures(2, t, 0); oesTex = t[0]; lutTex = t[1]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        for ((k, p) in listOf(GLES30.GL_TEXTURE_MIN_FILTER to GLES30.GL_LINEAR, GLES30.GL_TEXTURE_MAG_FILTER to GLES30.GL_LINEAR,
                GLES30.GL_TEXTURE_WRAP_S to GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_TEXTURE_WRAP_T to GLES30.GL_CLAMP_TO_EDGE))
            GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, p)
        // HDR frames are read as raw YUV where the driver allows it: some drivers convert HDR on their own otherwise.
        val raw = hdr != 0 && (GLES30.glGetString(GLES30.GL_EXTENSIONS) ?: "").split(' ').contains("GL_EXT_YUV_target")
        prog = if (!raw) PictureGl.program(VS, fragment(false)) else
            try { PictureGl.program(VS, fragment(true)) } catch (_: IllegalStateException) { PictureGl.program(VS, fragment(false)) }

        val s = SurfaceTexture(oesTex)
        s.setOnFrameAvailableListener({ frame() }, gl)
        st = s
        val inp = Surface(s); input = inp
        main.post { if (!released) onInput(inp) }
    }

    private fun frame() {
        if (released) return
        val s = st ?: return
        try { s.updateTexImage(); s.getTransformMatrix(stMatrix); hasFrame = true; draw() } catch (e: Throwable) { fail(e) }
    }

    private fun draw() {
        if (released || !hasFrame || surface == EGL14.EGL_NO_SURFACE) return
        drawInto(outW, outH, lutOn)
        EGL14.eglSwapBuffers(display, surface)
    }

    /** Draws the current frame, with or without the look, over all of a [w] x [h] target. */
    private fun drawInto(w: Int, h: Int, look: Boolean) {
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(prog)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uTex"), 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uLut"), 1)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uLutOn"), if (look && lutN >= 2f) 1f else 0f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uLutN"), maxOf(lutN, 2f))
        GLES30.glUniform1f(GLES30.glGetUniformLocation(prog, "uStrength"), strength)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uHdr"), hdr)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, "uLookOnHdr"), if (lookOnHdr) 1 else 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(prog, "uSt"), 1, false, stMatrix, 0)
        val aPos = GLES30.glGetAttribLocation(prog, "aPos"); val aTex = GLES30.glGetAttribLocation(prog, "aTex")
        quad.position(0); GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 16, quad); GLES30.glEnableVertexAttribArray(aPos)
        quad.position(2); GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 16, quad); GLES30.glEnableVertexAttribArray(aTex)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    /**
     * The frame on screen without and with [look], as pictures of [w] x [h]; null when that isn't possible.
     * For HDR clips' Before / After: a still made any other way goes through the phone's own HDR conversion first.
     */
    suspend fun stills(look: LutManager.CubeLut, w: Int, h: Int): Pair<Bitmap, Bitmap>? = suspendCancellableCoroutine { cont ->
        val posted = gl.post {
            val pair = if (released || !hasFrame) null else try {
                if (look !== uploaded) { upload(look); uploaded = look }
                still(w, h, false) to still(w, h, true) } catch (e: Throwable) {
                Diag.step("Compare still: ${e.message}"); null }
            cont.resume(pair)
        }
        if (!posted) cont.resume(null)
    }

    private fun still(w: Int, h: Int, look: Boolean): Bitmap {
        val t = IntArray(1); val f = IntArray(1)
        GLES30.glGenTextures(1, t, 0); GLES30.glGenFramebuffers(1, f, 0)
        try {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
            GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, w, h)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, t[0], 0)
            check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "no frame buffer" }
            drawInto(w, h, look)
            val px = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px)
            check(GLES30.glGetError() == GLES30.GL_NO_ERROR) { "couldn't read the picture" }
            // GL's first row is the bottom one.
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(px) }
            return Bitmap.createBitmap(b, 0, 0, w, h, Matrix().apply { setScale(1f, -1f) }, false).also { if (it !== b) b.recycle() }
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, f, 0); GLES30.glDeleteTextures(1, t, 0)
        }
    }


    /** Shows [lut] at [strength] (null or off: the plain picture). Cheap to call on every slider move. */
    fun setLook(lut: LutManager.CubeLut?, strength: Float, on: Boolean) {
        gl.post {
            if (released || prog == 0) return@post
            try {
                if (lut != null && lut !== uploaded) { upload(lut); uploaded = lut }
                this.strength = strength.coerceIn(0f, 1f); lutOn = on && lut != null
                draw()
            } catch (e: Throwable) { fail(e) }
        }
    }

    /** Draws the current picture once more. */
    fun redraw() { gl.post { if (!released && prog != 0) runCatching { draw() } } }

    fun resize(w: Int, h: Int) { gl.post { outW = w; outH = h; if (!released) draw() } }

    private fun upload(l: LutManager.CubeLut) { PictureGl.upload(lutTex, l); lutN = l.size.toFloat() }

    /**
     * Stops drawing and tears everything down on the GL thread, in order: the input texture, the EGL surface and
     * context, and last the output [out] texture (the view's listener leaves releasing it to us), so it's never freed
     * while an EGL surface still draws into it.
     */
    fun release(releaseOut: Boolean = true) {
        if (released) return
        released = true
        gl.post {
            runCatching { st?.setOnFrameAvailableListener(null); input?.release(); st?.release() }
            st = null; input = null
            runCatching {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglReleaseThread(); EGL14.eglTerminate(display)
                }
            }
            display = EGL14.EGL_NO_DISPLAY; surface = EGL14.EGL_NO_SURFACE; context = EGL14.EGL_NO_CONTEXT
            if (releaseOut) runCatching { out.release() }
            thread.quitSafely()
        }
    }

    private companion object {
        const val VS = """#version 300 es
            in vec2 aPos; in vec2 aTex; uniform mat4 uSt; out vec2 vTex;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); vTex = (uSt * vec4(aTex, 0.0, 1.0)).xy; }"""

        /** [rawYuv]: samples the decoder's own BT.2020 YUV (HDR only) instead of the driver's RGB. */
        fun fragment(rawYuv: Boolean) = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            ${if (rawYuv) "#extension GL_EXT_YUV_target : require" else ""}
            precision highp float; precision highp sampler3D;
            uniform highp ${if (rawYuv) "__samplerExternal2DY2YEXT" else "samplerExternalOES"} uTex; uniform sampler3D uLut;
            uniform float uLutOn; uniform float uStrength; uniform float uLutN; uniform int uHdr; uniform int uLookOnHdr;
            in vec2 vTex; out vec4 o;
            ${PictureGl.FUNCTIONS}
            vec3 look(vec3 c) { return uLutOn > 0.5 ? mix(c, lutAt(uLut, uLutN, c), uStrength) : c; }
            void main() {
                vec3 c = texture(uTex, vTex).xyz;
                ${if (rawYuv) """
                float y = (c.x - 0.0625611) * 1.1678082; float cb = (c.y - 0.5004888) * 1.1417411; float cr = (c.z - 0.5004888) * 1.1417411;
                c = vec3(y + 1.4746 * cr, y - 0.1645531 * cb - 0.5713531 * cr, y + 1.8814 * cb);
                """ else ""}
                c = clamp(c, 0.0, 1.0);
                if (uHdr == 0) c = look(c);
                else if (uLookOnHdr != 0) c = hdrToNormal(look(c), uHdr == 2);
                else c = look(hdrToNormal(c, uHdr == 2));
                o = vec4(clamp(c, 0.0, 1.0), 1.0);
            }"""
    }
}
