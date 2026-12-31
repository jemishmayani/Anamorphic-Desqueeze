package com.desqueeze.app

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.effect.Presentation
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.effect.SingleColorLut
import androidx.media3.transformer.*
import androidx.media3.transformer.ExportResult as ExportResult_
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/** Settings an export uses, read once when it starts: changing Settings mid-batch can't change later clips. */
data class ExportConfig(val quality: Quality, val codec: Codec, val folder: String, val keepHdr: Boolean,
                        val tenBit: Boolean, val preserveMeta: Boolean) {
    companion object {
        fun of(s: Settings) = ExportConfig(s.quality, s.codec, s.folder, s.keepHdr, s.tenBit, s.preserveMeta)
    }
}

data class ExportJob(val video: VideoInfo, val squeeze: Float, val lutId: String?, val lutStrength: Float,
    /** Colour controls (after the LUT) and edge crop (fraction cut from each edge, scaled back to fill). */
    val color: ColorAdjust = ColorAdjust(), val crop: Float = 0f,
    val orientation: Orientation = Orientation.AUTO, val direction: Direction = Direction.AUTO,
    /** Start/end in ms, or null for the whole clip. */
    val trim: Pair<Long, Long>? = null,
    val format: OutFormat = OutFormat.ORIGINAL, val fill: Boolean = false, val res: OutRes = OutRes.AUTO,
    /** Settings snapshot taken when the export started; null reads the live Settings. */
    val cfg: ExportConfig? = null,
    /** The clip's LUT, loaded when the export started, so deleting it from the library mid-batch can't change this clip. */
    val lut: LutManager.CubeLut? = null) {
    val geo get() = geometry(video, squeeze, orientation, direction)
    val lengthMs get() = trim?.let { (a, b) -> b - a } ?: video.durationMs
}
data class ExportResult(val name: String, val width: Int, val height: Int, val note: String?)

/**
 * Pipeline: MediaCodec HW decode -> OpenGL ES (Presentation stretch = de-squeeze, optional 3D LUT)
 *           -> MediaCodec HW encode. Audio is passed through untouched (no re-encode) when possible; PCM becomes AAC.
 * Frames are streamed through GPU surfaces, so RAM use stays flat even for long 4K files.
 */
@OptIn(UnstableApi::class)
class Exporter(private val ctx: Context, private val settings: Settings, private val luts: LutManager) {

    private fun cfgOf(job: ExportJob) = job.cfg ?: ExportConfig.of(settings)

    /** Tagged: the picture is encoded in its own pixel grid (no stretch), so only the encoder's limits can shrink it. */
    fun taggedSize(g: Geometry, fps: Float, mime: String): Triple<Int, Int, String?> = fitToEncoder(g.dispW, g.dispH, mime, fps)

    fun targetSize(g: Geometry, fps: Float, mime: String, format: OutFormat = OutFormat.ORIGINAL, res: OutRes = OutRes.AUTO): Triple<Int, Int, String?> {
        val (w, h) = reencodeTarget(g, format, res)
        return fitToEncoder(w, h, mime, fps)
    }

    /** Bitrate Re-encode will request for this size (also used for size estimates). */
    fun bitrateFor(w: Int, h: Int, fps: Float, mime: String, quality: Quality = settings.quality): Long {
        val f = if (fps > 0) fps else 30f
        var bitrate = (w.toLong() * h * f * quality.bitsPerPixel).toLong()
        if (mime == MimeTypes.VIDEO_H264) bitrate = (bitrate * 1.5).toLong()
        val cap = maxOf(4_000_000L, minOf(DeviceCaps.maxBitrate(mime).toLong(), 200_000_000L))
        return bitrate.coerceIn(4_000_000L, cap)
    }

    /**
     * Shrinks (keeping shape) until a hardware encoder really accepts the size (alignment and width/height limits,
     * checked by the codec itself). Encoding isn't real-time, so the clip's frame rate only counts up to 60 fps; if no
     * size passes even that, sizes are checked without a frame rate. The last resort is only used when the encoder
     * confirms nothing at all, and says so.
     */
    fun fitToEncoder(w0: Int, h0: Int, mime: String, fps: Float, maxW: Int = Int.MAX_VALUE): Triple<Int, Int, String?> {
        val f = (if (fps > 0) fps.toDouble() else 30.0).coerceAtMost(60.0)
        if (w0 <= maxW && DeviceCaps.supports(mime, w0, h0, f)) return Triple(w0, h0, null)
        val s0 = minOf(1f, maxW.toFloat() / w0)
        val shape = w0.toDouble() / h0
        fun search(minS: Float, off: Double, ok: (Int, Int) -> Boolean): Pair<Int, Int>? {
            var s = s0
            while (s > minS) {
                // Exact (even) size first, so the shape is kept exactly (multiples of 16 turned 1080 into 1072);
                // then multiples of 16 for encoders that insist on them, where that changes the shape by no more than [off].
                for ((w, h) in listOf(even(w0 * s) to even(h0 * s), align16(w0 * s) to align16(h0 * s)))
                    if (w in 2..maxW && h >= 2 && kotlin.math.abs(w.toDouble() / h / shape - 1) <= off && ok(w, h)) return w to h
                s -= 0.005f
            }
            return null
        }
        // The largest size that keeps the shape; one that's off by up to 1% only when it's clearly larger.
        // (Any multiple of 16 used to do, which showed small exports up to 6% too wide.)
        val real: (Int, Int) -> Boolean = { w, h -> DeviceCaps.supports(mime, w, h, f) }
        val exact = search(0.2f, 0.004, real); val near = search(0.2f, 0.01, real)
        fun area(p: Pair<Int, Int>) = p.first.toLong() * p.second
        val fit = (if (exact != null && near != null) (if (area(exact) >= area(near) * 0.85) exact else near) else exact ?: near)
            ?: search(0.2f, 9.0, real) ?: search(0.05f, 9.0) { w, h -> DeviceCaps.supportsSize(mime, w, h) }
        if (fit != null) {
            val (w, h) = fit
            return Triple(w, h, if (w == w0 && h == h0) null else "Scaled to ${w}×${h} to fit this phone's encoder " +
                (if (kotlin.math.abs(w.toDouble() / h / shape - 1) <= 0.011) "(shape kept)." else "(it takes no size with exactly this shape)."))
        }
        val w = align16(w0 * 0.5f); val h = align16(h0 * 0.5f)
        return Triple(w, h, "This phone's encoder didn't confirm any size for this clip, so ${w}×${h} was tried.")
    }

