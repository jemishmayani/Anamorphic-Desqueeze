package com.desqueeze.app

/** Colour labels as the H.264 / HEVC stream itself carries them (ISO/IEC 23091 numbers). */
data class StreamColour(val primaries: Int?, val transfer: Int?, val matrix: Int?, val fullRange: Boolean)

/**
 * Reads the colour labels inside the video stream's own header (the "VUI" part of its SPS). Some apps and cameras write
 * them only there and leave the file's "colr" label out; without this, such a BT.2020 or HLG clip was taken for BT.709.
 * Anything unreadable gives null.
 */
object SpsColour {
    /** From an hvcC box's contents: its first SPS. */
    fun fromHvcC(d: ByteArray, start: Int, end: Int): StreamColour? = quietly {
        var p = start + 22; val arrays = u8(d, p++)
        repeat(arrays) {
            val type = u8(d, p) and 0x3F; val n = u16(d, p + 1); p += 3
            repeat(n) {
                val len = u16(d, p); p += 2
                if (p + len > end) return@quietly null
                if (type == 33) return@quietly hevc(Bits(d, p + 2, p + len))
                p += len
            }
        }
        null
    }

    /** From an avcC box's contents: its first SPS. */
    fun fromAvcC(d: ByteArray, start: Int, end: Int): StreamColour? = quietly {
        if (u8(d, start + 5) and 0x1F == 0) return@quietly null
        val len = u16(d, start + 6); val p = start + 8
        if (p + len > end) null else avc(Bits(d, p + 1, p + len))
    }

    private inline fun quietly(f: () -> StreamColour?): StreamColour? = try { f() } catch (_: IndexOutOfBoundsException) { null }

    private fun hevc(b: Bits): StreamColour? {
        b.skip(4); val sub = b.u(3); b.skip(1)
        b.skip(88 + 8)   // general profile and level
        val has = List(sub) { b.flag() to b.flag() }
        if (sub > 0) b.skip(2 * (8 - sub))
        for ((profile, level) in has) { if (profile) b.skip(88); if (level) b.skip(8) }
        b.ue()
        if (b.ue() == 3) b.skip(1)
        b.ue(); b.ue()
        if (b.flag()) repeat(4) { b.ue() }
        b.ue(); b.ue()
        val pocBits = b.ue() + 4
        val all = b.flag()
        repeat(if (all) sub + 1 else 1) { b.ue(); b.ue(); b.ue() }
        repeat(6) { b.ue() }
        if (b.flag() && b.flag()) scalingLists(b)
        b.skip(2)
        if (b.flag()) { b.skip(8); b.ue(); b.ue(); b.skip(1) }
        referenceSets(b)
        if (b.flag()) repeat(b.count(32)) { b.skip(pocBits + 1) }
        b.skip(2)
        return if (b.flag()) vui(b) else null
    }

    private fun scalingLists(b: Bits) {
        for (size in 0..3) for (m in 0 until 6 step (if (size == 3) 3 else 1)) {
            if (!b.flag()) b.ue()
            else { if (size > 1) b.ue(); repeat(minOf(64, 1 shl (4 + (size shl 1)))) { b.ue() } }
        }
    }

    /** Skips the short-term reference picture sets; each can be written relative to the one before, so they have to be followed. */
    private fun referenceSets(b: Bits) {
        val n = b.count(64)
        var before = emptyList<Int>(); var after = emptyList<Int>()
        for (i in 0 until n) {
            val s0 = ArrayList<Int>(); val s1 = ArrayList<Int>()
            if (i > 0 && b.flag()) {
                val negative = b.flag(); val rps = (b.ue() + 1) * (if (negative) -1 else 1)
                val total = before.size + after.size
                val use = BooleanArray(total + 1) { if (b.flag()) true else b.flag() }
                for (j in after.indices.reversed()) { val d = after[j] + rps; if (d < 0 && use[before.size + j]) s0 += d }
                if (rps < 0 && use[total]) s0 += rps
                for (j in before.indices) { val d = before[j] + rps; if (d < 0 && use[j]) s0 += d }
                for (j in before.indices.reversed()) { val d = before[j] + rps; if (d > 0 && use[j]) s1 += d }
                if (rps > 0 && use[total]) s1 += rps
                for (j in after.indices) { val d = after[j] + rps; if (d > 0 && use[before.size + j]) s1 += d }
            } else {
                val neg = b.count(16); val pos = b.count(16)
                var d = 0; repeat(neg) { d -= b.ue() + 1; b.skip(1); s0 += d }
                d = 0; repeat(pos) { d += b.ue() + 1; b.skip(1); s1 += d }
            }
            before = s0; after = s1
        }
    }

    private fun avc(b: Bits): StreamColour? {
        val profile = b.u(8); b.skip(16); b.ue()
        if (profile in HIGH_PROFILES) {
            val chroma = b.ue(); if (chroma == 3) b.skip(1)
            b.ue(); b.ue(); b.skip(1)
            if (b.flag()) for (i in 0 until if (chroma == 3) 12 else 8) if (b.flag()) {
                var last = 8; var next = 8
                repeat(if (i < 6) 16 else 64) { if (next != 0) next = (last + b.se() + 256) and 255; if (next != 0) last = next }
            }
        }
        b.ue()
        when (b.ue()) { 0 -> b.ue(); 1 -> { b.skip(1); b.ue(); b.ue(); repeat(b.count(255)) { b.ue() } } }
        b.ue(); b.skip(1); b.ue(); b.ue()
        if (!b.flag()) b.skip(1)
        b.skip(1)
        if (b.flag()) repeat(4) { b.ue() }
        return if (b.flag()) vui(b) else null
    }

    /** The start of the VUI is the same in both. */
    private fun vui(b: Bits): StreamColour? {
        if (b.flag() && b.u(8) == 255) b.skip(32)
        if (b.flag()) b.skip(1)
        if (!b.flag()) return null
        b.skip(3); val full = b.flag()
        if (!b.flag()) return StreamColour(null, null, null, full)
        fun known() = b.u(8).takeIf { it != 2 }   // 2: unspecified
        return StreamColour(known(), known(), known(), full)
    }

    private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
    private fun u8(d: ByteArray, p: Int) = d[p].toInt() and 0xFF
    private fun u16(d: ByteArray, p: Int) = (u8(d, p) shl 8) or u8(d, p + 1)

    /** Bit reader over a stream header; drops the 0x03 bytes the stream format puts after two zero bytes. */
    private class Bits(d: ByteArray, from: Int, to: Int) {
        private val b: ByteArray
        private var pos = 0
        init {
            val out = java.io.ByteArrayOutputStream(maxOf(0, to - from)); var zeros = 0
            for (i in from until to) {
                val v = u8(d, i)
                if (zeros >= 2 && v == 3) { zeros = 0; continue }
                zeros = if (v == 0) zeros + 1 else 0
                out.write(v)
            }
            b = out.toByteArray()
        }
        fun flag(): Boolean { val v = b[pos shr 3].toInt() shr (7 - (pos and 7)) and 1; pos++; return v == 1 }
        fun u(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or (if (flag()) 1 else 0) }; return v }
        fun skip(n: Int) { pos += n }
        fun ue(): Int {
            var zeros = 0
            while (!flag()) if (++zeros > 31) throw IndexOutOfBoundsException()
            return (1 shl zeros) - 1 + u(zeros)
        }
        fun se(): Int { val v = ue(); return if (v and 1 == 1) (v + 1) / 2 else -(v / 2) }
        /** A count from the file, which can't be more than [max]. */
        fun count(max: Int): Int = ue().also { if (it > max) throw IndexOutOfBoundsException() }
    }
}
