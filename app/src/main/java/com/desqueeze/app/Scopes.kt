package com.desqueeze.app

/** Exposure tools shown over the preview. */
enum class Scope(val label: String, val short: String) {
    OFF("Off", "Off"), HISTOGRAM("Histogram", "Histogram"), WAVEFORM("Waveform", "Waveform"),
    PARADE("RGB parade", "Parade"), VECTORSCOPE("Vectorscope", "Vector"), FALSE_COLOR("False color", "False color"),
}

/**
 * Pure math for the exposure tools, computed from a small RGB frame of the picture as shown
 * (log, or with the LUT if it's on). Values are in IRE: 0 = black, 100 = white (full-range RGB).
 */
object ScopeMath {
    /** Rec.709 luma (0..1) from a packed RGB pixel. */
    fun luma(p: Int): Float = (0.2126f * (p shr 16 and 255) + 0.7152f * (p shr 8 and 255) + 0.0722f * (p and 255)) / 255f

    class Stats(
        /** 64 bins, normalized so the tallest is 1. */
        val histogram: FloatArray,
        /** Percent of pixels at or below 2 IRE (crushed) and at or above 98 IRE (clipped). */
        val crushedPct: Float, val clippedPct: Float,
        /** Luma below which 5% / 50% / 95% of the picture sits, in IRE. */
        val p5: Float, val p50: Float, val p95: Float,
    )

    fun stats(px: IntArray): Stats {
        val bins = IntArray(64); var crushed = 0; var clipped = 0
        val ire = IntArray(101)
        for (p in px) {
            val y = luma(p)
            bins[(y * 63.999f).toInt().coerceIn(0, 63)]++
            if (y <= 0.02f) crushed++
            if (y >= 0.98f) clipped++
            ire[(y * 100f + 0.5f).toInt().coerceIn(0, 100)]++
        }
        val max = (bins.maxOrNull() ?: 1).coerceAtLeast(1).toFloat()
        fun pct(q: Float): Float {
            val target = px.size * q; var acc = 0
            for (i in 0..100) { acc += ire[i]; if (acc >= target) return i.toFloat() }
            return 100f
        }
        val n = px.size.coerceAtLeast(1).toFloat()
        return Stats(FloatArray(64) { bins[it] / max }, crushed * 100f / n, clipped * 100f / n, pct(0.05f), pct(0.5f), pct(0.95f))
    }

    /**
     * Luma waveform: for each of [cols] columns, how many pixels sit at each of [rows] levels
     * (row 0 = 100 IRE at the top). Values are 0..1 intensities for drawing.
     */
    fun waveform(px: IntArray, w: Int, h: Int, cols: Int = 128, rows: Int = 64, channel: Int = -1): Array<FloatArray> {
        val grid = Array(cols) { FloatArray(rows) }
        for (y in 0 until h) for (x in 0 until w) {
            val c = x * cols / w
            val p = px[y * w + x]
            val v = when (channel) { 0 -> (p shr 16 and 255) / 255f; 1 -> (p shr 8 and 255) / 255f; 2 -> (p and 255) / 255f; else -> luma(p) }
            val r = ((1f - v) * (rows - 1) + 0.5f).toInt().coerceIn(0, rows - 1)
            grid[c][r] += 1f
        }
        val perCol = h.toFloat() * w / cols
        for (col in grid) for (i in col.indices) col[i] = (col[i] / perCol * 6f).coerceAtMost(1f)
        return grid
    }

    /** RGB parade: one waveform per channel (R, G, B), each [cols] wide. */
    fun parade(px: IntArray, w: Int, h: Int, cols: Int = 64, rows: Int = 64): Array<Array<FloatArray>> =
        Array(3) { ch -> waveform(px, w, h, cols, rows, ch) }

    /** R, G, B and luma histograms (64 bins each, in that order), scaled by the tallest bin of all four. */
    fun rgbHistogram(px: IntArray): Array<FloatArray> {
        val b = Array(4) { IntArray(64) }
        for (p in px) {
            b[0][(p shr 16 and 255) shr 2]++; b[1][(p shr 8 and 255) shr 2]++; b[2][(p and 255) shr 2]++
            b[3][(luma(p) * 63.999f).toInt().coerceIn(0, 63)]++
        }
        // Ignore the end bins when scaling, so a clipped sky or black border doesn't flatten everything else.
        val max = b.maxOf { ch -> (1 until 63).maxOf { ch[it] } }.coerceAtLeast(1).toFloat()
        return Array(4) { ch -> FloatArray(64) { (b[ch][it] / max).coerceAtMost(1f) } }
    }

    /* ---------- display-quality versions (v1.14): finer grids + a phosphor-like brightness curve ---------- */

