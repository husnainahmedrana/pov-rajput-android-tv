package dev.pov.tv

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import kotlin.math.ceil

/**
 * A Top 10 title's rank: a large solid numeral, white fading to grey, its right edge slightly under the poster. The
 * poster starts [slot] px in, the same for every single digit so the posters stand evenly; [before] px stay clear on its left.
 */
internal class RankNumberView(context: Context, private val rank: String, heightPx: Int, before: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD); letterSpacing = -0.05f
        textSize = heightPx * 0.66f
        // Roboto's condensed bold is a little light at this size: an outline in the same colours fills it out.
        style = Paint.Style.FILL_AND_STROKE; strokeJoin = Paint.Join.ROUND; strokeWidth = heightPx * 0.01f
    }
    private val ink = bounds(rank)
    private val foot = heightPx * 0.02f

    /** Where the poster starts. */
    val slot: Int
    /** The width this view needs: [slot] and the part under the poster. */
    val span: Int

    init {
        // About a tenth of the numeral; a wide one ("10") no more than the others.
        fun under(width: Int) = minOf(width * 0.1f, heightPx * 0.03f)
        slot = before + ceil((('1'..'9').map { bounds(it.toString()).width() } + ink.width()).maxOf { it - under(it) } + paint.strokeWidth).toInt()
        span = slot + under(ink.width()).toInt()
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // Numerals this large bypass the glyph cache; a layer rasterizes them once instead of every scroll frame.
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    private fun bounds(text: String) = Rect().also { paint.getTextBounds(text, 0, text.length, it) }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val bottom = h - foot
        paint.shader = LinearGradient(0f, bottom - ink.height(), 0f, bottom, Color.WHITE, 0xFF8A8D92.toInt(), Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val half = paint.strokeWidth / 2
        canvas.drawText(rank, width - half - ink.right, height - foot - half - ink.bottom, paint)
    }
}
