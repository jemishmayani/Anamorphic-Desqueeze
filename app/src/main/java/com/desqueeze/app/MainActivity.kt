package com.desqueeze.app

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = applicationContext
        val settings = Settings(app); val luts = LutManager(app)
        Diag.init(app)
        SessionStore.init(app)
        // One state per process: an export running in the background is still here when you come back.
        val fresh = ExportController.state == null
        val state = ExportController.state ?: AppState(settings, luts).also { ExportController.state = it }
        if (ExportController.exporter == null) ExportController.exporter = Exporter(app, settings, luts)
        this.settings = settings; this.state = state
        // A new process: bring back the batch Android may have closed in the background (imports wait for it).
        // Opening the app by sharing clips to it starts a new batch with just those clips, not the old one plus them.
        val sharing = savedInstanceState == null && intent?.action in setOf(android.content.Intent.ACTION_SEND, android.content.Intent.ACTION_SEND_MULTIPLE)
        if (fresh && !sharing) SessionStore.startRestore(app, state, ExportController.scope) else SessionStore.markRestored()
        // After a restart the share was already handled by the earlier instance (its file grants are gone too).
        if (savedInstanceState == null) handleShare(intent)
        lifecycleScope.launch { SessionStore.autosave(app, state) }
        if (!processStarted) {
            processStarted = true
            installCrashHandler(app)
            // Reading the last crash or Android's exit record touches files and system services: not on the main thread.
            lifecycleScope.launch {
                val log = withContext(Dispatchers.IO) {
                    // Temp files of an export Android killed mid-way (nothing can be exporting yet in a new process).
                    try { Exporter.sweepTemp(app) } catch (_: Throwable) {}
                    try {
                        val crashFile = java.io.File(app.filesDir, CRASH_FILE)
                        if (crashFile.exists()) { val t = crashFile.readText(); crashFile.delete(); Diag.previousExit(app); t }
                        else Diag.previousExit(app)
                    } catch (_: Throwable) { null }
                }
                if (log != null) state.crashLog = log
            }
        }
        setContent {
            val dark = when (state.theme) { ThemeMode.DARK -> true; ThemeMode.LIGHT -> false; else -> isSystemInDarkTheme() }
            AppTheme(dark, state.accent) {
                // Liquid glass: everything floats over a blurred copy of the clip (or photo) you're working on.
                val backdrop = when (state.screen) {
                    Screen.Photos -> null
                    else -> state.videos.getOrNull(state.selected)?.thumb
                }
                val backdropImg = remember(backdrop) { backdrop?.asImageBitmap() }
                Surface(Modifier.fillMaxSize(), color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground) {
                    GlassBackdrop(backdropImg)
                    state.crashLog?.let { log -> CrashDialog(log) { state.crashLog = null } }
                    // Back goes to the page before, and leaves the app only from the first one (or while exporting, when the pages
                    // are locked: the export carries on in the background).
                    BackHandler(state.screen == Screen.Main && state.step != Step.Clips && !state.busy) { state.step = Step.entries[state.step.ordinal - 1] }
                    val photoBack = state.screen == Screen.Photos && state.photoStep != PhotoStep.Photos && !state.photoBusy
                    BackHandler(photoBack) { state.photoStep = PhotoStep.entries[state.photoStep.ordinal - 1] }
                    BackHandler(state.screen != Screen.Main && !photoBack) {
                        state.screen = when (state.screen) { Screen.Limits -> Screen.Settings; Screen.Luts -> state.lutsBack; else -> Screen.Main }
                    }
                    AnimatedContent(state.screen, label = "nav", transitionSpec = {
                        val fwd = targetState.ordinal > initialState.ordinal
                        smoothSlide(fwd, 8)
                    }) { s ->
                        if (s == Screen.Main) MainScreen(state, settings, luts)
                        // Settings-type pages stay a comfortable reading width on tablets and in landscape.
                        else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.widthIn(max = 760.dp).fillMaxSize()) {
                                when (s) {
                                    Screen.Settings -> SettingsScreen(state, settings, luts)
                                    Screen.Limits -> LimitsScreen { state.screen = Screen.Settings }
                                    Screen.Luts -> LutLibraryScreen(state, luts) { state.screen = state.lutsBack }
                                    Screen.Photos -> PhotosScreen(state, settings, luts) { state.screen = Screen.Main }
                                    else -> {}
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    private lateinit var settings: Settings
    private lateinit var state: AppState

    override fun onStop() {
        super.onStop()
        SessionStore.saveNow(this, state)
    }

    companion object {
        private const val CRASH_FILE = "last_crash.txt"
        /** The crash handler and the previous-exit check run once per process, not on every activity start. */
        private var processStarted = false

        /** Writes a crash report for the next start. Holds only the application context. */
        private fun installCrashHandler(app: android.content.Context) {
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                try {
                    java.io.File(app.filesDir, CRASH_FILE).writeText(Diag.header(app) + "\n\nThread: ${t.name}\n\nLast export steps:\n" +
                        Diag.lastSteps() + "\n\n" + e.stackTraceToString().take(6000))
                } catch (_: Throwable) {}
                previous?.uncaughtException(t, e)
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent); setIntent(intent); handleShare(intent)
    }

    /** "Share to De-Squeeze": add the shared videos and jump to the clip list. */
    private fun handleShare(intent: android.content.Intent?) {
        if (intent == null || intent.getBooleanExtra("handled", false)) return
        val uris: List<Uri> = when (intent.action) {
            android.content.Intent.ACTION_SEND -> listOfNotNull(androidx.core.content.IntentCompat.getParcelableExtra(intent, android.content.Intent.EXTRA_STREAM, Uri::class.java))
            android.content.Intent.ACTION_SEND_MULTIPLE -> androidx.core.content.IntentCompat.getParcelableArrayListExtra(intent, android.content.Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList()
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        intent.putExtra("handled", true)
        // Photos go to the Photos screen; videos to the clip list (a mixed share does both, showing Photos).
        val (images, videos) = uris.partition { u ->
            (contentResolver.getType(u) ?: intent.type)?.startsWith("image/") == true }
        if (videos.isNotEmpty()) {
            state.screen = Screen.Main; state.step = Step.Clips
            // Added to the batch (a restored or running batch is kept; with no clips this is the same as replacing).
            importClips(this, state, settings, videos, append = true)
        }
        if (images.isNotEmpty()) {
            state.screen = Screen.Photos
            lifecycleScope.launch { addPhotos(this@MainActivity, state, images) }
        }
    }
}

/* ---------------------------------------------------------------- Main */

@Composable
fun Section(title: String, trailing: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) =
    Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f)); trailing?.invoke()
        }
        content()
    }

/** The app icon, drawn live: oval bokeh crossed by an anamorphic flare. */
@Composable
fun BrandMark(modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    val ink = c.onPrimary
    Canvas(modifier.clip(androidx.compose.foundation.shape.CircleShape).background(c.primary)) {
        val w = size.width; val h = size.height
        drawLine(ink, Offset(w * 0.08f, h / 2), Offset(w * 0.92f, h / 2), strokeWidth = h * 0.04f)
        drawOval(ink, Offset(w * 0.22f, h * 0.35f), Size(w * 0.56f, h * 0.30f), style = Stroke(h * 0.065f))
    }
}

@Composable
fun ExportingPlaceholder(ratio: Float, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { Box(Modifier.fillMaxWidth().aspectRatio(maxOf(ratio, 16f / 9f)).clip(RoundedCornerShape(16.dp))
        .background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            FlareLine(Modifier.width(160.dp))
            Spacer(Modifier.height(12.dp))
            Text("Preview paused while exporting", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    } }
}

@Composable
fun EmptyPreview(onPick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(16.dp)).background(c.surfaceContainer)
            .border(1.dp, c.outlineVariant, RoundedCornerShape(16.dp)).clickable(onClick = onPick),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.size(width = 120.dp, height = 40.dp)) {
                drawLine(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Transparent, c.primary, Color.Transparent)),
                    Offset(0f, size.height / 2), Offset(size.width, size.height / 2), strokeWidth = 3f)
                val ow = size.width * 0.56f
                drawOval(c.onSurface.copy(alpha = 0.85f), Offset((size.width - ow) / 2, 2f), Size(ow, size.height - 4f), style = Stroke(5f))
            }
            Spacer(Modifier.height(14.dp))
            Button(onClick = onPick, shape = androidx.compose.foundation.shape.CircleShape) { Text("Choose video") }
            Spacer(Modifier.height(8.dp))
            Text("MP4 or MOV, HEVC or H.264. Pick several to batch.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        }
    }
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ViewToggle(desqueezed: Boolean, held: Boolean = false, onChange: (Boolean) -> Unit) {
    // While the preview is held, it shows the squeezed original, so the toggle shows that too.
    val shown = desqueezed && !held
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        listOf(false to "Squeezed", true to "De-squeezed").forEachIndexed { i, (d, label) ->
            SegmentedButton(selected = shown == d, onClick = { onChange(d) },
                shape = SegmentedButtonDefaults.itemShape(i, 2)) { Text(if (held && !d && desqueezed) "Squeezed (holding)" else label) }
        }
    }
}

