package dev.pov.tv

import dev.pov.tv.data.MediaItemData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RowGridPagingTest {
    private fun movie(number: Int) = MediaItemData("tt%07d".format(number), "movie", "Paging Test Movie %02d".format(number))

    private fun page(first: Int, count: Int) = (first until first + count).map(::movie)

    @Test fun `rebuild while a later page loads keeps loaded pages and resumes at the next offset`() {
        val paging = RowGridPaging()
        paging.accept(1, 0, page(1, 60))
        paging.accept(2, 60, page(61, 60))
        // The viewer opens Paging Test Movie 116 while the offset-120 page is still loading, then presses Back:
        // that load is dropped, so the remembered state still points at page 3, not back at page one.
        val restored = RowGridPaging.restored(paging.snapshot())

        assertEquals(120, restored.items.size)
        assertTrue(restored.items.contains(movie(116)))
        assertEquals("Paging Test Movie 116", restored.items[115].title)
        assertEquals(3, restored.nextPage)
        assertEquals(120, restored.nextSkip)
        assertTrue(restored.hasMore)
    }

    @Test fun `restored paging still drops duplicates and ends on an empty page`() {
        val paging = RowGridPaging()
        paging.accept(1, 0, page(1, 2))
        val restored = RowGridPaging.restored(paging.snapshot())

        assertEquals(listOf(movie(3)), restored.accept(2, 2, listOf(movie(2), movie(3))))
        assertTrue(restored.hasMore)
        assertEquals(emptyList<MediaItemData>(), restored.accept(3, 4, emptyList()))
        assertFalse(restored.hasMore)
        assertEquals(listOf(movie(1), movie(2), movie(3)), restored.items)
    }

    @Test fun `an empty first page has nothing more to load`() {
        val paging = RowGridPaging()

        assertEquals(emptyList<MediaItemData>(), paging.accept(1, 0, emptyList()))
        assertFalse(paging.hasMore)
        assertTrue(RowGridPaging.restored(paging.snapshot()).items.isEmpty())
    }
}
