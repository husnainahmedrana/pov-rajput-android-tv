package dev.pov.tv

/**
 * The speed the one shared mpv engine must run at for the current player, and what that player reports.
 *
 * mpv is shared for the whole app (see MpvPlayer's Engine), so its speed property outlives the player that set
 * it. A new player reports 1x until the viewer picks a speed; nothing wrote that 1x to mpv, so the next video
 * played at the previous video's speed while its control said 1x. Resetting when a player starts, applying each
 * new choice, and re-applying the player's own speed at every file load keep the engine and the reported speed
 * the same.
 */
internal class MpvPlaybackSpeed(private val applyToEngine: (Float) -> Unit) {
    var speed = 1f
        private set

    /** A new player starts at 1x: tell the shared engine at once, not only when a speed is next picked. */
    fun resetForNewPlayer() {
        speed = 1f
        applyToEngine(speed)
    }

    fun set(newSpeed: Float) {
        speed = newSpeed
        applyToEngine(speed)
    }

    /** The player's speed goes to the engine again as a file loads, so no earlier value survives the load. */
    fun applyOnLoad() {
        applyToEngine(speed)
    }
}
