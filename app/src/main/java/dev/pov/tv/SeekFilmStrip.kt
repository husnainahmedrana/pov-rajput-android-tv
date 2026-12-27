package dev.pov.tv

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * The row of pictures above the seek bar on a TV: the chosen spot framed in the middle, the ones before and after it a
 * skip step apart, each with its time. The film waits, paused, until OK (go there) or Back (stay).
 */
internal class SeekFilmStrip(context: Context, accent: Int) : View(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density
    private val cellW = dp(168f); private val cellH = dp(94.5f); private val gap = dp(9f)
    private val top = dp(5f); private val radius = dp(5f)
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE61A1E25.toInt() }
    private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2.5f); color = accent }
    private val time = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * resources.displayMetrics.scaledDensity; textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); setShadowLayer(dp(3f), 0f, 0f, 0xE6000000.toInt())
    }
    private val box = RectF(); private val source = Rect(); private val outline = Path()
    private var center = 0L; private var step = 10_000L; private var length = 0L
    /** How far the row still has to slide, in cells. */
    private var shift = 0f
    private var slide: ValueAnimator? = null
    /** The picture for a spot, or null while it is being made. */
    var picture: (Long) -> Bitmap? = { null }

    val fullHeight = (top + cellH + dp(24f)).toInt()

    /** Moves the row to [position]; [first] puts it there without sliding. */
    fun show(position: Long, stepMs: Long, durationMs: Long, first: Boolean) {
        val moved = if (first) 0f else ((position - center).toFloat() / stepMs).coerceIn(-1f, 1f)
        center = position; step = stepMs; length = durationMs
        slide?.cancel()
        shift = (if (first) 0f else (shift + moved).coerceIn(-1.5f, 1.5f))
        if (shift != 0f) slide = ValueAnimator.ofFloat(shift, 0f).apply {
            duration = 150; interpolator = DecelerateInterpolator()
            addUpdateListener { shift = it.animatedValue as Float; invalidate() }
            start()
        }
        contentDescription = DpadSeekPreview.time(position)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val reach = visible(width.toFloat(), cellW, gap)
        for (k in -reach - 1..reach + 1) {
            val at = center + k * step
            if (at < 0 || at > length) continue
            val left = width / 2f - cellW / 2 + (k + shift) * (cellW + gap)
            if (left > width || left + cellW < 0) continue
            box.set(left, top, left + cellW, top + cellH)
            val bitmap = picture(at)
            if (bitmap == null) canvas.drawRoundRect(box, radius, radius, empty)
            else {
                // Fills the cell: a wide film loses a little at its sides rather than showing bars.
                val shape = cellW / cellH
                if (bitmap.width > bitmap.height * shape) {
                    val w = (bitmap.height * shape).toInt(); val x = (bitmap.width - w) / 2; source.set(x, 0, x + w, bitmap.height)
                } else { val h = (bitmap.width / shape).toInt().coerceAtMost(bitmap.height); val y = (bitmap.height - h) / 2; source.set(0, y, bitmap.width, y + h) }
                outline.rewind(); outline.addRoundRect(box, radius, radius, Path.Direction.CW)
                canvas.save(); canvas.clipPath(outline); canvas.drawBitmap(bitmap, source, box, picturePaint); canvas.restore()
            }
            time.color = if (k == 0) 0xFFFFFFFF.toInt() else 0xB3FFFFFF.toInt()
            canvas.drawText(DpadSeekPreview.time(at), box.centerX(), top + cellH + dp(17f), time)
        }
        // The frame stays put in the middle; the pictures move under it.
        val out = dp(2.5f)
        box.set(width / 2f - cellW / 2 - out, top - out, width / 2f + cellW / 2 + out, top + cellH + out)
        canvas.drawRoundRect(box, radius + out, radius + out, frame)
    }

    /** The spots on screen, the chosen one first, then outwards. */
    fun spots(): List<Long> = spots(center, step, length, visible(width.takeIf { it > 0 }?.toFloat() ?: resources.displayMetrics.widthPixels.toFloat(), cellW, gap))

    override fun onDetachedFromWindow() { slide?.cancel(); super.onDetachedFromWindow() }

    internal companion object {
        /** Cells on each side of the middle one that are at least partly on screen. */
        fun visible(width: Float, cell: Float, gap: Float): Int = kotlin.math.ceil(((width - cell) / 2 / (cell + gap)).toDouble()).toInt().coerceAtLeast(1)
        fun spots(center: Long, step: Long, length: Long, reach: Int): List<Long> =
            (listOf(0) + (1..reach).flatMap { listOf(it, -it) }).map { center + it * step }.filter { it in 0..length }
    }
}
