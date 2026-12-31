package com.desqueeze.app

import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.effect.SingleColorLut
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shared playback position so the Frame and Look steps continue where you left off. */
/** Playhead shared by Frame and Look; it belongs to one clip, so switching clips starts the new one from its beginning. */
class PlayheadMemory { var positionMs = 0L; var playing = true; var clip: android.net.Uri? = null }

/**
 * Cinema-style preview: the frame springs between squeezed and de-squeezed shapes, hold to see
 * the original, live LUT on a lighter proxy, a full-quality before/after still, and a filmstrip timeline.
 * The file is never modified.
 */
@OptIn(UnstableApi::class)
@Composable
fun PreviewPlayer(
    v: VideoInfo, g: Geometry, desqueezed: Boolean, memory: PlayheadMemory,
    lut: LutManager.CubeLut? = null, lutStrength: Float = 1f, lutOn: Boolean = false,
    guides: Guides = Guides(), compareRequest: Int = 0,
    /** Loop playback inside this range (ms) and shade the rest of the timeline. */
    trim: Pair<Long, Long>? = null,
    /** Exposure tool shown with the video. */
    exposure: Scope = Scope.OFF,
    /** Scope overlay size (tap the overlay to toggle) and close; readings are reported for the Exposure panel. */
    scopeLarge: Boolean = false,
    onScopeLarge: (Boolean) -> Unit = {},
    scopePos: Offset = Offset(1f, 0f),
    onScopePos: (Offset) -> Unit = {},
    onScopeClose: () -> Unit = {},
    onStats: (ScopeMath.Stats?) -> Unit = {},
    /** Keeps the whole preview on screen in landscape / two-pane layouts. */
    maxHeight: androidx.compose.ui.unit.Dp? = null,
    /** Reports press-and-hold, so the Squeezed / De-squeezed toggle can show what's on screen. */
    onHold: (Boolean) -> Unit = {},
    /** Shows the Before / After button on the video (only the Colour tool asks for it). */
    showCompare: Boolean = true,
    /**
     * What press-and-hold does: false = show the clip squeezed (as shot); true = show it without the look
     * ("Before") and with it again on release ("After"), keeping the de-squeezed shape. The Colour tool uses true.
     */
    holdForBefore: Boolean = false,
    modifier: Modifier = Modifier,
    /** Edge crop (fraction from each edge): the preview zooms in by the same amount. */
    crop: Float = 0f,
    /** Badge text for the look (e.g. "LUT 80% · colour"); defaults to the LUT strength. */
    lookLabel: String? = null,
    /** The export will keep this clip HDR, so the look goes on its HDR signal (only matters for HDR clips). */
    keepsHdr: Boolean = true,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // A different clip than the remembered playhead belongs to: start it from its beginning (or its trim start).
    if (memory.clip != v.uri) { memory.clip = v.uri; memory.positionMs = trim?.first ?: 0L }
    var holding by remember { mutableStateOf(false) }
    val holdCb by rememberUpdatedState(onHold)
    LaunchedEffect(holding) { holdCb(holding) }
    // Hold shows "Before" only when there's a look to take off; otherwise it shows the clip squeezed.
    val beforeMode = holdForBefore && lut != null && lutOn
    val holdBefore = holding && beforeMode
    val showWide = desqueezed && !(holding && !beforeMode)
    val target = if (showWide) g.outRatio else g.inRatio
    val ratio by animateFloatAsState(target, spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow), label = "ratio")

    // Strength changes rebuild the player, so wait until the slider settles.
    var appliedStrength by remember { mutableFloatStateOf(lutStrength) }
    LaunchedEffect(lutStrength) { delay(350); appliedStrength = lutStrength }
    var effectsFailed by remember(v.uri) { mutableStateOf(false) }
    // Live-effect failures for this clip. Not reset when the player briefly gets ready, which used to let a
    // failing LUT preview rebuild the player over and over instead of falling back to the plain preview.
    var fxFailures by remember(v.uri) { mutableIntStateOf(0) }
    // Our own GPU shader draws the look between the player and the screen, so a new LUT or strength shows at once
    // and the player is never rebuilt for it. An HDR clip is shown by the system as it is until it gets a look: from then
    // on the shader draws it too, converted for the screen. A phone where the shader can't start falls back to Media3 effects.
    var glFailed by remember(v.uri) { mutableStateOf(false) }
    val glPath = (!v.isHdr || lut != null) && !glFailed
    val useLut = lut != null && lutOn && (glPath || !effectsFailed)
    // What's on screen right now: the look, unless "Before" is being held (instant on the GPU path).
    val lookShown = useLut && !holdBefore
    // Orientation overrides rotate the video view itself (instant), so they never rebuild the player.
    val effectsKey = if (glPath) null else lookShown to (if (lookShown) (appliedStrength * 20).toInt() else -1)
    val gfx = remember(v.uri, keepsHdr) { GlHolder(if (!v.isHdr) 0 else if (v.footage.transfer == 16) 2 else 1, keepsHdr) }
    // Media3 effects rebuild the player for every new look, and the Look step makes a new look for each step
    // of a colour slider: so a changed look reaches the player only once the slider has rested, like the strength above.
    // Turning the look on or off still applies at once.
    var playerLut by remember(v.uri) { mutableStateOf(lut) }
    LaunchedEffect(lut, glPath) {
        if (!glPath && lut != null && playerLut != null && lut !== playerLut) delay(350)
        playerLut = lut
    }

    // Bumped to rebuild the player after a transient decoder failure (or when the user taps Retry).
    var attempt by remember(v.uri) { mutableIntStateOf(0) }
    var autoRetries by remember(v.uri) { mutableIntStateOf(0) }
    var canRetry by remember(v.uri) { mutableStateOf(false) }
    // The look the player is built with: none at once when it's removed, the first one at once, a changed one after the rest.
    val fxLut = if (glPath || lut == null) null else playerLut ?: lut
    val player = remember(v.uri, glPath, effectsKey, fxLut, attempt) {
        ExoPlayer.Builder(ctx).build().apply {
            val fx = mutableListOf<Effect>()
            if (lookShown && fxLut != null) {
                // Proxy: render the LUT at ~720p so 4K 10-bit stays smooth on phones.
                // Keep the decoded frame's own shape (the view below has that shape, so nothing is letterboxed).
                val short = minOf(g.dispW, g.dispH); val s = minOf(1f, 720f / short)
                val fileLandscape = (g.dispW >= g.dispH) == (g.extraRotation % 180 == 0)
                val h = if (fileLandscape) short * s else maxOf(g.dispW, g.dispH) * s
                fx += Presentation.createForHeight((h.toInt() / 2) * 2)
                fx += if (v.isHdr) PictureEffect(LookBuilder.build(fxLut, appliedStrength, ColorAdjust()) ?: fxLut, v.footage.transfer == 16)
                      else SingleColorLut.createFromCube(fxLut.toArgbCube(appliedStrength))
            }
            if (fx.isNotEmpty()) setVideoEffects(fx) // must be set before prepare()
            setMediaItem(MediaItem.fromUri(v.uri)); repeatMode = Player.REPEAT_MODE_ALL; volume = 0f
            seekTo(memory.positionMs)
            // No prepare() here: preparing claims a hardware decoder, so it waits for DecoderGate below.
        }
    }
    LaunchedEffect(player) {
        DecoderGate.acquire(player)
        player.prepare(); player.playWhenReady = memory.playing
    }
    var playing by remember { mutableStateOf(memory.playing) }
    var pos by remember { mutableLongStateOf(memory.positionMs) }
    var dur by remember(v.uri) { mutableLongStateOf(v.durationMs) }
    var muted by remember { mutableStateOf(true) }
    var error by remember(v.uri) { mutableStateOf<String?>(null) }
    var hint by remember(v.uri) { mutableStateOf(true) }
    // A still belongs to one clip and one look: switching either closes it (it used to keep showing the old one).
    var compare by remember(v.uri, lut) { mutableStateOf<Pair<ImageBitmap, ImageBitmap>?>(null) }
    // False until the first frame can play (waiting for a decoder, preparing, or rebuffering).
    var ready by remember(player) { mutableStateOf(false) }
    var comparing by remember { mutableStateOf(false) }

    DisposableEffect(player) {
        val usingFx = !glPath && lookShown && fxLut != null
        val l = object : Player.Listener {
            override fun onPlayerError(e: PlaybackException) {
                Diag.step("Preview error ${e.errorCodeName} (attempt ${attempt + 1}, fx=$usingFx): " +
                    generateSequence(e.cause) { it.cause }.take(3).joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message?.take(160)}" } +
                    (e.cause?.stackTrace?.take(3)?.joinToString(prefix = " @ ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" } ?: ""))
                val unsupported = !DeviceCaps.canDecode(v.codec, v.bitDepth) ||
                    (e.errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED && autoRetries >= 1)
                if (usingFx) fxFailures++
                when {
                    usingFx && fxFailures >= 2 -> { effectsFailed = true; error = null
                        Diag.step("Live LUT preview turned off for this clip after $fxFailures failures") }
                    // A decoder that's merely busy (another preview releasing it, another app, a running export)
                    // fails the same way as a missing one, so only blame the phone when it truly has no decoder.
                    unsupported && !usingFx -> error = "This phone has no decoder for ${v.bitDepth}-bit ${v.codec}, so it can't be previewed. Lossless export still works."
                    autoRetries < 3 -> {
                        error = null; canRetry = false
                        val wait = 400L shl autoRetries
                        autoRetries++
                        scope.launch { delay(wait); attempt++ }
                    }
                    usingFx -> { effectsFailed = true; error = null }
                    else -> { error = "Preview couldn't start: the phone's video decoder is busy (another app or an export may be using it)."; canRetry = true }
                }
            }
        }
        player.addListener(l)
        onDispose {
            memory.positionMs = player.currentPosition; memory.playing = player.playWhenReady
            player.removeListener(l); player.release(); DecoderGate.release(player)
        }
    }
    val currentTrim by rememberUpdatedState(trim)
    LaunchedEffect(player) {
        launch { delay(4000); hint = false }
        while (true) {
            pos = player.currentPosition; if (player.duration > 0) dur = player.duration
            val tr = currentTrim
            if (tr != null && (pos >= tr.second || pos < tr.first - 250)) { player.seekTo(tr.first); pos = tr.first }
            playing = player.playWhenReady; memory.positionMs = pos; memory.playing = playing
            if (player.playbackState == Player.STATE_READY && autoRetries > 0) { autoRetries = 0 }
            ready = player.playbackState == Player.STATE_READY
            delay(if (playing) 50 else 120)   // smoother playhead while playing
        }
    }

    var texture by remember { mutableStateOf<android.view.TextureView?>(null) }
    // While it plays, the next picture is always a moment away. Paused, there is only one, and it can get lost while the screen
    // is being set up: the preview then stayed black until Play. So a paused preview asks for its picture again until it's there.
    var blackTries by remember(player, texture) { mutableIntStateOf(0) }   // kept over the seeks, which take the player out of "ready"
    LaunchedEffect(player, texture, glPath, ready) {
        val tv = texture
        if (!glPath || !ready || tv == null) return@LaunchedEffect
        while (blackTries < 8) {
            delay(500)
            if (player.playWhenReady) return@LaunchedEffect
            val r = gfx.renderer ?: continue
            // A look at a few pixels of the view tells whether anything is on it. A picture that really is black costs a few seeks.
            val px = IntArray(64)
            val black = runCatching { tv.getBitmap(8, 8)?.let { b -> b.getPixels(px, 0, 8, 0, 0, 8, 8); b.recycle() }; px.all { it and 0xFFFFFF == 0 } }.getOrDefault(false)
            if (!black) return@LaunchedEffect
            blackTries++
            // The player does nothing when asked to go where it already is, so it goes a hair aside and straight back.
            if (r.hasFrame && blackTries % 2 == 1) r.redraw()
            else { val at = player.currentPosition; player.seekTo(if (at > 0) at - 1 else 1); player.seekTo(at) }
        }
    }
    LaunchedEffect(gfx, lut, lutStrength, lookShown) { gfx.look = if (lookShown) lut else null; gfx.strength = lutStrength; gfx.applyLook() }

    fun startCompare() {
        val l = lut ?: return
        if (comparing) return
        player.playWhenReady = false; comparing = true; error = null
        // The player may only be touched on the main thread: read the position here, then grab the frame in the background.
        val atMs = player.currentPosition
        // Fallback when the phone can't open a second decoder for this clip (common with 4K 10-bit while the preview
        // holds one): the paused preview frame itself, when it shows the original picture (no live LUT on it).
        val tv = texture
        val viewFrame = if (!useLut && tv != null && tv.isAvailable) runCatching {
            val long = 1280f; val r0 = g.inRatio.coerceAtLeast(0.05f)
            // The view holds the frame before the extra rotation (the view itself is rotated on screen).
            val rr = if (g.extraRotation % 180 != 0) 1f / r0 else r0
            val (w, h) = if (rr >= 1f) long.toInt() to (long / rr).toInt() else (long * rr).toInt() to long.toInt()
            tv.getBitmap(maxOf(2, w), maxOf(2, h))?.let { b ->
                if (g.extraRotation % 360 == 0) b
                else Bitmap.createBitmap(b, 0, 0, b.width, b.height, android.graphics.Matrix().apply { postRotate(g.extraRotation.toFloat()) }, true)
            }
        }.getOrNull() else null
        scope.launch {
            // HDR: both stills come from the shader itself, so they match the preview (and the export).
            val hdrPair = if (v.isHdr && glPath) stillsFromShader(gfx, l, g, crop) else null
            val pair = hdrPair ?: runCatching { withContext(Dispatchers.Default) {
                val full = Frames.frameAt(ctx, v, atMs, 1280, g.extraRotation, exact = true)
                    ?: Frames.frameAt(ctx, v, atMs, 1280, g.extraRotation, exact = false)
                    ?: viewFrame ?: return@withContext null
                // Same edge crop as the export, so the still matches the preview.
                val before = if (crop > 0f) {
                    val k = 1f - 2f * crop.coerceIn(0f, 0.4f)
                    val w = (full.width * k).toInt().coerceAtLeast(1); val h = (full.height * k).toInt().coerceAtLeast(1)
                    Bitmap.createBitmap(full, (full.width - w) / 2, (full.height - h) / 2, w, h)
                } else full
                val px = IntArray(before.width * before.height); before.getPixels(px, 0, before.width, 0, 0, before.width, before.height)
                val after = Bitmap.createBitmap(l.applyTo(px, lutStrength), before.width, before.height, Bitmap.Config.ARGB_8888)
                before.asImageBitmap() to after.asImageBitmap()
            } }.onFailure { Diag.step("Compare failed: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
            comparing = false
            if (pair == null) error = "Couldn't read this frame for Before / After. Pause on another frame and try again." else compare = pair
        }
    }

    // "Before / After" button outside the video asks for the full-quality compare still.
    val seenRequest = remember { mutableIntStateOf(compareRequest) }
    // Waits for the look if it's still being built when the button is tapped (the tap used to be ignored).
    LaunchedEffect(compareRequest, lut) {
        if (compareRequest != seenRequest.intValue && lut != null) { seenRequest.intValue = compareRequest; startCompare() }
    }

    // Portrait results (e.g. vertical desqueeze) get a tall frame that hugs the picture, not a wide black box.
    // The black frame hugs the picture at every shape (it used to stop at 9:16, which left bars beside tall clips).
    val frame = ratio
    val videoMod = if (ratio >= frame) Modifier.fillMaxWidth().aspectRatio(ratio) else Modifier.fillMaxHeight().aspectRatio(ratio, matchHeightConstraintsFirst = true)

    // The video view (a TextureView; exposure tools read small frames from it) and the player attached to it.
    val attached = remember { arrayOfNulls<ExoPlayer>(1) }
    var scopeData by remember { mutableStateOf<ScopeData?>(null) }
    val statsCb by rememberUpdatedState(onStats)
    val frameNow by rememberUpdatedState(frame)
    LaunchedEffect(exposure, texture, player) {
        scopeData = null; statsCb(null)
        val tv = texture ?: return@LaunchedEffect
        if (exposure == Scope.OFF) return@LaunchedEffect
        // One engine per scope: it keeps its arrays and images between frames instead of allocating new ones each time.
        val engine = ScopeEngine(exposure)
        var sample: Bitmap? = null
        try {
            while (true) {
                val (w, h) = ScopeEngine.sampleSize(frameNow, exposure)
                if (sample == null || sample.width != w || sample.height != h) { sample?.recycle(); sample = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }
                val t0 = android.os.SystemClock.uptimeMillis()
                // The view can only be read on the main thread; it's copied into the same small bitmap every time.
                val got = try { tv.isAvailable && tv.getBitmap(sample!!) != null } catch (_: Throwable) { false }
                var spent = android.os.SystemClock.uptimeMillis() - t0
                if (got) {
                    val bmp = sample!!
                    val t1 = android.os.SystemClock.uptimeMillis()
                    val d = withContext(Dispatchers.Default) { engine.compute(bmp) }
                    spent += android.os.SystemClock.uptimeMillis() - t1
                    // null = same picture as last time (paused): nothing to redraw.
                    if (d != null) { scopeData = d; statsCb(d.stats) }
                }
                // About 8 updates a second while playing, slower if this phone needs longer for each one, so the
                // scopes never take more than about a fifth of a core; a paused picture is only checked for changes.
                delay(if (player.isPlaying) maxOf(120L, spent * 5) else maxOf(400L, spent * 5))
            }
        } finally { sample?.recycle() }
    }

    // Video above the filmstrip, both scaled to fit the height this preview is given (the editor's
    // adjustable top area on phones; [maxHeight] in two-pane layouts, where tall pictures get a bit more).
    // A plain Layout, not BoxWithConstraints: nested measure-time compositions around the video view were
    // where the "LayoutNode.insertAt" crashes kept happening.
    val density = LocalDensity.current
    // A small picture has no room for every label: they'd lie on top of each other.
    var roomy by remember { mutableStateOf(true) }
    val capPx = maxHeight?.let { with(density) { (if (frame < 1f) it * 1.3f else it).roundToPx() } }
    val gapPx = with(density) { 10.dp.roundToPx() }
    Layout(modifier = modifier.fillMaxWidth(), content = {
        Box(
            Modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(16.dp))
                .onSizeChanged { roomy = it.width >= with(density) { 220.dp.toPx() } && it.height >= with(density) { 96.dp.toPx() } }
                .pointerInput(player) {
                    detectTapGestures(
                        onPress = {
                            if (compare == null) {
                                val j = scope.launch { delay(230); holding = true; hint = false }
                                tryAwaitRelease(); j.cancel(); holding = false
                            }
                        },
                        onTap = { if (compare == null) player.playWhenReady = !player.playWhenReady },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            // One video view for the whole life of this preview. When the player is rebuilt (LUT, strength, retry)
            // only the player attached to the view changes, so the layout never removes and inserts a view in
            // the same frame as other changes (that combination crashed Compose when a LUT finished loading).
            // A TextureView stretches the picture to its bounds and lets the exposure tools read frames.
            Box(videoMod.clipToBounds()) {
                if (glPath) AndroidView(
                    factory = { c -> android.view.TextureView(c).also { tv -> texture = tv; tv.surfaceTextureListener = gfx.listener(
                        onReady = { gfx.player?.setVideoSurface(it); gfx.applyLook() },
                        onFail = { e -> Diag.step("Look shader off for this clip: ${e.message}"); glFailed = true }) } },
                    update = { _ ->
                        if (gfx.player !== player) {
                            // Detach the old player first: two decoders can't feed one surface, and the old player
                            // may not be released yet when the new one arrives (retry, fallback).
                            gfx.input?.let { s -> gfx.player?.let { old -> runCatching { old.clearVideoSurface(s) } } }
                            gfx.player = player; gfx.input?.let { player.setVideoSurface(it) }
                        }
                    },
                    onRelease = { tv -> gfx.releaseAll(); if (texture === tv) texture = null },
                    // Same placement as the plain view below: edge-crop zoom, squeezed layout stretched on screen
                    // (the view's buffer keeps one size while the shape animates), orientation override.
                    // v1.39–1.42 drew this view without them, so crop and rotation didn't show in the preview.
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer { val z = 1f / (1f - 2f * crop.coerceIn(0f, 0.4f)); scaleX = z; scaleY = z }
                        .squeezedThenStretched(g.inRatio, ratio).rotatedContent(g.extraRotation),
                ) else AndroidView(
                    factory = { c -> android.view.TextureView(c).also { tv -> texture = tv } },
                    update = { tv ->
                        if (attached[0] !== player) {
                            attached[0]?.let { old -> runCatching { old.clearVideoTextureView(tv) } }
                            player.setVideoTextureView(tv); attached[0] = player
                        }
                    },
                    onRelease = { tv ->
                        attached[0]?.let { p -> runCatching { p.clearVideoTextureView(tv) } }
                        attached[0] = null; if (texture === tv) texture = null   // the shader's view may be there already
                    },
                    // Laid out at the squeezed shape and stretched on screen. With a live LUT, Media3 fits each
                    // frame into the view keeping its shape, so a view already stretched would show black bars
                    // and lose the de-squeeze.
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer { val z = 1f / (1f - 2f * crop.coerceIn(0f, 0.4f)); scaleX = z; scaleY = z }
                        .squeezedThenStretched(g.inRatio, ratio).rotatedContent(g.extraRotation),
                )
            }
            // Every layer below is always present; only what's inside each one comes and goes. Several layers
            // appearing and disappearing in this box in the same frame (LUT ready, Before / After) crashed Compose.
            Box(videoMod) {
                val fc = if (exposure == Scope.FALSE_COLOR) scopeData?.falseColor else null
                if (fc != null) Image(fc, "False color", Modifier.fillMaxSize().rotatedContent(g.extraRotation), contentScale = ContentScale.FillBounds)
            }
            // Shows how much the picture was stretched: the original frame's shape as a dashed outline.
            StretchOutline(g, showWide, videoMod)
            GuideOverlay(guides, videoMod)

            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent))).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Pill(if (showWide) "De-squeezed ${fmtSqueeze(stretchFactor(g))} ${if (g.vertical) "↕" else "↔"}"
                     else if (holding) "Squeezed (holding)" else "Squeezed", accent = showWide)
                if (holdBefore && useLut) { Spacer(Modifier.width(6.dp)); Pill("Before (holding)", accent = false) }
                else if (useLut) { Spacer(Modifier.width(6.dp)); Pill(lookLabel ?: "LUT ${(appliedStrength * 100).toInt()}%", accent = false, warm = true) }
                // The phone couldn't play the look live: say so, and point to the still comparison (which still works).
                else if (lut != null && lutOn && !glPath && effectsFailed) { Spacer(Modifier.width(6.dp)); Pill("Look: tap Before / After", accent = false, warm = true) }
                Spacer(Modifier.weight(1f))
                if (roomy) Pill(g.ratioLabel(target), accent = false)
            }
            Box(Modifier.align(Alignment.Center)) { if (hint && roomy && error == null && !comparing) Pill(if (beforeMode) "Hold to see it without the look" else "Hold to see it squeezed", accent = false) }
            Box(Modifier.align(Alignment.Center)) {
                val spinning = comparing || (!ready && error == null && compare == null)
                if (spinning) CircularProgressIndicator(color = Color.White.copy(alpha = 0.85f), strokeWidth = 2.dp, modifier = Modifier.size(30.dp))
            }
            Box(Modifier.align(Alignment.Center)) {
                val msg = error
                if (msg != null) Column(Modifier.padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(msg, color = Color.White, style = MaterialTheme.typography.bodySmall)
                    if (canRetry) TextButton(onClick = { error = null; canRetry = false; autoRetries = 0; attempt++ }) { Text("Retry", color = Color.White) }
                }
            }

            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.6f))))
                .padding(start = 6.dp, end = 6.dp, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { player.playWhenReady = !player.playWhenReady }) {
                    Icon(if (playing) AppIcons.Pause else AppIcons.Play, if (playing) "Pause" else "Play", tint = Color.White, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.weight(1f))
                if (lut != null && showCompare) TextButton(onClick = { startCompare() }, enabled = !comparing) { Text("Before / After", color = Color.White) }
                IconButton(onClick = { muted = !muted; player.volume = if (muted) 0f else 1f }) {
                    Icon(if (muted) AppIcons.SoundOff else AppIcons.SoundOn, if (muted) "Unmute" else "Mute", tint = Color.White, modifier = Modifier.size(22.dp))
                }
            }

            Box(Modifier.matchParentSize()) {
                if (exposure != Scope.OFF) ScopeOverlay(exposure, scopeData, scopeLarge, onScopeLarge, scopePos, onScopePos, onScopeClose)
            }
            Box(Modifier.matchParentSize()) {
                val pair = compare
                if (pair != null) CompareOverlay(pair.first, pair.second, target) { compare = null }
            }
        }
        // The playhead is passed as a lambda: it changes 20 times a second while playing, and only the timeline
        // should recompose for it, not this whole preview.
        FilmstripTimeline(v, g, { pos }, dur, trim,
            // Nearest keyframe while dragging (fast, follows the finger), then the exact frame where you let go.
            onScrub = { ms -> player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.CLOSEST_SYNC); player.seekTo(ms) }) { ms ->
            player.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT); player.seekTo(ms); pos = ms }
    }) { m, c ->
        val maxW = c.maxWidth
        val stripH = m[1].minIntrinsicHeight(maxW)
        val limit = minOf(if (c.hasBoundedHeight) c.maxHeight else Int.MAX_VALUE, capPx ?: Int.MAX_VALUE)
        val availH = if (limit == Int.MAX_VALUE) Float.POSITIVE_INFINITY else (limit - stripH - gapPx).coerceAtLeast(1).toFloat()
        // Sized for both shapes (squeezed and de-squeezed) at once, so switching or press-and-hold changes the picture
        // only along the stretch axis: a vertical de-squeeze keeps the width and grows taller, a horizontal one keeps
        // the height and grows wider. (Fitting each shape on its own made a taller picture look narrower instead.)
        val tallest = minOf(g.inRatio, g.outRatio, frame); val widest = maxOf(g.inRatio, g.outRatio, frame)
        val envW: Float; val envH: Float; val vwF: Float; val vhF: Float
        if (g.vertical) {
            val w = minOf(maxW.toFloat(), availH * tallest)
            envW = w; envH = w / tallest; vwF = w; vhF = w / frame
        } else {
            val hh = minOf(availH, maxW / widest)
            envH = hh; envW = hh * widest; vhF = hh; vwF = hh * frame
        }
        val vw = vwF.toInt().coerceIn(1, maxW); val vh = vhF.toInt().coerceAtLeast(1)
        val ew = envW.toInt().coerceIn(1, maxW); val eh = envH.toInt().coerceAtLeast(vh)
        val video = m[0].measure(androidx.compose.ui.unit.Constraints.fixed(vw, vh))
        val strip = m[1].measure(androidx.compose.ui.unit.Constraints(minWidth = ew, maxWidth = ew))
        val total = eh + gapPx + strip.height
        val h = c.constrainHeight(total)
        layout(maxW, h) {
            val y = ((h - total) / 2).coerceAtLeast(0)
            video.place((maxW - vw) / 2, y + (eh - vh) / 2)
            strip.place((maxW - ew) / 2, y + eh + gapPx)
        }
    }
}

