package com.desqueeze.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.cancellation.CancellationException

/**
 * Cuts a clip without re-encoding: the compressed video and audio samples are copied as-is into a new
 * MP4. Video can only start on a keyframe, so the cut starts at the keyframe at or before [startMs]
 * (usually within a second); it ends shortly after [endMs] so the last frames still decode correctly.
 * Only the first video and audio track are kept; [Result.notes] says what else the source had.
 * PCM sound, which an MP4 can't hold, is converted to AAC; the picture is still copied untouched.
 */
object LosslessTrim {
    /** [notes]: tracks the rebuilt file couldn't keep (extra audio, timecode, metadata, audio an MP4 can't carry). */
    data class Result(val file: File, val actualStartMs: Long, val actualEndMs: Long, val notes: List<String> = emptyList())

    /** [cancelled] is checked between samples; true deletes the partial file and throws [CancellationException]. */
    fun trim(ctx: Context, src: Uri, rotation: Int, startMs: Long, endMs: Long, cancelled: () -> Boolean = { false },
             onProgress: (Int) -> Unit): Result {
        val out = File(ctx.cacheDir, "trim_${System.nanoTime()}.mp4")
        val video = MediaExtractor(); val audio = MediaExtractor()
        var muxer: MediaMuxer? = null; var pcm: PcmToAac? = null
        try {
            try { video.setDataSource(ctx, src, null); audio.setDataSource(ctx, src, null) } catch (e: java.io.IOException) {
                throw java.io.IOException("Android can't open this file to cut it, so only Lossless without a trim works for it on this phone.", e) }
            var vTrack = -1; var aTrack = -1; var videos = 0; var audios = 0; var others = 0
            for (i in 0 until video.trackCount) {
                val m = video.getTrackFormat(i).getString(MediaFormat.KEY_MIME)
                when {
                    m == null -> others++
                    m.startsWith("video/") -> { videos++; if (vTrack < 0) vTrack = i }
                    m.startsWith("audio/") -> { audios++; if (aTrack < 0) aTrack = i }
                    else -> others++
                }
            }
            require(vTrack >= 0) { "This phone can't read this clip's video format, so it can't cut it. Lossless without a trim works." }
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) muxer.setOrientationHint(rotation)
            video.selectTrack(vTrack)
            val vFmt = video.getTrackFormat(vTrack)
            val outV = muxer.addTrack(vFmt)
            val startUs = startMs * 1000; val endUs = endMs * 1000
            video.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val base = video.sampleTime.coerceAtLeast(0)          // the keyframe we really start on
            val tailUs = endUs + 200_000                           // keep references for B-frames near the end
            val frameUs = 1_000_000L / vFmt.intOr(MediaFormat.KEY_FRAME_RATE, 25).coerceAtLeast(1)
            var outA = -1; var refused: String? = null
            val isPcm = PcmToAac.probe(ctx, src) != null
            if (isPcm) {
                // Sound that can't be converted leaves a silent copy and a note, not a failed trim.
                val p = try { PcmToAac.open(ctx, src, base, tailUs + frameUs) } catch (e: Exception) { Diag.step("PCM to AAC failed: $e"); refused = "PCM"; null }
                if (p != null) { pcm = p; outA = muxer.addTrack(p.format) }
            } else if (aTrack >= 0) {
                audio.selectTrack(aTrack)
                outA = try { muxer.addTrack(audio.getTrackFormat(aTrack)) } catch (_: Exception) { -1 } // e.g. AC-3 in MP4
                if (outA < 0) refused = audioName(audio.getTrackFormat(aTrack))
            }
            muxer.start()
            val notes = droppedNotes(ctx, src, videos, audios, others, refused, isPcm) +
                listOfNotNull(pcm?.let { it.note + " An untrimmed Lossless copy keeps the original sound." })
            val size = maxOf(vFmt.intOr(MediaFormat.KEY_MAX_INPUT_SIZE, 0), 8 shl 20)
            val buf = ByteBuffer.allocateDirect(size)
            val info = MediaCodec.BufferInfo()
            var lastV = base
            val span = (tailUs - base).coerceAtLeast(1)
            while (true) {
                if (cancelled()) throw CancellationException("Export cancelled")
                val t = video.sampleTime
                if (t < 0 || t > tailUs) break
                info.offset = 0; info.size = video.readSampleData(buf, 0); if (info.size < 0) break
                info.presentationTimeUs = t - base
                info.flags = if (video.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                if (info.presentationTimeUs >= 0) muxer.writeSampleData(outV, buf, info)
                lastV = maxOf(lastV, t)
                pcm?.writeTo(muxer, outA, lastV - base)
                onProgress(((lastV - base) * 90 / span).toInt().coerceIn(0, 90))
                if (!video.advance()) break
            }
            // Sound to the end of the last frame, not just to its start.
            pcm?.writeTo(muxer, outA, lastV - base + frameUs)
            if (outA >= 0 && pcm == null) {
                audio.seekTo(base, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val aBuf = ByteBuffer.allocateDirect(maxOf(audio.getTrackFormat(aTrack).intOr(MediaFormat.KEY_MAX_INPUT_SIZE, 0), 1 shl 20))
                while (true) {
                    if (cancelled()) throw CancellationException("Export cancelled")
                    val t = audio.sampleTime
                    if (t < 0 || t > lastV) break
                    info.offset = 0; info.size = audio.readSampleData(aBuf, 0); if (info.size < 0) break
                    info.presentationTimeUs = t - base; info.flags = 0
                    if (info.presentationTimeUs >= 0) muxer.writeSampleData(outA, aBuf, info)
                    if (!audio.advance()) break
                }
            }
            muxer.stop()
            onProgress(100)
            return Result(out, base / 1000, lastV / 1000, notes)
        } catch (e: Throwable) {
            val full = e !is CancellationException && MediaSave.isFull(ctx, e)
            out.delete(); throw if (full) MediaSave.StorageFull(e) else e
        } finally {
            try { muxer?.release() } catch (_: Throwable) {}
            video.release(); audio.release(); pcm?.close()
        }
    }

    /**
     * What the trimmed copy leaves out. Track handlers come from the file's header, since Android's extractor hides
     * timecode and some metadata tracks; the extractor's counts are the fallback.
     */
    private fun droppedNotes(ctx: Context, src: Uri, videos: Int, audios: Int, others: Int, refusedAudio: String?, isPcm: Boolean): List<String> {
        val notes = mutableListOf<String>()
        if (refusedAudio != null)
            notes += "The audio ($refusedAudio) couldn't be kept: an MP4 can't carry it on this phone. An untrimmed Lossless copy keeps it, and Re-encode converts it to AAC."
        val handlers = runCatching {
            ctx.contentResolver.openFileDescriptor(src, "r")?.let { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).channel.use { FootageAnalyzer.trackHandlers(it) }
            }
        }.getOrNull().orEmpty()
        val vids = maxOf(videos, handlers.count { it == "vide" }); val auds = maxOf(audios, handlers.count { it == "soun" })
        // Sound that neither Android nor the app's PCM reader recognises: say so, or the copy would just turn out silent.
        if (audios == 0 && !isPcm && auds > 0)
            notes += "This clip's sound is in a format this phone doesn't recognise, so the trimmed copy has none. An untrimmed Lossless copy keeps it."
        val dropped = mutableListOf<String>()
        fun n(count: Int, one: String, many: String) { if (count > 0) dropped += if (count == 1) "1 $one" else "$count $many" }
        n(auds - 1, "more audio track", "more audio tracks")
        n(vids - 1, "more video track", "more video tracks")
        if (handlers.isNotEmpty()) {
            n(handlers.count { it == "tmcd" }, "timecode track", "timecode tracks")
            n(handlers.count { it in setOf("text", "sbtl", "subt", "clcp") }, "subtitle track", "subtitle tracks")
            n(handlers.count { it in setOf("meta", "mdta") }, "metadata track", "metadata tracks")
            n(handlers.count { it !in setOf("vide", "soun", "tmcd", "text", "sbtl", "subt", "clcp", "meta", "mdta", "hint") }, "other track", "other tracks")
        } else n(others, "other track", "other tracks")
        if (dropped.isNotEmpty()) notes += "Not in the trimmed copy: ${dropped.joinToString(", ")} (only one video and one audio track are kept; an untrimmed Lossless copy keeps everything)."
        return notes
    }

    private fun audioName(f: MediaFormat): String = when (val m = f.getString(MediaFormat.KEY_MIME) ?: "") {
        MediaFormat.MIMETYPE_AUDIO_RAW -> "PCM"
        else -> m.removePrefix("audio/").uppercase().ifEmpty { "unknown" }
    }

    private fun MediaFormat.intOr(k: String, d: Int) = if (containsKey(k)) try { getInteger(k) } catch (_: Exception) { d } else d
}
