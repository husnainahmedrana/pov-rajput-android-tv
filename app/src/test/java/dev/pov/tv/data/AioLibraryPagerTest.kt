package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AioLibraryPagerTest {
    /** A library of [total] files served [pageSize] at a time, recording every skip asked for. */
    private fun server(total: Int, skips: MutableList<Int>, pageSize: Int = 50): (Int) -> List<AioLibrary.Entry> = { skip ->
        skips += skip
        (skip until minOf(skip + pageSize, total)).map { AioLibrary.Entry("id${it + 1}", "File ${it + 1}") }
    }

    private fun ids(entries: List<AioLibrary.Entry>) = entries.map { it.id }

    @Test fun `show more continues after the shown files instead of asking for them again`() {
        // The reported library: 50-file server pages, 150 files. First batch fills 100; "Show more" must ask
        // at skip 100 (not rebuild from skip 0) and end on the empty page at skip 150.
        val skips = mutableListOf<Int>()
        val pager = AioLibraryPager(server(150, skips), batchSize = 100)
        assertEquals((1..100).map { "id$it" }, ids(pager.next()))
        assertFalse(pager.exhausted)
        assertEquals(listOf(0, 50), skips)
        assertEquals((101..150).map { "id$it" }, ids(pager.next()))
        assertTrue(pager.exhausted)
        assertEquals(listOf(0, 50, 100, 150), skips)
        assertEquals(emptyList<AioLibrary.Entry>(), pager.next())
        assertEquals(listOf(0, 50, 100, 150), skips)
    }

    @Test fun `a library ending exactly on a batch has nothing new for show more`() {
        val skips = mutableListOf<Int>()
        val pager = AioLibraryPager(server(100, skips), batchSize = 100)
        assertEquals((1..100).map { "id$it" }, ids(pager.next()))
        assertFalse(pager.exhausted)
        assertEquals(emptyList<AioLibrary.Entry>(), pager.next())
        assertTrue(pager.exhausted)
        assertEquals(listOf(0, 50, 100), skips)
    }

    @Test fun `a short last page ends the library without asking past it`() {
        val skips = mutableListOf<Int>()
        val pager = AioLibraryPager(server(130, skips), batchSize = 100)
        assertEquals((1..100).map { "id$it" }, ids(pager.next()))
        assertEquals((101..130).map { "id$it" }, ids(pager.next()))
        assertTrue(pager.exhausted)
        assertEquals(listOf(0, 50, 100), skips)
    }

    @Test fun `a library shorter than one batch ends on its first load`() {
        val skips = mutableListOf<Int>()
        val pager = AioLibraryPager(server(30, skips), batchSize = 100)
        assertEquals((1..30).map { "id$it" }, ids(pager.next()))
        assertTrue(pager.exhausted)
        assertEquals(listOf(0), skips)
        val empty = AioLibraryPager(server(0, mutableListOf()), batchSize = 100)
        assertEquals(emptyList<AioLibrary.Entry>(), empty.next())
        assertTrue(empty.exhausted)
    }

    @Test fun `files already handed out are dropped and the batch fills from the next page`() {
        val pages = mapOf(
            0 to (1..50).map { AioLibrary.Entry("id$it", "File $it") },
            50 to (41..90).map { AioLibrary.Entry("id$it", "File $it") },
            100 to (91..140).map { AioLibrary.Entry("id$it", "File $it") },
        )
        val skips = mutableListOf<Int>()
        val pager = AioLibraryPager({ skip -> skips += skip; pages[skip].orEmpty() }, batchSize = 100)
        assertEquals((1..100).map { "id$it" }, ids(pager.next()))
        assertEquals(listOf(0, 50, 100), skips)
        // The rest of the page the first batch filled up on is handed out next, then the empty page ends it.
        assertEquals((101..140).map { "id$it" }, ids(pager.next()))
        assertTrue(pager.exhausted)
        assertEquals(listOf(0, 50, 100, 150), skips)
    }

    @Test fun `a failed page is asked again at the same skip`() {
        val skips = mutableListOf<Int>()
        var down = true
        val pager = AioLibraryPager({ skip ->
            skips += skip
            if (down && skip == 100) throw IOException("fixture down")
            (skip until minOf(skip + 50, 150)).map { AioLibrary.Entry("id${it + 1}", "File ${it + 1}") }
        }, batchSize = 100)
        assertEquals((1..100).map { "id$it" }, ids(pager.next()))
        assertEquals("fixture down", runCatching { pager.next() }.exceptionOrNull()?.message)
        down = false
        assertEquals((101..150).map { "id$it" }, ids(pager.next()))
        assertEquals(listOf(0, 50, 100, 100, 150), skips)
    }
}
