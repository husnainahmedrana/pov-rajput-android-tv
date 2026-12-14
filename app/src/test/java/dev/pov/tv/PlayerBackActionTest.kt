package dev.pov.tv

import org.junit.Assert.assertEquals
import androidx.media3.common.Player
import org.junit.Test

class PlayerBackActionTest {
    @Test fun `a paused ready video stays paused during rebuffer and Back exits`() {
        for (state in listOf(Player.STATE_READY, Player.STATE_BUFFERING)) {
            val paused = viewerPauseActive(true, false, state)
            assertEquals(true, paused)
            assertEquals(PlayerBackAction.EXIT_PLAYER, decide(pausedByViewer = paused, controlsVisible = true))
            assertEquals(false, viewerPauseActive(true, true, state))
        }
    }

    @Test fun `first load and expired players do not suppress playback on a replacement link`() {
        assertEquals(false, viewerPauseActive(false, false, Player.STATE_BUFFERING))
        assertEquals(false, viewerPauseActive(true, false, Player.STATE_IDLE))
        assertEquals(false, viewerPauseActive(true, false, Player.STATE_ENDED))
    }

    @Test fun `interrupted seek resumes only a playing viewer once foreground again`() {
        assertEquals(true, shouldResumeInterruptedSeek(wasPlayingBeforePreview = true, foregroundNow = true))
        assertEquals(false, shouldResumeInterruptedSeek(wasPlayingBeforePreview = false, foregroundNow = true))
        assertEquals(false, shouldResumeInterruptedSeek(wasPlayingBeforePreview = true, foregroundNow = false))
        assertEquals(false, shouldResumeInterruptedSeek(wasPlayingBeforePreview = false, foregroundNow = false))
    }

    @Test fun `stream replacement respects viewer pause but not error or background pauses`() {
        assertEquals(false, replacementShouldPlay(paused = true, failed = false, resumeOnReturn = false))
        assertEquals(true, replacementShouldPlay(paused = true, failed = true, resumeOnReturn = false))
        assertEquals(true, replacementShouldPlay(paused = true, failed = false, resumeOnReturn = true))
        assertEquals(true, replacementShouldPlay(paused = false, failed = false, resumeOnReturn = false))
    }

    private fun decide(
        isTv: Boolean = true,
        pausedByViewer: Boolean = false,
        sheetOpen: Boolean = false,
        controlsVisible: Boolean = false,
        controlsShownByBack: Boolean = false,
    ) = decidePlayerBack(isTv, pausedByViewer, sheetOpen, controlsVisible, controlsShownByBack)

    // TV-014: one Back leaves a paused video, whatever the controls are doing.
    @Test fun `tv paused exits at once when controls are visible`() {
        assertEquals(PlayerBackAction.EXIT_PLAYER, decide(pausedByViewer = true, controlsVisible = true))
    }

    @Test fun `tv paused exits at once when controls are hidden`() {
        assertEquals(PlayerBackAction.EXIT_PLAYER, decide(pausedByViewer = true, controlsVisible = false))
    }

    @Test fun `tv paused with a real sheet open dismisses the sheet first`() {
        assertEquals(
            PlayerBackAction.DISMISS_SHEET,
            decide(pausedByViewer = true, sheetOpen = true, controlsVisible = true),
        )
    }

    // Active playback keeps the bring-up, put-away, then leave sequence.
    @Test fun `tv playing shows controls when they are hidden`() {
        assertEquals(PlayerBackAction.SHOW_CONTROLS, decide(controlsVisible = false))
    }

    @Test fun `tv playing hides controls that came up on their own`() {
        assertEquals(PlayerBackAction.HIDE_CONTROLS, decide(controlsVisible = true))
    }

    @Test fun `tv playing leaves when controls came up by back`() {
        assertEquals(PlayerBackAction.EXIT_PLAYER, decide(controlsVisible = true, controlsShownByBack = true))
    }

    // Phone behaviour is unchanged by the paused shortcut.
    @Test fun `phone paused hides showing controls first`() {
        assertEquals(
            PlayerBackAction.HIDE_CONTROLS,
            decide(isTv = false, pausedByViewer = true, controlsVisible = true),
        )
    }

    @Test fun `phone paused leaves when controls are hidden`() {
        assertEquals(
            PlayerBackAction.EXIT_PLAYER,
            decide(isTv = false, pausedByViewer = true, controlsVisible = false),
        )
    }

    @Test fun `phone with a sheet open dismisses the sheet first`() {
        assertEquals(
            PlayerBackAction.DISMISS_SHEET,
            decide(isTv = false, sheetOpen = true, controlsVisible = true),
        )
    }
}
