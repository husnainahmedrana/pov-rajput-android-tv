package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveChannelPagerTest {
    // The add-on's page size, as the IPTV catalog serves it: drop(skip).take(100).
    private val page = 100
    private val all = (1..250).map { n -> LiveChannel("c$n", "tv", "Queue TV $n", "") }

    /** Pages through [all] the way the channel grid does, recording the skip asked for at each step. */
    private fun paged(hidden: Set<String>): Pair<List<String>, List<Int>> {
        val pager = LiveChannelPager(hidden)
        val skips = mutableListOf<Int>()
        var fresh = pager.accept(all.drop(pager.fetched).take(page))
        while (fresh.isNotEmpty()) {
            skips += pager.fetched
            fresh = pager.accept(all.drop(pager.fetched).take(page))
        }
        return pager.visible.map { it.id } to skips
    }

    @Test fun `hiding a channel in a later page does not skip a different channel at the boundary`() {
        // Queue TV 201 hidden; the next page must still start asking after 100 sent, so 101 is shown.
        val (visible, skips) = paged(setOf("c201"))
        assertEquals(listOf(100, 200, 250), skips)
        assertEquals(all.map { it.id }.filter { it != "c201" }, visible)
        assertTrue("c101" in visible)
    }

    @Test fun `hiding two later channels does not skip two channels at the boundary`() {
        val (visible, skips) = paged(setOf("c201", "c202"))
        assertEquals(listOf(100, 200, 250), skips)
        assertEquals(all.map { it.id }.filter { it != "c201" && it != "c202" }, visible)
    }

    @Test fun `hiding a channel in the first page still pages by what the add-on sent`() {
        val (visible, skips) = paged(setOf("c50"))
        assertEquals(listOf(100, 200, 250), skips)
        assertEquals(all.map { it.id }.filter { it != "c50" }, visible)
    }

    @Test fun `a page sent twice shows nothing twice but still moves the skip past it`() {
        val pager = LiveChannelPager(emptySet())
        val first = all.take(page)
        assertEquals(first, pager.accept(first))
        assertTrue(pager.accept(first).isEmpty())
        assertEquals(first.map { it.id }, pager.visible.map { it.id })
        assertEquals(2 * page, pager.fetched)
    }
}
