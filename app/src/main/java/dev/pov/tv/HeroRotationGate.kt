package dev.pov.tv

/**
 * Timed Home billboard rotation gate (TV-008).
 *
 * Opening Home puts focus on Play without any key press, so focus alone must not stop the
 * rotation. Once the viewer presses a directional key, focus on a banner action freezes the
 * title under that action until focus leaves the actions; rotation then resumes on its own
 * (focus in the shelves is already paused by the caller's shelf check, and the banner follows
 * the focused card there). Manual moves (swipe, trailer end) never consult this gate.
 */
internal class HeroRotationGate(private val clock: () -> Long = { android.os.SystemClock.uptimeMillis() }) {
    private var directionalInteraction = false
    private var lastKeyAt = 0L

    fun onDirectionalKey() {
        directionalInteraction = true
        lastKeyAt = clock()
    }

    /** A new hero starts unfrozen, so idle rotation runs until the first directional key. */
    fun reset() {
        directionalInteraction = false
    }

    /**
     * Held while the viewer is on the actions and still pressing keys; once the remote has been still for
     * [IDLE_RESUME_MS] the banner moves on again (it used to stay on one title for good).
     */
    fun allowsTimedRotation(focusInActions: Boolean): Boolean =
        !(directionalInteraction && focusInActions && clock() - lastKeyAt < IDLE_RESUME_MS)

    companion object { const val IDLE_RESUME_MS = 7_000L }
}
