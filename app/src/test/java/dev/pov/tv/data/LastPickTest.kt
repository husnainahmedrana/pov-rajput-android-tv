package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LastPickTest {
    private val links = listOf(
        LastPick.Link("All.The.Love.S01.2160p.NF.WEB-DL-TeamXEBEC", "TeamXEBEC", "SNa", 2160),
        LastPick.Link("All.The.Love.S01E08.1080p.NF.WEB-DL.DDP.5.1.H.264-BlackTV.mkv", "BlackTV", "Torrentio", 1080),
        LastPick.Link("All.The.Love.S01E08.1080p.NF.WEB-DL.DDP.5.1.H.264-BlackTV.mkv", "BlackTV", "Meteor", 1080),
        LastPick.Link("All.The.Love.S01E07.1080p.NF.WEB-DL.DDP.5.1.H.264-BlackTV.mkv", "BlackTV", "Meteor", 1080),
    )
    private val pick = LastPick.Pick(1, 7, "All.The.Love.S01E07.1080p.NF.WEB-DL.DDP.5.1.H.264-BlackTV.mkv", "BlackTV", "Meteor", 1080)

    @Test fun `the same episode finds the very link played`() {
        assertEquals(links[3] to LastPick.Match.LAST_PLAYED, LastPick.find(pick, 1, 7, true, links) { it })
    }

    @Test fun `the next episode takes the same release from the same source`() {
        assertEquals(links[2] to LastPick.Match.SAME_RELEASE, LastPick.find(pick, 1, 8, true, links.take(3)) { it })
    }

    @Test fun `another quality or a movie is not the same release`() {
        assertNull(LastPick.find(pick.copy(height = 720), 1, 8, true, links.take(3)) { it })
        assertNull(LastPick.find(pick.copy(season = 0, episode = 0), 0, 0, false, links.take(3)) { it })
    }

    @Test fun `of one group's versions the one most like the last wins`() {
        val joy = listOf(
            LastPick.Link("How I Met Your Mother S02E10 Single Stamina (1080p x265 Joy).m4v", "Joy", "Torrentio", 1080),
            LastPick.Link("How I Met Your Mother S02E10 Single Stamina  (1080p x265 10bit Joy).mkv", "Joy", "Torrentio", 1080),
        )
        val played = LastPick.Pick(2, 9, "How I Met Your Mother S02E09 Slap Bet (1080p x265 10bit Joy).mkv", "Joy", "", 1080)
        assertEquals(joy[1] to LastPick.Match.SAME_RELEASE, LastPick.find(played, 2, 10, true, joy) { it })
    }

    @Test fun `a pick survives storage`() {
        val stored = pick.copy(at = 123L)
        assertEquals(stored, LastPick.decode(LastPick.encode(stored)))
        assertNull(LastPick.decode("broken"))
    }
}
