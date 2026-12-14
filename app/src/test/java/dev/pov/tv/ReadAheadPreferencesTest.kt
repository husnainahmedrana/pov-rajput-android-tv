package dev.pov.tv

import androidx.media3.exoplayer.DefaultLoadControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReadAheadPreferencesTest {
    private val mb = 1024L * 1024

    @Test fun `the buffer stays within half the heap`() {
        assertEquals((384 * mb / 2).toInt(), ReadAheadPreferences.budgetBytes(384 * mb, ReadAhead.MAXIMUM))
        assertEquals(300_000_000, ReadAheadPreferences.budgetBytes(2048 * mb, ReadAhead.LONG))
    }

    @Test fun `a small heap never gets less than the player's normal video buffer`() {
        assertEquals(DefaultLoadControl.DEFAULT_VIDEO_BUFFER_SIZE, ReadAheadPreferences.budgetBytes(192 * mb, ReadAhead.LONG))
        // Usenet: a quarter of the heap, below the player's 131 MB default; never under 24 MB.
        assertEquals((384 * mb / 4).toInt(), ReadAheadPreferences.usenetBudgetBytes(384 * mb, 50))
        assertEquals(50_000_000, ReadAheadPreferences.usenetBudgetBytes(384 * mb, 20))
        assertEquals((24 * mb).toInt(), ReadAheadPreferences.usenetBudgetBytes(64 * mb, 50))
    }

    @Test fun `only an eligible TV progressive file retains three seconds`() {
        // TV, progressive HTTP file, LONG/MAXIMUM, not Usenet: 3 s instead of 10 s (TV-012).
        assertEquals(10_000, ReadAheadPreferences.retainedBackBufferMs(false, ReadAhead.LONG, true))
        assertEquals(3_000, ReadAheadPreferences.retainedBackBufferMs(false, ReadAhead.MAXIMUM, true))
        // Usenet, STANDARD, and every non-eligible route (phone, live, adaptive) keep 10 s.
        assertEquals(10_000, ReadAheadPreferences.retainedBackBufferMs(true, ReadAhead.LONG, true))
        assertEquals(10_000, ReadAheadPreferences.retainedBackBufferMs(false, ReadAhead.STANDARD, true))
        assertEquals(10_000, ReadAheadPreferences.retainedBackBufferMs(false, ReadAhead.LONG, false))
        assertEquals(ReadAheadPreferences.BACK_BUFFER_MS, ReadAheadPreferences.retainedBackBufferMs(true, ReadAhead.MAXIMUM, false))
    }

    @Test fun `only a positively verified http scheme counts as HTTP`() {
        assertTrue(ReadAheadPreferences.isHttpUrl("http://cdn.example/movie.mkv"))
        assertTrue(ReadAheadPreferences.isHttpUrl("HTTPS://cdn.example/movie.mkv"))
        assertFalse(ReadAheadPreferences.isHttpUrl("ftp://cdn.example/movie.mkv"))
        assertFalse(ReadAheadPreferences.isHttpUrl("//cdn.example/movie.mkv"))
        assertFalse(ReadAheadPreferences.isHttpUrl("movie.mkv"))
    }

    @Test fun `adaptive manifest URLs are not progressive files`() {
        assertTrue(ReadAheadPreferences.isAdaptiveStreamingUrl("https://cdn.example/master.m3u8?token=1"))
        assertTrue(ReadAheadPreferences.isAdaptiveStreamingUrl("https://cdn.example/video.MPD#t=10"))
        assertFalse(ReadAheadPreferences.isAdaptiveStreamingUrl("https://cdn.example/movie.mkv"))
        assertFalse(ReadAheadPreferences.isAdaptiveStreamingUrl("https://cdn.example/movie.mp4?next=.m3u8"))
    }
}
