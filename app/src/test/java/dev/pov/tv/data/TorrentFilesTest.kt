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

    @Test fun `a locally removed Prowlarr indexer is not added back by the next sync`() {
        val server = "http://prowlarr:9696"
        val kept = prowlarr(1, server = server)
        val entry = ProwlarrSync.removedId(server, prowlarr(2, server = server).url, "k")
        val live = listOf(prowlarr(1).copy(id = "fresh-1"), prowlarr(2).copy(id = "fresh-2"))
        val (merged, added, removed) = ProwlarrSync.merge(listOf(kept), server, "k", live, setOf(entry))
        assertEquals(0, added); assertEquals(0, removed); assertEquals(listOf(kept), merged)
        // If a sync already racing the removal put it back, the next sync drops it again.
        val (mergedAgain, addedAgain, removedAgain) =
            ProwlarrSync.merge(listOf(kept, prowlarr(2, server = server)), server, "k", live, setOf(entry))
        assertEquals(0, addedAgain); assertEquals(1, removedAgain); assertEquals(listOf(kept), mergedAgain)
        // The same address under a different key is a different identity: not suppressed.
        val otherKey = ProwlarrSync.merge(listOf(kept), server, "k", live,
            setOf(ProwlarrSync.removedId(server, prowlarr(2, server = server).url, "other")))
        assertEquals(1, otherKey.second)
    }

    @Test fun `a remembered removal keeps only digests, and adding the indexer again clears it`() {
        // TorznabIndexers.save/load need Android's org.json (unavailable in unit tests), so the explicit
        // re-add clearing is exercised through clearRemoved, the call TorznabIndexers.add makes for it.
        val map = mutableMapOf<String, String>()
        val get: (String) -> String = { map[it].orEmpty() }
        val put: (String, String) -> Unit = { k, v -> map[k] = v }
        val two = prowlarr(2, key = "topsecret")
        ProwlarrSync.rememberRemoved(get, put, two)
        val entry = ProwlarrSync.removedKeys(get).single()
        assertFalse(entry.contains("topsecret")); assertFalse(entry.contains(two.url))
        assertTrue(map.values.none { it.contains("topsecret") || it.contains(two.url) })
        val parts = entry.split('\t'); assertEquals(3, parts.size)
        assertTrue(parts[1].matches(Regex("[0-9a-f]{64}"))); assertTrue(parts[2].matches(Regex("[0-9a-f]{64}")))
        ProwlarrSync.clearRemoved(get, put, listOf(two.copy(id = "again"))) // the viewer adds it again
        assertTrue(ProwlarrSync.removedKeys(get).isEmpty())
    }

    @Test fun `a whole batch removed together stays removed at the next sync`() {
        val map = HashMap<String, String>(); val get = { key: String -> map[key].orEmpty() }
        val live = (1..20).map { TorznabIndexer("p$it", "Indexer $it", "http://prowlarr:9696/$it/api", "topsecret", kind = TorznabIndexers.PROWLARR) }
        val gone = live.drop(2)
        ProwlarrSync.rememberRemoved(get, { key, value -> map[key] = value }, gone)
        assertEquals(18, ProwlarrSync.removedKeys(get).size)
        val (kept, added, removed) = ProwlarrSync.merge(live.take(2), "http://prowlarr:9696", "topsecret", live, ProwlarrSync.removedKeys(get))
        assertEquals(live.take(2), kept); assertEquals(0, added); assertEquals(0, removed)
    }

    @Test fun `only indexers taken from a Prowlarr server are remembered as removed`() {
        val map = mutableMapOf<String, String>()
        val get: (String) -> String = { map[it].orEmpty() }
        val put: (String, String) -> Unit = { k, v -> map[k] = v }
        ProwlarrSync.rememberRemoved(get, put,
            TorznabIndexer("j", "Jackett", "http://jackett:9117/api/v2.0/indexers/all/results/torznab/api", "x", kind = TorznabIndexers.JACKETT))
        assertTrue(ProwlarrSync.removedKeys(get).isEmpty())
    }

    @Test fun `a remembered removal is forgotten once Prowlarr no longer lists that indexer`() {
        val server = "http://prowlarr:9696"
        val gone = ProwlarrSync.removedId(server, prowlarr(2, server = server).url, "k")
        val stillListed = ProwlarrSync.removedId(server, prowlarr(1, server = server).url, "k")
        val otherServer = ProwlarrSync.removedId("http://other:9696", prowlarr(2, server = "http://other:9696").url, "k")
        val keys = setOf(gone, stillListed, otherServer)
        assertEquals(setOf(stillListed, otherServer), ProwlarrSync.pruneRemoved(keys, server, "k", listOf(prowlarr(1, server = server))))
    }

    @Test fun `pruning one key group does not forget another key's removal on the same server`() {
        // Grade regression: one Prowlarr server saved under two keys (blank and "secret") syncs as two groups.
        // Removing an indexer from the blank-key set must stick across syncs in either group order: the secret
        // group's prune must not forget the blank-key removal while Prowlarr still lists that indexer.
        val server = "http://prowlarr:9696"
        fun saved(id: Int, key: String) = prowlarr(id, server = server, key = key).copy(id = "saved-$key-$id")
        fun live(id: Int, key: String) = prowlarr(id, server = server, key = key).copy(id = "fresh-$key-$id")
        val blankLive = listOf(live(1, ""), live(2, ""))
        val secretLive = listOf(live(1, "secret"), live(2, "secret"))
        for (groups in listOf(listOf("" to blankLive, "secret" to secretLive), listOf("secret" to secretLive, "" to blankLive))) {
            var savedList = listOf(saved(1, ""), saved(1, "secret"), saved(2, "secret")) // blank-key 2 was removed
            var remembered = setOf(ProwlarrSync.removedId(server, prowlarr(2, server = server, key = "").url, ""))
            repeat(2) { // two sync cycles, sync() loop order per group: merge, then prune, remembered carried forward
                for ((key, liveList) in groups) {
                    val (merged, _, _) = ProwlarrSync.merge(savedList, server, key, liveList, remembered)
                    savedList = merged
                    remembered = ProwlarrSync.pruneRemoved(remembered, server, key, liveList)
                }
            }
            assertTrue(savedList.none { it.url == prowlarr(2, server = server).url && it.apiKey.isEmpty() })
            assertEquals(3, savedList.size)
            assertEquals(1, remembered.size) // still listed by Prowlarr, so the blank-key removal is still remembered
        }
        // And this key's own prune still forgets it once this key's answer no longer lists it.
        val entry = ProwlarrSync.removedId(server, prowlarr(2, server = server, key = "").url, "")
        val secretEntry = ProwlarrSync.removedId(server, prowlarr(2, server = server, key = "secret").url, "secret")
        assertEquals(setOf(secretEntry), ProwlarrSync.pruneRemoved(setOf(entry, secretEntry), server, "", listOf(live(1, ""))))
    }
}
