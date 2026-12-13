package dev.pov.tv

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleLineUpTest {
    @After fun clear() = SubtitleSync.reset()

    @Test fun `a picked line shows when OK was pressed, less the reaction time`() {
        // The line is timed at 10:00 in the subtitle but spoken at 10:20.25 in the video.
        SubtitleSync.lineUp(lineStartMs = 600_000, positionMs = 620_250)
        assertEquals(20_000, SubtitleSync.offsetMs)
        assertEquals(620_000, SubtitleSync.shownAtMs(600_000))
        assertTrue(SubtitleSync.manual)
    }

    @Test fun `subtitles running ahead move earlier, and huge offsets stay within the limit`() {
        SubtitleSync.lineUp(lineStartMs = 120_000, positionMs = 90_250)
        assertEquals(-30_000, SubtitleSync.offsetMs)
        SubtitleSync.lineUp(lineStartMs = 0, positionMs = 3_600_000)
        assertEquals(SubtitleSync.LIMIT_MS, SubtitleSync.offsetMs)
    }

    @Test fun `the clock speed from auto sync is kept`() {
        SubtitleSync.applyAuto(0, 1.04)
        SubtitleSync.lineUp(lineStartMs = 100_000, positionMs = 110_250)
        assertEquals(110_000, SubtitleSync.shownAtMs(100_000))
    }
}
