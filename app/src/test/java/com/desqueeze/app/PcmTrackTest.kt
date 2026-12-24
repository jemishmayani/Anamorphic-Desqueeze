package com.desqueeze.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * PCM read from real MOV / MP4 files (made with ffmpeg), sample by sample: every way the camera formats store it,
 * the timeline (late starts, positions outside the sound), and the resampler for recordings above 48 kHz.
 */
class PcmTrackTest {
    /** What every file holds: 0.1 s where frame i of channel c is this value. */
    private fun expected(i: Long, c: Int) = ((i * 37 + c * 1009) % 2001 - 1000) / 1024f

    private fun <T> open(name: String, body: (PcmTrack, java.nio.channels.FileChannel) -> T): T =
        RandomAccessFile(File(javaClass.getResource("/pcm/$name")!!.toURI()), "r").use { f ->
            body(checkNotNull(PcmTrack.open(f.channel)) { "$name not read" }, f.channel) }

    private fun check(name: String, label: String, rate: Int, ch: Int, late: Int = 0) = open(name) { t, f ->
        assertEquals(name, label, t.label); assertEquals(name, rate, t.sampleRate); assertEquals(name, ch, t.channels)
        val n = rate / 10
        assertEquals("$name start", late.toLong(), t.firstFrame); assertEquals("$name end", (late + n).toLong(), t.endFrame)
        val out = FloatArray((n + 400) * ch) { 9f }
        // From before the start to after the end, in uneven pieces.
        var at = -200L; val piece = FloatArray(777 * ch)
        while (at < n + 200) {
            val k = minOf(777L, n + 200 - at).toInt(); t.read(f, at + late, k, piece)
            System.arraycopy(piece, 0, out, ((at + 200) * ch).toInt(), k * ch); at += k
        }
        for (i in -200L until n + 200) for (c in 0 until ch) {
            val want = if (i in 0 until n) expected(i, c) else 0f
            assertEquals("$name frame $i channel $c", want, out[((i + 200) * ch + c).toInt()], 1e-6f)
        }
    }

    @Test fun sixteenBit() { check("sowt.mov", "16-bit PCM", 48000, 2); check("twos_mono.mov", "16-bit PCM", 44100, 1); check("ipcm16.mp4", "16-bit PCM", 48000, 2) }
    @Test fun twentyFourBit() { check("in24_le.mov", "24-bit PCM", 48000, 2); check("in24_be.mov", "24-bit PCM", 48000, 2); check("ipcm24_4ch.mp4", "24-bit PCM", 48000, 4) }
    @Test fun thirtyTwoBit() = check("in32_be.mov", "32-bit PCM", 48000, 2)
    @Test fun float() { check("fl32_le.mov", "32-bit float PCM", 48000, 2); check("fl64_be.mov", "64-bit float PCM", 48000, 2); check("fpcm32.mp4", "32-bit float PCM", 48000, 2) }
    @Test fun highRate() = check("lpcm24_96k.mov", "24-bit PCM", 96000, 2)
    @Test fun lateStart() = check("late.mov", "24-bit PCM", 48000, 2, late = 1920)

    @Test fun otherFilesAreLeftAlone() {
        for (n in listOf("/gamma/hlg.mp4", "/raw_plain.dng"))
            RandomAccessFile(File(javaClass.getResource(n)!!.toURI()), "r").use { assertNull(n, PcmTrack.open(it.channel)) }
    }

    /** ffmpeg 6 writes "32" into the header of 24-bit files; the samples decide. */
    @Test fun wrongBitDepthInHeader() {
        val d = File(javaClass.getResource("/pcm/ipcm24_4ch.mp4")!!.toURI()).readBytes()
        val at = String(d, Charsets.ISO_8859_1).indexOf("pcmC") + 9
        assertEquals(24, d[at].toInt()); d[at] = 32
        val f = File.createTempFile("pcm", ".mp4").apply { writeBytes(d) }
        try { RandomAccessFile(f, "r").use { a ->
            val t = PcmTrack.open(a.channel)!!; assertEquals("24-bit PCM", t.label)
            val out = FloatArray(400); t.read(a.channel, 1000, 100, out)
            for (i in 0 until 100) for (c in 0 until 4) assertEquals(expected(1000L + i, c), out[i * 4 + c], 1e-6f)
        } } finally { f.delete() }
    }

    @Test fun damagedFilesNeverThrow() {
        val good = File(javaClass.getResource("/pcm/in24_le.mov")!!.toURI()).readBytes()
        val r = java.util.Random(7); val f = File.createTempFile("pcm", ".mov")
        try {
            repeat(3000) {
                val d = good.copyOf(if (it % 5 == 0) r.nextInt(good.size) else good.size)
                repeat(1 + r.nextInt(6)) { if (d.isNotEmpty()) d[if (d.size > 2000) d.size - 1 - r.nextInt(1800) else r.nextInt(d.size)] = r.nextInt().toByte() }
                f.writeBytes(d)
                RandomAccessFile(f, "r").use { a -> PcmTrack.open(a.channel)?.let { t -> t.read(a.channel, 0, 512, FloatArray(512 * t.channels)) } }
            }
        } finally { f.delete() }
    }

    /** Level (RMS) of a tone after resampling, and its error against the ideal tone, both in dB relative to the input. */
    private fun tone(inRate: Int, outRate: Int, hz: Double): Pair<Double, Double> {
        val rs = Resampler(inRate, outRate, 1) { from, n, out -> for (i in 0 until n) out[i] = sin(2 * PI * hz * (from + i) / inRate).toFloat() }
        val out = FloatArray(outRate / 10); var sum = 0.0; var err = 0.0
        rs.read(100_000, out.size, out)
        for (i in out.indices) { val w = sin(2 * PI * hz * (100_000L + i) / outRate); sum += out[i] * out[i]; err += (out[i] - w) * (out[i] - w) }
        fun db(v: Double) = 20 * Math.log10(sqrt(v / out.size) * sqrt(2.0) + 1e-12)
        return db(sum) to db(err)
    }

    @Test fun resamplerKeepsLevelAndTiming() {
        for ((a, b) in listOf(96000 to 48000, 88200 to 44100, 192000 to 48000, 64000 to 48000)) for (hz in listOf(100.0, 1000.0, 10000.0, 18000.0)) {
            val (level, error) = tone(a, b, hz)
            assertTrue("$a->$b at $hz Hz: level $level dB", abs(level) < 0.05)
            assertTrue("$a->$b at $hz Hz: error $error dB", error < -60)
        }
    }
    @Test fun resamplerRemovesWhatWouldFoldBack() { assertTrue(tone(96000, 48000, 30000.0).first < -70); assertTrue(tone(192000, 48000, 70000.0).first < -70) }

    @Test fun aacRates() {
        assertNotNull(Resampler)
        assertEquals(48000, Resampler.aacRate(48000)); assertEquals(44100, Resampler.aacRate(44100)); assertEquals(48000, Resampler.aacRate(96000))
        assertEquals(44100, Resampler.aacRate(88200)); assertEquals(48000, Resampler.aacRate(192000))
    }
}
