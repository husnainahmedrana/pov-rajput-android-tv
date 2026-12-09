package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeasonPacksTest {
    @Test fun `whole-season release names are packs, episode names are not`() {
        assertEquals(setOf(1), SeasonPacks.seasons("The.Hunting.Wives.S01.1080p.WEB.h264-GRP"))
        assertEquals(setOf(2), SeasonPacks.seasons("Show Season 2 Complete 720p"))
        assertEquals(setOf(1, 2, 3), SeasonPacks.seasons("Show.S01-S03.1080p.BluRay-GRP"))
        assertEquals(setOf(1, 2, 3), SeasonPacks.seasons("Show.S01-03.1080p-GRP"))
        assertEquals(setOf(1, 2, 3), SeasonPacks.seasons("Show Seasons 1-3 720p"))
        assertEquals(emptySet<Int>(), SeasonPacks.seasons("Show.S01E02.1080p-GRP"))
        assertEquals(emptySet<Int>(), SeasonPacks.seasons("Show.1x02.720p"))
        assertEquals(emptySet<Int>(), SeasonPacks.seasons("Show.2019.1080p.BluRay-GRP"))
        assertTrue(SeasonPacks.isPackFor("Show.S01.S03.1080p", 3))
        assertFalse(SeasonPacks.isPackFor("Show.S01.1080p", 2))
    }

    @Test fun `an episode range of three or more is a pack of those episodes`() {
        assertEquals(1..7, SeasonPacks.episodeSpan("Jo.Bachay.Hain.Sang.Samait.Lo.(ATLOHC).(2026).S01E01-07.2160p.Multi.NF.WEB-DL.DDP.5.1.H265-DUS", 1))
        assertEquals(1..10, SeasonPacks.episodeSpan("Show.S01E01-E10.1080p", 1))
        assertEquals(3..8, SeasonPacks.episodeSpan("Show S02E03 - E08 720p", 2))
        assertEquals(null, SeasonPacks.episodeSpan("Show.S01E04-05.1080p", 1))
        assertEquals(null, SeasonPacks.episodeSpan("Show.S01E01-07.1080p", 2))
        assertEquals(null, SeasonPacks.episodeSpan("Show.S01E05.1080p", 1))
    }

    @Test fun `a file is the episode by SxxEyy, double episodes or NxNN`() {
        assertTrue(SeasonPacks.isEpisode("Show.S01E05.1080p.mkv", 1, 5))
        assertTrue(SeasonPacks.isEpisode("show.s1.e5.mkv", 1, 5))
        assertTrue(SeasonPacks.isEpisode("Show.S01E04E05.mkv", 1, 5))
        assertTrue(SeasonPacks.isEpisode("Show.S01E04-E06.mkv", 1, 5))
        assertTrue(SeasonPacks.isEpisode("Show.S01E04-06.mkv", 1, 5))
        assertTrue(SeasonPacks.isEpisode("Show.1x05.mkv", 1, 5))
        assertFalse(SeasonPacks.isEpisode("Show.S01E15.mkv", 1, 5))
        assertFalse(SeasonPacks.isEpisode("Show.S02E05.mkv", 1, 5))
        assertFalse(SeasonPacks.isEpisode("Show.S01E50.mkv", 1, 5))
    }

    @Test fun `links mark a pack's episode and stay NZB links`() {
        val plain = UsenetLinks.mark("https://idx.example/getnzb/1.nzb")
        val pack = UsenetLinks.mark("https://idx.example/getnzb/1.nzb", 3 to 7)
        assertTrue(UsenetLinks.isNzb(plain)); assertTrue(UsenetLinks.isNzb(pack))
        assertEquals(null, UsenetLinks.episode(plain)); assertEquals(3 to 7, UsenetLinks.episode(pack))
        assertEquals("https://idx.example/getnzb/1.nzb", UsenetLinks.nzbAddress(pack))
        // Every episode of a pack shares one NZB download (and its cache), the same as the plain link's.
        assertEquals(plain, UsenetLinks.nzbKey(pack))
        assertFalse(UsenetLinks.isNzb("https://example.com/video.mkv#pov-nzbx"))
    }
}
