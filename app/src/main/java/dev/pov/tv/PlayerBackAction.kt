package dev.pov.tv

import androidx.media3.common.Player

// A paused frame may enter buffering during a seek. Idle, failed or ended playback is not a pause.
internal fun viewerPauseActive(everReady: Boolean, playWhenReady: Boolean, state: Int): Boolean =
    everReady && !playWhenReady && (state == Player.STATE_READY || state == Player.STATE_BUFFERING)

/**
 * Whether an interrupted seek preview should restart playback on return.
 * Only when the viewer was playing before the preview paused for scrubbing,
 * and only once the player is in the foreground again — never in the
 * background, and never over a manual pause (wasPlaying is false then).
 */
internal fun shouldResumeInterruptedSeek(wasPlayingBeforePreview: Boolean, foregroundNow: Boolean): Boolean =
    wasPlayingBeforePreview && foregroundNow

internal enum class PlayerBackAction { EXIT_PLAYER, DISMISS_SHEET, SHOW_CONTROLS, HIDE_CONTROLS }

/**
 * What Back does in the player, given the state the activity already tracks.
 * Seek previews and the loading screen keep their higher precedence in the activity.
 * On TV a viewer pause leaves at once; an explicitly opened sheet (Info, Episodes,
 * tracks, Streams) still closes first. Phone behaviour is unchanged.
 */
internal fun decidePlayerBack(
    isTv: Boolean,
    pausedByViewer: Boolean,
    sheetOpen: Boolean,
    controlsVisible: Boolean,
    controlsShownByBack: Boolean,
    live: Boolean = false,
): PlayerBackAction = when {
    sheetOpen -> PlayerBackAction.DISMISS_SHEET
    // A live channel has no place to lose and plays on where it was picked: one Back leaves.
    live -> PlayerBackAction.EXIT_PLAYER
    !isTv -> if (controlsVisible) PlayerBackAction.HIDE_CONTROLS else PlayerBackAction.EXIT_PLAYER
    pausedByViewer -> PlayerBackAction.EXIT_PLAYER
    !controlsVisible -> PlayerBackAction.SHOW_CONTROLS
    !controlsShownByBack -> PlayerBackAction.HIDE_CONTROLS
    else -> PlayerBackAction.EXIT_PLAYER
}
