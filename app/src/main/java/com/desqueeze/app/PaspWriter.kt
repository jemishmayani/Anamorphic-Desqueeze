package com.desqueeze.app

import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.coroutines.cancellation.CancellationException

/**
 * Lossless de-squeeze, like setting "pixel aspect ratio" in DaVinci Resolve.
 *
 * The video/audio data is copied byte-for-byte. Only the MP4/MOV header (moov) changes:
 * a 'pasp' (pixel aspect ratio) box is written into the video track, telling players to
 * display each pixel [squeeze]× wider. 10-bit, log/HDR, bitrate, fps, audio, timecode and
 * metadata are all untouched, and it takes as long as copying the file.
 */
object PaspWriter {
    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl")
    private val VISUAL = setOf("hvc1", "hev1", "avc1", "avc3", "dvh1", "dvhe", "dva1", "dvav", "av01", "vp09", "mp4v",
        "apch", "apcn", "apcs", "apco", "ap4h", "ap4x", "mjpa", "mjpb", "jpeg")

    private class Node(
        val type: String,
        var prefix: ByteArray = ByteArray(0),
        var children: MutableList<Node>? = null,
        var raw: ByteArray? = null,
        var trailer: ByteArray = ByteArray(0),
    )

    /** [cut]: the media data, which should go on past the end of the file. */
    data class TopBox(val type: String, val offset: Long, val size: Long, val cut: Boolean = false)

    /**
     * Header metadata to write: the recording time (seconds since 1904, as MP4 stores it) into mvhd/tkhd/mdhd,
     * and a location (ISO 6709, e.g. "+12.9716+077.5946/") as a '©xyz' box in moov/udta. Null fields are left alone.
     */
    data class Meta(val mp4Time: Long? = null, val iso6709: String? = null)

    /** Returns the pixel-aspect ratio as a reduced fraction, e.g. 1.33 -> 133:100. */
    fun ratio(squeeze: Float): Pair<Int, Int> {
        var h = Math.round(squeeze * 1000).toLong(); var v = 1000L
        tailrec fun gcd(a: Long, b: Long): Long = if (b == 0L) a else gcd(b, a % b)
        val g = gcd(h, v); h /= g; v /= g
        return h.toInt() to v.toInt()
    }

