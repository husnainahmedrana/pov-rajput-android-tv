package dev.pov.tv

/**
 * Progress of one video playing on a Cast device (a Chromecast or Google TV), from the position the device reports:
 * Continue Watching every 15 s and when it stops, and the trackers' scrobbles (start when it plays, pause, stop at the end).
 *
 * The Cast code calls [update] whenever the device reports and [finish] once when the video is replaced, stopped, or the
 * device disconnects. Saving and scrobbling go through [save] and [scrobble], which the caller runs off the main thread.
 */
internal class CastProgress(
    private val save: (positionMs: Long, durationMs: Long) -> Unit,
    private val scrobble: (action: String, percent: Double) -> Unit,
    private val begin: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    enum class State { BUFFERING, PLAYING, PAUSED, ENDED }

    private var started = false
    private var playing = false
    private var finished = false
    private var lastSave = 0L
    private var position = 0L
    private var duration = 0L

    @Synchronized fun update(state: State, positionMs: Long, durationMs: Long) {
        if (finished) return
        if (durationMs > 0) duration = durationMs
        if (positionMs >= 0) position = positionMs
        when (state) {
            State.BUFFERING -> Unit
            State.PLAYING -> {
                if (!started) { started = true; begin() }
                if (!playing) { playing = true; scrobble("start", percent()) }
                if (now() - lastSave >= SAVE_MS) { lastSave = now(); saveNow() }
            }
            State.PAUSED -> if (started && playing) {
                playing = false; saveNow(); scrobble("pause", percent())
            }
            State.ENDED -> {
                if (duration > 0) position = duration
                end()
            }
        }
    }

    /** The video was stopped or replaced, or the device went away: where it got to is final. */
    @Synchronized fun finish() { if (!finished) end() }

    private fun end() {
        finished = true
        if (!started) return
        saveNow()
        // From 80% the trackers count it as watched; earlier, a stop is kept as paused progress.
        scrobble("stop", percent())
        playing = false
    }

    private fun saveNow() { if (duration > 0) save(position.coerceIn(0, duration), duration) }
    private fun percent(): Double = if (duration > 0) (position.toDouble() * 100 / duration).coerceIn(0.0, 100.0) else 0.0

    private companion object { const val SAVE_MS = 15_000L }
}
