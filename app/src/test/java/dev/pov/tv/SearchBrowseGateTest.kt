package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchBrowseGateTest {
    @Test fun `live titles search takes the grid at two trimmed characters, except in usenet and AI modes`() {
        assertFalse(SearchBrowseGate.liveSearchActive("", usenet = false, ai = false))
        assertFalse(SearchBrowseGate.liveSearchActive("A", usenet = false, ai = false))
        assertFalse(SearchBrowseGate.liveSearchActive(" A ", usenet = false, ai = false))
        assertTrue(SearchBrowseGate.liveSearchActive("Ab", usenet = false, ai = false))
        assertTrue(SearchBrowseGate.liveSearchActive(" Ab ", usenet = false, ai = false))
        assertFalse(SearchBrowseGate.liveSearchActive("Ab", usenet = true, ai = false))
        assertFalse(SearchBrowseGate.liveSearchActive("Ab", usenet = false, ai = true))
        assertEquals(2, SearchBrowseGate.LIVE_MIN_LENGTH)
    }

    @Test fun `a one-letter query does not strand a finished browse on loading`() {
        // The reported case: an uncached category is loading, the viewer types A, and the load finishes.
        // The field is non-blank but under the live threshold, so the browse owns the grid and must show.
        assertTrue(SearchBrowseGate.shouldShowBrowse(pageCurrent = true, browseStillSelected = true, typed = "A", usenet = false, ai = false))
        assertTrue(SearchBrowseGate.shouldShowBrowse(pageCurrent = true, browseStillSelected = true, typed = " A ", usenet = false, ai = false))
        assertTrue(SearchBrowseGate.shouldShowBrowse(pageCurrent = true, browseStillSelected = true, typed = "", usenet = false, ai = false))
    }

    @Test fun `a live titles search keeps the grid, while usenet and AI fall back to the browse`() {
        assertFalse(SearchBrowseGate.shouldShowBrowse(pageCurrent = true, browseStillSelected = true, typed = "Ab", usenet = false, ai = false))
        assertTrue(SearchBrowseGate.shouldShowBrowse(pageCurrent = true, browseStillSelected = true, typed = "Ab", usenet = true, ai = false))
        assertTrue(SearchBrowseGate.shouldShowBrowse(pageCurrent = true, browseStillSelected = true, typed = "Ab", usenet = false, ai = true))
    }

    @Test fun `a stale page or a moved-on category never shows`() {
        assertFalse(SearchBrowseGate.shouldShowBrowse(pageCurrent = false, browseStillSelected = true, typed = "", usenet = false, ai = false))
        assertFalse(SearchBrowseGate.shouldShowBrowse(pageCurrent = true, browseStillSelected = false, typed = "A", usenet = false, ai = false))
        assertFalse(SearchBrowseGate.shouldShowBrowse(pageCurrent = false, browseStillSelected = false, typed = "A", usenet = true, ai = false))
    }
}
