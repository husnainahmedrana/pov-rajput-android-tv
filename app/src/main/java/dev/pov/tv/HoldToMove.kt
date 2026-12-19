package dev.pov.tv

import android.graphics.drawable.GradientDrawable
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView

/**
 * Hold to move, for every list in the app that can be put in order (Home rows, debrid services, source providers,
 * link sorting…): hold OK on a row (TV) or press and hold it (phone) and it lifts with a teal outline; Up and Down
 * (TV) or dragging (phone) carry it; OK, Back or lifting the finger drops it, and the new order is saved once.
 *
 * Keys reach a moving row through [handle], which the activity (and a dialog holding such a list) asks first.
 */
internal object HoldToMove {
    /** The outline of a lifted row: the same teal as the player's "in use". */
    private const val LIFTED = 0xFF2DD4BF.toInt()

    private class Session(
        val rows: MutableList<View>, val keys: MutableList<String>, var index: Int,
        val onDrop: (List<String>, String) -> Unit, val pressed: View?, val original: List<String>,
        val still: (() -> Unit)?, val outline: android.graphics.drawable.Drawable?,
    )
    private var session: Session? = null

    val moving: Boolean get() = session != null

    /**
     * Makes [rows] (all in one parent, in their order, named by [keys]) movable: holding the row, or any of its
     * [targets] (its buttons; the row itself when it has none), picks it up. [onDrop] gets the new order, only when
     * it changed, with the moved row's key. Rows whose parts already open a menu on hold offer [start] from that menu instead.
     */
    fun attach(rows: List<View>, keys: List<String>, onDrop: (order: List<String>, moved: String) -> Unit, targets: (View) -> List<View> = ::focusables) {
        require(rows.size == keys.size)
        if (rows.size < 2) return
        rows.forEachIndexed { index, row ->
            (targets(row).ifEmpty { listOf(row) } + row).distinct().forEach { target ->
                target.setOnLongClickListener { start(rows, keys, index, onDrop, target); true }
            }
        }
    }

    /**
     * Picks up row [index] of [rows] now (from a hold, or a menu's Move). [pressed] is the view the finger is on
     * (phone), which then drags it; [still] runs when that finger lets go without moving anything (the row's menu).
     */
    fun start(rows: List<View>, keys: List<String>, index: Int, onDrop: (order: List<String>, moved: String) -> Unit,
              pressed: View? = null, still: (() -> Unit)? = null) {
        drop()
        val row = rows.getOrNull(index) ?: return
        val current = Session(rows.toMutableList(), keys.toMutableList(), index, onDrop, pressed, keys.toList(), still, row.foreground)
        session = current
        // The press that lifted it must not leave the row (or its button) looking held down.
        row.isPressed = false; if (pressed != null && !pressed.isInTouchMode) pressed.isPressed = false
        lift(row, true)
        // Phone: the same press goes on as a drag; the scrolling page must not take the finger.
        if (pressed != null && pressed.isInTouchMode) {
            var parent = pressed.parent
            while (parent != null) { parent.requestDisallowInterceptTouchEvent(true); parent = parent.parent }
            pressed.setOnTouchListener { _, event -> drag(event) }
        }
    }

