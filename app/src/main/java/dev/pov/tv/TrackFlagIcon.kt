package dev.pov.tv

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable

/**
 * A player button's icon with the chosen track's language beside it: its flag ("🇬🇧"), or its code ("HIN") when the
 * language has no clear flag. Nothing beside the icon for no track (subtitles off).
 */
internal class TrackFlagIcon(private val icon: Drawable, private val mark: String) : Drawable() {
    private val flag = mark.isNotEmpty() && mark.codePointAt(0) in 0x1F1E6..0x1F1FF
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textAlign = Paint.Align.LEFT
        if (!flag) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val iconWidth = icon.intrinsicWidth.coerceAtLeast(1)
    private val iconHeight = icon.intrinsicHeight.coerceAtLeast(1)
    private val gap = iconWidth / 6

    init { paint.textSize = iconHeight * (if (flag) 0.82f else 0.6f) }
    private val markWidth = if (mark.isEmpty()) 0 else paint.measureText(mark).toInt() + gap

    override fun getIntrinsicWidth() = iconWidth + markWidth
    override fun getIntrinsicHeight() = iconHeight

    override fun draw(canvas: Canvas) {
        val area = bounds
        icon.setBounds(area.left, area.top, area.left + iconWidth, area.top + iconHeight)
        icon.draw(canvas)
        if (mark.isEmpty()) return
        val metrics = paint.fontMetrics
        val baseline = area.top + iconHeight / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText(mark, (area.left + iconWidth + gap).toFloat(), baseline, paint)
    }

    override fun setAlpha(alpha: Int) { icon.alpha = alpha; paint.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { icon.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private val iso3 by lazy {
            java.util.Locale.getISOLanguages().associateBy { runCatching { java.util.Locale(it).isO3Language }.getOrDefault(it) }
        }

        /** What goes beside the icon for a track language ("en", "eng", "en-US"): its flag, else its code, else nothing. */
        fun markFor(language: String?): String {
            val raw = language?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "und" && it != "zxx" } ?: return ""
            if (raw == "es-419") return SourceBadges.languageTag(raw).substringBefore(' ')
            val base = raw.substringBefore('-').substringBefore('_')
            val code = if (base.length == 3) iso3[base] ?: base else base
            return SourceBadges.flag(code).ifEmpty { base.take(3).uppercase() }
        }
    }
}
