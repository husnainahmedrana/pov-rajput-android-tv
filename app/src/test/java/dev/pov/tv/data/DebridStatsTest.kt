package dev.pov.tv.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class DebridStatsTest {
    private var wall = 100L * 24 * 60 * 60 * 1000
    private var ticks = 1_000_000L

    @Before fun setUp() {
        DebridStats.file = null; DebridStats.now = { wall }; DebridStats.clock = { ticks }
        DebridStats.reset()
    }

    @After fun tearDown() { DebridStats.reset(); DebridStats.now = System::currentTimeMillis }

    @Test fun `a start counts its time to the picture, its speed and the time watched`() {
        DebridStats.beginPlay("torbox", pressedAt = ticks - 2_000)
        ticks += 1_000; DebridStats.speed(40_000_000); DebridStats.speed(60_000_000)
        DebridStats.picture()
        DebridStats.playing(true); ticks += 60_000; DebridStats.playing(false)
        DebridStats.endPlay()
        val torbox = DebridStats.services().single()
        assertEquals(1, torbox.plays); assertEquals(0, torbox.failed)
        assertEquals(3_000L, torbox.startMs); assertEquals(3_000L, torbox.fastestStartMs)
        assertEquals(50_000_000L, torbox.bitsPerSecond); assertEquals(60_000_000L, torbox.bestBitsPerSecond)
        assertEquals(60_000L, torbox.watchMs); assertEquals(100, torbox.worked)
    }

    @Test fun `failures count once by reason and a long wait without a picture is too slow`() {
        DebridStats.beginPlay("realdebrid"); DebridStats.failedStart(DebridStats.Reason.DEAD); DebridStats.failedStart(DebridStats.Reason.SERVICE)
        DebridStats.endPlay()
        DebridStats.beginPlay("realdebrid"); ticks += DebridStats.SLOW_MS; DebridStats.endPlay()
        // Backed out quickly: not counted at all.
        DebridStats.beginPlay("realdebrid"); ticks += 2_000; DebridStats.endPlay()
        DebridStats.failedBeforePlay("realdebrid", DebridStats.Reason.NOT_CACHED)
        val rd = DebridStats.services().single()
        assertEquals(0, rd.plays)
        assertEquals(listOf(1, 1, 0, 1), rd.failures.toList())
    }

    @Test fun `cache checks give the hit rate and the API's time, failures apart`() {
        DebridStats.cacheCheck("alldebrid", checked = 40, cached = 10, ms = 300, failed = false)
        DebridStats.cacheCheck("alldebrid", checked = 60, cached = 30, ms = 500, failed = false)
        DebridStats.cacheCheck("alldebrid", checked = 50, cached = 0, ms = 8_000, failed = true)
        val ad = DebridStats.services().single()
        assertEquals(40, ad.hitRate); assertEquals(400L, ad.apiMs); assertEquals(33, ad.apiFailedRate)
    }

    @Test fun `links that aren't debrid are not counted, and periods leave older days out`() {
        DebridStats.beginPlay(null); DebridStats.picture(); DebridStats.endPlay()
        DebridStats.beginPlay("p2p"); DebridStats.picture(); DebridStats.endPlay()
        DebridStats.failedBeforePlay("torbox", DebridStats.Reason.SERVICE)
        wall += 10L * 24 * 60 * 60 * 1000
        assertEquals(1, DebridStats.services(null).single().failed)
        assertEquals(0, DebridStats.services(7).size)
    }

    @Test fun `errors are sorted into reasons`() {
        assertEquals(DebridStats.Reason.SLOW, DebridStats.reasonOf(java.net.SocketTimeoutException()))
        assertEquals(DebridStats.Reason.DEAD, DebridStats.reasonOf(ApiException(404, "gone")))
        assertEquals(DebridStats.Reason.NOT_CACHED, DebridStats.reasonOf(IllegalStateException("This torrent is not cached")))
        assertEquals(DebridStats.Reason.DEAD, DebridStats.reasonOf(IllegalStateException("File removed by host")))
        assertEquals(DebridStats.Reason.SERVICE, DebridStats.reasonOf(java.io.IOException("Connection reset")))
    }
}
