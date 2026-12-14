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
internal class HeroRotationGate {
    private var directionalInteraction = false

    fun onDirectionalKey() {
        directionalInteraction = true
    }

    /** A new hero starts unfrozen, so idle rotation runs until the first directional key. */
    fun reset() {
        directionalInteraction = false
    }

    fun allowsTimedRotation(focusInActions: Boolean): Boolean = !(directionalInteraction && focusInActions)
}
