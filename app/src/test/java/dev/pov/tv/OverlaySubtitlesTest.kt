package dev.pov.tv

import androidx.media3.common.MimeTypes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class OverlaySubtitlesTest {
    private val srt = """
        1
        00:00:01,000 --> 00:00:03,000
        First line

        2
        00:00:02,500 --> 00:00:04,000
        Overlapping line

        3
        00:01:10,000 --> 00:01:12,000
        Much later
    """.trimIndent().toByteArray()

    private fun texts(positionUs: Long) =
        OverlaySubtitles.at(OverlaySubtitles.parse(srt, MimeTypes.APPLICATION_SUBRIP), positionUs).map { it.text.toString() }

    @After fun resetSync() = SubtitleSync.reset()

    @Test fun showsEachLineOnlyWhileItRuns() {
        assertEquals(emptyList<String>(), texts(500_000))
        assertEquals(listOf("First line"), texts(1_500_000))
        assertEquals(emptyList<String>(), texts(5_000_000))
        assertEquals(listOf("Much later"), texts(71_000_000))
        assertEquals(emptyList<String>(), texts(80_000_000))
    }

    @Test fun overlappingLinesShowTogetherInOrder() {
        assertEquals(listOf("First line", "Overlapping line"), texts(2_700_000))
        assertEquals(listOf("Overlapping line"), texts(3_500_000))
    }

    @Test fun syncOffsetMovesTheLines() {
        val overlay = OverlaySubtitles()
        val item = OverlaySubtitles.Item(dev.pov.tv.data.ExternalSubtitle("https://example.invalid/a.srt", "en", "English", MimeTypes.APPLICATION_SUBRIP, 1), "English")
        item.lines = OverlaySubtitles.parse(srt, MimeTypes.APPLICATION_SUBRIP)
        overlay.set(listOf(item))
        assertTrue(overlay.choose(0))
        assertEquals(listOf("First line"), overlay.cuesAt(1_500).map { it.text.toString() })
        SubtitleSync.adjust(2_000)                     // shown 2 s later
        assertEquals(emptyList<String>(), overlay.cuesAt(1_500).map { it.text.toString() })
        assertEquals(listOf("First line"), overlay.cuesAt(3_500).map { it.text.toString() })
    }

    @Test fun commonFormatsAreReadable() {
        assertTrue(OverlaySubtitles.supports(MimeTypes.APPLICATION_SUBRIP))
        assertTrue(OverlaySubtitles.supports(MimeTypes.TEXT_VTT))
        assertTrue(OverlaySubtitles.supports(MimeTypes.TEXT_SSA))
    }
}
