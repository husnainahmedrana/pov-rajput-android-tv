package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class ChaptersTest {
    private val hour = 3_600_000L

    @Test fun `numbers and times are not names`() {
        val names = Chapters.clean(listOf(0L to "Chapter 01", 60_000L to "00:01:00.000", 120_000L to " Opening ", 180_000L to "4", 240_000L to null), hour).map { it.name }
        assertEquals(listOf(null, null, "Opening", null, null), names)
    }

    @Test fun `chapters are put in order, without doubles or ones past the end`() {
        val starts = Chapters.clean(listOf(60_000L to "b", 0L to "a", 60_400L to "b again", hour to "end", -5L to "x"), hour).map { it.startMs }
        assertEquals(listOf(0L, 60_000L), starts)
    }

    @Test fun `a single chapter or an unknown length gives none`() {
        assertEquals(emptyList<VideoChapter>(), Chapters.clean(listOf(0L to "Film"), hour))
        assertEquals(emptyList<VideoChapter>(), Chapters.clean(listOf(0L to "a", 60_000L to "b"), 0))
    }

    @Test fun `the chapter playing`() {
        val chapters = Chapters.clean(listOf(5_000L to "a", 60_000L to "b"), hour)
        assertEquals(listOf(-1, 0, 0, 1), listOf(0L, 5_000L, 59_999L, 60_000L).map { Chapters.indexAt(chapters, it) })
    }

    @Test fun `a chosen chapter counts as playing from the keyframe before it`() {
        val chapters = Chapters.clean(listOf(5_000L to "a", 60_000L to "b"), hour)
        assertEquals(1, Chapters.playing(chapters, 57_000, 60_000))
        assertEquals(0, Chapters.playing(chapters, 57_000, null))
        assertEquals(0, Chapters.playing(chapters, 30_000, 60_000))
    }

    @Test fun `gaps leave out the bar's ends, the scrubber and crowded chapters`() {
        // 1000 px for 1000 s: a second is a pixel.
        val starts = longArrayOf(0, 100_000, 102_000, 500_000, 999_000)
        assertEquals(listOf(100f, 500f), PreviewTimeBar.gaps(starts, 1_000_000, 0, 0f, 1000f, 1f))
        assertEquals(listOf(100f), PreviewTimeBar.gaps(starts, 1_000_000, 503_000, 0f, 1000f, 1f))
    }
}
