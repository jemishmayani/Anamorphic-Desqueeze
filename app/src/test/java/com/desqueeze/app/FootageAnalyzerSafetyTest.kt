package com.desqueeze.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** Malformed headers must never hang or crash clip import. */
class FootageAnalyzerSafetyTest {
    private fun box(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8 + payload.size).putInt(8 + payload.size).put(type.toByteArray(Charsets.ISO_8859_1)).put(payload).array()
    private fun cat(vararg parts: ByteArray) = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()

    private fun <T> withFile(bytes: ByteArray, f: (java.nio.channels.FileChannel) -> T): T {
        val tmp = File.createTempFile("footage", ".mov")
        try { tmp.writeBytes(bytes); return RandomAccessFile(tmp, "r").channel.use(f) } finally { tmp.delete() }
    }

    /** A QuickTime 'keys' box claiming 4 billion entries, the first with size 0, used to spin for minutes. */
    @Test(timeout = 5000) fun hugeKeysCountWithZeroSizedEntryReturnsQuickly() {
        val hdlr = box("hdlr", ByteArray(8) + "mdta".toByteArray(Charsets.ISO_8859_1) + ByteArray(12))
        val keys = box("keys", ByteBuffer.allocate(16).putInt(0).putInt(-1).putInt(0).putInt(0).array())
        val moov = box("moov", box("meta", cat(hdlr, keys)))
        val f = withFile(cat(box("ftyp", "qt  ".toByteArray()), moov)) { FootageAnalyzer.analyze(it) }
        assertEquals(null, f.codec)
    }

    @Test fun trackHandlersListsEveryTrack() {
        fun trak(handler: String) = box("trak", box("mdia", box("hdlr", ByteArray(8) + handler.toByteArray(Charsets.ISO_8859_1) + ByteArray(12))))
        val moov = box("moov", cat(trak("vide"), trak("soun"), trak("tmcd"), trak("meta")))
        assertEquals(listOf("vide", "soun", "tmcd", "meta"), withFile(moov) { FootageAnalyzer.trackHandlers(it) })
    }

    @Test fun truncatedFileGivesEmptyResults() {
        val bytes = box("moov", ByteArray(64)).copyOf(40)   // header says 72 bytes, file has 40
        assertEquals(emptyList<String>(), withFile(bytes) { FootageAnalyzer.trackHandlers(it) })
        assertEquals(null, withFile(bytes) { FootageAnalyzer.analyze(it) }.codec)
    }
}
