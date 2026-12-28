package dev.pov.tv

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import androidx.media3.ui.DefaultTimeBar

/** Keep a staged D-pad position visible while Media3 refreshes actual playback progress. Chapters split the bar into parts. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PreviewTimeBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : DefaultTimeBar(context, attrs) {
    private var actualPosition = 0L
    private var length = 0L
    // Null while the superclass constructor runs.
    private var starts: LongArray? = null
    private val density = resources.displayMetrics.density

    var previewPosition: Long? = null
        set(value) { field = value; super.setPosition(value ?: actualPosition) }
    override fun setPosition(position: Long) {
        actualPosition = position
        super.setPosition(previewPosition ?: position)
    }
    override fun setDuration(duration: Long) { length = duration; super.setDuration(duration) }

    /** Where the chapters start; empty for an unbroken bar. */
    fun setChapters(startsMs: LongArray) {
        if (startsMs.contentEquals(starts ?: LongArray(0))) return
        starts = startsMs; invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val marks = starts
        if (marks == null || marks.isEmpty() || length <= 0) { super.onDraw(canvas); return }
        // The bar is drawn inside room for half the scrubber (16 dp when dragged).
        val left = paddingLeft + INSET_DP * density
        val width = this.width - paddingRight - INSET_DP * density - left
        canvas.save()
        for (x in gaps(marks, length, previewPosition ?: actualPosition, left, width, density))
            canvas.clipOutRect(x - GAP_DP * density / 2, 0f, x + GAP_DP * density / 2, height.toFloat())
        super.onDraw(canvas)
        canvas.restore()
    }

    internal companion object {
        private const val INSET_DP = 8f
        private const val GAP_DP = 2f
        /** Chapters closer together than this on the bar share one gap. */
        private const val APART_DP = 5f
        /** No gap runs through the scrubber. */
        private const val SCRUBBER_DP = 9f

        fun gaps(starts: LongArray, length: Long, position: Long, left: Float, width: Float, density: Float): List<Float> {
            fun x(at: Long) = left + width * (at.toDouble() / length).coerceIn(0.0, 1.0).toFloat()
            val scrubber = x(position)
            val out = ArrayList<Float>()
            var last = left
            for (start in starts) {
                val at = x(start)
                if (at - last < APART_DP * density || left + width - at < APART_DP * density) continue
                last = at
                if (kotlin.math.abs(at - scrubber) >= SCRUBBER_DP * density) out += at
            }
            return out
        }
    }
}
