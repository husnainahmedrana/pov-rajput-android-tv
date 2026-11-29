package dev.pov.tv

import android.os.SystemClock
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Waits for a bigger cushion after a stall, and a bigger one again when stalls repeat: 10 s of video after the first,
 * 20 s after a second within five minutes, then 30 s. After five calm minutes it is back to Media3's own 5 s.
 *
 * A link whose download only just keeps up with the film's bitrate otherwise resumes with a few seconds in hand, drains
 * them at the next busy scene and stalls again every few seconds. A good connection never stalls, so never waits.
 *
 * Every LoadControl method is forwarded by hand: Kotlin's `by` delegation skips Java default methods, and Media3's
 * defaults throw ("getBackBufferDurationUs not implemented" crashed the player on 6685).
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class RebufferGuard(
    private val delegate: LoadControl,
    /**
     * Starting (and after a seek): play once this long has been spent waiting, with at least [QUICK_MIN_US] buffered,
     * even if the delegate's bigger start buffer isn't full yet. A light file fills it quickly anyway; a heavy one (4K on
     * a slow line, about 15 s for 5.5 s of video) no longer waits for all of it. Null: the delegate alone decides.
     */
    private val quickStartMs: Long? = null,
    /**
     * Whether the quick start applies to this video: only a heavy one (4K), where the line's speed is what keeps the
     * start buffer from filling. On a light file a slow start means slow articles, and starting early then froze the
     * picture at 0:03; there the full start buffer is waited for.
     */
    private val quickStartIf: () -> Boolean = { true },
) : LoadControl {
    private val stalls = ArrayDeque<Long>()
    private var wasRebuffering = false
    private var waitingSince = 0L
    /** The viewer just seeked: play again with [SEEK_START_US] buffered, set by [seeked] until playback resumes. */
    @Volatile private var afterSeek = false

    /**
     * Called on a seek. Resuming there waits for [SEEK_START_US] (2 s), never the stall cushion: the viewer is watching the
     * screen for it, and after the keyframe gap a 4K file took 9–12 s to buffer 3 s on a 13 Mbit/s line (2026-11-28).
     * A stall afterwards still rebuilds the full cushion.
     */
    fun seeked() { afterSeek = true; waitingSince = 0L }
    /** Playing again (a seek inside what was buffered never asks [shouldStartPlayback]): a later wait is a real stall. */
    fun ready() { afterSeek = false }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        // A seek is never a stall, whatever the player calls the wait: a seek made while playing came as "rebuffering",
        // counted as a stall and waited for the growing stall cushion (16 s, then 22 s, then 38 s, 2026-11-29).
        if (afterSeek) {
            wasRebuffering = false
            if (parameters.bufferedDurationUs >= SEEK_START_US || delegate.shouldStartPlayback(parameters)) { waitingSince = 0L; afterSeek = false; return true }
            return false
        }
        if (!parameters.rebuffering) {
            wasRebuffering = false
            if (delegate.shouldStartPlayback(parameters)) { waitingSince = 0L; return true }
            val quick = quickStartMs ?: return false
            val now = SystemClock.elapsedRealtime()
            if (waitingSince == 0L) waitingSince = now
            if (now - waitingSince >= quick && parameters.bufferedDurationUs >= QUICK_MIN_US && runCatching(quickStartIf).getOrDefault(false)) {
                waitingSince = 0L; return true
            }
            return false
        }
        waitingSince = 0L
        val now = SystemClock.elapsedRealtime()
        if (!wasRebuffering) {
            wasRebuffering = true
            stalls.addLast(now)
            while (stalls.isNotEmpty() && now - stalls.first() > CALM_MS) stalls.removeFirst()
        }
        val needUs = (cushionMs(stalls.size) * 1000L / parameters.playbackSpeed.coerceAtLeast(0.1f)).toLong()
        // The buffer can't grow any more (the delegate's byte limit): play with what there is.
        val full = !delegate.shouldContinueLoading(parameters) && parameters.bufferedDurationUs >= FULL_BUFFER_FLOOR_US
        val ready = (parameters.bufferedDurationUs >= needUs || full) && (delegate.shouldStartPlayback(parameters) || full)
        if (ready) wasRebuffering = false
        return ready
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean = delegate.shouldContinueLoading(parameters)
    override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long): Boolean =
        delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)
    override fun onPrepared(playerId: PlayerId) { waitingSince = 0L; delegate.onPrepared(playerId) }
    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        delegate.onTracksSelected(parameters, trackGroups, trackSelections)
    override fun onTracksSelected(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, renderers: Array<out Renderer>,
                                  trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        delegate.onTracksSelected(playerId, timeline, mediaPeriodId, renderers, trackGroups, trackSelections)
    override fun onStopped(playerId: PlayerId) { waitingSince = 0L; delegate.onStopped(playerId) }
    override fun onReleased(playerId: PlayerId) = delegate.onReleased(playerId)
    override fun getAllocator(playerId: PlayerId): Allocator = delegate.getAllocator(playerId)
    override fun getBackBufferDurationUs(playerId: PlayerId): Long = delegate.getBackBufferDurationUs(playerId)
    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = delegate.retainBackBufferFromKeyframe(playerId)

    companion object {
        private const val CALM_MS = 5 * 60_000L
        private const val FULL_BUFFER_FLOOR_US = 2_000_000L
        /** Buffered video that a quick start still needs (the player's usual start amount). */
        private const val QUICK_MIN_US = 2_500_000L
        /** Buffered video that resuming after a seek needs ([seeked]). */
        private const val SEEK_START_US = 2_000_000L
        /** Usenet: waiting this long for the full start buffer is enough (see quickStartMs). */
        const val USENET_QUICK_START_MS = 3_500L

        /** The cushion to rebuild before playing again after [recentStalls] stalls in the last five minutes. */
        fun cushionMs(recentStalls: Int): Long = when {
            // Grows more gently than it did (5/10/20/30 s): a third short hiccup no longer meant a 20 s wait.
            recentStalls <= 0 -> 4_000
            recentStalls == 1 -> 6_000
            recentStalls == 2 -> 8_000
            else -> 10_000
        }
    }
}
