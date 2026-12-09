package dev.pov.tv

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import dev.pov.tv.data.SourceLanguages

/**
 * A player button's icon with the chosen track's language beside it as a small outlined tag ("EN", "HI", "LAT"), in
 * the style of the info badges above the timeline. Nothing beside the icon for no track (subtitles off).
 */
internal class TrackFlagIcon(private val icon: Drawable, private val mark: String) : Drawable() {
    private val iconWidth = icon.intrinsicWidth.coerceAtLeast(1)
    private val iconHeight = icon.intrinsicHeight.coerceAtLeast(1)
    private val gap = iconWidth / 4f
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE3E8EF.toInt(); textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); textSize = iconHeight * 0.5f
    }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB3E3E8EF.toInt(); style = Paint.Style.STROKE; strokeWidth = (iconHeight / 14f).coerceAtLeast(1.5f)
    }
    private val tagHeight = iconHeight * 0.78f
    private val tagWidth = if (mark.isEmpty()) 0f else text.measureText(mark) + iconHeight * 0.5f

    override fun getIntrinsicWidth() = iconWidth + if (mark.isEmpty()) 0 else (gap + tagWidth + outline.strokeWidth).toInt() + 1
    override fun getIntrinsicHeight() = iconHeight

    override fun draw(canvas: Canvas) {
        val area = bounds
        icon.setBounds(area.left, area.top, area.left + iconWidth, area.top + iconHeight)
        icon.draw(canvas)
        if (mark.isEmpty()) return
        val left = area.left + iconWidth + gap
        val top = area.top + (iconHeight - tagHeight) / 2f
        val tag = RectF(left, top, left + tagWidth, top + tagHeight)
        canvas.drawRoundRect(tag, tagHeight * 0.3f, tagHeight * 0.3f, outline)
        val metrics = text.fontMetrics
        canvas.drawText(mark, tag.centerX(), tag.centerY() - (metrics.ascent + metrics.descent) / 2f, text)
    }

    override fun setAlpha(alpha: Int) { icon.alpha = alpha; text.alpha = alpha; outline.alpha = alpha * 0xB3 / 255 }
    override fun setColorFilter(colorFilter: ColorFilter?) { icon.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private val iso3 by lazy {
            java.util.Locale.getISOLanguages().associateBy { runCatching { java.util.Locale(it).isO3Language }.getOrDefault(it) }
        }

        /** The tag for a track language ("en", "eng", "en-US" → EN; Latin American Spanish → LAT); empty for none. */
        fun markFor(language: String?): String {
            val raw = language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "und" && it != "zxx" } ?: return ""
            if (raw == SourceLanguages.LATIN_SPANISH.lowercase()) return "LAT"
            val base = raw.substringBefore('-').substringBefore('_')
            return (if (base.length == 3) iso3[base] ?: base else base).take(3).uppercase()
        }
    }
}
