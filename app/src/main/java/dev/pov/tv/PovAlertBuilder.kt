package dev.pov.tv

import android.app.AlertDialog
import android.content.Context
import android.graphics.Rect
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
        decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(root: View) {
                root.findViewById<ViewGroup>(id(root, "custom"))?.let { alignFields(it, it) }
                // Runs after the first layout, which is when Android picks the first selection.
                root.post { selectSomethingSeen(root) }
            }
            override fun onViewDetachedFromWindow(root: View) = Unit
        })
        var fits = 0
        var given: Given? = null
        val frame = Rect()
        decor.addOnLayoutChangeListener { root, _, _, _, _, _, _, _, _ ->
            root.getWindowVisibleDisplayFrame(frame)
            // Shrunk while the keyboard was up: once it closes, the content gets its room back.
            given?.takeIf { frame.height() > it.free + root.height / 10 }?.let {
                given = null; fits = 0
                it.panel.layoutParams = (it.panel.layoutParams as LinearLayout.LayoutParams).apply { height = it.height; weight = it.weight }
                return@addOnLayoutChangeListener
            }
            if (fits < MAX_FITS) fit(root)?.let { fits++; given = given?.copy(free = frame.height()) ?: it.copy(free = frame.height()) }
        }
    }

    /**
     * Android can start a dialog with the scrolling area around the buttons (or the form) selected, which shows nothing
     * and swallows the first press: the first text box is selected instead, or without one the first button.
     */
    internal fun selectSomethingSeen(root: View) {
        if (root.isInTouchMode) return
        val now = root.findFocus()
        if (now != null && now !is ScrollView) return
        val custom = root.findViewById<View>(id(root, "custom"))
        // Something to read and scroll, with no boxes in it, keeps the selection.
        val target = custom?.let(::firstField) ?: if (now == null || now.id == id(root, "buttonPanel"))
            listOf("button1", "button2", "button3").mapNotNull { root.findViewById<View>(id(root, it)) }.firstOrNull { it.isShown && it.isEnabled } else null
        target?.requestFocus()
    }
    private fun firstField(view: View): View? = when {
        !view.isShown -> null
        view is TvEditText -> view.takeIf { it.isEnabled }
        view is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { firstField(view.getChildAt(it)) }
        else -> null
    }

    /**
     * The usual text box keeps 24dp clear on each side, right for one that is the dialog's whole content. In a form, which
     * has its own margins, that came on top of them; there the box fills its column, in line with the title and buttons.
     */
    private fun alignFields(custom: ViewGroup, group: ViewGroup): Boolean {
        var found = false
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child is TvEditText) {
                found = true
                if (group !== custom && child.background is android.graphics.drawable.InsetDrawable) child.background = child.context.getDrawable(R.drawable.pov_dialog_field_tight)
                // Android gives passwords, and names typed without suggestions, a typewriter font; only a pasted config keeps it.
                if (child.inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0) child.typeface = android.graphics.Typeface.DEFAULT
                // Typing and deleting carry on from the end of what is already there.
                if (child.selectionStart == 0 && child.selectionEnd == 0) child.setSelection(child.length())
            } else if (child is android.widget.CheckBox) {
                // The box is drawn 7dp inside its 32dp picture.
                child.translationX = -7 * child.resources.displayMetrics.density
            } else if (child is ViewGroup && alignFields(custom, child)) {
                found = true
                // The remote stopped on the scrolling area around the boxes too, which shows no sign of being selected.
                if (child is ScrollView) child.isFocusable = false
            }
        }
        return found
    }

    /** The part that gave up height, as it was before, and the screen height that was free then. */
    private data class Given(val panel: View, val height: Int, val weight: Float, val free: Int)

    /** When the button row has less height than its buttons, takes the missing height from the content. Null: nothing to do. */
    private fun fit(root: View): Given? {
        val buttons = root.findViewById<View>(id(root, "buttonPanel")) as? ViewGroup ?: return null
        if (buttons.visibility != View.VISIBLE || buttons.childCount == 0) return null
        val inner = buttons.getChildAt(0)
        if (inner.height <= 0) return null                                  // not laid out yet
        // Also kept off the screen's edges: a dialog as tall as the screen (a long list of catalogs) had its list's
        // edge drawn over the top of the buttons, and the TV's overscan can crop the very bottom.
        val over = root.height - (root.resources.displayMetrics.heightPixels * MAX_SHARE).toInt()
        val missing = maxOf(inner.height + buttons.paddingTop + buttons.paddingBottom - buttons.height, over)
        if (missing <= 0) return null
        // The custom view first (most tall dialogs), else the message area.
        val panel = listOf("customPanel", "contentPanel").mapNotNull { root.findViewById<View>(id(root, it)) }
            .firstOrNull { it.visibility == View.VISIBLE && it.height > missing } ?: return null
        val params = panel.layoutParams as? LinearLayout.LayoutParams ?: return null
        val before = Given(panel, params.height, params.weight, 0)
        params.height = panel.height - missing
        params.weight = 0f
        // Setting the layout params asks for the one new layout this needs; nothing more is posted.
        panel.layoutParams = params
        (buttons as? ScrollView)?.scrollTo(0, 0)
        return before
    }
}
