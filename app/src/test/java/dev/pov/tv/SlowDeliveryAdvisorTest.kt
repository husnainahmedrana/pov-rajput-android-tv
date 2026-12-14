package dev.pov.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SlowDeliveryAdvisorTest {
    private fun armed(): SlowDeliveryAdvisor = SlowDeliveryAdvisor().also { it.bufferingEnded(0L) }

    private fun stall(advisor: SlowDeliveryAdvisor, startMs: Long, bufferingMs: Long) {
        advisor.bufferingStarted(startMs)
        advisor.bufferingEnded(startMs + bufferingMs)
    }

    /** TV-012 shape: five stalls and about 55 s of rebuffering in under two minutes. */
    @Test fun `the measured TV-012 pattern advises from the third stall`() {
        val advisor = armed()
        stall(advisor, 10_000, 12_000)
        stall(advisor, 35_000, 12_000)
        assertFalse(advisor.shouldAdvise(47_000))
        stall(advisor, 60_000, 12_000)
        assertTrue(advisor.shouldAdvise(72_000))
        stall(advisor, 85_000, 12_000)
        stall(advisor, 105_000, 11_000)
        assertTrue(advisor.shouldAdvise(116_000))
    }

    @Test fun `one or two stalls never advise`() {
        val advisor = armed()
        stall(advisor, 10_000, 30_000)
        assertFalse(advisor.shouldAdvise(40_000))
        stall(advisor, 60_000, 30_000)
        assertFalse(advisor.shouldAdvise(90_000))
    }

    @Test fun `three quick hiccups with little buffering do not advise`() {
        val advisor = armed()
        stall(advisor, 10_000, 3_000)
        stall(advisor, 40_000, 3_000)
        stall(advisor, 70_000, 3_000)
        assertFalse(advisor.shouldAdvise(73_000))
    }

    @Test fun `a burst inside thirty seconds is not a sustained shortage`() {
        val advisor = armed()
        stall(advisor, 10_000, 8_000)
        stall(advisor, 20_000, 8_000)
        stall(advisor, 30_000, 8_000)
        assertFalse(advisor.shouldAdvise(38_000))
        assertFalse(advisor.shouldAdvise(100_000))
    }

    @Test fun `buffering under fifteen percent of the elapsed time does not advise`() {
        val advisor = armed()
        stall(advisor, 10_000, 6_000)
        stall(advisor, 60_000, 5_000)
        stall(advisor, 125_000, 5_000)
        // 16 s buffering over 120 s since the first stall: below the share floor.
        assertFalse(advisor.shouldAdvise(130_000))
    }

    @Test fun `the first load is not counted as a stall`() {
        val advisor = SlowDeliveryAdvisor()
        advisor.bufferingStarted(0L)
        advisor.bufferingEnded(20_000L)
        stall(advisor, 30_000, 10_000)
        stall(advisor, 60_000, 10_000)
        assertFalse(advisor.shouldAdvise(70_000))
    }

    @Test fun `buffering after a seek is not counted, and seeking during a stall discards it`() {
        val advisor = armed()
        stall(advisor, 10_000, 10_000)
        advisor.seeked()
        stall(advisor, 30_000, 15_000)
        stall(advisor, 60_000, 10_000)
        assertFalse(advisor.shouldAdvise(70_000))
        advisor.bufferingStarted(80_000)
        advisor.seeked()
        advisor.bufferingEnded(95_000)
        stall(advisor, 100_000, 10_000)
        assertTrue(advisor.shouldAdvise(110_000))
    }

    @Test fun `a stall still open counts its buffering so far`() {
        val advisor = armed()
        stall(advisor, 10_000, 10_000)
        stall(advisor, 40_000, 10_000)
        advisor.bufferingStarted(70_000)
        assertTrue(advisor.shouldAdvise(85_000))
        advisor.bufferingEnded(90_000)
        assertTrue(advisor.shouldAdvise(90_000))
    }

    @Test fun `advice stops once the stalls age out of the window`() {
        val advisor = armed()
        stall(advisor, 10_000, 12_000)
        stall(advisor, 35_000, 12_000)
        stall(advisor, 60_000, 12_000)
        assertTrue(advisor.shouldAdvise(72_000))
        assertFalse(advisor.shouldAdvise(131_000))
        assertFalse(advisor.shouldAdvise(200_000))
    }

    @Test fun `duplicate starts and a backwards clock do not invent buffering`() {
        val advisor = armed()
        advisor.bufferingStarted(10_000)
        advisor.bufferingStarted(10_000)
        advisor.bufferingEnded(5_000)
        stall(advisor, 40_000, 6_000)
        stall(advisor, 70_000, 6_000)
        // The clamped first stall adds no buffering time: 12 s stays under the 15 s floor.
        assertFalse(advisor.shouldAdvise(80_000))
    }

    @Test fun `reset forgets earlier stalls`() {
        val advisor = armed()
        stall(advisor, 10_000, 12_000)
        stall(advisor, 35_000, 12_000)
        stall(advisor, 60_000, 12_000)
        assertTrue(advisor.shouldAdvise(72_000))
        advisor.reset()
        assertFalse(advisor.shouldAdvise(72_000))
        stall(advisor, 80_000, 12_000)
        assertFalse(advisor.shouldAdvise(92_000))
    }
}
