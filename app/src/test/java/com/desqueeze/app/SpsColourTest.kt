package com.desqueeze.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Colour labels that only the video stream carries. Headers are from files made with x265 / x264; one is built here by hand. */
class SpsColourTest {
    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private val hlg = "0102200000009000000000003ff000fcfdfafa00000f01a10001002e42010102200000030090000003000003003fa005020169365959a4" +
        "932bc05a848904820000030002000003003210"
    /** Reference sets, scaling lists on. */
    private val pq = "0102200000009000000000003ff000fcfdfafa00000f01a10001002e42010102200000030090000003000003003fa005020169365959a4" +
        "9395e02d424402410000030001000003001908"
    /** H.264, BT.601, full range, with scaling lists. */
    private val sd = "0164001effe1001e6764001eacd940a02ff97016e0a0c0c80000030008000003019078b16cb001000768ebe3cb3002c0fdf8f800"
    /** H.264 with no colour labels anywhere. */
    private val plain = "0164001effe1001a6764001eacd940a063f3e022000003000200000300643e28532c01000668fba3cb22c0fdf8f800"

    @Test fun hevcHlg() = assertEquals(StreamColour(9, 18, 9, false), SpsColour.fromHvcC(bytes(hlg), 0, hlg.length / 2))
    @Test fun hevcPq() = assertEquals(StreamColour(9, 16, 9, false), SpsColour.fromHvcC(bytes(pq), 0, pq.length / 2))
    @Test fun h264FullRange() = assertEquals(StreamColour(5, 6, 6, true), SpsColour.fromAvcC(bytes(sd), 0, sd.length / 2))
    @Test fun h264WithoutLabels() = assertNull(SpsColour.fromAvcC(bytes(plain), 0, plain.length / 2))

    /** Cut short anywhere, a header gives no answer (or the right one), never a crash. */
    @Test fun damagedHeadersAreIgnored() {
        for (h in listOf(hlg, pq)) for (n in 23 until h.length / 2) SpsColour.fromHvcC(bytes(h).copyOf(n), 0, n)
        for (h in listOf(sd, plain)) for (n in 6 until h.length / 2) SpsColour.fromAvcC(bytes(h).copyOf(n), 0, n)
        val junk = java.util.Random(4)
        repeat(3000) { val b = ByteArray(80).also(junk::nextBytes); b[22] = 1; b[23] = 33; SpsColour.fromHvcC(b, 0, b.size); SpsColour.fromAvcC(b, 0, b.size) }
    }

    /** Camera encoders write each reference set relative to the one before; losing count there would misread the labels. */
    @Test fun relativeReferenceSetsAreFollowed() {
        val bits = StringBuilder()
        fun u(v: Int, n: Int) { for (i in n - 1 downTo 0) bits.append(v shr i and 1) }
        fun ue(v: Int) { val s = Integer.toBinaryString(v + 1); bits.append("0".repeat(s.length - 1)).append(s) }
        u(0, 4); u(0, 3); u(1, 1); repeat(96) { u(it % 3 % 2, 1) }   // one layer, any profile
        ue(0); ue(1); ue(1920); ue(1080); u(0, 1); ue(2); ue(2); ue(4)
        u(1, 1); ue(4); ue(2); ue(0)
        repeat(6) { ue(1) }
        u(1, 1); u(1, 1)   // scaling lists: all predicted
        for (size in 0..3) repeat(if (size == 3) 2 else 6) { u(0, 1); ue(0) }
        u(0, 2); u(0, 1)
        ue(3)
        ue(2); ue(1); ue(0); u(1, 1); ue(1); u(1, 1); ue(3); u(1, 1)           // -1 -3 | +4
        u(1, 1); u(1, 1); ue(0); u(1, 1); u(1, 1); u(0, 1); u(1, 1); u(1, 1)    // each one less: -2 -4 | +3, and -1
        u(1, 1); u(0, 1); ue(0); u(1, 1); u(1, 1); u(1, 1); u(1, 1); u(1, 1)    // each one more: four entries and the step itself
        u(1, 1); ue(1); u(5, 8); u(1, 1)   // one long-term picture
        u(0, 2)
        u(1, 1); u(1, 1); u(255, 8); u(4, 16); u(3, 16); u(0, 1); u(1, 1); u(5, 3); u(0, 1); u(1, 1); u(9, 8); u(18, 8); u(9, 8)
        while (bits.length % 8 != 0) bits.append('0')
        val raw = ByteArray(bits.length / 8) { bits.substring(it * 8, it * 8 + 8).toInt(2).toByte() }
        // As in a real stream: a 3 goes in after two zero bytes.
        val sps = java.io.ByteArrayOutputStream().apply { write(0x42); write(1) }; var zeros = 0
        for (v in raw) {
            if (zeros == 2 && v in 0..3) { sps.write(3); zeros = 0 }
            sps.write(v.toInt()); zeros = if (v.toInt() == 0) zeros + 1 else 0
        }
        val box = ByteArray(22) + byteArrayOf(1, 33, 0, 1, 0, sps.size().toByte()) + sps.toByteArray()
        assertEquals(StreamColour(9, 18, 9, false), SpsColour.fromHvcC(box, 0, box.size))
    }
}
