package com.desqueeze.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Keeps the clip and photo batch (and every per-clip / per-photo edit) in a small JSON file, so Android killing the
 * app in the background doesn't lose the session. Files picked with the document picker keep a persisted read
 * permission so they can be opened again after a restart; anything that no longer opens is dropped on restore.
 */
object SessionStore {
    private const val FILE = "session.json"
    /** Persisted read grants kept at most (Android allows 128 to 512 per app). */
    private const val MAX_GRANTS = 100
    private const val FLAG = Intent.FLAG_GRANT_READ_URI_PERMISSION

    private var app: Context? = null
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var restoreJob: Job? = null
    /** True once restoring finished (or there was nothing to restore): only then may the file be overwritten. */
    @Volatile var restored = false; private set

    fun init(ctx: Context) { if (app == null) app = ctx.applicationContext }

    /* ------------------------------------------------------------ uri permissions */

    /** Keeps read access to picked documents across restarts (best effort: shared files usually can't be kept). */
    fun persist(ctx: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val cr = ctx.applicationContext.contentResolver
        uris.forEach { u -> try { cr.takePersistableUriPermission(u, FLAG) } catch (_: Exception) {} }
        io.launch { trimGrants(ctx.applicationContext, uris.map { it.toString() }.toSet()) }
    }

    /** Gives back the read grant of a clip or photo that left the batch. */
    fun release(uri: Uri) {
        val ctx = app ?: return
        try { ctx.contentResolver.releasePersistableUriPermission(uri, FLAG) } catch (_: Exception) {}
    }

    /** Keeps the number of persisted grants bounded, releasing the oldest ones that aren't in [keep] or the saved session. */
    private fun trimGrants(ctx: Context, keep: Set<String>) {
        try {
            val cr = ctx.contentResolver
            val all = cr.persistedUriPermissions
            if (all.size <= MAX_GRANTS) return
            val inSession = read(ctx)?.let { j -> j.strings("videos") + j.strings("photos") }?.toSet() ?: emptySet()
            all.filter { it.uri.toString() !in keep && it.uri.toString() !in inSession }.sortedBy { it.persistedTime }
                .take(all.size - MAX_GRANTS).forEach { runCatching { cr.releasePersistableUriPermission(it.uri, FLAG) } }
        } catch (_: Exception) {}
    }

    /* ------------------------------------------------------------ saving */

    /** Writes the session now, off the main thread (e.g. when the app goes to the background). Call on the main thread. */
    fun saveNow(ctx: Context, st: AppState) {
        if (!restored) return
        val json = encode(snapshot(st))
        val c = ctx.applicationContext
        io.launch { write(c, json) }
    }

    /** Saves a second after the batch or an edit changes (sliders move continuously). Runs until cancelled. */
    suspend fun autosave(ctx: Context, st: AppState) {
        awaitRestore()
        val c = ctx.applicationContext
        snapshotFlow { snapshot(st) }.collectLatest { snap ->
            delay(1000)
            val json = withContext(Dispatchers.Default) { encode(snap) }
            withContext(Dispatchers.IO) { write(c, json) }
        }
    }

    private fun write(ctx: Context, json: String) = synchronized(lock) {
        try {
            val tmp = File(ctx.filesDir, "$FILE.tmp")
            tmp.writeText(json)
            if (!tmp.renameTo(File(ctx.filesDir, FILE))) { File(ctx.filesDir, FILE).writeText(json); tmp.delete() }
        } catch (_: Exception) {}
    }

    private fun read(ctx: Context): JSONObject? = synchronized(lock) {
        try { File(ctx.filesDir, FILE).takeIf { it.exists() }?.readText()?.let { JSONObject(it) } } catch (_: Exception) { null }
    }

    /** Everything that is saved, copied on the main thread so encoding can happen elsewhere. */
    private data class Snap(
        val videos: List<String>, val selected: String?, val photos: List<String>, val photoSel: String?,
        val newClipSqueeze: Float, val squeezeChosen: Boolean, val customSqueeze: Boolean, val desqueezed: Boolean,
        val lutPreview: Boolean, val photoStep: PhotoStep, val photoFormat: PhotoFormat, val photoDefault: PhotoLook,
        val clipSqueeze: Map<String, Float>, val tagPolicy: Map<String, TagPolicy>, val clipLut: Map<String, String>,
        val clipStrength: Map<String, Float>, val clipColor: Map<String, ColorAdjust>, val clipCrop: Map<String, Float>,
        val clipOrientation: Map<String, Orientation>, val clipDirection: Map<String, Direction>, val clipModes: Map<String, ExportMode>,
        val clipTrim: Map<String, Pair<Long, Long>>, val clipFormat: Map<String, OutFormat>, val clipFill: Map<String, Boolean>,
        val clipRes: Map<String, OutRes>, val photoLooks: Map<String, PhotoLook>,
    )