/**
 * Screen / step change: the new content eases in from the side (slightly delayed, so its first frame is ready),
 * the old one eases out the other way, with standard Material easing and no clipping while sizes change.
 */
fun smoothSlide(forward: Boolean, fraction: Int): androidx.compose.animation.ContentTransform {
    val ease = androidx.compose.animation.core.FastOutSlowInEasing
    val enter = androidx.compose.animation.fadeIn(tween(240, delayMillis = 50, easing = androidx.compose.animation.core.LinearOutSlowInEasing)) +
        androidx.compose.animation.slideInHorizontally(tween(320, easing = ease)) { if (forward) it / fraction else -it / fraction }
    val exit = androidx.compose.animation.fadeOut(tween(140, easing = androidx.compose.animation.core.FastOutLinearInEasing)) +
        androidx.compose.animation.slideOutHorizontally(tween(320, easing = ease)) { if (forward) -it / (fraction * 2) else it / (fraction * 2) }
    return androidx.compose.animation.ContentTransform(enter, exit, sizeTransform = androidx.compose.animation.SizeTransform(clip = false))
}

@kotlin.OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MethodToggle(mode: ExportMode, tagLabel: String?, enabled: Boolean, onChange: (ExportMode) -> Unit) {
    // The first choice is named for what it will do with this clip: copy (Lossless) or bake edits in ([tagLabel], e.g. "Tagged + LUT").
    val options = listOf(if (tagLabel != null) ExportMode.TAGGED else ExportMode.LOSSLESS, ExportMode.REENCODE)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, m ->
            SegmentedButton(selected = (mode == ExportMode.REENCODE) == (m == ExportMode.REENCODE), onClick = { onChange(m) }, enabled = enabled,
                shape = SegmentedButtonDefaults.itemShape(i, options.size)) { Text(if (m == ExportMode.TAGGED) tagLabel!! else m.label, maxLines = 1) }
        }
    }
}