/** Full-quality still: drag the divider to wipe between the original (left) and the LUT (right). */
@Composable
internal fun CompareOverlay(before: ImageBitmap, after: ImageBitmap, ratio: Float, onClose: () -> Unit) {
    androidx.activity.compose.BackHandler(onBack = onClose)
    var split by remember { mutableFloatStateOf(0.5f) }
    Box(Modifier.fillMaxSize().background(Color.Black)
        .pointerInput(Unit) { awaitPointerEventScope { while (true) { awaitPointerEvent().changes.forEach { it.consume() } } } },
        contentAlignment = Alignment.Center) {
        val frame = ratio.coerceIn(0.8f, 4f)
        val mod = if (ratio >= frame) Modifier.fillMaxWidth().aspectRatio(ratio) else Modifier.fillMaxHeight().aspectRatio(ratio, matchHeightConstraintsFirst = true)
        Box(mod.pointerInput(Unit) {
            detectTapGestures { split = (it.x / size.width).coerceIn(0f, 1f) }
        }.pointerInput(Unit) {
            detectHorizontalDragGestures { change, _ -> split = (change.position.x / size.width).coerceIn(0f, 1f) }
        }) {
            Image(after, "With LUT", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
            Image(before, "Original", Modifier.fillMaxSize().drawWithContent { clipRect(right = size.width * split) { this@drawWithContent.drawContent() } },
                contentScale = ContentScale.FillBounds)
            Canvas(Modifier.fillMaxSize()) {
                val x = size.width * split
                drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
                drawCircle(Color.White, 12.dp.toPx(), Offset(x, size.height / 2))
                drawCircle(Color.Black.copy(alpha = 0.5f), 4.dp.toPx(), Offset(x, size.height / 2))
            }
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(10.dp)) {
                Pill("Before", accent = false); Spacer(Modifier.weight(1f)); Pill("After", accent = false, warm = true)
            }
        }
        Box(Modifier.align(Alignment.TopEnd).padding(10.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f))
            .clickable(onClick = onClose).padding(horizontal = 12.dp, vertical = 6.dp)) {
            Text("Done", color = Color.White, fontSize = 13.sp)
        }
    }
}

