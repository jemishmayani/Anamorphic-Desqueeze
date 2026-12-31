package com.desqueeze.app

import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Every kind of export and photo save, with the clips, photos and LUTs made by tools/feature-check/make_features.py
 * (skipped when they aren't in files/features). The files that come out go to files/feature-out, where
 * check_features.py measures them: shape, orientation, crop, colours, frames, sound and details kept.
 */
@RunWith(AndroidJUnit4::class)
class FeatureTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val root get() = File(ctx.filesDir, "features")

    private fun luts(): Pair<LutManager, Map<String, String>> {
        File(ctx.filesDir, "luts").listFiles()?.forEach { it.delete() }
        val m = LutManager(ctx); val out = File(ctx.filesDir, "feature-out").apply { mkdirs() }
        val r = m.importAll(File(root, "luts").listFiles()!!.sorted().map { Uri.fromFile(it) to it.name })
        val again = m.importAll(File(root, "luts").listFiles()!!.sorted().map { Uri.fromFile(it) to it.name })
        File(out, "luts.json").writeText(JSONObject().put("added", JSONArray(r.added.map { it.name })).put("failed", JSONArray(r.failed.map { "${it.first}: ${it.second}" }))
            .put("summary", r.summary).put("again", again.summary).toString())
        return m to r.added.associate { it.name to it.id }
    }

    private fun JSONObject.color(): ColorAdjust = optJSONObject("color")?.let { c -> ColorAdjust(c.optDouble("exposure", 0.0).toFloat(), c.optDouble("contrast", 0.0).toFloat(),
        c.optDouble("saturation", 0.0).toFloat(), c.optDouble("temperature", 0.0).toFloat(), c.optDouble("tint", 0.0).toFloat()) } ?: ColorAdjust()

    private inline fun <reified E : Enum<E>> JSONObject.choice(k: String, def: E): E = optString(k).takeIf { it.isNotEmpty() }?.let { enumValueOf<E>(it) } ?: def

    private fun why(e: Throwable) = generateSequence(e) { it.cause }.take(6).joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }.take(900)

    @Test fun videos() {
        assumeTrue("no clips on this device", File(root, "clips/cases.json").exists())
        val out = File(ctx.filesDir, "feature-out").apply { mkdirs() }
        val clips = File(root, "clips"); val (lm, ids) = luts()
        val real = TenBitPipeline.findMain10Encoder()
        if (real == null && Build.VERSION.SDK_INT >= 34) DeviceCaps.infos.firstOrNull { i ->
            i.isEncoder && i.supportedTypes.any { it.equals("video/av01", true) } &&
                i.getCapabilitiesForType("video/av01").profileLevels.any { it.profile == android.media.MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10 }
        }?.let { TenBitPipeline.testEncoder = TenBitPipeline.Companion.TestEncoder(it.name, "video/av01", android.media.MediaCodecInfo.CodecProfileLevel.AV1ProfileMain10) }
        val hevc10 = DeviceCaps.canDecode("HEVC", 10); val av1 = Build.VERSION.SDK_INT >= 34
        val exporter = Exporter(ctx, Settings(ctx), lm)
        val cases = JSONArray(File(clips, "cases.json").readText())
        File(out, "videos.jsonl").printWriter().use { w ->
            for (i in 0 until cases.length()) {
                val c = cases.getJSONObject(i); val name = c.getString("name"); val clip = c.getString("clip")
                val r = JSONObject(c.toString())
                val files = clips.listFiles()!!.filter { it.name.startsWith("$clip.") }
                val mode = c.getString("mode")
                val src = files.firstOrNull { it.name.startsWith("$clip.avc.") } ?: files.firstOrNull { it.name.startsWith("$clip.hevc.") && (hevc10 || mode == "lossless") }
                    ?: files.firstOrNull { it.name.startsWith("$clip.av1.") && av1 }
                val t0 = System.nanoTime()
                if (src == null) r.put("status", "skipped").put("why", "this device can't decode 10-bit")
                else try {
                    r.put("source", src.name)
                    val v = VideoProbe.probe(ctx, Uri.fromFile(src))
                    r.put("probe", JSONObject().put("w", v.width).put("h", v.height).put("rot", v.rotation).put("fps", v.fps.toDouble()).put("bits", v.bitDepth).put("dur", v.durationMs)
                        .put("audio", v.audio ?: "").put("color", v.colorInfo).put("gamma", v.footage.gamma.title).put("codec", v.codec).put("thumb", v.thumb?.let { "${it.width}x${it.height}" } ?: ""))
                    val lut = c.optString("lut").takeIf { it.isNotEmpty() }?.let { ids[it] ?: error("LUT $it wasn't imported") }
                    val job = ExportJob(v, c.optDouble("squeeze", 1.0).toFloat(), lut, c.optDouble("strength", 1.0).toFloat(), c.color(), c.optDouble("crop", 0.0).toFloat(),
                        c.choice("orientation", Orientation.AUTO), c.choice("direction", Direction.AUTO), c.optJSONArray("trim")?.let { it.getLong(0) to it.getLong(1) },
                        c.choice("format", OutFormat.ORIGINAL), c.optBoolean("fill"), c.choice("res", OutRes.AUTO),
                        ExportConfig(c.choice("quality", Quality.HIGH), c.choice("codec", Codec.HEVC), "DesqueezeTest", c.optBoolean("keepHdr", true), c.optBoolean("tenBit", true), true))
                    var last = -1; var backwards = false
                    val prog: (Int) -> Unit = { p -> if (p < last && p != 0) backwards = true; last = p }
                    val res = runBlocking { when (mode) { "lossless" -> exporter.exportLossless(job, prog); "tagged" -> exporter.export(job, prog, tagged = true); else -> exporter.export(job, prog) } }
                    val f = File(out, "$name.${res.name.substringAfterLast('.')}")
                    ctx.contentResolver.openInputStream(exporter.lastSaved!!)!!.use { s -> f.outputStream().use { s.copyTo(it) } }
                    val taken = ctx.contentResolver.query(exporter.lastSaved!!, arrayOf(MediaStore.MediaColumns.DATE_TAKEN), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L } ?: 0L
                    ctx.contentResolver.delete(exporter.lastSaved!!, null, null)
                    r.put("status", "ok").put("file", f.name).put("saved", res.name).put("w", res.width).put("h", res.height).put("note", res.note ?: "").put("taken", taken).put("backwards", backwards)
                } catch (e: Throwable) { r.put("status", "failed").put("why", why(e)) }
                r.put("secs", (System.nanoTime() - t0) / 1e9)
                r.put("left", ctx.cacheDir.listFiles()!!.count { f -> listOf("export", "trim_", "muxcheck_").any { f.name.startsWith(it) } })
                ctx.cacheDir.listFiles()!!.filter { it.isFile }.forEach { it.delete() }
                w.println(r.toString()); w.flush()
            }
        }
    }

    @Test fun photos() {
        assumeTrue("no photos on this device", File(root, "photos/photos.json").exists())
        val out = File(ctx.filesDir, "feature-out").apply { mkdirs() }
        val dir = File(root, "photos"); val (lm, ids) = luts()
        val settings = Settings(ctx); val meta = settings.preserveMeta
        val cases = JSONArray(File(dir, "photos.json").readText())
        File(out, "photos.jsonl").printWriter().use { w ->
            for (i in 0 until cases.length()) {
                val c = cases.getJSONObject(i); val r = JSONObject(c.toString()); val name = c.getString("name")
                val t0 = System.nanoTime()
                try {
                    settings.preserveMeta = c.optBoolean("meta", true)
                    // Through the gallery, like a picked photo: content resolvers and EXIF behave differently from plain files.
                    val item = PhotoExporter.probe(ctx, Uri.fromFile(File(dir, c.getString("file"))).let { u -> u })?.copy(name = c.getString("file")) ?: error("unreadable")
                    r.put("probe", "${item.width}x${item.height}${if (item.isDng) " dng" else ""}")
                    val look = PhotoLook(c.optDouble("squeeze", 1.0).toFloat(), c.optBoolean("vertical"), c.optString("lut").takeIf { it.isNotEmpty() }?.let { ids.getValue(it) },
                        c.optDouble("strength", 1.0).toFloat(), c.color(), c.optDouble("crop", 0.0).toFloat())
                    val res = PhotoExporter(ctx, settings, lm).export(item, look, c.choice("format", PhotoFormat.JPEG))
                    val uri = ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf("_id"), "_display_name=?", arrayOf(res.name), "_id DESC")!!.use { q ->
                        check(q.moveToFirst()) { "not in the gallery" }; android.content.ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, q.getLong(0)) }
                    val f = File(out, "photo-$name.${res.name.substringAfterLast('.')}")
                    ctx.contentResolver.openInputStream(uri)!!.use { s -> f.outputStream().use { s.copyTo(it) } }
                    ctx.contentResolver.delete(uri, null, null)
                    r.put("status", "ok").put("file", f.name).put("saved", res.name).put("w", res.width).put("h", res.height).put("note", res.note ?: "")
                } catch (e: Throwable) { r.put("status", "failed").put("why", why(e)) }
                r.put("secs", (System.nanoTime() - t0) / 1e9)
                w.println(r.toString()); w.flush()
            }
        }
        settings.preserveMeta = meta
    }
}