    private fun snapshot(st: AppState): Snap {
        val keys = st.videos.map { st.keyOf(it) }
        val ks = keys.toSet()
        val pk = st.photos.map { it.uri.toString() }
        fun <V> Map<String, V>.mine() = filterKeys { it in ks }
        return Snap(
            keys, st.videos.getOrNull(st.selected)?.let { st.keyOf(it) }, pk, st.photos.getOrNull(st.photoSel)?.uri?.toString(),
            st.newClipSqueeze, st.squeezeChosen, st.customSqueeze, st.desqueezed, st.lutPreview, st.photoStep,
            st.photoFormat, st.photoDefault,
            st.clipSqueeze.mine(), st.tagPolicy.mine(), st.clipLut.mine(), st.clipStrength.mine(), st.clipColor.mine(),
            st.clipCrop.mine(), st.clipOrientation.mine(), st.clipDirection.mine(), st.clipModes.mine(), st.clipTrim.mine(),
            st.clipFormat.mine(), st.clipFill.mine(), st.clipRes.mine(), st.photoLooks.filterKeys { it in pk.toSet() },
        )
    }

    private fun encode(s: Snap): String = JSONObject().apply {
        put("v", 1)
        put("videos", JSONArray(s.videos)); s.selected?.let { put("selected", it) }
        put("photos", JSONArray(s.photos)); s.photoSel?.let { put("photoSel", it) }
        put("newClipSqueeze", s.newClipSqueeze.toDouble()); put("squeezeChosen", s.squeezeChosen); put("customSqueeze", s.customSqueeze)
        put("desqueezed", s.desqueezed); put("lutPreview", s.lutPreview); put("photoStep", s.photoStep.name)
        put("photoFormat", s.photoFormat.name); put("photoDefault", s.photoDefault.toJson())
        putMap("clipSqueeze", s.clipSqueeze) { it.toDouble() }
        putMap("tagPolicy", s.tagPolicy) { it.name }
        putMap("clipLut", s.clipLut) { it }
        putMap("clipStrength", s.clipStrength) { it.toDouble() }
        putMap("clipColor", s.clipColor) { it.toJson() }
        putMap("clipCrop", s.clipCrop) { it.toDouble() }
        putMap("clipOrientation", s.clipOrientation) { it.name }
        putMap("clipDirection", s.clipDirection) { it.name }
        putMap("clipModes", s.clipModes) { it.name }
        putMap("clipTrim", s.clipTrim) { JSONArray().put(it.first).put(it.second) }
        putMap("clipFormat", s.clipFormat) { it.name }
        putMap("clipFill", s.clipFill) { it }
        putMap("clipRes", s.clipRes) { it.name }
        putMap("photoLooks", s.photoLooks) { it.toJson() }
    }.toString()

    /* ------------------------------------------------------------ restoring */

    /** Starts restoring the saved session into a fresh [st] (cold start). Imports wait for it via [awaitRestore]. */
    fun startRestore(ctx: Context, st: AppState, scope: CoroutineScope) {
        if (restoreJob != null) return
        val c = ctx.applicationContext
        restoreJob = scope.launch {
            try { restore(c, st) } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (_: Throwable) {
                // Keep the saved file aside instead of letting the next autosave replace it with a half-restored batch.
                withContext(NonCancellable + Dispatchers.IO) { synchronized(lock) { runCatching { File(c.filesDir, FILE).renameTo(File(c.filesDir, "$FILE.bak")) } } }
            } finally { restored = true }
        }
    }

    /** Marks the in-memory session as current (the process kept it), so saving can start right away. */
    fun markRestored() { if (restoreJob == null) restored = true }

    suspend fun awaitRestore() { restoreJob?.join() }

    private fun canOpen(ctx: Context, u: Uri): Boolean =
        try { ctx.contentResolver.openFileDescriptor(u, "r")?.use { true } ?: false } catch (_: Exception) { false }

