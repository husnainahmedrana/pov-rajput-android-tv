package dev.pov.tv

internal object AddonResumeSelection {
    /**
     * The progress key of the episode an add-on show's Play button offers: the episode last left part-way
     * (its key comes first in [recentKeys], which PlaybackStore keeps most-recent-first), else the first
     * episode with a saved resume point, else the first episode. Null only when [episodeKeys] is empty.
     */
    fun next(episodeKeys: List<String>, recentKeys: List<String>, resumable: (String) -> Boolean): String? {
        val keys = episodeKeys.toSet()
        return recentKeys.firstOrNull { it in keys && resumable(it) }
            ?: episodeKeys.firstOrNull { resumable(it) }
            ?: episodeKeys.firstOrNull()
    }
}