@Composable
fun Pill(text: String, accent: Boolean, warm: Boolean = false) {
    // Darkroom-style: smoked glass; the accent pill gets an accent ring and tinted text, warnings are filled.
    val p = MaterialTheme.colorScheme.primary
    Box(Modifier.clip(CircleShape)
        .background(if (warm) Warm.copy(alpha = 0.9f) else Color.Black.copy(alpha = if (accent) 0.72f else 0.55f))
        .then(if (accent) Modifier.border(1.dp, p, CircleShape) else Modifier)
        .padding(horizontal = 11.dp, vertical = 5.dp)) {
        Text(text, fontSize = 12.sp, color = when { accent -> androidx.compose.ui.graphics.lerp(p, Color.White, 0.35f); warm -> Color(0xFF2A1A00); else -> Color.White }, style = Mono)
    }
}

/** How much the picture is stretched along its stretch axis (e.g. 1.20), whichever way it goes. */
fun stretchFactor(g: Geometry): Float =
    if (g.vertical) g.outH.toFloat() / g.dispH.coerceAtLeast(1) else g.outW.toFloat() / g.dispW.coerceAtLeast(1)

/**
 * Lays the child out at [squeezed] aspect (centered in this box, whose aspect is [shown]) and scales it up
 * on screen to fill the box, so the child's own size always has the picture's squeezed shape.
 */
