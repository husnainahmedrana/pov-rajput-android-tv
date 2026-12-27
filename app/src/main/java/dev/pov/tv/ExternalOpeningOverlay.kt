package dev.pov.tv

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * What the opening card hands to the player's loading screen, so the two look like one: the pictures it already loaded
 * (one title at a time, main thread only) and the clock both animate by.
 */
internal object OpeningArtwork {
    private var id = ""
    var art: android.graphics.Bitmap? = null; private set
    var logo: android.graphics.Bitmap? = null; private set

    fun keep(imdbId: String, art: android.graphics.Bitmap? = null, logo: android.graphics.Bitmap? = null) {
        if (id != imdbId) { id = imdbId; this.art = null; this.logo = null }
        art?.let { this.art = it }; logo?.let { this.logo = it }
    }
    fun has(imdbId: String) = imdbId.isNotBlank() && id == imdbId

    /** The title stands in words on this opening (no logo in time): the player's loading screen goes on in words too. */
    var inWords = false
    /** How long a logo is waited for before the title is written out instead; it isn't swapped for the logo after that. */
    const val LOGO_WAIT_MS = 1_500L

    /** Loads [imdbId]'s pictures before they are needed (its links are on screen), so the card opens complete. */
    fun preload(activity: Activity, imdbId: String) {
        if (!imdbId.matches(Regex("tt\\d+")) || has(imdbId) && art != null && logo != null) return
        keep(imdbId)
        load(activity, "https://images.metahub.space/logo/medium/$imdbId/img") { if (has(imdbId)) logo = it }
        load(activity, "https://images.metahub.space/background/medium/$imdbId/img") { if (has(imdbId)) art = it }
    }

    /** Fetched and decoded off the main thread; [done] on it, with null when there is no such picture. */
    fun load(activity: Activity, address: String, done: (android.graphics.Bitmap?) -> Unit) = Thread {
        val bitmap = runCatching {
            ArtworkClient.init(activity.applicationContext)
            val bytes = ArtworkClient.bytes(address)
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { it.prepareToDraw() }
        }.getOrNull()
        activity.runOnUiThread { done(bitmap) }
    }.apply { isDaemon = true }.start()

    /**
     * The time both screens animate by (main thread only). A held-up screen doesn't advance it, so the animation goes on
     * from where it was instead of jumping; below zero everything stands still.
     */
    private var clock = 0L
    private var clockAt = 0L
    /** Frames longer than this count as this long. */
    private const val LONGEST_FRAME_MS = 50L
    /** How long a new card stands still: the player is usually built in that time, which holds the screen up. */
    private const val STILL_MS = 400L

    /** A card opens: it stands still at first, the logo at full strength. */
    fun begin() { clock = -STILL_MS; clockAt = android.os.SystemClock.uptimeMillis(); lightFrom = clockAt }

    /** When the loading bar's light set out. It glides on while the screen is held up, so it goes by real time. */
    private var lightFrom = 0L
    fun lightTime(): Long = android.os.SystemClock.uptimeMillis() - lightFrom

    private fun time(): Long {
        val now = android.os.SystemClock.uptimeMillis()
        clock += (now - clockAt).coerceIn(0, LONGEST_FRAME_MS); clockAt = now
        return clock.coerceAtLeast(0)
    }

    /** 0..1 and back, each way in [periodMs], by the shared [time]: the same on every screen at the same moment. */
    fun wave(periodMs: Long): Float {
        val at = (time() % (2 * periodMs)).toFloat() / periodMs
        val way = if (at <= 1f) at else 2f - at
        return (Math.cos((way + 1) * Math.PI) / 2 + 0.5).toFloat()
    }
    /** How strongly the logo (or the title) shows as it breathes. */
    fun breath() = 1f - 0.65f * wave(900)
}

/**
 * Full-screen card while a link is opened for another player (Kodi, Just Player…): from the moment the link is picked
 * until the other app is on screen, so picking a link never looks like nothing happened. The title, "Opening in Kodi",
 * Nabrio's frame strip (a travelling pulse while connecting, then filling as the start of the video arrives), the status
 * line and the Back key as a hint. Shown over whatever page the link was picked on. With a catalog title it looks like
 * the built-in player's loading screen: the title's logo pulsing over its blurred artwork.
 */