    private suspend fun restore(ctx: Context, st: AppState) {
        val j = withContext(Dispatchers.IO) { read(ctx) } ?: return
        val vids = j.strings("videos"); val pics = j.strings("photos")

        // Clips: read again exactly like an import; anything that no longer opens is dropped.
        if (vids.isNotEmpty()) st.importing = 0 to vids.size
        val found = try {
            withContext(Dispatchers.IO) {
                vids.mapIndexedNotNull { i, s ->
                    val u = Uri.parse(s)
                    val r = if (!canOpen(ctx, u)) null else try { VideoProbe.probe(ctx, u) } catch (_: Exception) { null }
                    withContext(Dispatchers.Main) { st.importing = (i + 1) to vids.size }
                    r
                }
            }
        } finally { if (vids.isNotEmpty()) st.importing = null }
        val photos = if (pics.isEmpty()) emptyList() else {
            st.photoImporting = 0 to pics.size
            try {
                withContext(Dispatchers.IO) {
                    pics.mapIndexedNotNull { i, s ->
                        val u = Uri.parse(s)
                        val r = if (canOpen(ctx, u)) PhotoExporter.probe(ctx, u) else null
                        withContext(Dispatchers.Main) { st.photoImporting = (i + 1) to pics.size }
                        r
                    }
                }
            } finally { st.photoImporting = null }
        }

        val luts = st.lutList.map { it.id }.toSet()
        j.optDouble("newClipSqueeze", Double.NaN).takeIf { !it.isNaN() }?.let { st.newClipSqueeze = it.toFloat().coerceIn(1f, 3f) }
        st.squeezeChosen = j.optBoolean("squeezeChosen", st.squeezeChosen)
        st.customSqueeze = j.optBoolean("customSqueeze", st.customSqueeze)
        st.desqueezed = j.optBoolean("desqueezed", st.desqueezed)
        st.lutPreview = j.optBoolean("lutPreview", st.lutPreview)
        j.optJSONObject("photoDefault")?.toPhotoLook()?.let { st.photoDefault = it.forLuts(luts) }

        if (found.isNotEmpty()) {
            val known = st.videos.map { it.uri }.toSet()
            st.videos = found.filter { it.uri !in known } + st.videos
            val keys = found.associateBy { st.keyOf(it) }
            j.readMap("clipSqueeze", keys.keys) { o, k -> o.optDouble(k).toFloat().takeIf { it in 1f..9f } }.let { st.clipSqueeze.putAll(it) }
            st.tagPolicy.putAll(j.readMap("tagPolicy", keys.keys) { o, k -> enumOf<TagPolicy>(o.optString(k)) })
            st.clipLut.putAll(j.readMap("clipLut", keys.keys) { o, k -> o.optString(k).takeIf { it in luts } })
            st.clipStrength.putAll(j.readMap("clipStrength", keys.keys) { o, k -> o.optDouble(k).toFloat().takeIf { it in 0f..1f } })
            st.clipColor.putAll(j.readMap("clipColor", keys.keys) { o, k -> o.optJSONObject(k)?.toColor()?.takeIf { !it.isNeutral } })
            st.clipCrop.putAll(j.readMap("clipCrop", keys.keys) { o, k -> o.optDouble(k).toFloat().takeIf { it in 0.0005f..0.4f } })
            st.clipOrientation.putAll(j.readMap("clipOrientation", keys.keys) { o, k -> enumOf<Orientation>(o.optString(k)) })
            st.clipDirection.putAll(j.readMap("clipDirection", keys.keys) { o, k -> enumOf<Direction>(o.optString(k)) })
            st.clipModes.putAll(j.readMap("clipModes", keys.keys) { o, k -> enumOf<ExportMode>(o.optString(k)) })
            st.clipTrim.putAll(j.readMap("clipTrim", keys.keys) { o, k ->
                val dur = keys[k]?.durationMs ?: 0L
                o.optJSONArray(k)?.let { a -> a.optLong(0, -1) to a.optLong(1, -1) }
                    ?.takeIf { (a, b) -> a >= 0 && b - a >= 500 && b <= dur }
            })
            st.clipFormat.putAll(j.readMap("clipFormat", keys.keys) { o, k -> enumOf<OutFormat>(o.optString(k)) })
            st.clipFill.putAll(j.readMap("clipFill", keys.keys) { o, k -> if (o.has(k)) o.optBoolean(k) else null })
            st.clipRes.putAll(j.readMap("clipRes", keys.keys) { o, k -> enumOf<OutRes>(o.optString(k)) })
            found.forEach { st.clipSqueeze.putIfAbsent(st.keyOf(it), st.newClipSqueeze) }
            val sel = j.optString("selected").takeIf { it.isNotEmpty() }
            st.selected = st.videos.indexOfFirst { st.keyOf(it) == sel }.coerceAtLeast(0)
            st.memory.positionMs = 0
        }
        if (photos.isNotEmpty()) {
            st.photos = (photos + st.photos).distinctBy { it.uri.toString() }
            val keys = photos.map { it.uri.toString() }.toSet()
            st.photoLooks.putAll(j.readMap("photoLooks", keys) { o, k -> o.optJSONObject(k)?.toPhotoLook()?.forLuts(luts) })
            photos.forEach { st.photoLooks.putIfAbsent(it.uri.toString(), st.photoDefault) }
            enumOf<PhotoFormat>(j.optString("photoFormat"))?.let { st.photoFormat = it }
            val sel = j.optString("photoSel").takeIf { it.isNotEmpty() }
            st.photoSel = st.photos.indexOfFirst { it.uri.toString() == sel }.coerceAtLeast(0)
            enumOf<PhotoStep>(j.optString("photoStep"))?.let { st.photoStep = it }
        }
        st.normalizePhotoFormat()
        // Files that couldn't be opened are left out, but their read grants are kept: an SD card or a cloud file may
        // just be unavailable for the moment, and picking it again then works without asking (grants stay capped).
    }