@Composable
fun CrashDialog(log: String, onClose: () -> Unit) {
    val ctx = LocalContext.current
    AlertDialog(onDismissRequest = onClose,
        title = { Text("The app closed unexpectedly") },
        text = { Column {
            Text("Copy this report and send it to get the problem fixed.", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(10.dp))
            Text(log.take(1500), style = MaterialTheme.typography.bodySmall.merge(Mono),
                modifier = Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()))
        } },
        confirmButton = { TextButton(onClick = {
            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
            cm.setPrimaryClip(android.content.ClipData.newPlainText("crash report", log)); onClose()
        }) { Text("Copy report") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Close") } })
}

fun specLine(v: VideoInfo) = buildString {
    append("${v.displayW}×${v.displayH}, ${v.codec} ${v.bitDepth}-bit")
    v.footage.chroma?.let { append(" $it") }
    if (v.fps > 0) append(", ${fmtFps(v.fps)}")
    lookLabel(v.footage.gamma)?.let { append(", $it") }
    v.footage.camera?.let { append(", $it") }
    if (!v.hasAudio) append(", no audio")
}

@Composable
fun SqueezeChips(st: AppState) {
    val presetMatch = PRESETS.any { kotlin.math.abs(it - st.squeeze) < 0.001f }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(PRESETS) { _, p ->
            val sel = !st.customSqueeze && kotlin.math.abs(p - st.squeeze) < 0.001f
            FilterChip(selected = sel, enabled = !st.busy,
                onClick = { st.squeeze = p; st.customSqueeze = false; st.squeezeChosen = true },
                label = { Text(fmtSqueeze(p), style = LocalTextStyle.current.merge(Mono)) },
                leadingIcon = if (sel) { { Icon(Icons.Default.Check, null, Modifier.size(16.dp)) } } else null)
        }
        item {
            FilterChip(selected = st.customSqueeze || !presetMatch, enabled = !st.busy,
                onClick = { st.customSqueeze = true; st.squeezeChosen = true }, label = { Text("Custom") })
        }
    }
    AnimatedVisibility(st.customSqueeze || !presetMatch) {
        // The text is the user's while they type: it's only rewritten when the factor changes elsewhere (slider,
        // another clip) or when the field loses focus, so "1." or "1,5" can be typed without being reformatted.
        var text by remember { mutableStateOf(fmtFactor(st.squeeze)) }
        var focused by remember { mutableStateOf(false) }
        LaunchedEffect(st.squeeze) {
            val typed = parseFactor(text)
            if (typed == null || Math.round(typed * 100) / 100f != st.squeeze) { if (!focused || typed != null) text = fmtFactor(st.squeeze) }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
            Slider(st.squeeze, { st.squeeze = Math.round(it * 100) / 100f; st.squeezeChosen = true },
                valueRange = 1f..3f, enabled = !st.busy, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            OutlinedTextField(text, { t -> text = t; parseFactor(t)?.let { st.squeeze = Math.round(it * 100) / 100f; st.squeezeChosen = true } },
                Modifier.width(96.dp).onFocusChanged { f ->
                    if (focused && !f.isFocused) text = fmtFactor(st.squeeze)
                    focused = f.isFocused
                }, singleLine = true, enabled = !st.busy, suffix = { Text("×") }, textStyle = LocalTextStyle.current.merge(Mono),
                isError = parseFactor(text) == null,
                shape = RoundedCornerShape(12.dp), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        }
    }
}

/** A squeeze factor as typed: "1.5" or "1,5", from 1.00 to 3.00; null otherwise. */
fun parseFactor(t: String): Float? = t.trim().replace(',', '.').toFloatOrNull()?.takeIf { it in 1f..3f }
/** A factor for a text field, always with a dot (it's parsed back with [parseFactor]). */
fun fmtFactor(f: Float): String = String.format(java.util.Locale.ROOT, "%.2f", f)

/** Starts exporting every clip in the background (keeps running with the screen off or in another app). */
fun startExport(ctx: android.content.Context, st: AppState, exporter: Exporter, only: Set<Uri>? = null) =
    ExportController.start(ctx, st, exporter, only = only)

/** Reads clips (from the picker or "Share to De-Squeeze") and adds them to the list. */
fun importClips(ctx: android.content.Context, st: AppState, settings: Settings, uris: List<Uri>, append: Boolean) {
    if (uris.isEmpty()) return
    val app = ctx.applicationContext   // the import can outlive the screen that started it
    ExportController.scope.launch {
        SessionStore.awaitRestore()   // a restored batch comes first, then these are added or replace it
        st.status = ""
        st.importing = 0 to uris.size
        val errs = mutableListOf<String>()
        val found = try {
            withContext(Dispatchers.IO) {
                uris.distinct().mapIndexedNotNull { i, u ->
                    val r = try { VideoProbe.probe(app, u) } catch (e: Exception) { errs += (e.message ?: "Couldn't read this file"); null }
                    withContext(Dispatchers.Main) { st.importing = (i + 1) to uris.size }
                    r
                }
            }
        } finally { st.importing = null }
        // Nothing readable was picked: the batch and its edits stay as they were.
        if (!append && found.isEmpty() && st.videos.isNotEmpty()) {
            st.status = (errs + "Your clips are unchanged.").joinToString("\n")
            return@launch
        }
        // Never swap the list out from under a running export (e.g. clips shared to the app meanwhile): add them.
        val append = append || st.busy
        val known = if (append) st.videos.map { it.uri }.toSet() else emptySet()
        val fresh = found.filter { it.uri !in known }
        val before = if (append) st.videos.size else 0
        // Replacing the batch: the old clips' edits go with them (a clip picked again starts fresh).
        if (!append) {
            val keep = fresh.map { it.uri }.toSet()
            st.videos.forEach { old -> st.forgetClip(st.keyOf(old)); if (old.uri !in keep && st.photos.none { it.uri == old.uri }) SessionStore.release(old.uri) }
            st.formatSwitch = null; st.preflight = null
        }
        st.videos = (if (append) st.videos else emptyList()) + fresh
        if (fresh.isNotEmpty()) { st.selected = before.coerceAtMost(st.videos.size - 1); st.memory.positionMs = 0 }
        if (!st.busy) st.results = emptyList()
        // Keep the factor the user already chose; only fall back to the saved default if they haven't.
        if (!st.squeezeChosen) st.newClipSqueeze = settings.defaultSqueeze
        // New clips get the current factor; clips already in the list keep their own.
        found.forEach { st.clipSqueeze.putIfAbsent(st.keyOf(it), st.newClipSqueeze) }
        st.status = errs.joinToString("\n")
    }
}

@Composable
fun Results(lines: List<String>, folder: String) {
    val ok = lines.any { it.startsWith("✓") }
    val c = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        lines.forEach { line ->
            val good = line.startsWith("✓")
            Surface(color = if (good) c.primaryContainer else c.errorContainer, shape = RoundedCornerShape(16.dp)) {
                Text(line, style = MaterialTheme.typography.bodySmall, color = if (good) c.onPrimaryContainer else c.onErrorContainer,
                    modifier = Modifier.fillMaxWidth().padding(16.dp))
            }
        }
        if (ok) Text("Saved to Movies/$folder. Your originals are untouched.", style = MaterialTheme.typography.bodySmall,
            color = c.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
        else Text("Nothing was saved. Your originals are untouched.", style = MaterialTheme.typography.bodySmall,
            color = c.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
    }
}

/* ---------------------------------------------------------------- shared bits */

@Composable
fun PickerRow(label: String?, value: String, options: List<String>, enabled: Boolean = true, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    Box {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surfaceContainer)
                .border(1.dp, c.outlineVariant, RoundedCornerShape(14.dp))
                .clickable(enabled = enabled) { open = true }.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (label != null) Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            Text(value, style = MaterialTheme.typography.bodyLarge, color = if (label != null) c.onSurfaceVariant else c.onSurface,
                modifier = if (label == null) Modifier.weight(1f) else Modifier, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Default.KeyboardArrowDown, null, tint = c.onSurfaceVariant)
        }
        DropdownMenu(open, { open = false }, containerColor = MaterialTheme.colorScheme.surfaceContainerHigh) {
            options.forEachIndexed { i, o -> DropdownMenuItem(text = { Text(o) }, onClick = { open = false; onPick(i) }) }
        }
    }
}

fun displayName(ctx: android.content.Context, u: Uri): String =
    ctx.contentResolver.query(u, null, null, null, null)?.use { c ->
        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (c.moveToFirst() && i >= 0) c.getString(i) else null
    } ?: "LUT"

@Composable
fun TopBar(title: String, onBack: () -> Unit) =
    // Material top app bar: back arrow, then the title.
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.statusBarsPadding().fillMaxWidth().height(64.dp).padding(start = 4.dp, end = 16.dp)) {
        RoundIconButton(Icons.Default.ArrowBack, "Back", onBack)
        Spacer(Modifier.width(4.dp))
        Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1)
    }

