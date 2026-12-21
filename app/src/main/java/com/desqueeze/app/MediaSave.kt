package com.desqueeze.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.coroutines.cancellation.CancellationException

/** Gallery saves shared by video and photo exports, and the temp files they leave in the cache. */
object MediaSave {
    /** Where a save landed, and its real name: MediaStore renames a duplicate ("clip (1).mp4"). */
    data class Saved(val uri: Uri, val name: String)

    /**
     * Writes a new item into [collection] (e.g. Movies/<folder>) as a pending row, then publishes it.
     * Any failure or cancellation while writing deletes the row, so no half-written file is left behind.
     */
    fun save(ctx: Context, collection: Uri, relativePath: String, name: String, mime: String, takenMs: Long?,
             write: (OutputStream) -> Unit): Saved {
        val r = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            // Galleries sort by this; without it an export shows up under the day it was made.
            takenMs?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
        }
        val uri = r.insert(collection, values) ?: throw java.io.IOException("Couldn't create the output file. Is storage full?")
        try {
            (r.openOutputStream(uri) ?: throw java.io.IOException("Couldn't open the output file for writing.")).use { write(it) }
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0); r.update(uri, values, null, null)
        } catch (e: Throwable) {
            runCatching { r.delete(uri, null, null) }
            if (e is java.io.IOException) throw java.io.IOException("Couldn't save to the gallery: ${e.message ?: e.javaClass.simpleName}", e)
            throw e
        }
        val real = runCatching {
            r.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return Saved(uri, real ?: name)
    }

    /** Stream copy that stops between 1 MB chunks once [cancelled] says so. */
    fun copy(input: InputStream, out: OutputStream, cancelled: () -> Boolean) {
        val buf = ByteArray(1 shl 20)
        while (true) {
            if (cancelled()) throw CancellationException("Export cancelled")
            val n = input.read(buf); if (n < 0) break
            out.write(buf, 0, n)
        }
    }

    /** Temp-file prefixes the exporters write into the cache folder. */
    private val TEMP_PREFIXES = listOf("export_", "export10_", "trim_", "photo_", "dng_", "muxcheck_")

    /**
     * Deletes temp files a killed or crashed export left in the cache. Only files untouched for [olderThanMs] go,
     * and nothing while an export is running in this process. Call off the main thread at startup.
     */
    fun sweepTemp(ctx: Context, olderThanMs: Long = 10 * 60_000L) {
        val st = ExportController.state
        if (st != null && (st.busy || st.photoBusy)) return
        val cutoff = System.currentTimeMillis() - olderThanMs
        runCatching {
            (ctx.cacheDir.listFiles() ?: emptyArray<File>())
                .filter { f -> f.isFile && TEMP_PREFIXES.any { f.name.startsWith(it) } && f.lastModified() < cutoff }
                .forEach { f -> if (f.delete()) Diag.step("Removed stale temp file ${f.name}") }
        }
    }
}
