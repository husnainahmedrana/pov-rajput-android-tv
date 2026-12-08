package dev.pov.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.ceil

/** A chart numeral whose layout includes the full outline at the selected poster height. */
internal class RankNumberView(context: Context, rank: String, heightPx: Int, private val fill: Int, private val outline: Int) : View(context) {
    private val glyph = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
        textSize = heightPx * 0.92f
        // The fill masks the inner half of the outline.
        strokeWidth = heightPx * 0.044f
    }

    init {
        paint.getTextPath(rank, 0, rank.length, 0f, heightPx - paint.descent() * 0.35f, glyph)
        paint.style = Paint.Style.STROKE
        val ink = Path()
        paint.getFillPath(glyph, ink)
        val bounds = RectF()
        @Suppress("DEPRECATION") // The one-argument overload requires API 36.
        ink.computeBounds(bounds, true)
        // Include both ends of the stroke and a pixel at either edge for antialiasing.
        minimumWidth = ceil(bounds.width()).toInt() + 2
        glyph.offset(1f - bounds.left, minOf(0f, heightPx - 1f - bounds.bottom))
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Some fonts construct a digit from overlapping paths. Fill last so seams between
        // those pieces disappear and only the silhouette and the holes have an outline.
        paint.style = Paint.Style.STROKE; paint.color = outline
        canvas.drawPath(glyph, paint)
        paint.style = Paint.Style.FILL; paint.color = fill
        canvas.drawPath(glyph, paint)
    }
}
