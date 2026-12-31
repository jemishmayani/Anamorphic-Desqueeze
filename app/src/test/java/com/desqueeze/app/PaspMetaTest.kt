package com.desqueeze.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** Header edits for "Keep recording date & location": times, the ©xyz box, and sample offsets. */
class PaspMetaTest {
    private fun box(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size).put(type.toByteArray(Charsets.ISO_8859_1)).put(payload).array()
    private fun cat(vararg parts: ByteArray) = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()

    /** mvhd/tkhd/mdhd version 0 with zero times, and one stco entry pointing at [offset]. */
    private fun moov(offset: Int, udta: ByteArray? = null): ByteArray {
        val mvhd = box("mvhd", ByteArray(100))
        val tkhd = box("tkhd", ByteArray(84))
        val mdhd = box("mdhd", ByteArray(24))
        val stco = box("stco", ByteBuffer.allocate(12).putInt(0).putInt(1).putInt(offset).array())
        val trak = box("trak", cat(tkhd, box("mdia", cat(mdhd, box("minf", box("stbl", stco))))))
        return box("moov", cat(mvhd, trak, udta ?: ByteArray(0)))
    }

    private fun find(d: ByteArray, type: String): Int {
        val t = type.toByteArray(Charsets.ISO_8859_1)
        for (i in 4..d.size - 4) if ((0..3).all { d[i + it] == t[it] }) return i - 4
        return -1
    }

    @Test fun writesTimesAndLocationAndShiftsOffsets() {
        val src = moov(offset = 5000)
        val t = 3_843_000_000L   // seconds since 1904 (2025)
        val out = PaspWriter.patchMoov(src, null, true, null, PaspWriter.Meta(t, "+12.9716+077.5946/"), moovBeforeMdat = true)
        val b = ByteBuffer.wrap(out)
        for (type in listOf("mvhd", "tkhd", "mdhd")) {
            val at = find(out, type)
            assertEquals(type, t, b.getInt(at + 12).toLong() and 0xFFFFFFFFL)   // creation
            assertEquals(type, t, b.getInt(at + 16).toLong() and 0xFFFFFFFFL)   // modification
        }
        val xyz = find(out, "©xyz")
        assertTrue("©xyz written", xyz > 0)
        assertEquals("+12.9716+077.5946/", String(out, xyz + 12, b.getShort(xyz + 8).toInt(), Charsets.US_ASCII))
        val grow = out.size - src.size
        assertTrue(grow > 0)
        assertEquals("stco shifted by the header growth", 5000 + grow, b.getInt(find(out, "stco") + 16))
    }

    @Test fun replacesAnExistingLocationAndKeepsOtherUdtaBoxes() {
        val oldXyz = box("©xyz", cat(ByteBuffer.allocate(4).putShort(5).putShort(0x15c7).array(), "+1+2/".toByteArray()))
        val other = box("©too", "keep".toByteArray())
        val src = moov(offset = 100, udta = box("udta", cat(other, oldXyz)))
        val out = PaspWriter.patchMoov(src, null, true, null, PaspWriter.Meta(null, "-33.8688+151.2093/"), moovBeforeMdat = false)
        val s = String(out, Charsets.ISO_8859_1)
        assertTrue(s.contains("-33.8688+151.2093/")); assertTrue(!s.contains("+1+2/")); assertTrue(s.contains("©tookeep"))
        assertEquals("offsets untouched when media comes first", 100, ByteBuffer.wrap(out).getInt(find(out, "stco") + 16))
    }

    private fun ints(vararg v: Int) = ByteBuffer.allocate(v.size * 4).also { b -> v.forEach { b.putInt(it) } }.array()

    /** A 1920 x 1080 video track turned 90°, with QuickTime's own display sizes ('tapt'). */
    private fun quickTime(): ByteArray {
        val one = 0x10000; val fx = { v: Int -> v shl 16 }
        val tkhd = box("tkhd", cat(ByteArray(40), ints(0, one, 0, -one, 0, 0, fx(1080), 0, 0x40000000, fx(1920), fx(1080))))
        val tapt = box("tapt", cat(box("clef", ints(0, fx(1888), fx(1062))), box("prof", ints(0, fx(1920), fx(1080))), box("enof", ints(0, fx(1920), fx(1080)))))
        val entry = ByteArray(78).also { ByteBuffer.wrap(it).putShort(24, 1920).putShort(26, 1080) }
        val stsd = box("stsd", cat(ints(0, 1), box("avc1", entry)))
        return box("moov", box("trak", cat(tkhd, tapt, box("mdia", box("minf", box("stbl", stsd))))))
    }

    @Test fun quickTimeSizesFollowTheSqueeze() {
        for (horizontal in listOf(true, false)) {
            val out = PaspWriter.patchMoov(quickTime(), 1.5f, horizontal, null, null, false); val b = ByteBuffer.wrap(out)
            fun size(at: Int) = b.getInt(at) shr 16 to (b.getInt(at + 4) shr 16)
            val whole = if (horizontal) 2880 to 1080 else 1920 to 1620
            assertEquals(whole, size(find(out, "tkhd") + 8 + 76)); assertEquals(whole, size(find(out, "prof") + 12))
            assertEquals(if (horizontal) 2832 to 1062 else 1888 to 1593, size(find(out, "clef") + 12))
            assertEquals("encoded size", 1920 to 1080, size(find(out, "enof") + 12))
            // Turned 90°: moved back into view by its displayed height.
            assertEquals(whole.second, b.getInt(find(out, "tkhd") + 8 + 40 + 24) shr 16)
        }
    }

