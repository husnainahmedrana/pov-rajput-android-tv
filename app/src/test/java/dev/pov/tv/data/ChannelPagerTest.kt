package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChannelPagerTest {

    private fun channel(n: Int) = LiveChannel("ch$n", "tv", "Channel $n", "")
    private fun page(range: IntRange) = range.map(::channel)
    private fun hidden(range: IntRange) = range.map { "ch$it" }.toSet()

    /** A 250-channel catalog in pages of 100, asked by raw offset like the add-on is. */
    private fun catalog(skip: Int) = if (skip >= 250) emptyList() else page((skip + 1)..minOf(skip + 100, 250))

    @Test fun `a fully hidden first page is not the end of the list`() {
        // PR #53: channels 001-100 hidden, so the first page shows nothing but 101 onward are reachable.
        val pager = ChannelPager()
        val hidden = hidden(1..100)
        assertEquals(emptyList<LiveChannel>(), pager.accept(catalog(0), hidden))
        assertFalse(pager.exhausted)
        assertEquals(100, pager.fetched)
        val found = mutableListOf<LiveChannel>()
        while (found.isEmpty() && !pager.exhausted) found += pager.accept(catalog(pager.fetched), hidden)
        assertEquals(page(101..200), found)
        assertEquals(200, pager.fetched)
    }

    @Test fun `an empty page ends the list`() {
        val pager = ChannelPager()
        assertEquals(emptyList<LiveChannel>(), pager.accept(emptyList(), emptySet()))
        assertTrue(pager.exhausted)
        assertEquals(0, pager.fetched)
    }

    @Test fun `the next skip is the raw count already fetched`() {
        // A hidden channel beyond the fetched pages must not push the offset past unseen channels.
        val pager = ChannelPager()
        val found = pager.accept(page(1..100), hidden(1..10) + "ch999")
        assertEquals(page(11..100), found)
        assertEquals(100, pager.fetched)
        assertFalse(pager.exhausted)
    }

    @Test fun `pages that are all hidden end at an empty page`() {
        val pager = ChannelPager()
        val hidden = hidden(1..250)
        val found = mutableListOf<LiveChannel>()
        while (found.isEmpty() && !pager.exhausted) found += pager.accept(catalog(pager.fetched), hidden)
        assertEquals(emptyList<LiveChannel>(), found)
        assertTrue(pager.exhausted)
        assertEquals(250, pager.fetched)
    }

    @Test fun `a repeated page ends the list instead of fetching forever`() {
        val pager = ChannelPager()
        val first = page(1..100)
        val hidden = hidden(1..100)
        assertEquals(emptyList<LiveChannel>(), pager.accept(first, hidden))
        assertFalse(pager.exhausted)
        assertEquals(emptyList<LiveChannel>(), pager.accept(first, hidden))
        assertTrue(pager.exhausted)
    }

    @Test fun `duplicates and hidden channels in later pages are dropped`() {
        val pager = ChannelPager()
        assertEquals(page(1..3), pager.accept(page(1..3), emptySet()))
        assertEquals(listOf(channel(5)), pager.accept(listOf(channel(2), channel(4), channel(5)), hidden(4..4)))
        assertEquals(6, pager.fetched)
    }
}
