package dev.pov.tv

import dev.pov.tv.data.MediaItemData

/**
 * Pages loaded so far in a Home row's "See all" grid, and where paging resumes.
 *
 * A page snapshots this state (see [similarTitlesPage] in MainActivity) so coming Back to the grid while a
 * later page was still loading rebuilds the pages already loaded instead of starting again at the first page.
 * The load that was in flight when the viewer left is dropped, so the cursor still points at that page.
 */
internal class RowGridPaging(
    val items: MutableList<MediaItemData> = mutableListOf(),
    var nextPage: Int = 1,
    var nextSkip: Int = 0,
    var hasMore: Boolean = true,
) {
    private val seen = items.map { it.type + it.imdbId }.toMutableSet()

    /** What a rebuilt grid resumes from: the loaded titles and the next page to fetch. */
    data class Snapshot(val items: List<MediaItemData>, val nextPage: Int, val nextSkip: Int, val hasMore: Boolean)

    fun snapshot() = Snapshot(items.toList(), nextPage, nextSkip, hasMore)

    /**
     * Adds one fetched page, dropping titles already shown. Returns the new titles.
     * Paging ends when a page brings nothing new, matching the grid's endless marker.
     */
    fun accept(page: Int, skip: Int, fetched: List<MediaItemData>): List<MediaItemData> {
        val fresh = fetched.filter { seen.add(it.type + it.imdbId) }
        items += fresh
        nextPage = page + 1
        nextSkip = skip + fetched.size
        hasMore = fresh.isNotEmpty()
        return fresh
    }

    companion object {
        fun restored(snapshot: Snapshot) = RowGridPaging(snapshot.items.toMutableList(), snapshot.nextPage, snapshot.nextSkip, snapshot.hasMore)
    }
}
