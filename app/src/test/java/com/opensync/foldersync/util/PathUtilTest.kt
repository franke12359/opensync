package com.opensync.foldersync.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

class PathUtilTest {

    @Test
    fun portableNamesReplaceIncompatibleCharactersAndAppendSourceHash() {
        val sourceName = "a*b?c\"d<e>f|g:h.txt"

        val portable = PathUtil.portableFileName(sourceName)

        assertEquals("a_b_c'd(e)f_g-h~${sourceHash(sourceName)}.txt", portable)
    }

    @Test
    fun portableNamesReplaceWhitespaceRemoveControlsAndNeutralizeReservedNames() {
        val whitespaceAndControls = "a\tb\nc\u0085d\u0001e\u007f.txt"
        assertEquals(
            "a_b_c_de~${sourceHash(whitespaceAndControls)}.txt",
            PathUtil.portableFileName(whitespaceAndControls)
        )

        listOf("CON", "aux.txt", "PRN1.dat", "COM9").forEach { reservedName ->
            val portable = PathUtil.portableFileName(reservedName)
            assertTrue("Reserved device name should be changed: $reservedName", portable.startsWith("_"))
            assertTrue("Changed reserved name should include a source hash", portable.contains("~${sourceHash(reservedName)}"))
        }
        val trailingDot = "report."
        assertEquals("report_~${sourceHash(trailingDot)}", PathUtil.portableFileName(trailingDot))
    }

    @Test
    fun unchangedShortNamesDoNotGainAHashAndTransformedCollisionsStayDistinct() {
        assertEquals("ordinary.txt", PathUtil.portableFileName("ordinary.txt"))

        val asteriskName = PathUtil.portableFileName("a*b.txt")
        val questionName = PathUtil.portableFileName("a?b.txt")
        assertTrue(asteriskName != questionName)
        assertTrue(asteriskName.startsWith("a_b~"))
        assertTrue(questionName.startsWith("a_b~"))
    }

    @Test
    fun shorteningStartsAfter217SourceCharactersAndReservesSpaceForHashAndVersioning() {
        val atLimit = "a".repeat(213) + ".txt"
        val overLimit = "a".repeat(214) + ".txt"
        assertEquals(atLimit, PathUtil.portableFileName(atLimit))
        assertTrue(PathUtil.portableFileName(overLimit).contains("~${sourceHash(overLimit)}"))

        val longName = "a".repeat(221) + ".txt"

        val shortened = PathUtil.portableFileName(longName)

        assertTrue(shortened.startsWith("a".repeat(213) + "~${sourceHash(longName)}"))
        assertTrue(shortened.endsWith(".txt"))
        assertTrue(shortened.codePointCount(0, shortened.length) <= 231)
        assertTrue(shortened.toByteArray(StandardCharsets.UTF_8).size <= 231)
        assertEquals(shortened, PathUtil.portableFileName(longName))

        val versioned = PathUtil.versionedFileName(shortened, "2026-12-26_11.14.00")
        assertTrue("a timestamp should fit beside the hash", versioned.toByteArray(StandardCharsets.UTF_8).size <= 255)
        assertEquals("${shortened.removeSuffix(".txt")}(2026-12-26_11.14.00).txt", versioned)
    }

    @Test
    fun shorteningPreservesUnicodeCodePointsAndDistinguishesSimilarLongNames() {
        val first = "😀".repeat(100) + "first.txt"
        val second = "😀".repeat(100) + "other.txt"

        val shortenedFirst = PathUtil.portableFileName(first)
        val shortenedSecond = PathUtil.portableFileName(second)

        assertTrue(shortenedFirst.toByteArray(StandardCharsets.UTF_8).size <= 231)
        assertFalse((0 until shortenedFirst.length).any { index ->
            Character.isHighSurrogate(shortenedFirst[index]) &&
                (index + 1 == shortenedFirst.length || !Character.isLowSurrogate(shortenedFirst[index + 1]))
        })
        assertTrue("Distinct inputs should not collapse to the same shortened name", shortenedFirst != shortenedSecond)
    }

    private fun sourceHash(name: String): String = MessageDigest.getInstance("SHA-256")
        .digest(name.toByteArray(StandardCharsets.UTF_8))
        .take(2)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}