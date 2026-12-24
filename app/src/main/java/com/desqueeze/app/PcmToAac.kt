package com.desqueeze.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.roundToInt

/**
 * A clip's PCM sound as AAC, for files that can't hold PCM (an MP4 written by Android's muxer).
 *
 * Works on demand: the export pulls packets as its video advances, so nothing is buffered or written to a temp file.
 * Time 0 is the start of the export and packets run from there without a gap: sound that starts late begins with
 * encoded silence, because older Android versions write a late track start wrongly. Packets are placed so that decoded
 * sound lines up with the picture to the sample (the encoder's own delay is taken out).
 */
class PcmToAac private constructor(private val ch: FileChannel, val track: PcmTrack, startUs: Long, endUs: Long) : Closeable {
    private val rate = Resampler.aacRate(track.sampleRate)
    private val from = usToFrame(startUs, rate)
    /** Output frames wanted: to the end of the export or of the sound, whichever comes first. */
    private val total: Long = run {
        val end = Math.floorDiv(track.endFrame * rate + track.sampleRate - 1, track.sampleRate.toLong())
        (if (endUs == Long.MAX_VALUE) end else minOf(end, usToFrame(endUs, rate))) - from
    }
    private val packets = (total + AU - 1) / AU
    private val resampler = if (rate == track.sampleRate) null
        else Resampler(track.sampleRate, rate, track.channels) { f, n, out -> track.read(ch, f, n, out) }

    private val enc: MediaCodec
    /** Channels in the output; fewer than the source's only when the encoder can't take them all. */
    val channels: Int
    val bitrate: Int
    /** Source channel for each of the encoder's inputs. */
    private val order: IntArray
    /** The track to add to the muxer (with its codec data). */
    val format: MediaFormat

    private var fed = 0L                 // frames given to the encoder, padding included
    private var made = 0L                // packets the encoder has returned
    private var pad = 0
    private var delay = DELAY
    private var pcm = FloatArray(0)
    private val info = MediaCodec.BufferInfo()

    private var data: ByteBuffer = ByteBuffer.allocateDirect(8192)
    /** Output time of the packet waiting to be written (µs), or -1 when the sound is over. */
    var timeUs = -1L; private set

    init {
        val (codec, setup) = startEncoder(rate, track.channels)
        enc = codec; channels = setup.first; bitrate = setup.second
        order = ORDER[channels] ?: IntArray(channels) { it }
        // The encoder's delay plus this silence is a whole number of packets, so those can simply be left out.
        pad = (AU - delay % AU) % AU
        var f: MediaFormat? = null
        try {
            val until = System.nanoTime() + STALL_NS
            while (f == null) {
                feed()
                if (enc.dequeueOutputBuffer(info, 10_000) == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) f = enc.outputFormat
                else if (System.nanoTime() > until) throw IllegalStateException("The AAC encoder didn't start")
            }
            if (f.containsKey(MediaFormat.KEY_ENCODER_DELAY)) f.getInteger(MediaFormat.KEY_ENCODER_DELAY).takeIf { it > 0 }?.let { delay = it }
            format = f
            next()
        } catch (e: Throwable) { runCatching { enc.release() }; throw e }
    }

    /** Writes every packet up to [untilUs] (output time) into [muxTrack] of [mux]. */
    fun writeTo(mux: MediaMuxer, muxTrack: Int, untilUs: Long) = write(untilUs) { b, t, n ->
        info.set(0, n, t, MediaCodec.BUFFER_FLAG_KEY_FRAME); mux.writeSampleData(muxTrack, b, info)
    }

    /** Hands every packet up to [untilUs] (output time) to [sink]: data, time (µs), size. */
    fun write(untilUs: Long, sink: (ByteBuffer, Long, Int) -> Unit) {
        while (timeUs in 0..untilUs) { sink(data, timeUs, data.remaining()); next() }
    }

    /** Encodes until the next packet that belongs in the output is in [data]. */
    private fun next() {
        timeUs = -1L
        var until = System.nanoTime() + STALL_NS
        while (true) {
            val frame = made * AU - pad - delay          // where the next packet's decoded sound starts
            if (frame >= packets * AU) return            // the sound is over
            feed()
            val i = enc.dequeueOutputBuffer(info, 10_000)
            if (i < 0) { if (System.nanoTime() > until) throw IllegalStateException("The AAC encoder stopped responding"); continue }
            until = System.nanoTime() + STALL_NS
            val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
            if (!config && info.size > 0) {
                made++
                if (frame >= 0) {
                    val b = enc.getOutputBuffer(i)!!
                    b.position(info.offset); b.limit(info.offset + info.size)
                    if (data.capacity() < info.size) data = ByteBuffer.allocateDirect(info.size * 2)
                    data.clear(); data.put(b); data.flip()
                    enc.releaseOutputBuffer(i, false)
                    timeUs = frame * 1_000_000 / rate
                    return
                }
            }
            enc.releaseOutputBuffer(i, false)
        }
    }

