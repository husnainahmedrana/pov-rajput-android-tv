package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MagnetsTest {
    @Test fun `a download names public trackers and the add-on's own, but never one with a passkey`() {
        val magnet = Magnets.download("c".repeat(40), listOf("udp://tracker.example:80/announce", "https://private.example/SECRET/announce",
            "https://private.example/announce?passkey=SECRET", "udp://tracker.opentrackr.org:1337/announce"))
        assertTrue(magnet.startsWith("magnet:?xt=urn:btih:${"c".repeat(40)}&tr=udp%3A%2F%2Ftracker.example%3A80%2Fannounce&tr="))
        assertFalse("SECRET" in magnet)
        assertEquals(Magnets.PUBLIC.size + 1, Regex("&tr=").findAll(magnet).count())
    }

    @Test fun `a private tracker's torrent is not told to public trackers`() {
        val hash = "d".repeat(40)
        TorrentFiles.markPrivate(hash)
        assertEquals("magnet:?xt=urn:btih:$hash", Magnets.download(hash, listOf("udp://tracker.example:80/announce")))
    }
}
