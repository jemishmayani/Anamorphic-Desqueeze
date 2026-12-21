package com.desqueeze.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Thumbnail strip with a playhead: tap or drag to seek. */
@Composable
fun FilmstripTimeline(v: VideoInfo, g: Geometry, pos: () -> Long, dur: Long, trim: Pair<Long, Long>? = null,
    /** Called while dragging (throttled), for a live picture under the finger; [onSeek] gets the final spot. */
    onScrub: ((Long) -> Unit)? = null, onSeek: (Long) -> Unit) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    val n = 8
    val cacheKey = "${v.uri}|${g.extraRotation}"
    val frames = remember(cacheKey) {
        mutableStateListOf<ImageBitmap?>().apply { addAll(FilmstripCache.get(cacheKey) ?: List(n) { null }) }
    }
    LaunchedEffect(cacheKey) {
        if (frames.all { it != null }) return@LaunchedEffect          // already extracted for this clip
        // Let the preview claim its decoder first; then read all thumbnails with ONE frame reader,
        // instead of eight readers each opening a decoder alongside the player.
        delay(900)
        val times = List(n) { i -> if (v.durationMs > 0) v.durationMs * (2 * i + 1) / (2 * n) else 0L }
        withContext(Dispatchers.IO) {
            Frames.framesAt(ctx, v, times, 200, g.extraRotation) { i, b -> withContext(Dispatchers.Main) { frames[i] = b.asImageBitmap() } }
        }
        if (frames.all { it != null }) FilmstripCache.put(cacheKey, frames.toList())
    }
    val stripLoading = frames.any { it == null }
    val seek by rememberUpdatedState(onSeek)
    val scrub by rememberUpdatedState(onScrub)
    var lastScrub by remember { mutableLongStateOf(0L) }
    var drag by remember { mutableStateOf<Float?>(null) }
    val frac = (drag ?: if (dur > 0) pos().toFloat() / dur else 0f).coerceIn(0f, 1f)
    Column {
        Box(Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(12.dp)).background(c.surfaceContainerHigh)
            // TalkBack: the strip is a seek bar (swipe up / down or set a position to scrub).
            .semantics {
                contentDescription = "Timeline"
                stateDescription = "${fmtDuration((frac * dur).toLong())} of ${fmtDuration(dur)}"
                progressBarRangeInfo = ProgressBarRangeInfo(frac, 0f..1f)
                if (dur > 0) setProgress("Seek") { target -> seek((target.coerceIn(0f, 1f) * dur).toLong()); true }
            }
            .pointerInput(dur) { detectTapGestures { seek((it.x / size.width * dur).toLong()) } }
            .pointerInput(dur) {
                detectHorizontalDragGestures(
                    onDragStart = { drag = (it.x / size.width).coerceIn(0f, 1f) },
                    onDragEnd = { drag?.let { f -> seek((f * dur).toLong()) }; drag = null },
                    onDragCancel = { drag = null },
                ) { ch, _ ->
                    val f = (ch.position.x / size.width).coerceIn(0f, 1f); drag = f
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastScrub > 90) { lastScrub = now; scrub?.invoke((f * dur).toLong()) }
                }
            }) {
            Row(Modifier.fillMaxSize()) {
                frames.forEach { f ->
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        if (f != null) Image(f, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    }
                }
            }
            // Thumbnails still loading: a thin indeterminate bar along the bottom of the strip.
            if (stripLoading) LinearProgressIndicator(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.dp),
                color = c.primary.copy(alpha = 0.8f), trackColor = Color.Transparent)
            Canvas(Modifier.fillMaxSize()) {
                val x = size.width * frac
                if (trim != null && dur > 0) {
                    // Trimmed-away parts are dimmed; the kept range gets warm handles.
                    val a = size.width * trim.first / dur; val b = size.width * trim.second / dur
                    drawRect(Color.Black.copy(alpha = 0.65f), size = androidx.compose.ui.geometry.Size(a, size.height))
                    drawRect(Color.Black.copy(alpha = 0.65f), topLeft = Offset(b, 0f), size = androidx.compose.ui.geometry.Size(size.width - b, size.height))
                    drawRect(Warm, topLeft = Offset(a, 0f), size = androidx.compose.ui.geometry.Size(b - a, size.height),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
                } else drawRect(Color.Black.copy(alpha = 0.35f), topLeft = Offset(x, 0f), size = androidx.compose.ui.geometry.Size(size.width - x, size.height))
                drawLine(c.primary, Offset(x, 0f), Offset(x, size.height), 3.dp.toPx(), StrokeCap.Round)
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp)) {
            Text(fmtDuration((frac * dur).toLong()), style = MaterialTheme.typography.labelSmall.merge(Mono), color = c.onSurface)
            Spacer(Modifier.weight(1f))
            Text(fmtDuration(dur), style = MaterialTheme.typography.labelSmall.merge(Mono), color = c.onSurfaceVariant)
        }
    }
}

/** Filmstrip thumbnails per clip (and rotation), so moving between Frame and Look doesn't re-read them. */
object FilmstripCache {
    private val map = object : LinkedHashMap<String, List<ImageBitmap?>>(16, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, List<ImageBitmap?>>) = size > 12
    }
    @Synchronized fun get(k: String) = map[k]
    @Synchronized fun put(k: String, v: List<ImageBitmap?>) { map[k] = v }
}
