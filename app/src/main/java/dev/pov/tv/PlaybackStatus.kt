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
 * The frame strip bent into a small ring, for a wait in the middle of a video: the same frames, a light gliding round
 * them with its trail (loading_ring.xml, moved by the system's drawing thread like the strip's). It moves only while shown.
 */
internal class FrameRing(context: Context, private val accent: Int) : android.widget.ImageView(context) {
    /** The sizes below are for a 76 dp ring; it is shown at 80 % of that. */
    private val density = context.resources.displayMetrics.density * 0.8f
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val frame = android.graphics.RectF()

    init { scaleType = ScaleType.FIT_XY }

    fun start() {
        stop()
        val light = context.getDrawable(R.drawable.loading_ring_turn)?.mutate() as? android.graphics.drawable.AnimatedVectorDrawable ?: return
        light.setTint(accent); setImageDrawable(light); light.start()
    }
    fun stop() { (drawable as? android.graphics.drawable.AnimatedVectorDrawable)?.stop(); setImageDrawable(null) }
    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val centre = width / 2f
        val wide = 7f * density; val tall = 9.5f * density; val top = 8f * density
        val edge = 1.25f * density
        for (index in 0 until FRAMES) {
            canvas.save(); canvas.rotate(index * 360f / FRAMES, centre, centre)
            // A thin dark edge around each frame keeps it readable on bright scenes, without a dark patch on the picture.
            frame.set(centre - wide / 2 - edge, top - edge, centre + wide / 2 + edge, top + tall + edge)
            paint.color = 0x73000000; canvas.drawRoundRect(frame, 3 * density, 3 * density, paint)
            frame.set(centre - wide / 2, top, centre + wide / 2, top + tall)
            paint.color = 0x80FFFFFF.toInt(); canvas.drawRoundRect(frame, 2 * density, 2 * density, paint)
            canvas.restore()
        }
        super.onDraw(canvas)                                                // the light over them
    }

    private companion object { const val FRAMES = 12 }
}

/**
 * Nabrio's frame strip: 24 small frames under the title. While there's nothing to measure, one lit frame travels along
 * it; once there is, it fills with the theme's colour. Used on the player's loading screen.
 */
internal class FrameStrip(context: Context, private val accent: Int) : android.widget.FrameLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val frames = List(FRAMES) { View(context).apply { background = tile(DIM) } }
    /**
     * The travelling light. An animated vector is moved by the system's drawing thread, so it glides on while the app
     * is busy opening the player; moved from the app's own thread it stopped whenever that was held up.
     */
    private val light = android.widget.ImageView(context).apply { visibility = View.GONE }
    private var moving: android.graphics.drawable.AnimatedVectorDrawable? = null
    private var lit = -1

    init {
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            frames.forEachIndexed { index, frame ->
                addView(frame, LinearLayout.LayoutParams((12 * density).toInt(), (20 * density).toInt()).apply { if (index > 0) leftMargin = (5 * density).toInt() })
            }
        }, LayoutParams(-2, -2))
        val pitch = (12 * density).toInt() + (5 * density).toInt()
        addView(light, LayoutParams(pitch * FRAMES - (5 * density).toInt(), (20 * density).toInt()))
        light.scaleType = android.widget.ImageView.ScaleType.FIT_XY
    }

    /** Nothing to measure yet: a light travelling over the frames, in step with every other screen's ([OpeningArtwork.lightTime]). */
    fun travel() {
        if (moving != null) return
        if (lit != 0) { lit = 0; frames.forEach { paint(it, DIM) } }
        val drawable = context.getDrawable(LIGHTS[lightAt(OpeningArtwork.lightTime(), LIGHTS.size)])?.mutate() as? android.graphics.drawable.AnimatedVectorDrawable ?: return
        drawable.setTint(accent)
        light.setImageDrawable(drawable); light.visibility = View.VISIBLE
        moving = drawable
        drawable.start()
    }

    /** [percent] done: the strip fills from the left. */
    fun fill(percent: Int) {
        stop()
        val now = filledFrames(percent)
        if (now == lit) return
        lit = now
        frames.forEachIndexed { index, frame -> paint(frame, if (index < now) accent else DIM) }
    }

    fun stop() { moving?.stop(); moving = null; light.setImageDrawable(null); light.visibility = View.GONE }

    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

    private fun paint(frame: View, color: Int) { (frame.background as GradientDrawable).setColor(color) }

    private fun tile(color: Int) = GradientDrawable().apply { cornerRadius = 2 * density; setColor(color) }

    internal companion object {
        const val FRAMES = 24
        /** The same trip (there and back in 2.8 s) begun at 14 different moments: a vector can't start halfway by itself. */
        private val LIGHTS = intArrayOf(R.drawable.loading_light_00, R.drawable.loading_light_01, R.drawable.loading_light_02, R.drawable.loading_light_03, R.drawable.loading_light_04, 
            R.drawable.loading_light_05, R.drawable.loading_light_06, R.drawable.loading_light_07, R.drawable.loading_light_08, R.drawable.loading_light_09, 
            R.drawable.loading_light_10, R.drawable.loading_light_11, R.drawable.loading_light_12, R.drawable.loading_light_13)
        /** Which of [count] beginnings is the closest at [time]. */
        fun lightAt(time: Long, count: Int): Int = ((time % TRIP_MS + TRIP_MS / count / 2) / (TRIP_MS / count) % count).toInt()
        const val TRIP_MS = 2_800L
        /** Frames filled at [percent]: rounded up, so 99% (the most the loading card shows) lights the last frame too. */
        fun filledFrames(percent: Int): Int = ((percent.coerceIn(0, 100) * FRAMES + 99) / 100).coerceIn(0, FRAMES)
        const val DIM = 0x26FFFFFF
    }
}