fun Modifier.squeezedThenStretched(squeezed: Float, shown: Float): Modifier {
    if (squeezed <= 0f || shown <= 0f) return this
    val sx = if (shown > squeezed) shown / squeezed else 1f
    val sy = if (shown < squeezed) squeezed / shown else 1f
    if (sx == 1f && sy == 1f) return this
    return this.graphicsLayer { scaleX = sx; scaleY = sy }.layout { m, c ->
        val w = c.maxWidth; val h = c.maxHeight
        val cw = (w / sx).toInt().coerceAtLeast(1); val ch = (h / sy).toInt().coerceAtLeast(1)
        val p = m.measure(androidx.compose.ui.unit.Constraints.fixed(cw, ch))
        layout(w, h) { p.place((w - cw) / 2, (h - ch) / 2) }
    }
}

/**
 * Lays the child out with width and height swapped for 90°/270° and rotates it, so a view showing the
 * file's own orientation fills this box at the overridden orientation, without rebuilding the player.
 */
fun Modifier.rotatedContent(deg: Int): Modifier {
    val d = ((deg % 360) + 360) % 360
    if (d == 0) return this
    return this.layout { m, c ->
        val w = c.maxWidth; val h = c.maxHeight
        val swap = d % 180 != 0
        val p = m.measure(androidx.compose.ui.unit.Constraints.fixed(if (swap) h else w, if (swap) w else h))
        layout(w, h) { p.place((w - p.width) / 2, (h - p.height) / 2) }
    }.graphicsLayer { rotationZ = d.toFloat() }
}

