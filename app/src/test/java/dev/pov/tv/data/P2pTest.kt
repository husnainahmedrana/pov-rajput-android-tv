package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class P2pTest {
    private fun torrent(name: String, seeders: Int?, cached: Boolean = false) =
        SourceItem(name, "Torrentio", infoHash = "a".repeat(39) + name.last().code.rem(10), seeders = seeders, cached = cached)

    @Test fun readsSeedersFromAddonText() {
        assertEquals(123, Seeders.parse("Torrentio\n👤 123 💾 2.1 GB ⚙️ ThePirateBay"))
        assertEquals(1520, Seeders.parse("👤 1,520"))
        assertEquals(42, Seeders.parse("Seeders: 42 · 1080p"))
        assertEquals(7, Seeders.parse("seeds 7"))
        assertNull(Seeders.parse("Movie.2024.1080p.WEB-DL"))
    }

    @Test fun p2pOrderKeepsReadyLinksFirstThenMostSeeders() {
        val ready = torrent("ready1", 1, cached = true)
        val direct = SourceItem("direct", "Add-on", directUrl = "https://example.com/v.mkv")
        val few = torrent("few2", 3); val many = torrent("many3", 900); val unknown = torrent("unknown4", null)
        val ordered = P2p.bySeeders(listOf(few, ready, unknown, direct, many)) { it.cached || it.directUrl.isNotEmpty() }
        assertEquals(listOf(ready, direct, many, few, unknown), ordered)
    }

    @Test fun recognisesSavedP2pAddresses() {
        val hash = "e75a1a6b922815d64cfa9b8904208d3a85143495"
        val found = P2pEngine.ADDRESS.find("http://127.0.0.1:43221/s/abc123/$hash/2/Movie.2024.1080p.mkv")!!.destructured
        assertEquals(Triple(hash, "2", "Movie.2024.1080p.mkv"), Triple(found.component1(), found.component2(), found.component3()))
        assertNull(P2pEngine.ADDRESS.find("https://real-debrid.com/d/ABC/$hash/2/x.mkv"))
    }

    @Test fun startEstimateCountsDownAndWarnsWhenStuck() {
        var clock = 0L
        val estimate = P2pEngine.StartEstimate { clock }
        estimate.update(P2pEngine.Stats(0, 0, 0, known = 5))
        assertEquals("Connecting to the swarm…", estimate.headline)
        estimate.update(P2pEngine.Stats(10, 8, 2_000_000, startReady = 2_000_000, startTarget = 10_000_000))
        assertEquals("Starting in about 4 s", estimate.headline); assertEquals(20, estimate.percent)
        // The player moves to another spot: the bar never goes back.
        estimate.update(P2pEngine.Stats(10, 8, 2_000_000, startReady = 0, startTarget = 10_000_000)); assertEquals(20, estimate.percent)
        clock = 25_000
        estimate.update(P2pEngine.Stats(10, 8, 0, startReady = 0, startTarget = 10_000_000))
        assertEquals("Few peers are sending. A link with more seeders may start faster.", estimate.hint)
        estimate.update(P2pEngine.Stats(10, 8, 2_000_000, startReady = 10_000_000, startTarget = 10_000_000))
        assertEquals("Starting…", estimate.headline); assertNull(estimate.hint)
    }
}
