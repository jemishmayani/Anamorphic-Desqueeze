package com.desqueeze.app

import android.content.Context
import android.net.Uri
import java.io.File

data class LutEntry(val id: String, val name: String, val size: Int)

/** Stores user-imported .cube LUTs in app-private storage. Nothing is bundled. */
class LutManager(private val ctx: Context) {
    private val dir = File(ctx.filesDir, "luts").apply { mkdirs() }
    private val names = ctx.getSharedPreferences("lut_names", Context.MODE_PRIVATE)

    fun list(): List<LutEntry> = (dir.listFiles() ?: emptyArray()).filter { it.extension == "cube" }
        .map { LutEntry(it.nameWithoutExtension, names.getString(it.nameWithoutExtension, it.nameWithoutExtension)!!, 0) }
        .sortedBy { it.name.lowercase() }

    fun import(uri: Uri, displayName: String): LutEntry {
        val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            ?: throw IllegalArgumentException("Could not read file")
        val cube = parse(text) // validates
        val id = newId()
        File(dir, "$id.cube").writeText(text)
        val nice = displayName.substringBeforeLast('.')
        names.edit().putString(id, nice).apply()
        return LutEntry(id, nice, cube.size)
    }

    /** Result of importing several files: LUTs added, names already in the library, and files that failed (name to reason). */
    data class ImportReport(val added: List<LutEntry>, val duplicates: List<String>, val failed: List<Pair<String, String>>) {
        val summary: String get() = lutImportSummary(added.size, duplicates, failed)
    }

    /**
     * Imports several .cube files (call off the main thread). Each is validated; files whose LUT data is already in
     * the library are skipped, so importing a folder twice doesn't create copies.
     */
    fun importAll(files: List<Pair<Uri, String>>): ImportReport {
        val known = HashSet<String>()
        (dir.listFiles() ?: emptyArray()).filter { it.extension == "cube" }.forEach { f -> runCatching { known += lutHash(f.readText()) } }
        val added = mutableListOf<LutEntry>(); val dup = mutableListOf<String>(); val failed = mutableListOf<Pair<String, String>>()
        for ((uri, display) in files) {
            val nice = display.substringBeforeLast('.')
            try {
                val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: throw IllegalArgumentException("couldn't read the file")
                val cube = parse(text)
                if (!known.add(lutHash(text))) { dup += nice; continue }
                val id = newId()
                File(dir, "$id.cube").writeText(text)
                names.edit().putString(id, nice).apply()
                added += LutEntry(id, nice, cube.size)
            } catch (e: Exception) { failed += nice to (e.message ?: e.javaClass.simpleName) }
        }
        return ImportReport(added, dup, failed)
    }

    /** A new id that no stored LUT uses (several files imported in the same millisecond used to collide). */
    private fun newId(): String {
        val t = System.currentTimeMillis()
        var n = 0
        while (true) {
            val id = if (n == 0) "lut_$t" else "lut_${t}_$n"
            if (!File(dir, "$id.cube").exists()) return id
            n++
        }
    }
    fun rename(id: String, newName: String) = names.edit().putString(id, newName.trim()).apply()
    fun delete(id: String) {
        File(dir, "$id.cube").delete(); File(dir, "$id.lutbin").delete(); File(dir, "$id.mini").delete()
        synchronized(cache) { cache.remove(id) }; minis.remove(id)
        names.edit().remove(id).apply()
    }