/** Dashed outline of the original (squeezed) frame with arrows on the stretch axis; fades with the de-squeeze toggle. */
@Composable
fun StretchOutline(g: Geometry, show: Boolean, modifier: Modifier) = StretchOutline(g.vertical, stretchFactor(g), show, modifier)

/** Same outline for anything stretched by [f] along the vertical or horizontal axis (photos use it too). */
@Composable
fun StretchOutline(vertical: Boolean, f: Float, show: Boolean, modifier: Modifier) {
    val a by animateFloatAsState(if (show && f > 1.005f) 1f else 0f, tween(300), label = "outline")
    // Always one Canvas (drawing nothing when hidden), so the preview's layout never gains or loses a child here.
    Canvas(modifier) {
        if (a <= 0f) return@Canvas
        val w = size.width; val h = size.height
        val iw = if (vertical) w else w / f; val ih = if (vertical) h / f else h
        val l = (w - iw) / 2; val t = (h - ih) / 2
        val dash = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(14f, 10f))
        drawRect(Color.White.copy(alpha = 0.75f * a), Offset(l, t), androidx.compose.ui.geometry.Size(iw, ih),
            style = androidx.compose.ui.graphics.drawscope.Stroke(2.5f, pathEffect = dash))
        // Arrows from the original edge out to the stretched edge.
        val arrow = Color.White.copy(alpha = 0.85f * a); val head = 10f
        if (vertical) {
            for ((from, to) in listOf(t to 0f, t + ih to h)) if (kotlin.math.abs(from - to) > 12f) {
                val x = w / 2; drawLine(arrow, Offset(x, from), Offset(x, to + if (to > from) -2f else 2f), 3f)
                val dir = if (to > from) 1f else -1f
                drawLine(arrow, Offset(x, to - dir * 2f), Offset(x - head, to - dir * (head + 2f)), 3f)
                drawLine(arrow, Offset(x, to - dir * 2f), Offset(x + head, to - dir * (head + 2f)), 3f)
            }
        } else {
            for ((from, to) in listOf(l to 0f, l + iw to w)) if (kotlin.math.abs(from - to) > 12f) {
                val y = h / 2; drawLine(arrow, Offset(from, y), Offset(to + if (to > from) -2f else 2f, y), 3f)
                val dir = if (to > from) 1f else -1f
                drawLine(arrow, Offset(to - dir * 2f, y), Offset(to - dir * (head + 2f), y - head), 3f)
                drawLine(arrow, Offset(to - dir * 2f, y), Offset(to - dir * (head + 2f), y + head), 3f)
            }
        }
    }
}

