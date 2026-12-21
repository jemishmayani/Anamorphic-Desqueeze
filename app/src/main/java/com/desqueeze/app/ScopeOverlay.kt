package com.desqueeze.app

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Everything the scope overlay draws, computed off the main thread a few times per second. */
class ScopeData(
    val stats: ScopeMath.Stats,
    val hist: Array<FloatArray>? = null,
    /** Pre-rendered, phosphor-toned scope images (drawn scaled with filtering, graticule on top). */
    val waveImg: ImageBitmap? = null,
    val paradeImg: List<ImageBitmap>? = null,
    val vectorImg: ImageBitmap? = null,
    val falseColor: ImageBitmap? = null,
)

/**
 * Works out one scope from a small copy of the picture, a few times a second, off the main thread.
 * Keeps its arrays and a few images to draw into between frames (no new allocations per update), and
 * skips the work when the picture hasn't changed since the last update (e.g. while paused).
 */
class ScopeEngine(private val scope: Scope) {
    private var px = IntArray(0)
    private var counts = IntArray(0)
    private var counts2 = IntArray(0); private var counts3 = IntArray(0)
    private var tone = FloatArray(0)
    private var out = IntArray(0)
    private val tint by lazy { ScopeMath.vectorTint(VECTOR_N) }
    private val pools = HashMap<Int, ArrayDeque<Bitmap>>()
    private var lastHash = 0L
    private var lastStats: ScopeMath.Stats? = null

    /** Draws into one of three images that take turns, so the one on screen is never the one being written. */
    private fun image(slot: Int, w: Int, h: Int, pixels: IntArray): ImageBitmap {
        val q = pools.getOrPut(slot) { ArrayDeque() }
        var b = if (q.size >= 3) q.removeFirst() else null
        if (b == null || b.width != w || b.height != h) { b?.recycle(); b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }
        b!!.setPixels(pixels, 0, w, 0, 0, w, h)
        q.addLast(b)
        return b.asImageBitmap()
    }

    private fun density(slot: Int, c: IntArray, cols: Int, rows: Int, argb: Int): ImageBitmap {
        if (tone.size != c.size) tone = FloatArray(c.size)
        val ph = ScopeMath.phosphor(c, tone)
        if (out.size != cols * rows) out = IntArray(cols * rows)
        val o = out
        val rgb = argb and 0xFFFFFF
        for (x in 0 until cols) { val base = x * rows; for (y in 0 until rows) {
            val v = ph[base + y]; o[y * cols + x] = if (v > 0f) ((v * 255).toInt() shl 24) or rgb else 0
        } }
        return image(slot, cols, rows, o)
    }

    /** Returns null when the picture is the same as last time. */
    fun compute(bmp: Bitmap): ScopeData? {
        val w = bmp.width; val h = bmp.height; val n = w * h
        if (px.size != n) px = IntArray(n)
        val p = px
        bmp.getPixels(p, 0, w, 0, 0, w, h)
        // Cheap fingerprint of every 7th pixel: a paused frame is read again but not re-analysed.
        var hash = 1125899906842597L
        var i = 0
        while (i < n) { hash = 31 * hash + p[i]; i += 7 }
        hash = 31 * hash + w * 131 + h
        if (hash == lastHash && lastStats != null) return null
        lastHash = hash
        // Readings that look the same keep the same object, so the Exposure panel isn't redrawn for nothing.
        val st = ScopeMath.stats(p).let { new ->
            val old = lastStats
            if (old != null && old.p5 == new.p5 && old.p50 == new.p50 && old.p95 == new.p95 &&
                Math.round(old.clippedPct * 10) == Math.round(new.clippedPct * 10) && Math.round(old.crushedPct * 10) == Math.round(new.crushedPct * 10)) old else new
        }
        lastStats = st
        return when (scope) {
            Scope.HISTOGRAM -> ScopeData(st, hist = ScopeMath.rgbHistogramFine(p))
            Scope.WAVEFORM -> {
                val cols = w / 2
                if (counts.size != cols * WAVE_ROWS) counts = IntArray(cols * WAVE_ROWS)
                ScopeData(st, waveImg = density(0, ScopeMath.waveformCounts(p, w, h, cols, WAVE_ROWS, out = counts), cols, WAVE_ROWS, 0xFFDDE6F0.toInt()))
            }
            Scope.PARADE -> {
                val cols = w / 4
                if (counts.size != cols * WAVE_ROWS) { counts = IntArray(cols * WAVE_ROWS); counts2 = IntArray(cols * WAVE_ROWS); counts3 = IntArray(cols * WAVE_ROWS) }
                val bufs = arrayOf(counts, counts2, counts3)
                ScopeData(st, paradeImg = listOf(0xFFFF6A6A.toInt(), 0xFF62E592.toInt(), 0xFF6AB4FF.toInt()).mapIndexed { ch, col ->
                    density(1 + ch, ScopeMath.waveformCounts(p, w, h, cols, WAVE_ROWS, ch, out = bufs[ch]), cols, WAVE_ROWS, col) })
            }
            Scope.VECTORSCOPE -> {
                val v = ScopeMath.vectorscope(p, VECTOR_N)
                if (out.size != v.size) out = IntArray(v.size)
                val t = tint
                for (k in v.indices) { val a = v[k]; out[k] = if (a <= 0f) 0 else (((0.2f + 0.8f * a) * 255).toInt() shl 24) or t[k] }
                ScopeData(st, vectorImg = image(4, VECTOR_N, VECTOR_N, out))
            }
            Scope.FALSE_COLOR -> {
                if (out.size != n) out = IntArray(n)
                ScopeData(st, falseColor = image(5, w, h, ScopeMath.falseColor(p, out)))
            }
            Scope.OFF -> ScopeData(st)
        }
    }

