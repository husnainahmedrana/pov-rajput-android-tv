package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TorrentioHintsTest {
    private val a = "a".repeat(40); private val b = "b".repeat(40)
    private fun stream(name: String, hash: String, service: String = "debridlink") =
        """{"name":"$name\n1080p","url":"https://torrentio.strem.fun/resolve/$service/key_1-2/$hash/null/0/Movie.mkv"}"""

    @Test fun `only the torrents marked cached on that service count`() {
        val payload = JSONObject("""{"streams":[${stream("[DL+] Torrentio", a.uppercase())},${stream("[DL download] Torrentio", b)},
            ${stream("[RD+] Torrentio", b, "realdebrid")},{"name":"Torrentio\nDL error","url":"https://torrentio.strem.fun/videos/failed_access_v3.mp4"}]}""")
        assertEquals(setOf(a), TorrentioHints.parse("debridlink", payload))
        assertEquals(setOf(b), TorrentioHints.parse("realdebrid", payload))
        assertTrue(TorrentioHints.parse("alldebrid", payload).isEmpty())
    }

    @Test fun `an episode is asked once and then remembered for a while`() {
        val asked = mutableListOf<String>()
        val episode = PlaybackIdentity("tt7654321", "series", "Show", 2, 5)
        fun ask(at: Long) = TorrentioHints.marked("https://torrentio.example.org/sort=size", "debridlink", "key_1-2", episode, at) { asked += it; JSONObject("""{"streams":[${stream("[DL+] Torrentio", a)}]}""") }
        assertEquals(setOf(a), ask(1_000)); assertEquals(setOf(a), ask(60_000))
        assertEquals(listOf("https://torrentio.example.org/sort=size%7Cdebridlink=key_1-2/stream/series/tt7654321:2:5.json"), asked)
        ask(60 * 60_000); assertEquals(2, asked.size)
    }

    @Test fun `the viewer's own Torrentio is asked, with its settings and only this key`() {
        fun address(from: String) = TorrentioHints.address(from, "realdebrid", "KEY")
        assertEquals("https://torrentio.example.org/realdebrid=KEY", address("https://torrentio.example.org"))
        assertEquals("https://torrentio.example.org/providers=yts,eztv%7Csort=size%7Crealdebrid=KEY",
            address("https://torrentio.example.org/providers=yts,eztv%7Csort=size%7Cdebridoptions=nocatalog%7Ctorbox=OTHER"))
        assertEquals(setOf("torbox"), TorrentioHints.held("https://torrentio.example.org/sort=size|torbox=OTHER"))
        assertTrue(TorrentioHints.held("https://torrentio.example.org/sort=size").isEmpty())
    }

    @Test fun `an add-on only named Torrentio never gets the key`() {
        fun at(address: String) = TorrentioHints.isTorrentio(SourceProvider("1", "Torrentio", address))
        assertTrue(at("https://torrentio.strem.fun/sort=size")); assertTrue(!at("https://addon.example.org"))
    }

    @Test fun `every service it helps is one without a cache check`() =
        assertTrue(LinkDebrids.CHECK_ON_PLAY.containsAll(TorrentioHints.SERVICES))
}