    private data class Attempt(val mime: String, val w: Int, val h: Int, val note: String?)

    /** A finished encode: the saved file's real name, how long the encode itself took (not the gallery copy), and how PCM sound was converted. */
    private class Done(val name: String, val encodeSecs: Double, val soundNote: String?)

    /** Said when the file has a sound track that neither Android nor the app recognises, so the export came out silent. */
    private fun unheard(job: ExportJob): String? {
        if (job.video.hasAudio) return null
        val sound = runCatching {
            ctx.contentResolver.openFileDescriptor(job.video.uri, "r")?.let { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).channel.use { FootageAnalyzer.trackHandlers(it) }
            }
        }.getOrNull().orEmpty().any { it == "soun" }
        return if (sound) "This clip's sound is in a format this phone doesn't recognise, so it may be missing here. Lossless keeps it." else null
    }

    private fun noDecoder(sound: String) = "The sound ($sound) couldn't be kept: this phone has no decoder for it, and an MP4 can't carry it as it is. Lossless keeps it."

    /** Checks the calling coroutine's job, for blocking loops that can't suspend. */
    private suspend fun cancelFlag(): () -> Boolean {
        val j = currentCoroutineContext()[Job]
        return { j?.isActive == false }
    }

    /**
     * Tries the best settings first, then progressively safer ones if the encoder refuses.
     * [interruptible]: a failure that looks like another app taking the phone's video hardware (e.g. a video playing in
     * a floating window) is reported as [Interrupted] instead of falling back to a smaller size, another codec or 8-bit.
     * The caller then waits and runs the clip again with the same settings.
     */
    suspend fun export(job0: ExportJob, onProgress0: (Int) -> Unit, tagged: Boolean = false, interruptible: Boolean = false): ExportResult =
        // Planning reads the codec list and LUTs; none of that belongs on the main thread.
        withContext(Dispatchers.Default) { exportOn(job0, onProgress0, tagged, interruptible) }

    private suspend fun exportOn(job0: ExportJob, onProgress0: (Int) -> Unit, tagged: Boolean, interruptible: Boolean): ExportResult {
        val maxP = AtomicInteger(0)   // furthest progress of the current attempt, for the log
        val onProgress: (Int) -> Unit = { p -> maxP.accumulateAndGet(p) { a, b -> maxOf(a, b) }; onProgress0(p) }
        // Only codec errors that look like a reclaimed codec are interruptions; any other failure falls back as usual.
        fun midRun(e: Throwable): Boolean = interruptible && Interrupted.looksLikeInterruption(e)
        val cfg = cfgOf(job0)
        // Tagged never reframes: formats need the picture stretched into a new frame.
        val job = (if (tagged) job0.copy(format = OutFormat.ORIGINAL, fill = false, res = OutRes.AUTO) else job0).copy(cfg = cfg)
        if (!withContext(Dispatchers.IO) { seesPicture(ctx, job.video.uri) }) throw IllegalStateException(
            "This phone can't read ${job.video.codec} video, so it can't be re-encoded here. Lossless works: it copies the picture as it is.")
        val hevcOk = hasEncoder(MimeTypes.VIDEO_H265)
        val first = if (cfg.codec == Codec.HEVC && hevcOk) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
        val other = if (first == MimeTypes.VIDEO_H265) MimeTypes.VIDEO_H264 else if (hevcOk) MimeTypes.VIDEO_H265 else null
        val g = job.geo
        val (w0, h0) = if (tagged) g.dispW to g.dispH else reencodeTarget(g, job.format, job.res); val fps = job.video.fps
        fun pixels(a: Attempt) = a.w.toLong() * a.h * (job.lengthMs / 1000.0 * (if (fps > 0) fps else 30f))

        val attempts = mutableListOf<Attempt>()
        fun add(mime: String, maxW: Int, extra: String?) {
            val (w, h, n) = fitToEncoder(w0, h0, mime, fps, maxW)
            if (attempts.none { it.mime == mime && it.w == w && it.h == h })
                attempts += Attempt(mime, w, h, listOfNotNull(n, extra).joinToString(" ").ifEmpty { null })
        }
        add(first, Int.MAX_VALUE, if (first == MimeTypes.VIDEO_H264 && cfg.codec == Codec.HEVC) "No HEVC encoder; used H.264." else null)
        add(first, 3840, null)
        if (other != null) add(other, 3840, "Saved as ${if (other == MimeTypes.VIDEO_H265) "HEVC" else "H.264"} because the first encoder refused.")
        add(MimeTypes.VIDEO_H264, 1920, "Saved at reduced size because larger sizes were refused by this phone.")

        var lastError: ExportFailure? = null
        Diag.step("Re-encode plan: " + attempts.joinToString { "${it.mime.removePrefix("video/")} ${it.w}x${it.h}" })

        // 10-bit clips (log, normal 10-bit, and HLG / HDR10 when Keep HDR is on): our own 10-bit pipeline first, at the best HEVC size.
        // Anything it can't do falls through to the regular export below, which is 8-bit for these clips.
        var tenBitNote: String? = null
        val a10 = if (TenBitPipeline.appliesTo(job.video, cfg)) attempts.firstOrNull { it.mime == MimeTypes.VIDEO_H265 } else null
        // The 10-bit pipeline copies audio as-is and converts PCM to AAC. Other audio that an MP4 can't carry (e.g. AC-3)
        // would be lost there, while the regular export converts what the phone can decode. Keeping the sound wins.
        val audioProblem = if (a10 != null) withContext(Dispatchers.IO) { TenBitPipeline.audioProblem(ctx, job.video.uri) } else null
        // Sound this phone has no decoder for is lost either way: then 10-bit costs nothing.
        val soundLost = audioProblem != null && withContext(Dispatchers.IO) { !TenBitPipeline.soundDecodable(ctx, job.video.uri) }
        if (a10 != null && audioProblem != null && !soundLost) {
            Diag.step("10-bit skipped: $audioProblem audio can't be muxed into MP4")
            tenBitNote = "Saved in 8-bit so the sound is kept: this clip's $audioProblem audio can't go into a 10-bit MP4 on this phone, " +
                "and the 8-bit export converts it to AAC. Lossless keeps both 10-bit and the original audio."
        } else if (a10 != null) {
            val a = a10
            val tmp = File(ctx.cacheDir, "export10_${System.nanoTime()}.mp4")
            try {
                maxP.set(0)
                val t0 = System.nanoTime()
                // Only the pipeline is allowed to fall back to 8-bit; saving below reports its own errors.
                val rep: TenBitPipeline.Report? = try {
                    Diag.step("10-bit: start ${a.w}x${a.h}")
                    encodeTenBit(job, a, tmp, onProgress)
                } catch (e: CancellationException) { throw e
                } catch (e: Throwable) {   // includes running out of memory: the regular export uses far less
                    val why = (e.message ?: e.javaClass.simpleName).replace("\n", " ").take(160)
                    Diag.step("10-bit failed at ${maxP.get()}%: $why")
                    if (midRun(e)) throw Interrupted(e)
                    if (MediaSave.isFull(ctx, e)) throw MediaSave.StorageFull(e)
                    tenBitNote = "10-bit export didn't work on this phone ($why), so this clip was saved in 8-bit. You can turn 10-bit off in Settings."
                    onProgress(0)
                    null
                }
                if (rep != null) {
                    val secs = (System.nanoTime() - t0) / 1e9
                    val cancelled = cancelFlag()
                    // Asked to keep HDR, an encoder can still label its file as normal video: say that, not "kept as HLG".
                    val asked = job.video.footage.transfer?.takeIf { cfg.keepHdr && (it == 16 || it == 18) }
                    val label = if (asked == null) null else withContext(Dispatchers.IO) { runCatching { java.io.FileInputStream(tmp).channel.use { FootageAnalyzer.analyze(it).transfer } }.getOrNull() }
                    val mislabelled = asked != null && label != null && label != asked
                    val name = withContext(Dispatchers.IO) { saveOutput(tmp, job, tagged, cancelled) }
                    Diag.step("Saved")
                    Speed.recordEncode(ctx, pixels(a), secs)
                    val main10 = rep.profile == null || rep.profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                        rep.profile == android.media.MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10
                    return ExportResult(name, a.w, a.h, listOfNotNull(
                        if (tagged) taggedNote(job, a) else null,
                        if (main10) "10-bit HEVC (Main 10)" + (if (mislabelled) ", but this phone's encoder labelled it as normal video, so players will show it pale. Lossless keeps it as ${job.video.footage.hdr}."
                            else job.video.footage.hdr?.takeIf { cfg.keepHdr }?.let { ", kept as $it." } ?: ".") else "Encoded with the 10-bit pipeline, but the encoder reported profile ${rep.profile}.",
                        if (!rep.yuvSampling) "This phone's graphics driver converted the colours itself, which may limit precision to 8-bit." else null,
                        rep.audioNote, unheard(job),
                        rep.audioDropped?.let { if (soundLost) noDecoder(it) else "The audio ($it) couldn't be kept: an MP4 can't carry it on this phone. Turn 10-bit off in Settings to have it converted to AAC, or use Lossless." },
                        a.note).joinToString(" "))
                }
            } finally { tmp.delete() }
        }
        // PCM sound goes through the app's own converter; if that fails, Media3's gets a try before giving up.
        var ownSound = withContext(Dispatchers.IO) { PcmToAac.probe(ctx, job.video.uri) != null }
        // Our own stretch step; if this phone's graphics can't run it, the same size gets Media3's before anything smaller is tried.
        var sharp = true
        // Sound the phone can't decode, and HDR its graphics can't read, end in a note instead of a failed export.
        var silent = false; var sdrByDecoder = false
        // One frame at a time from the decoder. Android 10's decoders dropped frames near the start of every export when more
        // were on their way; newer ones are only slowed down like this if their export comes out short.
        var oneByOne = android.os.Build.VERSION.SDK_INT < 31
        val queue = ArrayDeque(attempts.withIndex().toList())
        while (queue.isNotEmpty()) {
            val (i, a) = queue.first()
            try {
                maxP.set(0)
                Diag.step("Attempt ${i + 1}: ${a.mime} ${a.w}x${a.h}")
                val done = runOnce(job, a, onProgress, tagged, ownSound, sharp, silent, sdrByDecoder, oneByOne)
                Speed.recordEncode(ctx, pixels(a), done.encodeSecs)
                return ExportResult(done.name, a.w, a.h,
                    listOfNotNull(if (tagged) taggedNote(job, a) else null, tenBitNote, a.note, done.soundNote,
                        if (silent) noDecoder(job.video.audio?.substringBefore(',') ?: "unknown format") else null,
                        if (sdrByDecoder) "This phone's graphics can't work on HDR video, so this was saved as normal video (SDR). Lossless keeps the HDR." else null,
                        unheard(job), if (i > 0) "First choice failed (${lastError?.code}); retried automatically." else null)
                        .joinToString(" ").ifEmpty { null })
            } catch (e: FramesLost) {
                Diag.step("${e.count} frames missing from the export; once more, one frame at a time")
                oneByOne = true; onProgress(0)
            } catch (e: ExportFailure) {
                Diag.step("Attempt ${i + 1} failed at ${maxP.get()}%: ${e.message?.replace("\n", " ")}")
                lastError = e
                if (midRun(e)) throw Interrupted(e)
                if (ownSound && e.soundFailed) { ownSound = false; onProgress(0); continue }
                if (!silent && !ownSound && e.soundUndecodable) { silent = true; onProgress(0); continue }
                if (sharp && e.pictureFailed) { sharp = false; onProgress(0); continue }
                if (!sdrByDecoder && e.pictureFailed && job.video.isHdr && android.os.Build.VERSION.SDK_INT >= 31) { sdrByDecoder = true; onProgress(0); continue }
                if (sdrByDecoder) throw IllegalStateException("This phone can't re-encode HDR video: neither its graphics nor its decoder can work on it. Lossless works, and keeps the HDR.", e)
                if (!e.retriable) throw e
                queue.removeFirst()
                onProgress(0)
            }
        }
        throw lastError ?: Exception("Export failed")
    }

    /** Lossless: copy the file and tag it with the pixel aspect ratio. No re-encoding at all. */
    suspend fun exportLossless(job: ExportJob, onProgress: (Int) -> Unit): ExportResult = withContext(Dispatchers.IO) {
        val cfg = cfgOf(job)
        val cancelled = cancelFlag()
        val ext = job.video.name.substringAfterLast('.', "mp4").lowercase().let { if (it == "mov") "mov" else "mp4" }
        val name = outName(job.copy(format = OutFormat.ORIGINAL)).removeSuffix(".mp4") + ".$ext" // formats need Re-encode
        Diag.step("Lossless: start, output $name")
        val g = job.geo; val t0 = System.nanoTime()
        // Trim first (copying the compressed samples, no re-encode), then tag the result.
        var trimmed: LosslessTrim.Result? = null; var cutShort = false
        val saved = try {
            val src = job.trim?.let { (a, b) ->
                Diag.step("Lossless trim ${a}..${b} ms")
                val t = LosslessTrim.trim(ctx, job.video.uri, ((job.video.rotation % 360) + 360) % 360, a, b, cancelled) { p -> onProgress(p / 2) }
                trimmed = t
                Uri.fromFile(t.file)
            } ?: job.video.uri
            val half = if (trimmed != null) 50 else 0
            // An untrimmed copy keeps the file's own metadata; a trimmed one is rebuilt, so date and location are written back.
            val meta = sourceMeta(job, cfg)
            var whole = true
            saveStream(cfg, if (trimmed != null) name.removeSuffix(".$ext") + ".mp4" else name,
                if (trimmed == null && ext == "mov") "video/quicktime" else "video/mp4", meta?.takenMs) { out ->
                whole = PaspWriter.write(ctx, src, out, job.squeeze, g.storedHorizontal,
                    if (g.extraRotation != 0) g.rotation else null, if (trimmed != null) meta?.header else null, evenTimes = trimmed != null, cancelled) { p -> onProgress(half + p * (100 - half) / 100) }
            }.also { cutShort = !whole }
        } finally { trimmed?.file?.delete() }
        Speed.recordCopy(ctx, job.video.sizeBytes * job.lengthMs / maxOf(1L, job.video.durationMs), (System.nanoTime() - t0) / 1e9)
        Diag.step("Lossless: done")
        val (a0, b0) = PaspWriter.ratio(job.squeeze)
        val (hs, vs) = if (g.storedHorizontal) a0 to b0 else b0 to a0
        val t = trimmed
        ExportResult(saved.name, g.dispW, g.dispH,
            "Lossless: original pixels kept, tagged $hs:$vs pixel aspect" + (if (g.extraRotation != 0) ", shown rotated ${g.rotation}°" else "") +
                ". Displays as ${g.outW}×${g.outH}." +
                (if (t != null) " Trimmed ${fmtDuration(t.actualStartMs)}–${fmtDuration(t.actualEndMs)} (starts on the nearest keyframe)." else "") +
                (t?.notes?.takeIf { it.isNotEmpty() }?.joinToString(" ", prefix = " ") ?: "") +
                (if (!saved.inGallery) " Your gallery may not list it, because this phone doesn't know the format: it's in Movies/${cfg.folder}." else "") +
                (if (cutShort) " The original file ends before it should (it may be only partly copied), and so does this copy." else ""))
    }

    private fun outName(job: ExportJob, tagged: Boolean = false) =
        // Locale.ROOT: a decimal comma ("1,33") must never end up in file names.
        "${job.video.name.substringBeforeLast('.')}_DESQUEEZED_${String.format(Locale.ROOT, "%.2f", job.squeeze).trimEnd('0').trimEnd('.')}X" +
            job.format.suffix + (if (tagged) "_TAGGED" else "") + (if (job.trim != null) "_TRIM" else "") + ".mp4"

    private fun taggedNote(job: ExportJob, a: Attempt): String {
        val g = job.geo
        val (p, q) = PaspWriter.ratio(job.squeeze)
        val (hs, vs) = if (g.vertical) q to p else p to q
        return "Tagged: ${a.w}×${a.h} pixels with a $hs:$vs pixel aspect tag, shown ${g.ratioLabel()} in editors and VLC. " +
            "Some phone galleries and social apps ignore the tag and show it squeezed; use Re-encode for those."
    }

    /** The source's recording date and location, when "Keep recording date & location" is on and the file has them. */
    private class SourceMeta(val header: PaspWriter.Meta, val takenMs: Long?)
    private fun sourceMeta(job: ExportJob, cfg: ExportConfig): SourceMeta? {
        if (!cfg.preserveMeta) return null
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, job.video.uri)
            val date = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE)
            val loc = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_LOCATION)
                ?.trim()?.takeIf { Regex("^[+-]\\d+(\\.\\d+)?[+-]\\d+(\\.\\d+)?.*").matches(it) }
                ?.let { if (it.endsWith("/")) it else "$it/" }
            // A trimmed export starts later than the recording did.
            val startMs = parseMp4Date(date)?.let { it + (job.trim?.first ?: 0L) }
            if (startMs == null && loc == null) null
            else SourceMeta(PaspWriter.Meta(startMs?.let { it / 1000 + MP4_EPOCH_OFFSET }, loc), startMs)
        } catch (_: Exception) { null } finally { runCatching { mmr.release() } }
    }

    /**
     * Re-encoded file into the gallery, with the source's date and location, and (Tagged) the pixel-aspect tag.
     * Returns the saved file's real name. [tmp] is always deleted.
     */
    private fun saveOutput(tmp: File, job: ExportJob, tagged: Boolean, cancelled: () -> Boolean): String {
        val cfg = cfgOf(job)
        try {
            val meta = sourceMeta(job, cfg)
            if (!tagged) {
                if (meta == null) return saveStream(cfg, outName(job), "video/mp4", null) { out ->
                    tmp.inputStream().use { MediaSave.copy(it, out, cancelled) }
                }.name
                Diag.step("Writing recording date/location")
                return saveStream(cfg, outName(job), "video/mp4", meta.takenMs) { out ->
                    PaspWriter.write(ctx, Uri.fromFile(tmp), out, null, meta = meta.header, evenTimes = true, cancelled = cancelled) { }
                }.name
            }
            // Our pipelines bake rotation into the pixels; still read it back, so the tag goes on the right stored axis.
            val rot = android.media.MediaMetadataRetriever().run {
                try { setDataSource(tmp.absolutePath); extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0 }
                catch (_: Exception) { 0 } finally { release() }
            }
            val storedHorizontal = (!job.geo.vertical) != (rot % 180 != 0)
            Diag.step("Tagging: squeeze ${job.squeeze}, stored ${if (storedHorizontal) "horizontal" else "vertical"}, rotation $rot")
            return saveStream(cfg, outName(job, true), "video/mp4", meta?.takenMs) { out ->
                PaspWriter.write(ctx, Uri.fromFile(tmp), out, job.squeeze, storedHorizontal, null, meta?.header, evenTimes = true, cancelled = cancelled) { }
            }.name
        } finally { tmp.delete() }
    }

    private suspend fun runOnce(job: ExportJob, a: Attempt, onProgress: (Int) -> Unit, tagged: Boolean, ownSound: Boolean, sharp: Boolean,
                                silent: Boolean, sdrByDecoder: Boolean, oneByOne: Boolean): Done {
        val cfg = cfgOf(job)
        val effects = mutableListOf<Effect>()
        val g = job.geo
        // The de-squeezed size: the output itself, or for a format one that still covers the target.
        val k = if (job.format == OutFormat.ORIGINAL) 1f else maxOf(a.w.toFloat() / g.outW, a.h.toFloat() / g.outH).coerceAtMost(1f)
        val pw = if (job.format == OutFormat.ORIGINAL) a.w else even(g.outW * k); val ph = if (job.format == OutFormat.ORIGINAL) a.h else even(g.outH * k)
        val hdr = job.video.isHdr && cfg.keepHdr && !sdrByDecoder; val pq = job.video.footage.transfer == 16
        // LUT at its strength and the colour controls, as one cube (the same one the preview shows).
        val look = lookCube(job)
        // Our own step stretches sharper than Media3's (and can put a look on HDR). Not for a picture that keeps its size, or
        // for shrinking a lot, where the plain one does as well.
        val keep = 1f - 2f * job.crop.coerceIn(0f, 0.4f)
        val ownStep = sharp && (pw > g.dispW * keep * 1.001f || ph > g.dispH * keep * 1.001f) && pw * 2 >= g.dispW * keep && ph * 2 >= g.dispH * keep
        // Edge crop first (same fraction from every edge, so the shape is kept); the sizes below scale it back up.
        if (job.crop > 0f && !ownStep) { val c = (job.crop * 2f).coerceAtMost(0.8f); effects += Crop(-1f + c, 1f - c, -1f + c, 1f - c) }
        val extra = job.geo.extraRotation
        // Media3 rotates counter-clockwise; metadata rotation is clockwise.
        if (extra != 0) effects += ScaleAndRotateTransformation.Builder().setRotationDegrees((360 - extra).toFloat()).build()
        effects += if (ownStep) PictureEffect(if (hdr) look else null, pq, pw, ph, job.crop)
                   else Presentation.createForWidthAndHeight(pw, ph, Presentation.LAYOUT_STRETCH_TO_FIT)
        // A format: then fit (bars) or fill (crop) into its frame.
        if (job.format != OutFormat.ORIGINAL) effects += Presentation.createForWidthAndHeight(a.w, a.h,
            if (job.fill) Presentation.LAYOUT_SCALE_TO_FIT_WITH_CROP else Presentation.LAYOUT_SCALE_TO_FIT)
        // Media3's own LUT effect can't work on a picture that stays HDR.
        if (look != null) {
            if (!hdr) effects += SingleColorLut.createFromCube(look.toArgbCube(1f)) else if (!ownStep) effects += PictureEffect(look, pq)
        }

        // Never more than the encoder says it can do (some refuse to start otherwise).
        val bitrate = bitrateFor(a.w, a.h, job.video.fps, a.mime, cfg.quality)

        val tmp = File(ctx.cacheDir, "export_${System.nanoTime()}.mp4")
        try {
            val isHdr = job.video.isHdr
            val media = MediaItem.Builder().setUri(job.video.uri).apply {
                job.trim?.let { (a, b) ->
                    setClippingConfiguration(MediaItem.ClippingConfiguration.Builder().setStartPositionMs(a).setEndPositionMs(b).build())
                }
            }.build()
            val item = EditedMediaItem.Builder(media).setEffects(Effects(listOf(), effects)).setRemoveAudio(ownSound || silent).build()
            // This builder keeps whatever tracks the clip has; naming the tracks up front would add silence to a clip without sound.
            @Suppress("DEPRECATION")
            val composition = Composition.Builder(EditedMediaItemSequence.Builder(item).build())
                .setHdrMode(if (hdr) Composition.HDR_MODE_KEEP_HDR
                            else if (sdrByDecoder) Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
                            else Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
                .build()

            var soundNote: String? = null
            val muxers = FrameworkMuxer.Factory()
            val t0 = System.nanoTime()
            suspendCancellableCoroutine<Unit> { cont ->
                val main = Handler(Looper.getMainLooper())
                main.post {
                    val encoderFactory = DefaultEncoderFactory.Builder(ctx)
                        .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate.toInt()).build())
                        .setEnableFallback(true).build()
                    lateinit var poll: Runnable
                    val t = Transformer.Builder(ctx)
                        .setVideoMimeType(a.mime)
                        .setEncoderFactory(encoderFactory)
                        .apply { if (oneByOne) setAssetLoaderFactory(DefaultAssetLoaderFactory(ctx, OneFrameDecoders(DefaultDecoderFactory.Builder(ctx).build()), Clock.DEFAULT, null)) }
                        // Android's own muxer, as before. Media3's newer default would copy PCM sound into the MP4 as it is,
                        // and most phones and apps can't play that; with this one it's converted to AAC.
                        .setMuxerFactory(if (!ownSound) muxers else PcmMuxer.Factory(ctx, job.video.uri, (job.trim?.first ?: 0L) * 1000,
                            job.trim?.second?.let { it * 1000 } ?: Long.MAX_VALUE, muxers) { soundNote = it })
                        // Otherwise Media3 reports each export to Android's own diagnostics.
                        .setUsePlatformDiagnostics(false)
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(c: Composition, r: ExportResult_) { main.removeCallbacks(poll); if (cont.isActive) cont.resume(Unit) }
                            override fun onError(c: Composition, r: ExportResult_, e: ExportException) {
                                main.removeCallbacks(poll)
                                // On a full phone smaller tries would only fill it up again: that ends the export, and says so.
                                val full = MediaSave.isFull(ctx, e); tmp.delete()
                                if (cont.isActive) cont.resumeWithException(if (full) MediaSave.StorageFull(e) else ExportFailure(e, a, bitrate))
                            }
                        }).build()
                    val holder = ProgressHolder()
                    poll = Runnable {
                        if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) onProgress(holder.progress)
                        main.postDelayed(poll, 300)
                    }
                    // Cancelled before anything was written, Android's muxer refuses to stop, and Media3 passes that on as a crash.
                    cont.invokeOnCancellation { main.post { runCatching { t.cancel() }.onFailure { Diag.step("Cancel: ${it.message}") }; main.removeCallbacks(poll); tmp.delete() } }
                    Diag.step("Transformer start: ${bitrate / 1_000_000} Mbps, hdr=$isHdr")
                    t.start(composition, tmp.absolutePath)
                    main.post(poll)
                }
            }
            val secs = (System.nanoTime() - t0) / 1e9
            onProgress(100)
            val lost = withContext(Dispatchers.IO) { framesLost(job, tmp) }
            if (lost > 1) { if (!oneByOne) throw FramesLost(lost) else Diag.step("$lost fewer frames than the clip's header lists") }
            Diag.step("Encoded; saving to gallery")
            val cancelled = cancelFlag()
            val name = withContext(Dispatchers.IO) { saveOutput(tmp, job, tagged, cancelled) }
            Diag.step("Saved")
            return Done(name, secs, soundNote)
        } finally { tmp.delete() }
    }

    private class FramesLost(val count: Int) : Exception("$count frames missing")

    /** How many frames [out] has fewer than the clip, or than the first seconds of the trimmed part. */
    private fun framesLost(job: ExportJob, out: File): Int = runCatching {
        fun listed(set: (android.media.MediaMetadataRetriever) -> Unit): Int { val m = android.media.MediaMetadataRetriever()
            return try { set(m); m.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toIntOrNull() ?: 0 } finally { m.release() } }
        val trim = job.trim
        if (trim == null) {
            val a = listed { it.setDataSource(ctx, job.video.uri) }; val b = listed { it.setDataSource(out.absolutePath) }
            if (a > 0 && b > 0) return@runCatching a - b
        }
        val from = (trim?.first ?: 0L) * 1000; val to = minOf(from + 2_000_000, trim?.second?.times(1000) ?: Long.MAX_VALUE)
        framesBetween(job.video.uri, from, to) - framesBetween(android.net.Uri.fromFile(out), 0, to - from)
    }.getOrDefault(0)

    private fun framesBetween(uri: android.net.Uri, from: Long, to: Long): Int {
        val ex = android.media.MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            val t = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return 0
            ex.selectTrack(t); ex.seekTo(from, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var n = 0
            // Frames are stored in decoding order: the last ones before [to] can come a little after the first one past it.
            while (ex.sampleTime in 0..(to + 400_000)) { if (ex.sampleTime in from until to) n++; if (!ex.advance()) break }
            return n
        } finally { ex.release() }
    }

    /** Media3's decoders, asked for one frame at a time (see oneByOne in [export]). */
    private class OneFrameDecoders(private val real: androidx.media3.transformer.Codec.DecoderFactory) : androidx.media3.transformer.Codec.DecoderFactory by real {
        override fun createForVideoDecoding(format: androidx.media3.common.Format, outputSurface: android.view.Surface, requestSdrToneMapping: Boolean,
                                            logSessionId: android.media.metrics.LogSessionId?): androidx.media3.transformer.Codec {
            val c = real.createForVideoDecoding(format, outputSurface, requestSdrToneMapping, logSessionId)
            return object : androidx.media3.transformer.Codec by c { override fun getMaxPendingFrameCount() = 1 }
        }
    }

    /** 10-bit pipeline (see [TenBitPipeline]) into [tmp]. Saving is left to the caller, so only pipeline failures fall back to 8-bit. */
    private suspend fun encodeTenBit(job: ExportJob, a: Attempt, tmp: File, onProgress: (Int) -> Unit): TenBitPipeline.Report {
        val cfg = cfgOf(job)
        val lut = withContext(Dispatchers.IO) { lookCube(job) }
        val spec = TenBitPipeline.Spec(job.video, job.geo, a.w, a.h, job.format, job.fill, job.trim, lut, 1f,
            bitrateFor(a.w, a.h, job.video.fps, MimeTypes.VIDEO_H265, cfg.quality), job.crop, keepHdr = job.video.isHdr && cfg.keepHdr)
        val rep = withContext(Dispatchers.IO) {
            val scope = this
            val pipe = TenBitPipeline(ctx).apply { isCancelled = { !scope.isActive } }
            var last = -1
            pipe.run(spec, tmp) { p -> if (p != last) { last = p; onProgress(p) } }
        }
        Diag.step("10-bit: encoded with ${rep.encoder}, YUV sampling=${rep.yuvSampling}, profile=${rep.profile}, ${spec.bitrate / 1_000_000} Mbps" +
            (rep.audioDropped?.let { ", audio dropped ($it)" } ?: "") + "; saving")
        return rep
    }

    /** LUT (at its strength) + colour controls as one cube; null when the clip has neither. */
    private fun lookCube(job: ExportJob): LutManager.CubeLut? {
        val id = job.lutId
        val lut = if (id == null || job.lutStrength <= 0f) null else job.lut ?: loadLut(id)
        return LookBuilder.build(lut, job.lutStrength, job.color)
    }

    /**
     * A clip's LUT for exporting. A LUT deleted from the library is a clear error for that clip, never a silent export
     * without it. Blocking (reads the file the first time); call off the main thread.
     */
    fun loadLut(id: String): LutManager.CubeLut = try { luts.load(id) } catch (e: java.io.FileNotFoundException) {
        throw IllegalStateException("This clip's LUT is no longer in your LUT library, so the clip wasn't exported. " +
            "Pick a LUT again (or No LUT) and export it again.", e)
    }

    /** Carries the real cause so the user (and we) can see exactly what the phone rejected. */
    private class ExportFailure(e: ExportException, a: Attempt, bitrate: Long) : Exception(
        friendly(e) + "\nDetails: ${e.errorCodeName} at ${a.w}×${a.h} " +
            "${if (a.mime == MimeTypes.VIDEO_H265) "HEVC" else "H.264"}, ${bitrate / 1_000_000} Mbps" +
            rootCause(e)?.let { " – $it" }.orEmpty(), e,
    ) {
        val code: String = e.errorCodeName
        /** The PCM converter gave up, not the picture or the storage. */
        val soundFailed = generateSequence<Throwable>(e) { it.cause }.take(8).any { it is PcmMuxer.SoundFailed }
        /** The clip's sound, not its picture, is in a format the phone has no decoder for. */
        val soundUndecodable = e.codecInfo?.let { !it.isVideo && it.isDecoder } == true
        val pictureFailed = e.errorCode == ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED
        val retriable = e.errorCode in setOf(
            ExportException.ERROR_CODE_ENCODER_INIT_FAILED, ExportException.ERROR_CODE_ENCODING_FAILED,
            ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED, ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED,
        )
    }

    /** Copies into Movies/<folder> via MediaStore (original never touched); returns where it landed and its real name. */
    private fun saveStream(cfg: ExportConfig, name: String, mime: String, takenMs: Long?, write: (java.io.OutputStream) -> Unit): MediaSave.Saved =
        MediaSave.save(ctx, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_MOVIES + "/" + cfg.folder, name, mime, takenMs, write)
            .also { lastSaved = it.uri }

    /** The most recently saved output (exports run one at a time), for "Play" after exporting. */
    @Volatile var lastSaved: android.net.Uri? = null

    companion object {
        /** Seconds between 1904-01-01 (MP4 time zero) and 1970-01-01. */
        const val MP4_EPOCH_OFFSET = 2_082_844_800L

        /** MediaMetadataRetriever's date ("20261007T030048.000Z"), in Unix ms; null when missing or the 1904/1970 placeholder. */
        fun parseMp4Date(s: String?): Long? {
            if (s.isNullOrBlank()) return null
            for (pattern in listOf("yyyyMMdd'T'HHmmss.SSS'Z'", "yyyyMMdd'T'HHmmss'Z'", "yyyyMMdd'T'HHmmss")) {
                val f = java.text.SimpleDateFormat(pattern, java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC"); isLenient = false }
                val t = runCatching { f.parse(s.trim())?.time }.getOrNull() ?: continue
                return t.takeIf { it > 31_536_000_000L }   // after 1971
            }
            return null
        }

        fun even(f: Float) = (f.roundToInt() / 2) * 2
        fun align16(f: Float) = maxOf(16, (f.toInt() / 16) * 16)
        fun hasEncoder(mime: String) = DeviceCaps.infos
            .any { it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, true) } }

        /**
         * Whether Android finds the clip's picture. For a format it doesn't know (ProRes on most phones) Media3 would export
         * the sound alone and call it done.
         */
        fun seesPicture(ctx: Context, uri: android.net.Uri): Boolean {
            val ex = android.media.MediaExtractor()
            return try {
                ex.setDataSource(ctx, uri, null)
                ex.trackCount == 0 || (0 until ex.trackCount).any { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            } catch (_: Exception) { true   // the export itself says what's wrong
            } finally { ex.release() }
        }

        /** Removes temp files a killed export left in the cache (see [MediaSave.sweepTemp]); call off the main thread at startup. */
        fun sweepTemp(ctx: Context) = MediaSave.sweepTemp(ctx)
    }
}

