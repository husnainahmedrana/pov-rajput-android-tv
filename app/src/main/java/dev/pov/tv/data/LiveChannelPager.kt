package dev.pov.tv.data

/**
 * What a live channel grid has fetched so far, for asking the add-on for the next page.
 *
 * [fetched] counts every channel the add-on sent, hidden ones included, so the next request's skip lands
 * just after them. Counting only the visible cards plus every hidden channel would overshoot by one for
 * each hidden channel that is still in a page not yet fetched — that channel is then never sent, and a
 * different channel vanishes at the page boundary instead.
 */
internal class LiveChannelPager(private val hidden: Set<String>) {
    /** The visible channels so far, in the order the add-on sent them. */
    val visible = mutableListOf<LiveChannel>()
    private val pager = ChannelPager()
    val fetched: Int get() = pager.fetched
    val exhausted: Boolean get() = pager.exhausted

    fun accept(page: List<LiveChannel>): List<LiveChannel> =
        pager.accept(page, hidden).also { visible += it }
}
