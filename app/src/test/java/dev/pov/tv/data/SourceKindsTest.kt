package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SourceKindsTest {
    private val cloud = object : SourceTorBox {
        override fun cached(hashes: List<String>): Set<String> = emptySet()
        override fun addMagnet(hash: String): Long = error("unused")
        override fun folder(kind: String, id: Long): CloudFolder = error("unused")
        override fun streamUrl(kind: String, folderId: Long, fileId: Long): String = error("unused")
    }
    private val hash = "a".repeat(40)

    @Test fun `links are sorted into debrid, Usenet and direct`() {
        assertEquals(SourceKinds.DEBRID, SourceKinds.of(SourceItem("t", "Torrentio", infoHash = hash)))
        assertEquals(SourceKinds.DEBRID, SourceKinds.of(SourceItem("t", "Torrentio", directUrl = "https://x.example/a.mkv", servedBy = "realdebrid", addonCached = true)))
        assertEquals(SourceKinds.USENET, SourceKinds.of(SourceItem("t", "Geek", directUrl = UsenetLinks.mark("https://idx.example/get/1"))))
        assertEquals(SourceKinds.USENET, SourceKinds.of(SourceItem("t", "AIOStreams", directUrl = "https://aio.example/a", usenet = true, servedBy = "torbox")))
        assertEquals(SourceKinds.DIRECT, SourceKinds.of(SourceItem("t", "PenguPlay", directUrl = "https://cdn.example/a.mp4")))
    }

    @Test fun `a kind switched off is left out of the search results`() {
        val streams = JSONArray()
            .put(JSONObject().put("infoHash", hash).put("title", "Torrent"))
            .put(JSONObject().put("url", "https://cdn.example/direct.mp4").put("title", "Direct"))
        fun search(off: Set<String>) = SourceResolver({ error("legacy") }, cloud, { url ->
            if (url.contains("/stream/")) JSONObject().put("streams", streams) else throw java.io.IOException("404")
        }, serviceOrder = { emptyList() }, configuredProviders = { listOf(SourceProvider("a", "Alpha", "https://alpha.example")) },
            kindOn = { it !in off }).search(PlaybackIdentity("tt1234567", "movie", "Example")).items.map { it.title }.sorted()
        assertEquals(listOf("Direct", "Torrent"), search(emptySet()))
        assertEquals(listOf("Direct"), search(setOf(SourceKinds.DEBRID)))
        assertEquals(listOf("Torrent"), search(setOf(SourceKinds.DIRECT)))
        assertEquals(emptyList<String>(), search(SourceKinds.ALL.toSet()))
    }

    @Test fun `an add-on that only gave a kind now off is not asked`() {
        val asked: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())  // add-ons are asked on parallel threads
        val seen: MutableMap<String, Set<String>> = java.util.concurrent.ConcurrentHashMap()
        val providers = listOf(SourceProvider("t", "Torrents", "https://torrents.example"), SourceProvider("d", "Direct", "https://direct.example"))
        fun search(off: Set<String>) = SourceResolver({ error("legacy") }, cloud, { url ->
            asked += url.substringBefore("/stream/")
            when {
                url.startsWith("https://torrents.example/stream/") -> JSONObject().put("streams", JSONArray().put(JSONObject().put("infoHash", hash).put("title", "Torrent")))
                url.startsWith("https://direct.example/stream/") -> JSONObject().put("streams", JSONArray().put(JSONObject().put("url", "https://cdn.example/d.mp4").put("title", "Direct")))
                else -> throw java.io.IOException("404")
            }
        }, serviceOrder = { emptyList() }, configuredProviders = { providers }, kindOn = { it !in off },
            seenKinds = { seen[it.id] }, rememberKinds = { provider, kinds -> seen[provider.id] = kinds })
            .search(PlaybackIdentity("tt1234567", "movie", "Example")).items.map { it.title }
        // Not seen yet: both are asked once, even with Debrid off, and what each gives is remembered.
        assertEquals(listOf("Direct"), search(setOf(SourceKinds.DEBRID)))
        assertEquals(setOf("https://torrents.example", "https://direct.example"), asked.toSet())
        assertEquals(setOf(SourceKinds.DEBRID), seen["t"])
        // Now known: the torrent add-on is skipped while Debrid is off, and asked again once it is back on.
        asked.clear()
        assertEquals(listOf("Direct"), search(setOf(SourceKinds.DEBRID)))
        assertEquals(listOf("https://direct.example"), asked)
        asked.clear()
        assertEquals(setOf("Direct", "Torrent"), search(emptySet()).toSet())
        assertEquals(setOf("https://torrents.example", "https://direct.example"), asked.toSet())
    }

    @Test fun `IPTV links aren't direct links, Direct off keeps them and an IPTV source once seen as direct is still asked`() {
        assertEquals(SourceKinds.IPTV, SourceKinds.of(SourceItem("t", "IPTV · Home", directUrl = "http://iptv.example/movie/u/p/1.mkv", providerId = "iptv-abc")))
        val iptv = SourceProvider("iptv-abc", "IPTV · Home", IptvAccounts.address("abc"))
        val asked: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        val found = SourceResolver({ error("legacy") }, cloud, { url ->
            asked += url
            JSONObject().put("streams", JSONArray().put(JSONObject().put("url", "http://iptv.example/movie/u/p/1.mkv").put("title", "Clayface (2026).mkv")))
        }, serviceOrder = { emptyList() }, configuredProviders = { listOf(iptv) }, kindOn = { it != SourceKinds.DIRECT },
            seenKinds = { setOf(SourceKinds.DIRECT) })
            .search(PlaybackIdentity("tt1234567", "movie", "Example")).items.map { it.title }
        assertEquals(listOf("Clayface (2026).mkv"), found)
        assertEquals(1, asked.size)
    }

    @Test fun `every kind off says so, instead of saying the sources couldn't be reached`() {
        val error = runCatching {
            SourceResolver({ error("legacy") }, cloud, { error("not asked") }, serviceOrder = { emptyList() },
                configuredProviders = { listOf(SourceProvider("t", "Torrents", "https://torrents.example")) },
                kindOn = { false }, seenKinds = { setOf(SourceKinds.DEBRID) }).search(PlaybackIdentity("tt1234567", "movie", "Example"))
        }.exceptionOrNull()
        assertEquals(true, error?.message?.contains("Link types"))
    }
}
