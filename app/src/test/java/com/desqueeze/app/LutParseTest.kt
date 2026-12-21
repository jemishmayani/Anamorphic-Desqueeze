package com.desqueeze.app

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

    @Test fun defaultDomainIsZeroToOne() {
        val l = LutManager.parse(cube())
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), l.domainMin, 0f)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f), l.domainMax, 0f)
    }

    @Test fun inputRangeSetsEveryChannel() {
        val l = LutManager.parse(cube("LUT_3D_INPUT_RANGE 0.0 4.0"))
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), l.domainMin, 0f)
        assertArrayEquals(floatArrayOf(4f, 4f, 4f), l.domainMax, 0f)
    }

    @Test fun perChannelDomainIsKept() {
        val l = LutManager.parse(cube("DOMAIN_MIN 0 0.1 0.2", "DOMAIN_MAX 1 2 3"))
        assertArrayEquals(floatArrayOf(0f, 0.1f, 0.2f), l.domainMin, 1e-6f)
        assertArrayEquals(floatArrayOf(1f, 2f, 3f), l.domainMax, 1e-6f)
        assertEquals(2, l.size)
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
