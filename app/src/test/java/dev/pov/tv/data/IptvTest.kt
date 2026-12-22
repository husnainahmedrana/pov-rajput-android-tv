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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    private fun xtream(asked: MutableList<String> = mutableListOf(), limit: Int? = null, inUse: Int = 0, prober: IptvProber? = null,
                       readFiles: () -> Boolean = { true }, live: () -> Boolean = { true }, vod: () -> Boolean = { true }) =
        Iptv({ listOf(account) }, folder.root, switchedOn = live, vodOn = vod, open = { url, _ ->
        asked += url
        val action = Iptv.query(url.substringAfter('?'))["action"]
        when (action) {
            null -> "{\"user_info\":{\"auth\":1,\"status\":\"Active\",\"allowed_output_formats\":[\"m3u8\",\"ts\"]" +
                (limit?.let { ",\"max_connections\":\"$it\",\"active_cons\":\"$inUse\"" } ?: "") + "}}"
            "get_live_categories" -> """[{"category_id":"1","category_name":"News"},{"category_id":"2","category_name":"Sports"}]"""
            "get_live_streams" -> """[{"stream_id":11,"name":"Geo News","stream_icon":"https://l.example/geo.png","category_id":"1","extra":{"x":[1,2]}},
                {"stream_id":12,"name":"PTV Sports","stream_icon":"","category_id":"2"}]"""
            "get_vod_categories" -> """[{"category_id":"10","category_name":"English"},{"category_id":"11","category_name":"Hungarian"},{"category_id":"99","category_name":"Empty"}]"""
            "get_vod_streams" -> """[{"stream_id":"501","name":"EN - Dune: Part Two (2024) [4K]","container_extension":"mkv","tmdb":"","category_id":"10","added":"300"},
                {"stream_id":"502","name":"Dune","year":"1984","container_extension":"mp4"},
                {"stream_id":"503","name":"Dune","year":"2021","tmdb":"438631","container_extension":"mp4"},
                {"stream_id":"601","name":"HU: Inception (2010)","container_extension":"mkv","category_id":"11","added":"100","stream_icon":"http://img.example/601.jpg"},
                {"stream_id":"602","name":"IN-EN: Inception (2010)","container_extension":"mkv"},
                {"stream_id":"603","name":"EN: Inception   (2010)  4K ","container_extension":"mkv","category_id":"10","added":"200"},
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
    }, prober = prober, readFiles = readFiles)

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

    @Test fun `live search pages past the first hundred matches`() {
        val streams = (1..250).joinToString(",", "[", "]") { i ->
            """{"stream_id":$i,"name":"Queue TV ${i.toString().padStart(3, '0')}","stream_icon":"","category_id":"1"}"""
        }
        val iptv = Iptv({ listOf(account) }, folder.root, open = { url, _ ->
            when (Iptv.query(url.substringAfter('?'))["action"]) {
                null -> """{"user_info":{"auth":1,"status":"Active","allowed_output_formats":["m3u8","ts"]}}""".byteInputStream()
                "get_live_categories" -> """[{"category_id":"1","category_name":"News"}]""".byteInputStream()
                "get_live_streams" -> streams.byteInputStream()
                else -> "[]".byteInputStream()
            }
        }, titleOf = { _, _ -> null })
        assertEquals(250, iptv.check(account).channels)
        fun page(skip: Int) = iptv.handle("https://iptv.nabrio.invalid/acc1/catalog/tv/live/search=Queue&skip=$skip.json")!!.getJSONArray("metas")
        assertEquals(100, page(0).length())
        assertEquals("Queue TV 001", page(0).getJSONObject(0).getString("name"))
        assertEquals(100, page(100).length())
        assertEquals("Queue TV 101", page(100).getJSONObject(0).getString("name"))
        assertEquals(50, page(200).length())
        assertEquals("Queue TV 250", page(200).getJSONObject(49).getString("name"))
        assertEquals(0, page(250).length())
    }

    @Test fun `copies of one title are one library title, by TMDB id or by name and year`() {
        fun copy(id: String, name: String, year: Int? = null, tmdb: String = "", icon: String = "", category: String = "", added: Long = 0) =
            IptvCopy(id, name, year, tmdb, "mkv", icon, category, added)
        val shelf = IptvLibrary.group(listOf(
            copy("1", "FR - Dune (2021)", 2021, icon = "http://p/fr.jpg", category = "fr", added = 5),
            copy("2", "EN | Dune 4K", null, category = "en", added = 9),
            copy("3", "Dune", 1984, category = "classic"),
            copy("4", "Dune: Deuxième Partie", 2024, tmdb = "693134", category = "fr"),
            copy("5", "EN - Dune: Part Two (2024)", 2024, tmdb = "693134", category = "en", added = 7),
        ))
        // Two films are called Dune (2021, 1984), so the English copy with no year can't be told apart and stays on its
        // own; Part Two's French and English copies go together by their TMDB id.
        val byId = shelf.associateBy { it.id }
        assertEquals(setOf("1", "2", "3", "5"), byId.keys)
        assertEquals(listOf("5", "4"), byId.getValue("5").copies.map { it.id })
        assertEquals("Dune: Part Two", byId.getValue("5").name)
        assertEquals(setOf("en", "fr"), byId.getValue("5").categories)
        assertEquals("Dune", byId.getValue("1").name)
        // Newest first (a title's newest copy).
        assertEquals(listOf("2", "5", "1", "3"), shelf.map { it.id })
        // With one year among the copies of a name, a yearless copy joins it, and the English copy leads with the poster kept.
        val joined = IptvLibrary.group(listOf(copy("1", "FR - Dune (2021)", 2021, icon = "http://p/fr.jpg"), copy("2", "EN | Dune 4K")))
        assertEquals(1, joined.size)
        assertEquals("2", joined.single().id); assertEquals("http://p/fr.jpg", joined.single().poster); assertEquals(2021, joined.single().year)
    }

    @Test fun `the IPTV library lists titles by category, newest first, and plays every copy`() {
        val iptv = xtream()
        val films = iptv.library("acc1", "movie", "", 0, 100)
        assertEquals(listOf("501", "603", "502", "503", "605", "606"), films.map { it.id })
        val inception = films[1]
        assertEquals("Inception", inception.name); assertEquals(2010, inception.year); assertEquals("http://img.example/601.jpg", inception.poster)
        assertEquals(listOf("10" to "English", "11" to "Hungarian"), iptv.libraryCategories("acc1", "movie"))
        assertEquals(listOf("501", "603"), iptv.library("acc1", "movie", "10", 0, 100).map { it.id })
        assertEquals(listOf("603"), iptv.library("acc1", "movie", "11", 0, 100).map { it.id })
        assertEquals(listOf("603", "502"), iptv.library("acc1", "movie", "", 1, 2).map { it.id })
        fun urls(path: String) = iptv.handle("https://iptv.nabrio.invalid/acc1/stream/$path.json")!!.getJSONArray("streams").let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("url") } }
        // Every copy, English first.
        assertEquals(listOf("603", "602", "601", "604"), urls("movie/iv%3A603").map { it.substringAfterLast('/').substringBefore('.') })
        // A show's own page: its episodes, each playable.
        val meta = iptv.handle("https://iptv.nabrio.invalid/acc1/meta/series/is%3A77.json")!!.getJSONObject("meta")
        assertEquals("Dark", meta.getString("name"))
        val videos = meta.getJSONArray("videos")
        assertEquals(listOf("ie:77.9001.mkv", "ie:77.9002.mkv"), (0 until videos.length()).map { videos.getJSONObject(it).getString("id") })
        assertEquals(listOf("http://tv.example:8080/series/me/secret/9002.mkv"), urls("series/ie%3A77.9002.mkv"))
        // IPTV Sources off: no library.
        val off = xtream(vod = { false })
        assertEquals("IPTV Sources", runCatching { off.library("acc1", "movie", "", 0, 10) }.exceptionOrNull()?.message?.take(12))
    }

    @Test fun `IPTV Live and IPTV Sources switch off on their own`() {
        var live = true; var vod = true
        val iptv = xtream(live = { live }, vod = { vod })
        fun count(path: String, field: String) = iptv.handle("https://iptv.nabrio.invalid/acc1/$path.json")!!.getJSONArray(field).length()
        fun channels() = count("catalog/tv/live", "metas")
        fun channelLinks() = count("stream/tv/x%3A11", "streams")
        fun filmLinks() = count("stream/movie/tt1160419", "streams")
        fun episodeLinks() = count("stream/series/tt5753856:1:2", "streams")
        assertEquals(listOf(2, 1, 1, 1), listOf(channels(), channelLinks(), filmLinks(), episodeLinks()))
        // Films and shows off: Live TV stays.
        vod = false
        assertEquals(listOf(2, 1, 0, 0), listOf(channels(), channelLinks(), filmLinks(), episodeLinks()))
        // Live TV off: film and show links stay.
        vod = true; live = false
        assertEquals(listOf(0, 0, 1, 1), listOf(channels(), channelLinks(), filmLinks(), episodeLinks()))
    }

    @Test fun `films match by TMDB id, else by name without the language tag, and episodes by number`() {
        val asked = mutableListOf<String>()
        val iptv = xtream(asked)
        fun urls(path: String) = iptv.handle("https://iptv.nabrio.invalid/acc1/stream/$path.json")!!.getJSONArray("streams").let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("url") } }
        assertEquals(listOf("http://tv.example:8080/movie/me/secret/503.mp4"), urls("movie/tt1160419"))
        assertEquals(listOf("http://tv.example:8080/movie/me/secret/501.mkv"), urls("movie/tt15239678"))
        assertEquals(listOf("http://tv.example:8080/series/me/secret/9002.mkv"), urls("series/tt5753856:1:2"))
        assertEquals(emptyList<String>(), urls("series/tt5753856:2:1"))
        // Typical IPTV names: language labels dropped for matching, English first, the other copies after.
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

    /** A reader that records which links it was asked about, with every film 2 GB and 1080p. */
    private class FakeProber : IptvProber {
        val asked: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        override fun size(link: IptvLink): Long { asked += "size ${link.url.substringAfterLast('/')}"; return 2_000_000_000L }
        override fun height(link: IptvLink): Int { asked += "height ${link.url.substringAfterLast('/')}"; return 1080 }
    }

    private fun firstLink(iptv: Iptv, path: String) = iptv.handle("https://iptv.nabrio.invalid/acc1/stream/$path.json")!!.getJSONArray("streams").getJSONObject(0)

    @Test fun `films without details get their size from the file on the first list and their quality the next time`() {
        val reader = FakeProber()
        val iptv = xtream(limit = 2, prober = reader)
        val first = firstLink(iptv, "movie/tt1160419")
        assertEquals(2_000_000_000L, first.getJSONObject("behaviorHints").getLong("videoSize"))
        // The quality is read after the list, in the background, and shows from the next list on.
        val until = System.currentTimeMillis() + 5_000
        while (reader.asked.toList().none { it.startsWith("height") } && System.currentTimeMillis() < until) Thread.sleep(20)
        Thread.sleep(100)
        assertEquals("1080p", firstLink(iptv, "movie/tt1160419").getString("resolution"))
        assertEquals(1, reader.asked.toList().count { it == "size 503.mp4" })
    }

    @Test fun `an account with one connection, or one already in use, is never read`() {
        for ((limit, inUse) in listOf(1 to 0, 2 to 1, null to 0)) {
            val reader = FakeProber()
            val link = firstLink(xtream(limit = limit, inUse = inUse, prober = reader), "movie/tt1160419")
            assertTrue("$limit/$inUse", !link.getJSONObject("behaviorHints").has("videoSize") && !link.has("resolution"))
            Thread.sleep(200)
            assertEquals("$limit/$inUse", emptyList<String>(), reader.asked.toList())
        }
    }

    @Test fun `channels refreshed in the background replace the remembered list in the same run`() {
        val clock = System.currentTimeMillis()
        val playlist = IptvAccount("slow1", "SlowGuide", IptvAccount.M3U, "http://lists.example/slow.m3u8")
        val downloads = AtomicInteger(0)
        val release = CountDownLatch(1)
        val iptv = Iptv({ listOf(playlist) }, folder.root, open = { _, _ ->
            downloads.incrementAndGet()
            // Hold the download until the test lets go, so the first read below cannot race it.
            release.await(30, TimeUnit.SECONDS)
            """
            #EXTM3U
            #EXTINF:-1 group-title="Queue",Queue B8 001
            http://tv.example/q1.m3u8
            """.trimIndent().byteInputStream()
        }, now = { clock })
        // The disk copy from the previous day still names the channel Queue TV 001.
        val file = File(folder.root, "slow1-channels.v2.json")
        file.writeText("""[{"i":"m:1","n":"Queue TV 001","l":"","g":"Queue","e":"","u":[{"u":"http://tv.example/q1.m3u8","h":{}}]}]""")
        file.setLastModified(clock - 25 * 60 * 60 * 1000L)
        // First open: the old copy answers at once while the fresh list downloads behind it.
        assertEquals(listOf("Queue TV 001"), iptv.channels(playlist).map { it.name })
        release.countDown()
        // Wait for the background download to land on disk.
        val until = System.currentTimeMillis() + 10_000
        // Windows replaces a file in two steps: for a moment there is none to read.
        while (!runCatching { file.readText() }.getOrDefault("").contains("Queue B8 001") && System.currentTimeMillis() < until) Thread.sleep(20)
        assertTrue(file.readText().contains("Queue B8 001"))
        // Reopening in the same run shows the refreshed name, with no second download.
        assertEquals(listOf("Queue B8 001"), iptv.channels(playlist).map { it.name })
        assertEquals(listOf("Queue B8 001"), iptv.channels(playlist).map { it.name })
        assertEquals(1, downloads.get())
    }

    @Test fun `nothing is read while something plays, or with the setting off`() {
        val reader = FakeProber()
        try {
            IptvReads.playing = true
            assertTrue(!firstLink(xtream(limit = 5, prober = reader), "movie/tt1160419").getJSONObject("behaviorHints").has("videoSize"))
        } finally { IptvReads.playing = false }
        assertTrue(!firstLink(xtream(limit = 5, prober = reader, readFiles = { false }), "movie/tt1160419").getJSONObject("behaviorHints").has("videoSize"))
        Thread.sleep(200)
        assertEquals(emptyList<String>(), reader.asked.toList())
    }
}
