package dev.pov.tv

/**
 * When a finished category browse may (and may not) replace the search page grid.
 *
 * Typing takes the grid over only at [LIVE_MIN_LENGTH] trimmed characters or more, and only in Titles mode:
 * below that, or in Usenet/AI mode, the live fallback runs the category browse instead. The browse completion
 * must use this same rule. Guarding on any non-blank field stranded the grid on Loading for a one-letter query:
 * the browse result was dropped, and the fallback browse hit the same guard on completion.
 */
internal object SearchBrowseGate {
    /** Trimmed characters from which live Titles results replace the category grid. */
    const val LIVE_MIN_LENGTH = 2

    /** A live Titles search owns the grid: typed long enough, and neither Usenet nor AI mode is on. */
    fun liveSearchActive(typed: String, usenet: Boolean, ai: Boolean): Boolean =
        typed.trim().length >= LIVE_MIN_LENGTH && !usenet && !ai

    /**
     * Show a finished browse (or its load failure) when its page and category are still current and no live
     * search has taken the grid over. A blocked success is still cached by the caller, so clearing the field
     * back under [LIVE_MIN_LENGTH] shows it instantly instead of loading again.
     */
    fun shouldShowBrowse(pageCurrent: Boolean, browseStillSelected: Boolean, typed: String, usenet: Boolean, ai: Boolean): Boolean =
        pageCurrent && browseStillSelected && !liveSearchActive(typed, usenet, ai)
}
