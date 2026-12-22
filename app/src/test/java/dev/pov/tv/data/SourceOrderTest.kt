package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SourceOrderTest {
    private val U = SourceKinds.USENET; private val D = SourceKinds.DEBRID; private val W = SourceKinds.DIRECT
    private val identity = PlaybackIdentity("tt1375666", "movie", "Inception")
    private val hash = "a".repeat(40)
    private val asked: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    private var cached = setOf(hash)
    private val torbox = object : SourceTorBox {
        override fun cached(hashes: List<String>) = hashes.filter { it in cached }.toSet()
        override fun addMagnet(hash: String) = error("unused")
        override fun folder(kind: String, id: Long) = error("unused")
        override fun streamUrl(kind: String, folderId: Long, fileId: Long) = error("unused")
    }
    private fun torrent() = JSONObject().put("infoHash", hash).put("name", "Torrentio 1080p").put("title", "Inception.2010.1080p.BluRay")
    private fun web() = JSONObject().put("url", "https://cdn.example/a.mkv").put("name", "Pengu 1080p").put("title", "Inception.2010.1080p.WEB")
    private var streams = mapOf<String, List<JSONObject>>()
    private var given = mapOf("torrents" to setOf(D), "direct" to setOf(W))
    private var usenet: List<SourceItem> = emptyList()
    private fun nzb(height: Int) = SourceItem("Inception.2010.${height}p.nzb", "Geek", directUrl = UsenetLinks.mark("https://geek.example/get/$height"), qualityHeight = height)

    private fun resolver(order: List<String>, quality: Int = 0) = SourceResolver({ "" }, torbox, publicJson = { url ->
        val name = url.substringAfter("https://").substringBefore(".example")
        if ("/stream/" !in url) throw java.io.IOException("404")
        asked += name; JSONObject().put("streams", JSONArray(streams[name].orEmpty()))
    }, serviceOrder = { listOf("torbox") },
        configuredProviders = { given.keys.map { SourceProvider(it, it, "https://$it.example/manifest.json") } },
        indexers = { listOf(SourceResolver.IndexerSearch("indexer:geek", "Geek") { asked += "usenet"; usenet }) },
        order = { SourceOrder.Plan(order, quality) }, givenKinds = { given[it.id].orEmpty() })
    private fun titles(result: SourceResolver.SearchResult) = result.items.map { it.title.lines().first() }

    @Test fun `the first kind with links ends the search and the rest is named`() {
        usenet = listOf(nzb(1080)); streams = mapOf("torrents" to listOf(torrent()), "direct" to listOf(web()))
        val totals = mutableSetOf<Int>()
        val result = resolver(listOf(U, D, W)).search(identity) { totals += it.total; false }
        assertEquals(listOf("usenet"), asked)
        assertEquals("only the searches started are counted", setOf(1), totals)
        assertEquals(listOf(D, W), result.skippedKinds)
    }

    @Test fun `kinds are searched in the viewer's order until one has links`() {
        streams = mapOf("direct" to listOf(web()))
        val steps = mutableListOf<Boolean>()
        val result = resolver(listOf(U, D, W)).search(identity) { steps += it.finished; false }
        assertEquals(listOf("usenet", "torrents", "direct"), asked)
        assertEquals(listOf("Inception.2010.1080p.WEB"), titles(result))
        assertEquals(emptyList<String>(), result.skippedKinds)
        assertEquals("finished is only said once", 1, steps.count { it })
        asked.clear(); streams = mapOf("torrents" to listOf(torrent()), "direct" to listOf(web()))
        resolver(listOf(D, W, U)).search(identity)
        assertEquals(listOf("torrents"), asked)
    }

    @Test fun `a missing quality asks the next kind and keeps the links found`() {
        usenet = listOf(nzb(720)); streams = mapOf("torrents" to listOf(torrent()), "direct" to listOf(web()))
        val result = resolver(listOf(U, D, W), quality = 1080).search(identity)
        assertEquals(listOf("usenet", "torrents"), asked)
        assertEquals(setOf("Inception.2010.720p.nzb", "Inception.2010.1080p.BluRay"), titles(result).toSet())
        assertEquals(listOf(W), result.skippedKinds)
    }

    @Test fun `uncached torrents and links the filters hide don't count as found`() {
        cached = emptySet(); usenet = listOf(nzb(1080)); streams = mapOf("torrents" to listOf(torrent()), "direct" to listOf(web()))
        resolver(listOf(D, W, U)).search(identity)
        assertEquals(listOf("torrents", "direct"), asked)
        asked.clear()
        resolver(listOf(U, W, D)).search(identity, usable = { links -> links.filterNot { it.title.endsWith(".nzb") } })
        assertEquals(listOf("usenet", "direct"), asked)
    }

    @Test fun `an add-on with several kinds is asked once and its other links wait`() {
        given = mapOf("mixed" to setOf(U, D), "direct" to setOf(W))
        usenet = emptyList()
        val usenetLink = JSONObject().put("url", UsenetLinks.mark("https://idx.example/get/1")).put("title", "Inception.2010.1080p.mixed.nzb")
        streams = mapOf("mixed" to listOf(torrent(), usenetLink), "direct" to listOf(web()))
        val stopped = resolver(listOf(U, D, W)).search(identity)
        assertEquals(listOf("Inception.2010.1080p.mixed.nzb"), titles(stopped))
        assertEquals(listOf("Inception.2010.1080p.BluRay"), stopped.heldBack.map { it.title.lines().first() })
        assertEquals(listOf(D, W), stopped.skippedKinds)
        // Only its torrent: debrid's turn shows it without asking the add-on again, and direct isn't needed.
        asked.clear(); streams = mapOf("mixed" to listOf(torrent()), "direct" to listOf(web()))
        assertEquals(listOf("Inception.2010.1080p.BluRay"), titles(resolver(listOf(U, D, W)).search(identity)))
        assertEquals(listOf("mixed", "usenet"), asked.sorted())
    }

    @Test fun `an add-on whose kinds aren't known is asked first`() {
        given = mapOf("new" to emptySet()); streams = mapOf("new" to listOf(web()))
        assertEquals(listOf("Inception.2010.1080p.WEB"), titles(resolver(listOf(U, D, W)).search(identity)))
        assertEquals(1, asked.count { it == "new" })
    }

    @Test fun `Easynews' own search takes its own turn wherever it is put`() {
        val E = SourceOrder.EASYNEWS
        val web = SourceItem("Inception.2010.1080p.EN.mkv", "Easynews", directUrl = "https://members.easynews.com/dl/a.mkv", qualityHeight = 1080)
        fun search(order: List<String>, found: List<SourceItem>): SourceResolver.SearchResult { asked.clear()
            return SourceResolver({ "" }, torbox, publicJson = { throw java.io.IOException("404") }, serviceOrder = { emptyList() }, configuredProviders = { emptyList() },
                indexers = { listOf(SourceResolver.IndexerSearch("easynews", "Easynews", kind = E) { asked += "easynews"; found },
                    SourceResolver.IndexerSearch("indexer:geek", "Geek") { asked += "usenet"; usenet }) },
                order = { SourceOrder.Plan(order, 0) }).search(identity) }
        usenet = listOf(nzb(1080))
        // First: its links show at once although Usenet's turn is later.
        val first = search(listOf(E, U, D, W), listOf(web))
        assertEquals(listOf("easynews"), asked); assertEquals(listOf(web.title), titles(first)); assertEquals(listOf(U), first.skippedKinds)
        search(listOf(E, U, D, W), emptyList()); assertEquals(listOf("easynews", "usenet"), asked)
        val second = search(listOf(U, D, W, E), listOf(web))
        assertEquals(listOf("usenet"), asked); assertEquals(listOf(E), second.skippedKinds)
        usenet = emptyList()
        assertEquals(listOf(web.title), titles(search(listOf(U, D, W, E), listOf(web)))); assertEquals(listOf("usenet", "easynews"), asked)
    }

    @Test fun `the rest is searched together without asking the first kinds again`() {
        streams = mapOf("torrents" to listOf(torrent()), "direct" to listOf(web()))
        val result = resolver(listOf(U, D, W)).search(identity, onlyKinds = listOf(D, W))
        assertEquals(listOf("direct", "torrents"), asked.sorted())
        assertEquals(2, result.items.size)
    }

    @Test fun `a saved order always holds every kind once`() {
        val E = SourceOrder.EASYNEWS
        assertEquals(listOf(U, E, D, W), SourceOrder.parse(""))
        assertEquals(listOf(W, U, E, D), SourceOrder.parse("direct,bogus,direct"))
        // Saved before Easynews had its own place: it goes right after Usenet; moved anywhere, it stays there.
        assertEquals(listOf(D, U, E, W), SourceOrder.parse("debrid,usenet,direct"))
        listOf(listOf(E, U, D, W), listOf(U, D, E, W), listOf(D, W, U, E)).forEach { assertEquals(it, SourceOrder.parse(it.joinToString(","))) }
        // IPTV films take direct links' turn, or the last one with Direct switched off.
        assertEquals(0, SourceOrder.Plan(listOf(W, U), 0).turn(SourceKinds.IPTV))
        assertEquals(1, SourceOrder.Plan(listOf(U, D), 0).turn(SourceKinds.IPTV))
    }

    @Test fun `an older version's Usenet Fallback carries over until it is changed here`() {
        fun carried(vararg saved: Pair<String, String>) = mapOf(*saved).let { values -> SourceOrder.carriedOver { values[it].orEmpty() } }
        val old = arrayOf(UsenetSearch.FALLBACK_ONLY to "true", UsenetSearch.FALLBACK_QUALITY to "1080")
        val values = carried(*old)
        assertEquals("true", values[SourceOrder.ON]); assertEquals("1080", values[SourceOrder.QUALITY])
        assertEquals(listOf(D, W, SourceOrder.EASYNEWS, U), SourceOrder.parse(values.getValue(SourceOrder.ORDER)))
        assertEquals("0", carried(old[0])[SourceOrder.QUALITY])
        // It was off, or Source Fallback has been set (also when switched off): nothing is carried over.
        assertEquals(emptyMap<String, String>(), carried(UsenetSearch.FALLBACK_ONLY to "false"))
        assertEquals(emptyMap<String, String>(), carried(*old, SourceOrder.ON to "false"))
    }

    @Test fun `what an add-on gives is learnt across titles`() {
        val store = SourceKindsStore(RuntimeEnvironment.getApplication())
        assertEquals(emptySet<String>(), store.given("learn-p"))
        store.remember("learn-p", "tt1", setOf(U)); store.remember("learn-p", "tt2", setOf(D))
        assertEquals(setOf(U, D), store.given("learn-p"))
    }
}
