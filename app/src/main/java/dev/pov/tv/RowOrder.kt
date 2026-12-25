package dev.pov.tv

import android.view.View
import android.view.ViewGroup

/**
 * Puts [targets] in [list], in order, touching only the views that moved. [focused] (one of them, already in the list)
 * is never taken out, which would send focus elsewhere: the others are put in place around it. [add] adds a view at a
 * place; it is told whether the view is new to the list.
 */
internal fun placeInOrder(list: ViewGroup, targets: List<View>, focused: View?, add: (View, Int, Boolean) -> Unit) {
    // [index] is asked for once the view is out of the list: taking out one that stood above the focused row moves that
    // row up. Working it out before put the view one place too far, past the end of the list (bug #25).
    fun place(view: View, index: () -> Int) {
        val at = index()
        if (at < list.childCount && list.getChildAt(at) === view) return
        val arriving = view.parent !== list
        (view.parent as? ViewGroup)?.removeView(view)
        add(view, index().coerceAtMost(list.childCount), arriving)
    }
    val split = if (focused == null) -1 else targets.indexOfFirst { it === focused }
    if (focused == null || split < 0) { targets.forEachIndexed { index, view -> place(view) { index } }; return }
    for (index in 0 until split) place(targets[index]) { index }
    for (index in split + 1 until targets.size) place(targets[index]) { list.indexOfChild(focused) + index - split }
}

/** Puts [items] at the start of [list], after its first entry when that is the one that [leads]. Without it (no instant link at all) they come first. */
internal fun <T> addAfterFirst(list: MutableList<T>, items: List<T>, leads: (T) -> Boolean) {
    list.addAll(if (list.firstOrNull()?.let(leads) == true) 1 else 0, items)
}
