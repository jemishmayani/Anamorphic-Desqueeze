package com.desqueeze.app

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.opengl.EGL14
import android.opengl.GLES30
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Real exports of the clips made by tools/export-check/make_clips.py, one per line of cases.tsv (skipped when they
 * aren't in files/clips). The results go to files/exports, where check_exports.py measures them.
 */
@RunWith(AndroidJUnit4::class)
class ExportTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    /** What a player on this device hears: the sound as Android itself decodes it (first line: channels, rate, start in µs). */
    private fun decodeSound(f: File, to: File) {
        val ex = MediaExtractor(); ex.setDataSource(f.path)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm" }
        if (track == null) { ex.release(); return }
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        val dec = MediaCodec.createDecoderByType("audio/mp4a-latm"); dec.configure(fmt, null, null, 0); dec.start()
        val info = MediaCodec.BufferInfo(); var first = -1L; var fed = false; val pcm = java.io.ByteArrayOutputStream(); var out = fmt
        while (true) {
            if (!fed) { val i = dec.dequeueInputBuffer(1000); if (i >= 0) {
                val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                if (n < 0) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                else { dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() } } }
            val o = dec.dequeueOutputBuffer(info, 1000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) out = dec.outputFormat
            if (o < 0) continue
            if (info.size > 0) { if (first < 0) first = info.presentationTimeUs
                val b = ByteArray(info.size); dec.getOutputBuffer(o)!!.apply { position(info.offset) }.get(b); pcm.write(b) }
            dec.releaseOutputBuffer(o, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        dec.release(); ex.release()
        to.outputStream().use { it.write("${out.getInteger(MediaFormat.KEY_CHANNEL_COUNT)} ${out.getInteger(MediaFormat.KEY_SAMPLE_RATE)} $first\n".toByteArray()); pcm.writeTo(it) }
    }

    /** The graphics driver, and whether it can hand 10-bit pictures to an encoder. */
    private fun eglInfo(): Pair<String, Boolean> {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY); EGL14.eglInitialize(d, IntArray(2), 0, IntArray(2), 0)
        fun configs(bits: Int): Int { val n = IntArray(1); EGL14.eglChooseConfig(d, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_RED_SIZE, bits, EGL14.EGL_NONE), 0, arrayOfNulls(64), 0, 64, n, 0); return n[0] }
        val c = arrayOfNulls<android.opengl.EGLConfig>(1)
        EGL14.eglChooseConfig(d, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE), 0, c, 0, 1, IntArray(1), 0)
        val x = EGL14.eglCreateContext(d, c[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        val s = EGL14.eglCreatePbufferSurface(d, c[0], intArrayOf(EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(d, s, s, x)
        val r = "GL: ${GLES30.glGetString(GLES30.GL_RENDERER)}; 10-bit configs ${configs(10)} of ${configs(1)}; raw YUV ${GLES30.glGetString(GLES30.GL_EXTENSIONS)?.contains("GL_EXT_YUV_target")}"
        EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT); EGL14.eglDestroySurface(d, s); EGL14.eglDestroyContext(d, x)
        return r to (configs(10) > 0)
    }

    @Test fun exportsEveryCase() {
        val clips = File(ctx.filesDir, "clips"); val list = File(clips, "cases.tsv")
        assumeTrue("no clips on this device", list.exists())
        val out = File(ctx.filesDir, "exports").apply { deleteRecursively(); mkdirs() }

        // Emulators only encode 8-bit HEVC, so there the 10-bit pipeline runs with their 10-bit AV1 encoder.
        val real = TenBitPipeline.findMain10Encoder()
        if (real == null && Build.VERSION.SDK_INT >= 34) DeviceCaps.infos.firstOrNull { i ->
            i.isEncoder && i.supportedTypes.any { it.equals("video/av01", true) } &&
                i.getCapabilitiesForType("video/av01").profileLevels.any { it.profile == CodecProfileLevel.AV1ProfileMain10 }
        }?.let { TenBitPipeline.testEncoder = TenBitPipeline.Companion.TestEncoder(it.name, "video/av01", CodecProfileLevel.AV1ProfileMain10) }
        val hevc10 = DeviceCaps.canDecode("HEVC", 10)
        val (gl, gl10) = eglInfo()
        File(out, "device.txt").writeText("Android ${Build.VERSION.RELEASE}, 10-bit encoder ${real ?: TenBitPipeline.testEncoder?.name ?: "none"}, 10-bit HEVC decoder $hevc10\n" +
            gl + "\n" + DeviceCaps.infos.filter { i -> i.supportedTypes.any { it.startsWith("video/") || it == "audio/mp4a-latm" } }.joinToString("\n") { i ->
                "  " + i.name + (if (i.isEncoder) " enc " else " dec ") + i.supportedTypes.joinToString { t ->
                    t + i.getCapabilitiesForType(t).profileLevels.map { it.profile }.distinct() } })

        val settings = Settings(ctx)
        val exporter = Exporter(ctx, settings, LutManager(ctx))
        File(out, "results.tsv").printWriter().use { tsv ->
            for (line in list.readLines().filter { it.isNotBlank() }) {
                val (name, clip, mode, start, end) = line.split("\t")
                // The first kind of clip this device can decode; a Lossless copy doesn't decode anything.
                val variant = if (mode == "lossless" || hevc10) "hevc" else if (mode == "10bit") "av1" else "avc"
                val src = clips.listFiles()!!.first { it.name.startsWith("$clip.$variant.") }
                var status = "ok"; var note = ""
                if (mode == "10bit" && !(TenBitPipeline.main10Available && gl10)) { status = "skipped"; note = "no 10-bit encoder or graphics here" }
                else try {
                    val v = VideoProbe.probe(ctx, Uri.fromFile(src))
                    val job = ExportJob(v, 1f, null, 1f, trim = if (end == "0") null else start.toLong() to end.toLong(),
                        cfg = ExportConfig(Quality.HIGH, Codec.HEVC, "DesqueezeTest", keepHdr = true, tenBit = mode == "10bit", preserveMeta = true))
                    val r = runBlocking { if (mode == "lossless") exporter.exportLossless(job) {} else exporter.export(job, {}) }
                    note = "[${v.audio}] " + (r.note ?: "")
                    ctx.contentResolver.openInputStream(exporter.lastSaved!!)!!.use { i ->
                        File(out, name + "." + r.name.substringAfterLast('.')).outputStream().use { i.copyTo(it) } }
                    ctx.contentResolver.delete(exporter.lastSaved!!, null, null)
                    decodeSound(out.listFiles()!!.first { it.name.startsWith("$name.") && it.extension in setOf("mp4", "mov") }, File(out, "$name.heard"))
                } catch (e: Throwable) { status = "failed"; note = android.util.Log.getStackTraceString(e).take(1500) }
                tsv.println(listOf(name, clip, mode, start, end, variant, status, note.replace(Regex("[\t\n]+"), " ")).joinToString("\t"))
                tsv.flush()
            }
        }
    }
}
