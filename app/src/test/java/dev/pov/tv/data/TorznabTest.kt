package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TorznabTest {
    private val dark = PlaybackIdentity("tt5753856", "series", "Dark", 1, 2)
    private val matrix = PlaybackIdentity("tt0133093", "movie", "The Matrix")

    @Test fun `hash comes from the infohash attribute or any magnet`() {
        val feed = """<rss><channel>
            <item><title>Dark.S01E02.1080p</title><torznab:attr name="infohash" value="2E6824DFF7F62B692323AF09383054FC09DB129D"/>
              <torznab:attr name="seeders" value="12"/><torznab:attr name="size" value="1000"/></item>
            <item><title>Dark.S01E02.720p</title><link>magnet:?xt=urn:btih:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa&amp;dn=x</link></item>
            <item><title>Dark.S01E02.480p</title><torznab:attr name="magneturl" value="magnet:?xt=urn:btih:MFRGGZDFMZTWQ2LKNNWG23TPOBYXE43U&amp;tr=x"/></item>
            <item><title>Torrent file only</title><link>https://tracker.example/download/1.torrent</link></item>
        </channel></rss>"""
        val releases = Torznab.parse(feed)
        assertEquals(4, releases.size)
        // A .torrent-only result (private trackers) is kept with its link; its hash comes from the file later.
        assertEquals("", releases[3].hash)
        assertEquals("https://tracker.example/download/1.torrent", releases[3].link)
        assertEquals("2e6824dff7f62b692323af09383054fc09db129d", releases[0].hash)
        assertEquals(12, releases[0].seeders); assertEquals(1000L, releases[0].size)
        assertEquals("a".repeat(40), releases[1].hash)
        assertEquals(40, releases[2].hash.length)
    }

    @Test fun `base32 magnets convert to hex`() {
        // "abcdefghijklmnopqrst" in base32 is MFRGGZDFMZTWQ2LKNNWG23TPOBYXE43U.
        assertEquals("6162636465666768696a6b6c6d6e6f7071727374", Torznab.hashOf("magnet:?xt=urn:btih:MFRGGZDFMZTWQ2LKNNWG23TPOBYXE43U"))
        assertNull(Torznab.hashOf("magnet:?xt=urn:sha1:abc"))
    }

    @Test fun `episodes keep this show's episode and its season packs`() {
        assertTrue(Torznab.fits("Dark.S01E02.1080p.WEB", dark, null))
        assertTrue(Torznab.fits("Dark.S01.E02.Lügen.2160p", dark, null))
        assertTrue(Torznab.fits("Dark.S01.GERMAN.COMPLETE.720p", dark, null))
        assertTrue(Torznab.fits("Dark (Season 1) WEB-DLRip", dark, null))
        assertTrue(Torznab.fits("Dark S01-S03 Complete 1080p", dark, null))
        assertTrue(Torznab.fits("Dark Complete Series 1080p", dark, null))
        assertTrue(Torznab.fits("Dark 2017 S01E02 720p", dark, null))
    }

    @Test fun `episodes drop other shows, episodes and seasons`() {
        assertFalse(Torznab.fits("It Welcome to Derry S01E02 The Thing in the Dark 2160p", dark, null))
        assertFalse(Torznab.fits("Home.Before.Dark.S01E02.2160p", dark, null))
        assertFalse(Torznab.fits("The.Dark.S01E02.1080p", dark, null))
        assertFalse(Torznab.fits("Dark.Angel.S01E02.1080p", dark, null))
        assertFalse(Torznab.fits("Dark.S01E03.1080p", dark, null))
        assertFalse(Torznab.fits("Dark.S02.1080p.WEB", dark, null))
        assertFalse(Torznab.fits("Dark 2017 1080p", dark, null))
    }

    @Test fun `movies match by name and year`() {
        assertTrue(Torznab.fits("The.Matrix.1999.1080p.BluRay", matrix, 1999))
        assertFalse(Torznab.fits("The.Matrix.Reloaded.2003.1080p", matrix, 1999))
    }

    @Test fun `seasons named by a pack`() {
        assertEquals(setOf(1), Torznab.seasonsOf("Dark.S01.1080p"))
        assertEquals(setOf(1, 2, 3), Torznab.seasonsOf("Dark S01-S03 1080p"))
        assertEquals(setOf(2), Torznab.seasonsOf("Dark Season 2 720p"))
        assertEquals(emptySet<Int>(), Torznab.seasonsOf("Dark.S01E02.1080p"))
    }

    @Test fun `prowlarr keeps switched-on torrent indexers`() {
        val list = """[{"id":1,"name":"1337x","protocol":"torrent","enable":true},
            {"id":2,"name":"NZBgeek","protocol":"usenet","enable":true},
            {"id":3,"name":"EZTV","protocol":"torrent","enable":false}]"""
        assertEquals(listOf(1 to "1337x"), Torznab.prowlarrList(list))
    }

    @Test fun `addresses for each kind`() {
        assertEquals("http://192.168.1.10:9117/api/v2.0/indexers/all/results/torznab/api", TorznabIndexers.jackettAddress("http://192.168.1.10:9117/"))
        assertEquals("http://192.168.1.10:9117/api/v2.0/indexers/all/results/torznab/api", TorznabIndexers.jackettAddress("http://192.168.1.10:9117/UI/Dashboard"))
        assertEquals("https://j.example.com/api/v2.0/indexers/yts/results/torznab", TorznabIndexers.jackettAddress("https://j.example.com/api/v2.0/indexers/yts/results/torznab/"))
        assertEquals("https://p.example.com", TorznabIndexers.serverAddress("https://p.example.com/indexers"))
        assertEquals("https://comet.example/torznab/api", TorznabIndexers.address("comet.example/torznab/api"))
        assertEquals("https://x.example/api" to "abc", TorznabIndexers.splitKey("https://x.example/api?apikey=abc&t=search"))
    }

    @Test fun `links carry Jackett, Prowlarr or the add-on's logo`() {
        assertEquals(AddonBadges.JACKETT, Torznab.logoOf(TorznabIndexers.create("Jackett", "http://10.0.0.2:9117", "k", TorznabIndexers.JACKETT)))
        assertEquals(AddonBadges.PROWLARR_TORZNAB, Torznab.logoOf(TorznabIndexer("1", "1337x", "http://10.0.0.2:9696/1/api", "k", kind = TorznabIndexers.PROWLARR)))
        assertEquals(AddonBadges.COMET, Torznab.logoOf(TorznabIndexers.create("Comet", "https://comet.feels.legal/torznab/api", "")))
        assertEquals(AddonBadges.STREMTHRU, Torznab.logoOf(TorznabIndexers.create("ST", "https://stremthrufortheweebs.midnightignite.me/v0/torznab/api", "")))
        assertNull(Torznab.logoOf(TorznabIndexers.create("Other", "https://indexer.example/api", "")))
    }

    @Test fun `torznab addresses are told apart from add-ons`() {
        assertTrue(TorznabIndexers.looksLikeTorznab("https://comet.feels.legal/torznab/api"))
        assertTrue(TorznabIndexers.looksLikeTorznab("https://stremthru.example/v0/torznab/api?apikey=1"))
        assertFalse(TorznabIndexers.looksLikeTorznab("https://torrentio.strem.fun/manifest.json"))
        assertFalse(TorznabIndexers.looksLikeTorznab("https://stremthru.example/stremio/torz/abc/manifest.json"))
    }

    @Test fun `saved indexers round-trip and duplicates are skipped`() {
        val map = HashMap<String, String>()
        val config = TorznabIndexers({ map[it].orEmpty() }, { k, v -> map[k] = v })
        val one = TorznabIndexers.create("Comet", "https://comet.example/torznab/api", "")
        assertEquals(1, config.add(listOf(one)))
        assertEquals(0, config.add(listOf(one.copy(id = "other"))))
        assertEquals(listOf(one), config.load())
    }

    private val bwFeed = """<rss><channel>
        <item><title>The.Matrix.1999.2160p.UHD</title><guid>https://bw.example/download.php/1/a.torrent</guid><type>private</type>
          <link>https://jackett.example/dl/bw/?jackett_apikey=k&amp;path=xyz</link><torznab:attr name="seeders" value="9"/></item>
        <item><title>The.Matrix.1999.1080p</title><guid>https://bw.example/download.php/2/b.torrent</guid><type>private</type>
          <enclosure url="https://jackett.example/dl/bw/?jackett_apikey=k&amp;path=abc" length="5" type="application/x-bittorrent"/></item>
    </channel></rss>"""

    @Test fun `private tracker results keep their link, a digest key and the private flag`() {
        val releases = Torznab.parse(bwFeed)
        assertEquals(2, releases.size)
        assertTrue(releases.all { it.hash.isEmpty() && it.private })
        assertEquals("https://jackett.example/dl/bw/?jackett_apikey=k&path=xyz", releases[0].link)
        assertEquals("https://jackett.example/dl/bw/?jackett_apikey=k&path=abc", releases[1].link)
        // The key is a digest of the tracker address, never the address (which may hold a passkey) itself.
        assertEquals(40, releases[0].key.length)
        assertFalse(releases[0].key.contains("bw.example"))
        assertTrue(releases[0].key != releases[1].key)
    }

    @Test fun `results without a hash get it from the lookup, or are left out without one`() {
        val get: (String, String) -> String = { address, _ -> if ("t=caps" in address) "<caps/>" else bwFeed }
        val asked = ArrayList<String>()
        val hash = "b".repeat(40)
        val withLookup = Torznab(get, lookup = { wanted, _ ->
            asked += wanted.map { it.second }
            mapOf(wanted.first().first to TorrentFiles.Meta(hash, true))
        })
        val indexer = TorznabIndexers.create("BWT", "https://jackett.example/api/v2.0/indexers/bw/results/torznab/api", "k", TorznabIndexers.JACKETT)
        val found = withLookup.search(indexer, matrix, 1999, "test")
        // Best-seeded first is asked first; only the one the lookup answered is listed, with its hash.
        assertEquals("https://jackett.example/dl/bw/?jackett_apikey=k&path=xyz", asked.first())
        assertEquals(listOf(hash), found.map { it.infoHash })
        assertTrue(Torznab(get, episodesIn = { _, _, _ -> null }).search(indexer, matrix, 1999, "test").isEmpty())
    }

    @Test fun `an episode search that finds nothing falls back to the season, for private trackers' packs`() {
        val asked = ArrayList<String>()
        val pack = """<rss><channel><item><title>Dark.S01.1080p.WEB</title><torznab:attr name="infohash" value="${"d".repeat(40)}"/></item></channel></rss>"""
        val get: (String, String) -> String = { address, _ ->
            asked += address
            when { "t=caps" in address -> "<caps/>"; "&ep=" in address -> "<rss><channel></channel></rss>"; else -> pack }
        }
        val indexer = TorznabIndexers.create("TL", "http://prowlarr:9696/45/api", "k", TorznabIndexers.PROWLARR)
        val found = Torznab(get, episodesIn = { _, _, _ -> null }).search(indexer, dark, null, "test")
        assertEquals(listOf("d".repeat(40)), found.map { it.infoHash })
        assertTrue(asked.any { it.contains("t=tvsearch&q=Dark&season=1") && "&ep=" !in it })
        // Shows go without a TV category: trackers file them under their own (BwTorrents: Movies › WEB-DL).
        assertTrue(asked.filter { "t=tvsearch" in it }.none { "cat=" in it })
    }

    @Test fun `season packs are asked even when other trackers found the episode`() {
        val episode = """<rss><channel><item><title>Dark.S01E02.1080p.WEB</title><torznab:attr name="infohash" value="${"e".repeat(40)}"/></item></channel></rss>"""
        val pack = """<rss><channel><item><title>Dark.(2017).S01.2160p.WEB-DL</title><torznab:attr name="infohash" value="${"d".repeat(40)}"/></item>
            <item><title>Dark.S01E02.1080p.WEB</title><torznab:attr name="infohash" value="${"e".repeat(40)}"/></item></channel></rss>"""
        val get: (String, String) -> String = { address, _ -> when { "t=caps" in address -> "<caps/>"; "&ep=" in address -> episode; else -> pack } }
        val indexer = TorznabIndexers.create("All", "https://jackett.example/api/v2.0/indexers/all/results/torznab/api", "k", TorznabIndexers.JACKETT)
        val found = Torznab(get, episodesIn = { _, _, _ -> null }).search(indexer, dark, null, "test")
        assertEquals(setOf("e".repeat(40), "d".repeat(40)), found.map { it.infoHash }.toSet())
        assertEquals(2, found.size)
    }

    @Test fun `a season pack's size counts per episode, for the autoplay limit and sorting`() {
        val feed = """<rss><channel>
            <item><title>Dark.S01.2160p.WEB</title><size>40000000000</size><torznab:attr name="infohash" value="${"d".repeat(40)}"/></item>
            <item><title>Dark.S01E02.1080p.WEB</title><size>3000000000</size><torznab:attr name="infohash" value="${"e".repeat(40)}"/></item>
            </channel></rss>"""
        val get: (String, String) -> String = { address, _ -> if ("t=caps" in address) "<caps/>" else feed }
        val indexer = TorznabIndexers.create("TL", "http://prowlarr:9696/45/api", "k", TorznabIndexers.PROWLARR)
        val found = Torznab(get, episodesIn = { _, season, _ -> if (season == 1) 10 else null }).search(indexer, dark, null, "test").associateBy { it.infoHash }
        val pack = found.getValue("d".repeat(40))
        assertTrue(pack.seasonPack)
        assertEquals(4_000_000_000L, pack.sizeBytes)
        assertEquals(40_000_000_000L, pack.packBytes)
        val episode = found.getValue("e".repeat(40))
        assertFalse(episode.seasonPack)
        assertEquals(3_000_000_000L, episode.sizeBytes)
        // Unknown episode count: the whole size stays, as before.
        val unknown = Torznab(get, episodesIn = { _, _, _ -> null }).search(indexer, dark, null, "test").first { it.infoHash == "d".repeat(40) }
        assertFalse(unknown.seasonPack); assertEquals(40_000_000_000L, unknown.sizeBytes)
    }

    @Test fun `the id and name searches go out together, and the name's answer counts only when the id found nothing`() {
        val movie = """<rss><channel><item><title>The.Matrix.1999.1080p</title><torznab:attr name="infohash" value="${"a".repeat(40)}"/></item></channel></rss>"""
        val caps = """<caps><searching><movie-search available="yes" supportedParams="q,imdbid"/><tv-search available="yes" supportedParams="q,imdbid,season,ep"/></searching></caps>"""
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val byIdEmpty: (String, String) -> String = { address, _ ->
            asked += address
            when { "t=caps" in address -> caps; "imdbid=" in address -> "<rss><channel></channel></rss>"; else -> movie }
        }
        val indexer = TorznabIndexers.create("TL", "http://prowlarr:9696/45/api", "k", TorznabIndexers.PROWLARR)
        assertEquals(listOf("a".repeat(40)), Torznab(byIdEmpty).searchMain(indexer, matrix, 1999, "test").map { it.infoHash })
        assertTrue(asked.any { "imdbid=" in it } && asked.any { "t=search&q=" in it })
        // The id found it: the name's answer isn't used.
        val other = """<rss><channel><item><title>The.Matrix.1999.720p</title><torznab:attr name="infohash" value="${"b".repeat(40)}"/></item></channel></rss>"""
        val byIdFound: (String, String) -> String = { address, _ -> when { "t=caps" in address -> caps; "imdbid=" in address -> movie; else -> other } }
        val indexer2 = TorznabIndexers.create("TL2", "http://prowlarr:9696/46/api", "k", TorznabIndexers.PROWLARR)
        assertEquals(listOf("a".repeat(40)), Torznab(byIdFound).searchMain(indexer2, matrix, 1999, "test").map { it.infoHash })
    }

    @Test fun `answers are kept a while, a found nothing a shorter while`() {
        var clock = 0L
        val cache = ResultCache { clock }
        val release = Torznab.Release("The.Matrix.1999.1080p", "a".repeat(40), null, null, "")
        cache.put("full", listOf(release)); cache.put("empty", emptyList())
        clock = ResultCache.EMPTY_KEEP_MS + 1
        assertEquals(listOf(release), cache.get("full")); assertEquals(null, cache.get("empty"))
        clock = ResultCache.KEEP_MS + 1
        assertEquals(null, cache.get("full"))
        // A search with the cache asks the indexer only once.
        var calls = 0
        val get: (String, String) -> String = { address, _ -> if ("t=caps" in address) "<caps/>" else { calls++; """<rss><channel><item><title>The.Matrix.1999.1080p</title><torznab:attr name="infohash" value="${"a".repeat(40)}"/></item></channel></rss>""" } }
        val client = Torznab(get, cache = ResultCache())
        val indexer = TorznabIndexers.create("TL3", "http://prowlarr:9696/47/api", "k", TorznabIndexers.PROWLARR)
        repeat(2) { client.searchMain(indexer, matrix, 1999, "test") }
        assertEquals(1, calls)
    }

    @Test fun `a failed caps request is not remembered, so the next search asks again and can use the IMDb id`() {
        var capsCalls = 0
        val capsOk = """<caps><searching><movie-search available="yes" supportedParams="q,imdbid"/><tv-search available="yes" supportedParams="q,imdbid,season,ep"/></searching></caps>"""
        val movie = """<rss><channel><item><title>The.Matrix.1999.1080p</title><torznab:attr name="infohash" value="${"a".repeat(40)}"/></item></channel></rss>"""
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val get: (String, String) -> String = { address, _ ->
            asked += address
            when {
                "t=caps" in address -> { capsCalls++; if (capsCalls == 1) throw ApiException(503, "down") else capsOk }
                else -> movie
            }
        }
        val indexer = TorznabIndexers.create("CapsRetry", "http://prowlarr:9696/99/api", "k", TorznabIndexers.PROWLARR)
        val client = Torznab(get)
        // First caps fails (503): name-only search, as before.
        assertEquals(listOf("a".repeat(40)), client.searchMain(indexer, matrix, 1999, "test").map { it.infoHash })
        assertFalse(asked.any { "imdbid=" in it })
        // The failure is not kept: the next search asks for caps again and uses the IMDb id.
        assertEquals(listOf("a".repeat(40)), client.searchMain(indexer, matrix, 1999, "test").map { it.infoHash })
        assertTrue(asked.any { "imdbid=" in it })
        assertEquals(2, capsCalls)
        // A successful caps answer is kept: a third search asks no more.
        client.searchMain(indexer, matrix, 1999, "test")
        assertEquals(2, capsCalls)
    }

    @Test fun `Prowlarr marks private results on its indexer tag`() {
        val feed = """<rss><channel><item><title>Clayface.2026.1080p</title><guid>https://tl.example/download/1/a.torrent</guid>
            <prowlarrindexer id="45" type="private">TorrentLeech</prowlarrindexer>
            <link>http://prowlarr:9696/45/download?apikey=k&amp;link=x</link></item></channel></rss>"""
        val release = Torznab.parse(feed).single()
        assertTrue(release.private)
        assertEquals("TorrentLeech", release.tracker)
    }
    @Test fun `a show filed under its other name, with a bracket tag before the year, fits that name only`() {
        val show = PlaybackIdentity("tt28756872", "series", "All the Love Our Hearts Carry", 1, 3)
        val urdu = show.copy(title = "Jo Bachay Hain Sang Samait Lo")
        val release = "Jo.Bachay.Hain.Sang.Samait.Lo.(ATLOHC).(2026).S01E01-07.2160p.Multi.NF.WEB-DL.DDP.5.1.H265-DUS"
        assertTrue(Torznab.fits(release, urdu, null))
        assertFalse(Torznab.fits(release, show, null))
        // Only a tag in brackets is skipped: another word after the name is another show.
        assertFalse(Torznab.fits("Dark.Matter.S01.1080p.WEB-GRP", PlaybackIdentity("tt5753856", "series", "Dark", 1, 2), null))
        assertTrue(Torznab.fits("Dark.(DE).S01.1080p.WEB-GRP", PlaybackIdentity("tt5753856", "series", "Dark", 1, 2), null))
    }
}