    @Test fun offsetsInFragmentsMoveToo() {
        val tfhd = box("tfhd", ByteBuffer.allocate(16).putInt(1).putInt(1).putLong(9000).array())
        val plain = box("tfhd", ByteBuffer.allocate(8).putInt(0x020000).putInt(1).array())
        val d = PaspWriter.shiftFragment(box("moof", cat(box("mfhd", ByteArray(8)), box("traf", tfhd), box("traf", plain))), 16, 500)
        assertEquals(9016, ByteBuffer.wrap(d).getLong(find(d, "tfhd") + 16))
        val tfra = box("tfra", cat(ints(0, 1, 0, 2), ints(0, 400), ByteArray(3), ints(100, 7000), ByteArray(3)))
        val m = PaspWriter.shiftFragment(box("mfra", tfra), 16, 500); val at = find(m, "tfra") + 24
        assertEquals("before the header: stays", 400, ByteBuffer.wrap(m).getInt(at + 4))
        assertEquals(7016, ByteBuffer.wrap(m).getInt(at + 11 + 4))
    }

    @Test fun copiedFramesGetEvenTimes() {
        // What Android's muxer writes for a copied 25 fps clip with B-frames: bursts, with every frame's own delay on top.
        val steps = listOf(1 to 18000) + List(3) { listOf(4 to 9, 1 to 17964) }.flatten()
        val shown = listOf(0, 18000, 10800, 3600, 7200, 14400, 36000, 28800, 21600, 25200, 32400, 54000, 46800, 39600, 43200, 50400)
        val dts = ArrayList<Int>().apply { var t = 0; for ((n, v) in steps) repeat(n) { add(t); t += v } }
        val late = shown.indices.map { shown[it] + 14418 - dts[it] }
        fun table(type: String, r: List<Pair<Int, Int>>) = box(type, ints(0, r.size, *r.flatMap { listOf(it.first, it.second) }.toIntArray()))
        fun file(edit: Boolean) = box("moov", cat(box("mvhd", ByteArray(100)), box("trak", cat(box("tkhd", ByteArray(84)),
            if (edit) box("edts", box("elst", ints(0, 1, 16005, 14418, 65536))) else ByteArray(0),
            box("mdia", cat(box("mdhd", ByteArray(24)), box("minf", box("stbl", cat(table("stts", steps), table("ctts", late.map { 1 to it }))))))))))
        val out = PaspWriter.patchMoov(file(true), null, true, null, null, moovBeforeMdat = false, evenTimes = true)
        val b = ByteBuffer.wrap(out); val s = find(out, "stts"); val c = find(out, "ctts"); val media = b.getInt(find(out, "elst") + 20)
        assertEquals("one steady rate", 1, b.getInt(s + 12)); assertEquals(16, b.getInt(s + 16)); assertEquals(3600, b.getInt(s + 20))
        val delays = ArrayList<Int>().apply { for (i in 0 until b.getInt(c + 12)) repeat(b.getInt(c + 16 + i * 8)) { add(b.getInt(c + 20 + i * 8)) } }
        assertEquals("shown when they were", shown, delays.mapIndexed { i, d -> i * 3600 + d - media }); assertTrue(delays.all { it >= 0 })
        assertEquals(16 * 3600, b.getInt(find(out, "mdhd") + 24))
        // Without an edit list to take the shift back, nothing is touched.
        assertTrue(PaspWriter.patchMoov(file(false), null, true, null, null, false, evenTimes = true).contentEquals(file(false)))
    }

    @Test fun aHalfCopiedFileIsNoticed() {
        fun boxesOf(d: ByteArray): List<PaspWriter.TopBox> {
            val f = java.io.File.createTempFile("cut", ".mp4")
            try { f.writeBytes(d); return java.io.RandomAccessFile(f, "r").use { PaspWriter.topLevel(it.channel) } } finally { f.delete() }
        }
        val whole = cat(box("ftyp", ByteArray(8)), box("moov", ByteArray(40)), box("mdat", ByteArray(500)))
        assertEquals(listOf("ftyp", "moov", "mdat"), boxesOf(whole).map { it.type }); assertTrue(boxesOf(whole).none { it.cut })
        assertTrue(boxesOf(whole.copyOf(whole.size - 200)).last().cut)
        // Junk after a complete file isn't a cut-off recording.
        assertTrue(boxesOf(cat(whole, ByteArray(20) { 7 })).none { it.cut })
    }

    @Test fun squeezeStillTagsVideoWithMetaOff() {
        // No visual sample entry in this minimal header: tagging must refuse rather than write a broken file.
        var failed = false
        try { PaspWriter.patchMoov(moov(1), 1.33f, true, null, null, false) } catch (_: IllegalArgumentException) { failed = true }
        assertTrue(failed)
    }
}

class Mp4DateTest {
    @Test fun parsesRetrieverDates() {
        assertEquals(1791342048000L, Exporter.parseMp4Date("20261007T030048.000Z"))
        assertEquals(1791342048000L, Exporter.parseMp4Date("20261007T030048Z"))
        assertEquals(null, Exporter.parseMp4Date("19040101T000000.000Z"))   // "no date" placeholder
        assertEquals(null, Exporter.parseMp4Date(null))
        assertEquals(null, Exporter.parseMp4Date("garbage"))
    }
}
