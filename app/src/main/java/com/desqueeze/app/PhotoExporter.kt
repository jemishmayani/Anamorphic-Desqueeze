package com.desqueeze.app

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

/** One photo picked for de-squeezing: size as shown (orientation applied); for DNG, the full RAW image's size. */
data class PhotoItem(val uri: Uri, val name: String, val width: Int, val height: Int, val isDng: Boolean = false,
    /** A DNG's Orientation (1 = as stored). Android's own RAW decoder ignores it. */
    val orientation: Int = 1)

/** File type for photos that have to be rendered. */
enum class PhotoFormat(val label: String, val ext: String, val mime: String) {
    DNG("DNG (RAW)", "dng", "image/x-adobe-dng"), JPEG("JPEG", "jpg", "image/jpeg"), PNG("PNG (lossless)", "png", "image/png")
}

/** Settings shared by every photo in the batch (photos from one adapter usually match). */
data class PhotoLook(
    val squeeze: Float, val vertical: Boolean, val lutId: String?, val lutStrength: Float,
    val color: ColorAdjust, val crop: Float,
) {
    /** LUT, colour or crop: these need new pixels, so a DNG can't stay RAW. */
    val hasEdits get() = (lutId != null && lutStrength > 0f) || !color.isNeutral || crop > 0f
}

/**
 * De-squeezes photos. DNG (RAW) files without edits are kept as RAW and tagged (see [DngTagger]). Everything else
 * has no pixel-aspect tag that viewers respect, so it is rendered: edge crop, then stretched by the squeeze (more
 * pixels, nothing thrown away), then LUT + colour, saved as JPEG at quality 100 or lossless PNG.
 * EXIF (camera, exposure, and date/location when "Keep recording date & location" is on) is copied.
 */
class PhotoExporter(private val ctx: Context, private val settings: Settings, private val luts: LutManager) {