/** Before / After pictures of the frame on screen, drawn by the preview's own shader; null when it can't. */
private suspend fun stillsFromShader(gfx: GlHolder, look: LutManager.CubeLut, g: Geometry, crop: Float): Pair<ImageBitmap, ImageBitmap>? {
    val r = gfx.renderer ?: return null
    // The shader draws the frame before the extra rotation (on screen the view itself is turned).
    val shape = g.inRatio.coerceAtLeast(0.05f).let { if (g.extraRotation % 180 != 0) 1f / it else it }
    val (w, h) = if (shape >= 1f) 1280 to (1280 / shape).toInt() else (1280 * shape).toInt() to 1280
    val (a, b) = r.stills(look, maxOf(2, w), maxOf(2, h)) ?: return null
    val k = 1f - 2f * crop.coerceIn(0f, 0.4f)
    return withContext(Dispatchers.Default) {
        fun placed(p: Bitmap): ImageBitmap {
            val cw = (p.width * k).toInt().coerceAtLeast(1); val ch = (p.height * k).toInt().coerceAtLeast(1)
            return Bitmap.createBitmap(p, (p.width - cw) / 2, (p.height - ch) / 2, cw, ch,
                android.graphics.Matrix().apply { postRotate(g.extraRotation.toFloat()) }, true).asImageBitmap()
        }
        placed(a) to placed(b)
    }
}

