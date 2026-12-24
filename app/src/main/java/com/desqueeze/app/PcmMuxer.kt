package com.desqueeze.app

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Muxer
import androidx.media3.muxer.MuxerException
import java.nio.ByteBuffer

/**
 * Adds a clip's PCM sound, as AAC, to a Media3 export that only handles the picture. Media3 doesn't recognise every
 * kind of PCM that cameras record (24-bit MOV files, for one), and would leave those clips silent.
 */
@OptIn(UnstableApi::class)
class PcmMuxer private constructor(private val to: Muxer, private val sound: PcmToAac) : Muxer {
    /** Converting the sound failed (as opposed to writing the file); it travels as the cause of a [MuxerException]. */
    class SoundFailed(cause: Exception) : Exception("Converting the sound failed: ${cause.message}", cause)

    private var videoTrack = -1; private var soundTrack = -1

    override fun addTrack(format: Format): Int {
        videoTrack = to.addTrack(format)
        soundTrack = to.addTrack(MediaFormatUtil.createFormatFromMediaFormat(sound.format))
        return videoTrack
    }

    override fun writeSampleData(trackId: Int, byteBuffer: ByteBuffer, bufferInfo: BufferInfo) {
        to.writeSampleData(trackId, byteBuffer, bufferInfo)
        writeSound(bufferInfo.presentationTimeUs)
    }

    private fun writeSound(untilUs: Long) = try {
        sound.write(untilUs) { data, t, size -> to.writeSampleData(soundTrack, data, BufferInfo(t, size, C.BUFFER_FLAG_KEY_FRAME)) }
    } catch (e: MuxerException) { throw e } catch (e: Exception) { throw SoundFailed(e).let { MuxerException(it.message!!, it) } }

    override fun addMetadataEntry(metadataEntry: Metadata.Entry) = to.addMetadataEntry(metadataEntry)

    override fun close() {
        try { if (soundTrack >= 0) writeSound(Long.MAX_VALUE) } finally { try { to.close() } finally { sound.close() } }
    }

    /** [onNote] gets the sentence for the result once the sound's encoder has started. */
    class Factory(private val ctx: Context, private val uri: Uri, private val startUs: Long, private val endUs: Long,
                  private val base: Muxer.Factory, private val onNote: (String) -> Unit) : Muxer.Factory {
        override fun create(path: String): Muxer {
            val sound = try { PcmToAac.open(ctx, uri, startUs, endUs) }
                catch (e: Exception) { throw SoundFailed(e).let { MuxerException(it.message!!, it) } }
                ?: return base.create(path)          // no sound in this part of the clip
            onNote(sound.note)
            return try { PcmMuxer(base.create(path), sound) } catch (e: Throwable) { sound.close(); throw e }
        }
        override fun getSupportedSampleMimeTypes(trackType: Int) = base.getSupportedSampleMimeTypes(trackType)
        override fun supportsWritingNegativeTimestampsInEditList() = base.supportsWritingNegativeTimestampsInEditList()
    }
}
