package dev.pov.tv

import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * Every dialog in the app is built with this instead of [AlertDialog.Builder], so a dialog taller than the screen
 * keeps its buttons whole. Android's own layout lets a tall message or custom view take the space first; the button
 * row is then squeezed into its own little scroller and the buttons are cut off, next to the content's scroller.
 * [DialogFit] shrinks the content instead, so only the content scrolls.
 */
internal class PovAlertBuilder(context: Context) : AlertDialog.Builder(context) {
    override fun create(): AlertDialog = super.create().also { DialogFit.install(it) }
}

internal object DialogFit {
    private fun id(view: View, name: String) = view.resources.getIdentifier(name, "id", "android")

    /** How many times one dialog may be adjusted; a layout that never settles must not relayout forever. */
    private const val MAX_FITS = 3
    /** The most of the screen's height a dialog takes. */
    private const val MAX_SHARE = 0.88f

    fun install(dialog: AlertDialog) {
        val decor = dialog.window?.decorView ?: return
        var fits = 0
        decor.addOnLayoutChangeListener { root, _, _, _, _, _, _, _, _ -> if (fits < MAX_FITS && fit(root)) fits++ }
    }

    /** When the button row has less height than its buttons, takes the missing height from the content. True: adjusted. */
    private fun fit(root: View): Boolean {
        val buttons = root.findViewById<View>(id(root, "buttonPanel")) as? ViewGroup ?: return false
        if (buttons.visibility != View.VISIBLE || buttons.childCount == 0) return false
        val inner = buttons.getChildAt(0)
        if (inner.height <= 0) return false                                  // not laid out yet
        // Also kept off the screen's edges: a dialog as tall as the screen (a long list of catalogs) had its list's
        // edge drawn over the top of the buttons, and the TV's overscan can crop the very bottom.
        val over = root.height - (root.resources.displayMetrics.heightPixels * MAX_SHARE).toInt()
        val missing = maxOf(inner.height + buttons.paddingTop + buttons.paddingBottom - buttons.height, over)
        if (missing <= 0) return false
        // The custom view first (most tall dialogs), else the message area.
        val panel = listOf("customPanel", "contentPanel").mapNotNull { root.findViewById<View>(id(root, it)) }
            .firstOrNull { it.visibility == View.VISIBLE && it.height > missing } ?: return false
        val params = panel.layoutParams as? LinearLayout.LayoutParams ?: return false
        params.height = panel.height - missing
        params.weight = 0f
        // Setting the layout params asks for the one new layout this needs; nothing more is posted.
        panel.layoutParams = params
        (buttons as? ScrollView)?.scrollTo(0, 0)
        return true
    }
}
