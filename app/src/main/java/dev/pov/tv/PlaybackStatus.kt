package dev.pov.tv

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/**
 * What the built-in player is doing before the picture appears, for the loading screen: "Getting the NZB", "Connecting
 * to Real-Debrid", "Checking the release is complete"… Written by whoever is working (the Usenet engine, the session),
 * read by the player screen a few times a second. Only short, translated sentences: never addresses or keys.
 */
internal object PlaybackStatus {
    @Volatile var stage: String? = null
        private set
    /** A Usenet release's format once it is open ("7z 🔒 · 29 parts", "RAR · 104 parts", "Single file"), for the loading card. */
    @Volatile var format: String? = null

    /** What is being waited for right now ("Waiting for TorBox…", "Opening the release on Eweka"): shown only once the start is slow. */
    @Volatile private var detail: String? = null
    @Volatile private var openedAt = 0L
    @Volatile private var onCard = false
    private const val SLOW_MS = 10_000L

    /** An opening card comes up: the wait counts from here, on into the player. */
    fun opens() { openedAt = android.os.SystemClock.elapsedRealtime(); onCard = true; stage = null }
    fun reset(first: String? = null) {
        if (!onCard) openedAt = android.os.SystemClock.elapsedRealtime()
        onCard = false; stage = first; format = null
    }
    /** Shown at once, whatever it is (peer to peer: peers and speed). */
    fun stage(text: String) { stage = text }
    /** One of the quick steps of opening a link; only a slow start names it. */
    fun step(text: String?) { detail = text }

    /** The one sentence for a normal start, the same on the opening card and the player's loading screen. */
    fun preparing(): String = L10n.tr(R.string.tc_preparing_your_video, "Preparing your video…")
    /** The sentence to show now: [preparing], or after [SLOW_MS] what the wait is for. */
    fun line(): String = stage?.takeIf { it != preparing() }
        ?: detail?.takeIf { android.os.SystemClock.elapsedRealtime() - openedAt >= SLOW_MS } ?: preparing()

    /** The first line while a link opens. Peer to peer names its peers; anything else is [preparing], see [waitingFor]. */
    fun connecting(url: String, service: String?, provider: String?): String = when {
        // A news-server link reports its own steps.
        dev.pov.tv.data.UsenetLinks.isNzb(url) -> { detail = null; preparing() }
        // P2P: the engine on this device fetches from peers; the player updates this with peers and speed.
        dev.pov.tv.data.P2pEngine.ADDRESS.matches(url) -> L10n.tr(R.string.tc_connecting_to_peers, "Connecting to other peers…")
        InAppPlaybackSession.isEasynewsWeb(url) -> waitingFor("Easynews Web")
        else -> waitingFor(service?.let(dev.pov.tv.data.DebridServices::name) ?: provider?.trim()?.takeIf { it.isNotBlank() }?.take(40)
            ?: L10n.tr(R.string.t_status_video_server, "the video server"))
    }
    /** [preparing], with [name] as what a slow start turns out to wait for. */
    fun waitingFor(name: String): String { detail = L10n.tr(R.string.tc_waiting_for_x, "Waiting for %1\$s…", name); return preparing() }

    /** A cloud service's own progress line: its quick steps read as [preparing], a real wait (caching, unpacking) as itself. */
    fun quiet(context: Context, line: String): String =
        if (QUICK.any { context.getString(it) == line }) preparing() else line
    private val QUICK = listOf(R.string.t_getting_the_nzb, R.string.t_checking_torbox, R.string.t_waiting_for_torbox, R.string.t_sending_it_to_deepbrid,
        R.string.tc_checking_offcloud, R.string.tc_sending_the_nzb_to_offcloud)

    /** The loading card's words for how a release is stored ([dev.pov.tv.usenet.UsenetMedia.Opened.kind]); the lock follows the format. */
    fun usenetFormat(kind: String): String {
        val parts = Regex("(\\d+) parts").find(kind)?.groupValues?.get(1)?.let { " · $it parts" }.orEmpty()
        return when {
            kind.startsWith("7z") -> (if ("encrypted" in kind) "7z 🔒" else "7z") + parts
            kind.startsWith("RAR") -> "RAR$parts"
            kind.startsWith("split") -> "Split file$parts"
            else -> "Single file"
        }
    }
}

/**
 * Nabrio's frame strip: 24 small frames under the title. While there's nothing to measure, one lit frame travels along
 * it; once there is, it fills with the theme's colour. Used on the player's loading screen.
 */
internal class FrameStrip(context: Context, private val accent: Int) : LinearLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val frames = List(FRAMES) { View(context).apply { background = tile(DIM) } }
    private var pulse: ValueAnimator? = null
    private var lit = -1
    /** Where the travelling pulse is; -1 while filling. */
    private var pulseAt = -1

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER
        frames.forEachIndexed { index, frame ->
            addView(frame, LayoutParams((12 * density).toInt(), (20 * density).toInt()).apply { if (index > 0) leftMargin = (5 * density).toInt() })
        }
    }

    /** Nothing to measure yet: a travelling pulse. */
    fun travel() {
        if (pulse != null) return
        lit = -1; pulseAt = -1
        // A float over 0..FRAMES, so the last frame gets its full share of the trip: counting 0..FRAMES-1 in whole
        // numbers reached it only at the turn's last instant, so the pulse seemed to turn back one frame early.
        pulse = ValueAnimator.ofFloat(0f, FRAMES.toFloat()).apply {
            duration = 1_400; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener {
                val at = frameAt(OpeningArtwork.wave(1_400) * FRAMES)
                // Nothing moved since the last redraw: 24 new backgrounds each time kept the memory cleaner busy.
                if (at == pulseAt) return@addUpdateListener
                pulseAt = at
                frames.forEachIndexed { index, frame ->
                    val distance = kotlin.math.abs(index - at)
                    paint(frame, if (distance == 0) accent else DIM)
                    frame.alpha = if (distance <= 2) 1f - distance * 0.25f else 1f
                }
            }
            start()
        }
    }

    /** [percent] done: the strip fills from the left. */
    fun fill(percent: Int) {
        pulse?.cancel(); pulse = null
        val now = filledFrames(percent)
        if (now == lit) return
        lit = now
        frames.forEachIndexed { index, frame -> frame.alpha = 1f; paint(frame, if (index < now) accent else DIM) }
    }

    fun stop() { pulse?.cancel(); pulse = null }

    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

    private fun paint(frame: View, color: Int) { (frame.background as GradientDrawable).setColor(color) }

    private fun tile(color: Int) = GradientDrawable().apply { cornerRadius = 2 * density; setColor(color) }

    internal companion object {
        const val FRAMES = 24
        /** The frame lit at [position] along 0..FRAMES. */
        fun frameAt(position: Float): Int = position.toInt().coerceIn(0, FRAMES - 1)
        /** Frames filled at [percent]: rounded up, so 99% (the most the loading card shows) lights the last frame too. */
        fun filledFrames(percent: Int): Int = ((percent.coerceIn(0, 100) * FRAMES + 99) / 100).coerceIn(0, FRAMES)
        const val DIM = 0x26FFFFFF
    }
}
