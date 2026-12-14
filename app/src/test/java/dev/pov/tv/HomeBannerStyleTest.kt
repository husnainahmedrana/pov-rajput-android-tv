package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeBannerStyleTest {

    @Test fun `a cut synopsis ends after its last whole sentence that fits`() {
        val text = "On a Tuesday morning in August 2023, kids set off for school. They climb into a cable car. It stops."
        assertEquals(text.indexOf(" They"), HomeBannerStyle.lastSentenceEnd(text, text.indexOf("They") + 5))
        assertEquals(text.indexOf(" It"), HomeBannerStyle.lastSentenceEnd(text, text.length - 2))
    }

    @Test fun `no sentence end in the second half keeps the ellipsis`() {
        val text = "Short. " + "word ".repeat(40)
        assertEquals(-1, HomeBannerStyle.lastSentenceEnd(text, 150))
        assertEquals(-1, HomeBannerStyle.lastSentenceEnd("no stop at all in this text", 20))
    }

    @Test fun `initials and quotes are handled`() {
        assertEquals(-1, HomeBannerStyle.lastSentenceEnd("Agent J. Smith returns to the city again", 30))
        val quoted = "He says \"Run.\" Then the lights go out and nobody knows why"
        assertEquals(quoted.indexOf(" Then"), HomeBannerStyle.lastSentenceEnd(quoted, 25))
    }

    // TV-003: a leading line separator must not show as a stray box before the synopsis.
    @Test fun `leading line separator is dropped from the synopsis`() {
        assertEquals("Detectives hunt a killer.", HomeBannerStyle.cleanSynopsis("\u2028Detectives hunt a killer."))
        assertEquals("Detectives", HomeBannerStyle.cleanSynopsis("\u2028\u2029  Detectives"))
    }

    @Test fun `separators inside the synopsis read as a space`() {
        assertEquals("one two three", HomeBannerStyle.cleanSynopsis("one\u2028two\u2029three"))
        assertEquals("", HomeBannerStyle.cleanSynopsis("\u2028"))
        assertEquals("plain text", HomeBannerStyle.cleanSynopsis("plain text"))
    }

    // TV-001: on TV only the focused primary button is bright white with dark text.
    @Test fun `unfocused TV primary button is dim with light text`() {
        val background = HomeBannerStyle.primaryBackground(focused = false, tv = true)
        assertEquals(150, background ushr 24)
        assertTrue("unfocused primary must not be the focused white", background != 0xFFFFFFFF.toInt())
        assertEquals(0xFFFFFFFF.toInt(), HomeBannerStyle.primaryText(false, true, 0xFF000000.toInt(), 0xFFFFFFFF.toInt()))
    }

    @Test fun `focused TV primary button is bright white with dark text`() {
        assertEquals(0xFFFFFFFF.toInt(), HomeBannerStyle.primaryBackground(focused = true, tv = true))
        assertEquals(0xFF000000.toInt(), HomeBannerStyle.primaryText(true, true, 0xFF000000.toInt(), 0xFFFFFFFF.toInt()))
    }

    @Test fun `phone primary button stays bright whether focused or not`() {
        assertEquals(0xFFFFFFFF.toInt(), HomeBannerStyle.primaryBackground(focused = false, tv = false))
        assertEquals(0xFF000000.toInt(), HomeBannerStyle.primaryText(false, false, 0xFF000000.toInt(), 0xFFFFFFFF.toInt()))
    }

    // TV-002: the expanded rail is fully opaque under its labels, feathering only at the far edge.
    @Test fun `expanded rail gradient is opaque through the label area`() {
        val colors = HomeBannerStyle.expandedRailColors()
        assertEquals(0, colors.last().toInt() ushr 24)
        val opaque = colors.dropLast(1)
        assertTrue(opaque.isNotEmpty())
        assertTrue(opaque.all { (it ushr 24) == 0xFF })
        // Equal stops put the last opaque stop at least three quarters across the rail.
        assertTrue(opaque.size.toDouble() / colors.size >= 0.75)
    }
}
