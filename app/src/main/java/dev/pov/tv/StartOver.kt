package dev.pov.tv

/**
 * Start over: the title (identity key) whose next playback begins at 0:00, ignoring saved progress.
 * Armed when the viewer picks Start over, which opens that title's link list; picking a link there
 * plays from the start. Leaving the link list without picking (Back, or switching destination)
 * cancels it, so a later ordinary Play resumes the saved position instead.
 */
internal class StartOver {
    private var armedKey: String? = null

    fun arm(key: String) { armedKey = key }

    /** Disarm: the next playback resumes saved progress again. */
    fun cancel() { armedKey = null }

    /** True when playback of [key] should start at 0:00 because Start over was picked for it. */
    fun appliesTo(key: String?): Boolean = key != null && armedKey == key
}
