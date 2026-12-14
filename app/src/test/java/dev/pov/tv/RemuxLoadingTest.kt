package dev.pov.tv

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class RemuxLoadingTest {
    private class Delegate : LoadControl by DefaultLoadControl() {
        var full = false
        override fun shouldContinueLoading(parameters: LoadControl.Parameters) = !full
        override fun shouldStartPlayback(parameters: LoadControl.Parameters) = parameters.bufferedDurationUs >= 1_000_000L
    }

    private val delegate = Delegate()
    private var bytes: Long? = 1_090_750_917L
    private val guard = RebufferGuard(delegate, fileSizeBytes = { bytes }, highBitrateStartMs = 6_000L)
    private val timeline = SinglePeriodTimeline(72_126_000L, true, false, false, null, MediaItem.EMPTY)
    private fun start(ms: Long, stalled: Boolean = false) = guard.shouldStartPlayback(
        LoadControl.Parameters(PlayerId.UNSET, timeline, MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0)),
            0L, ms * 1000L, 1f, true, stalled, C.TIME_UNSET, C.TIME_UNSET))

    @Test fun initialWaitDoesNotRepeatOnSeek() {
        assertFalse(start(1_000))
        assertTrue(start(6_000))
        assertTrue(start(1_000))
    }

    @Test fun shortfallHasABoundedStartupWait() {
        assertFalse(start(2_500))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5))
        assertTrue(start(2_500))
    }

    @Test fun stallsRebuildMoreCushionAndRespectTheByteCap() {
        assertTrue(start(6_000))
        assertFalse(start(8_000, true))
        assertTrue(start(10_000, true))
        assertFalse(start(10_000, true))
        assertTrue(start(12_000, true))
        delegate.full = true
        assertTrue(start(1_500, true))
    }

    @Test fun seekDoesNotCountAsAStall() {
        assertTrue(start(6_000))
        guard.ready()
        guard.seeked()
        assertTrue(start(2_000, true))
        guard.ready()
        assertFalse(start(8_000, true))
        assertTrue(start(10_000, true))
    }

    @Test fun bufferedSeekDoesNotArmTheNextStall() {
        assertTrue(start(6_000))
        guard.ready()
        guard.seeked(alreadyReady = true)
        // The next real stall rebuilds the first-stall cushion, not the 2 s seek resume.
        assertFalse(start(8_000, true))
        assertTrue(start(10_000, true))
    }

    @Test fun seekingToUnbufferedStillResumesShort() {
        assertTrue(start(6_000))
        guard.ready()
        guard.seeked(alreadyReady = false)
        assertTrue(start(2_000, true))
        guard.ready()
        assertFalse(start(8_000, true))
        assertTrue(start(10_000, true))
    }

    @Test fun ordinaryFilesKeepTheFullBufferFloor() {
        bytes = 225_000_000L
        delegate.full = true
        assertTrue(start(1_000))
        assertFalse(start(1_500, true))
        assertTrue(start(2_000, true))
    }

    @Test fun missingSizeKeepsNormalStartup() {
        bytes = null
        assertTrue(start(1_000))
    }
}
