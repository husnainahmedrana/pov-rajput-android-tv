package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IptvTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `playlists keep names, groups, logos and player headers, and merge backup links`() {
        val channels = M3u.parse("""
            #EXTM3U
            #EXTINF:-1 tvg-id="geo.pk" tvg-logo="https://logo.example/geo.png" group-title="News, Pakistan",Geo News
            #EXTVLCOPT:http-user-agent=Mozilla/5.0
            https://a.example/geo.m3u8
            #EXTINF:-1 tvg-id="geo.pk" group-title="News, Pakistan",Geo News HD
            http://b.example/geo.ts|Referer=https://site.example/
            #EXTINF:-1 group-title="Sports",Broken
            rtmp://c.example/live
            #EXTINF:-1,No Group
            https://d.example/x.m3u8
        """.trimIndent().lineSequence())
        assertEquals(listOf("Geo News", "No Group"), channels.map { it.name })
        val geo = channels[0]
        assertEquals("News, Pakistan", geo.group)
        assertEquals("https://logo.example/geo.png", geo.logo)
        assertEquals(listOf(IptvLink("https://a.example/geo.m3u8", mapOf("User-Agent" to "Mozilla/5.0")),
            IptvLink("http://b.example/geo.ts", mapOf("Referer" to "https://site.example/"))), geo.links)
    }

    @Test fun `an Xtream playlist link is read as its login`() {
        assertEquals(Triple("http://tv.example:8080", "me", "p@ss"), IptvAccounts.xtreamFromLink("http://tv.example:8080/get.php?username=me&password=p%40ss&type=m3u_plus"))
        assertNull(IptvAccounts.xtreamFromLink("https://lists.example/pk.m3u"))
        assertEquals("http://tv.example:8080", IptvAccounts.server("tv.example:8080/player_api.php"))
        assertEquals("abc-1", IptvAccounts.idOf("https://iptv.nabrio.invalid/abc-1/stream/tv/x:1.json"))
        assertNull(IptvAccounts.idOf("https://cnc.example/abc/manifest.json"))
    }

    private val account = IptvAccount("acc1", "My TV", IptvAccount.XTREAM, "http://tv.example:8080", "me", "secret")

    private fun xtream(asked: MutableList<String> = mutableListOf()) = Iptv({ listOf(account) }, folder.root, open = { url, _ ->
        asked += url
        val action = Iptv.query(url.substringAfter('?'))["action"]
        when (action) {
            null -> """{"user_info":{"auth":1,"status":"Active","allowed_output_formats":["m3u8","ts"]}}"""
            "get_live_categories" -> """[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]"""
            "get_live_streams" -> """[{"stream_id":11,"name":"Geo News","stream_icon":"https://l.example/geo.png","category_id":"1","extra":{"x":[1,2]}},
                {"stream_id":12,"name":"PTV Sports","stream_icon":"","category_id":"2"}]"""
            "get_vod_streams" -> """[{"stream_id":"501","name":"EN - Dune: Part Two (2024) [4K]","container_extension":"mkv","tmdb":""},
                {"stream_id":"502","name":"Dune","year":"1984","container_extension":"mp4"},
                {"stream_id":"503","name":"Dune","year":"2021","tmdb":"438631","container_extension":"mp4"},
                {"stream_id":"601","name":"HU: Inception (2010)","container_extension":"mkv"},
                {"stream_id":"602","name":"IN-EN: Inception (2010)","container_extension":"mkv"},
                {"stream_id":"603","name":"EN: Inception   (2010)  4K ","container_extension":"mkv"},
                {"stream_id":"604","name":"IN-Tel: Inception (2010)","container_extension":"mkv"},
                {"stream_id":"605","name":"Inception: The Cobol Job (2010)","container_extension":"mkv"},
                {"stream_id":"606","name":"PT: A Origem","year":"2010","tmdb":"27205","container_extension":"mp4"}]"""
            "get_series" -> """[{"series_id":"77","name":"Dark","releaseDate":"2017-12-01"}]"""
            "get_series_info" -> """{"episodes":{"1":[{"id":"9001","episode_num":1,"season":1,"container_extension":"mkv"},{"id":"9002","episode_num":"2","season":"1","container_extension":"mkv"}]}}"""
            else -> "[]"
        }.byteInputStream()
    }, titleOf = { type, imdb ->
        when ("$type:$imdb") {
            "movie:tt15239678" -> IptvLookup("Dune: Part Two", 2024, "")
            "movie:tt1160419" -> IptvLookup("Dune", 2021, "438631")
            "series:tt5753856" -> IptvLookup("Dark", 2017, "")
            "movie:tt1375666" -> IptvLookup("Inception", 2010, "27205")
            else -> null
        }
    })

    @Test fun `Xtream channels answer as a live catalog with categories and search`() {
        val iptv = xtream()
        val summary = iptv.check(account)
        assertEquals(2, summary.channels); assertEquals(listOf("News", "Sports"), summary.groups)
        assertEquals(9, summary.movies); assertEquals(1, summary.shows)
        val news = iptv.handle("https://iptv.nabrio.invalid/acc1/catalog/tv/live/genre=News.json")!!.getJSONArray("metas")
        assertEquals(1, news.length()); assertEquals("x:11", news.getJSONObject(0).getString("id"))
        val found = iptv.handle("https://iptv.nabrio.invalid/acc1/catalog/tv/live/search=ptv%20sport.json")!!.getJSONArray("metas")
        assertEquals("PTV Sports", found.getJSONObject(0).getString("name"))
        val stream = iptv.handle("https://iptv.nabrio.invalid/acc1/stream/tv/x%3A11.json")!!.getJSONArray("streams").getJSONObject(0)
        assertEquals("http://tv.example:8080/live/me/secret/11.m3u8", stream.getString("url"))
        assertNull(iptv.handle("https://cnc.example/u/p/catalog/tv/live.json"))
        assertTrue(iptv.owns("http://tv.example:8080/movie/me/secret/1.mp4"))
    }

    @Test fun `films match by TMDB id, else by name without the language tag, and episodes by number`() {
        val asked = mutableListOf<String>()
        val iptv = xtream(asked)
        fun urls(path: String) = iptv.handle("https://iptv.nabrio.invalid/acc1/stream/$path.json")!!.getJSONArray("streams").let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("url") } }
        assertEquals(listOf("http://tv.example:8080/movie/me/secret/503.mp4"), urls("movie/tt1160419"))
        assertEquals(listOf("http://tv.example:8080/movie/me/secret/501.mkv"), urls("movie/tt15239678"))
        assertEquals(listOf("http://tv.example:8080/series/me/secret/9002.mkv"), urls("series/tt5753856:1:2"))
        assertEquals(emptyList<String>(), urls("series/tt5753856:2:1"))
        // Star IPTV-style names: language labels dropped for matching, English first, the other copies after.
        assertEquals(listOf("606", "603", "602", "601", "604"), urls("movie/tt1375666").map { it.substringAfterLast('/').substringBefore('.') })
        assertEquals(emptyList<String>(), urls("movie/tt0000001"))
        // The lists were downloaded once and reused.
        assertEquals(1, asked.count { it.contains("get_vod_streams") })
    }

    @Test fun `episode lists in either shape`() {
        val array = JSONObject("""{"episodes":[[{"id":"1","episode_num":3,"season":2,"container_extension":"mp4"}]]}""")
        assertEquals("1" to "mp4", IptvEpisodes.find(array, 2, 3))
        assertNull(IptvEpisodes.find(array, 1, 3))
    }

    @Test fun `IPTV film info gives the link list a quality and a worked-out size`() {
        val info = JSONObject().put("duration_secs", 7206).put("bitrate", 3595922)
            .put("video", JSONObject().put("width", 1920).put("height", 800))
        assertEquals(1080, IptvDetails.height(info))
        assertEquals(3595922L * 7206 / 8, IptvDetails.bytes(info))
        assertEquals(2160, IptvDetails.height(JSONObject().put("video", JSONObject().put("width", 3840).put("height", 1600))))
        assertEquals(2500L * 1000 * 60 / 8, IptvDetails.bytes(JSONObject().put("bitrate", "2500").put("duration_secs", "60")))
        assertEquals(null, IptvDetails.bytes(JSONObject().put("bitrate", 0).put("duration_secs", 60)))
        assertEquals(null, IptvDetails.height(JSONObject()))
        // An episode whose info has a bitrate but no length: the show's runtime stands in.
        assertEquals(3065733L * 2400 / 8, IptvDetails.bytes(JSONObject().put("bitrate", 3065733), 2400))
        assertEquals(2700L, IptvDetails.runtimeSecs("45 min"))
        assertEquals(5400L, IptvDetails.runtimeSecs("1h 30min"))
        assertEquals(7200L, IptvDetails.runtimeSecs("2 h"))
        assertEquals(null, IptvDetails.runtimeSecs("N/A"))
    }
}