    /**
     * Raw waveform density: counts[col * rows + row], row 0 = 100 IRE. channel -1 = luma, 0/1/2 = R/G/B.
     * Pass [out] (cols × rows) to reuse an array between frames; it's cleared first.
     */
    fun waveformCounts(px: IntArray, w: Int, h: Int, cols: Int, rows: Int, channel: Int = -1, out: IntArray? = null): IntArray {
        val g = if (out != null && out.size == cols * rows) out.also { it.fill(0) } else IntArray(cols * rows)
        // Per-column offsets and per-level rows looked up once, instead of a division and a float per pixel.
        val colBase = IntArray(w) { x -> (x * cols / w) * rows }
        val last = rows - 1
        if (channel in 0..2) {
            val rowOf = IntArray(256) { v -> ((1f - v / 255f) * last + 0.5f).toInt().coerceIn(0, last) }
            val shift = when (channel) { 0 -> 16; 1 -> 8; else -> 0 }
            for (y in 0 until h) { val o = y * w; for (x in 0 until w) g[colBase[x] + rowOf[px[o + x] shr shift and 255]]++ }
        } else {
            for (y in 0 until h) { val o = y * w; for (x in 0 until w) {
                val r = ((1f - luma(px[o + x])) * last + 0.5f).toInt().coerceIn(0, last)
                g[colBase[x] + r]++
            } }
        }
        return g
    }

    /**
     * Like a scope's phosphor: brightness grows with the log of the density, normalised to the 99th
     * percentile of occupied cells, so busy areas don't saturate and sparse detail stays visible.
     * Returns 0..1 per cell (0 = empty).
     */
    fun phosphor(counts: IntArray, out: FloatArray? = null): FloatArray {
        val o = if (out != null && out.size == counts.size) out else FloatArray(counts.size)
        var n = 0
        for (c in counts) if (c > 0) n++
        if (n == 0) { o.fill(0f); return o }
        // 99th percentile of the occupied cells, by selection (no boxing or full sort: this runs several times a second).
        val nz = IntArray(n); var k = 0
        for (c in counts) if (c > 0) nz[k++] = c
        val ref = select(nz, ((n - 1) * 0.99).toInt()).coerceAtLeast(1)
        // Brightness for every count up to the reference (anything denser is full brightness).
        val ln = Math.log(1.0 + ref)
        val tone = FloatArray(ref + 1) { c -> if (c == 0) 0f else (0.18 + 0.82 * Math.log(1.0 + c) / ln).toFloat().coerceAtMost(1f) }
        for (i in counts.indices) { val c = counts[i]; o[i] = if (c <= ref) tone[c] else 1f }
        return o
    }

    /** The [k]-th smallest value of [a] (0-based); reorders [a]. Quickselect, average O(n). */
    fun select(a: IntArray, k: Int): Int {
        var lo = 0; var hi = a.size - 1
        while (lo < hi) {
            val pivot = a[(lo + hi) ushr 1]
            var i = lo; var j = hi
            while (i <= j) {
                while (a[i] < pivot) i++
                while (a[j] > pivot) j--
                if (i <= j) { val t = a[i]; a[i] = a[j]; a[j] = t; i++; j-- }
            }
            if (k <= j) hi = j else if (k >= i) lo = i else return a[k]
        }
        return a[k]
    }

    /** R, G, B and luma histograms with 256 bins, lightly smoothed (1-2-1), scaled like [rgbHistogram]. */
    fun rgbHistogramFine(px: IntArray): Array<FloatArray> {
        val b = Array(4) { IntArray(256) }
        for (p in px) {
            b[0][p shr 16 and 255]++; b[1][p shr 8 and 255]++; b[2][p and 255]++
            b[3][(luma(p) * 255.999f).toInt().coerceIn(0, 255)]++
        }
        val sm = Array(4) { ch -> FloatArray(256) { i ->
            val a = b[ch][maxOf(0, i - 1)]; val c = b[ch][i]; val d = b[ch][minOf(255, i + 1)]
            (a + 2f * c + d) / 4f } }
        val max = sm.maxOf { ch -> (2 until 254).maxOf { ch[it] } }.coerceAtLeast(1f)
        return Array(4) { ch -> FloatArray(256) { (sm[ch][it] / max).coerceAtMost(1f) } }
    }

    /** BT.709 colour difference of an RGB colour (each 0..1): Cb, Cr in -0.5..0.5. */
    fun chroma(r: Float, g: Float, b: Float): Pair<Float, Float> {
        val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
        return (b - y) / 1.8556f to (r - y) / 1.5748f
    }

