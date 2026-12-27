package dev.pov.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipAheadTest {
    @Test fun loadingAheadStopsWhileTheFilmHasTooLittleReady() {
        assertFalse(SkipAhead.holds(false, 12_000))
        assertFalse(SkipAhead.holds(false, 6_000))
        assertTrue(SkipAhead.holds(false, 5_999))
        // Not on again the moment it is back over the limit: only with a good stretch ready.
        assertTrue(SkipAhead.holds(true, 8_000))
        assertFalse(SkipAhead.holds(true, 10_000))
    }
}