    /**
     * @param storedHorizontal stretch along the stored pixel width (normal) or height (vertical anamorphic).
     * @param rotation new clockwise display rotation for the video track, or null to keep the file's own.
     * @param evenTimes for files Android's own muxer just wrote, see [evenTimes].
     * @return false when the source ends before it should (a partly copied file), so the copy does too.
     * @param cancelled checked between 4 MB chunks; true throws [CancellationException] (the caller deletes the output).
     */
    fun write(ctx: Context, src: Uri, out: OutputStream, squeeze: Float?, storedHorizontal: Boolean = true,
              rotation: Int? = null, meta: Meta? = null, evenTimes: Boolean = false, cancelled: () -> Boolean = { false }, onProgress: (Int) -> Unit): Boolean {
        var whole = true
        val pfd = ctx.contentResolver.openFileDescriptor(src, "r") ?: throw IllegalArgumentException("Can't open the source file.")
        // AutoCloseInputStream owns the descriptor, so it is closed exactly once (Android aborts on double close).
        run {
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).channel.use { ch ->
                val boxes = topLevel(ch)
                Diag.step("Boxes: " + boxes.joinToString { "${it.type}@${it.offset}+${it.size}" }.take(400))
                val moov = boxes.firstOrNull { b -> b.type == "moov" } ?: throw IllegalArgumentException(
                    if (boxes.any { b -> b.type == "ftyp" || b.type == "mdat" }) "This file has no header: it's damaged, or the recording was cut off. A repair tool from your camera's maker may rebuild it."
                    else "Lossless works with MP4 and MOV files, and this one is another kind. Use Re-encode for it.")
                whole = boxes.none { b -> b.cut }
                require(moov.size < 256L * 1024 * 1024) { "File header is unusually large." }
                val moovBytes = readFully(ch, moov.offset, moov.size.toInt())
                val patched = patchMoov(moovBytes, squeeze, storedHorizontal, rotation, meta, moovBeforeMdat = boxes.any { b -> (b.type == "mdat" || b.cut) && b.offset > moov.offset }, moovOffset = moov.offset, evenTimes = evenTimes)
                val grow = patched.size - moovBytes.size

                Diag.step("Header patched: ${moovBytes.size} -> ${patched.size} bytes; copying")
                val total = boxes.sumOf { b -> b.size }.coerceAtLeast(1)
                var done = 0L
                val buf = ByteBuffer.allocate(4 shl 20)
                for (b in boxes) {
                    if (b === moov) { out.write(patched); done += b.size; continue }
                    // Files written in pieces (fragments) can say where each piece's data is, counted from the start of the file.
                    if (grow != 0 && b.offset > moov.offset && (b.type == "moof" || b.type == "mfra") && b.size < 64L * 1024 * 1024) {
                        out.write(shiftFragment(readFully(ch, b.offset, b.size.toInt()), grow, moov.offset)); done += b.size; continue
                    }
                    var pos = b.offset; val end = b.offset + b.size
                    while (pos < end) {
                        if (cancelled()) throw CancellationException("Export cancelled")
                        buf.clear(); if (end - pos < buf.capacity()) buf.limit((end - pos).toInt())
                        val n = ch.read(buf, pos); if (n <= 0) throw IllegalStateException("Unexpected end of file.")
                        out.write(buf.array(), 0, n); pos += n; done += n
                        onProgress((done * 100 / total).toInt().coerceAtMost(99))
                    }
                }
                out.flush()
            }
        }
        onProgress(100)
        return whole
    }

    fun topLevel(ch: FileChannel): List<TopBox> {
        val size = ch.size(); val list = mutableListOf<TopBox>(); var pos = 0L
        val h = ByteBuffer.allocate(16)
        while (pos + 8 <= size) {
            h.clear(); ch.read(h, pos); h.flip()
            var len = h.int.toLong() and 0xFFFFFFFFL
            val type = String(ByteArray(4).also { a -> h.get(a) }, Charsets.ISO_8859_1)
            if (len == 1L) len = h.long else if (len == 0L) len = size - pos
            if (len < 8 || pos + len > size) { // trailing junk: keep it as-is
                list += TopBox("????", pos, size - pos, cut = type == "mdat"); break
            }
            list += TopBox(type, pos, len); pos += len
        }
        return list
    }

    private fun readFully(ch: FileChannel, off: Long, len: Int): ByteArray {
        val b = ByteBuffer.allocate(len); var p = off
        while (b.hasRemaining()) { val n = ch.read(b, p); if (n <= 0) break; p += n }
        return b.array()
    }

    /* ---------------- moov patching ---------------- */

    internal fun patchMoov(moov: ByteArray, squeeze: Float?, storedHorizontal: Boolean, rotation: Int?, meta: Meta?, moovBeforeMdat: Boolean,
                            moovOffset: Long = 0, evenTimes: Boolean = false): ByteArray {
        val root = parse(moov, 0, moov.size, "").single()
        if (evenTimes) root.children!!.filter { it.type == "trak" }.forEach { t -> runCatching { evenTimes(t) }.onFailure { Diag.step("Frame times left as they are: $it") } }
        if (meta != null) patchMeta(root, meta)
        if (squeeze == null) return finish(root, moov.size, moovBeforeMdat, moovOffset)
        val (a, b) = ratio(squeeze)
        val (hs, vs) = if (storedHorizontal) a to b else b to a
        val pasp = ByteBuffer.allocate(8).putInt(hs).putInt(vs).array()
        var visualFound = 0
        for (trak in root.children!!.filter { it.type == "trak" }) {
            var w = 0; var h = 0; var isVideo = false
            walk(trak) { n, parent ->
                if (parent?.type == "stsd" && n.type in VISUAL) {
                    isVideo = true; visualFound++
                    val pb = ByteBuffer.wrap(n.prefix); w = pb.getShort(24).toInt() and 0xFFFF; h = pb.getShort(26).toInt() and 0xFFFF
                    val kids = n.children!!
                    val existing = kids.firstOrNull { it.type == "pasp" }
                    if (existing != null) existing.raw = pasp else kids += Node("pasp", raw = pasp)
                }
            }
            if (isVideo && w > 0 && h > 0) {
                trak.children!!.firstOrNull { it.type == "tkhd" }?.let { patchTkhd(it, w, h, hs, vs, rotation) }
                trak.children!!.firstOrNull { it.type == "tapt" }?.let { patchTapt(it, w, h, hs, vs) }
            }
        }
        require(visualFound > 0) { "No supported video track found to tag." }
        return finish(root, moov.size, moovBeforeMdat, moovOffset)
    }

    /** Serializes; the offsets of samples that sit after the header (at [moovOffset]) move by the bytes it grew. */
    private fun finish(root: Node, oldSize: Int, moovBeforeMdat: Boolean, moovOffset: Long): ByteArray {
        val first = ByteArrayOutputStream(oldSize + 128).also { serialize(root, it) }.toByteArray()
        val grow = first.size - oldSize
        if (!moovBeforeMdat || grow == 0) return first
        walk(root) { n, _ -> if (n.type == "stco" || n.type == "co64") shiftOffsets(n, grow, moovOffset) }
        return ByteArrayOutputStream(first.size).also { serialize(root, it) }.toByteArray()
    }

    /** Recording time into mvhd, every tkhd and mdhd; location as moov/udta/©xyz (replacing any old one). */
    private fun patchMeta(root: Node, meta: Meta) {
        meta.mp4Time?.let { t ->
            walk(root) { n, _ ->
                val raw = n.raw
                if ((n.type == "mvhd" || n.type == "tkhd" || n.type == "mdhd") && raw != null && raw.size >= 20) {
                    val b = ByteBuffer.wrap(raw)
                    if (raw[0].toInt() == 1) { b.putLong(4, t); b.putLong(12, t) }
                    else { val v = t.coerceIn(0, 0xFFFFFFFFL).toInt(); b.putInt(4, v); b.putInt(8, v) }
                }
            }
        }
        meta.iso6709?.let { loc ->
            val str = loc.toByteArray(Charsets.US_ASCII)
            val xyz = ByteBuffer.allocate(4 + str.size).putShort(str.size.toShort()).putShort(0x15c7).put(str).array()
            val kids = root.children!!
            val udta = kids.firstOrNull { it.type == "udta" }
            if (udta == null) { kids += Node("udta", children = mutableListOf(Node("\u00a9xyz", raw = xyz))); return@let }
            // udta is kept raw elsewhere; open it here only if it parses cleanly as boxes.
            val inner = udta.raw?.let { r -> runCatching { parse(r, 0, r.size, "udta") }.getOrNull() } ?: udta.children ?: return@let
            inner.removeAll { it.type == "\u00a9xyz" }
            inner += Node("\u00a9xyz", raw = xyz)
            udta.raw = null; udta.children = inner
        }
    }

    /**
     * Track header: display size (what QuickTime/Photos use instead of pasp) and,
     * if requested, the rotation matrix. Same byte length, so no offsets move.
     */
    private fun patchTkhd(tkhd: Node, w: Int, h: Int, hs: Int, vs: Int, rotation: Int?) {
        val raw = tkhd.raw ?: return
        val b = ByteBuffer.wrap(raw)
        val m = if (raw[0].toInt() == 1) 52 else 40
        if (raw.size < m + 44) return
        val dw = w.toDouble() * (if (hs > vs) hs.toDouble() / vs else 1.0)
        val dh = h.toDouble() * (if (vs > hs) vs.toDouble() / hs else 1.0)
        // The matrix turns the picture around its corner and then moves it back into view, by its size as displayed.
        val fw = fixed(dw); val fh = fixed(dh); val one = 0x10000
        if (rotation == null) when (listOf(b.getInt(m), b.getInt(m + 4), b.getInt(m + 12), b.getInt(m + 16))) {
            listOf(0, one, -one, 0) -> if (b.getInt(m + 24) != 0) b.putInt(m + 24, fh)
            listOf(-one, 0, 0, -one) -> { if (b.getInt(m + 24) != 0) b.putInt(m + 24, fw); if (b.getInt(m + 28) != 0) b.putInt(m + 28, fh) }
            listOf(0, -one, one, 0) -> if (b.getInt(m + 28) != 0) b.putInt(m + 28, fw)
        } else {
            val w30 = 0x40000000
            val (ma, mb, mc, md, tx, ty) = when (((rotation % 360) + 360) % 360) {
                90 -> M6(0, one, -one, 0, fh, 0)
                180 -> M6(-one, 0, 0, -one, fw, fh)
                270 -> M6(0, -one, one, 0, 0, fw)
                else -> M6(one, 0, 0, one, 0, 0)
            }
            b.putInt(m, ma); b.putInt(m + 4, mb); b.putInt(m + 8, 0)
            b.putInt(m + 12, mc); b.putInt(m + 16, md); b.putInt(m + 20, 0)
            b.putInt(m + 24, tx); b.putInt(m + 28, ty); b.putInt(m + 32, w30)
        }
        b.putInt(m + 36, fw); b.putInt(m + 40, fh)
    }

    private fun fixed(v: Double) = (v * 65536).toLong().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    /**
     * QuickTime's own display sizes ('clef' and 'prof' inside 'tapt'), which QuickTime Player and Final Cut go by before
     * anything else. Left alone, they kept showing the clip squeezed. 'enof' is the encoded size and stays.
     */
    private fun patchTapt(tapt: Node, w: Int, h: Int, hs: Int, vs: Int) {
        val raw = tapt.raw ?: return
        val b = ByteBuffer.wrap(raw)
        val at = HashMap<String, Int>(); var p = 0
        while (p + 8 <= raw.size) {
            val size = b.getInt(p)
            if (size < 8 || p + size > raw.size) break
            if (size >= 20) at[String(raw, p + 4, 4, Charsets.ISO_8859_1)] = p + 12
            p += size
        }
        // 'prof' is the whole picture as displayed so far; 'clef' can be a little smaller (a clean aperture) and keeps that proportion.
        val whole = at["prof"] ?: at["clef"] ?: return
        val oldW = b.getInt(whole).toDouble() / 65536; val oldH = b.getInt(whole + 4).toDouble() / 65536
        if (oldW < 1 || oldH < 1) return
        val kx = w * (if (hs > vs) hs.toDouble() / vs else 1.0) / oldW; val ky = h * (if (vs > hs) vs.toDouble() / hs else 1.0) / oldH
        for (t in listOf("prof", "clef")) at[t]?.let { q ->
            b.putInt(q, fixed(b.getInt(q).toDouble() / 65536 * kx)); b.putInt(q + 4, fixed(b.getInt(q + 4).toDouble() / 65536 * ky))
        }
    }
    private data class M6(val a: Int, val b: Int, val c: Int, val d: Int, val tx: Int, val ty: Int)

    private fun Node.child(type: String) = children?.firstOrNull { it.type == type }

    /**
     * Android's muxer isn't told in which order frames are decoded, and guesses: a copied clip with B-frames came out with
     * frames 0.2 s apart and then four at once. Every frame still showed at its right time, but editors read the frame rate
     * from that list and took the clip for one with a changing rate. This writes the list a camera would have written, and
     * keeps the time each frame is shown.
     */
    private fun evenTimes(trak: Node) {
        val mdia = trak.child("mdia") ?: return; val stbl = mdia.child("minf")?.child("stbl") ?: return
        val stts = stbl.child("stts") ?: return; val ctts = stbl.child("ctts") ?: return; val mdhd = mdia.child("mdhd")?.raw ?: return
        fun runs(n: Node): LongArray { val b = ByteBuffer.wrap(n.raw!!); val out = ArrayList<Long>()
            for (i in 0 until b.getInt(4)) { val v = b.getInt(12 + i * 8).toLong(); repeat(b.getInt(8 + i * 8)) { out += v } }; return out.toLongArray() }
        val step = runs(stts); val late = runs(ctts); val n = step.size
        if (n < 2 || late.size != n) return
        var t = 0L; val shown = LongArray(n) { i -> (t + late[i]).also { t += step[i] } }
        val order = shown.sortedArray(); val first = order[0]
        val delay = (0 until n).maxOf { order[it] - shown[it] }
        val shift = delay - first   // how much later every frame now sits in the track, taken back by the edit list
        if (shift != 0L) {
            val edts = trak.child("edts")?.raw ?: return; val e = ByteBuffer.wrap(edts)   // size, 'elst', version, count, length, start, speed
            if (edts.size < 28 || e.getInt(4) != 0x656C7374 || e.getInt(8) != 0 || e.getInt(12) != 1 || e.getInt(20) < 0 || e.getInt(20) + shift !in 0..Int.MAX_VALUE) return
            e.putInt(20, (e.getInt(20) + shift).toInt())
        }
        val steps = LongArray(n) { i -> if (i < n - 1) order[i + 1] - order[i] else order[n - 1] - order[n - 2] }
        fun table(v: LongArray): ByteArray {
            val r = ArrayList<LongArray>()
            for (x in v) if (r.isNotEmpty() && r.last()[1] == x) r.last()[0]++ else r += longArrayOf(1, x)
            return ByteBuffer.allocate(8 + r.size * 8).putInt(0).putInt(r.size).also { b -> r.forEach { b.putInt(it[0].toInt()).putInt(it[1].toInt()) } }.array()
        }
        stts.raw = table(steps); ctts.raw = table(LongArray(n) { shown[it] - order[it] + delay })
        val b = ByteBuffer.wrap(mdhd); if (mdhd[0].toInt() == 1) b.putLong(24, steps.sum()) else b.putInt(16, steps.sum().toInt())
    }

    private fun walk(n: Node, parent: Node? = null, f: (Node, Node?) -> Unit) {
        f(n, parent); n.children?.toList()?.forEach { walk(it, n, f) }
    }

    private fun shiftOffsets(n: Node, delta: Int, after: Long) {
        val b = ByteBuffer.wrap(n.raw!!)
        val count = b.getInt(4)
        if (n.type == "stco") for (i in 0 until count) {
            val at = 8 + i * 4; val old = b.getInt(at).toLong() and 0xFFFFFFFFL
            if (old < after) continue
            val v = old + delta
            require(v <= 0xFFFFFFFFL) { "File too large for lossless mode; use Re-encode." }
            b.putInt(at, v.toInt())
        } else for (i in 0 until count) { val at = 8 + i * 8; val old = b.getLong(at); if (old >= after) b.putLong(at, old + delta) }
    }

    /** A 'moof' or 'mfra' box with its whole-file offsets (past [after]) moved by [delta]; anything it can't read stays as it is. */
    internal fun shiftFragment(d: ByteArray, delta: Int, after: Long): ByteArray {
        val b = ByteBuffer.wrap(d)
        fun go(start: Int, end: Int) {
            var p = start
            while (p + 8 <= end) {
                val size = b.getInt(p); val type = String(d, p + 4, 4, Charsets.ISO_8859_1)
                if (size < 8 || p + size > end) return
                when (type) {
                    "moof", "traf", "mfra" -> go(p + 8, p + size)
                    // Base data offset, when the flags say there is one.
                    "tfhd" -> if (size >= 24 && b.getInt(p + 8) and 1 != 0) { val v = b.getLong(p + 16); if (v >= after) b.putLong(p + 16, v + delta) }
                    // The seek table: where each fragment starts.
                    "tfra" -> if (size >= 24) {
                        val wide = d[p + 8].toInt() == 1; val lens = b.getInt(p + 16); val n = b.getInt(p + 20)
                        val entry = (if (wide) 16 else 8) + (lens shr 4 and 3) + (lens shr 2 and 3) + (lens and 3) + 3
                        for (i in 0 until n) {
                            val at = p + 24 + i.toLong() * entry
                            if (at + entry > p + size) break
                            if (wide) { val v = b.getLong(at.toInt() + 8); if (v >= after) b.putLong(at.toInt() + 8, v + delta) }
                            else { val v = b.getInt(at.toInt() + 4).toLong() and 0xFFFFFFFFL; if (v >= after) b.putInt(at.toInt() + 4, (v + delta).toInt()) }
                        }
                    }
                }
                p += size
            }
        }
        go(0, d.size)
        return d
    }

    private fun parse(d: ByteArray, start: Int, end: Int, parentType: String): MutableList<Node> {
        val out = mutableListOf<Node>(); var p = start
        val bb = ByteBuffer.wrap(d)
        while (p < end) {
            if (end - p < 8) { // e.g. QuickTime's 4-byte terminator
                out.lastOrNull()?.let { it.trailer = it.trailer + d.copyOfRange(p, end) } ?: run {
                    out += Node("    ", raw = d.copyOfRange(p, end)) }
                break
            }
            var size = bb.getInt(p).toLong() and 0xFFFFFFFFL
            val type = String(d, p + 4, 4, Charsets.ISO_8859_1)
            var hdr = 8
            if (size == 1L) { size = bb.getLong(p + 8); hdr = 16 } else if (size == 0L) size = (end - p).toLong()
            require(size >= hdr && p + size <= end) { "Damaged file header ($type)." }
            val ps = p + hdr; val pe = (p + size).toInt()
            out += when {
                type in CONTAINERS -> Node(type, children = parse(d, ps, pe, type))
                type == "stsd" -> Node(type, prefix = d.copyOfRange(ps, ps + 8), children = parse(d, ps + 8, pe, type))
                parentType == "stsd" && type in VISUAL && pe - ps >= 78 ->
                    Node(type, prefix = d.copyOfRange(ps, ps + 78), children = parse(d, ps + 78, pe, type))
                else -> Node(type, raw = d.copyOfRange(ps, pe))
            }
            p = pe
        }
        return out
    }

    private fun serialize(n: Node, out: ByteArrayOutputStream) {
        if (n.type == "    ") { out.write(n.raw!!); return }
        val body = ByteArrayOutputStream()
        body.write(n.prefix)
        n.children?.forEach { serialize(it, body) } ?: body.write(n.raw!!)
        val payload = body.toByteArray()
        val size = 8 + payload.size
        out.write(ByteBuffer.allocate(8).putInt(size).put(n.type.toByteArray(Charsets.ISO_8859_1)).array())
        out.write(payload)
        out.write(n.trailer) // trailer bytes belong to the parent's payload, after this box
    }
}
