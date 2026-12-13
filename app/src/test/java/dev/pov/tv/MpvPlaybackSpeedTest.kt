package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Test

class MpvPlaybackSpeedTest {
    @Test fun `a new player resets the shared engine to 1x instead of keeping the last speed`() {
        var engineSpeed = 1f
        val apply: (Float) -> Unit = { engineSpeed = it }

        val firstPlayer = MpvPlaybackSpeed(apply)
        firstPlayer.set(1.5f)
        assertEquals(1.5f, engineSpeed, 0f)

        // The next video gets a new player in the same app process, with the same shared engine behind it.
        val nextPlayer = MpvPlaybackSpeed(apply)
        nextPlayer.resetForNewPlayer()

        assertEquals(1f, nextPlayer.speed, 0f)
        assertEquals(1f, engineSpeed, 0f)
    }

    @Test fun `choosing a speed applies it to the engine and reports it`() {
        var engineSpeed = 1f
        val player = MpvPlaybackSpeed { engineSpeed = it }

        player.set(1.5f)
        assertEquals(1.5f, player.speed, 0f)
        assertEquals(1.5f, engineSpeed, 0f)

        player.set(1f)
        assertEquals(1f, player.speed, 0f)
        assertEquals(1f, engineSpeed, 0f)
    }

    @Test fun `loading a file reapplies the player speed over a stale engine value`() {
        var engineSpeed = 1.5f // Left behind by the previous video in the shared engine.
        val player = MpvPlaybackSpeed { engineSpeed = it }

        player.applyOnLoad()
        assertEquals(1f, engineSpeed, 0f)

        player.set(1.5f)
        engineSpeed = 1f // The engine drifted; the next load puts the player's own choice back.
        player.applyOnLoad()
        assertEquals(1.5f, engineSpeed, 0f)
    }
}
