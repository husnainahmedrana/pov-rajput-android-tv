package dev.pov.tv

import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import dev.pov.tv.data.ImdbRatings
import dev.pov.tv.data.MediaItemData
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The one line under a title: Horror / Action | 18 Nov 2026 | 1h 49m | PG-13. What isn't known is left out. */
internal object TitleLine {
    private val HOURS = Regex("(\\d+)\\s*h(?:[a-z]*\\s*(\\d+))?", RegexOption.IGNORE_CASE)

    fun parts(item: MediaItemData, facts: ImdbRatings.Facts?, genres: Int = 2): List<String> = listOf(
        item.genres.ifEmpty { facts?.genres.orEmpty() }.take(genres).joinToString(" / ") { UiText.of(it) },
        // A show's years ("2008-2013") say more than the day it began.
        if (item.type == "series") item.year.ifBlank { facts?.released?.year?.toString().orEmpty() }
        else facts?.released?.format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.getDefault())) ?: item.year,
        length(item.runtime) ?: facts?.minutes?.takeIf { it > 0 }?.let(::hours) ?: item.runtime,
        facts?.certificate.orEmpty(),
    ).filter(String::isNotBlank)

    fun of(item: MediaItemData, facts: ImdbRatings.Facts?, genres: Int = 2): CharSequence = SpannableStringBuilder().apply {
        parts(item, facts, genres).forEachIndexed { index, part ->
            if (index > 0) { val from = length; append("  |  "); setSpan(ForegroundColorSpan(0x66FFFFFF), from, length, 0) }
            append(part)
        }
    }

    /** "117 min", "1h36min" and "2h" in one style; null when it says neither. */
    internal fun length(raw: String): String? {
        HOURS.find(raw)?.let { found ->
            val minutes = (found.groupValues[1].toIntOrNull() ?: return null) * 60 + (found.groupValues[2].toIntOrNull() ?: 0)
            return hours(minutes).takeIf { minutes > 0 }
        }
        return Regex("\\d+").find(raw)?.value?.toIntOrNull()?.takeIf { it in 1..1_440 }?.let(::hours)
    }

    private fun hours(minutes: Int) = when {
        minutes < 60 -> "${minutes}m"
        minutes % 60 == 0 -> "${minutes / 60}h"
        else -> "${minutes / 60}h ${minutes % 60}m"
    }
}