/** The look shader for one clip's preview, and the TextureView it draws into. Main thread only. */
class GlHolder(private val hdr: Int = 0, private val lookOnHdr: Boolean = true) {
    var player: ExoPlayer? = null
    var renderer: LookRenderer? = null; private set
    val input get() = renderer?.input
    var look: LutManager.CubeLut? = null
    var strength = 1f
    /** Output textures a renderer took over: it releases them on its own thread, after its EGL surface is gone. */
    private val handedOver = java.util.Collections.newSetFromMap(java.util.WeakHashMap<android.graphics.SurfaceTexture, Boolean>())

    fun applyLook() { renderer?.setLook(look, strength, look != null) }

    fun listener(onReady: (android.view.Surface) -> Unit, onFail: (Throwable) -> Unit) = object : android.view.TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: android.graphics.SurfaceTexture, w: Int, h: Int) {
            renderer?.release()
            renderer = LookRenderer(st, w, h, hdr, lookOnHdr, onInput = onReady, onError = onFail)
            handedOver += st
        }
        override fun onSurfaceTextureSizeChanged(st: android.graphics.SurfaceTexture, w: Int, h: Int) { renderer?.resize(w, h) }
        override fun onSurfaceTextureDestroyed(st: android.graphics.SurfaceTexture): Boolean {
            input?.let { s -> runCatching { player?.clearVideoSurface(s) } }
            renderer?.release(); renderer = null
            // false: the renderer releases this texture itself once its EGL surface is destroyed (on the GL thread),
            // so the view never frees it while the shader may still be drawing into it.
            return st !in handedOver
        }
        override fun onSurfaceTextureUpdated(st: android.graphics.SurfaceTexture) {}
    }

    fun releaseAll() {
        input?.let { s -> runCatching { player?.clearVideoSurface(s) } }
        // The view may still be attached and drawing its texture here, so leave that texture to the view: it frees it
        // when its surface is destroyed (handedOver is cleared, so the listener returns true then).
        renderer?.let { handedOver.clear(); it.release(releaseOut = false) }
        renderer = null; player = null
    }
}