    /** Recently used LUTs, parsed (a 65-point LUT is ~3 MB, so only a few). */
    private val cache = object : LinkedHashMap<String, CubeLut>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, CubeLut>?) = size > 4
    }

    /**
     * The LUT, fast: from memory if used recently, else from a binary copy made the first time (loads in a few ms
     * instead of parsing hundreds of thousands of text lines), else parsed from the .cube file.
     */
    fun load(id: String): CubeLut {
        synchronized(cache) { cache[id] }?.let { return it }
        val cube = File(dir, "$id.cube"); val bin = File(dir, "$id.lutbin")
        val lut = (if (bin.exists() && bin.lastModified() >= cube.lastModified()) runCatching { readBin(bin) }.getOrNull() else null)
            ?: parse(cube.readText()).also { runCatching { writeBin(bin, it) } }
        synchronized(cache) { cache[id] = lut }
        return lut
    }

    private val minis = java.util.concurrent.ConcurrentHashMap<String, CubeLut>()

    /**
     * A 17-point copy of the LUT for the picker's small tiles: ~60 KB instead of up to 3 MB, kept in memory for
     * every LUT and saved next to it, so tiles colour in almost at once instead of loading each full LUT.
     */
    fun mini(id: String): CubeLut {
        minis[id]?.let { return it }
        val cube = File(dir, "$id.cube"); val f = File(dir, "$id.mini")
        val m = (if (f.exists() && f.lastModified() >= cube.lastModified()) runCatching { readBin(f) }.getOrNull() else null)
            ?: load(id).let { if (it.size <= MINI) it else it.resample(MINI) }.also { runCatching { writeBin(f, it) } }
        minis[id] = m
        return m
    }

    private fun writeBin(f: File, l: CubeLut) {
        val b = java.nio.ByteBuffer.allocate(4 * (2 + l.data.size)).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.putInt(BIN_MAGIC); b.putInt(l.size)
        b.asFloatBuffer().put(l.data); b.position(b.capacity()); b.flip()
        // A temp name of its own: the tile warm-up and the preview can write the same LUT's copy at the same time,
        // and sharing one temp file could interleave them into a corrupt copy.
        val tmp = File(f.path + ".${Thread.currentThread().id}.${System.nanoTime()}.tmp")
        try {
            java.io.FileOutputStream(tmp).channel.use { ch -> while (b.hasRemaining()) ch.write(b) }
            if (!tmp.renameTo(f)) tmp.delete()
        } catch (e: Exception) { tmp.delete(); throw e }
    }

    private fun readBin(f: File): CubeLut? = java.io.RandomAccessFile(f, "r").channel.use { ch ->
        val m = ch.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, ch.size()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        if (m.getInt() != BIN_MAGIC) return@use null   // also copies made before the input range was applied: re-parsed
        val n = m.getInt(); if (n !in 2..65) return@use null
        val data = FloatArray(n * n * n * 3)
        if (m.remaining() != data.size * 4) return@use null   // truncated or padded: not ours, re-parse the .cube
        m.asFloatBuffer().get(data)
        CubeLut(n, data)
    }

    /** A 3D LUT over inputs 0..1 (red fastest). A file's own input range is already worked in, see [parse]. */
    class CubeLut(val size: Int, val data: FloatArray) {
        /** The same LUT sampled at [n] points per axis (trilinear). */
        fun resample(n: Int): CubeLut {
            val s = size; val sm = s - 1; val out = FloatArray(n * n * n * 3)
            fun at(r: Int, g: Int, b: Int, c: Int) = data[(r + g * s + b * s * s) * 3 + c]
            var o = 0
            for (bi in 0 until n) for (gi in 0 until n) for (ri in 0 until n) {
                val rf = ri.toFloat() / (n - 1) * sm; val gf = gi.toFloat() / (n - 1) * sm; val bf = bi.toFloat() / (n - 1) * sm
                val r0 = rf.toInt().coerceAtMost(sm - 1); val g0 = gf.toInt().coerceAtMost(sm - 1); val b0 = bf.toInt().coerceAtMost(sm - 1)
                val dr = rf - r0; val dg = gf - g0; val db = bf - b0
                for (c in 0..2) {
                    val c00 = at(r0, g0, b0, c) * (1 - dr) + at(r0 + 1, g0, b0, c) * dr
                    val c10 = at(r0, g0 + 1, b0, c) * (1 - dr) + at(r0 + 1, g0 + 1, b0, c) * dr
                    val c01 = at(r0, g0, b0 + 1, c) * (1 - dr) + at(r0 + 1, g0, b0 + 1, c) * dr
                    val c11 = at(r0, g0 + 1, b0 + 1, c) * (1 - dr) + at(r0 + 1, g0 + 1, b0 + 1, c) * dr
                    out[o++] = (c00 * (1 - dg) + c10 * dg) * (1 - db) + (c01 * (1 - dg) + c11 * dg) * db
                }
            }
            return CubeLut(n, out)
        }

        /** Applies the LUT on the CPU (trilinear) to ARGB pixels, blended by [strength]. For still-frame compare. */
        fun applyTo(px: IntArray, strength: Float): IntArray {
            val n = size; val nm = n - 1; val s = strength.coerceIn(0f, 1f); val out = IntArray(px.size)
            fun at(r: Int, g: Int, b: Int, c: Int) = data[(r + g * n + b * n * n) * 3 + c]
            for (i in px.indices) {
                val p = px[i]
                val rf = (p shr 16 and 255) / 255f * nm; val gf = (p shr 8 and 255) / 255f * nm; val bf = (p and 255) / 255f * nm
                val r0 = rf.toInt().coerceAtMost(nm - 1); val g0 = gf.toInt().coerceAtMost(nm - 1); val b0 = bf.toInt().coerceAtMost(nm - 1)
                val dr = rf - r0; val dg = gf - g0; val db = bf - b0
                var rgb = 0
                for (c in 0..2) {
                    val c00 = at(r0, g0, b0, c) * (1 - dr) + at(r0 + 1, g0, b0, c) * dr
                    val c10 = at(r0, g0 + 1, b0, c) * (1 - dr) + at(r0 + 1, g0 + 1, b0, c) * dr
                    val c01 = at(r0, g0, b0 + 1, c) * (1 - dr) + at(r0 + 1, g0, b0 + 1, c) * dr
                    val c11 = at(r0, g0 + 1, b0 + 1, c) * (1 - dr) + at(r0 + 1, g0 + 1, b0 + 1, c) * dr
                    val lut = (c00 * (1 - dg) + c10 * dg) * (1 - db) + (c01 * (1 - dg) + c11 * dg) * db
                    val orig = (p shr (16 - 8 * c) and 255) / 255f
                    val v = ((orig + (lut - orig) * s).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    rgb = rgb or (v shl (16 - 8 * c))
                }
                out[i] = (0xFF shl 24) or rgb
            }
            return out
        }

        /**
         * Packs to Media3's int[r][g][b] ARGB cube, blended with identity by [strength].
         * Blending the table with identity == blending output with input (trilinear is linear).
         */
        fun toArgbCube(strength: Float): Array<Array<IntArray>> {
            val n = size; val s = strength.coerceIn(0f, 1f)
            return Array(n) { r -> Array(n) { g -> IntArray(n) { b ->
                val i = (r + g * n + b * n * n) * 3 // .cube: red varies fastest
                fun ch(c: Int, idx: Int): Int {
                    val ident = idx / (n - 1f)
                    return ((ident + (data[i + c] - ident) * s).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                }
                (0xFF shl 24) or (ch(0, r) shl 16) or (ch(1, g) shl 8) or ch(2, b)
            } } }
        }
    }

    companion object {
        const val MINI = 17
        private const val BIN_MAGIC = 0x4C555432   // "LUT2"

        /** A number from the file; NaN or infinity (e.g. "1e999") is rejected rather than poisoning the picture. */
        private fun finite(s: String): Float = s.toFloat().also { if (!it.isFinite()) throw notFinite() }
        private fun notFinite() = IllegalArgumentException("LUT contains a value that isn't a finite number (NaN or infinity).")

        fun parse(text: String): CubeLut {
            // Hand-rolled scan (no regex, no boxed floats): a 65-point LUT has ~275,000 lines.
            var size = 0; val min = floatArrayOf(0f, 0f, 0f); val max = floatArrayOf(1f, 1f, 1f)
            var data = FloatArray(3 * 4096); var count = 0
            val len = text.length; var i = if (text.startsWith('\uFEFF')) 1 else 0   // some editors put a byte order mark first
            val tok = IntArray(8)   // start/end of up to 4 tokens
            while (i < len) {
                var e = text.indexOf('\n', i); if (e < 0) e = len
                // Split the line into whitespace-separated tokens.
                var nt = 0; var p = i
                while (p < e && nt < 4) {
                    while (p < e && text[p].isWhitespace()) p++
                    if (p >= e) break
                    val st = p; while (p < e && !text[p].isWhitespace()) p++
                    tok[nt * 2] = st; tok[nt * 2 + 1] = p; nt++
                }
                if (nt > 0 && text[tok[0]] != '#') {
                    val c0 = text[tok[0]]
                    if (c0.isDigit() || c0 == '-' || c0 == '.' || c0 == '+') {
                        if (nt >= 3) {
                            if (count + 3 > data.size) data = data.copyOf(data.size * 2)
                            for (k in 0..2) data[count++] = finite(text.substring(tok[k * 2], tok[k * 2 + 1]))
                        }
                    } else {
                        val key = text.substring(tok[0], tok[1])
                        fun num(k: Int) = finite(text.substring(tok[k * 2], tok[k * 2 + 1]))
                        when (key) {
                            "LUT_3D_SIZE" -> if (nt >= 2) { size = text.substring(tok[2], tok[3]).toInt(); val need = size * size * size * 3; if (need > data.size && size in 2..65) data = data.copyOf(need) }
                            "LUT_1D_SIZE" -> throw IllegalArgumentException("1D LUTs are not supported; use a 3D .cube LUT.")
                            "DOMAIN_MIN" -> if (nt >= 4) for (k in 0..2) min[k] = num(k + 1)
                            "DOMAIN_MAX" -> if (nt >= 4) for (k in 0..2) max[k] = num(k + 1)
                            // Resolve's form: one input range for all three channels.
                            "LUT_3D_INPUT_RANGE" -> if (nt >= 3) { val lo = num(1); val hi = num(2); for (k in 0..2) { min[k] = lo; max[k] = hi } }
                            else -> if (key.equals("nan", true) || key.startsWith("inf", true)) throw notFinite()
                        }
                    }
                }
                i = e + 1
            }
            val vals = data.copyOf(count)
            require(size in 2..65) { "Missing or invalid LUT_3D_SIZE." }
            // Every sample is divided by (max - min): an empty or inverted range would turn the picture to NaN.
            for (k in 0..2) require(max[k] > min[k]) {
                "Invalid input range: the maximum (${max[k]}) must be above the minimum (${min[k]}) for ${"RGB"[k]}."
            }
            require(vals.size == size * size * size * 3) { "LUT has ${vals.size / 3} entries, expected ${size * size * size}." }
            return overUnitRange(CubeLut(size, vals), min, max)
        }

        /**
         * [l] is defined for inputs [min]..[max]; the picture runs 0..1. Returns the LUT over 0..1, so nothing after this
         * has to know about the range. The range says where the inputs sit, never how the outputs are scaled.
         * Inputs outside the range get the LUT's edge value.
         */
        private fun overUnitRange(l: CubeLut, min: FloatArray, max: FloatArray): CubeLut {
            if (min.all { it == 0f } && max.all { it == 1f }) return l
            // Written in code values (0..255, 0..1023...) rather than 0..1: that range is the whole picture.
            if (min.all { it == 0f } && max.all { it >= 100f }) {
                if (l.data.max() > 2f) for (i in l.data.indices) l.data[i] /= max[i % 3]
                return l
            }
            val s = l.size; val n = maxOf(s, 33); val out = FloatArray(n * n * n * 3)
            fun at(r: Int, g: Int, b: Int, c: Int) = l.data[(r + g * s + b * s * s) * 3 + c]
            fun pos(i: Int, c: Int) = ((i / (n - 1f) - min[c]) / (max[c] - min[c])).coerceIn(0f, 1f) * (s - 1)
            var o = 0
            for (bi in 0 until n) for (gi in 0 until n) for (ri in 0 until n) {
                val rf = pos(ri, 0); val gf = pos(gi, 1); val bf = pos(bi, 2)
                val r0 = rf.toInt().coerceAtMost(s - 2); val g0 = gf.toInt().coerceAtMost(s - 2); val b0 = bf.toInt().coerceAtMost(s - 2)
                val dr = rf - r0; val dg = gf - g0; val db = bf - b0
                for (c in 0..2) {
                    fun row(g: Int, b: Int) = at(r0, g, b, c) * (1 - dr) + at(r0 + 1, g, b, c) * dr
                    out[o++] = (row(g0, b0) * (1 - dg) + row(g0 + 1, b0) * dg) * (1 - db) + (row(g0, b0 + 1) * (1 - dg) + row(g0 + 1, b0 + 1) * dg) * db
                }
            }
            return CubeLut(n, out)
        }
    }
}

/** Fingerprint of a LUT's data, ignoring comments, the title, blank lines and spacing, to spot duplicates. */
fun lutHash(text: String): String {
    val ws = Regex("\\s+")
    val norm = text.lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && !it.startsWith("TITLE") }
        .joinToString("\n") { it.split(ws).joinToString(" ") }
    return java.security.MessageDigest.getInstance("SHA-256").digest(norm.toByteArray())
        .joinToString("") { String.format(java.util.Locale.ROOT, "%02x", it) }
}

/** One-line summary of a batch import, e.g. "Imported 3 LUTs. Skipped 1 already in your library." */
fun lutImportSummary(added: Int, duplicates: List<String>, failed: List<Pair<String, String>>): String {
    val parts = mutableListOf<String>()
    if (added > 0) parts += "Imported $added LUT${if (added == 1) "" else "s"}."
    if (duplicates.isNotEmpty()) parts += if (duplicates.size == 1) "Skipped “${duplicates[0]}”: already in your library."
        else "Skipped ${duplicates.size} already in your library."
    if (failed.isNotEmpty()) {
        val shown = failed.take(3).joinToString("; ") { (n, why) -> "“$n” ($why)" }
        parts += "Couldn't import ${failed.size}: $shown" + (if (failed.size > 3) "; and ${failed.size - 3} more." else ".")
    }
    return if (parts.isEmpty()) "No LUTs imported." else parts.joinToString(" ")
}
