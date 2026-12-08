package dev.pov.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * A scrolling list that only draws children near its viewport. Android otherwise records and syncs
 * every card on a long Home page on every frame, even those far off-screen, which costs the onn box
 * about 12 ms per frame. The owning scroll view invalidates this layout as it scrolls, so children
 * are drawn again as soon as they come within [overscan] of the visible area.
 */
internal class CullingLinearLayout(context: Context, private val overscan: Int) : LinearLayout(context) {
    private val drawnBounds = RectF()

    /** Home aligns the selected title at the leading edge. Only its focus zoom uses the gutter. */
    var reserveFocusGutter = false

    // Home sets this before drawing so a shelf moving down cannot pass over the pinned hero copy.
    var shelfClipTop = Int.MIN_VALUE
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private var leadingCard: View? = null

    /** Keep the catalogue order for focus and accessibility. Paint earlier cards after the last
     * card, in the row's trailing viewport padding, so both ends of the carousel stay populated. */
    fun wrapAt(card: View) {
        leadingCard = card
        positionWrappedCards()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (leadingCard != null) positionWrappedCards()
    }

    private fun positionWrappedCards() {
        val split = indexOfChild(leadingCard)
        if (split < 0) leadingCard = null
        var span = 0
        for (index in 0 until childCount) {
            val card = getChildAt(index)
            if (card.visibility != GONE) {
                val margins = card.layoutParams as LinearLayout.LayoutParams
                span += margins.leftMargin + card.width + margins.rightMargin
            }
        }
        val viewport = (parent as? HorizontalScrollView)?.width ?: width
        val end = (leadingCard?.left ?: 0) - paddingLeft + viewport + overscan
        for (index in 0 until childCount) {
            val card = getChildAt(index)
            val offset = if (index < split && card.left + span < end) span.toFloat() else 0f
            if (card.translationX != offset) card.translationX = offset
        }
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        val scroller = parent
        // A group permitting overflow can paint beyond its own rectangle. Its children handle their
        // own clipping. Legacy animations can also supply an additional draw-time transformation.
        if (child.animation == null && (child !is ViewGroup || child.clipChildren)) {
            drawnBounds.set(0f, 0f, child.width.toFloat(), child.height.toFloat())
            child.matrix.mapRect(drawnBounds)
            drawnBounds.offset(child.left.toFloat(), child.top.toFloat())
            when (scroller) {
                is ScrollView -> if (drawnBounds.bottom < scroller.scrollY - overscan ||
                    drawnBounds.top > scroller.scrollY + scroller.height + overscan) return false
                is HorizontalScrollView -> if (drawnBounds.right < scroller.scrollX - overscan ||
                    drawnBounds.left > scroller.scrollX + scroller.width + overscan) return false
            }
        }
        val clipAboveCopy = shelfClipTop != Int.MIN_VALUE && child.tag != "featured-hero"
        val clipLeading = reserveFocusGutter && scroller is HorizontalScrollView && scroller.scrollX > 0 && !child.hasFocus()
        if (!clipAboveCopy && !clipLeading) return super.drawChild(canvas, child, drawingTime)
        val saved = canvas.save()
        val display = resources.displayMetrics
        if (clipAboveCopy) {
            // Keep focus zoom in the page margins below the pinned copy.
            canvas.clipOutRect(-display.widthPixels, -display.heightPixels, width + display.widthPixels, shelfClipTop)
        }
        if (clipLeading) {
            // The previous poster ends just before the focused slot. Its trailing pixels would
            // otherwise still be visible behind the focused numeral or in the focus margin.
            val edge = scroller.scrollX + paddingLeft
            canvas.clipOutRect(scroller.scrollX - display.widthPixels, -display.heightPixels, edge, height + display.heightPixels)
        }
        return try { super.drawChild(canvas, child, drawingTime) } finally { canvas.restoreToCount(saved) }
    }
}