    /**
     * Vectorscope: density of Cb (x, right = blue) and Cr (y, up = red) on a [size]×[size] grid,
     * centre = neutral grey. Values 0..1, log-scaled so faint colours stay visible. Row 0 is the top.
     */
    fun vectorscope(px: IntArray, size: Int = 96): FloatArray {
        val g = IntArray(size * size)
        val last = size - 1
        // Same BT.709 maths as [chroma], inline: no Pair (and no boxed floats) per pixel.
        for (p in px) {
            val r = (p shr 16 and 255) / 255f; val gr = (p shr 8 and 255) / 255f; val b = (p and 255) / 255f
            val yl = 0.2126f * r + 0.7152f * gr + 0.0722f * b
            val cb = (b - yl) / 1.8556f; val cr = (r - yl) / 1.5748f
            val x = ((cb + 0.5f) * last + 0.5f).toInt().coerceIn(0, last)
            val y = ((0.5f - cr) * last + 0.5f).toInt().coerceIn(0, last)
            g[y * size + x]++
        }
        var max = 1
        for (c in g) if (c > max) max = c
        val ln = Math.log(1.0 + max)
        val out = FloatArray(g.size)
        for (i in g.indices) { val c = g[i]; if (c != 0) out[i] = (Math.log(1.0 + c) / ln).toFloat() }
        return out
    }

    /**
     * Colour of each vectorscope cell (packed RGB, no alpha): the hue that sits there, fading to a warm white
     * near the centre, like a colour vectorscope. Depends only on [size], so it's built once.
     */
    fun vectorTint(size: Int): IntArray {
        val last = (size - 1).coerceAtLeast(1)
        return IntArray(size * size) { i ->
            val cb = (i % size).toFloat() / last - 0.5f; val cr = 0.5f - (i / size).toFloat() / last
            // Back to RGB at a fixed brightness, then normalised so the brightest channel is full.
            val y = 0.6f
            val r = y + 1.5748f * cr; val b = y + 1.8556f * cb; val g = (y - 0.2126f * r - 0.0722f * b) / 0.7152f
            val m = maxOf(r, g, b, 1e-3f)
            val rr = (r / m).coerceIn(0f, 1f); val gg = (g / m).coerceIn(0f, 1f); val bb = (b / m).coerceIn(0f, 1f)
            // Low saturation (near the centre) stays the familiar warm white; colours come in further out.
            val sat = (Math.sqrt((cb * cb + cr * cr).toDouble()).toFloat() * 4.5f).coerceIn(0f, 1f) * 0.85f
            fun mix(base: Int, hue: Float) = (base + (hue * 255f - base) * sat).toInt().coerceIn(0, 255)
            (mix(0xBF, rr) shl 16) or (mix(0xE6, gg) shl 8) or mix(0xC9, bb)
        }
    }

    /** 75% colour-bar targets for the vectorscope graticule: label to (Cb, Cr). */
    val TARGETS: List<Pair<String, Pair<Float, Float>>> = listOf(
        "R" to chroma(0.75f, 0f, 0f), "Mg" to chroma(0.75f, 0f, 0.75f), "B" to chroma(0f, 0f, 0.75f),
        "Cy" to chroma(0f, 0.75f, 0.75f), "G" to chroma(0f, 0.75f, 0f), "Yl" to chroma(0.75f, 0.75f, 0f),
    )

    /** Skin-tone line angle (degrees, counter-clockwise from +Cb), the classic ~123° "I-line". */
    const val SKIN_LINE_DEG = 123f

    /** False-color zones (IRE ranges) with their colors, as commonly used on monitors. */
    data class Zone(val from: Float, val to: Float, val argb: Int, val label: String)
    val ZONES = listOf(
        Zone(0f, 2.5f, 0xFF7A1FA2.toInt(), "Crushed"),
        Zone(2.5f, 10f, 0xFF1565C0.toInt(), "Near black"),
        Zone(10f, 38f, 0x00000000, ""),
        Zone(38f, 48f, 0xFF2E7D32.toInt(), "Mid grey"),
        Zone(48f, 58f, 0x00000000, ""),
        Zone(58f, 70f, 0xFFF48FB1.toInt(), "Skin"),
        Zone(70f, 90f, 0x00000000, ""),
        Zone(90f, 98f, 0xFFFFD54F.toInt(), "Bright"),
        Zone(98f, 101f, 0xFFD32F2F.toInt(), "Clipped"),
    )

    /** Zone colour (or 0 for "no zone") per luma level, 4096 steps (0.025 IRE apart): looked up instead of searching the zones per pixel. */
    private val FALSE_ZONE: IntArray by lazy {
        IntArray(4096) { i -> val ire = i / 4095f * 100f; ZONES.firstOrNull { ire >= it.from && ire < it.to }?.argb ?: 0 }
    }

    /** Pixels outside the coloured zones become a darkened greyscale; zone pixels get the zone color. Pass [out] to reuse it. */
    fun falseColor(px: IntArray, out: IntArray? = null): IntArray {
        val o = if (out != null && out.size == px.size) out else IntArray(px.size)
        val zone = FALSE_ZONE
        for (i in px.indices) {
            val y = luma(px[i])
            val z = zone[(y * 4095f + 0.5f).toInt().coerceIn(0, 4095)]
            o[i] = if (z != 0) z else { val g = (y * 180f).toInt().coerceIn(0, 255); (0xFF shl 24) or (g shl 16) or (g shl 8) or g }
        }
        return o
    }
}