    /** Gives the encoder as much input as it takes now. After the end of the sound it gets silence, which pushes the last packets out. */
    private fun feed() {
        while (true) {
            val i = enc.dequeueInputBuffer(0); if (i < 0) return
            val b = enc.getInputBuffer(i)!!; b.clear()
            val out = b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val n = minOf(out.remaining() / channels, 4 * AU)
            if (pcm.size < n * track.channels) pcm = FloatArray(n * track.channels)
            val at = fed - pad                           // position in the output's sound
            val lead = (-at).coerceIn(0, n.toLong()).toInt()
            val have = (total - (at + lead)).coerceIn(0, (n - lead).toLong()).toInt()
            repeat(lead * channels) { out.put(0) }
            if (have > 0) {
                if (resampler != null) resampler.read(from + at + lead, have, pcm) else track.read(ch, from + at + lead, have, pcm)
                for (f in 0 until have) for (c in order)
                    out.put((pcm[f * track.channels + c] * 32768f).roundToInt().coerceIn(-32768, 32767).toShort())
            }
            repeat((n - lead - have) * channels) { out.put(0) }
            enc.queueInputBuffer(i, 0, n * channels * 2, fed * 1_000_000 / rate, 0)
            fed += n
        }
    }

    /** One sentence for the export's result. */
    val note: String get() = "Sound converted from ${track.label} to AAC (${bitrate / 1000} kbps)" +
        (if (rate != track.sampleRate) ", ${khz(track.sampleRate)} to ${khz(rate)}" else "") + "." +
        (if (channels < track.channels) " Only the first $channels of its ${track.channels} channels fit." else "")

    private fun khz(r: Int) = (if (r % 1000 == 0) "${r / 1000}" else "${r / 1000.0}") + " kHz"

    override fun close() { runCatching { enc.stop() }; runCatching { enc.release() }; runCatching { ch.close() } }

    companion object {
        /** Frames in one AAC packet. */
        private const val AU = 1024
        /**
         * How far decoded sound trails what Android's own AAC encoder was given, in frames: two packets, measured on
         * Android 10 to 16 (ExportTest). Phones have had this encoder since Android 10, so it's asked for by name.
         */
        private const val DELAY = 2048
        /**
         * The encoder expects the centre channel first, then left and right (MPEG's order), while files and players put
         * left and right first. Without this a camera's first microphone would come out of the centre.
         */
        private val ORDER = mapOf(3 to intArrayOf(2, 0, 1), 4 to intArrayOf(2, 0, 1, 3), 5 to intArrayOf(2, 0, 1, 3, 4), 6 to intArrayOf(2, 0, 1, 4, 5, 3))
        private const val SOFT = "c2.android.aac.encoder"
        private const val STALL_NS = 10_000_000_000L

        /** The clip's PCM track, or null when its sound isn't PCM (or can't be read). Blocking. */
        fun probe(ctx: Context, uri: Uri): PcmTrack? = channel(ctx, uri)?.use { PcmTrack.open(it) }

        /**
         * The PCM sound of [uri] between two source times, or null when there's none there. Throws when the sound is there
         * but can't be encoded. Blocking; the caller closes it.
         */
        fun open(ctx: Context, uri: Uri, startUs: Long, endUs: Long): PcmToAac? {
            val ch = channel(ctx, uri) ?: return null
            try {
                val t = PcmTrack.open(ch)
                if (t == null || !t.covers(startUs, endUs)) { ch.close(); return null }
                return PcmToAac(ch, t, startUs, endUs)
            } catch (e: Throwable) { runCatching { ch.close() }; throw e }
        }

        private fun PcmTrack.covers(startUs: Long, endUs: Long) =
            endFrame > usToFrame(startUs, sampleRate) && (endUs == Long.MAX_VALUE || firstFrame < usToFrame(endUs, sampleRate))

        private fun channel(ctx: Context, uri: Uri): FileChannel? = runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.let { ParcelFileDescriptor.AutoCloseInputStream(it).channel }
        }.getOrNull()

        /** Started encoder with the channels and bitrate it accepted. Asks for less, step by step, if it refuses. */
        private fun startEncoder(rate: Int, wanted: Int): Pair<MediaCodec, Pair<Int, Int>> {
            val mime = MediaFormat.MIMETYPE_AUDIO_AAC
            var last: Exception? = null
            for (soft in listOf(true, false)) for (ch in listOf(minOf(wanted, 6), minOf(wanted, 2)).distinct()) for (share in listOf(1, 2)) {
                val codec = try { if (soft) MediaCodec.createByCodecName(SOFT) else MediaCodec.createEncoderByType(mime) }
                    catch (e: Exception) { last = e; continue }
                try {
                    val caps = runCatching { codec.codecInfo.getCapabilitiesForType(mime).audioCapabilities }.getOrNull()
                    // 128 kbps a channel (mono, stereo), 96 beyond that; AAC itself allows at most 6 bits per sample.
                    var bps = (if (ch <= 2) 128_000 else 96_000) * ch / share
                    bps = minOf(bps, 6 * rate * ch)
                    caps?.bitrateRange?.let { bps = bps.coerceIn(it.lower, it.upper) }
                    codec.configure(MediaFormat.createAudioFormat(mime, rate, ch).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, bps)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * AU * 2 * ch)
                    }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    codec.start()
                    return codec to (ch to bps)
                } catch (e: Exception) { last = e; runCatching { codec.release() } }
            }
            throw IllegalStateException("No AAC encoder accepted $wanted channels at $rate Hz", last)
        }
    }
}
