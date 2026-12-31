package com.desqueeze.app

import android.content.Context
import android.opengl.GLES30
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** Shader code shared by the exports and the live preview: HDR conversions, LUT, and the sharp stretch. */
object PictureGl {
    /**
     * HLG and PQ (BT.2100) both ways, and HDR to normal video. Light runs 0..1 = 0..1000 nits, as Media3 hands it to effects;
     * the last function gives the same picture as an export with Keep HDR off (the curves Media3 uses there).
     */
    const val FUNCTIONS = """
        float hlgToLight(float v) { return v <= 0.5 ? v * v / 3.0 : (0.28466892 + exp((v - 0.55991073) / 0.17883277)) / 12.0; }
        float lightToHlg(float l) { return l <= 1.0 / 12.0 ? sqrt(3.0 * max(l, 0.0)) : 0.17883277 * log(12.0 * l - 0.28466892) + 0.55991073; }
        vec3 pqToLight(vec3 v) {
            vec3 t = pow(clamp(v, 0.0, 1.0), vec3(1.0 / 78.84375));
            return 10.0 * pow(max(t - 0.8359375, 0.0) / (18.8515625 - 18.6875 * t), vec3(1.0 / 0.1593017578125));
        }
        vec3 lightToPq(vec3 l) {
            vec3 t = pow(clamp(l / 10.0, 0.0, 1.0), vec3(0.1593017578125));
            return pow((0.8359375 + 18.8515625 * t) / (1.0 + 18.6875 * t), vec3(78.84375));
        }
        vec3 toLight(vec3 v, bool pq) { return pq ? pqToLight(v) : vec3(hlgToLight(v.r), hlgToLight(v.g), hlgToLight(v.b)); }
        vec3 toSignal(vec3 l, bool pq) { return pq ? lightToPq(l) : vec3(lightToHlg(l.r), lightToHlg(l.g), lightToHlg(l.b)); }
        vec3 hdrToNormal(vec3 signal, bool pq) {
            vec3 l = toLight(signal, pq);
            float y = max(dot(l, vec3(0.2627, 0.6780, 0.0593)), 1e-6);
            if (pq) {
                float g = max(l.g, 1e-6); float x = min(g, 1.0) * 1000.0; float k = x;   // 0..1000 nits into 0..500, flat until 375
                if (x > 687.5) { float t = (x - 687.5) / 312.5;
                    k = (468.75 * (1.0 + 2.0 * t) + 62.5 * t) * (1.0 - t) * (1.0 - t) + (500.0 * (3.0 - 2.0 * t) + 31.25 * (t - 1.0)) * t * t; }
                else if (x > 375.0) { float t = (x - 375.0) / 312.5;
                    k = (375.0 * (1.0 + 2.0 * t) + 93.75 * t) * (1.0 - t) * (1.0 - t) + (468.75 * (3.0 - 2.0 * t) + 62.5 * (t - 1.0)) * t * t; }
                l *= k / (g * 500.0);
            } else l *= pow(y, 0.0735674018);
            vec3 n = mat3(1.660491, -0.124550, -0.018151, -0.587641, 1.132900, -0.100579, -0.072850, -0.008349, 1.118730) * l;
            return pow(clamp(n, 0.0, 1.0), vec3(1.0 / 2.2));
        }
        vec3 lutAt(sampler3D lut, float n, vec3 c) { return texture(lut, clamp(c, 0.0, 1.0) * ((n - 1.0) / n) + 0.5 / n).rgb; }
    """

    /**
     * Reads texture `uTex` (of `uSize` pixels) at `uv`. Along an axis that's being enlarged (`uCubic` = 1) it weighs the four
     * nearest pixels (Catmull-Rom) instead of two, which keeps clearly more of the fine detail in a de-squeezed picture.
     * Needs a function `vec3 texel(vec2 uv)`.
     */
    const val SHARP = """
        uniform vec2 uSize; uniform vec2 uCubic;
        vec4 weights(float f) {
            return vec4(f * (-0.5 + f * (1.0 - 0.5 * f)), 1.0 + f * f * (1.5 * f - 2.5), f * (0.5 + f * (2.0 - 1.5 * f)), f * f * (0.5 * f - 0.5));
        }
        vec3 sharp(vec2 uv) {
            if (uCubic.x + uCubic.y < 0.5) return texel(uv);
            vec2 p = uv * uSize - 0.5; vec2 i = floor(p); vec2 f = p - i;
            vec4 wx = weights(f.x); vec4 wy = weights(f.y);
            vec3 sum = vec3(0.0);
            if (uCubic.y < 0.5) { for (int k = 0; k < 4; k++) sum += wx[k] * texel(vec2((i.x + float(k) - 0.5) / uSize.x, uv.y)); return sum; }
            if (uCubic.x < 0.5) { for (int k = 0; k < 4; k++) sum += wy[k] * texel(vec2(uv.x, (i.y + float(k) - 0.5) / uSize.y)); return sum; }
            for (int j = 0; j < 4; j++) for (int k = 0; k < 4; k++) sum += wy[j] * wx[k] * texel((i + vec2(float(k), float(j)) - 0.5) / uSize);
            return sum;
        }
    """

