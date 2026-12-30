package dev.pov.tv

import dev.pov.tv.data.SourceItem
import dev.pov.tv.data.SourceMetadata

/**
 * Settings → Playback → Auto-play → Quality to play first, for the two choices that play the first good link. The chosen
 * quality plays as soon as it arrives; without it the next one down (4K → 1080p → 720p → lower), and what is above the
 * chosen one last. [playing] keeps a failed link's successor to the same order.
 */
internal object AutoplayQuality {
    val CHOICES = listOf(0, 2160, 1080, 720)
    private val STEPS = listOf(2160, 1080, 720, 0)
    fun label(quality: Int) = if (quality == 2160) "4K" else "${quality}p"

    /** The step a link is on; one that doesn't say its quality counts as lower than 720p. */
    private fun step(source: SourceItem): Int {
        val height = source.qualityHeight ?: SourceMetadata.qualityHeight(source.title) ?: 0
        return when { height >= 1600 -> 2160; height >= 900 -> 1080; height >= 600 -> 720; else -> 0 }
    }
    /** 0 is the [chosen] quality, then the ones to fall back to in turn. Always 0 when none is chosen. */
    fun rank(source: SourceItem, chosen: Int): Int {
        if (chosen == 0) return 0
        val order = STEPS.filter { it <= chosen } + STEPS.filter { it > chosen }.reversed()
        return order.indexOf(step(source)).coerceAtLeast(0)
    }

    /** What plays was started by auto-play for [title]: links over the auto-play limit ([over]) come after the others. */
    class Playing(val title: String, val quality: Int, val over: (SourceItem) -> Boolean)
    @Volatile var playing: Playing? = null
}
