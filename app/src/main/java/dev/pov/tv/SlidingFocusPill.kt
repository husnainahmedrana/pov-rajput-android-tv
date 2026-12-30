package dev.pov.tv

import android.animation.ArgbEvaluator
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView

/**
 * One highlight that glides from the old focused child of [row] to the new one, stretching to its size, drawn as the
 * row's background behind the children. Used for the player's button row (white pill, text and icons cross-fading to
 * black), the episode list and the hold-OK menu. Each move restarts from where the highlight is, so holding a key never
 * queues animations. Children must be direct children of [row].
 */
internal class SlidingFocusPill(
    private val row: ViewGroup,
    buttons: List<View> = emptyList(),
    fill: Int = Color.WHITE,
    /** Corner radius in px; null rounds the ends fully (a pill). */
    radius: Float? = null,
    /** Text and icons of [buttons] fade white → black under the highlight. */
    private val fadeText: Boolean = true,
    /** An outline of this width (px) drawn over the children (posters) instead of a fill behind them. */
    ring: Float? = null,
    /** The focused child grows by this much (around its centre); the outline grows with it. */
    private val scale: Float = 1f,
    /** The part of a child to outline (a Top 10 card's poster beside its rank number); the whole child by default. */
    private val part: ((View) -> View?)? = null,
    /** How the highlight moves; a shelf that scrolls under it gives its own time and curve, so both stay together. */
    private val pace: (() -> Pair<Long, TimeInterpolator>)? = null,
    /**
     * A shelf that brings every focused card to the same spot: how far (px) it still has to scroll there. The outline
     * is drawn on that spot from the start and the cards slide in under it.
     */
    pinned: (() -> Float)? = null,
    /** Over a sideways gap wider than this (px) it appears on the other side instead of sliding over what is in between. */
    private val leap: Float = Float.MAX_VALUE,
    /** While true every move and colour change is made in one step. */
    private val still: () -> Boolean = { false },
) {
    private val pinnedShelf = pinned != null
    private val pill = PillDrawable(fill, radius, ring, pinned)
    private var motion: ValueAnimator? = null
    private val colours = HashMap<View, ValueAnimator>()

    init {
        if (ring != null) row.foreground = pill else row.background = pill
        if (fadeText) buttons.forEach { button -> button.background = null; paint(button, Color.WHITE) }
        // A child that changes size or place on focus (a player action that shows its label) moves the highlight with it.
        buttons.forEach { button ->
            button.addOnLayoutChangeListener { view, l, t, r, b, ol, ot, or, ob ->
                if (view.isFocused && (l != ol || t != ot || r != or || b != ob)) moveTo(view)
            }
        }
    }

    /**
     * The focused child can move after focus arrives without a new focus change: an endless shelf moves the titles
     * scrolled off the left to its end (every card shifts a slot left), or a removed Continue Watching card closes up
     * the row. The outline then follows the child; it used to stay on the old place, one slot to the right.
     */
    private var followed: View? = null
    private val follow = View.OnLayoutChangeListener { view, l, t, r, b, ol, ot, or, ob ->
        if (!view.isFocused || (l == ol && t == ot && r == or && b == ob)) return@OnLayoutChangeListener
        // Shift with it at once (the row's scroll already hides the jump), then settle on its real bounds.
        motion?.cancel()
        pill.rect.offset((l - ol).toFloat(), (t - ot).toFloat()); pill.invalidateSelf()
        moveTo(view)
    }

    /** Call from each child's focus listener. */
    fun focusChanged(child: View, focused: Boolean) {
        if (fadeText) fade(child, if (focused) Color.BLACK else Color.WHITE)
        if (focused) {
            followed?.removeOnLayoutChangeListener(follow)
            followed = child; child.addOnLayoutChangeListener(follow)
            moveTo(child)
        } else {
            if (followed === child) { child.removeOnLayoutChangeListener(follow); followed = null }
            row.post { if (!row.hasFocus()) animateTo(pill.rect, 0) }
        }
    }

    private fun moveTo(child: View) {
        // Focus can arrive before the first layout (a menu just opening); wait for real bounds, or nothing is drawn
        // while the text has already turned dark.
        if (child.width == 0 || child.height == 0) { child.post { if (child.isFocused) moveTo(child) }; return }
        val inner = part?.invoke(child)
        val l = inner?.left ?: 0; val t = inner?.top ?: 0
        val r = inner?.right ?: child.width; val b = inner?.bottom ?: child.height
        val cx = child.width / 2f; val cy = child.height / 2f
        val target = RectF(child.left + cx + (l - cx) * scale, child.top + cy + (t - cy) * scale,
            child.left + cx + (r - cx) * scale, child.top + cy + (b - cy) * scale)
        // Arriving from outside (the seek bar, a season tab, controls just shown): appear in place rather than slide in.
        val gap = maxOf(target.left - pill.rect.right, pill.rect.left - target.right)
        if (pill.shown == 0 || pinnedShelf || gap > leap) { motion?.cancel(); pill.rect.set(target) }
        animateTo(target, 255)
    }

    private fun animateTo(target: RectF, level: Int) {
        motion?.cancel()
        if (still()) { pill.rect.set(target); pill.shown = level; pill.invalidateSelf(); return }
        val from = RectF(pill.rect); val fromLevel = pill.shown
        motion = ValueAnimator.ofFloat(0f, 1f).apply {
            // Only a sideways move goes with the shelf; appearing and fading stay quick.
            val (time, curve) = pace?.takeIf { from.left != target.left }?.invoke() ?: (MOVE_MS to DecelerateInterpolator(1.6f))
            duration = time; interpolator = curve
            addUpdateListener {
                val t = it.animatedValue as Float
                // The shelf scrolls in whole pixels: the outline steps with it, or it would shimmer against the card.
                fun along(a: Float, b: Float) = if (pace != null && t < 1f) a + kotlin.math.floor((b - a) * t) else a + (b - a) * t
                pill.rect.set(along(from.left, target.left), from.top + (target.top - from.top) * t,
                    along(from.right, target.right), from.bottom + (target.bottom - from.bottom) * t)
                pill.shown = (fromLevel + (level - fromLevel) * t).toInt()
                pill.invalidateSelf()
            }
            start()
        }
    }

    private fun fade(button: View, to: Int) {
        colours.remove(button)?.cancel()
        val from = (button as? TextView)?.currentTextColor ?: (button as? ImageView)?.imageTintList?.defaultColor ?: Color.WHITE
        if (from == to || still()) { paint(button, to); return }
        colours[button] = ValueAnimator.ofObject(ArgbEvaluator(), from, to).apply {
            duration = MOVE_MS
            addUpdateListener { paint(button, it.animatedValue as Int) }
            start()
        }
    }

    private fun paint(button: View, colour: Int) {
        val tint = ColorStateList.valueOf(if (button.isEnabled) colour else 0xFF6B6B70.toInt())
        if (button is TextView) { button.setTextColor(tint); button.compoundDrawableTintList = tint }
        if (button is ImageView) button.imageTintList = tint
    }

    private class PillDrawable(private val fill: Int, private val radius: Float?, private val ring: Float?,
                               private val shift: (() -> Float)?) : Drawable() {
        val rect = RectF()
        /** 0 hidden … 255 fully shown; multiplies the fill colour's own alpha. */
        var shown = 0
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            if (shown <= 0 || rect.isEmpty) return
            val away = shift?.invoke() ?: 0f
            if (away == 0f) { outline(canvas); return }
            val saved = canvas.save(); canvas.translate(away, 0f); outline(canvas); canvas.restoreToCount(saved)
        }
        private fun outline(canvas: Canvas) {
            paint.color = fill
            paint.alpha = Color.alpha(fill) * shown / 255
            val r = radius ?: (rect.height() / 2)
            if (ring == null) { paint.style = Paint.Style.FILL; canvas.drawRoundRect(rect, r, r, paint) }
            else {
                paint.style = Paint.Style.STROKE; paint.strokeWidth = ring
                val half = ring / 2
                canvas.drawRoundRect(RectF(rect.left + half, rect.top + half, rect.right - half, rect.bottom - half), r, r, paint)
            }
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private companion object { const val MOVE_MS = 160L }
}
