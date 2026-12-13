package dev.pov.tv

import dev.pov.tv.data.IptvProgramme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideClockTest {
    // A half-hour boundary, so floor-to-half-hour expectations stay exact.
    private val base = 1_800_000_000_000L
    private val minute = 60_000L
    private val current = IptvProgramme("Current", base + 25 * minute, base + 26 * minute + 13_000)
    private val next = IptvProgramme("Next", current.stop, current.stop + 30 * minute)
    private val programmes = listOf(current, next)

    @Test fun `earliest is the half hour at or before now`() {
        assertEquals(base, GuideClock.earliest(base))
        assertEquals(base, GuideClock.earliest(base + 26 * minute + 26_000))
        assertEquals(base + 30 * minute, GuideClock.earliest(base + 30 * minute))
        assertEquals(base + GuideClock.DAY, GuideClock.latest(base))
    }

    @Test fun `a window left behind slides forward, a future window stays`() {
        val opened = base + 25 * minute
        // At the next half hour the window opened on the old half hour has fallen behind.
        assertEquals(base + 30 * minute, GuideClock.slide(base, base + 31 * minute))
        assertEquals(base, GuideClock.slide(base, opened))
        // Paged into the future: not pulled back.
        assertEquals(base + 3 * 60 * minute, GuideClock.slide(base + 3 * 60 * minute, opened))
        // Paged beyond the last day: restarts at the earliest.
        assertEquals(base, GuideClock.slide(base + 25 * 60 * 60_000L, opened))
    }

    @Test fun `the programme on now changes across a programme end`() {
        val before = base + 25 * minute + 40_000
        val after = current.stop + 13_000
        assertEquals(current, GuideClock.programmeAt(programmes, before))
        assertEquals(next, GuideClock.programmeAt(programmes, after))
        assertTrue(GuideClock.currentChanged(programmes, before, after))
        assertFalse(GuideClock.currentChanged(programmes, before, before + 5_000))
        assertFalse(GuideClock.currentChanged(emptyList(), before, after))
    }

    @Test fun `focus in an ended programme follows to now, future focus stays`() {
        val spans = listOf(base + 25 * minute to current.stop, current.stop to next.stop)
        val before = base + 25 * minute + 40_000
        val after = current.stop + 13_000
        assertEquals(after, GuideClock.followNow(before, after, spans))
        // Focus on the programme still playing: unchanged.
        assertEquals(after, GuideClock.followNow(after, after + 5_000, spans))
        // Focus paged into the future: unchanged.
        val future = next.stop + minute
        assertEquals(future, GuideClock.followNow(future, after, spans))
        assertEquals(0L, GuideClock.followNow(0L, after, spans))
    }

    @Test fun `a kept guide is asked again when now and next run out`() {
        val now = base + 26 * minute
        val fetchedAt = now - 5 * minute
        assertFalse(GuideClock.needsFetch(programmes, now, fetchedAt))
        // Only what is on now left (next ended before now): ask again.
        assertTrue(GuideClock.needsFetch(listOf(current), current.stop + 1_000, fetchedAt))
        // Over an hour old: ask again even with now and next present.
        assertTrue(GuideClock.needsFetch(programmes, now, now - 61 * minute))
        // No guide: retry after half an hour, not every refresh.
        assertFalse(GuideClock.needsFetch(emptyList(), now, fetchedAt))
        assertTrue(GuideClock.needsFetch(emptyList(), now, now - 31 * minute))
        assertTrue(GuideClock.needsFetch(programmes, now, 0L))
    }

    @Test fun `a sparse guide is not re-asked on every refresh tick`() {
        // Only the current programme listed: fewer than two stopping after now.
        val sparse = listOf(current)
        val now = base + 25 * minute + 30_000
        assertFalse(GuideClock.needsFetch(sparse, now, now - 1_000))
        assertFalse(GuideClock.needsFetch(sparse, now, now - 59_000))
        assertFalse(GuideClock.needsFetch(sparse, now, now - 4 * minute))
        assertTrue(GuideClock.needsFetch(sparse, now, now - 5 * minute))
        assertTrue(GuideClock.needsFetch(sparse, now, now - 59 * minute))
    }

    @Test fun `an open guide left across a programme end shows what is on now`() {
        // Opened at 03:25:40 on Current; the end passes at 03:26:13; looked at 03:26:26.
        val opened = base + 25 * minute + 40_000
        val looked = current.stop + 13_000
        assertTrue(GuideClock.currentChanged(programmes, opened, looked))
        val spans = programmes.map { it.start to it.stop }
        val focusTime = GuideClock.followNow(opened, looked, spans)
        assertEquals(next, GuideClock.programmeAt(programmes, focusTime))
    }
}
