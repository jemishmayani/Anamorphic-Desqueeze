package com.desqueeze.app

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The uncompressed (PCM) audio track of an MP4 / MOV, read straight from the file.
 *
 * Cameras store PCM in many ways (sowt, twos, in24, in32, fl32, fl64, lpcm, ipcm, fpcm, raw). Android's own extractor
 * lists only some of them and hides the rest, so a clip can look silent to it. This reader knows them all, and places
 * the samples on the clip's timeline: [read] is asked for a position in *presentation* time (edit lists applied), and
 * anything the track doesn't cover (sound that starts late, gaps) comes back as silence.
 *
 * Plain JVM code, no Android classes: tested with real files in PcmTrackTest.
 */
class PcmTrack internal constructor(
    val sampleRate: Int, val channels: Int,
    /** Valid bits per sample (16, 24, 32…), and whether they're floating point. */
    val bits: Int, val float: Boolean,
    private val bytes: Int, private val bigEndian: Boolean, private val unsigned8: Boolean, private val alignedHigh: Boolean,
    private val chunks: Chunks, private val edits: List<Edit>,
) {
    /** Runs of stored frames: [start] (in frames of the track's own timeline), [offset] in the file and [frames] each. */
    internal class Chunks(val start: LongArray, val offset: LongArray, val frames: IntArray) {
        /** Index of the last chunk starting at or before [frame], or -1. */
        fun at(frame: Long): Int { val i = start.binarySearch(frame); return if (i >= 0) i else -i - 2 }
        val end: Long get() = if (start.isEmpty()) 0 else start.last() + frames.last()
    }

    /** [length] frames of the track's timeline from [media], shown from [present]. */
    internal data class Edit(val present: Long, val media: Long, val length: Long)

    private val frameBytes = bytes * channels

    /** First and one-past-last frame (presentation time) that carry sound. */
    val firstFrame: Long = edits.firstOrNull()?.present ?: 0L
    val endFrame: Long = edits.lastOrNull()?.let { it.present + it.length } ?: 0L

    /** E.g. "24-bit PCM", "32-bit float PCM". */
    val label: String get() = "$bits-bit " + (if (float) "float " else "") + "PCM"

    private var buf: ByteBuffer = ByteBuffer.allocate(0)

    /** Fills [out] (interleaved, -1..1) with [count] frames from presentation frame [from]; silence where there is no sound. */
    fun read(ch: FileChannel, from: Long, count: Int, out: FloatArray) {
        java.util.Arrays.fill(out, 0, count * channels, 0f)
        val to = from + count
        for (e in edits) {
            var p = maxOf(from, e.present); val pEnd = minOf(to, e.present + e.length)
            while (p < pEnd) {
                val m = e.media + (p - e.present)
                val c = chunks.at(m)
                val inChunk = if (c >= 0) m - chunks.start[c] else Long.MAX_VALUE
                if (c >= 0 && inChunk < chunks.frames[c]) {
                    val n = minOf(pEnd - p, chunks.frames[c] - inChunk).toInt()
                    decode(ch, chunks.offset[c] + inChunk * frameBytes, n, out, ((p - from) * channels).toInt())
                    p += n
                } else {   // a hole between chunks, or past the last one
                    val next = if (c + 1 < chunks.start.size) chunks.start[c + 1] else Long.MAX_VALUE
                    if (next == Long.MAX_VALUE) break
                    p += (next - m).coerceAtLeast(1)
                }
            }
        }
    }

    private fun decode(ch: FileChannel, offset: Long, frames: Int, out: FloatArray, at: Int) {
        val need = frames * frameBytes
        if (buf.capacity() < need) buf = ByteBuffer.allocate(need)
        val b = buf; b.clear(); b.limit(need)
        var pos = offset
        while (b.hasRemaining()) { val n = ch.read(b, pos); if (n <= 0) break; pos += n }
        b.flip()   // a cut-off file: what's missing stays silent
        b.order(if (bigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)
        val n = b.limit() / bytes
        var o = at
        when {
            float && bytes == 4 -> for (i in 0 until n) out[o++] = clean(b.getFloat(i * 4))
            float -> for (i in 0 until n) out[o++] = clean(b.getDouble(i * 8).toFloat())
            bytes == 1 && unsigned8 -> for (i in 0 until n) out[o++] = ((b.get(i).toInt() and 0xFF) - 128) / 128f
            bytes == 1 -> for (i in 0 until n) out[o++] = b.get(i) / 128f
            bytes == 2 -> for (i in 0 until n) out[o++] = b.getShort(i * 2) / 32768f
            bytes == 3 -> for (i in 0 until n) {
                val p = i * 3
                val v = if (bigEndian) (b.get(p).toInt() shl 16) or ((b.get(p + 1).toInt() and 0xFF) shl 8) or (b.get(p + 2).toInt() and 0xFF)
                        else (b.get(p + 2).toInt() shl 16) or ((b.get(p + 1).toInt() and 0xFF) shl 8) or (b.get(p).toInt() and 0xFF)
                out[o++] = v / 8388608f
            }
            else -> {   // 32-bit container; fewer valid bits sit at the bottom unless the file says they're aligned high
                val shift = if (bits < 32 && !alignedHigh) 32 - bits else 0
                for (i in 0 until n) out[o++] = (b.getInt(i * 4) shl shift) / 2147483648f
            }
        }
    }

    private fun clean(f: Float) = if (f.isNaN() || f.isInfinite()) 0f else f

    companion object {
        private const val MAX_MOOV = 64L * 1024 * 1024
        private const val MAX_CHUNKS = 8_000_000

        /** The file's first audio track when it is PCM this class can read; null otherwise. Never throws for a malformed file. */
        fun open(ch: FileChannel): PcmTrack? = try { parse(ch) } catch (_: OutOfMemoryError) { null }
            catch (_: RuntimeException) { null } catch (_: java.io.IOException) { null }

        private class Box(val type: String, val start: Int, val end: Int)   // payload range

        private fun boxes(d: ByteBuffer, start: Int, end: Int): List<Box> {
            val out = mutableListOf<Box>(); var p = start
            while (p + 8 <= end) {
                var len = d.getInt(p).toLong() and 0xFFFFFFFFL; var head = 8
                if (len == 1L) { if (p + 16 > end) break; len = d.getLong(p + 8); head = 16 } else if (len == 0L) len = (end - p).toLong()
                if (len < head || p + len > end) break
                out += Box(fourcc(d, p + 4), p + head, (p + len).toInt()); p += len.toInt()
            }
            return out
        }
        private fun fourcc(d: ByteBuffer, p: Int) = String(ByteArray(4) { d.get(p + it) }, Charsets.ISO_8859_1)
        private fun u32(d: ByteBuffer, p: Int) = d.getInt(p).toLong() and 0xFFFFFFFFL
        private fun u16(d: ByteBuffer, p: Int) = d.getShort(p).toInt() and 0xFFFF
        private fun List<Box>.first(type: String) = firstOrNull { it.type == type }

        private fun parse(ch: FileChannel): PcmTrack? {
            val (at, len) = findMoov(ch) ?: return null
            if (len > MAX_MOOV) return null
            val d = ByteBuffer.allocate(len.toInt()); var pos = at
            while (d.hasRemaining()) { val n = ch.read(d, pos); if (n <= 0) return null; pos += n }
            d.flip()
            val moov = boxes(d, 0, d.limit()).first("moov") ?: return null
            val top = boxes(d, moov.start, moov.end)
            val movieScale = top.first("mvhd")?.let { u32(d, it.start + if (d.get(it.start).toInt() == 1) 20 else 12) } ?: 1000L
            for (trak in top) {
                if (trak.type != "trak") continue
                val t = boxes(d, trak.start, trak.end)
                val mdia = boxes(d, (t.first("mdia") ?: continue).start, t.first("mdia")!!.end)
                val hdlr = mdia.first("hdlr") ?: continue
                if (fourcc(d, hdlr.start + 8) != "soun") continue
                return track(d, t, mdia, movieScale)   // only the first audio track counts, like the rest of the app
            }
            return null
        }

        private fun findMoov(ch: FileChannel): Pair<Long, Long>? {
            val size = ch.size(); var pos = 0L; val h = ByteBuffer.allocate(16)
            while (pos + 8 <= size) {
                h.clear(); ch.read(h, pos); h.flip()
                if (h.remaining() < 8) return null
                var len = h.getInt(0).toLong() and 0xFFFFFFFFL
                if (len == 1L) { if (h.remaining() < 16) return null; len = h.getLong(8) } else if (len == 0L) len = size - pos
                if (len < 8 || pos + len > size) return null
                if (fourcc(h, 4) == "moov") return pos to len
                pos += len
            }
            return null
        }

        private class Coding(val bits: Int, val bytes: Int, val float: Boolean, val big: Boolean,
                             val unsigned8: Boolean = false, val alignedHigh: Boolean = false)

        private fun track(d: ByteBuffer, trak: List<Box>, mdia: List<Box>, movieScale: Long): PcmTrack? {
            val mdhd = mdia.first("mdhd") ?: return null
            val scale = u32(d, mdhd.start + if (d.get(mdhd.start).toInt() == 1) 20 else 12)
            if (scale <= 0) return null
            val minf = boxes(d, (mdia.first("minf") ?: return null).start, mdia.first("minf")!!.end)
            val stbl = boxes(d, (minf.first("stbl") ?: return null).start, minf.first("stbl")!!.end)

            // ---- sample description
            val stsd = stbl.first("stsd") ?: return null
            if (u32(d, stsd.start + 4) != 1L) return null   // several descriptions in one track: not something cameras write
            val entry = boxes(d, stsd.start + 8, stsd.end).firstOrNull() ?: return null
            val e = entry.start
            val version = if (d.get(stsd.start).toInt() == 0) u16(d, e + 8) else 0   // stsd version 1 (ISO) reuses the field
            var channels = u16(d, e + 16); var size = u16(d, e + 18)
            var rate = (u32(d, e + 24) ushr 16).toDouble()
            var flags = 0; var packet = 0; var ext = e + 28
            if (version == 1) ext = e + 44
            else if (version == 2) {
                rate = d.getDouble(e + 32); channels = d.getInt(e + 40); size = d.getInt(e + 48)
                flags = d.getInt(e + 52); packet = d.getInt(e + 56); ext = e + 64
            }
            // 16.16 fixed point can't hold rates above 65535 Hz: files write 0 or a truncated value, the timescale has the real one.
            if (scale in 8000L..768_000L && (rate == 0.0 || (scale > 65535 && (scale and 0xFFFF).toDouble() == rate))) rate = scale.toDouble()
            val hz = rate.roundToInt()
            if (channels !in 1..64 || hz !in 4000..768_000) return null
            val exts = if (ext < entry.end) boxes(d, ext, entry.end) else emptyList()
            val stsz = stbl.first("stsz") ?: return null
            val fixed = u32(d, stsz.start + 4); val count = u32(d, stsz.start + 8)
            var c = coding(entry.type, d, version, size, flags, packet, channels, exts) ?: return null
            // Some ffmpeg versions label 24-bit ipcm as 32-bit; the size of a sample shows what's really there.
            if (entry.type == "ipcm" && c.bits == 32 && fixed == 3L * channels) c = Coding(24, 3, false, c.big)
            val frameBytes = c.bytes * channels

            // ---- sample tables -> runs of frames
            val stsc = stbl.first("stsc") ?: return null; val stts = stbl.first("stts") ?: return null
            val co = stbl.first("stco") ?: stbl.first("co64") ?: return null
            val wide = co.type == "co64"
            val nChunks = u32(d, co.start + 4); val nRuns = u32(d, stsc.start + 4).toInt()
            if (count == 0L || nChunks == 0L || nRuns == 0) return null   // fragmented files keep their tables elsewhere
            if (nChunks > MAX_CHUNKS || co.start + 8 + nChunks * (if (wide) 8 else 4) > co.end) return null
            // A "sample" is normally one frame (and its size field may just say 1); some writers pack several frames in one.
            val table = fixed == 0L
            val perSample = if (!table && fixed > frameBytes && fixed % frameBytes == 0L) fixed / frameBytes else 1L
            if (!table && fixed > frameBytes && fixed % frameBytes != 0L) return null
            if (table && stsz.start + 12 + count * 4 > stsz.end) return null

            val starts = LongArray(nChunks.toInt()); val offsets = LongArray(nChunks.toInt()); val frames = IntArray(nChunks.toInt())
            var used = 0
            var run = 0; var sample = 0L; var expected = 0L
            // Walks stts alongside, for the start time of each chunk.
            var ttsAt = stts.start + 8; val ttsEnd = minOf(stts.end.toLong(), ttsAt + u32(d, stts.start + 4) * 8).toInt()
            var ttsLeft = 0L; var ttsDelta = 0L; var ticks = 0L
            fun advance(n: Long): Long {
                val t = ticks; var left = n
                while (left > 0) {
                    if (ttsLeft == 0L) {
                        if (ttsAt + 8 > ttsEnd) { ticks += left * ttsDelta; break }
                        ttsLeft = u32(d, ttsAt); ttsDelta = u32(d, ttsAt + 4); ttsAt += 8; continue
                    }
                    val k = minOf(left, ttsLeft); ticks += k * ttsDelta; ttsLeft -= k; left -= k
                }
                return t
            }
            for (i in 0 until nChunks.toInt()) {
                while (run + 1 < nRuns && u32(d, stsc.start + 8 + (run + 1) * 12) <= i + 1L) run++
                val per = minOf(u32(d, stsc.start + 8 + run * 12 + 4), count - sample)
                if (per <= 0) break
                val chunkFrames = if (table) {
                    var sum = 0L
                    for (s in 0 until per) sum += u32(d, stsz.start + 12 + ((sample + s) * 4).toInt())
                    sum / frameBytes
                } else per * perSample
                if (chunkFrames > Int.MAX_VALUE / frameBytes) return null
                val stated = advance(per).toDouble() * hz / scale
                // Rounding in the time table isn't a gap: only a real jump (over 40 ms) moves the sound.
                val begin = if (abs(stated - expected) > hz / 25.0) stated.roundToLong().coerceAtLeast(expected) else expected
                starts[used] = begin
                offsets[used] = if (wide) d.getLong(co.start + 8 + i * 8) else u32(d, co.start + 8 + i * 4)
                frames[used] = chunkFrames.toInt(); used++
                expected = begin + chunkFrames; sample += per
            }
            if (used == 0) return null
            val chunks = Chunks(starts.copyOf(used), offsets.copyOf(used), frames.copyOf(used))

            // ---- edit list: where the track's own timeline sits on the clip's
            val edits = mutableListOf<Edit>()
            val elst = trak.first("edts")?.let { boxes(d, it.start, it.end).first("elst") }
            if (elst == null) edits += Edit(0, 0, chunks.end)
            else {
                val v1 = d.get(elst.start).toInt() == 1
                val n = u32(d, elst.start + 4).toInt(); val step = if (v1) 20 else 12
                if (n > 10_000 || elst.start + 8 + n.toLong() * step > elst.end) return null
                var present = 0.0
                for (k in 0 until n) {
                    val p = elst.start + 8 + k * step
                    val dur = if (v1) d.getLong(p) else u32(d, p)
                    val media = if (v1) d.getLong(p + 8) else d.getInt(p + 4).toLong()
                    val frameLen = dur.toDouble() * hz / movieScale
                    if (media >= 0) {
                        val m = (media.toDouble() * hz / scale).roundToLong()
                        // The movie clock is coarse (often 1/1000 s) and a length of 0 means "to the end", so the last edit runs out the track.
                        val left = chunks.end - m
                        val len = if (dur == 0L || (k == n - 1 && left - frameLen < hz / movieScale.toDouble() + 1)) left else minOf(left, frameLen.roundToLong())
                        if (len > 0) edits += Edit(present.roundToLong(), m, len)
                    }
                    present += frameLen
                }
                if (n == 0) edits += Edit(0, 0, chunks.end)
            }
            return PcmTrack(hz, channels, c.bits, c.float, c.bytes, c.big, c.unsigned8, c.alignedHigh, chunks, edits)
        }

        /** How the samples are stored, from the sample entry's type and its version-specific fields. */
        private fun coding(type: String, d: ByteBuffer, version: Int, size: Int, flags: Int, packet: Int, channels: Int, exts: List<Box>): Coding? {
            // QuickTime's "enda" (inside "wave", or on its own) switches the big-endian types to little-endian.
            val little = (exts.first("enda") ?: exts.first("wave")?.let { boxes(d, it.start, it.end).first("enda") })
                ?.let { u16(d, it.start) != 0 } ?: false
            fun whole(bits: Int) = bits in setOf(8, 16, 24, 32)
            return when (type) {
                "sowt" -> size.takeIf(::whole)?.let { Coding(it, it / 8, false, big = false) }
                "twos" -> size.takeIf(::whole)?.let { Coding(it, it / 8, false, big = true) }
                "raw " -> if (size == 8) Coding(8, 1, false, big = true, unsigned8 = true) else if (size == 16) Coding(16, 2, false, big = true) else null
                "in24" -> Coding(24, 3, false, big = !little)
                "in32" -> Coding(32, 4, false, big = !little)
                "fl32" -> Coding(32, 4, true, big = !little)
                "fl64" -> Coding(64, 8, true, big = !little)
                "lpcm" -> if (version != 2) size.takeIf(::whole)?.let { Coding(it, it / 8, false, big = little.not() && version == 1) } else {
                    val float = flags and 1 != 0; val big = flags and 2 != 0; val signed = flags and 4 != 0
                    val packed = flags and 8 != 0; val high = flags and 16 != 0; val planar = flags and 32 != 0
                    val bytes = if (packed || packet <= 0) size / 8 else packet / channels
                    when {
                        planar || size % 8 != 0 -> null
                        float -> if (bytes == size / 8 && (size == 32 || size == 64)) Coding(size, bytes, true, big) else null
                        !signed && bytes != 1 -> null
                        bytes == size / 8 && whole(size) -> Coding(size, bytes, false, big, unsigned8 = !signed)
                        bytes == 4 && size < 32 -> Coding(size, 4, false, big, alignedHigh = high)
                        else -> null
                    }
                }
                "ipcm", "fpcm" -> exts.first("pcmC")?.let { b ->
                    val big = d.get(b.start + 4).toInt() and 1 == 0; val bits = d.get(b.start + 5).toInt() and 0xFF
                    when {
                        type == "ipcm" && whole(bits) -> Coding(bits, bits / 8, false, big)
                        type == "fpcm" && (bits == 32 || bits == 64) -> Coding(bits, bits / 8, true, big)
                        else -> null
                    }
                }
                else -> null
            }
        }
    }
}

/**
 * Changes the sample rate of interleaved audio by the exact ratio (e.g. 96 -> 48 kHz) with a windowed-sinc filter, for
 * recordings above the 48 kHz that phones' AAC encoders accept. Pulls its input by absolute position, so the output
 * stays locked to the clip's clock however long it runs.
 */
class Resampler(private val inRate: Int, private val outRate: Int, private val channels: Int,
                private val source: (from: Long, count: Int, out: FloatArray) -> Unit) {
    private val up: Int; private val down: Int
    private val half: Int                       // filter half-length, in input frames
    private val phases: Array<FloatArray>       // one filter per output phase
    private var inBuf = FloatArray(0)

    init {
        var a = inRate; var b = outRate; while (b != 0) { val t = a % b; a = b; b = t }
        up = outRate / a; down = inRate / a
        val cutoff = 0.95 * minOf(1.0, outRate.toDouble() / inRate)   // of the input's Nyquist frequency
        half = ceil(48 / cutoff).toInt()
        phases = Array(up) { ph ->
            val frac = ph.toDouble() / up
            val taps = DoubleArray(2 * half) { k ->
                val x = (k - half + 1) - frac
                val s = if (abs(x) < 1e-9) cutoff else sin(PI * cutoff * x) / (PI * x)
                s * kaiser(x / half)
            }
            val sum = taps.sum()                // unity gain for every phase
            FloatArray(2 * half) { (taps[it] / sum).toFloat() }
        }
    }

    /** [count] output frames from output position [from]. */
    fun read(from: Long, count: Int, out: FloatArray) {
        val first = Math.floorDiv(from * down, up.toLong()) - half + 1
        val last = Math.floorDiv((from + count - 1) * down, up.toLong()) + half
        val n = (last - first + 1).toInt()
        if (inBuf.size < n * channels) inBuf = FloatArray(n * channels)
        source(first, n, inBuf)
        for (i in 0 until count) {
            val pos = (from + i) * down
            val base = ((Math.floorDiv(pos, up.toLong()) - half + 1) - first).toInt()
            val taps = phases[Math.floorMod(pos, up.toLong()).toInt()]
            for (c in 0 until channels) {
                var acc = 0f; var p = base * channels + c
                for (t in taps) { acc += t * inBuf[p]; p += channels }
                out[i * channels + c] = acc
            }
        }
    }

    private fun kaiser(x: Double): Double = if (abs(x) >= 1) 0.0 else bessel(9.0 * sqrt(1 - x * x)) / bessel(9.0)
    private fun bessel(x: Double): Double { var s = 1.0; var t = 1.0; for (k in 1..30) { t *= (x / (2 * k)) * (x / (2 * k)); s += t }; return s }

    companion object {
        private val AAC = intArrayOf(8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000)
        /** The rate to encode at: the source's own when AAC encoders take it, else 44.1 or 48 kHz. */
        fun aacRate(rate: Int): Int = if (rate in AAC) rate else if (rate % 11025 == 0) 44100 else 48000
    }
}

/** Presentation time (µs) -> nearest frame at [rate]. */
internal fun usToFrame(us: Long, rate: Int): Long = floor(us * rate / 1e6 + 0.5).toLong()