internal class ExternalOpeningOverlay(private val activity: Activity, private val accent: Int, title: String, private val player: String,
                                      private val imdbId: String = "",
                                      /**
                                       * Nabrio's own player opens it: laid out exactly as the player's loading screen, which then takes over
                                       * unseen. The page below keeps its focus (its keys are held back meanwhile).
                                       */
                                      private val own: Boolean = false) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()
    private val line = TextView(activity).apply { setTextColor(0xFF9AA3AF.toInt()); textSize = 16f; gravity = Gravity.CENTER; maxLines = 2; setPadding(dp(40), 0, dp(40), 0) }
    private val strip = FrameStrip(activity, accent)
    private val titleView = TextView(activity).apply {
        text = title; setTextColor(Color.WHITE); textSize = if (own) 40f else 34f; gravity = Gravity.CENTER; maxLines = 2
        typeface = android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.BOLD)
        setPadding(dp(40), 0, dp(40), 0)
    }
    private var root: FrameLayout? = null
    private var breathe: ValueAnimator? = null
    private val art = android.widget.ImageView(activity).apply {
        scaleType = android.widget.ImageView.ScaleType.CENTER_CROP; alpha = 0f
        if (android.os.Build.VERSION.SDK_INT >= 31)
            setRenderEffect(android.graphics.RenderEffect.createBlurEffect(14 * density, 14 * density, android.graphics.Shader.TileMode.CLAMP))
    }
    private val logo = android.widget.ImageView(activity).apply { scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; visibility = View.GONE }
    val showing: Boolean get() = root != null

    private fun back() = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        addView(TextView(activity).apply {
            text = "BACK"; setTextColor(0xFFE6EAF0.toInt()); textSize = 11f; letterSpacing = 0.08f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setStroke(dp(1), 0x99E6EAF0.toInt()) }
        })
        addView(TextView(activity).apply { text = activity.getString(if (own) R.string.t_leave else R.string.t_cancel); setTextColor(0xFF9AA3AF.toInt()); textSize = 14f },
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
    }

    /** The logo or title, then "Opening in Kodi", the strip and the status, in one centred column. */
    private fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        addView(logo, LinearLayout.LayoutParams(dp(420), dp(160)))
        addView(titleView)
        addView(TextView(activity).apply {
            text = activity.getString(R.string.t_opening_in_x, player); setTextColor(0xFFCBD2DA.toInt()); textSize = 17f; gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8) })
        addView(strip, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(30) })
        addView(line, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(14) })
        addView(back(), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(24) })
    }

    /** As PlayerActivity.buildSplash places them: the logo in the middle, the strip, status and Back below it. */
    private fun likeThePlayer(root: FrameLayout) {
        root.addView(logo, if (DeviceLayout.phone) FrameLayout.LayoutParams(dp(320), dp(110), Gravity.CENTER).apply { bottomMargin = dp(40) }
            else FrameLayout.LayoutParams(dp(420), dp(160), Gravity.CENTER))
        root.addView(titleView, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        root.addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            addView(strip, LinearLayout.LayoutParams(-2, -2))
            addView(line, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
            addView(back(), LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(if (DeviceLayout.phone) 14 else 22) })
        }, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { topMargin = dp(if (DeviceLayout.phone) 110 else 150) })
    }

    private var status0 = ""
    /** A slow start names what it waits for. */
    private val slowLine = Runnable { if (root != null && status0 == PlaybackStatus.preparing()) line.text = PlaybackStatus.line() }

    /** Shows (or updates) the card: [percent] of the video's start read, or -1 while still connecting. */
    fun show(status: String, percent: Int) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (root == null) {
            val content = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
            root = FrameLayout(activity).apply {
                setBackgroundColor(if (own) Color.BLACK else 0xFF0A0C10.toInt()); isClickable = true; isFocusable = !own
                // There at once: the player starts being built right after, which held a fading card half visible.
                alpha = if (own) 1f else 0f
                addView(art, FrameLayout.LayoutParams(-1, -1))
                addView(View(activity).apply {
                    background = GradientDrawable().apply {
                        gradientType = GradientDrawable.RADIAL_GRADIENT; gradientRadius = activity.resources.displayMetrics.widthPixels * 0.7f
                        colors = intArrayOf(0x33000000, 0xE6000000.toInt())
                    }
                }, FrameLayout.LayoutParams(-1, -1))
                if (own) likeThePlayer(this) else addView(column(), FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
            }
            if (own) CardLog.begin(if (!OpeningArtwork.has(imdbId)) "pictures not loaded yet"
                else "logo ${if (OpeningArtwork.logo != null) "ready" else "missing"}, artwork ${if (OpeningArtwork.art != null) "ready" else "missing"}")
            OpeningArtwork.begin()
            if (own) { PlaybackStatus.opens(); status0 = status; content.postDelayed(slowLine, 10_100) }
            loadArtwork()
            // The logo (or the title until it arrives) breathes, as on the player's loading screen.
            breathe = ValueAnimator.ofFloat(1f, 0.35f).apply {
                duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
                addUpdateListener { if (own) CardLog.frame("card"); val value = OpeningArtwork.breath(); logo.alpha = value; titleView.alpha = value }
                start()
            }
            content.addView(root, ViewGroup.LayoutParams(-1, -1))
            if (own) CardLog.note("card built")
            if (!own) root!!.requestFocus()
            root!!.animate().alpha(1f).setDuration(160).start()
        }
        if (own && line.text.toString() != status && percent < 0) CardLog.note("\"$status\"")
        // A status that already names its percentage (TorBox fetching) keeps its own wording.
        status0 = status
        val shown = if (own && status == PlaybackStatus.preparing()) PlaybackStatus.line() else status
        line.text = if (percent in 0..99 && '%' !in shown) "$shown  $percent%" else shown
        if (percent < 0) strip.travel() else strip.fill(percent)
    }

    /** The title's blurred artwork and logo (the same images the player's loading screen uses), when it has an IMDb id. */
    private fun loadArtwork() {
        OpeningArtwork.inWords = false
        if (!imdbId.matches(Regex("tt\\d+"))) return
        fun showLogo(bitmap: android.graphics.Bitmap) { if (own) CardLog.note("logo shown"); logo.setImageBitmap(bitmap); logo.visibility = View.VISIBLE; titleView.visibility = View.GONE }
        fun words() { if (logo.visibility != View.VISIBLE) { if (own) CardLog.note("title in words"); titleView.visibility = View.VISIBLE; OpeningArtwork.inWords = true } }
        val kept = OpeningArtwork.has(imdbId)
        OpeningArtwork.art.takeIf { kept }?.let { art.setImageBitmap(it); art.alpha = 0.5f } ?: OpeningArtwork.load(activity, "https://images.metahub.space/background/medium/$imdbId/img") {
            if (it != null) { OpeningArtwork.keep(imdbId, art = it); if (root != null) { art.setImageBitmap(it); art.animate().alpha(0.5f).setDuration(300).start() } } }
        val ready = OpeningArtwork.logo.takeIf { kept }
        if (ready != null) { showLogo(ready); return }
        // Neither yet: a moment without a name, rather than words that turn into the logo.
        titleView.visibility = View.INVISIBLE
        titleView.postDelayed({ if (root != null) words() }, OpeningArtwork.LOGO_WAIT_MS)
        OpeningArtwork.load(activity, "https://images.metahub.space/logo/medium/$imdbId/img") {
            if (it != null) OpeningArtwork.keep(imdbId, logo = it)
            if (root != null) { if (it == null) words() else if (titleView.visibility != View.VISIBLE) showLogo(it) }
        }
    }

    fun dismiss() {
        strip.stop()
        breathe?.cancel(); breathe = null
        val view = root ?: return
        root = null
        if (own) CardLog.note("card taken away")
        view.animate().alpha(0f).setDuration(160).withEndAction { (view.parent as? ViewGroup)?.removeView(view) }.start()
    }
}
