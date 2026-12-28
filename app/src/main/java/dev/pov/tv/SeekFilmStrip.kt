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
 *
 * While the key is held or pressed quickly ([roaming]) only the middle picture shows, larger and standing still: just the
 * scene in it changes, so it can be followed. The ones beside it come back once the viewer stops.
 */
internal class SeekFilmStrip(context: Context, accent: Int) : View(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density
    private val cellW = dp(168f); private val cellH = dp(94.5f); private val gap = dp(9f)
    private val top = dp(26f) + cellH * (GROWN - 1f); private val radius = dp(5f)
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE61A1E25.toInt() }
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2.5f); color = accent }
    private val time = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * resources.displayMetrics.scaledDensity; textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); setShadowLayer(dp(3f), 0f, 0f, 0xE6000000.toInt())
    }
    private val fade = Paint(Paint.FILTER_BITMAP_FLAG)
    private val box = RectF(); private val source = Rect(); private val outline = Path()
    private var center = 0L; private var step = 10_000L; private var length = 0L
    /** How far the row still has to slide, in cells. */
    private var shift = 0f
    private var slide: ValueAnimator? = null
    /** The picture for a spot, or null while it is being made. */
    var picture: (Long) -> Bitmap? = { null }

    /** The closest picture there is to a spot, how far off it may be growing with the speed; for while [roaming]. */
    var closest: (Long) -> Bitmap? = { null }
    /** The viewer stopped: the pictures beside the middle one are wanted now. */
    var settled: () -> Unit = {}
    /** The key is held, or pressed again and again: one picture, standing still. */
    var roaming = false; private set
    /** How fast the viewer moves: milliseconds of film per second, forwards or (negative) back. */
    var pace = 0f; private set
    private var movedAt = 0L
    /** 0: the row; 1: the one larger picture. */
    private var grow = 0f
    private var growing: ValueAnimator? = null
    /** The last scene shown while roaming, kept (dimmed after a moment) until the next one is there. */
    private var held: Bitmap? = null
    private var exactAt = 0L
    private val settle = Runnable { roaming = false; pace = 0f; growTo(0f); settled() }

    /** The chapter a spot is in, over the middle picture; null for a file without chapters. */
    var chapter: (Long) -> String? = { null }

    val fullHeight = (top + cellH + dp(24f)).toInt()

    /** Moves the row to [position]; [first] puts it there without sliding. */
    fun show(position: Long, stepMs: Long, durationMs: Long, first: Boolean) {
        // The same spot again (its pictures' source turned up, or the viewer stopped): nothing moves.
        if (!first && position == center) { step = stepMs; length = durationMs; invalidate(); return }
        val now = android.os.SystemClock.uptimeMillis()
        val since = now - movedAt
        movedAt = now
        removeCallbacks(settle)
        if (first) { roaming = false; held = null; pace = 0f; growing?.cancel(); grow = 0f }
        else if (quick(since)) {
            val speed = (position - center) * 1000f / since.coerceAtLeast(1)
            pace = if (pace * speed <= 0) speed else pace * 0.7f + speed * 0.3f
            if (!roaming) { roaming = true; exactAt = now; held = picture(center) ?: closest(center); growTo(1f) }
        } else if (!roaming) held = null
        if (roaming) {
            postDelayed(settle, SETTLE_MS)
            slide?.cancel(); shift = 0f; center = position; step = stepMs; length = durationMs
            contentDescription = DpadSeekPreview.time(position)
            invalidate(); return
        }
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

    private fun growTo(value: Float) {
        growing?.cancel()
        growing = ValueAnimator.ofFloat(grow, value).apply {
            duration = 140; interpolator = DecelerateInterpolator()
            addUpdateListener { grow = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** A picture that was asked for has come too late for its spot: still newer than the one held. */
    fun arrived(shot: Bitmap) { if (roaming) { held = shot; exactAt = android.os.SystemClock.uptimeMillis() }; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val size = 1f + (GROWN - 1f) * grow
        val reach = visible(width.toFloat(), cellW, gap)
        for (k in -reach - 1..reach + 1) {
            val at = center + k * step
            if (at < 0 || at > length) continue
            // Beside the larger picture there is nothing; the row fades back in around it.
            val seen = if (k == 0) 1f else 1f - grow
            if (seen <= 0.01f) continue
            val left = width / 2f - cellW / 2 + (k + shift) * (cellW + gap)
            if (left > width || left + cellW < 0) continue
            box.set(left, top, left + cellW, top + cellH)
            if (k == 0) box.set(box.centerX() - cellW * size / 2, top + cellH - cellH * size, box.centerX() + cellW * size / 2, top + cellH)
            var bitmap = picture(at)
            var light = 1f
            if (k == 0 && (roaming || held != null)) {
                val now = android.os.SystemClock.uptimeMillis()
                val near = bitmap ?: closest(at)
                if (near != null) { bitmap = near; held = near; exactAt = now }
                else {
                    bitmap = held
                    // Dimmed only when the next one is really late, or it would flicker at every step.
                    val late = now - exactAt - LATE_MS
                    if (late >= 0) light = 0.5f else postInvalidateDelayed(-late + 1)
                }
            }
            val alpha = (255 * seen * light).toInt()
            empty.alpha = (0xE6 * seen).toInt(); fade.alpha = alpha
            if (light < 1f && bitmap != null) { empty.alpha = 0xFF; canvas.drawRoundRect(box, radius, radius, empty) }
            if (bitmap == null) canvas.drawRoundRect(box, radius, radius, empty)
            else {
                // Fills the cell: a wide film loses a little at its sides rather than showing bars.
                val shape = cellW / cellH
                if (bitmap.width > bitmap.height * shape) {
                    val w = (bitmap.height * shape).toInt(); val x = (bitmap.width - w) / 2; source.set(x, 0, x + w, bitmap.height)
                } else { val h = (bitmap.width / shape).toInt().coerceAtMost(bitmap.height); val y = (bitmap.height - h) / 2; source.set(0, y, bitmap.width, y + h) }
                outline.rewind(); outline.addRoundRect(box, radius, radius, Path.Direction.CW)
                canvas.save(); canvas.clipPath(outline); canvas.drawBitmap(bitmap, source, box, fade); canvas.restore()
            }
            time.color = if (k == 0) 0xFFFFFFFF.toInt() else ((0xB3 * seen).toInt() shl 24) or 0xFFFFFF
            canvas.drawText(DpadSeekPreview.time(at), box.centerX(), top + cellH + dp(17f), time)
        }
        chapter(center)?.let { name ->
            time.color = 0xFFFFFFFF.toInt()
            val room = android.text.TextUtils.ellipsize(name, android.text.TextPaint(time), cellW * 2, android.text.TextUtils.TruncateAt.END)
            canvas.drawText(room.toString(), width / 2f, top + cellH - cellH * size - dp(10f), time)
        }
        // The frame stays put in the middle; the pictures move under it.
        val out = dp(2.5f)
        box.set(width / 2f - cellW * size / 2 - out, top + cellH - cellH * size - out, width / 2f + cellW * size / 2 + out, top + cellH + out)
        canvas.drawRoundRect(box, radius + out, radius + out, frame)
    }

    /** The spots on screen, the chosen one first, then outwards. */
    fun spots(): List<Long> = if (roaming) listOf(center) else spots(center, step, length, visible(width.takeIf { it > 0 }?.toFloat() ?: resources.displayMetrics.widthPixels.toFloat(), cellW, gap))

    override fun onDetachedFromWindow() { slide?.cancel(); growing?.cancel(); removeCallbacks(settle); super.onDetachedFromWindow() }

    internal companion object {
        /** The larger picture beside the row's. */
        private const val GROWN = 1.5f
        /** After this long without a move the row comes back. */
        const val SETTLE_MS = 330L
        private const val LATE_MS = 300L
        /** A held key repeats every 50 ms or so; quick presses are up to four a second. */
        fun quick(sinceMs: Long) = sinceMs in 0..250
        /** Cells on each side of the middle one that are at least partly on screen. */
        fun visible(width: Float, cell: Float, gap: Float): Int = kotlin.math.ceil(((width - cell) / 2 / (cell + gap)).toDouble()).toInt().coerceAtLeast(1)
        fun spots(center: Long, step: Long, length: Long, reach: Int): List<Long> =
            (listOf(0) + (1..reach).flatMap { listOf(it, -it) }).map { center + it * step }.filter { it in 0..length }
    }
}