    companion object {
        /** Largest output we'll make; bigger results are scaled down evenly (keeps memory sane on 50 MP+ sensors). */
        const val MAX_OUTPUT_PIXELS = 100_000_000L
        /** The memory cap never goes below this (12 MP still renders on any phone that can run the app). */
        private const val MIN_CAP_PIXELS = 12_000_000L

        /**
         * Largest output this phone can render right now. Bitmaps live in native memory (Android 8+), so the limit is
         * free RAM, not the Java heap: at its peak a render holds the decoded photo, the stretched result and sometimes
         * a copy of it, about 12 bytes per output pixel. Uses up to two thirds of what's free, and never more than
         * [MAX_OUTPUT_PIXELS], so a phone with memory to spare gets exactly the output it always did.
         */
        fun outputPixelCap(ctx: Context): Long = runCatching {
            val am = ctx.getSystemService(ActivityManager::class.java) ?: return@runCatching MAX_OUTPUT_PIXELS
            val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            ((mi.availMem - mi.threshold).coerceAtLeast(0L) / 18).coerceIn(MIN_CAP_PIXELS, MAX_OUTPUT_PIXELS)
        }.getOrDefault(MAX_OUTPUT_PIXELS)

        fun isDng(ctx: Context, uri: Uri, name: String) =
            ctx.contentResolver.getType(uri)?.contains("dng", ignoreCase = true) == true || name.endsWith(".dng", ignoreCase = true)

        /**
         * Reads a DNG's header straight from the picker's file descriptor (no copy). Reopening it by path would need
         * storage permission, which is why DNGs used to be missed and treated as their small preview.
         */
        fun dngInfo(ctx: Context, uri: Uri): DngTagger.Info? = runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).channel.let { DngTagger.info(it) }
            }
        }.getOrNull()

        fun probe(ctx: Context, uri: Uri): PhotoItem? = try {
            val name = displayName(ctx, uri)
            val dng = if (isDng(ctx, uri, name)) dngInfo(ctx, uri) else null
            if (dng != null) PhotoItem(uri, name, if (dng.turned) dng.rawHeight else dng.rawWidth, if (dng.turned) dng.rawWidth else dng.rawHeight, isDng = true, orientation = dng.orientation)
            else probeDecoded(ctx, uri, name)
        } catch (_: Exception) { null }

        private fun probeDecoded(ctx: Context, uri: Uri, name: String): PhotoItem? {
            var w = 0; var h = 0
            val src = ImageDecoder.createSource(ctx.contentResolver, uri)
            // Only the header is read: the listener cancels the decode once the size is known.
            runCatching { ImageDecoder.decodeBitmap(src) { _, info, _ -> w = info.size.width; h = info.size.height; throw StopDecode() } }
            return if (w <= 0 || h <= 0) null else PhotoItem(uri, name, w, h)
        }

        private class StopDecode : RuntimeException()

        /**
         * Decodes upright, in software memory. When the result would exceed [maxPixels] it is decoded smaller
         * (by pixel count, which doesn't depend on orientation). [maxSide] limits it further, e.g. for the preview.
         */
        fun decode(ctx: Context, item: PhotoItem, look: PhotoLook, maxSide: Int = Int.MAX_VALUE, maxPixels: Long = MAX_OUTPUT_PIXELS): Bitmap =
            upright(decode(ctx, item.uri, look, maxSide, maxPixels), item)

        /**
         * A decoded DNG turned the way it should be shown. Android decodes RAW the way the sensor was read and leaves its
         * Orientation out, so portrait RAW photos came out lying on their side (and stretched along the wrong axis).
         */
        private fun upright(b: Bitmap, item: PhotoItem): Bitmap {
            val o = item.orientation
            if (!item.isDng || o !in 2..8) return b
            // Turned already (a decoder that does follow it): the picture then has the shown shape, not the stored one.
            if (o >= 5 && item.width != item.height && (b.width > b.height) == (item.width > item.height)) return b
            val m = Matrix().apply {
                when (o) { 2 -> setScale(-1f, 1f); 3 -> setRotate(180f); 4 -> setScale(1f, -1f); 5 -> { setRotate(90f); postScale(-1f, 1f) }
                    6 -> setRotate(90f); 7 -> { setRotate(-90f); postScale(-1f, 1f) }; 8 -> setRotate(-90f) }
            }
            return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, false).also { if (it !== b) b.recycle() }
        }

        private fun decode(ctx: Context, uri: Uri, look: PhotoLook, maxSide: Int = Int.MAX_VALUE, maxPixels: Long = MAX_OUTPUT_PIXELS): Bitmap =
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width.toDouble(); val h = info.size.height.toDouble()
                val k = 1.0 - 2.0 * look.crop.coerceIn(0f, 0.4f)
                val outPx = w * h * k * k * look.squeeze
                val s = minOf(1.0, Math.sqrt(maxPixels / outPx), maxSide / maxOf(w, h))
                if (s < 0.999) d.setTargetSize((w * s).roundToInt().coerceAtLeast(1), (h * s).roundToInt().coerceAtLeast(1))
            }

        fun displayName(ctx: Context, uri: Uri): String = if (uri.scheme == "file") uri.lastPathSegment ?: "photo.jpg" else runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: "photo.jpg"

        /** Output size for a [w]×[h] photo: crop, then stretch along the squeeze axis, then cap at [maxPixels]. */
        fun outputSize(w: Int, h: Int, look: PhotoLook, maxPixels: Long = MAX_OUTPUT_PIXELS): Pair<Int, Int> {
            val k = 1f - 2f * look.crop.coerceIn(0f, 0.4f)
            var ow = (w * k * (if (look.vertical) 1f else look.squeeze)).toDouble()
            var oh = (h * k * (if (look.vertical) look.squeeze else 1f)).toDouble()
            val px = ow * oh
            if (px > maxPixels) { val f = Math.sqrt(maxPixels / px); ow *= f; oh *= f }
            return ow.roundToInt().coerceAtLeast(1) to oh.roundToInt().coerceAtLeast(1)
        }

        /**
         * Crop, stretch and look on an already-decoded bitmap (used for the preview and for export).
         * [recycleSrc]: [src] is the caller's to drop (export), so it's freed as soon as it's been scaled, before the
         * result is copied; that keeps one fewer full-size bitmap alive at the peak.
         */
        fun render(src: Bitmap, look: PhotoLook, cube: LutManager.CubeLut?, outW: Int, outH: Int, recycleSrc: Boolean = false): Bitmap {
            val k = 1f - 2f * look.crop.coerceIn(0f, 0.4f)
            val cw = (src.width * k).roundToInt().coerceAtLeast(1); val ch = (src.height * k).roundToInt().coerceAtLeast(1)
            val cropped = if (cw == src.width && ch == src.height) src
                else Bitmap.createBitmap(src, (src.width - cw) / 2, (src.height - ch) / 2, cw, ch)
            val scaled = PhotoStretch.scale(cropped, outW, outH)
            if (cropped !== src && cropped !== scaled) cropped.recycle()
            if (recycleSrc && src !== scaled) src.recycle()
            val out = if (scaled.isMutable && scaled.config == Bitmap.Config.ARGB_8888) scaled else {
                val c = scaled.copy(Bitmap.Config.ARGB_8888, true) ?: throw OutOfMemoryError("Not enough memory to render this photo")
                if (scaled !== src || recycleSrc) scaled.recycle()
                c
            }
            if (cube != null) {
                // In strips, so a 100 MP photo never needs a 400 MB pixel array at once.
                val band = maxOf(1, 1_000_000 / outW)
                val px = IntArray(outW * band)
                var y = 0
                while (y < outH) {
                    val rows = minOf(band, outH - y)
                    out.getPixels(px, 0, outW, 0, y, outW, rows)
                    val done = cube.applyTo(if (rows == band) px else px.copyOf(outW * rows), 1f)
                    out.setPixels(done, 0, outW, 0, y, outW, rows)
                    y += rows
                }
            }
            return out
        }
    }

    data class Result(val name: String, val width: Int, val height: Int, val note: String? = null)

    private fun baseName(item: PhotoItem, look: PhotoLook) =
        // Locale.ROOT: a decimal comma ("1,33") must never end up in file names.
        "${item.name.substringBeforeLast('.')}_DESQUEEZED_${String.format(Locale.ROOT, "%.2f", look.squeeze).trimEnd('0').trimEnd('.')}X"

    /**
     * De-squeezes one photo into Pictures/<folder>. Blocking; call from a background thread.
     * A DNG without edits stays a DNG (RAW data untouched, DefaultScale tag added); everything else is rendered.
     * [cancelled] is checked between steps and while copying; true throws [CancellationException] and saves nothing.
     */
    fun export(item: PhotoItem, look: PhotoLook, format: PhotoFormat = PhotoFormat.JPEG, cancelled: () -> Boolean = { false }): Result {
        fun check() { if (cancelled()) throw CancellationException("Cancelled") }
        check()
        if (item.isDng && format == PhotoFormat.DNG) return exportDng(item, look, cancelled)
        if (format == PhotoFormat.DNG) return export(item, look, PhotoFormat.JPEG, cancelled).let { it.copy(note = listOfNotNull("Not a RAW photo, so it was saved as JPEG.", it.note).joinToString(" ")) }
        val cube = LookBuilder.build(look.lutId?.let { luts.load(it) }, look.lutStrength, look.color)
        check()
        val cap = outputPixelCap(ctx)
        val src = decode(ctx, item, look, maxPixels = cap)
        // Some phones decode only the small preview embedded in a RAW file; say so instead of quietly shrinking it.
        val srcW = src.width; val srcH = src.height
        val previewOnly = item.isDng && maxOf(srcW, srcH) < 0.7f * maxOf(item.width, item.height)
        // Output from the decoded (upright) size, so EXIF rotation can't swap the axes.
        val (ow, oh) = outputSize(src.width, src.height, look, cap)
        // Said only when free memory, not the usual 100 MP limit, made it smaller.
        val (fw, fh) = outputSize(item.width, item.height, look)
        val memoryNote = if (!previewOnly && cap < MAX_OUTPUT_PIXELS && ow.toLong() * oh < fw.toLong() * fh * 0.98)
            "Saved at ${ow}×${oh} instead of ${fw}×${fh} to fit in this phone's free memory; close other apps and save again for full size." else null
        val out = try { check(); render(src, look, cube, ow, oh, recycleSrc = true) } catch (e: Throwable) { src.recycle(); throw e }

        val name = baseName(item, look) + "." + format.ext
        val tmp = File(ctx.cacheDir, "photo_${System.nanoTime()}.${format.ext}")
        val saved = try {
            check()
            tmp.outputStream().use {
                if (format == PhotoFormat.PNG) out.compress(Bitmap.CompressFormat.PNG, 100, it) else out.compress(Bitmap.CompressFormat.JPEG, 100, it)
            }
            out.recycle()
            val taken = copyExif(item.uri, tmp, ow, oh)
            save(tmp, name, format.mime, taken, cancelled)
        } finally { out.recycle(); tmp.delete() }
        return Result(saved.name, ow, oh, listOfNotNull(
            if (item.isDng) "Rendered from RAW (the RAW data isn't kept)." else null,
            if (previewOnly) "This phone could only decode a ${srcW}×${srcH} preview from the RAW file, not its full " +
                "${item.width}×${item.height}. Save as DNG (RAW) to keep the full size." else null,
            memoryNote,
        ).joinToString(" ").ifEmpty { null })
    }

    /** Lossless DNG: copy byte for byte, add DefaultScale to the RAW image (see [DngTagger]). */
    private fun exportDng(item: PhotoItem, look: PhotoLook, cancelled: () -> Boolean): Result {
        fun check() { if (cancelled()) throw CancellationException("Cancelled") }
        val tmp = File(ctx.cacheDir, "dng_${System.nanoTime()}.dng")
        var previewNote: String? = null
        val saved = try {
            (ctx.contentResolver.openInputStream(item.uri) ?: throw java.io.IOException("Couldn't open the photo."))
                .use { i -> tmp.outputStream().use { o -> MediaSave.copy(i, o, cancelled) } }
            val info = DngTagger.info(tmp) ?: throw IllegalArgumentException("Not a DNG this app can tag.")
            // "Horizontal" is as the photo is shown; a 90° Orientation swaps that onto the RAW image's other axis.
            val rawHorizontal = (!look.vertical) != info.turned
            DngTagger.tag(tmp, look.squeeze, rawHorizontal, look.crop)
            check()
            // A new de-squeezed (and cropped) preview, so galleries show the right shape. It can only be as sharp
            // as what this phone can decode from the RAW file.
            previewNote = runCatching { developedPreview(tmp) }.onFailure {
                Diag.step("RAW preview: ${it.javaClass.simpleName}: ${it.message?.take(120)}")
            }.getOrNull() ?: runCatching {
                val cap = outputPixelCap(ctx)
                val src = decode(ctx, item.uri, look.copy(lutId = null, color = ColorAdjust()), maxPixels = cap)
                // A preview follows the file's Orientation like the RAW does, so it's stretched along the RAW's own axis.
                val asStored = !info.turned || item.width == item.height || (src.width > src.height) == (info.rawWidth > info.rawHeight)
                val stored = look.copy(vertical = if (asStored) !rawHorizontal else look.vertical)
                val (pw, ph) = outputSize(src.width, src.height, stored, cap)
                val pic = render(src, stored, null, pw, ph, recycleSrc = true)
                val jpeg = java.io.ByteArrayOutputStream().also { pic.compress(Bitmap.CompressFormat.JPEG, 92, it) }.toByteArray()
                pic.recycle()
                DngTagger.setPreview(tmp, jpeg, pw, ph)
                if (maxOf(pw, ph) < 0.7f * maxOf(item.width, item.height) * look.squeeze)
                    "Gallery preview: $pw×$ph, de-squeezed (this phone can't decode the RAW at full size, so the preview is as large as it can make)."
                else "Gallery preview: $pw×$ph, de-squeezed."
            }.getOrElse { "The gallery preview couldn't be updated, so galleries still show it squeezed." }
            val taken = if (settings.preserveMeta) runCatching {
                val e = ExifInterface(tmp.absolutePath)
                val d = e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: e.getAttribute(ExifInterface.TAG_DATETIME)
                d?.let { java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US).parse(it)?.time }
            }.getOrNull() else null
            check()
            save(tmp, baseName(item, look) + ".dng", "image/x-adobe-dng", taken, cancelled)
        } finally { tmp.delete() }
        val (p, q) = PaspWriter.ratio(look.squeeze)
        val (w, h) = if (look.vertical) item.width to (item.height * look.squeeze).roundToInt() else (item.width * look.squeeze).roundToInt() to item.height
        val k = 1f - 2f * look.crop.coerceIn(0f, 0.4f)
        return Result(saved.name, (w * k).roundToInt(), (h * k).roundToInt(), listOfNotNull(
            "RAW kept, tagged $p:$q (DefaultScale)" + (if (look.crop > 0f) " with the edge crop as the default crop" else "") +
                ": Lightroom, Camera Raw and Photoshop open it de-squeezed.",
            previewNote,
            if (look.lutId != null || !look.color.isNeutral) "LUT and colour aren't applied to RAW; apply them in your RAW editor, or save as JPEG/PNG." else null,
        ).joinToString(" "))
    }

    /**
     * Develops the RAW sensor data of the (already tagged) DNG and embeds it as a full-size, de-squeezed, cropped
     * preview, so galleries show the real shape at full sharpness. Throws if this DNG can't be developed here.
     */
    private fun developedPreview(dng: File): String {
        val dev = developBitmap(dng)
        val base = dev.bitmap
        val pw = (base.width * dev.scaleX).roundToInt().coerceAtLeast(1); val ph = (base.height * dev.scaleY).roundToInt().coerceAtLeast(1)
        val pic = if (pw != base.width || ph != base.height) PhotoStretch.scale(base, pw, ph).also { if (it !== base) base.recycle() } else base
        val jpeg = try { java.io.ByteArrayOutputStream().also { pic.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray() } finally { pic.recycle() }
        DngTagger.setPreview(dng, jpeg, pw, ph)
        return "Gallery preview: $pw×$ph, developed from the RAW and de-squeezed" + (if (dev.halfSize) " (half the sensor's resolution, to fit in memory)." else ".")
    }

    private class Developed(val bitmap: Bitmap, val scaleX: Double, val scaleY: Double, val halfSize: Boolean)

    /**
     * The developed RAW as a bitmap. Its own function so the developed pixel array (a Java array as large as the
     * bitmap) is unreachable once this returns, before the preview is scaled and compressed.
     */
    private fun developBitmap(dng: File): Developed {
        val im = try { RawDeveloper.develop(dng) } catch (e: OutOfMemoryError) { RawDeveloper.develop(dng, fullLimit = 0) }
        return Developed(Bitmap.createBitmap(im.argb, im.width, im.height, Bitmap.Config.ARGB_8888), im.scaleX, im.scaleY, im.halfSize)
    }

    /** Copies the source's EXIF into [dest]; returns the date taken (ms) for the gallery, if known and kept. */
    private fun copyExif(src: Uri, dest: File, w: Int, h: Int): Long? {
        val inExif = runCatching { ctx.contentResolver.openInputStream(src)?.use { ExifInterface(it) } }.getOrNull() ?: return null
        val out = ExifInterface(dest.absolutePath)
        val camera = listOf(
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_FLASH, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            "LensMake", "LensModel", ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
        )
        val dates = listOf(
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED, ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED, ExifInterface.TAG_OFFSET_TIME,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
        )
        val gps = listOf(
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
            ExifInterface.TAG_GPS_IMG_DIRECTION, ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
        )
        val keep = settings.preserveMeta
        for (t in camera + (if (keep) dates + gps else emptyList())) inExif.getAttribute(t)?.let { out.setAttribute(t, it) }
        // Pixels are already upright and stretched.
        out.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
        out.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, w.toString()); out.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, h.toString())
        out.setAttribute(ExifInterface.TAG_SOFTWARE, "Anamorphic De-Squeeze")
        runCatching { out.saveAttributes() }
        if (!keep) return null
        return runCatching {
            val d = inExif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) ?: inExif.getAttribute(ExifInterface.TAG_DATETIME) ?: return@runCatching null
            val off = inExif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL)
            val f = java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US)
            if (off != null) f.timeZone = java.util.TimeZone.getTimeZone("GMT$off")
            f.parse(d)?.time
        }.getOrNull()
    }

    /** Into Pictures/<folder>; returns where it landed and its real name (MediaStore renames duplicates). */
    private fun save(tmp: File, name: String, mime: String, takenMs: Long?, cancelled: () -> Boolean): MediaSave.Saved =
        MediaSave.save(ctx, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, Environment.DIRECTORY_PICTURES + "/" + settings.folder,
            name, mime, takenMs) { o -> tmp.inputStream().use { MediaSave.copy(it, o, cancelled) } }
}