    /**
     * Uploads [l] into 3D texture [tex] (16-bit float, linear in all three directions). The numbers are handed over as half
     * floats, like the texture stores them: some graphics drivers turn full floats into an all-black LUT without an error.
     */
    fun upload(tex: Int, l: LutManager.CubeLut) {
        val n = l.size
        val data = ByteBuffer.allocateDirect(l.data.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        for (v in l.data) data.put(android.util.Half.toHalf(v.coerceIn(0f, 1f)))
        data.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB16F, n, n, n, 0, GLES30.GL_RGB, GLES30.GL_HALF_FLOAT, data)
        for ((k, p) in listOf(GLES30.GL_TEXTURE_MIN_FILTER to GLES30.GL_LINEAR, GLES30.GL_TEXTURE_MAG_FILTER to GLES30.GL_LINEAR,
                GLES30.GL_TEXTURE_WRAP_S to GLES30.GL_CLAMP_TO_EDGE, GLES30.GL_TEXTURE_WRAP_T to GLES30.GL_CLAMP_TO_EDGE,
                GLES30.GL_TEXTURE_WRAP_R to GLES30.GL_CLAMP_TO_EDGE))
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, k, p)
        val e = GLES30.glGetError(); check(e == GLES30.GL_NO_ERROR) { "LUT upload GL error 0x${Integer.toHexString(e)}" }
    }

    fun program(v: String, f: String): Int {
        fun shader(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type); GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
            val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader: " + GLES30.glGetShaderInfoLog(s).take(200) }
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, v)); GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, f))
        GLES30.glLinkProgram(p)
        val ok = IntArray(1); GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "Program: " + GLES30.glGetProgramInfoLog(p).take(200) }
        return p
    }
}

/**
 * The picture's own step in Media3's export: edge crop, stretch to [width] x [height] (0: size kept) and [look], in one go.
 *
 * Media3's stretch only blends two pixels, which softens a de-squeezed picture, and its LUT effect refuses HDR, so every
 * export of a clip kept as HDR with a LUT or a colour change failed there. Here HDR is worked on as its HLG / PQ signal,
 * exactly like the 10-bit pipeline does it. [look] is only for HDR; normal clips use Media3's LUT effect.
 */
@OptIn(UnstableApi::class)
class PictureEffect(private val look: LutManager.CubeLut?, private val pq: Boolean, private val width: Int = 0, private val height: Int = 0,
                    private val crop: Float = 0f) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = try { Program(useHdr) }
        catch (e: Exception) { throw VideoFrameProcessingException(e) }

    private inner class Program(private val hdr: Boolean) : BaseGlShaderProgram(hdr, 1) {
        private val prog = PictureGl.program(VS, FS)
        private val lut = IntArray(1).also { GLES30.glGenTextures(1, it, 0); PictureGl.upload(it[0], look ?: IDENTITY) }
        private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
        private var inW = 1; private var inH = 1; private var outW = 1; private var outH = 1
        private val keep = 1f - 2f * crop.coerceIn(0f, 0.4f)

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            inW = inputWidth; inH = inputHeight
            outW = if (width > 0) width else inputWidth; outH = if (height > 0) height else inputHeight
            return Size(outW, outH)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            GLES30.glUseProgram(prog)
            fun at(name: String) = GLES30.glGetUniformLocation(prog, name)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut[0])
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTexId)
            GLES30.glUniform1i(at("uTex"), 0); GLES30.glUniform1i(at("uLut"), 1)
            GLES30.glUniform1f(at("uN"), (look ?: IDENTITY).size.toFloat())
            GLES30.glUniform1i(at("uLook"), if (look != null) 1 else 0)
            GLES30.glUniform1i(at("uMode"), if (!hdr) 0 else if (pq) 2 else 1)
            GLES30.glUniform1f(at("uKeep"), keep)
            GLES30.glUniform2f(at("uSize"), inW.toFloat(), inH.toFloat())
            GLES30.glUniform2f(at("uCubic"), if (outW > inW * keep * 1.001f) 1f else 0f, if (outH > inH * keep * 1.001f) 1f else 0f)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
            val a = GLES30.glGetAttribLocation(prog, "aPos")
            GLES30.glVertexAttribPointer(a, 2, GLES30.GL_FLOAT, false, 0, quad); GLES30.glEnableVertexAttribArray(a)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(a)
            val e = GLES30.glGetError()
            if (e != GLES30.GL_NO_ERROR) throw VideoFrameProcessingException("Picture: GL error 0x${Integer.toHexString(e)}", presentationTimeUs)
        }

        override fun release() {
            super.release()
            GLES30.glDeleteTextures(1, lut, 0); GLES30.glDeleteProgram(prog)
        }
    }

    private companion object {
        val IDENTITY = LutManager.CubeLut(2, FloatArray(24) { i -> (i / 3 shr (i % 3) and 1).toFloat() })
        const val VS = """#version 300 es
            in vec2 aPos; out vec2 vTex; uniform float uKeep;
            void main() { gl_Position = vec4(aPos, 0.0, 1.0); vTex = aPos * 0.5 * uKeep + 0.5; }"""
        const val FS = """#version 300 es
            precision highp float; precision highp sampler3D;
            uniform highp sampler2D uTex; uniform sampler3D uLut; uniform float uN; uniform int uLook; uniform int uMode;
            in vec2 vTex; out vec4 o;
            ${PictureGl.FUNCTIONS}
            vec3 texel(vec2 uv) { vec3 c = texture(uTex, uv).rgb; return uMode == 0 ? c : toSignal(c, uMode == 2); }
            ${PictureGl.SHARP}
            void main() {
                vec3 c = clamp(sharp(vTex), 0.0, 1.0);
                if (uLook != 0) c = lutAt(uLut, uN, c);
                o = vec4(uMode == 0 ? c : toLight(c, uMode == 2), 1.0);
            }"""
    }
}
