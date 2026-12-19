package dev.pov.tv

import androidx.media3.exoplayer.ForwardingRenderer
import androidx.media3.exoplayer.Renderer
import java.util.Locale
import kotlin.math.abs

/**
 * Subtitle timing offset for the current video. Positive values show subtitles later, negative values earlier.
 * It resets for every new video, because each release is out of sync by its own amount.
 */
internal object SubtitleSync {
    /** Picking the heard line can fix big offsets (a different cut or intro), so the range is wide. */
    const val LIMIT_MS = 300_000L
    /** How long after a line starts the viewer presses OK, on average: taken off so the line lands where it is spoken. */
    const val REACTION_MS = 250L
    @Volatile var offsetMs: Long = 0L
        private set
    /** Speed of the subtitle's clock against the video's (a subtitle timed for 25 fps on a 23.976 fps video). */
    @Volatile var factor: Double = 1.0
        private set
    /** The viewer moved the timing by hand: automatic sync leaves it alone for this video. */
    @Volatile var manual = false
        private set
    /**
     * The added (online) subtitle the automatic correction was worked out for, and its stored answer.
     * Automatic sync belongs to that one subtitle: the file's own embedded subtitles keep their own timing,
     * so switching to them clears the correction and switching back brings the stored answer again.
     * Main-thread state (track changes, sync results and the picker all arrive there).
     */
    @Volatile var autoSubtitle = ""
        private set
    private var autoOffsetMs = 0L
    private var autoFactor = 1.0
    private var autoKnown = false
    private var autoActive = false

    fun reset() {
        offsetMs = 0L; factor = 1.0; manual = false
        autoSubtitle = ""; autoOffsetMs = 0L; autoFactor = 1.0; autoKnown = false; autoActive = false
    }
    fun adjust(stepMs: Long) { manual = true; offsetMs = (offsetMs + stepMs).coerceIn(-LIMIT_MS, LIMIT_MS) }
    /**
     * The viewer picked a subtitle line (timed at [lineStartMs] in the subtitle) and pressed OK as it was spoken, at
     * playback [positionMs]: shift so that line shows then. The clock speed ([factor]) is kept.
     */
    fun lineUp(lineStartMs: Long, positionMs: Long) {
        manual = true
        offsetMs = (positionMs - REACTION_MS - lineStartMs * factor).toLong().coerceIn(-LIMIT_MS, LIMIT_MS)
    }
    /** Where a subtitle line timed at [lineStartMs] shows in the video with the current correction. */
    fun shownAtMs(lineStartMs: Long): Long = (lineStartMs * factor).toLong() + offsetMs
    /** The viewer asked to line the subtitle up with the speech heard: its answer counts as their own setting. */
    fun applyHeard(offsetMs: Long, factor: Double) { manual = true; applyAuto(offsetMs, factor) }
    /** Auto sync's answer: a subtitle line timed at t shows at t × [factor] + [offsetMs]. */
    fun applyAuto(offsetMs: Long, factor: Double) {
        this.offsetMs = offsetMs.coerceIn(-LIMIT_MS, LIMIT_MS); this.factor = factor.takeIf { it in 0.9..1.1 } ?: 1.0
    }

    /** The subtitle-clock position to feed the renderer for a playback position: a line at t shows at t × factor + offset. */
    fun mappedPositionUs(positionUs: Long, offsetMs: Long = this.offsetMs, factor: Double = this.factor): Long =
        ((positionUs - offsetMs * 1000) / factor).toLong()

    /**
     * The chosen text track changed. [addedUrl] is the chosen subtitle's address when it is one Nabrio added,
     * or null for an embedded subtitle (or none). Returns true when automatic sync should run for this subtitle.
     * A correction worked out for one added subtitle is never left applied to another track.
     */
    fun autoTrackChanged(addedUrl: String?): Boolean {
        if (manual) return false
        if (addedUrl == null) {
            autoActive = false
            if (autoSubtitle.isNotEmpty()) applyAuto(0L, 1.0)
            return false
        }
        if (addedUrl == autoSubtitle) {
            autoActive = true
            if (autoKnown) applyAuto(autoOffsetMs, autoFactor)
            return false
        }
        autoSubtitle = addedUrl; autoOffsetMs = 0L; autoFactor = 1.0; autoKnown = false; autoActive = true
        applyAuto(0L, 1.0)                                    // a new subtitle starts from its own timing
        return true
    }

    /**
     * Automatic sync's answer for [url] (0 / 1.0 when it found nothing to correct). Stored for that subtitle and
     * applied only while it is the chosen track; returns true when it was applied now.
     */
    fun autoResult(url: String, offsetMs: Long, factor: Double): Boolean {
        if (manual || url != autoSubtitle) return false
        autoOffsetMs = offsetMs; autoFactor = factor; autoKnown = true
        if (!autoActive) return false
        applyAuto(offsetMs, factor)
        return true
    }

    fun label(value: Long = offsetMs): String = when {
        value == 0L -> "0.0 s"
        else -> (if (value > 0) "+" else "−") + String.format(Locale.US, "%.1f s", abs(value) / 1000.0)
    }
}

/** Renders text as if playback were [SubtitleSync.offsetMs] behind, so cues appear later (or earlier when negative). */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class SubtitleSyncRenderer(val inner: Renderer) : ForwardingRenderer(inner) {
    private var appliedOffsetMs = 0L
    private var appliedFactor = 1.0

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val offsetMs = SubtitleSync.offsetMs; val factor = SubtitleSync.factor
        if (offsetMs != appliedOffsetMs || factor != appliedFactor) {
            // The correction changed since the last render (auto sync applied, or a manual step). The inner
            // renderer caches cues decoded under the old shifted timeline and only outputs a cue when its
            // decoded sample covers the fed position, so a changed correction can leave the covering cue
            // decoded but never shown. One render at the old position lets it output that cue first.
            super.render(SubtitleSync.mappedPositionUs(positionUs, appliedOffsetMs, appliedFactor), elapsedRealtimeUs)
            appliedOffsetMs = offsetMs; appliedFactor = factor
        }
        super.render(SubtitleSync.mappedPositionUs(positionUs, offsetMs, factor), elapsedRealtimeUs)
    }
}
