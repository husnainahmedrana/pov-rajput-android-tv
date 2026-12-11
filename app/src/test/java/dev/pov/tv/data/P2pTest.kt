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
}
