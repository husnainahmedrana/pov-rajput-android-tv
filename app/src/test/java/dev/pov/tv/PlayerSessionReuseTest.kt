package dev.pov.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerSessionReuseTest {
    @Test fun `recreation reuses the live session even when the intent names the first link`() {
        // Played link A, picked link B in Streams, then a font-scale change recreates the player: B keeps playing.
        assertTrue(PlayerActivity.shouldReuseSession(hasActive = true, reuseSession = false, recreated = true))
    }

    @Test fun `mini player reopening reuses the live session`() {
        assertTrue(PlayerActivity.shouldReuseSession(hasActive = true, reuseSession = true, recreated = false))
    }

    @Test fun `fresh launch without the reuse extra starts its own link`() {
        assertFalse(PlayerActivity.shouldReuseSession(hasActive = true, reuseSession = false, recreated = false))
    }

    @Test fun `recreation without a live session starts again from the intent`() {
        // Process death: no player survives, so the saved state and intent restart playback.
        assertFalse(PlayerActivity.shouldReuseSession(hasActive = false, reuseSession = false, recreated = true))
        assertFalse(PlayerActivity.shouldReuseSession(hasActive = false, reuseSession = true, recreated = true))
    }
}
