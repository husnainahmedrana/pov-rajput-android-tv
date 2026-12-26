package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlaybackSpeedTest {
    private fun loaded(s: Long) = "$s s loaded"
    private fun filled(speed: String) = "filled at $speed"

    @Test fun `a fill shows the live speed, then its own average once full, never the top-up bitrate`() {
        PlaybackSpeed.reset()
        var now = 1_000L
        PlaybackSpeed.sample(now)
        // Starting: little loaded, loading.
        assertNull(PlaybackSpeed.track(now, loading = true, loadedMs = 0))
        // Four seconds at 5 MB a second (40 Mbps).
        repeat(4) { now += 1_000; PlaybackSpeed.count(5_000_000); PlaybackSpeed.sample(now); assertNull(PlaybackSpeed.track(now, true, it * 10_000L)) }
        assertEquals("\u2193 40 Mbps · 30 s loaded", PlaybackSpeed.line(PlaybackSpeed.latest, 30, ::loaded, ::filled))
        // Full: it stops loading; the fill's average is 20 MB over 4 s.
        now += 1_000
        assertEquals(40_000_000L, PlaybackSpeed.track(now, loading = false, loadedMs = 50_000))
        assertEquals("\u2713 50 s loaded · filled at 40 Mbps", PlaybackSpeed.line(PlaybackSpeed.latest, 50, ::loaded, ::filled))
        // Topping up near full at the video's bitrate: still the fill's figure.
        now += 1_000; PlaybackSpeed.count(350_000); PlaybackSpeed.sample(now)
        assertNull(PlaybackSpeed.track(now, loading = true, loadedMs = 48_000))
        assertEquals("\u2713 48 s loaded · filled at 40 Mbps", PlaybackSpeed.line(PlaybackSpeed.latest, 48, ::loaded, ::filled))
        // A seek: little loaded again, a new fill with the live speed.
        now += 1_000; PlaybackSpeed.count(2_000_000); PlaybackSpeed.sample(now)
        assertNull(PlaybackSpeed.track(now, loading = true, loadedMs = 2_000))
        assertEquals(true, PlaybackSpeed.line(PlaybackSpeed.latest, 2, ::loaded, ::filled)!!.startsWith("\u2193 "))
    }

    @Test fun `news providers get short names`() {
        assertEquals("NH", PlaybackSpeed.shortName("Newshosting"))
        assertEquals("EW", PlaybackSpeed.shortName("Eweka"))
        assertEquals("FU", PlaybackSpeed.shortName("Frugal Usenet"))
        assertEquals("NN", PlaybackSpeed.shortName("Newsgroup Ninja"))
        assertEquals("OM", PlaybackSpeed.shortName("Omicron-Mod"))
        assertEquals("VP", PlaybackSpeed.shortName("Viper News"))
        assertEquals("BN", PlaybackSpeed.shortName("BulkNews"))
        assertEquals("BN", PlaybackSpeed.shortName("bulknews"))
        assertEquals("Som", PlaybackSpeed.shortName("somenews"))
    }

    @Test fun `a tiny or instant fill gives no speed`() {
        PlaybackSpeed.reset()
        PlaybackSpeed.track(0, loading = true, loadedMs = 0)
        PlaybackSpeed.count(200_000)
        assertNull(PlaybackSpeed.track(1_000, loading = false, loadedMs = 50_000))
        assertNull(PlaybackSpeed.line(null, null, ::loaded, ::filled))
    }
}
