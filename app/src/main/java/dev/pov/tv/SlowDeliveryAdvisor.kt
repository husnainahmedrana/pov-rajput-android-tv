package dev.pov.tv

/**
 * Decides when repeated buffering means the link cannot keep up with this stream, so the player can say so and
 * suggest a wired connection or a lower-bitrate link. It never changes quality, providers or buffering.
 *
 * A stall counts only after playback has been ready once, and not when it follows a seek: seeking and the first
 * load buffer too, but neither proves the delivery rate is short. Advice needs all of: at least [MIN_STALLS]
 * stalls, at least [MIN_BUFFERING_MS] spent buffering, a first-to-last stall span of at least [MIN_SPAN_MS]
 * (a short burst of hiccups is not a sustained shortage) and buffering taking at least [MIN_SHARE_PERCENT] of
 * the time since the first counted stall, all inside a rolling [WINDOW_MS] window. Without new stalls the
 * evidence ages out of the window and the advice stops.
 *
 * All times are caller-supplied milliseconds, so tests drive it with a fixed clock.
 */
internal class SlowDeliveryAdvisor {
    private data class Stall(val startedMs: Long, val bufferingMs: Long)

    private val stalls = ArrayDeque<Stall>()
    private var armed = false
    private var excludeNextBuffering = false
    private var openSinceMs: Long? = null
    private var openExcluded = false

    /** A new stream: forget earlier stalls and wait for the first ready state again. */
    fun reset() {
        stalls.clear()
        armed = false
        excludeNextBuffering = false
        openSinceMs = null
        openExcluded = false
    }

    /** The viewer seeked: the wait that follows is the seek landing, not a delivery stall. */
    fun seeked() {
        excludeNextBuffering = true
        openSinceMs = null
        openExcluded = false
    }

    /** Buffering began. Duplicate calls while one is already open change nothing. */
    fun bufferingStarted(nowMs: Long) {
        if (openSinceMs != null) return
        openSinceMs = nowMs
        openExcluded = !armed || excludeNextBuffering
    }

    /**
     * Playback is ready again (or buffering otherwise ended): close any open stall, arm the counter and clear
     * the post-seek exclusion. Safe to call when no stall is open; that is how the first ready state arms it.
     */
    fun bufferingEnded(nowMs: Long) {
        val started = openSinceMs
        if (started != null && !openExcluded) {
            stalls.addLast(Stall(started, (nowMs - started).coerceAtLeast(0L)))
        }
        openSinceMs = null
        openExcluded = false
        excludeNextBuffering = false
        armed = true
    }

    /** Whether the evidence at [nowMs] shows a sustained delivery shortage. Prunes the rolling window. */
    fun shouldAdvise(nowMs: Long): Boolean {
        while (stalls.isNotEmpty() && nowMs - stalls.first().startedMs > WINDOW_MS) stalls.removeFirst()
        val open = openSinceMs
        val openCounted = open != null && !openExcluded
        if (stalls.size + (if (openCounted) 1 else 0) < MIN_STALLS) return false
        val firstStart = stalls.firstOrNull()?.startedMs ?: open ?: return false
        val lastStart = open?.takeIf { openCounted } ?: stalls.last().startedMs
        if (lastStart - firstStart < MIN_SPAN_MS) return false
        var bufferingMs = stalls.sumOf { it.bufferingMs }
        if (open != null && openCounted) bufferingMs += (nowMs - open).coerceAtLeast(0L)
        if (bufferingMs < MIN_BUFFERING_MS) return false
        val elapsed = (nowMs - firstStart).coerceAtLeast(1L)
        return bufferingMs * 100 >= elapsed * MIN_SHARE_PERCENT
    }

    companion object {
        const val WINDOW_MS = 120_000L
        const val MIN_STALLS = 3
        const val MIN_BUFFERING_MS = 15_000L
        const val MIN_SPAN_MS = 30_000L
        const val MIN_SHARE_PERCENT = 15L
    }
}
