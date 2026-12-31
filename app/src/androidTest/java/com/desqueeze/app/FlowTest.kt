package com.desqueeze.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * What happens around an export and in the editor, in the real app: batches, cancelling, turning the phone, leaving and
 * coming back, a full phone, shares, damaged files, Back, and the live preview. Uses the clips and photos of
 * tools/feature-check; screenshots go to files/feature-out/shots, where check_shots.py measures the previews.
 */
@RunWith(AndroidJUnit4::class)
class FlowTest {
    private val ins = InstrumentationRegistry.getInstrumentation()
    private val ctx = ins.targetContext
    private val root = File(ctx.filesDir, "features")
    private val shots = File(ctx.filesDir, "feature-out/shots").apply { mkdirs() }
    private var app: ActivityScenario<MainActivity>? = null
    private val st get() = ExportController.state!!
    private val FOLDER = "FlowTest"

    private fun clip(name: String) = Uri.fromFile(File(root, "clips").listFiles()!!.first { it.name.startsWith("$name.") })
    private fun photo(name: String) = Uri.fromFile(File(root, "photos/$name"))
    private fun <T> main(f: () -> T): T { var r: Result<T>? = null; ins.runOnMainSync { r = runCatching(f) }; return r!!.getOrThrow() }
    private fun until(what: String, ms: Long = 20_000, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (main(ok)) return; Thread.sleep(50) }
        throw AssertionError("Timed out: $what (status '${st.status}', runs ${st.runs.map { "${it.name}:${it.state}:${it.pct}:${it.note}" }})")
    }

    /** A process that has just started: nothing in memory, [keepSession] says whether the saved batch is still on disk. */
    private fun coldStart(keepSession: Boolean = false) {
        ExportController.state?.let { s -> if (s.busy) { main { ExportController.cancel(s) }; until("cancel at reset") { !s.busy } } }
        ExportController.state = null
        SessionStore::class.java.declaredFields.forEach { f ->
            f.isAccessible = true
            if (f.name == "restoreJob") f.set(SessionStore, null); if (f.name == "restored") f.setBoolean(SessionStore, false) }
        if (!keepSession) File(ctx.filesDir, "session.json").delete()
    }

    @Before fun setUp() {
        assumeTrue("no test files on this device", File(root, "clips/cases.json").exists())
        if (Build.VERSION.SDK_INT >= 33) ins.uiAutomation.grantRuntimePermission(ctx.packageName, "android.permission.POST_NOTIFICATIONS")
        Settings(ctx).apply { notifAsked = true; folder = FOLDER; followRecommendation = false; mode = ExportMode.REENCODE; defaultSqueeze = 1.33f }
        coldStart()
        ExportController.exporter = null
        clearGallery()
        app = ActivityScenario.launch(MainActivity::class.java); clearBoxes()
    }
    @After fun tearDown() {
        ins.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0)
        if (ExportController.state != null) coldStart()
        runCatching { app?.close() }; clearGallery()   // a share opens a second copy of the screen, which the scenario doesn't know
        Settings(ctx).apply { folder = "AnamorphicDesqueeze"; followRecommendation = true; mode = ExportMode.LOSSLESS }
        ins.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
    }

    private fun gallery(images: Boolean = false): List<String> {
        val c = if (images) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val q = if (Build.VERSION.SDK_INT >= 30) android.os.Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE) } else null
        val uri = if (Build.VERSION.SDK_INT >= 30) c else @Suppress("DEPRECATION") MediaStore.setIncludePending(c)
        return ctx.contentResolver.query(uri, arrayOf("_display_name", "relative_path", "is_pending"), q, null)!!.use { r ->
            generateSequence { if (r.moveToNext()) r else null }.filter { r.getString(1).contains(FOLDER) }.map { r.getString(0) + if (r.getInt(2) == 1) " (unfinished)" else "" }.toList() }
    }
    private fun clearGallery() { for (c in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI))
        runCatching { ctx.contentResolver.delete(c, "relative_path like ?", arrayOf("%$FOLDER%")) } }
    private fun temps() = ctx.cacheDir.listFiles()!!.filter { f -> listOf("export", "trim_", "photo_", "dng_", "muxcheck_").any { f.name.startsWith(it) } }.map { it.name }

    private fun load(vararg names: String) {
        main { importClips(ctx, st, Settings(ctx), names.map { clip(it) }, append = false) }
        until("reading ${names.size} clips", 60_000) { st.importing == null && st.videos.size == names.size }
    }
    private fun export() = main { startExport(ctx, st, ExportController.exporter!!) }
    private fun done(ms: Long = 240_000) = until("the export to finish", ms) { !st.busy && st.exportDone != null }
    /** Closes the emulator's own "Pixel Launcher isn't responding" boxes, which would cover the app and take its taps. */
    private fun clearBoxes() {
        repeat(5) {
            val root = ins.uiAutomation.rootInActiveWindow ?: return
            if (root.packageName != "android") return
            val b = listOf("Close app", "Wait", "OK").firstNotNullOfOrNull { t -> root.findAccessibilityNodeInfosByText(t)?.firstOrNull { it.isClickable } } ?: return
            b.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK); Thread.sleep(700)
        }
    }
    /** Presses the button with [text], the way a finger (or TalkBack) would; Compose's own test rule would stop the app's clock. */
    private fun tap(text: String) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) {
            clearBoxes()
            // Compose doesn't answer a search by text, so the tree is walked.
            fun find(n: android.view.accessibility.AccessibilityNodeInfo?): android.view.accessibility.AccessibilityNodeInfo? =
                if (n == null || n.text?.toString() == text || n.contentDescription?.toString() == text) n else (0 until n.childCount).firstNotNullOfOrNull { find(n.getChild(it)) }
            val label = find(ins.uiAutomation.rootInActiveWindow); var n = label
            while (n != null && !n.isClickable) n = n.parent
            if (n != null && n.isEnabled && n.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) return
            // Android 16's test connection now and then holds an outdated copy of the screen, whose buttons can't be pressed. A touch
            // on the spot is what a person does, so it's as good a test: whoever called looks at what it did.
            if (label != null && label.isEnabled && end - System.currentTimeMillis() < 9_000) {
                val r = android.graphics.Rect(); label.getBoundsInScreen(r)
                android.util.Log.i("FlowTest", "touching “$text” at $r: clickable=${n != null} enabled=${n?.isEnabled}")
                val t = android.os.SystemClock.uptimeMillis()
                for ((i, act) in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP).withIndex()) {
                    val e = android.view.MotionEvent.obtain(t, t + i * 60, act, r.exactCenterX(), r.exactCenterY(), 0)
                    e.source = android.view.InputDevice.SOURCE_TOUCHSCREEN; ins.uiAutomation.injectInputEvent(e, true); e.recycle(); Thread.sleep(60)
                }
                return
            }
            Thread.sleep(200)
        }
        fun texts(n: android.view.accessibility.AccessibilityNodeInfo?): List<String> = if (n == null) emptyList() else
            listOfNotNull((n.text ?: n.contentDescription)?.toString()?.let { if (n.isEnabled) it else "$it (off)" }) + (0 until n.childCount).flatMap { texts(n.getChild(it)) }
        val root = ins.uiAutomation.rootInActiveWindow
        throw AssertionError("no “$text” button to press; on screen: ${root?.packageName} ${texts(root)}; the app: busy=${st.busy || st.photoBusy} ${st.screen} ${st.photoStep}")
    }
    /** Whether the video preview has anything but black on it. */
    private fun pictureShown(): Boolean {
        fun find(v: android.view.View): android.view.TextureView? = v as? android.view.TextureView
            ?: (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        var shown = false
        app!!.onActivity { a -> find(a.window.decorView)?.getBitmap(8, 8)?.let { b ->
            val px = IntArray(64); b.getPixels(px, 0, 8, 0, 0, 8, 8); b.recycle(); shown = px.any { it and 0xFFFFFF != 0 } } }
        return shown
    }
    private fun shot(name: String, spec: JSONObject? = null) {
        clearBoxes()
        Thread.sleep(500)
        val b = ins.uiAutomation.takeScreenshot() ?: return
        File(shots, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        spec?.let { File(shots, "$name.json").writeText(it.toString()) }
    }

    // ------------------------------------------------------------ exports

    @Test fun batchSurvivesTurningAndLeaving() {
        load("base", "rot90", "sparse", "f60", "portrait")
        main { st.clipSqueeze[st.keyOf(st.videos[1])] = 1.5f; st.clipModes[st.keyOf(st.videos[3])] = ExportMode.LOSSLESS }
        export(); until("the first progress") { st.progress > 0.02f }
        ins.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90); Thread.sleep(1500)
        app!!.recreate()
        ctx.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        done()
        assertEquals("exported", 5, st.exportDone!!.ok)
        val g = gallery().sorted()
        assertEquals("$g", 5, g.size); assertTrue("$g", g.none { "unfinished" in it })
        assertTrue("its own squeeze in the name: $g", g.any { "rot90" in it && "1.5X" in it })
        assertTrue("$g", g.any { "f60" in it && "1.33X" in it }); assertEquals(emptyList<String>(), temps())
    }

    @Test fun cancelLeavesNothingAndExportsAgain() {
        for (mode in listOf(ExportMode.REENCODE, ExportMode.LOSSLESS)) {
            load("sparse", "f120", "base")
            main { st.videos.forEach { st.clipModes[st.keyOf(it)] = mode } }
            export(); if (mode == ExportMode.REENCODE) until("some progress") { st.progress > 0.05f }
            main { ExportController.cancel(st) }
            until("the export to stop after Cancel", 8_000) { !st.busy }
            val g = gallery(); assertTrue("$mode left $g", g.none { "unfinished" in it }); assertEquals("$mode", emptyList<String>(), temps())
            val before = g.size
            export(); done()
            assertEquals("$mode: every clip after a cancel", 3, st.exportDone!!.ok); assertEquals(before + 3, gallery().size)
            clearGallery(); main { st.exportDone = null }
        }
    }

    @Test fun cancelRightAfterTheStartIsSafe() {
        // Before anything has been written, Android's muxer can't be stopped the usual way.
        load("sparse", "base")
        for (wait in listOf(0L, 60L, 150L, 300L, 600L, 1000L)) {
            export(); Thread.sleep(wait); main { ExportController.cancel(st) }
            until("the export to stop after Cancel", 8_000) { !st.busy }; assertEquals(emptyList<String>(), temps())
        }
        export(); done(); assertEquals(2, st.exportDone!!.ok)
    }

    @Test fun oneBadClipDoesNotStopTheBatch() {
        load("base", "prores", "tiny"); export(); done()
        assertEquals(2, st.exportDone!!.ok); assertEquals(1, st.exportDone!!.failed)
        assertEquals(RunState.FAILED, st.runs[1].state)
        val why = st.results.first { it.startsWith("✗") }
        assertTrue("says what to do instead: $why", why.contains("Lossless"))
    }

    @Test fun fullPhoneSaysSoAndRecovers() {
        load("sparse")
        val fill = File(ctx.filesDir, "fill"); val free = ctx.filesDir.usableSpace
        assumeTrue("only on an emulator, and one with little space", Build.HARDWARE in setOf("ranchu", "goldfish") && free < 12L shl 30)
        java.io.RandomAccessFile(fill, "rw").use { f -> var left = free - (3 shl 20)
            // In pieces, down to about 40 kB free: the file system keeps a little for itself.
            var at = 0L; for (piece in listOf(256L shl 20, 16L shl 20, 1L shl 20, 128L shl 10, 16L shl 10)) while (true) {
                try { android.system.Os.posix_fallocate(f.fd, at, piece); at += piece } catch (_: Exception) { break } } }
        try {
            export(); done()
            // Android 10 throws out other apps' caches when it runs low: then there was room after all.
            assumeTrue("the phone made room", st.exportDone!!.ok == 0 || Build.VERSION.SDK_INT > 29)
            assertEquals("nothing can be saved on a full phone", 0, st.exportDone!!.ok)
            val why = st.results.joinToString(); assertTrue("says the storage is full: $why", Regex("storage|space", RegexOption.IGNORE_CASE).containsMatchIn(why))
        } finally { fill.delete() }
        assertEquals(emptyList<String>(), gallery()); assertEquals(emptyList<String>(), temps())
        main { st.exportDone = null }; export(); done(); assertEquals(1, st.exportDone!!.ok)
    }

    // ------------------------------------------------------------ the batch and its settings

    @Test fun replacingWithADamagedFileKeepsTheClips() {
        load("base", "rot90")
        main { importClips(ctx, st, Settings(ctx), listOf(clip("text"), clip("empty")), append = false) }
        until("an error about the damaged files") { st.importing == null && st.status.isNotEmpty() }
        assertEquals("the clips that were there", 2, st.videos.size)
    }

    @Test fun sessionComesBackWithItsEdits() {
        load("base", "rot90", "portrait")
        main { val k = st.videos.map { st.keyOf(it) }
            st.clipSqueeze[k[0]] = 1.8f; st.clipTrim[k[0]] = 500L to 1500L; st.clipCrop[k[1]] = .05f; st.clipFormat[k[1]] = OutFormat.VERTICAL; st.clipFill[k[1]] = true
            st.clipColor[k[2]] = ColorAdjust(exposure = .5f); st.clipOrientation[k[2]] = Orientation.HORIZONTAL; st.tagPolicy[k[0]] = TagPolicy.KEEP; st.selected = 1 }
        app!!.moveToState(Lifecycle.State.CREATED); Thread.sleep(1500); app!!.close()
        coldStart(keepSession = true); app = ActivityScenario.launch(MainActivity::class.java)
        until("the batch to come back") { ExportController.state?.videos?.size == 3 && st.importing == null }
        Thread.sleep(300)
        main { val v = st.videos
            assertEquals(1.8f, st.squeezeFor(v[0]), .001f); assertEquals(500L to 1500L, st.trimFor(v[0])); assertEquals(.05f, st.cropFor(v[1]), .001f)
            assertEquals(OutFormat.VERTICAL, st.formatOf(v[1])); assertTrue(st.fillOf(v[1])); assertEquals(.5f, st.colorFor(v[2]).exposure, .001f)
            assertEquals(Orientation.HORIZONTAL, st.orientationOf(v[2])); assertEquals(1, st.selected) }
    }

    @Test fun editingOnePhotoLeavesTheOthersAlone() {
        main { ExportController.scope.launchPhotos(listOf(photo("exif1.jpg"), photo("exif6.jpg"), photo("plain.png"))) }
        until("the photos") { st.photos.size == 3 && st.photoImporting == null }
        val before = main { st.photos.map { st.lookOf(it) } }
        main { st.photoSel = 0; st.photoLook = st.photoLook.copy(squeeze = 2f, crop = .1f, color = ColorAdjust(exposure = 1f)) }
        val after = main { st.photos.map { st.lookOf(it) } }
        assertEquals(2f, after[0].squeeze, .001f); assertEquals("photo 2", before[1], after[1]); assertEquals("photo 3", before[2], after[2])
        // A photo added now starts with the settings used last.
        main { ExportController.scope.launchPhotos(listOf(photo("plain.webp"))) }
        until("the fourth photo") { st.photos.size == 4 }
        assertEquals(2f, main { st.lookOf(st.photos[3]).squeeze }, .001f)
    }
    private fun CoroutineScope.launchPhotos(u: List<Uri>) { launch { addPhotos(ctx, st, u) } }

    // ------------------------------------------------------------ shares

    private fun toGallery(f: File, image: Boolean): Uri {
        val c = if (image) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val u = ctx.contentResolver.insert(c, ContentValues().apply { put("_display_name", "in_" + f.name); put("mime_type", if (image) "image/jpeg" else "video/mp4")
            put("relative_path", (if (image) "Pictures/" else "Movies/") + FOLDER) })!!
        ctx.contentResolver.openOutputStream(u)!!.use { o -> f.inputStream().use { it.copyTo(o) } }; return u
    }

    @Test fun sharesAreTakenIn() {
        val v = toGallery(File(root, "clips/base.avc.mp4"), false); val p = toGallery(File(root, "photos/exif1.jpg"), true)
        app!!.close(); coldStart()
        app = ActivityScenario.launch(Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, v))
        until("the shared clip") { ExportController.state?.videos?.size == 1 }
        assertTrue(st.videos[0].name.startsWith("in_base"))
        // Shared while the app is open, a clip and a photo together, the same clip twice.
        app!!.onActivity { it.startActivity(Intent(it, MainActivity::class.java).setAction(Intent.ACTION_SEND_MULTIPLE).setType("*/*").addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(v, p, toGallery(File(root, "clips/tiny.avc.mp4"), false)))) }
        until("the shared photo and second clip") { st.photos.size == 1 && st.videos.size == 2 && st.importing == null }
    }

    // ------------------------------------------------------------ Back, screens and the preview

    private fun back() { clearBoxes(); ins.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); Thread.sleep(700) }

    @Test fun backGoesOneStepBack() {
        load("base"); main { st.step = Step.Look }; Thread.sleep(800)
        back(); assertEquals("Back from Look", Step.Frame, main { st.step }); assertEquals(Lifecycle.State.RESUMED, app!!.state)
        back(); assertEquals("Back from Frame", Step.Clips, main { st.step }); assertEquals(Lifecycle.State.RESUMED, app!!.state)
        main { ExportController.scope.launchPhotos(listOf(photo("exif1.jpg"))); st.screen = Screen.Photos }
        until("the photo") { st.photos.size == 1 && st.photoStep == PhotoStep.Edit }; Thread.sleep(800)
        back(); assertEquals("Back from editing a photo", PhotoStep.Photos to Screen.Photos, main { st.photoStep to st.screen })
        back(); assertEquals(Screen.Main, main { st.screen })
    }

    @Test fun everyScreen() {
        load("base", "rot90"); shot("1-clips")
        for ((i, s) in Step.entries.withIndex()) if (i > 0) { main { st.step = s }; Thread.sleep(2500); shot("${i + 1}-${s.name.lowercase()}") }
        main { st.screen = Screen.Settings }; Thread.sleep(900); shot("5-settings"); main { st.screen = Screen.Luts }; Thread.sleep(900); shot("6-luts")
        main { st.screen = Screen.Limits }; Thread.sleep(1500); shot("7-limits")
        main { ExportController.scope.launchPhotos(listOf(photo("exif1.jpg"), photo("raw.dng"))); st.screen = Screen.Photos }
        until("the photos") { st.photos.size == 2 }; Thread.sleep(2500); shot("8-photo-edit"); main { st.photoStep = PhotoStep.Export }; Thread.sleep(1200); shot("9-photo-save")
        main { st.screen = Screen.Main; st.step = Step.Frame }
        ins.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90); Thread.sleep(3500); shot("10-landscape-frame")
        main { st.step = Step.Export }; Thread.sleep(1800); shot("11-landscape-export")
        main { st.theme = ThemeMode.LIGHT }; ins.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_0); Thread.sleep(2500); shot("12-light-export")
        assertFalse(main { st.busy })
    }

    @Test fun previewShowsWhatIsExported() {
        val m = LutManager(ctx); m.importAll(listOf(Uri.fromFile(File(root, "luts/warm33.cube")) to "warm33.cube")); main { st.lutList = m.list() }
        val warm = m.list().first { it.name == "warm33" }.id
        fun look(name: String, clip: String, spec: JSONObject, set: () -> Unit) {
            load(clip); main { st.guides = Guides(); st.memory.playing = false; set() }; main { st.step = Step.Look }
            // The picture has to come by itself while paused; slow machines get time for it, and how long it took is in the log.
            val t = System.currentTimeMillis(); while (!pictureShown() && System.currentTimeMillis() - t < 25_000) Thread.sleep(250)
            android.util.Log.i("FlowTest", "preview-$name: ${if (pictureShown()) "picture" else "STILL BLACK"} after ${System.currentTimeMillis() - t} ms")
            Thread.sleep(3000); shot("preview-$name", spec.put("clip", clip).put("mode", "reencode")); main { st.step = Step.Clips }; Thread.sleep(500)
        }
        fun spec(squeeze: Double) = JSONObject().put("squeeze", squeeze)
        val key = { st.keyOf(st.videos[0]) }
        look("plain", "base", spec(1.33)) {}
        look("wide", "base", spec(2.0)) { st.squeeze = 2f }
        look("crop", "base", spec(1.33).put("crop", .1)) { st.crop = .1f }
        look("lut", "base", spec(1.33).put("lut", "warm33")) { st.lutId = warm }
        look("color", "base", spec(1.33).put("color", JSONObject().put("exposure", 1.0).put("saturation", -.5))) { st.color = ColorAdjust(exposure = 1f, saturation = -.5f) }
        look("rot90", "rot90", spec(1.33)) {}
        look("rot180", "rot180", spec(1.33)) {}
        look("portrait-override", "base", spec(1.33).put("orientation", "VERTICAL")) { st.clipOrientation[key()] = Orientation.VERTICAL }
        look("rot90-landscape", "rot90", spec(1.33).put("orientation", "HORIZONTAL").put("lut", "warm33")) { st.clipOrientation[key()] = Orientation.HORIZONTAL; st.lutId = warm }
        if (DeviceCaps.canDecode("HEVC", 10) || Build.VERSION.SDK_INT >= 34) {
            look("hlg", "hlg", spec(1.33)) {}; look("hlg-lut", "hlg", spec(1.33).put("lut", "warm33")) { st.lutId = warm }
        }
    }

    @Test fun scopesReadTheChart() {
        load("base"); main { st.memory.playing = false; st.step = Step.Frame; st.desqueezed = true }
        for (s in Scope.entries.filter { it != Scope.OFF }) {
            main { st.scope = s; st.scopeStats = null; st.scopeLarge = true }
            until("a reading of the picture from $s", 60_000) { st.scopeStats.let { it != null && it.p50 > 1 } }; Thread.sleep(700); shot("scope-${s.name.lowercase()}")
            val r = main { st.scopeStats!! }
            assertEquals("$s: the grey background is 45 IRE", 45f, r.p50, 1.5f)
            assertEquals("$s: nothing is clipped", 0f, r.clippedPct, .2f); assertEquals("$s: nothing is crushed", 0f, r.crushedPct, .2f)
        }
    }

    @Test fun hurriedTapsDoNotCrash() {
        load("base", "rot90", "sparse")
        repeat(12) { i -> main { st.step = listOf(Step.Frame, Step.Look, Step.Export, Step.Look)[i % 4]; st.selected = i % 3; st.color = ColorAdjust(contrast = i / 20f); st.squeeze = 1f + i / 10f }; Thread.sleep(180) }
        Thread.sleep(2500); assertEquals(Lifecycle.State.RESUMED, app!!.state)
    }

    @Test fun photosAreSavedAndCancelled() {
        main { ExportController.scope.launchPhotos((1..8).map { photo("exif$it.jpg") } + photo("raw.dng")); st.screen = Screen.Photos }
        until("the photos") { st.photos.size == 9 }
        main { st.photoStep = PhotoStep.Export }; Thread.sleep(900)
        tap("Save 9 photos"); until("a photo saved") { st.photoRuns.any { it.state == RunState.DONE } }
        main { st.photoCancel = true }; until("saving to stop") { !st.photoBusy }
        val n = st.photoRuns.count { it.state == RunState.DONE }; assertTrue("$n", n in 1..8); assertEquals(n, gallery(true).size); assertTrue(gallery(true).none { "unfinished" in it })
        assertEquals(emptyList<String>(), temps())
        tap("Save 9 photos"); until("saving again", 90_000) { !st.photoBusy && st.photoRuns.count { it.state == RunState.DONE } == 9 }
    }
}
