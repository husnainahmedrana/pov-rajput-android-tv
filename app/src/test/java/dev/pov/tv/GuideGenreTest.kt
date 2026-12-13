package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class GuideGenreTest {
    @Test fun `a shown category stays chosen`() {
        assertEquals("Alpha", guideShownGenre("Alpha", listOf("Alpha", "Beta"), needsGenre = false))
        assertEquals("Beta", guideShownGenre("Beta", listOf("Alpha", "Beta"), needsGenre = true))
    }

    @Test fun `hiding the active category falls back to All channels`() {
        // Alpha was just hidden, so it is no longer among the shown categories.
        assertEquals("", guideShownGenre("Alpha", listOf("Beta"), needsGenre = false))
    }

    @Test fun `hiding the active category falls back to the first shown when a category is required`() {
        assertEquals("Beta", guideShownGenre("Alpha", listOf("Beta", "Gamma"), needsGenre = true))
    }

    @Test fun `All channels stays chosen when no category is required`() {
        assertEquals("", guideShownGenre("", listOf("Alpha"), needsGenre = false))
    }

    @Test fun `no category yet picks the first shown when a category is required`() {
        assertEquals("Beta", guideShownGenre("", listOf("Beta", "Gamma"), needsGenre = true))
    }

    @Test fun `an unknown category falls back the same way`() {
        assertEquals("", guideShownGenre("Unknown", listOf("Alpha"), needsGenre = false))
        assertEquals("Alpha", guideShownGenre("Unknown", listOf("Alpha"), needsGenre = true))
    }

    @Test fun `every category hidden leaves All channels or nothing`() {
        assertEquals("", guideShownGenre("Alpha", emptyList(), needsGenre = false))
        assertEquals("", guideShownGenre("Alpha", emptyList(), needsGenre = true))
    }
}
