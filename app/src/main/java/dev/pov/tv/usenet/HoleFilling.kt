package dev.pov.tv.usenet

/**
 * Hole filling: an article that every news provider (backups too) has lost is replaced by zeros of its exact size, so
 * the video plays on with a short glitch instead of stopping. The budget belongs to one playback and is shared by all
 * of a set's volumes and every seek: [maxTotal] articles in all, [maxRun] in a row. Past it the read fails as before,
 * and the player moves on to the next link. Article sizes come from the articles around the hole, never from the
 * NZB's posted (encoded) sizes, so everything after the hole stays where it belongs.
 *
 * Only the video's own reads are filled, never what opening needs: a file's first article (archive headers, the video's
 * header), its last two (an MKV's seek index, the archive's end) or a compressed set (zeros would break the decoding).
 */
class HolePolicy(private val maxTotal: Int = MAX_TOTAL, private val maxRun: Int = MAX_RUN, private val log: (String) -> Unit = {}) {
    private var count = 0
    private val filled = HashMap<Any, MutableSet<Int>>()

    val filledCount: Int get() = synchronized(this) { count }

    /** Whether article [index] of [file] may be filled; counted when it may. [filledBefore] is true if it was already. */
    fun accept(file: Any, index: Int): Boolean = synchronized(this) {
        val mine = filled.getOrPut(file) { HashSet() }
        if (index in mine) return true
        var run = 1
        var at = index - 1; while (at in mine) { run++; at-- }
        at = index + 1; while (at in mine) { run++; at++ }
        if (run > maxRun || count + 1 > maxTotal) {
            log("hole filling: article ${index + 1} is missing everywhere and the budget is spent ($count filled, $run in a row); giving up")
            return false
        }
        mine += index; count++
        log("hole filling: article ${index + 1} is missing on every provider; filled with zeros ($count of $maxTotal)")
        if (count == 1) HoleFilling.notice?.invoke(dev.pov.tv.L10n.tr(dev.pov.tv.R.string.t_usenet_holes_filled,
            "A few damaged seconds of this release were skipped."))
        true
    }

    companion object {
        /** Nuvio's defaults: five articles (a few seconds of a film) in all, two in a row. */
        const val MAX_TOTAL = 5
        const val MAX_RUN = 2
    }
}

object HoleFilling {
    /** Settings → Usenet → Fill missing pieces; on by default. Set by the data source before each opening. */
    @Volatile var enabled = true
    /** Tells the viewer once per playback that something was filled. */
    @Volatile var notice: ((String) -> Unit)? = null
    const val SETTING = "usenet.fill_holes"
}