    companion object {
        /** Waveform / parade levels: 192 rows, about half an IRE each. */
        const val WAVE_ROWS = 192
        /** Vectorscope grid. */
        const val VECTOR_N = 256

        /**
         * Size of the picture copy the scope reads: about 150 000 pixels (220 000 for false colour, which is
         * shown over the whole picture), shaped like the preview, width a multiple of 8 so waveform columns
         * get the same number of pixels each (no striping).
         */
        fun sampleSize(ratio: Float, scope: Scope): Pair<Int, Int> {
            val r = ratio.coerceIn(0.2f, 5f)
            val target = if (scope == Scope.FALSE_COLOR) 220_000f else 150_000f
            val w = ((Math.sqrt((target * r).toDouble()).toInt() / 8) * 8).coerceIn(128, 768)
            return w to (w / r).toInt().coerceIn(2, 768)
        }
    }
}

private val ScopeBg = Color(0xD90B0D10)
private val Grat = Color.White.copy(alpha = 0.16f)
private val ChannelColors = listOf(Color(0xFFFF5A5A), Color(0xFF5BE08A), Color(0xFF5AA9FF))

/**
 * A compact scope floating over the video's corner, like on a camera monitor, so the preview never
 * grows and the tools below stay reachable. Tap to enlarge or shrink; × turns it off.
 * False color covers the picture itself, so it only shows a small label with ×.
 */
