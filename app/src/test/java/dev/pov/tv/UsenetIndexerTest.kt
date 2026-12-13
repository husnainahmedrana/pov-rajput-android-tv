package dev.pov.tv

import dev.pov.tv.data.ApiException
import dev.pov.tv.data.NewsProviders
import dev.pov.tv.data.Newznab
import dev.pov.tv.data.NewznabIndexer
import dev.pov.tv.data.NewznabIndexers
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.UsenetHeaders
import dev.pov.tv.data.UsenetLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UsenetIndexerTest {
    private val indexer = NewznabIndexer("i1", "Test Indexer", "https://api.example.com/api", "KEY123")
    private val now = 1_800_000_000_000L

    private fun rss(items: String, limits: String = "") = """<?xml version="1.0" encoding="UTF-8"?><rss version="2.0" xmlns:newznab="http://www.newznab.com/DTD/2010/feeds/attributes/">
        <channel><title>x</title>$limits$items</channel></rss>"""
    private fun item(title: String, size: Long, extra: String = "", link: String = "https://api.example.com/getnzb/abc.nzb&amp;i=1&amp;r=KEY123") =
        """<item><title>$title</title><guid>g</guid><link>https://example.com/details/1</link><pubDate>Fri, 26 Feb 2027 10:00:00 +0000</pubDate>
           <enclosure url="$link" length="$size" type="application/x-nzb"/><newznab:attr name="size" value="$size"/>$extra</item>"""
    private val caps = """<caps><searching><search available="yes" supportedParams="q"/><tv-search available="yes" supportedParams="q,season,ep,imdbid"/>
        <movie-search available="yes" supportedParams="q,imdbid"/></searching></caps>"""

    private class Recorder(val answers: (String) -> String) { val asked = ArrayList<Pair<String, String>>(); fun get(address: String, agent: String): String { asked += address to agent; return answers(address) } }

    @Test fun `a movie is asked for by IMDb id and its results become marked Usenet links`() {
        val recorder = Recorder { address -> if ("t=caps" in address) caps else rss(
            item("Oppenheimer.2023.2160p.UHD.BluRay.REMUX-GRP", 60_000_000_000, """<newznab:attr name="grabs" value="340"/>""") +
            item("Oppenheimer.2023.1080p.WEB-DL.x264-GRP", 8_000_000_000, """<newznab:attr name="password" value="1"/>""") +
            item("<![CDATA[Oppenheimer 2023 1080p BluRay x264-GRP]]>", 12_000_000_000),
            """<newznab:apilimits apicurrent="12" apimax="100" grabcurrent="1" grabmax="50"/>""") }
        var usage = ""
        val found = Newznab(recorder::get) { now }.search(indexer.copy(id = "movie"), PlaybackIdentity("tt15398776", "movie", "Oppenheimer"), 2023, "Prowlarr/9.9", "Newshosting") { usage = it }
        assertEquals(listOf("Oppenheimer.2023.2160p.UHD.BluRay.REMUX-GRP", "Oppenheimer.2023.1080p.WEB-DL.x264-GRP", "Oppenheimer 2023 1080p BluRay x264-GRP"), found.map { it.title })
        assertEquals("https://api.example.com/getnzb/abc.nzb&i=1&r=KEY123#pov-nzb", found[0].directUrl)
        assertTrue(UsenetLinks.isNzb(found[0].directUrl))
        assertEquals("https://api.example.com/getnzb/abc.nzb&i=1&r=KEY123", UsenetLinks.nzbAddress(found[0].directUrl))
        assertEquals(60_000_000_000, found[0].sizeBytes)
        assertEquals(2160, found[0].qualityHeight)
        assertTrue(found[0].usenet); assertEquals("Test Indexer", found[0].indexer); assertEquals("Newshosting", found[0].newsProvider)
        assertTrue(found[0].detail, found[0].detail.startsWith("Usenet · Test Indexer · ") && found[0].detail.endsWith("340 grabs"))
        assertEquals("API 12/100 · grabs 1/50", usage)
        val search = recorder.asked.last()
        assertEquals("https://api.example.com/api?t=movie&imdbid=15398776&cat=2000&extended=1&limit=100&apikey=KEY123", search.first)
        assertEquals("Prowlarr/9.9", search.second)
    }

    @Test fun `a failed caps request is not remembered, so the next search asks again and can use the IMDb id`() {
        var capsCalls = 0
        val recorder = Recorder { address ->
            when {
                "t=caps" in address -> { capsCalls++; if (capsCalls == 1) throw ApiException(503, "down") else caps }
                else -> rss(item("Wildwood.2026.1080p.WEB-DL-GRP", 5_000_000_000))
            }
        }
        val client = Newznab(recorder::get) { now }
        val me = indexer.copy(id = "caps-retry")
        val identity = PlaybackIdentity("tt1234567", "movie", "Wildwood")
        // First caps fails (503): name-only search, as before.
        assertEquals(listOf("Wildwood.2026.1080p.WEB-DL-GRP"), client.search(me, identity, 2026, "A/1").map { it.title })
        assertFalse(recorder.asked.any { "imdbid=" in it.first })
        // The failure is not kept: the next search asks for caps again and uses the IMDb id.
        assertEquals(listOf("Wildwood.2026.1080p.WEB-DL-GRP"), client.search(me, identity, 2026, "A/1").map { it.title })
        assertTrue(recorder.asked.any { "t=movie&imdbid=1234567" in it.first })
        assertEquals(2, capsCalls)
        // A successful caps answer is kept: a third search asks no more.
        client.search(me, identity, 2026, "A/1")
        assertEquals(2, capsCalls)
    }

    @Test fun `password flags stay eligible because downloaded NZBs may supply passwords`() {
        val client = Newznab()
        for (flag in listOf(
            """<newznab:attr value="1" name="password"/>""",
            """<nzbindex:attr name='password' value='2'/>""",
            """<custom:attr extra="x" value = 'TRUE' name = 'Password'/>""",
            """<attr name="passworded" value="yes"/>""",
            """<newznab:attr name="encrypted" value="1"/>""",
            """<newznab:attr name="password_protected" value="true"/>"""
        )) assertEquals(flag, 1, client.parse(rss(item("Film.2024.1080p", 1000, flag))).releases.size)
    }

    @Test fun `false and unknown password flags keep ordinary titles including password in the name`() {
        val client = Newznab()
        for (value in listOf("0", "false", "no", "off", "", "unknown", "-1")) {
            val found = client.parse(rss(item("Password.2024.1080p", 1000,
                """<newznab:attr name="password" value="$value"/>"""))).releases
            assertEquals(value, 1, found.size)
        }
        assertEquals(1, client.parse(rss(item("Password.2024.1080p", 1000))).releases.size)
    }

    @Test fun `an episode keeps only its own releases and falls back to a name search`() {
        val recorder = Recorder { address -> when {
            "t=caps" in address -> """<caps><searching><tv-search available="yes" supportedParams="q,season,ep"/></searching></caps>"""
            else -> rss(item("The.Show.S02E05.1080p.WEB.h264-GRP", 3_000_000_000) + item("The.Show.S02.1080p.WEB.h264-GRP", 40_000_000_000) +
                item("Other.Show.S02E05.720p.WEB-GRP", 1_000_000_000) + item("The.Show.S02E06.1080p.WEB.h264-GRP", 3_000_000_000))
        } }
        val found = Newznab(recorder::get, { _, _, _ -> 10 }) { now }.search(indexer.copy(id = "tv"), PlaybackIdentity("tt1234567", "series", "The Show", 2, 5), null, "A/1")
        // The episode itself, then the season's pack (played at this episode, sized per episode: 40 GB / 10).
        assertEquals(listOf("The.Show.S02E05.1080p.WEB.h264-GRP", "The.Show.S02.1080p.WEB.h264-GRP"), found.map { it.title })
        assertTrue(recorder.asked.any { "t=tvsearch&q=The%20Show&season=2&ep=5" in it.first })
        val pack = found[1]
        assertTrue(pack.seasonPack); assertEquals(4_000_000_000L, pack.sizeBytes); assertEquals(40_000_000_000L, pack.packBytes)
        assertEquals(2 to 5, UsenetLinks.episode(pack.directUrl))
        assertEquals(null, UsenetLinks.episode(found[0].directUrl))
    }

    @Test fun `editing an indexer address searches the new address for season packs again`() {
        // Editing an indexer keeps its id, so a season search cached under the id alone (the bug) serves the
        // old address's pack and the new address is never asked for the season.
        val before = indexer.copy(id = "season-edit", url = "https://a.example/api")
        val after = before.copy(url = "https://a2.example/api")
        val recorder = Recorder { address -> when {
            "t=caps" in address -> caps
            "season=1&cat=5000" in address -> if (address.startsWith("https://a2.example/"))
                rss(item("Pride.and.Prejudice.S01.COMPLETE.Synthetic.NEW", 30_000_000_000, link = "https://a2.example/getnzb/new.nzb"))
            else rss(item("Pride.and.Prejudice.S01.COMPLETE.Synthetic.OLD", 30_000_000_000, link = "https://a.example/getnzb/old.nzb"))
            else -> rss(item("Pride.and.Prejudice.S01E01.1080p.WEB-GRP", 2_000_000_000))
        } }
        val identity = PlaybackIdentity("tt9990011", "series", "Pride and Prejudice", 1, 1)
        fun packs(found: List<dev.pov.tv.data.SourceItem>) = found.filter { it.seasonPack }
        val first = Newznab(recorder::get, { _, _, _ -> 10 }) { now }.search(before, identity, null, "A/1")
        assertTrue(packs(first).any { it.title.endsWith("OLD") })
        // A fresh client, as the app makes per search: only the shared cache can carry the old result over.
        val second = Newznab(recorder::get, { _, _, _ -> 10 }) { now }.search(after, identity, null, "A/1")
        assertTrue(recorder.asked.any { it.first.startsWith("https://a2.example/api?t=tvsearch&imdbid=9990011&season=1&cat=5000") })
        assertEquals(1, recorder.asked.count { it.first.startsWith("https://a2.example/") && "t=caps" in it.first })
        assertTrue(packs(second).any { it.title.endsWith("NEW") })
        assertTrue(packs(second).none { it.title.endsWith("OLD") })
        // An unchanged address still reuses the cached season search instead of asking again.
        val seasonSearches = recorder.asked.count { "season=1&cat=5000" in it.first }
        Newznab(recorder::get, { _, _, _ -> 10 }) { now }.search(after, identity, null, "A/1")
        assertEquals(seasonSearches, recorder.asked.count { "season=1&cat=5000" in it.first })
    }

    @Test fun `a name search for a movie keeps only that title and year`() {
        assertTrue(Newznab.named("Dune.2021.1080p.BluRay-GRP", PlaybackIdentity("tt1", "movie", "Dune"), 2021))
        assertFalse(Newznab.named("Planet.Dune.2021.1080p-GRP", PlaybackIdentity("tt1", "movie", "Dune"), 2021))
        assertFalse(Newznab.named("Dune.Part.Two.2024.1080p-GRP", PlaybackIdentity("tt1", "movie", "Dune"), 2021))
        assertFalse(Newznab.named("Dune.1984.1080p-GRP", PlaybackIdentity("tt1", "movie", "Dune"), 2021))
        assertTrue(Newznab.named("The.Show.2019.S01E02.720p-GRP", PlaybackIdentity("tt1", "series", "The Show", 1, 2), null))
        assertTrue(Newznab.named("Dark.S01E02.1080p-GRP", PlaybackIdentity("tt5753856", "series", "Dark", 1, 2), null))
        assertFalse(Newznab.named("The.Dark.S01E02.1080p-GRP", PlaybackIdentity("tt5753856", "series", "Dark", 1, 2), null))
    }

    @Test fun `an indexer's refusal is told in plain words`() {
        val client = Newznab({ _, _ -> """<?xml version="1.0"?><error code="100" description="Incorrect user credentials"/>""" })
        try { client.test(indexer, "A/1"); fail("expected a refusal") } catch (error: ApiException) { assertEquals("The indexer didn't accept this API key.", error.message) }
        assertEquals("Connected · movies by IMDb id · shows by IMDb id", Newznab({ _, _ -> caps }).test(indexer, "A/1"))
    }

    @Test fun `indexer addresses are tidied and refused when unusable`() {
        assertEquals("https://api.nzbgeek.info/api", NewznabIndexers.address(" https://api.nzbgeek.info/api/ "))
        assertEquals("https://example.com/api", NewznabIndexers.address("example.com"))
        assertEquals("http://192.168.1.10:5076/api", NewznabIndexers.address("http://192.168.1.10:5076/api"))
        for (bad in listOf("ftp://example.com/api", "https://user:pw@example.com/api", "https://example.com/api?apikey=1", "")) {
            try { NewznabIndexers.address(bad); fail("accepted $bad") } catch (_: IllegalArgumentException) {}
        }
        // Every built-in address is one this app itself accepts.
        NewznabIndexers.PRESETS.forEach { assertEquals(it.name, it.url, NewznabIndexers.address(it.url)) }
    }

    @Test fun `news providers are saved in order with main ones asked before backups`() {
        val saved = HashMap<String, String>()
        val config = NewsProviders({ saved[it].orEmpty() }, { key, value -> saved[key] = value })
        assertTrue(config.load().isEmpty())
        val backup = NewsProviders.create("Easynews", "News.Easynews.com", 563, true, "u", "p w", 10, backup = true)
        val main = NewsProviders.create("Newshosting", "news.newshosting.com", 443, true, "u2", "p2", 20, backup = false)
        val off = NewsProviders.create("Plain", "news.example.com", 119, false, "u3", "p3", 5, backup = false).copy(enabled = false)
        config.save(listOf(backup, main, off))
        assertEquals(listOf(backup, main, off), config.load())
        assertEquals(listOf("Newshosting", "Easynews"), config.active().map { it.name })
        assertEquals("news.easynews.com", backup.host)
        for (bad in listOf({ NewsProviders.create("", "a.b", 563, true, "u", "p", 5, false) }, { NewsProviders.create("n", "bad host", 563, true, "u", "p", 5, false) },
            { NewsProviders.create("n", "a.b", 0, true, "u", "p", 5, false) }, { NewsProviders.create("n", "a.b", 563, true, "u", "p\nQUIT", 5, false) },
            { NewsProviders.create("n", "a.b", 563, true, "u", "p", 500, false) })) {
            try { bad(); fail("accepted a bad provider") } catch (_: IllegalArgumentException) {}
        }
        assertEquals(NewsProviders.PRESETS.size, NewsProviders.PRESETS.map { it.host }.distinct().size)
    }

    @Test fun `pipeline is saved per provider and old configurations default to two`() {
        val saved = HashMap<String, String>()
        val config = NewsProviders({ saved[it].orEmpty() }, { key, value -> saved[key] = value })
        val one = NewsProviders.create("A", "news.example.com", 563, true, "u", "p", 20, false, 3)
        val two = NewsProviders.create("B", "backup.example.com", 563, true, "u", "p", 10, true, 20)
        config.save(listOf(one, two))
        assertEquals(listOf(3, 20), config.load().map { it.pipelineDepth })
        val legacy = org.json.JSONArray(saved[NewsProviders.KEY])
        legacy.getJSONObject(0).remove("pipelineDepth")
        saved[NewsProviders.KEY] = legacy.toString()
        assertEquals(listOf(2, 20), config.load().map { it.pipelineDepth })
        for (invalid in listOf(0, 21)) {
            try { config.save(listOf(one.copy(pipelineDepth = invalid))); fail("invalid pipeline") }
            catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun `headers move to a known tool's newest version and leave other text alone`() {
        val saved = HashMap<String, String>()
        val get: (String) -> String = { saved[it].orEmpty() }
        val put: (String, String) -> Unit = { key, value -> saved[key] = value }
        assertEquals(UsenetHeaders.DEFAULT_QUERY, UsenetHeaders.query(get))
        assertTrue(UsenetHeaders.due(get, now))
        val asked = ArrayList<String>()
        val changed = UsenetHeaders.refresh(get, put, now) { repo -> asked += repo; if (repo == "Prowlarr/Prowlarr") "v9.1.2.3456" else "9.0.1" }
        assertEquals(listOf("Prowlarr/Prowlarr", "sabnzbd/sabnzbd"), asked)
        assertEquals(listOf("Prowlarr/9.1.2.3456", "SABnzbd/9.0.1"), changed)
        assertEquals("Prowlarr/9.1.2.3456", UsenetHeaders.query(get)); assertEquals("SABnzbd/9.0.1", UsenetHeaders.grab(get))
        assertFalse(UsenetHeaders.due(get, now + 3_600_000)); assertTrue(UsenetHeaders.due(get, now + 25 * 3_600_000L))
        // A tool the viewer chose keeps its name; free text and odd version tags are not touched.
        saved[UsenetHeaders.QUERY] = "radarr/5.0.0"; saved[UsenetHeaders.GRAB] = "MyClient 1.0"
        assertEquals(listOf("Radarr/6.0.1.1"), UsenetHeaders.refresh(get, put, now) { repo -> assertEquals("Radarr/Radarr", repo); "v6.0.1.1" })
        assertEquals("MyClient 1.0", UsenetHeaders.grab(get))
        saved[UsenetHeaders.QUERY] = "Prowlarr/1.0"
        assertTrue(UsenetHeaders.refresh(get, put, now) { "testing" }.isEmpty())
        assertEquals("Prowlarr/1.0", UsenetHeaders.query(get))
        try { UsenetHeaders.refresh(get, put, now) { throw java.io.IOException("offline") }; fail("expected a failure") } catch (_: java.io.IOException) {}
        assertEquals("Linebreak removed", UsenetHeaders.clean("Line\nbreak removed"))
    }

    @Test fun `audio language search adds releases under the local title and the language tag, matched to the film`() {
        val recorder = Recorder { address ->
            when {
                "t=caps" in address -> caps
                "t=movie&imdbid" in address -> rss(item("Dune.Part.Two.2024.2160p.WEB-DL-GRP", 20_000_000_000, link = "https://api.example.com/getnzb/1.nzb"))
                "q=Dune%20Parte%20Dos%202024" in address ->
                    rss(item("Dune.Parte.Dos.2024.1080p.Castellano.WEB-DL", 6_000_000_000, link = "https://api.example.com/getnzb/2.nzb") +
                        item("Dune.1984.1080p.Castellano", 5_000_000_000, link = "https://api.example.com/getnzb/3.nzb"))
                "castellano" in address -> rss(item("Dune.Parte.Dos.2024.1080p.Castellano.WEB-DL", 6_000_000_000, link = "https://api.example.com/getnzb/2.nzb") +
                    item("Dune.Parte.Dos.2024.2160p.Castellano.HDR", 15_000_000_000, link = "https://api.example.com/getnzb/4.nzb"))
                else -> rss("")
            }
        }
        val found = Newznab(recorder::get) { now }.search(indexer.copy(id = "local"), PlaybackIdentity("tt15239678", "movie", "Dune: Part Two"), 2024, "A/1", "",
            Newznab.LocalSearch("Dune: Parte Dos", listOf("castellano", "spanish")))
        assertEquals(listOf("Dune.Part.Two.2024.2160p.WEB-DL-GRP", "Dune.Parte.Dos.2024.1080p.Castellano.WEB-DL", "Dune.Parte.Dos.2024.2160p.Castellano.HDR"),
            found.map { it.title })
        // The id search, the Spanish title, then each word with both titles; punctuation out.
        assertEquals(6, recorder.asked.count { "t=caps" !in it.first })
        assertTrue(recorder.asked.any { "q=Dune%20Parte%20Dos%20spanish%202024" in it.first })
        assertTrue(recorder.asked.any { "q=Dune%20Part%20Two%20spanish%202024" in it.first })
        // Without the setting (no LocalSearch) only the id search runs.
        val plain = Recorder { address -> if ("t=caps" in address) caps else rss(item("Dune.Part.Two.2024.2160p.WEB-DL-GRP", 20_000_000_000)) }
        Newznab(plain::get) { now }.search(indexer.copy(id = "plain"), PlaybackIdentity("tt15239678", "movie", "Dune: Part Two"), 2024, "A/1")
        assertEquals(1, plain.asked.count { "t=caps" !in it.first })
    }

    @Test fun `the indexer's language tag makes a MULTi release Spanish, and other-language viewers get later pages`() {
        fun page(from: Int, count: Int) = rss((from until from + count).joinToString("") { n ->
            item("The.Odyssey.2026.2160p.WEB-DL.MULTi-GRP$n", 10_000_000_000, if (n == 150) """<newznab:attr name="language" value="Spanish - English"/>""" else "",
                link = "https://api.example.com/getnzb/$n.nzb") })
        val recorder = Recorder { address ->
            when {
                "t=caps" in address -> caps
                "imdbid" in address && "offset=200" in address -> page(200, 18)
                "imdbid" in address && "offset=100" in address -> page(100, 100)
                "imdbid" in address -> page(0, 100)
                else -> rss("")
            }
        }
        val identity = PlaybackIdentity("tt33764258", "movie", "The Odyssey")
        val found = Newznab(recorder::get) { now }.search(indexer.copy(id = "pages"), identity, 2026, "A/1", "", Newznab.LocalSearch(null, listOf("spanish")))
        assertEquals(218, found.size)
        val spanish = found.single { it.title.endsWith("GRP150") }
        assertTrue(spanish.detail, spanish.detail.endsWith("🌐 Spanish, English"))
        val languages = dev.pov.tv.data.SourceLanguages.detect("${spanish.title} · ${spanish.detail}")
        assertTrue(languages.audio.toString(), "es" in languages.audio)
        // English audio: only the first page, as before.
        val plain = Recorder { address -> if ("t=caps" in address) caps else page(0, 100) }
        assertEquals(100, Newznab(plain::get) { now }.search(indexer.copy(id = "plain2"), identity, 2026, "A/1").size)
        assertEquals(1, plain.asked.count { "t=caps" !in it.first })
    }

    @Test fun `NZBHydra2 results name the indexer behind them, with its logo beside Hydra's`() {
        val feed = """<rss><channel><item><title>Clayface.2026.1080p.WEB</title>
            <enclosure url="https://hydra.example/getnzb/api/1?apikey=k" length="2000" type="application/x-nzb"/>
            <newznab:attr name="hydraIndexerScore" value="0"/><newznab:attr name="hydraIndexerName" value="NZBgeek"/>
            <newznab:attr name="hydraIndexerHost" value="https://api.nzbgeek.info/"/></item></channel></rss>"""
        val release = Newznab().parse(feed).releases.single()
        assertEquals("NZBgeek", release.source)
        assertEquals("nzbhydra2", release.via)
        val item = dev.pov.tv.data.SourceItem(release.title, "My Hydra", directUrl = UsenetLinks.mark(release.link, null), usenet = true,
            indexer = "My Hydra", newsProvider = "easynews", tracker = release.source, aggregator = release.via)
        assertEquals(listOf("easynews", "nzbhydra2", "nzbgeek"), SourceBadges.cachedOn(item))
        assertEquals("NZBgeek · My Hydra · NZBHydra2", SourceBadges.origin(item))
    }

    @Test fun `Prowlarr Usenet results show Prowlarr's logo beside the indexer's, whatever the viewer named it`() {
        val feed = """<rss><channel><item><title>Clayface.2026.1080p.WEB</title>
            <prowlarrindexer id="10" type="private">NZBgeek</prowlarrindexer>
            <enclosure url="https://prowlarr.example/10/download?apikey=k&amp;link=x" length="2000" type="application/x-nzb"/></item></channel></rss>"""
        val release = Newznab().parse(feed).releases.single()
        assertEquals("NZBgeek", release.source)
        assertEquals("prowlarr", release.via)
        val item = dev.pov.tv.data.SourceItem(release.title, "NZBgeek", directUrl = UsenetLinks.mark(release.link, null), usenet = true,
            indexer = "NZBgeek", tracker = release.source, aggregator = release.via)
        assertEquals(listOf("prowlarr", "nzbgeek"), SourceBadges.cachedOn(item))
        assertEquals("NZBgeek · Prowlarr", SourceBadges.origin(item))
        // A plain indexer: nothing changes.
        val plain = Newznab().parse("""<rss><channel><item><title>Clayface.2026.1080p.WEB</title>
            <enclosure url="https://api.nzbgeek.info/get?x=1" length="2000"/></item></channel></rss>""").releases.single()
        assertEquals("", plain.source); assertEquals("", plain.via)
    }

    @Test fun `a failed season search is retried next time instead of cached as an empty answer`() {
        var seasonAttempts = 0
        val recorder = Recorder { address -> when {
            "t=caps" in address -> caps
            "&ep=" !in address -> {
                seasonAttempts++
                if (seasonAttempts == 1) throw java.io.IOException("season boom")
                rss(item("The.Show.S02.1080p.WEB.h264-GRP", 40_000_000_000, link = "https://api.example.com/getnzb/pack.nzb"))
            }
            else -> rss(item("The.Show.S02E05.1080p.WEB.h264-GRP", 3_000_000_000, link = "https://api.example.com/getnzb/ep.nzb"))
        } }
        val identity = PlaybackIdentity("tt7654321", "series", "The Show", 2, 5)
        val client = Newznab(recorder::get, { _, _, _ -> 10 }) { now }
        val first = client.search(indexer.copy(id = "season-retry"), identity, null, "A/1")
        // The episode itself still comes back; only the pack is missing this time.
        assertEquals(listOf("The.Show.S02E05.1080p.WEB.h264-GRP"), first.map { it.title })
        val second = client.search(indexer.copy(id = "season-retry"), identity, null, "A/1")
        assertEquals(2, seasonAttempts)
        assertEquals(listOf("The.Show.S02E05.1080p.WEB.h264-GRP", "The.Show.S02.1080p.WEB.h264-GRP"), second.map { it.title })
    }

    @Test fun `a failed season search writes no cache file, and a successful empty answer is kept`() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "season-search-test-" + System.nanoTime()).apply { mkdirs() }
        val previous = Newznab.diskDir
        Newznab.diskDir = dir
        try {
            var seasonAttempts = 0
            val recorder = Recorder { address -> when {
                "t=caps" in address -> caps
                "&ep=" !in address -> {
                    seasonAttempts++
                    if (seasonAttempts == 1) throw java.io.IOException("season boom")
                    rss("")  // answered, but no releases at all
                }
                else -> rss(item("The.Show.S02E05.1080p.WEB.h264-GRP", 3_000_000_000, link = "https://api.example.com/getnzb/ep2.nzb"))
            } }
            val identity = PlaybackIdentity("tt7654322", "series", "The Show", 2, 5)
            val client = Newznab(recorder::get, { _, _, _ -> 10 }) { now }
            client.search(indexer.copy(id = "season-disk"), identity, null, "A/1")
            assertTrue("failed season search left a cache file", dir.listFiles().orEmpty().isEmpty())
            client.search(indexer.copy(id = "season-disk"), identity, null, "A/1")
            assertEquals(2, seasonAttempts)
            assertEquals(1, dir.listFiles().orEmpty().size)
            // The successful empty answer is cached: no third season search.
            client.search(indexer.copy(id = "season-disk"), identity, null, "A/1")
            assertEquals(2, seasonAttempts)
        } finally {
            Newznab.diskDir = previous
            dir.deleteRecursively()
        }
    }

    @Test fun `a season cache file written as a bare empty answer is asked again`() {
        val dir = java.io.File(System.getProperty("java.io.tmpdir"), "season-search-legacy-" + System.nanoTime()).apply { mkdirs() }
        val previous = Newznab.diskDir
        Newznab.diskDir = dir
        try {
            val legacyIndexer = indexer.copy(id = "season-legacy")
            val identity = PlaybackIdentity("tt7654323", "series", "The Show", 2, 5)
            val key = "${legacyIndexer.id}|${identity.imdbId}|${identity.title.lowercase(java.util.Locale.ROOT)}|${identity.season}"
            val name = java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
            // The old shape: a failed search saved as an empty releases array, with no answered mark.
            java.io.File(dir, "$name.json").writeText(org.json.JSONObject().put("at", now).put("releases", org.json.JSONArray()).toString())
            var seasonAttempts = 0
            val recorder = Recorder { address -> when {
                "t=caps" in address -> caps
                "&ep=" !in address -> { seasonAttempts++; rss(item("The.Show.S02.1080p.WEB.h264-GRP", 40_000_000_000, link = "https://api.example.com/getnzb/pack3.nzb")) }
                else -> rss(item("The.Show.S02E05.1080p.WEB.h264-GRP", 3_000_000_000, link = "https://api.example.com/getnzb/ep3.nzb"))
            } }
            val found = Newznab(recorder::get, { _, _, _ -> 10 }) { now }.search(legacyIndexer, identity, null, "A/1")
            assertEquals(1, seasonAttempts)
            assertEquals(listOf("The.Show.S02E05.1080p.WEB.h264-GRP", "The.Show.S02.1080p.WEB.h264-GRP"), found.map { it.title })
        } finally {
            Newznab.diskDir = previous
            dir.deleteRecursively()
        }
    }

    @Test fun `two indexers on one host charge a grab to the one the link came from`() {
        val saved = HashMap<String, String>()
        val config = NewznabIndexers({ saved[it].orEmpty() }, { key, value -> saved[key] = value })
        val a = NewznabIndexer("a", "FixtureA", "https://fixture.example/a/api", "KEYA", dailyGrabLimit = 1)
        val b = NewznabIndexer("b", "FixtureB", "https://fixture.example/b/api", "KEYB", dailyGrabLimit = 1)
        config.save(listOf(a, b))
        // Grab links sit beside the api endpoint, in the same folder as the indexer that sent them.
        assertEquals("b", config.forLink("https://fixture.example/b/getnzb/abc.nzb&i=1&r=KEYB")?.id)
        assertEquals("a", config.forLink("https://fixture.example/a/getnzb/abc.nzb&i=1&r=KEYA")?.id)
        assertEquals("b", config.forLink("https://fixture.example/b/getnzb/abc.nzb")?.id)
        assertEquals("b", config.forLink("https://fixture.example/b/api?t=getnzb&id=abc")?.id)
        // A link at the host root still belongs to its indexer by the key it carries.
        assertEquals("a", config.forLink("https://fixture.example/getnzb/abc.nzb&r=KEYA")?.id)
        assertEquals(null, config.forLink("https://elsewhere.example/b/getnzb/abc.nzb"))
        // The reported bug: a prefetch grab for FixtureB's link was charged to FixtureA.
        val fromB = checkNotNull(config.forLink("https://fixture.example/b/getnzb/abc.nzb&i=1&r=KEYB"))
        config.noteGrab(fromB.id)
        assertEquals(0, config.grabsToday("a"))
        assertEquals(1, config.grabsToday("b"))
        assertTrue(config.grabsExhausted(b))
        assertFalse(config.grabsExhausted(a))
    }

    @Test fun `indexers on one host at different ports are told apart by scheme and port`() {
        val saved = HashMap<String, String>()
        val config = NewznabIndexers({ saved[it].orEmpty() }, { key, value -> saved[key] = value })
        val secure = NewznabIndexer("secure", "Secure", "https://fixture.example/api", "KEYA")
        val local = NewznabIndexer("local", "Local", "http://fixture.example:8080/api", "KEYB")
        config.save(listOf(secure, local))
        assertEquals("local", config.forLink("http://fixture.example:8080/getnzb/abc.nzb")?.id)
        assertEquals("secure", config.forLink("https://fixture.example/getnzb/abc.nzb")?.id)
    }
}
