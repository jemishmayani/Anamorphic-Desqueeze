package com.desqueeze.app

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns

data class VideoInfo(
    val uri: Uri, val name: String,
    val width: Int, val height: Int, val rotation: Int,
    val codec: String, val fps: Float, val bitDepth: Int,
    val colorInfo: String, val hasAudio: Boolean, val durationMs: Long, val sizeBytes: Long,
    val footage: Footage = Footage(),
    val audio: String? = null,
    /** Small display-oriented frame for lists. */
    val thumb: Bitmap? = null,
) {
    /** Width/height as displayed (rotation applied). */
    val displayW get() = if (rotation % 180 == 0) width else height
    val displayH get() = if (rotation % 180 == 0) height else width
    val isHdr get() = footage.hdr != null
    val summary get() = specLine(this)
}

object VideoProbe {
    fun probe(ctx: Context, uri: Uri): VideoInfo {
        var name = "video"; var size = 0L
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { name = c.getString(it) ?: name }
                c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 }?.let { size = c.getLong(it) }
            }
        }
        // Some file managers share a plain file, which nobody can be asked about.
        if (uri.scheme == "file") uri.path?.let { p -> val f = java.io.File(p); name = f.name; size = f.length() }
        // 1) Header analysis: works for any camera / codec, even ones this phone can't decode.
        var footage = try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
                ParcelFileDescriptor.AutoCloseInputStream(pfd).channel.use { FootageAnalyzer.analyze(it) }
            } ?: Footage()
        } catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e
        } catch (e: Throwable) { Diag.step("Analyzer failed: $e"); Footage() }   // incl. out of memory: import must not crash

        // 2) Android's view of the tracks (frame rate, audio, fallbacks).
        val ex = MediaExtractor()
        var vf: MediaFormat? = null; var audio: String? = null
        try {
            ex.setDataSource(ctx, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i); val m = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/") && vf == null) vf = f
                if (m.startsWith("audio/") && audio == null) audio = audioLabel(f)
            }
        } catch (_: Exception) { } finally { ex.release() }
        // Android hides many kinds of PCM, so the clip would look silent; the app reads that sound itself.
        PcmToAac.probe(ctx, uri)?.let { audio = label(it.label, it.channels, it.sampleRate) }
        val f = vf
        if (f == null && footage.width == null) throw IllegalArgumentException("No video track found in “$name”.")

        val mime = f?.getString(MediaFormat.KEY_MIME) ?: ""
        val codec = footage.codec ?: when (mime) {
            MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC"; MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264"
            else -> mime.removePrefix("video/").uppercase()
        }
        val profile = f?.intOrNull(MediaFormat.KEY_PROFILE)
        val transfer = footage.transfer ?: f?.intOrNull(MediaFormat.KEY_COLOR_TRANSFER)?.let {
            when (it) { MediaFormat.COLOR_TRANSFER_HLG -> 18; MediaFormat.COLOR_TRANSFER_ST2084 -> 16; MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> 1; else -> null } }
        val primaries = footage.primaries ?: f?.intOrNull(MediaFormat.KEY_COLOR_STANDARD)?.let {
            when (it) { MediaFormat.COLOR_STANDARD_BT709 -> 1; MediaFormat.COLOR_STANDARD_BT2020 -> 9
                MediaFormat.COLOR_STANDARD_BT601_NTSC, MediaFormat.COLOR_STANDARD_BT601_PAL -> 6; else -> null } }
        val range = footage.fullRange ?: f?.intOrNull(MediaFormat.KEY_COLOR_RANGE)?.let { it == MediaFormat.COLOR_RANGE_FULL }
        val tenFromProfile = profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
            profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
            profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
        val bitDepth = footage.bitDepth ?: if (tenFromProfile || transfer == 16 || transfer == 18) 10 else 8
        footage = footage.copy(transfer = transfer, primaries = primaries, fullRange = range, bitDepth = bitDepth, codec = codec)

        val mmr = MediaMetadataRetriever()
        var rot = 0; var fps = f?.floatOrNull(MediaFormat.KEY_FRAME_RATE) ?: 0f; var dur = 0L; var thumb: Bitmap? = null
        var gamma: Gamma? = null
        try {
            mmr.setDataSource(ctx, uri)
            rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            dur = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            if (fps <= 0f) {
                val frames = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull()
                if (frames != null && dur > 0) fps = frames * 1000f / dur
            }
            // Neither knows it for some files (ProRes, recorded in fragments, MKV, TS): from the header, or measured from the frames' own times.
            if (fps <= 0f) fps = footage.fps
            if (fps <= 0f) fps = measuredFps(ctx, uri)
            // 3) Thumbnail only. (Never used for gamma: intros, fades and title cards would mislead.)
            val bmp = mmr.getScaledFrameAtTime(minOf(dur * 500L, 1_000_000L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 320)
            if (bmp != null) {
                val sw = bmp.copy(Bitmap.Config.ARGB_8888, false)
                val turned = Frames.orient(sw, f?.getInteger(MediaFormat.KEY_WIDTH) ?: 0, f?.getInteger(MediaFormat.KEY_HEIGHT) ?: 0, rot, 0)
                if (sw !== bmp) bmp.recycle()
                if (turned !== sw) sw.recycle()   // orient made a rotated copy
                thumb = turned
            }
            // 4) Gamma: metadata first. Pixels are only consulted when metadata doesn't settle it, and then
            //    from several frames spread through the clip, skipping the intro and the ending.
            val settled = footage.dolbyVision || footage.transfer == 16 || footage.transfer == 18 || footage.logHints.any { it.structured }
            val samples = if (settled) null else GammaClassifier.sampleTimes(dur).mapNotNull { t ->
                try {
                    mmr.getScaledFrameAtTime(t * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 160, 160)?.let { b ->
                        val a = if (b.config == Bitmap.Config.ARGB_8888) b else b.copy(Bitmap.Config.ARGB_8888, false)
                        IntArray(a.width * a.height).also { px -> a.getPixels(px, 0, a.width, 0, 0, a.width, a.height); if (a !== b) a.recycle(); b.recycle() }
                    }
                } catch (_: Throwable) { null }
            }
            gamma = GammaClassifier.classify(footage.transfer, footage.primaries, footage.dolbyVision, footage.masteringInfo,
                footage.bitDepth, footage.make, footage.logHints, samples)
        } catch (_: Throwable) { } finally { mmr.release() }

        if (fps <= 0f) fps = footage.fps   // Android couldn't open the file at all (FLAC sound on Android 10, for one)
        val w = f?.getInteger(MediaFormat.KEY_WIDTH) ?: footage.width!!
        val h = f?.getInteger(MediaFormat.KEY_HEIGHT) ?: footage.height!!
        val color = listOfNotNull(footage.primariesName, footage.hdr ?: if (transfer != null) "SDR" else null,
            range?.let { if (it) "full" else "limited" }).joinToString(" ")
        footage = footage.copy(gamma = gamma ?: GammaClassifier.classify(footage.transfer, footage.primaries, footage.dolbyVision,
            footage.masteringInfo, footage.bitDepth, footage.make, footage.logHints, null))
        Diag.step("Gamma for $name: ${footage.gamma.diagnosis}")
        return VideoInfo(uri, name, w, h, rot, codec, fps, bitDepth, color, audio != null, dur, size, footage, audio, thumb)
    }

    /** Frame rate from the times of the first frames; 0 when it can't be read. */
    private fun measuredFps(ctx: Context, uri: Uri): Float {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(ctx, uri, null)
            val t = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return 0f
            ex.selectTrack(t)
            val times = ArrayList<Long>()
            while (times.size < 150 && ex.sampleTime >= 0) { times += ex.sampleTime; if (!ex.advance()) break }
            // Frames are stored out of order, so the last few read may still miss one: leave them out.
            times.sort(); val used = if (times.size > 40) times.dropLast(16) else times
            if (used.size < 2 || used.last() <= used.first()) 0f else (used.size - 1) * 1_000_000f / (used.last() - used.first())
        } catch (_: Exception) { 0f } finally { ex.release() }
    }

    private fun audioLabel(f: MediaFormat): String {
        val m = f.getString(MediaFormat.KEY_MIME) ?: ""
        val codec = when {
            m.contains("mp4a") -> "AAC"; m.contains("raw") -> "PCM"; m.contains("opus") -> "Opus"
            m.contains("ac3") -> "AC-3"; m.contains("eac3") -> "E-AC-3"; m.contains("mpeg") -> "MP3"; m.contains("flac") -> "FLAC"
            else -> m.removePrefix("audio/").uppercase()
        }
        return label(codec, f.intOrNull(MediaFormat.KEY_CHANNEL_COUNT), f.intOrNull(MediaFormat.KEY_SAMPLE_RATE))
    }

    private fun label(codec: String, ch: Int?, hz: Int?) =
        listOfNotNull(codec, ch?.let { if (it == 1) "mono" else if (it == 2) "stereo" else "$it ch" },
            hz?.let { "${it / 1000.0} kHz".replace(".0 kHz", " kHz") }).joinToString(", ")

    private fun MediaFormat.intOrNull(k: String) = if (containsKey(k)) try { getInteger(k) } catch (_: Exception) { null } else null
    private fun MediaFormat.floatOrNull(k: String): Float? = if (!containsKey(k)) null else
        try { getFloat(k) } catch (_: Exception) { try { getInteger(k).toFloat() } catch (_: Exception) { null } }
}
