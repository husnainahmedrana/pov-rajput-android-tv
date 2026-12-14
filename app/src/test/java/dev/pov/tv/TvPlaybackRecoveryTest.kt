package dev.pov.tv

import android.content.Intent
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TvPlaybackRecoveryTest {
    private val calls = mutableListOf<String>()
    private val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
        calls += method.name
        null
    } as Player

    @Test fun rendererRecoveryHonorsPauseAndHomeDuringTrackRestore() {
        val recovery = TvPlaybackRecovery(true)
        recovery.rendererReady(player, true) { assertTrue(it) }
        assertTrue(calls.isEmpty())
        recovery.changed(false, background = false, failed = false)
        var pending: Boolean? = null
        recovery.rendererReady(player, true) { pending = it }
        assertEquals(false, pending)
        recovery.rendererReady(player, false) { error("unexpected deferral") }
        assertTrue(calls.isEmpty())
        recovery.changed(true, background = false, failed = false)
        recovery.rendererReady(player, false) { error("unexpected deferral") }
        assertEquals(listOf("play"), calls)
    }

    @Test fun pausedReplacementRetriesWithoutPlay() {
        TvPlaybackRecovery(false).retry(player, inBackground = false) { error("unexpected deferral") }
        assertEquals(listOf("prepare"), calls)
    }

    @Test fun delayedRetryUsesLatestChoice() {
        val recovery = TvPlaybackRecovery(false)
        recovery.changed(true, background = false, failed = false)
        recovery.retry(player, inBackground = false) { error("unexpected deferral") }
        assertEquals(listOf("prepare", "play"), calls)
        calls.clear()
        recovery.changed(false, background = false, failed = false)
        recovery.retry(player, inBackground = false) { error("unexpected deferral") }
        assertEquals(listOf("prepare"), calls)
    }

    @Test fun backgroundRetryDefersBothChoicesWithoutStartingPlayback() {
        for (playing in listOf(true, false)) {
            val recovery = TvPlaybackRecovery(playing)
            recovery.changed(false, background = true, failed = false)
            var resume: Boolean? = null
            recovery.retry(player, inBackground = true) { resume = it }
            assertEquals(playing, resume)
            assertTrue(calls.isEmpty())
        }
    }

    @Test fun mpvUsesLaterPlayDespiteErrorPause() {
        val recovery = TvPlaybackRecovery(false)
        val next = Intent().putExtra("playWhenReady", false)
        recovery.changed(true, background = false, failed = false)
        recovery.changed(false, background = false, failed = true)
        recovery.applyToMpv(next)
        assertTrue(next.getBooleanExtra("playWhenReady", false))
    }

    @Test fun mpvKeepsLaterPauseDespitePlayingLaunchIntent() {
        val recovery = TvPlaybackRecovery(true)
        val next = Intent().putExtra("playWhenReady", true)
        recovery.changed(false, background = false, failed = false)
        recovery.applyToMpv(next)
        assertFalse(next.getBooleanExtra("playWhenReady", true))
    }

    @Test fun liveRetryAfterPauseReopensAtLiveEdgeWithoutPlaying() {
        val recovery = TvPlaybackRecovery(true)
        recovery.changed(false, background = false, failed = false)
        recovery.retry(player, inBackground = false, atLiveEdge = true) { error("unexpected deferral") }
        assertEquals(listOf("seekToDefaultPosition", "prepare"), calls)
    }

    @Test fun liveRetryAfterHomeWaitsForForeground() {
        val recovery = TvPlaybackRecovery(true)
        recovery.changed(false, background = true, failed = false)
        var pending: Boolean? = null
        recovery.retry(player, inBackground = true, atLiveEdge = true) { pending = it }
        assertEquals(true, pending)
        assertEquals(listOf("seekToDefaultPosition"), calls)
    }

    @Test fun playingLiveRetryReturnsToLiveEdge() {
        TvPlaybackRecovery(true).retry(player, false, atLiveEdge = true) { error("unexpected deferral") }
        assertEquals(listOf("seekToDefaultPosition", "prepare", "play"), calls)
    }

    // The phone live path now routes through this same deferral (InAppPlaybackSession.retrySource).
    @Test fun phoneLiveRetryAfterHomeDuringDelayDefersAndKeepsPlayChoice() {
        val recovery = TvPlaybackRecovery(true)
        // Home during the retry delay pauses in the background: not a user pause, choice stays play.
        recovery.changed(false, background = true, failed = false)
        var resume: Boolean? = null
        recovery.retry(player, inBackground = true, atLiveEdge = true) { resume = it }
        assertEquals(true, resume)
        assertEquals(listOf("seekToDefaultPosition"), calls)
    }

    @Test fun phoneLiveRetryKeepsPauseMadeDuringDelayBeforeHome() {
        val recovery = TvPlaybackRecovery(true)
        // The viewer pauses during the delay, then presses Home: the latest choice is pause.
        recovery.changed(false, background = false, failed = false)
        recovery.changed(false, background = true, failed = false)
        var resume: Boolean? = null
        recovery.retry(player, inBackground = true, atLiveEdge = true) { resume = it }
        assertEquals(false, resume)
        assertEquals(listOf("seekToDefaultPosition"), calls)
    }
}
