package dev.pov.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * One bar split by share: an indexer's releases by how they went (played, missing pieces, stopped partway…).
 * [segments] are (count, colour); empty segments take no room. [unit] is one layout dp in pixels.
 */
class UsenetShareBar(context: Context, private val segments: List<Pair<Int, Int>>, private val unit: Float, private val track: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val radius = height / 2f
        paint.color = track
        rect.set(0f, 0f, width.toFloat(), height.toFloat()); canvas.drawRoundRect(rect, radius, radius, paint)
        val total = segments.sumOf { it.first }
        if (total == 0) return
        // Clipped to the rounded track so the end segments keep its round ends; a thin gap parts the segments.
        val clip = android.graphics.Path().apply { addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW) }
        canvas.save(); canvas.clipPath(clip)
        val gap = unit
        var x = 0f
        val shown = segments.filter { it.first > 0 }
        shown.forEachIndexed { index, (count, colour) ->
            val end = if (index == shown.lastIndex) width.toFloat() else x + width * count / total.toFloat()
            paint.color = colour
            canvas.drawRect(x, 0f, maxOf(x, end - if (index == shown.lastIndex) 0f else gap), height.toFloat(), paint)
            x = end
        }
        canvas.restore()
    }
}

/**
 * Bars for each of the last days, oldest on the left and today on the right: one provider's data or missing share.
 * A day with nothing played keeps a faint stub so the gaps read as days. The tallest bar fills the height.
 */
class UsenetDayChart(context: Context, private val values: List<Float>, private val colour: Int, private val unit: Float,
                     private val stub: Int, private val textColour: Int, private val left: String, private val right: String) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = textColour; textSize = 10 * unit }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        if (values.isEmpty()) return
        val labels = label.textSize + 4 * unit
        val chart = height - labels
        val slot = width / values.size.toFloat()
        val bar = maxOf(unit, slot * 0.7f)
        val max = values.maxOrNull()?.takeIf { it > 0f } ?: 1f
        values.forEachIndexed { index, value ->
            val x = index * slot + (slot - bar) / 2
            val h = if (value > 0f) maxOf(2 * unit, chart * value / max) else unit
            paint.color = if (value > 0f) colour else stub
            rect.set(x, chart - h, x + bar, chart)
            canvas.drawRoundRect(rect, minOf(bar / 2, 2 * unit), minOf(bar / 2, 2 * unit), paint)
        }
        val baseline = height - label.descent()
        label.textAlign = Paint.Align.LEFT; canvas.drawText(left, 0f, baseline, label)
        label.textAlign = Paint.Align.RIGHT; canvas.drawText(right, width.toFloat(), baseline, label)
    }
}

/** Usenet stats colours: how a release went, and the providers' data bars. */
const val USENET_PLAYED = 0xFF46D369.toInt()
const val USENET_MISSING = 0xFFF5B83D.toInt()
const val USENET_BROKE = 0xFFFF8A3D.toInt()
const val USENET_GRAB = 0xFFFF6B6B.toInt()
const val USENET_OTHER = 0xFF8A8F98.toInt()
const val USENET_DATA = 0xFF5AA9FF.toInt()