    /** A key while a row is lifted: Up/Down move it, OK/Back drop it, the rest is held back. False when nothing moves. */
    fun handle(event: KeyEvent): Boolean {
        val current = session ?: return false
        if (!current.rows[current.index].isAttachedToWindow) { session = null; return false }
        val code = event.keyCode
        val known = code in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE)
        if (!known) return false
        // The OK still held from the press that lifted the row (its repeats and release) must not drop it at once.
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0 && code != KeyEvent.KEYCODE_DPAD_UP && code != KeyEvent.KEYCODE_DPAD_DOWN) return true
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> step(-1)
            KeyEvent.KEYCODE_DPAD_DOWN -> step(1)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> Unit
            else -> drop()
        }
        return true
    }

    /** Puts the lifted row down (saving a changed order); nothing when no row is lifted. */
    fun drop() {
        val current = session ?: return
        session = null
        current.pressed?.setOnTouchListener(null)
        lift(current.rows[current.index], false)
        // The row's own focus ring comes back (it is still focused).
        current.rows[current.index].foreground = current.outline
        if (current.keys != current.original) current.onDrop(current.keys.toList(), current.keys[current.index])
    }

    private fun step(direction: Int) {
        val current = session ?: return
        val to = current.index + direction
        if (to !in current.rows.indices) return
        val lifted = current.rows[current.index]
        exchange(lifted, current.rows[to])
        current.rows.add(to, current.rows.removeAt(current.index))
        current.keys.add(to, current.keys.removeAt(current.index))
        current.index = to
        // Keep the lifted row in view as it travels.
        lifted.post { lifted.requestRectangleOnScreen(android.graphics.Rect(0, 0, lifted.width, lifted.height), false) }
    }

    /**
     * Swaps [lifted] with its neighbour [other] (and what lies between them, such as a divider) without ever taking
     * [lifted] out of its parent, so its focus (TV) or the finger dragging it (phone) stays with it.
     */
    private fun exchange(lifted: View, other: View) {
        val parent = lifted.parent as? ViewGroup ?: return
        if (other.parent !== parent) return
        val a = parent.indexOfChild(lifted); val b = parent.indexOfChild(other)
        if (b < a) {
            val between = (b + 1 until a).map(parent::getChildAt)
            parent.removeView(other); between.forEach(parent::removeView)
            var at = parent.indexOfChild(lifted) + 1
            between.forEach { parent.addView(it, at++) }
            parent.addView(other, at)
        } else {
            val between = (a + 1 until b).map(parent::getChildAt)
            parent.removeView(other); between.forEach(parent::removeView)
            var at = parent.indexOfChild(lifted)
            parent.addView(other, at++)
            between.forEach { parent.addView(it, at++) }
        }
    }

    /** Phone: the finger's height decides the place; near the top or bottom of the page it scrolls. */
    private fun drag(event: MotionEvent): Boolean {
        val current = session ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val y = event.rawY
                fun middle(view: View): Float { val at = IntArray(2); view.getLocationOnScreen(at); return at[1] + view.height / 2f }
                current.rows.getOrNull(current.index - 1)?.let { above -> if (y < middle(above)) step(-1) }
                current.rows.getOrNull(current.index + 1)?.let { below -> if (y > middle(below)) step(1) }
                scrollNearEdge(current.rows[current.index], y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val unmoved = current.keys == current.original
                drop()
                if (unmoved && event.actionMasked == MotionEvent.ACTION_UP) current.still?.invoke()
            }
        }
        return true
    }

    private fun scrollNearEdge(row: View, y: Float) {
        var parent = row.parent
        while (parent != null && parent !is ScrollView) parent = parent.parent
        val scroll = parent as? ScrollView ?: return
        val at = IntArray(2); scroll.getLocationOnScreen(at)
        val edge = 64 * row.resources.displayMetrics.density
        when {
            y < at[1] + edge -> scroll.scrollBy(0, -(edge / 4).toInt())
            y > at[1] + scroll.height - edge -> scroll.scrollBy(0, (edge / 4).toInt())
        }
    }

    private fun lift(row: View, up: Boolean) {
        val density = row.resources.displayMetrics.density
        row.foreground = if (!up) null else GradientDrawable().apply { cornerRadius = 12 * density; setStroke((2 * density).toInt(), LIFTED) }
        row.animate().cancel()
        // Grows only into the room beside it: a row as wide as its card (most on a phone) grew past the card's rounded
        // edge, which cut off the sides of its outline while it was held.
        // A parent that clips at its padding (the cards do) leaves only the room inside the padding.
        val parent = row.parent as? android.view.ViewGroup
        val clipsPadding = parent?.clipToPadding != false
        val room = if (parent == null || row.width <= 0) 0 else minOf(
            row.left - if (clipsPadding) parent.paddingLeft else 0,
            parent.width - (if (clipsPadding) parent.paddingRight else 0) - row.right).coerceAtLeast(0)
        val scale = if (up) minOf(1.02f, 1f + 2f * room / row.width.coerceAtLeast(1)) else 1f
        row.animate().scaleX(scale).scaleY(scale).translationZ(if (up) 8 * density else 0f).setDuration(120).start()
        row.contentDescription = if (up) L10n.tr(R.string.htm_moving, "Moving. Up or down to move, OK to put it down.") else null
    }

    /** The focusable views inside [row] (its buttons), in order. */
    fun focusables(row: View): List<View> {
        val found = ArrayList<View>()
        fun walk(view: View) {
            if (view !== row && view.isFocusable) { found += view; return }
            (view as? ViewGroup)?.let { group -> for (index in 0 until group.childCount) walk(group.getChildAt(index)) }
        }
        walk(row)
        return found
    }
}
