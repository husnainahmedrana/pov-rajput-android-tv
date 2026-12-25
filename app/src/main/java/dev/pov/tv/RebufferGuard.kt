package dev.pov.tv

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator

/**
 * Rebuilds a larger cushion after repeated stalls within five minutes. High-bitrate files can use up to 12 s.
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
    /** Safely published file size (volatile reads only, never the player). Null: high-bitrate feature off. */
    private val fileSizeBytes: (() -> Long?)? = null,
    /** Once-only first-start target for a high-bitrate file; 0 = off. */
    private val highBitrateStartMs: Long = 0L,
) : LoadControl {
    private val stalls = ArrayDeque<Long>()
    private var wasRebuffering = false
    private var waitingSince = 0L
    /** The viewer just seeked: play again with [SEEK_START_US] buffered, set by [seeked] until playback resumes. */
    @Volatile private var afterSeek = false
    /** Reused timeline window for the file length; this guard is only called from the loading thread. */
    private val windowScratch = Timeline.Window()
    private var highStartWaitingSince = 0L
    /** High-bitrate first start applies once only: set on the first start (any path), never again after seeks. */
    @Volatile private var highStartUsed = false

    /**
     * Called on a seek. Resuming there waits for [SEEK_START_US] (2 s), never the stall cushion: the viewer is watching the
     * screen for it, and after the keyframe gap a 4K file took 9–12 s to buffer 3 s on a 13 Mbit/s line (2026-11-28).
     * A stall afterwards still rebuilds the full cushion.
     */
    fun seeked(alreadyReady: Boolean = false) {
        // A seek within buffered media can stay READY without another state callback.
        afterSeek = !alreadyReady
        waitingSince = 0L
    }
    /** Playing again (a seek inside what was buffered never asks [shouldStartPlayback]): a later wait is a real stall. */
    fun ready() { afterSeek = false; highStartUsed = true }

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        // A seek is never a stall, whatever the player calls the wait: a seek made while playing came as "rebuffering",
        // counted as a stall and waited for the growing stall cushion (16 s, then 22 s, then 38 s, 2026-11-29).
        if (afterSeek) {
            wasRebuffering = false
            if (parameters.bufferedDurationUs >= SEEK_START_US || delegate.shouldStartPlayback(parameters)) { waitingSince = 0L; afterSeek = false; highStartUsed = true; return true }
            return false
        }
        if (!parameters.rebuffering) {
            wasRebuffering = false
            // Once only, before the first start: wait for the high-bitrate target. Unknown/short falls back to
            // the delegate; a full buffer (byte cap) starts at once, even under 2 s; a wall-clock escape covers slow lines.
            val sizeProvider = fileSizeBytes
            val startTargetMs = if (sizeProvider == null || highBitrateStartMs <= 0L || highStartUsed) 0L
                else highBitrateStartTargetMs(runCatching(sizeProvider).getOrNull(), timelineDurationUs(parameters), highBitrateStartMs)
            if (startTargetMs > 0) {
                if (parameters.bufferedDurationUs >= startTargetMs * 1000L) { highStartUsed = true; highStartWaitingSince = 0L; waitingSince = 0L; return true }
                if (parameters.bufferedDurationUs > 0 && !delegate.shouldContinueLoading(parameters)) { highStartUsed = true; highStartWaitingSince = 0L; waitingSince = 0L; return true }
                val nowStart = SystemClock.elapsedRealtime()
                if (highStartWaitingSince == 0L) highStartWaitingSince = nowStart
                if (nowStart - highStartWaitingSince >= HIGH_START_ESCAPE_MS && parameters.bufferedDurationUs >= QUICK_MIN_US) {
                    highStartUsed = true; highStartWaitingSince = 0L; waitingSince = 0L; return true
                }
                return false
            }
            highStartWaitingSince = 0L
            if (delegate.shouldStartPlayback(parameters)) { waitingSince = 0L; highStartUsed = true; return true }
            val quick = quickStartMs ?: return false
            val now = SystemClock.elapsedRealtime()
            if (waitingSince == 0L) waitingSince = now
            if (now - waitingSince >= quick && parameters.bufferedDurationUs >= QUICK_MIN_US && runCatching(quickStartIf).getOrDefault(false)) {
                waitingSince = 0L; highStartUsed = true; return true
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
        // High-bitrate cushion (10 s, then 12 s); unknown keeps the usual cushion.
        val cushionSize = fileSizeBytes?.let { runCatching(it).getOrNull() }
        val durationUs = if (cushionSize == null) 0L else timelineDurationUs(parameters)
        val needMs = effectiveCushionMs(stalls.size, cushionSize, durationUs)
        val needUs = (needMs * 1000L / parameters.playbackSpeed.coerceAtLeast(0.1f)).toLong()
        // Full buffer: play with what there is. With the feature on, any buffered amount counts (no 2 s floor),
        // so a byte-capped buffer under 2 s can never stick.
        val full = !delegate.shouldContinueLoading(parameters) &&
            (parameters.bufferedDurationUs >= FULL_BUFFER_FLOOR_US || (isHighBitrate(cushionSize, durationUs) && parameters.bufferedDurationUs > 0L))
        val ready = (parameters.bufferedDurationUs >= needUs || full) && (delegate.shouldStartPlayback(parameters) || full)
        if (ready) { wasRebuffering = false; highStartUsed = true }
        return ready
    }

    /** File length from the parameters' timeline (never a player call from this thread), or 0 when unknown. */
    private fun timelineDurationUs(parameters: LoadControl.Parameters): Long {
        val timeline = parameters.timeline
        if (timeline.windowCount != 1) return 0L
        val durationUs = runCatching { timeline.getWindow(0, windowScratch).durationUs }.getOrDefault(C.TIME_UNSET)
        return if (windowScratch.isLive || windowScratch.isDynamic || durationUs <= 0L) 0L else durationUs
    }

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean {
        // Several news providers: whether the quickest one alone keeps up ([dev.pov.tv.usenet.ProviderChain]).
        dev.pov.tv.usenet.PlayerBuffer.tell(parameters.bufferedDurationUs / 1000)
        return delegate.shouldContinueLoading(parameters)
    }
    override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, bufferedDurationUs: Long): Boolean =
        delegate.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)
    override fun onPrepared(playerId: PlayerId) { waitingSince = 0L; highStartWaitingSince = 0L; delegate.onPrepared(playerId) }
    override fun onTracksSelected(parameters: LoadControl.Parameters, trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        delegate.onTracksSelected(parameters, trackGroups, trackSelections)
    override fun onTracksSelected(playerId: PlayerId, timeline: Timeline, mediaPeriodId: MediaSource.MediaPeriodId, renderers: Array<out Renderer>,
                                  trackGroups: TrackGroupArray, trackSelections: Array<out ExoTrackSelection?>) =
        delegate.onTracksSelected(playerId, timeline, mediaPeriodId, renderers, trackGroups, trackSelections)
    override fun onStopped(playerId: PlayerId) { waitingSince = 0L; highStartWaitingSince = 0L; delegate.onStopped(playerId) }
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
        /** At or above this average bitrate (80 Mbit/s) a file counts as high-bitrate; common 25 Mbit/s titles do not. */
        const val HIGH_BITRATE_BPS = 80_000_000L
        const val HIGH_BITRATE_START_MS = 6_000L
        const val HIGH_FIRST_CUSHION_MS = 10_000L
        const val HIGH_REPEAT_CUSHION_MS = 12_000L
        private const val HIGH_START_ESCAPE_MS = 4_000L

        internal fun averageBitrateBps(sizeBytes: Long?, durationUs: Long): Long? {
            val size = sizeBytes ?: return null
            if (size <= 0L || durationUs <= 0L) return null
            if (size > Long.MAX_VALUE / 8_000_000L) return Long.MAX_VALUE
            return size * 8_000_000L / durationUs
        }

        internal fun isHighBitrate(sizeBytes: Long?, durationUs: Long): Boolean =
            (averageBitrateBps(sizeBytes, durationUs) ?: 0L) >= HIGH_BITRATE_BPS

        /** [configuredMs] only for a measurably high-bitrate file longer than the target; otherwise 0. */
        internal fun highBitrateStartTargetMs(sizeBytes: Long?, durationUs: Long, configuredMs: Long): Long =
            if (configuredMs > 0L && durationUs > configuredMs * 1000L && isHighBitrate(sizeBytes, durationUs)) configuredMs else 0L

        /** 10 s / 12 s cushion on a high-bitrate file (capped at its length); otherwise [cushionMs]. */
        internal fun effectiveCushionMs(recentStalls: Int, sizeBytes: Long?, durationUs: Long): Long {
            val base = cushionMs(recentStalls)
            if (!isHighBitrate(sizeBytes, durationUs)) return base
            val wanted = if (recentStalls <= 1) HIGH_FIRST_CUSHION_MS else HIGH_REPEAT_CUSHION_MS
            val durationMs = durationUs / 1000L
            return if (durationMs > 0L) minOf(wanted, durationMs) else wanted
        }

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
