package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpvSeekTargetTest {
    @Test fun liveOrUnknownDurationIsNotSeekable() {
        assertFalse(MpvSeekTarget.isSeekable(0.0))
        assertFalse(MpvSeekTarget.isSeekable(-1.0))
        assertFalse(MpvSeekTarget.isSeekable(Double.NaN))
        assertFalse(MpvSeekTarget.isSeekable(Double.POSITIVE_INFINITY))
    }

    @Test fun knownDurationIsSeekable() {
        assertTrue(MpvSeekTarget.isSeekable(90.5))
    }

    @Test fun seekPastTheEndLandsOnTheEnd() {
        assertEquals(90500L, MpvSeekTarget.clamp(120000L, 90.5))
        assertEquals(90500L, MpvSeekTarget.clamp(90500L, 90.5))
    }

    @Test fun seekInsideTheFileIsUnchanged() {
        assertEquals(61234L, MpvSeekTarget.clamp(61234L, 90.5))
        assertEquals(0L, MpvSeekTarget.clamp(0L, 90.5))
    }

    @Test fun negativeSeekStillLandsOnZero() {
        assertEquals(0L, MpvSeekTarget.clamp(-5000L, 90.5))
        assertEquals(0L, MpvSeekTarget.clamp(-5000L, 0.0))
    }

    @Test fun unknownDurationHasNoEndToClampTo() {
        assertEquals(120000L, MpvSeekTarget.clamp(120000L, 0.0))
        assertEquals(120000L, MpvSeekTarget.clamp(120000L, Double.POSITIVE_INFINITY))
    }
}
