package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MpvOpeningPositionTest {
    private val opening = MpvOpeningPosition()

    @Test fun initialResumeUsesStartOptionWithoutAnotherSeek() {
        opening.targetMs = 85000L
        assertEquals(85000L, opening.beginLoad())
        assertNull(opening.takePendingSeek())
    }

    @Test fun latestSeekDuringLoadWinsExactlyOnce() {
        assertEquals(0L, opening.beginLoad())
        opening.targetMs = 30000L
        opening.targetMs = 61234L
        assertEquals(61234L, opening.takePendingSeek())
        assertNull(opening.takePendingSeek())
    }

    @Test fun restartFromZeroOverridesResumeWhileOpening() {
        opening.targetMs = 85000L
        opening.beginLoad()
        opening.targetMs = 0L
        assertEquals(0L, opening.takePendingSeek())
    }

    @Test fun retryAlreadyIncludesTheNewTarget() {
        opening.beginLoad()
        opening.targetMs = 45000L
        assertEquals(45000L, opening.beginLoad())
        assertNull(opening.takePendingSeek())
    }
}
