package dev.pov.tv

import android.graphics.Rect
import android.view.FocusFinder
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.LinearLayout

internal data class TvFocusSnapshot(val key: String?, val scrollY: Int, val occurrence: Int = 0)

/** Scroll containers never own the invisible focus used to navigate TV controls. */
internal class TvFocusController(
    private val body: ViewGroup,
    private val scroll: ScrollView,
    /** Lets a layout place the focused row itself; returns false to use the default reveal. */
    private val placement: (View) -> Boolean = { false },
    private val obstruction: () -> Rect? = { null },
) {
    private var lastKey: String? = null
    private var lastOccurrence: Int = 0
    /**
     * The focus targets and rows, read once per key press: a move asked for them up to five times (move, next,
     * select, reveal), each a walk over the whole page — on the link list, thousands of views per press.
     */
    private var movingLeaves: List<View>? = null
    private var movingRows: List<FocusRow>? = null

    init {
        scroll.isFocusable = false; scroll.isFocusableInTouchMode = false
        scroll.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        body.isFocusable = false; body.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
    }

    fun capture(): TvFocusSnapshot {
        val focused = body.findFocus()
        val focusedKey = focused?.let(::key)
        val capturedKey = focusedKey ?: lastKey
        // Keys are not unique (the same card can sit in two rows): remember which copy had focus.
        val capturedOccurrence = if (focused != null && focusedKey != null) occurrenceOf(focused, focusedKey) else lastOccurrence
        return TvFocusSnapshot(capturedKey, scroll.scrollY, capturedOccurrence)
    }

    fun move(direction: Int, preferredTarget: ((View, View) -> View?)? = null): Boolean {
        // Focusing and scrolling change no target, so the walk is shared by the whole move.
        movingLeaves = null; movingRows = null
        movingLeaves = leaves()
        try { return moveOnce(direction, preferredTarget) } finally { movingLeaves = null; movingRows = null }
    }

    private fun moveOnce(direction: Int, preferredTarget: ((View, View) -> View?)?): Boolean {
        val focused = body.findFocus() ?: return first()
        val focusable = leaves()
        if (focused !in focusable) return first()
        val target = next(direction)
        if (target != null) {
            val preferred = preferredTarget?.invoke(focused, target)
            select(preferred?.takeIf { it in focusable } ?: target)
        } else if (direction == View.FOCUS_UP) reveal(focused)
        // Keep the last visible leaf selected at an edge rather than scrolling empty space.
        return true
    }

    fun next(direction: Int): View? {
        val focused = body.findFocus() ?: return null
        if (direction == View.FOCUS_UP || direction == View.FOCUS_DOWN) {
            val rows = focusRows()
            val index = rows.indexOfFirst { focused in it.targets }
            if (index < 0) return null
            val step = if (direction == View.FOCUS_DOWN) 1 else -1
            // A tagged grid in one column of a side-by-side split (Search: categories left, results
            // right) stays in its column. The flattened row list puts the other column's rows
            // between the grid and the controls above the split, so plain Up from the first grid
            // row landed on the last category and swapped the grid. Cross columns only at the
            // split's edge, entering the row above or below the split.
            val source = rows[index]
            if (source.owner.tag == "media-grid-row") {
                val split = generateSequence(source.owner.parent as? View) { it.parent as? View }
                    .takeWhile { it !== body }
                    .firstOrNull { it is LinearLayout && it.orientation == LinearLayout.HORIZONTAL }
                if (split != null) {
                    fun columnOf(owner: View): View {
                        var node = owner
                        while (node.parent !== split) node = node.parent as? View ?: return owner
                        return node
                    }
                    fun insideSplit(owner: View): Boolean {
                        var node: View? = owner
                        while (node != null && node !== body) {
                            if (node === split) return true
                            node = node.parent as? View
                        }
                        return false
                    }
                    val column = columnOf(source.owner)
                    var j = index + step
                    while (j in rows.indices) {
                        val candidate = rows[j]
                        if (!insideSplit(candidate.owner)) return boundaryTarget(candidate.targets, focused)
                        if (columnOf(candidate.owner) === column) {
                            val kept = if (candidate.owner.tag == "media-grid-row")
                                source.targets.indexOf(focused).coerceAtMost(candidate.targets.lastIndex) else 0
                            return candidate.targets[kept]
                        }
                        j += step
                    }
                    return null
                }
            }
            val target = rows.getOrNull(index + step) ?: return null
            // Grid columns stay aligned; a shelf/header/action boundary always enters at its first item.
            val column = if (rows[index].owner.tag == "media-grid-row" && target.owner.tag == "media-grid-row")
                rows[index].targets.indexOf(focused).coerceAtMost(target.targets.lastIndex) else 0
            return target.targets[column]
        }
        // Left and Right stay on the focused view's line: FocusFinder falls back to a diagonal target in the
        // next row when nothing lies beside the focused view, so Right past the last hero button would land
        // on a shelf card below it instead of staying put (MainActivity consumes a null Right there).
        val targets = leaves()
        val candidate = FocusFinder.getInstance().findNextFocus(body, focused, direction)?.takeIf { it in targets }
        if (direction != View.FOCUS_LEFT && direction != View.FOCUS_RIGHT) return candidate
        val from = boundsInBody(focused)
        if (from.height() <= 0) return candidate
        if (candidate != null && onSameLine(from, boundsInBody(candidate))) return candidate
        val right = direction == View.FOCUS_RIGHT
        return targets.filter { it !== focused }
            .map { it to boundsInBody(it) }
            .filter { (_, bounds) -> onSameLine(from, bounds) && if (right) bounds.left + bounds.right > from.left + from.right else bounds.left + bounds.right < from.left + from.right }
            .minByOrNull { (_, bounds) -> kotlin.math.abs(bounds.left + bounds.right - from.left - from.right) }?.first
    }
    /**
     * The card beside the focused one on its shelf, found from the shelf alone; null at its ends, or when focus isn't on
     * a shelf's own card. [next] searches the whole page: on Home (thousands of views) that held the TV up for ~50 ms on
     * every ◀/▶, and a row already sliding visibly stopped for it.
     */
    fun beside(direction: Int): View? {
        val card = body.findFocus() ?: return null
        val row = card.parent as? LinearLayout ?: return null
        if (row.orientation != LinearLayout.HORIZONTAL || row.parent !is android.widget.HorizontalScrollView) return null
        val step = when (direction) { View.FOCUS_RIGHT -> 1; View.FOCUS_LEFT -> -1; else -> return null }
        var index = row.indexOfChild(card) + step
        while (index in 0 until row.childCount) {
            val view = row.getChildAt(index)
            if (view.visibility == View.VISIBLE) {
                if (view.isFocusable && view.isEnabled) return view
                // Something else that can take focus sits here: the full search decides.
                if (view.hasFocusable()) return null
            }
            index += step
        }
        return null
    }
    /**
     * ▲/▼ from a shelf's card to the next shelf: the card it was left on ([placeIn]), else its first. Found by looking only at what stands beside the shelf
     * ([next] and [select] walk the whole page three times). False when it isn't that simple: [move] decides then.
     */
    fun stepShelf(direction: Int): Boolean {
        val card = body.findFocus() ?: return false
        val shelf = shelfOf(card) ?: return false
        val down = direction == View.FOCUS_DOWN
        var node = shelf.parent as? View ?: return false
        var found: View? = null
        while (found == null && node !== body) {
            val parent = node.parent as? ViewGroup ?: return false
            var index = parent.indexOfChild(node) + if (down) 1 else -1
            while (found == null && index in 0 until parent.childCount) {
                found = edgeLeaf(parent.getChildAt(index), first = down)
                index += if (down) 1 else -1
            }
            node = parent
        }
        // Shelf to shelf only: buttons, grids and the page's ends keep the full rules.
        val row = shelfOf(found ?: return false) ?: return false
        val target = placeIn(row) ?: edgeLeaf(row, first = true)?.takeIf { it.parent === row } ?: return false
        if (!target.requestFocus()) return false
        lastKey = key(target); lastOccurrence = 0
        // Which copy of a card shown on several shelves this is needs the whole page: once the move is over.
        body.postDelayed({ if (target.isFocused) { lastKey = key(target); lastOccurrence = occurrenceOf(target, lastKey) } }, 700)
        return true
    }
    /** The card [row] was last left on, while it is still there; null for a shelf not visited yet or filled anew since. */
    fun placeIn(row: ViewGroup): View? = (row.getTag(R.id.pov_row_place) as? View)
        ?.takeIf { it.parent === row && it.visibility == View.VISIBLE && it.isFocusable && it.isEnabled }
    /** The row of a sideways shelf [card] stands in directly, or null. */
    private fun shelfOf(card: View): LinearLayout? = (card.parent as? LinearLayout)
        ?.takeIf { it.orientation == LinearLayout.HORIZONTAL && it.parent is android.widget.HorizontalScrollView }
    /** The first or last focus target of [view]'s branch, itself included, in the order of [leaves]. */
    private fun edgeLeaf(view: View, first: Boolean): View? {
        if (view.visibility != View.VISIBLE) return null
        val own = view.takeIf { it.isFocusable && it.isEnabled }
        if (first && own != null) return own
        if (view is ViewGroup) for (n in 0 until view.childCount)
            edgeLeaf(view.getChildAt(if (first) n else view.childCount - 1 - n), first)?.let { return it }
        return own
    }
    private fun onSameLine(from: Rect, to: Rect) = to.height() > 0 && to.top < from.bottom && from.top < to.bottom
    private fun boundsInBody(view: View): Rect {
        val rect = Rect()
        view.getDrawingRect(rect)
        var node: View = view
        while (node !== body) {
            val parent = node.parent as? ViewGroup ?: break
            parent.offsetDescendantRectToMyCoords(node, rect)
            node = parent
        }
        return rect
    }
    /** The boundary item under [focused] by widest horizontal overlap, else the first item. */
    private fun boundaryTarget(targets: List<View>, focused: View): View {
        fun span(view: View): Rect {
            val rect = Rect()
            view.getDrawingRect(rect)
            body.offsetDescendantRectToMyCoords(view, rect)
            return rect
        }
        val from = span(focused)
        var best: View? = null
        var bestOverlap = 0
        for (target in targets) {
            val rect = span(target)
            val overlap = minOf(from.right, rect.right) - maxOf(from.left, rect.left)
            if (overlap > bestOverlap) { bestOverlap = overlap; best = target }
        }
        return best ?: targets.first()
    }
    private data class FocusRow(val owner: View, val targets: List<View>)
    private fun focusRows(): List<FocusRow> {
        movingRows?.let { return it }
        return buildRows().also { if (movingLeaves != null) movingRows = it }
    }

    private fun buildRows(): List<FocusRow> {
        val targets = leaves()
        // Count focus targets under each ancestor once, instead of rescanning every target per branch.
        val contained = HashMap<View, Int>()
        for (target in targets) {
            var node: View? = target
            while (node != null && node !== body) { contained[node] = (contained[node] ?: 0) + 1; node = node.parent as? View }
        }
        fun owner(view: View): View {
            var branch = view
            var parent = view.parent as? View
            while (parent != null && parent !== body) {
                if (parent is LinearLayout && parent.orientation == LinearLayout.HORIZONTAL) {
                    // Do not collapse several vertically stacked controls in a dashboard column.
                    return if (branch.isFocusable || contained[branch] == 1) parent else view
                }
                branch = parent; parent = parent.parent as? View
            }
            return view
        }
        return targets.groupBy(::owner).map { (row, items) -> FocusRow(row, items) }
    }

    fun rememberCurrent() {
        val snapshot = capture()
        lastKey = snapshot.key
        lastOccurrence = snapshot.occurrence
    }

    fun first(): Boolean {
        val target = lastKey?.let { find(it, lastOccurrence) } ?: leaves().firstOrNull() ?: return false
        return select(target)
    }

    fun restore(snapshot: TvFocusSnapshot?): Boolean {
        // A page opens on its first target, skipping helpers above the main action (a synopsis' More sits above Play).
        val target = snapshot?.let { find(it.key, it.occurrence) } ?: if (snapshot?.key == null) leaves().let { all -> all.firstOrNull { (it.tag as? String)?.startsWith(SKIP_FIRST) != true } ?: all.firstOrNull { (it.tag as? String)?.startsWith(SKIP_SOURCE) != true } ?: all.firstOrNull() } else null
        if (target == null) return false
        // Touch screens (the phone) take no focus: the page only returns to where it was scrolled. Revealing the
        // fallback first target there scrolled Home back to its top after Back from a title.
        val focused = target.requestFocus()
        if (focused) { lastKey = key(target); lastOccurrence = occurrenceOf(target, lastKey) }
        if (snapshot != null) scroll.scrollTo(0, snapshot.scrollY)
        if (focused) reveal(target)
        // Touch: the rows below may still be loading, so the old position can't be reached yet; report not done so
        // the caller tries again after the next load (it settles for the closest position once loading ends).
        if (!focused && snapshot != null && scroll.scrollY < snapshot.scrollY) return false
        return true
    }

    fun focusedIndex(): Int = body.findFocus()?.let { leaves().indexOf(it) } ?: -1
    /** Returns focus to the same position in a rebuilt page, clamped to its last control. */
    fun restoreIndex(index: Int, scrollY: Int): Boolean {
        val all = leaves()
        val target = all.getOrNull(index.coerceAtLeast(0)) ?: all.lastOrNull() ?: return false
        scroll.scrollTo(0, scrollY)
        if (!target.requestFocus()) return false
        lastKey = key(target); lastOccurrence = occurrenceOf(target, lastKey); reveal(target)
        return true
    }
    fun hasVisibleLeafFocus(): Boolean = body.findFocus()?.let { it in leaves() } == true
    fun revealCurrent() { body.findFocus()?.let(::reveal) }
    fun reset() { lastKey = null; lastOccurrence = 0 }
    // No clamp to an earlier copy: while rebuilt rows are still loading, the caller retries instead of
    // settling on the same card in an earlier row (the reported wrong-row return).
    private fun find(value: String?, occurrence: Int = 0): View? =
        if (value == null) null else leaves().filter { key(it) == value }.getOrNull(occurrence.coerceAtLeast(0))
    private fun occurrenceOf(view: View, value: String?): Int {
        if (value == null) return 0
        val index = leaves().filter { key(it) == value }.indexOf(view)
        return if (index >= 0) index else 0
    }
    private fun key(view: View): String? = (view.tag as? String) ?: view.contentDescription?.toString()
    private fun select(view: View): Boolean {
        val result = view.requestFocus()
        if (result) { lastKey = key(view); lastOccurrence = occurrenceOf(view, lastKey); reveal(view) }
        return result
    }
    private fun reveal(view: View) {
        if (placement(view)) return
        if (focusRows().firstOrNull()?.targets?.contains(view) == true) { scroll.scrollTo(0, 0); return }
        var ancestor: View? = view
        while (ancestor != null && ancestor !== body) {
            if (ancestor.tag == "featured-hero") { scroll.scrollTo(0, 0); return }
            ancestor = ancestor.parent as? View
        }
        view.requestRectangleOnScreen(Rect(0, 0, view.width, view.height), true)
        val blocked = obstruction() ?: return
        val visible = Rect()
        if (view.getGlobalVisibleRect(visible) && Rect.intersects(visible, blocked)) {
            scroll.scrollBy(0, (visible.bottom - blocked.top + 12).coerceAtLeast(0))
        }
    }
    private fun leaves(): List<View> {
        movingLeaves?.let { return it }
        val found = ArrayList<View>()
        // Only visible branches are entered, so every view reached is shown when the page is: one isShown check for
        // the page, not one per view (each walked up to the window).
        if (!body.isShown) return found
        fun visit(view: View) {
            if (view.visibility != View.VISIBLE) return
            if (view !== body && view.isFocusable && view.isEnabled) found += view
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(body)
        return found
    }
    companion object {
        /** Tag for a target the page should not open on (it stays reachable with the D-pad). */
        const val SKIP_FIRST = "skip-first-focus"
        /** Link-list source logos: never the target a page opens on (landing on one filters the list). */
        const val SKIP_SOURCE = "$SKIP_FIRST:source:"
    }
}

/** The guide cell whose programme starts at or before [timeMs] — the one on at that time — or null if [timeMs] is before the row. */
internal fun guideCellAtTime(cells: List<View>, timeMs: Long): View? =
    cells.lastOrNull { cell ->
        val from = (cell.tag as? String)?.takeIf { it.startsWith("guide:") }?.substringAfterLast(':')?.toLongOrNull()
        from != null && from <= timeMs
    }