/** The encode stopped part-way because something outside the app took the video hardware; worth running again. */
class Interrupted(cause: Throwable) : Exception("Interrupted: " + (cause.message ?: cause.javaClass.simpleName), cause) {
    companion object {
        /** Codec errors Android raises when another app reclaims the hardware codec. */
        fun looksLikeInterruption(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(8).any { t ->
            (t is android.media.MediaCodec.CodecException && (t.isTransient || t.isRecoverable ||
                (android.os.Build.VERSION.SDK_INT >= 23 && t.errorCode == android.media.MediaCodec.CodecException.ERROR_RECLAIMED) ||
                (android.os.Build.VERSION.SDK_INT >= 23 && t.errorCode == android.media.MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE))) ||
                (t.message?.contains("reclaim", ignoreCase = true) == true) ||
                (t.message?.contains("insufficient resource", ignoreCase = true) == true)
        }
    }
}

private fun friendly(e: ExportException): String = when (e.errorCode) {
    ExportException.ERROR_CODE_ENCODER_INIT_FAILED, ExportException.ERROR_CODE_ENCODING_FORMAT_UNSUPPORTED ->
        "This phone's encoder refused the output size or format, even after automatic retries."
    ExportException.ERROR_CODE_DECODER_INIT_FAILED, ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ->
        "This phone can't decode this video (codec or 10-bit not supported in hardware)."
    ExportException.ERROR_CODE_IO_FILE_NOT_FOUND -> "Source file not found."
    else -> if (generateSequence<Throwable>(e) { it.cause }.take(8).any { it is java.io.EOFException }) CUT_SHORT else "Export failed: ${e.errorCodeName}" + (e.message?.let { " – $it" } ?: "")
}

private const val CUT_SHORT = "This clip ends before it should: the file is damaged, or it was only partly copied. Try copying it from the camera again."

private fun rootCause(e: Throwable): String? {
    var c: Throwable? = e.cause; var last: Throwable? = null
    while (c != null && c !== last) { last = c; c = c.cause }
    return last?.let { (it.javaClass.simpleName + ": " + (it.message ?: "")).take(220) }
}
