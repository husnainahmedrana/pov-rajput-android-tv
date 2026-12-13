package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideBackTest {
    /** Back targets from [startFocus] until EXIT, moving focus as the guide does: PLAYING to the playing row, TOP to row 0. */
    private fun pressesToExit(rowCount: Int, playing: Int, startFocus: Int): List<GuideBackTarget> {
        var focus = startFocus
        val targets = mutableListOf<GuideBackTarget>()
        repeat(6) {
            val target = guideBackTarget(focus, playing, rowCount)
            targets += target
            when (target) {
                GuideBackTarget.PLAYING -> focus = playing
                GuideBackTarget.TOP -> focus = 0
                GuideBackTarget.EXIT -> return targets
            }
        }
        return targets
    }

    @Test fun `reported cycle - Back from the playing second row goes to the top then out`() {
        // Local Live B (row 1) is playing and focused after OK: Back must not cycle B -> A -> B.
        assertEquals(
            listOf(GuideBackTarget.TOP, GuideBackTarget.EXIT),
            pressesToExit(rowCount = 2, playing = 1, startFocus = 1)
        )
    }

    @Test fun `Back from another row visits the playing row, then the top, then out`() {
        assertEquals(
            listOf(GuideBackTarget.PLAYING, GuideBackTarget.TOP, GuideBackTarget.EXIT),
            pressesToExit(rowCount = 5, playing = 2, startFocus = 4)
        )
    }

    @Test fun `Back at the top row leaves even when another row is playing`() {
        assertEquals(GuideBackTarget.EXIT, guideBackTarget(focusedRow = 0, playingRow = 1, rowCount = 2))
    }

    @Test fun `when the first row is playing Back from below goes there then out`() {
        assertEquals(
            listOf(GuideBackTarget.PLAYING, GuideBackTarget.EXIT),
            pressesToExit(rowCount = 3, playing = 0, startFocus = 2)
        )
    }

    @Test fun `with nothing playing Back goes to the top then out`() {
        assertEquals(
            listOf(GuideBackTarget.TOP, GuideBackTarget.EXIT),
            pressesToExit(rowCount = 4, playing = -1, startFocus = 3)
        )
        assertEquals(GuideBackTarget.EXIT, guideBackTarget(focusedRow = 0, playingRow = -1, rowCount = 4))
    }

    @Test fun `with no row focused Back goes to the playing row, or the top when none plays`() {
        assertEquals(GuideBackTarget.PLAYING, guideBackTarget(focusedRow = -1, playingRow = 1, rowCount = 3))
        assertEquals(GuideBackTarget.TOP, guideBackTarget(focusedRow = -1, playingRow = -1, rowCount = 3))
    }

    @Test fun `with no rows Back leaves at once`() {
        assertEquals(GuideBackTarget.EXIT, guideBackTarget(focusedRow = -1, playingRow = -1, rowCount = 0))
    }

    @Test fun `repeated Back always reaches out within three presses and never cycles`() {
        for (rowCount in 1..6) for (playing in -1 until rowCount) for (start in -1 until rowCount) {
            val targets = pressesToExit(rowCount, playing, start)
            assertTrue("rows=$rowCount playing=$playing start=$start targets=$targets", targets.last() == GuideBackTarget.EXIT)
            assertTrue("rows=$rowCount playing=$playing start=$start targets=$targets", targets.size <= 3)
        }
    }
}
