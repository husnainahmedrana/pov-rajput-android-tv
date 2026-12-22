package dev.pov.tv

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Outline
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import kotlin.math.roundToInt

/**
 * Expanded focus, a single ◀/▶ press: one move for the whole shelf. The cards take their final sizes and the shelf its
 * final place in a single layout; this then starts every card where it was seen before and brings them all home on one
 * curve, the new wide card uncovering and the old one closing on the way. Frames only move and clip what is already
 * laid out. (Widening the cards' real widths laid the shelf out again on every frame, on another curve than the scroll.)
 */
internal class ShelfMotion(private val strip: HorizontalScrollView, private val row: ViewGroup, private val radius: Float,
                           private val time: Long, private val curve: TimeInterpolator) {
    /** One card on its way: [dx] from its new place to where it was, [grow] from its new width to the width it had. */
    private class Card(val view: View, val host: View, val dx: Float, val grow: Int) {
        val width = view.width; val hostWidth = host.width
        val layer: View? = if (grow != 0) host.findViewWithTag("expand-layer") else null
        val alphaFrom = layer?.alpha ?: 0f
        val alphaTo = if (hostWidth > host.height) 1f else 0f
        /** The watched badge sits in the right corner, which moves with the edge. */
        val corner = if (grow == 0) emptyList() else (host as? ViewGroup)?.let { group -> (0 until group.childCount).map(group::getChildAt).filter {
            val params = it.layoutParams as? FrameLayout.LayoutParams
            params != null && params.width > 0 && params.gravity != -1 && params.gravity and Gravity.END == Gravity.END } }.orEmpty()
        val clipped = host.clipToOutline; val outline: ViewOutlineProvider? = host.outlineProvider
    }

    private var before: Map<View, Pair<Float, Int>>? = null
    private var cards: List<Card> = emptyList()
    private var animator: ValueAnimator? = null
    val running get() = before != null || animator != null

    private fun host(card: View): View = card.findViewWithTag("rank-poster") ?: card

    /** Call before sizes or the scroll change: notes where every card is seen now, even halfway through a move. */
    fun begin() {
        if (before != null) return
        before = (0 until row.childCount).map(row::getChildAt).filter { it.visibility != View.GONE }
            .associateWith { it.left + it.translationX - strip.scrollX to host(it).width }
        settle()
        row.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                row.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(this)
                before?.let(::start)
                return true
            }
        })
    }

    /** Ends the move with every card in its final place. */
    fun finish() { before = null; settle() }

    private fun settle() {
        val running = animator; animator = null
        running?.removeAllListeners(); running?.cancel()
        apply(1f)
        cards.forEach { if (it.grow != 0) { it.host.outlineProvider = it.outline; it.host.clipToOutline = it.clipped } }
        cards = emptyList()
    }

    private fun start(seen: Map<View, Pair<Float, Int>>) {
        before = null
        cards = seen.mapNotNull { (view, was) ->
            if (view.parent !== row) return@mapNotNull null
            val host = host(view)
            Card(view, host, was.first - (view.left - strip.scrollX), was.second - host.width).takeIf { it.dx != 0f || it.grow != 0 || view.translationX != 0f }
        }
        if (cards.isEmpty()) return
        cards.forEach { if (it.grow != 0) { it.host.outlineProvider = rounded; it.host.clipToOutline = true } }
        apply(0f)
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = time; interpolator = curve
            addUpdateListener { apply(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() { override fun onAnimationEnd(animation: Animator) { settle() } })
            start()
        }
    }

    private fun apply(done: Float) {
        val left = 1f - done
        for (card in cards) {
            card.view.translationX = card.dx * left
            if (card.grow == 0) continue
            val extra = (card.grow * left).roundToInt()
            card.host.right = card.host.left + card.hostWidth + extra
            if (card.view !== card.host) card.view.right = card.view.left + card.width + extra
            card.corner.forEach { it.translationX = extra.toFloat() }
            card.layer?.alpha = card.alphaFrom + (card.alphaTo - card.alphaFrom) * done
        }
        // The shelf skips cards outside the screen, so it looks again at which ones have come into view.
        if (cards.isNotEmpty()) row.invalidate()
    }

    private val rounded = object : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
    }
}