@Composable
fun BoxScope.ScopeOverlay(scope: Scope, data: ScopeData?, large: Boolean, onLarge: (Boolean) -> Unit,
                          pos: Offset, onPos: (Offset) -> Unit, onClose: () -> Unit) {
    if (scope == Scope.FALSE_COLOR) {
        // The × has a 48 dp touch target; the dark pill is still drawn 28 dp tall behind it, where it always was.
        Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 2.dp)
            .drawBehind {
                val h = 28.dp.toPx()
                drawRoundRect(ScopeBg, topLeft = Offset(0f, (size.height - h) / 2), size = androidx.compose.ui.geometry.Size(size.width, h),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(h / 2))
            }
            .padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("False color", fontSize = 12.sp, color = Color.White, style = Mono)
            CloseDot(onClose)
        }
    } else BoxWithConstraints(Modifier.matchParentSize().padding(start = 10.dp, end = 10.dp, top = 46.dp, bottom = 46.dp)) {
        val square = scope == Scope.VECTORSCOPE
        val w = if (large) maxWidth * 0.66f else maxWidth * 0.40f
        val h = if (square) minOf(w, maxHeight) else minOf(maxHeight, if (large) maxHeight else w * 0.56f)
        val boxW = if (square) h else w
        // Movable: drag anywhere inside the video; position is stored as a fraction of the free space,
        // so it stays put when the scope changes size or the preview changes shape.
        val density = androidx.compose.ui.platform.LocalDensity.current
        val freeX = with(density) { (maxWidth - boxW).toPx() }.coerceAtLeast(1f)
        val freeY = with(density) { (maxHeight - h).toPx() }.coerceAtLeast(1f)
        val posNow by rememberUpdatedState(pos)
        var dragging by remember { mutableStateOf(false) }
        Box(Modifier
            .offset { androidx.compose.ui.unit.IntOffset((pos.x.coerceIn(0f, 1f) * freeX).toInt(), (pos.y.coerceIn(0f, 1f) * freeY).toInt()) }
            .size(boxW, h).clip(RoundedCornerShape(12.dp)).background(ScopeBg)
            .border(if (dragging) 1.5.dp else 1.dp, Color.White.copy(alpha = if (dragging) 0.45f else 0.10f), RoundedCornerShape(12.dp))
            .pointerInput(freeX, freeY) {
                detectDragGestures(
                    onDragStart = { dragging = true },
                    onDragEnd = { dragging = false }, onDragCancel = { dragging = false },
                ) { change, d ->
                    change.consume()
                    onPos(Offset((posNow.x + d.x / freeX).coerceIn(0f, 1f), (posNow.y + d.y / freeY).coerceIn(0f, 1f)))
                }
            }
            .clickable { onLarge(!large) }) {
            // Grip: a hint that the scope can be dragged.
            Box(Modifier.align(Alignment.TopCenter).padding(top = 4.dp).size(22.dp, 3.dp).clip(CircleShape)
                .background(Color.White.copy(alpha = if (dragging) 0.8f else 0.35f)))
            val d = data
            if (d == null) CircularProgressIndicator(Modifier.align(Alignment.Center).size(20.dp), color = Color.White.copy(alpha = 0.7f), strokeWidth = 2.dp)
            else Canvas(Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 16.dp)) {
                when (scope) {
                    Scope.HISTOGRAM -> d.hist?.let { drawRgbHistogram(it, d.stats) }
                    Scope.WAVEFORM -> d.waveImg?.let { drawScopeImage(it, 0f, size.width); drawIreGrid(labels = true) }
                    Scope.PARADE -> d.paradeImg?.let { p ->
                        val third = size.width / 3f
                        p.forEachIndexed { i, img -> drawScopeImage(img, i * third + 2f, third - 4f) }
                        drawIreGrid(labels = true)
                    }
                    Scope.VECTORSCOPE -> d.vectorImg?.let { drawVectorscope(it) }
                    else -> {}
                }
            }
            if (d != null && scope != Scope.VECTORSCOPE) Text(
                "${scope.short}   clip ${"%.1f".format(d.stats.clippedPct)}%   ${d.stats.p50.toInt()} IRE",
                fontSize = 9.sp, style = Mono, color = Color.White.copy(alpha = 0.75f), maxLines = 1,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 8.dp, bottom = 2.dp))
            Box(Modifier.align(Alignment.TopEnd)) { CloseDot(onClose) }
        }
    }
}

@Composable
private fun CloseDot(onClose: () -> Unit) {
    Box(Modifier.minimumInteractiveComponentSize().size(28.dp).clip(CircleShape).clickable(onClick = onClose), contentAlignment = Alignment.Center) {
        Icon(AppIcons.Cross, "Turn off scope", Modifier.size(12.dp), tint = Color.White.copy(alpha = 0.85f))
    }
}

private val gratLabel = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
    color = android.graphics.Color.argb(150, 255, 255, 255); textSize = 18f; typeface = android.graphics.Typeface.MONOSPACE
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawIreGrid(labels: Boolean = false) {
    // Faint lines every 10 IRE for finer reading, then the main ones at 0 / 25 / 50 / 75 / 100.
    for (k in 1..9) if (k != 5) { val y = size.height * (1 - k / 10f); drawLine(Grat.copy(alpha = 0.06f), Offset(0f, y), Offset(size.width, y), 1f) }
    for (ire in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
        val y = size.height * (1 - ire)
        drawLine(if (ire == 0f || ire == 1f) Grat.copy(alpha = 0.3f) else Grat, Offset(0f, y), Offset(size.width, y), 1f)
        if (labels && ire > 0f) drawContext.canvas.nativeCanvas.drawText("${(ire * 100).toInt()}", 2f, y + 16f, gratLabel)
    }
}

