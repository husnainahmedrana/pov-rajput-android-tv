package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OpenSubtitlesApiTest {
    private val searchAnswer = """{"total_count":3,"data":[
        {"attributes":{"release":"Bad.Day.2026.1080p.WEB.H264-CUPCAKES","hearing_impaired":false,"download_count":50,"files":[{"file_id":1,"file_name":"a.srt"}]}},
        {"attributes":{"release":"Bad.Day.2026.1080p.WEBRip.x265.10bit.AAC5.1-[YTS.GG - YTS.BZ].en.SDH","hearing_impaired":true,"download_count":5,"files":[{"file_id":2,"file_name":"b.srt"}]}},
        {"attributes":{"release":"Bad.Day.2026.1080p.WEBRip.x265.10bit.AAC5.1-[YTS.GG - YTS.BZ].en","hearing_impaired":false,"download_count":3,"files":[{"file_id":3,"file_name":"c.srt"}]}}]}"""

    @Test
    fun bestMatchForTheFileComesFirstAndQueryIsSorted() {
        val asked = mutableListOf<String>()
        val api = OpenSubtitlesApi("key", "Nabrio v1") { method, url, headers, _ ->
            asked += "$method $url"; assertEquals("key", headers["Api-Key"]); 200 to searchAnswer
        }
        val found = api.search(PlaybackIdentity("tt0037593192", "movie", "Bad Day"), "en", "Bad.Day.2026.1080p.WEBRip.x265.10bit.AAC5.1-[YTS.MX].mkv")
        assertEquals(listOf(3L, 2L, 1L), found.map { it.fileId })
        assertEquals("GET https://api.opensubtitles.com/api/v1/subtitles?imdb_id=37593192&languages=en", asked.single())
    }

    @Test
    fun usedUpDownloadsAreToldOnceAndNotAskedAgainToday() {
        OpenSubtitlesApi.resetUsage()
        val told = mutableListOf<Boolean>()
        OpenSubtitlesApi.onUsedUp = { told += it }
        var downloads = 0
        val api = OpenSubtitlesApi("key", "Nabrio v1") { _, _, _, _ -> downloads++; 406 to """{"message":"You have downloaded your allowed 5 subtitles"}""" }
        try {
            assertTrue(runCatching { api.download(1) }.isFailure)
            assertTrue(api.usedUp(null))
            assertTrue(runCatching { api.download(2) }.isFailure)
            assertEquals(1, downloads)
            assertEquals(listOf(false), told)
            // An account has its own allowance: still asked.
            val session = OpenSubtitlesApi.Session("t", "https://api.opensubtitles.com/api/v1", 20, false)
            assertTrue(!api.usedUp(session))
        } finally { OpenSubtitlesApi.onUsedUp = null; OpenSubtitlesApi.resetUsage() }
        // Resets at the next midnight UTC.
        assertEquals(86_400_000L * 2, OpenSubtitlesApi.nextMidnightUtc(86_400_000L + 5))
    }

    @Test
    fun episodesAskByShowSeasonAndEpisode() {
        var url = ""
        val api = OpenSubtitlesApi("key", "Nabrio v1") { _, u, _, _ -> url = u; 200 to """{"data":[]}""" }
        api.search(PlaybackIdentity("tt0903747", "series", "Breaking Bad", 2, 5), "pb", "")
        assertEquals("https://api.opensubtitles.com/api/v1/subtitles?episode_number=5&languages=pt-br&parent_imdb_id=903747&season_number=2", url)
    }

    @Test
    fun vipSignInUsesItsOwnServer() {
        val api = OpenSubtitlesApi("key", "Nabrio v1") { _, url, headers, _ ->
            if (url.endsWith("/login")) 200 to """{"token":"t","base_url":"vip-api.opensubtitles.com","user":{"allowed_downloads":1000,"vip":true}}"""
            else { assertEquals("Bearer t", headers["Authorization"]); assertTrue(url.startsWith("https://vip-api.opensubtitles.com/api/v1/download")); 200 to """{"link":"https://dl.example/x.srt"}""" }
        }
        val session = api.login("vipuser-test", "pw")
        assertEquals(1000, session.allowedDownloads); assertTrue(session.vip)
        assertEquals("https://dl.example/x.srt", api.download(9, session))
    }
}