    /* ------------------------------------------------------------ JSON helpers */

    private fun JSONObject.strings(name: String): List<String> =
        optJSONArray(name)?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotEmpty() } } } ?: emptyList()

    private inline fun <V> JSONObject.putMap(name: String, m: Map<String, V>, enc: (V) -> Any) {
        val o = JSONObject(); m.forEach { (k, v) -> o.put(k, enc(v)) }; put(name, o)
    }

    private inline fun <V : Any> JSONObject.readMap(name: String, keys: Set<String>, dec: (JSONObject, String) -> V?): Map<String, V> {
        val o = optJSONObject(name) ?: return emptyMap()
        val out = HashMap<String, V>()
        for (k in keys) if (o.has(k)) try { dec(o, k)?.let { out[k] = it } } catch (_: Exception) {}
        return out
    }

    private inline fun <reified E : Enum<E>> enumOf(name: String?): E? = name?.let { n -> enumValues<E>().firstOrNull { it.name == n } }

    private fun ColorAdjust.toJson() = JSONObject().put("e", exposure.toDouble()).put("c", contrast.toDouble())
        .put("s", saturation.toDouble()).put("t", temperature.toDouble()).put("ti", tint.toDouble())

    private fun JSONObject.toColor() = ColorAdjust(
        optDouble("e", 0.0).toFloat().coerceIn(-2f, 2f), optDouble("c", 0.0).toFloat().coerceIn(-1f, 1f),
        optDouble("s", 0.0).toFloat().coerceIn(-1f, 1f), optDouble("t", 0.0).toFloat().coerceIn(-1f, 1f),
        optDouble("ti", 0.0).toFloat().coerceIn(-1f, 1f))

    private fun PhotoLook.toJson() = JSONObject().put("sq", squeeze.toDouble()).put("v", vertical).apply { lutId?.let { put("lut", it) } }
        .put("ls", lutStrength.toDouble()).put("color", color.toJson()).put("crop", crop.toDouble())

    private fun JSONObject.toPhotoLook() = PhotoLook(
        optDouble("sq", 1.33).toFloat().coerceIn(1f, 3f), optBoolean("v", false), optString("lut").takeIf { it.isNotEmpty() },
        optDouble("ls", 1.0).toFloat().coerceIn(0f, 1f), optJSONObject("color")?.toColor() ?: ColorAdjust(),
        optDouble("crop", 0.0).toFloat().coerceIn(0f, 0.4f))

    /** A LUT that was deleted from the library meanwhile is dropped. */
    private fun PhotoLook.forLuts(ids: Set<String>) = if (lutId != null && lutId !in ids) copy(lutId = null) else this
}
