package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class CastProgressTest {
    private class Log { val events = mutableListOf<String>(); var time = 100_000L }
    private fun progress(log: Log) = CastProgress(
        save = { position, duration -> log.events += "save $position/$duration" },
        scrobble = { action, percent -> log.events += "$action ${percent.toInt()}" },
        begin = { log.events += "begin" },
        now = { log.time })

    @Test fun `play, pause, resume and finish give the built-in player's scrobbles`() {
        val log = Log(); val p = progress(log)
        p.update(CastProgress.State.BUFFERING, 0, 0)
        p.update(CastProgress.State.PLAYING, 1_000, 100_000)
        log.time = 120_000; p.update(CastProgress.State.PLAYING, 21_000, 100_000)
        p.update(CastProgress.State.PAUSED, 30_000, 100_000)
        p.update(CastProgress.State.PAUSED, 30_000, 100_000)
        p.update(CastProgress.State.PLAYING, 30_000, 100_000)
        p.update(CastProgress.State.ENDED, 99_000, 100_000)
        p.finish()
        assertEquals(listOf("begin", "start 1", "save 1000/100000", "save 21000/100000", "save 30000/100000", "pause 30",
            "start 30", "save 100000/100000", "stop 100"), log.events)
    }

    @Test fun `stopping part way is a stop at that point, once`() {
        val log = Log(); val p = progress(log)
        p.update(CastProgress.State.PLAYING, 40_000, 100_000)
        p.finish(); p.finish()
        p.update(CastProgress.State.PLAYING, 50_000, 100_000)
        assertEquals(listOf("begin", "start 40", "save 40000/100000", "save 40000/100000", "stop 40"), log.events)
    }

    @Test fun `a video that never played sends nothing`() {
        val log = Log(); val p = progress(log)
        p.update(CastProgress.State.BUFFERING, 0, 100_000)
        p.finish()
        assertEquals(emptyList<String>(), log.events)
    }
}
