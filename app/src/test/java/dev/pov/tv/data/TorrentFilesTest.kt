package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class TorrentFilesTest {
    private fun sha1(text: String) = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.ISO_8859_1)).joinToString("") { "%02x".format(it) }
    private val pieces = "p".repeat(20)

    @Test fun `the info hash is the SHA-1 of the info dictionary exactly as stored, with the private flag`() {
        val info = "d5:filesld6:lengthi5e4:pathl5:a.mkveee4:name3:dir12:piece lengthi16384e6:pieces20:${pieces}7:privatei1ee"
        val announce = "https://bw.example/announce?pk=SECRET"
        val torrent = "d8:announce${announce.length}:${announce}7:comment3:hey4:info${info}e"
        val meta = TorrentFiles.infoOf(torrent.toByteArray(Charsets.ISO_8859_1))!!
        assertEquals(sha1(info), meta.hash)
        assertTrue(meta.private)
    }

    @Test fun `a public torrent is not private, and junk is no torrent`() {
        val info = "d6:lengthi5e4:name5:a.mkv12:piece lengthi16384e6:pieces20:${pieces}e"
        val meta = TorrentFiles.infoOf("d4:info${info}e".toByteArray(Charsets.ISO_8859_1))!!
        assertEquals(sha1(info), meta.hash)
        assertFalse(meta.private)
        assertNull(TorrentFiles.infoOf("<html>login</html>".toByteArray()))
        assertNull(TorrentFiles.infoOf("d4:infoi3ee".toByteArray()))
        assertNull(TorrentFiles.infoOf(ByteArray(0)))
    }

    @Test fun `each result's file is fetched once, then its hash is remembered`() {
        val info = "d6:lengthi7e4:name5:b.mkv12:piece lengthi16384e6:pieces20:${pieces}7:privatei1ee"
        var fetches = 0
        val fetch: (String, String) -> ByteArray = { _, _ -> fetches++; "d4:info${info}e".toByteArray(Charsets.ISO_8859_1) }
        val key = "key-" + System.nanoTime()
        val first = TorrentFiles.find(listOf(key to "https://jackett.example/dl/1"), "test", fetch)
        val second = TorrentFiles.find(listOf(key to "https://jackett.example/dl/1"), "test", fetch)
        assertEquals(sha1(info), first[key]?.hash)
        assertEquals(sha1(info), second[key]?.hash)
        assertEquals(1, fetches)
        assertTrue(TorrentFiles.isPrivate(sha1(info)))
    }

    @Test fun `a redirect to a magnet gives its hash, and a failed link is not asked again at once`() {
        val magnetKey = "magnet-" + System.nanoTime()
        val got = TorrentFiles.find(listOf(magnetKey to "https://x/dl"), "test") { _, _ -> "magnet:?xt=urn:btih:${"c".repeat(40)}".toByteArray() }
        assertEquals("c".repeat(40), got[magnetKey]?.hash)
        var tries = 0
        val badKey = "bad-" + System.nanoTime()
        repeat(2) { TorrentFiles.find(listOf(badKey to "https://x/dl"), "test") { _, _ -> tries++; throw ApiException(500, "down") } }
        assertEquals(1, tries)
    }

    @Test fun `at most a few unknown files are fetched per search`() {
        var fetches = 0
        val wanted = (1..40).map { "many-${System.nanoTime()}-$it" to "https://x/dl/$it" }
        TorrentFiles.find(wanted, "test") { _, _ -> synchronized(this) { fetches++ }; "nope".toByteArray() }
        assertEquals(TorrentFiles.PER_SEARCH, fetches)
    }

    private fun prowlarr(id: Int, server: String = "http://prowlarr:9696", key: String = "k") =
        TorznabIndexer("id-$server-$id", "Indexer $id", "$server/$id/api", key, kind = TorznabIndexers.PROWLARR)

    @Test fun `Prowlarr sync adds new indexers, removes deleted ones and keeps the viewer's choices`() {
        val kept = prowlarr(1).copy(enabled = false, priority = 3, name = "Renamed")
        val gone = prowlarr(2)
        val jackett = TorznabIndexer("j", "Jackett", "http://jackett:9117/api/v2.0/indexers/all/results/torznab/api", "x", kind = TorznabIndexers.JACKETT)
        val otherServer = prowlarr(2, server = "http://other:9696")
        val live = listOf(prowlarr(1).copy(id = "fresh-1"), prowlarr(5).copy(id = "fresh-5"))
        val (merged, added, removed) = ProwlarrSync.merge(listOf(kept, gone, jackett, otherServer), "http://prowlarr:9696", "k", live)
        assertEquals(1, added); assertEquals(1, removed)
        assertEquals(listOf("id-http://prowlarr:9696-1", "j", "id-http://other:9696-2", "fresh-5"), merged.map { it.id })
        // The one already there keeps its switch, priority and name.
        assertEquals(kept, merged.first())
    }

    @Test fun `an empty answer from Prowlarr removes nothing`() {
        val saved = listOf(prowlarr(1), prowlarr(2))
        val (merged, added, removed) = ProwlarrSync.merge(saved, "http://prowlarr:9696", "k", emptyList())
        assertEquals(saved, merged); assertEquals(0, added); assertEquals(0, removed)
    }

    @Test fun `only indexers taken from Prowlarr name a server`() {
        assertEquals("http://prowlarr:9696", ProwlarrSync.serverOf(prowlarr(12)))
        assertEquals("https://home.example/prowlarr", ProwlarrSync.serverOf(prowlarr(3, server = "https://home.example/prowlarr")))
        assertNull(ProwlarrSync.serverOf(TorznabIndexer("t", "Comet", "https://comet.example/torznab/api", "")))
        assertNull(ProwlarrSync.serverOf(TorznabIndexer("p", "Odd", "http://prowlarr:9696/api", "k", kind = TorznabIndexers.PROWLARR)))
    }
}
