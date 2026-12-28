package dev.pov.tv

import androidx.media3.extractor.IndexSeekMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuiltInSeekPreviewsTest {
    @Test fun theRowAsksForTheChosenSpotFirst() {
        assertEquals(listOf(60_000L, 70_000L, 50_000L, 80_000L, 40_000L), SeekFilmStrip.spots(60_000, 10_000, 7_200_000, 2))
        // Nothing before the start or past the end.
        assertEquals(listOf(0L, 10_000L, 20_000L), SeekFilmStrip.spots(0, 10_000, 7_200_000, 2))
        assertEquals(3, SeekFilmStrip.visible(1920f, 336f, 18f))
    }

    @Test fun picturesArePerFiveSeconds() {
        assertEquals(65_000L, BuiltInSeekPreviews.slotOf(64_000)); assertEquals(60_000L, BuiltInSeekPreviews.slotOf(62_000))
        assertEquals(0L, BuiltInSeekPreviews.slotOf(-5))
    }

    @Test fun racingAlongAsksForWhereTheViewerIsHeading() {
        // Four minutes of film a second: pictures 5 (the most), 10 and 2.5 minutes ahead, on whole minutes.
        assertEquals(listOf(900_000L, 1_200_000L, 780_000L), BuiltInSeekPreviews.ahead(600_000, 240_000f, 7_200_000))
        // Slowly, and back past the start.
        assertEquals(listOf(0L), BuiltInSeekPreviews.ahead(20_000, -10_000f, 7_200_000))
        assertTrue(BuiltInSeekPreviews.ahead(7_190_000, 240_000f, 7_200_000).isEmpty())
        assertTrue(SeekFilmStrip.quick(50)); assertFalse(SeekFilmStrip.quick(400))
    }

    @Test fun theColoursOfEachKindOfVideo() {
        val five = VideoKind.of("video/dolby-vision", "dvhe.05.06", null, null, null)
        assertEquals("hevc", five.codec); assertEquals(VideoKind.DOLBY_5, five.light)
        assertEquals(VideoKind.PQ, VideoKind.of("video/dolby-vision", "dvhe.08.06", null, null, null).light)
        val plain = VideoKind.of("video/avc", null, null, null, null)
        assertEquals("h264", plain.codec); assertEquals(VideoKind.SDR, plain.light); assertFalse(plain.wide)
        assertTrue(VideoKind.of("video/hevc", null, android.media.MediaFormat.COLOR_TRANSFER_HLG, null, null).wide)
        assertEquals(null, VideoKind.of("video/wvc1", null, null, null, null).codec)
    }

    @Test fun aSkipLandsOnTheKeyframeBesideItsEnd() {
        val map = IndexSeekMap(longArrayOf(0, 5_000_000, 9_000_000), longArrayOf(0, 88_500_400, 95_000_000), 1_200_000_000)
        assertEquals(88_501L, SkipAhead.landing(map, 90_000))                 // just before: starts at once
        assertEquals(95_000L, SkipAhead.landing(map, 94_500))                 // just after
        assertEquals(92_000L, SkipAhead.landing(map, 92_000))                 // none near: the exact spot
        assertEquals(5_000_000L, map.getSeekPoints(88_501_000).first.position)
    }
}