/** Draws a pre-rendered scope image stretched into [left, left+width] with smooth (bilinear) filtering. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawScopeImage(img: ImageBitmap, left: Float, width: Float) {
    drawImage(img, srcOffset = androidx.compose.ui.unit.IntOffset.Zero,
        srcSize = androidx.compose.ui.unit.IntSize(img.width, img.height),
        dstOffset = androidx.compose.ui.unit.IntOffset(left.toInt(), 0),
        dstSize = androidx.compose.ui.unit.IntSize(width.toInt(), size.height.toInt()),
        blendMode = androidx.compose.ui.graphics.BlendMode.Plus, filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium)
}

/** RGB channels as soft translucent fills, luma as a white outline; grid at 0/25/50/75/100 IRE. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawRgbHistogram(h: Array<FloatArray>, stats: ScopeMath.Stats? = null) {
    for (k in 1..9) if (k != 5) drawLine(Grat.copy(alpha = 0.06f), Offset(size.width * k / 10f, 0f), Offset(size.width * k / 10f, size.height), 1f)
    for (ire in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) drawLine(Grat, Offset(size.width * ire, 0f), Offset(size.width * ire, size.height), 1f)
    // Edge bars: how much of the picture is crushed (left) or clipped (right), so a thin spike at the edge isn't missed.
    if (stats != null) {
        fun edge(pct: Float, x: Float, col: Color) { if (pct >= 0.1f) {
            val hh = size.height * (0.12f + 0.88f * (pct / 10f).coerceAtMost(1f))
            drawRect(col, Offset(x, size.height - hh), androidx.compose.ui.geometry.Size(3f, hh))
        } }
        edge(stats.crushedPct, 0f, Color(0xFF9C4DCC)); edge(stats.clippedPct, size.width - 3f, Color(0xFFFF5252))
    }
    val n = h[0].size; val bw = size.width / (n - 1)
    fun path(v: FloatArray) = androidx.compose.ui.graphics.Path().apply {
        moveTo(0f, size.height)
        for (i in 0 until n) lineTo(i * bw, size.height * (1 - v[i].coerceIn(0f, 1f)))
        lineTo(size.width, size.height); close()
    }
    for (ch in 0..2) drawPath(path(h[ch]), ChannelColors[ch].copy(alpha = 0.32f), blendMode = androidx.compose.ui.graphics.BlendMode.Plus)
    drawPath(path(h[3]), Color.White.copy(alpha = 0.92f), style = androidx.compose.ui.graphics.drawscope.Stroke(1.6f, join = androidx.compose.ui.graphics.StrokeJoin.Round))
}

/** Cb right, Cr up; 75% colour-bar targets, the skin-tone line, and the picture's colour cloud. */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawVectorscope(img: ImageBitmap) {
    val r = minOf(size.width, size.height) / 2f
    val c = Offset(size.width / 2f, size.height / 2f)
    drawImage(img, srcOffset = androidx.compose.ui.unit.IntOffset.Zero, srcSize = androidx.compose.ui.unit.IntSize(img.width, img.height),
        dstOffset = androidx.compose.ui.unit.IntOffset((c.x - r).toInt(), (c.y - r).toInt()),
        dstSize = androidx.compose.ui.unit.IntSize((2 * r).toInt(), (2 * r).toInt()), filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium)
    drawCircle(Grat, r, c, style = androidx.compose.ui.graphics.drawscope.Stroke(1f))
    drawCircle(Grat.copy(alpha = 0.08f), r * 0.5f, c, style = androidx.compose.ui.graphics.drawscope.Stroke(1f))
    drawLine(Grat, Offset(c.x - r, c.y), Offset(c.x + r, c.y), 1f); drawLine(Grat, Offset(c.x, c.y - r), Offset(c.x, c.y + r), 1f)
    val a = Math.toRadians(ScopeMath.SKIN_LINE_DEG.toDouble())
    drawLine(Color(0xFFF4C7A1).copy(alpha = 0.55f), c, Offset(c.x + r * Math.cos(a).toFloat(), c.y - r * Math.sin(a).toFloat()), 1.2f)
    ScopeMath.TARGETS.forEachIndexed { i, (_, cbcr) ->
        val p = Offset(c.x + cbcr.first * 2 * r, c.y - cbcr.second * 2 * r)
        val col = listOf(ChannelColors[0], Color(0xFFE070E0), ChannelColors[2], Color(0xFF60D8E0), ChannelColors[1], Color(0xFFF2D35B))[i]
        drawRect(col, topLeft = Offset(p.x - 3f, p.y - 3f), size = androidx.compose.ui.geometry.Size(6f, 6f),
            style = androidx.compose.ui.graphics.drawscope.Stroke(1.2f))
    }
}
