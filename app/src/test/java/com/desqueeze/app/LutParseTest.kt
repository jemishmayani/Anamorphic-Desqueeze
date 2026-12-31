package com.desqueeze.app

import kotlin.math.roundToInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** .cube header keywords and value checks: input ranges, empty or inverted domains, NaN / infinity. */
class LutParseTest {
    /** A 2×2×2 identity .cube with extra [header] lines; [row0] replaces the first data row. */
    private fun cube(vararg header: String, row0: String? = null): String {
        val rows = (0 until 8).map { i -> "${(i and 1).toFloat()} ${(i shr 1 and 1).toFloat()} ${(i shr 2 and 1).toFloat()}" }.toMutableList()
        if (row0 != null) rows[0] = row0
        return (listOf("TITLE \"t\"", "LUT_3D_SIZE 2") + header + rows).joinToString("\n")
    }

    private fun rejects(text: String, messagePart: String) {
        try { LutManager.parse(text); fail("should reject:\n$text") }
        catch (e: IllegalArgumentException) { assertTrue("message: ${e.message}", e.message.orEmpty().contains(messagePart, ignoreCase = true)) }
    }

    /** What the LUT makes of one colour, 0..1. */
    private fun look(l: LutManager.CubeLut, r: Float, g: Float, b: Float): FloatArray {
        val n = l.size
        fun i(v: Float) = (v * (n - 1)).roundToInt()
        val at = (i(r) + i(g) * n + i(b) * n * n) * 3
        return l.data.copyOfRange(at, at + 3)
    }

    @Test fun withoutARangeTheTableIsUsedAsItIs() {
        val l = LutManager.parse(cube())
        assertEquals(2, l.size)
        assertArrayEquals(floatArrayOf(1f, 0f, 1f), look(l, 1f, 0f, 1f), 0f)
    }

    /** Entries laid over inputs 0..4: input 1 is a quarter of the way in, so an identity table gives 0.25 there, not 1. */
    @Test fun theRangeMovesInputsNotOutputs() {
        val l = LutManager.parse(cube("LUT_3D_INPUT_RANGE 0.0 4.0"))
        assertArrayEquals(floatArrayOf(0.25f, 0.125f, 0f), look(l, 1f, 0.5f, 0f), 1e-5f)
    }

    @Test fun eachChannelHasItsOwnRange() {
        val l = LutManager.parse(cube("DOMAIN_MIN 0 0.5 0", "DOMAIN_MAX 1 1.5 2"))
        assertArrayEquals(floatArrayOf(0.5f, 0f, 0.25f), look(l, 0.5f, 0.5f, 0.5f), 1e-5f)
        assertArrayEquals(floatArrayOf(1f, 0.5f, 0.5f), look(l, 1f, 1f, 1f), 1e-5f)
        // Below the range: the table's edge.
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), look(l, 0f, 0f, 0f), 1e-5f)
    }

    /** A file written in 10-bit code values means the same picture as one written 0..1. */
    @Test fun codeValueFilesAreScaled() {
        val rows = (0 until 8).joinToString("\n") { i -> "${(i and 1) * 1023} ${(i shr 1 and 1) * 1023} ${(i shr 2 and 1) * 1023}" }
        val l = LutManager.parse("LUT_3D_SIZE 2\nDOMAIN_MIN 0 0 0\nDOMAIN_MAX 1023 1023 1023\n$rows")
        assertArrayEquals(floatArrayOf(1f, 0f, 1f), look(l, 1f, 0f, 1f), 1e-5f)
    }

    @Test fun aByteOrderMarkIsSkipped() {
        assertEquals(2, LutManager.parse("\uFEFFLUT_3D_SIZE 2\n" + cube().substringAfter("LUT_3D_SIZE 2\n")).size)
    }

    @Test fun emptyOrInvertedDomainIsRejected() {
        rejects(cube("DOMAIN_MIN 0 0 0", "DOMAIN_MAX 1 0 1"), "range")
        rejects(cube("DOMAIN_MIN 0 0 1", "DOMAIN_MAX 1 1 0.5"), "range")
        rejects(cube("LUT_3D_INPUT_RANGE 1 1"), "range")
    }

    @Test fun nanAndInfinityAreRejected() {
        rejects(cube(row0 = "NaN 0 0"), "finite")
        rejects(cube(row0 = "0 -Infinity 0"), "finite")
        rejects(cube(row0 = "0 0 1e999"), "finite")
        rejects(cube("DOMAIN_MAX 1 NaN 1"), "finite")
        rejects(cube("LUT_3D_INPUT_RANGE 0 Infinity"), "finite")
    }
}