@Composable
fun Group(title: String, content: @Composable ColumnScope.() -> Unit) = Column {
    Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
fun ToggleRow(label: String, detail: String?, value: Boolean, onChange: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surfaceContainer)
        .border(1.dp, c.outlineVariant, RoundedCornerShape(14.dp)).clickable { onChange(!value) }
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        }
        Switch(value, onChange)
    }
}

/** Pick any squeeze factor from 1.00× to 3.00× with a slider or by typing it. */
@Composable
fun SqueezeDialog(initial: Float, onDismiss: () -> Unit, onDone: (Float) -> Unit) {
    var value by remember { mutableFloatStateOf(initial.coerceIn(1f, 3f)) }
    var text by remember { mutableStateOf(fmtFactor(value)) }
    val valid = parseFactor(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Default squeeze factor") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Used for every new clip until you pick another factor.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(fmtSqueeze(value), style = MaterialTheme.typography.headlineMedium.merge(Mono), color = MaterialTheme.colorScheme.primary)
                Slider(value, { value = Math.round(it * 100) / 100f; text = fmtFactor(value) }, valueRange = 1f..3f)
                OutlinedTextField(text, { t -> text = t; parseFactor(t)?.let { value = it } },
                    singleLine = true, suffix = { Text("×") }, isError = valid == null, shape = RoundedCornerShape(12.dp),
                    supportingText = { Text(if (valid == null) "Enter a value from 1.00 to 3.00" else "1.00 to 3.00") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), textStyle = LocalTextStyle.current.merge(Mono))
            }
        },
        confirmButton = { TextButton(onClick = { valid?.let { onDone(Math.round(it * 100) / 100f) } }, enabled = valid != null) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
