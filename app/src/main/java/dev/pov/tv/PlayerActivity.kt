package dev.pov.tv

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.animation.ValueAnimator
import android.graphics.BitmapFactory
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.media.AudioManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import dev.pov.tv.data.IptvGuide
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SkipKind
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlayerActivity : Activity() {
    private lateinit var view: PlayerView
    private lateinit var controls: PlayerControlVisibility.Binding
    private lateinit var speedButton: Button
    private lateinit var qualityButton: Button
    private var activeDialog: Dialog? = null
    private var activeTrackType: Int? = null
    private var activeTrackChoices: List<PlayerTrackChoice> = emptyList()
    private var activeTracksLoading = false
    internal val currentOptionSheet: Dialog? get() = activeDialog
    private val player get() = InAppPlaybackSession.playerOrNull
    private val boost get() = InAppPlaybackSession.volumeBoost
    private val accent by lazy { ThemePreferences(this).selected().palette.accent }
    private var stopped = false
    private var gestures: PhonePlayerGestures? = null
    private val seekPreview = DpadSeekPreview()
    private var seekKey = KeyEvent.KEYCODE_UNKNOWN
    /** Set when a horizontal key goes down fresh (not a held repeat), so steps restart at one second. */
    private var pressStarted = false
    private val commitSeek = Runnable { finishSeek() }
    private var resumeAfterSeek = false
    /** Playing was interrupted mid-preview (focus loss/Home); restart only when foreground again. */
    private var pendingSeekResume: Player? = null
    private lateinit var seekLabel: TextView
    private lateinit var seekThumb: ImageView
    /** The Seekr thumbnail with its time under it, floating above the seek bar at the scrubbed position. */
    private lateinit var seekCard: android.widget.LinearLayout
    private lateinit var seekCardTime: TextView
    /** Seekr's ready-made previews for this title, when the viewer has a key and Seekr has the title. */
    private var seekrTrack: tv.seekr.previews.android.SeekrTrack? = null
    private var seekrLoad: kotlinx.coroutines.Job? = null
    private var seekrFrame: kotlinx.coroutines.Job? = null
    private var seekrFor = ""
    private val seekrPrefs by lazy { SeekrPreferences(this) }
    private val activeSeekr get() = seekrTrack?.takeIf { seekrPrefs.enabled }
    private val uiScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main)
    private val timeline get() = view.findViewById<PreviewTimeBar>(androidx.media3.ui.R.id.exo_progress)
    private var revealKey = KeyEvent.KEYCODE_UNKNOWN
    private var cachedLinkAttempt = false
    private var observedError: PlaybackException? = null
    private lateinit var splash: FrameLayout
    private lateinit var splashLogo: ImageView
    private lateinit var splashTitle: TextView
    /** The title's transparent logo in the top-left corner while playback is paused. */
    private lateinit var pauseLogo: LinearLayout
    private lateinit var pauseLogoArt: ImageView
    /** "S01E03 - Shakti" under the logo for an episode. */
    private lateinit var pauseEpisode: TextView
    /** The title's name in the logo's place (and box) when it has no logo. */
    private lateinit var pauseName: TextView
    private var splashPulse: ValueAnimator? = null
    private var everReady = false
    /** The current link hasn't shown its first picture yet: the loading bar and its text show only then. */
    private var streamStarting = true
    /** Until this time, buffering is a decoder catching up after a seek into loaded video, not a network stall. */
    private var quietSeekUntil = 0L
    private val splashHandler = Handler(Looper.getMainLooper())
    private val showSplashLater = Runnable { setSplash(true) }
    /** Waiting in the middle of a video: a ring over the last picture, which then plays on from there. */
    private var bufferingRing: FrameRing? = null
    private val showRingLater = Runnable { setRing(true) }
    /** The loading card under the logo: what is happening (PlaybackStatus), the frame strip and Back. */
    private lateinit var loadingPanel: LinearLayout
    private lateinit var loadingStrip: FrameStrip
    private lateinit var loadingLine: TextView
    private lateinit var loadingFormat: TextView
    /** Since when TorBox is asked for a converted video before anything plays (0: it isn't); the card says so and counts. */
    private var askingSince = 0L
    /** Opened from a page's opening card: the loading screen is there from the first frame and simply goes on from it. */
    private var fromCard = false
    private val loadingTick = object : Runnable {
        override fun run() { updateLoadingPanel(); if (::splash.isInitialized && splash.visibility == View.VISIBLE) splashHandler.postDelayed(this, 250) }
    }

    // A channel opened from the TV Guide stays playing on Back (in the guide's picture) even with the mini player off.
    private val miniPlayer by lazy { MiniPlayerPreferences(this).enabled || intent.getBooleanExtra("keep_session", false) }
    /** pov_browse is the Streams button: the title's other links, over the playing video. */
    private var endedAt = 0L
    private val rowIds = listOf(R.id.pov_stop, androidx.media3.ui.R.id.exo_rew, androidx.media3.ui.R.id.exo_play_pause,
        androidx.media3.ui.R.id.exo_ffwd, R.id.pov_next_episode, R.id.pov_jump_30, R.id.pov_jump_60, R.id.pov_jump_90, R.id.pov_jump_120,
        R.id.pov_audio, R.id.pov_subtitles, R.id.pov_speed, R.id.pov_quality, R.id.pov_screen_fit, R.id.pov_browse,
        R.id.pov_chapters, R.id.pov_info, R.id.pov_episodes)
    private var streamsDialog: Dialog? = null
    private val streamsChanged: () -> Unit = { if (!stopped && streamsDialog != null && streamsDialog === activeDialog && activeDialog?.isShowing == true) showStreams() }
    private val sessionListener: () -> Unit = {
        if (!stopped) {
            matchFrameRate()
            updateControls()
            activeTrackType?.let { type ->
                player?.let { current ->
                    val loading = current.playbackState == Player.STATE_IDLE || current.playbackState == Player.STATE_BUFFERING
                    if (activeDialog?.isShowing == true && (loading != activeTracksLoading ||
                        trackChoices(current) != activeTrackChoices)) {
                        showTracks(type)
                    }
                }
            }
            val failure = InAppPlaybackSession.error
            if (failure != null && observedError !== failure) showPlaybackFailure(failure)
            if (!InAppPlaybackSession.hasActive()) finish()
            updatePauseInfo()
        }
    }

    // ------------------------------------------------------------------------------------- Pause screen

    private fun pausedByViewer(): Boolean = player?.let {
        viewerPauseActive(everReady, it.playWhenReady, it.playbackState)
    } == true

    /** The "You're watching" screen over a paused video ([PlayerPanels.paused]), and whether it is due. */
    private var pauseInfo: Dialog? = null
    private var pauseInfoPosted = false
    /** Shown once per pause: closed with a key, it stays closed until the video has played again. */
    private var pauseInfoShown = false

    private fun updatePauseInfo() {
        if (!pausedByViewer()) {
            view.removeCallbacks(showPauseInfo); pauseInfoPosted = false; pauseInfoShown = false
            pauseInfo?.dismiss(); pauseInfo = null
            return
        }
        if (pauseInfoShown || pauseInfoPosted || pauseInfo != null) return
        // Settings → Player → "Info screen on pause" off: pausing shows only the controls.
        if (!PauseInfoPreferences(this).enabled) return
        pauseInfoPosted = true
        view.postDelayed(showPauseInfo, PAUSE_INFO_MS)
    }

    private val showPauseInfo = Runnable {
        pauseInfoPosted = false
        // Not over another panel, a failure, seek previews being made, or while the viewer is seeking; not mid-seek buffering.
        if (stopped || isFinishing || isDestroyed || !pausedByViewer() || player?.playbackState != Player.STATE_READY ||
            activeDialog != null ||
            InAppPlaybackSession.error != null || seekKey != KeyEvent.KEYCODE_UNKNOWN) return@Runnable
        val identity = panelIdentity() ?: return@Runnable
        pauseInfoShown = true
        controls.dismiss()
        val dialog = PlayerPanels.paused(this, identity) { player?.play() }
        pauseInfo = dialog
        dialog.setOnDismissListener {
            if (pauseInfo === dialog) pauseInfo = null
            // Back closed it: the controls come back, and the next Back leaves the paused video (two presses in all).
            if (!stopped && activeDialog == null) controls.show()
        }
        dialog.show()
    }

    // The app's own language (Settings → Language); "Device language" leaves the context as it is.
    override fun attachBaseContext(newBase: android.content.Context) {
        L10n.attach(AppLanguage.wrap(newBase.applicationContext ?: newBase))
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        OpenSteps.begin()
        super.onCreate(savedInstanceState)
        fromCard = savedInstanceState == null && intent.getBooleanExtra("opening", false) && !intent.getBooleanExtra("reuse_session", false)
        swallowBack = savedInstanceState == null && swallowNextBack.also { swallowNextBack = false }
        cachedLinkAttempt = intent.getBooleanExtra("cached_playback", false)
        volumeControlStream = AudioManager.STREAM_MUSIC
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        InAppPlaybackSession.initialize(this)
        view = LayoutInflater.from(this).inflate(R.layout.pov_player, null, false) as PlayerView
        setContentView(view)
        OpenSteps.mark("layout")
        controls = PlayerControlVisibility.bind(view)
        controls.visibilityChanged = { updatePauseLogo(); placeSubtitles(); view.post(pauseToBar) }
        configureButtons()
        seekLabel = TextView(this).apply {
            tag = "pov_seek_preview"; textSize = 30f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD); setLineSpacing(0f, 0.9f)
            setPadding(dp(28), dp(14), dp(28), dp(14)); visibility = View.GONE
            background = GradientDrawable().apply { setColor(0xB3000000.toInt()); cornerRadius = dp(16).toFloat(); setStroke(dp(1), 0x33FFFFFF) }
        }
        requireNotNull(view.overlayFrameLayout).addView(seekLabel,
            FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        // Seekr's tiles are about 320 px wide: shown near that size they stay sharp (the TV gets 360 px, not a blurry 512).
        // WuPlay's size: a fixed height (213 px on a 1080p screen) with the width following each picture, so a wide
        // film gets a wide card (about 522 px for 2.39:1) instead of a short one.
        val metrics = resources.displayMetrics
        val thumbHeight = (minOf(metrics.widthPixels, metrics.heightPixels) * 0.197f).toInt()
        val thumbWidth = thumbHeight * 16 / 9
        seekThumb = ImageView(this).apply {
            tag = "pov_seek_thumb"; scaleType = ImageView.ScaleType.FIT_XY
            // The picture fills the card edge to edge: rounded corners, a thin bright border and a soft shadow.
            background = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = dp(8).toFloat() }
            foreground = GradientDrawable().apply { setColor(Color.TRANSPARENT); cornerRadius = dp(8).toFloat(); setStroke(maxOf(2, dp(1)), 0xE6FFFFFF.toInt()) }
            clipToOutline = true; elevation = dp(10).toFloat()
        }
        // The time pill sits on the seek bar itself, over the scrubber (as in WuPlay), inside the controls so it draws
        // above the bar and never collides with the title row.
        seekCardTime = TextView(this).apply {
            tag = "pov_seek_time"; textSize = 13f; setTextColor(Color.BLACK); gravity = Gravity.CENTER; visibility = View.GONE
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setPadding(dp(12), dp(5), dp(12), dp(5)); elevation = dp(6).toFloat()
            background = GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(20).toFloat() }
        }
        view.findViewById<FrameLayout>(androidx.media3.ui.R.id.exo_controller)
            ?.addView(seekCardTime, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        seekCard = android.widget.LinearLayout(this).apply {
            tag = "pov_seek_card"; orientation = android.widget.LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE; clipChildren = false; clipToPadding = false; setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(seekThumb, android.widget.LinearLayout.LayoutParams(thumbWidth, thumbHeight))
        }
        requireNotNull(view.overlayFrameLayout).addView(seekCard, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        timeline.addListener(object : androidx.media3.ui.TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: androidx.media3.ui.TimeBar, position: Long) = showThumb(position)
            override fun onScrubMove(timeBar: androidx.media3.ui.TimeBar, position: Long) = showThumb(position)
            // The preview stays up a moment after the finger lifts, so the scene it landed on can be seen.
            override fun onScrubStop(timeBar: androidx.media3.ui.TimeBar, position: Long, canceled: Boolean) {
                view.removeCallbacks(hideCard); view.postDelayed(hideCard, SEEK_LINGER_MS)
            }
        })
        if (DeviceLayout.phone) {
            // A view focusable in touch mode spends a tap on taking focus, so taps never reached the
            // controls toggle; on the phone every tap shows or hides them.
            view.isFocusableInTouchMode = false
            PhonePlayerGestures.fullBleed(this)
            // The seek bar and buttons sit in the lower part of the controls; touches there stay theirs.
            gestures = PhonePlayerGestures(this, view, seekLabel, { player },
                overControls = { y -> view.isControllerFullyVisible && y > view.height * 0.6f }, showControls = { controls.show() },
                onSeekPreview = { showThumb(it) },
                // Pinch out fills the screen (no black bars), pinch in shows the whole picture again.
                onPinch = { zoomIn -> setScreenFit(if (zoomIn) PlayerScreenFit.FILL else PlayerScreenFit.FIT, announce = true) })
        }
        OpenSteps.mark("controls")
        buildSplash()
        OpenSteps.mark("card")
        // A live channel already playing (Live TV's picture, the mini player) just grows to full screen and back: the
        // black fade in and out flashed between the two pictures.
        if (!(intent.getBooleanExtra("reuse_session", false) && intent.getBooleanExtra("live", false) && InAppPlaybackSession.hasActive())) openCurtain()
        if (fromCard) { setSplash(true); splashTitle.text = intent.getStringExtra("title").orEmpty().ifBlank { getString(R.string.t_loading) } }
        // A recreation (font scale, density, ...) keeps the live session: the session plays the picked link, while
        // this intent may still name the first one. Only a fresh launch without the reuse extra starts anew.
        val reuse = shouldReuseSession(
            hasActive = InAppPlaybackSession.hasActive(),
            reuseSession = intent.getBooleanExtra("reuse_session", false),
            recreated = savedInstanceState != null)
        intent.getIntExtra("start_quality", 0).takeIf { it > 0 && !reuse && savedInstanceState == null }?.let { convertThenStart(it, false); return }
        intent.getIntExtra("usual_quality", 0).takeIf { it > 0 && !reuse && savedInstanceState == null }?.let { convertThenStart(it, true); return }
        if (!reuse) startSession(savedInstanceState)
    }

    private fun startSession(savedInstanceState: Bundle? = null) {
        streamStarting = true; p2pStart = null
        OpenSteps.mark("before start")
        val opened = InAppPlaybackSession.start(this, intent, savedInstanceState)
        OpenSteps.mark("start end"); OpenSteps.end(); CardLog.note("player started")
        if (!opened) {
            showSheet(getString(R.string.t_cannot_open_video), getString(R.string.t_this_playback_link_is_invalid_choose),
                listOf(PlayerSheetChoice(getString(R.string.t_back_to_browsing)) { finish() }))
            return
        }
        // Started after onStart (TorBox was asked first): the screen attaches to the new player now, or it
        // would play sound only, with no picture and no working controls.
        view.useController = !stillLoading()
        if (savedInstanceState == null) armStartTimeout()
        if (fromCard) updateLoadingPanel()
        if (!stopped) {
            InAppPlaybackSession.attachPlayerView(view)
            updateControls()
            if (!stillLoading()) controls.show()
        }
    }

    /**
     * The first picture hasn't appeared yet: the loading screen (logo, card, BACK Leave) is all there is. The controls
     * come with the picture; over the card they only covered it and then went away again.
     */
    private fun stillLoading() = !everReady && InAppPlaybackSession.error == null && player?.playbackState != Player.STATE_READY

    /** The first picture is here: the controls become available (and show once, as a video starts). */
    private fun controlsAfterLoading() {
        if (view.useController) return
        view.useController = true
        // After the loading screen has faded: drawing the controls for the first time held the fade up. The picture itself
        // plays on meanwhile. A failure shows them at once.
        val wait = if (InAppPlaybackSession.error == null) SPLASH_FADE_MS + 60 else 0
        view.postDelayed({ if (!isDestroyed && !isFinishing && !stopped && activeDialog?.isShowing != true) controls.show() }, wait)
    }

    private fun configureButtons() {
        // No Back/Forward 10 s buttons: the seek bar seeks with previews (OK on it plays/pauses on the TV) and the
        // phone also double-taps to skip 10 s.
        view.setShowRewindButton(false); view.setShowFastForwardButton(false)
        val identity = panelIdentity()
        val series = identity?.type == "series" && identity.season > 0
        view.findViewById<View>(R.id.pov_next_episode).apply {
            visibility = if (series) View.VISIBLE else View.GONE
            setOnClickListener { playNextEpisode() }
        }
        // Info: where the video comes from and what it is (the pause screen already shows the title and cast).
        // Episodes (pick any episode) needs a catalog title.
        view.findViewById<View>(R.id.pov_info).apply {
            visibility = View.VISIBLE
            setOnClickListener {
                val info = streamInfo()
                val badges = mediaBadges(info.video, info.audio)
                showPanel(PlayerPanels.stream(this@PlayerActivity, info, badges) {
                    val current = player
                    val ahead = if (current != null && current.bufferedPosition > current.currentPosition) current.bufferedPosition - current.currentPosition else 0L
                    ahead to InAppPlaybackSession.droppedFrames
                })
            }
        }
        view.findViewById<View>(R.id.pov_episodes).apply {
            visibility = if (series) View.VISIBLE else View.GONE
            setOnClickListener { panelIdentity()?.let { current -> showPanel(PlayerPanels.episodes(this@PlayerActivity, current) { picked -> playEpisode(current, picked) }) } }
        }
        view.findViewById<View>(R.id.pov_chapters).setOnClickListener { showChapters() }
        // The focused control is a white pill with dark icon and text; the pill glides between buttons.
        val pill = SlidingFocusPill(view.findViewById(R.id.pov_player_actions), rowIds.map { view.findViewById<View>(it) },
            // The download speed stands between the jump buttons and Audio: the pill skips it.
            leap = dp(40).toFloat(),
            // mpv draws the film with the graphics chip the controls need: on an onn 4K each drawing of them took 205 ms with a
            // 4K film (8–20 ms with the main player), so a slide of ten drawings lagged seconds behind the remote.
            still = { DeviceLayout.tv && InAppPlaybackSession.onMpv })
        rowIds.forEachIndexed { index, id ->
            val button = view.findViewById<View>(id)
            button.isFocusable = true
            button.isFocusableInTouchMode = DeviceLayout.tv
            button.nextFocusUpId = androidx.media3.ui.R.id.exo_progress
            button.nextFocusLeftId = rowIds[(index - 1).coerceAtLeast(0)]
            button.nextFocusRightId = rowIds[(index + 1).coerceAtMost(rowIds.lastIndex)]
            button.setOnFocusChangeListener { _, focused ->
                pill.focusChanged(button, focused)
                if (id == R.id.pov_chapters) { button.removeCallbacks(chaptersSoon); if (focused) button.postDelayed(chaptersSoon, 300) }
            }
        }
        // Jump buttons: straight to 30 minutes, 1 hour, 1h 30m or 2 hours (shown when the video is that long).
        JUMPS.forEach { id -> view.findViewById<View>(id).setOnClickListener { button -> (button.tag as? Long)?.let { at -> jumpTo(at); controls.userInteraction() } } }
        view.findViewById<View>(R.id.pov_audio).setOnClickListener { showTracks(C.TRACK_TYPE_AUDIO) }
        view.findViewById<View>(R.id.pov_subtitles).setOnClickListener { showTracks(C.TRACK_TYPE_TEXT) }
        speedButton = view.findViewById(R.id.pov_speed)
        // One press steps through the common speeds; holding OK opens the full list (with the slower ones).
        speedButton.setOnClickListener { cycleSpeed() }
        speedButton.setOnLongClickListener { showSpeed(); true }
        qualityButton = view.findViewById(R.id.pov_quality)
        qualityButton.setOnClickListener { showQuality() }
        // Screen: Fit (whole picture) → Fill (no black bars, edges cropped) → Stretch; remembered for every video.
        view.findViewById<Button>(R.id.pov_screen_fit).setOnClickListener { setScreenFit(screenFit.next(), announce = true) }
        setScreenFit(PlayerScreenFit.load(this), announce = false)
        view.findViewById<Button>(R.id.pov_browse).apply { text = getString(R.string.t_streams_2); setOnClickListener { showStreams() } }
        // Stop ends the session (no mini player) and returns to the page the video was started from.
        view.findViewById<View>(R.id.pov_stop).setOnClickListener { InAppPlaybackSession.stop(); finish() }
        view.findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress).apply {
            setPlayedColor(accent)
            setKeyTimeIncrement(1000)
            nextFocusDownId = androidx.media3.ui.R.id.exo_play_pause
            nextFocusUpId = id
        }
    }

    override fun onStart() {
        super.onStart()
        stopped = false
        InAppPlaybackSession.addListener(sessionListener)
        InAppPlaybackSession.notes = sessionNotes
        StreamChoices.addListener(streamsChanged)
        InAppPlaybackSession.attachPlayerView(view)
        resumePendingSeek()
        controls.start()
        view.removeCallbacks(endTimeTicker); view.post(endTimeTicker)
        view.removeCallbacks(p2pTicker); view.post(p2pTicker)
        view.removeCallbacks(skipTicker); view.post(skipTicker)
        view.removeCallbacks(seekrLookup); view.postDelayed(seekrLookup, 1_000)
        updateControls()
        ensureLiveGuide()
        InAppPlaybackSession.error?.let { if (observedError !== it) showPlaybackFailure(it) }
        if (stillLoading()) { view.hideController(); view.useController = false } else { view.useController = true; controls.show() }
    }

    /** Stremio-style loading: the title's logo pulses over its blurred artwork while video loads or rebuffers. */
    private fun buildSplash() {
        splash = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE; isFocusable = false; tag = "pov_loading_splash" }
        val art = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0.5f
            if (Build.VERSION.SDK_INT >= 31) setRenderEffect(RenderEffect.createBlurEffect(dp(14).toFloat(), dp(14).toFloat(), Shader.TileMode.CLAMP))
        }
        splash.addView(art, FrameLayout.LayoutParams(-1, -1))
        splash.addView(View(this).apply {
            background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT; gradientRadius = resources.displayMetrics.widthPixels * 0.7f
                colors = intArrayOf(0x33000000, 0xE6000000.toInt())
            }
        }, FrameLayout.LayoutParams(-1, -1))
        splashLogo = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; visibility = View.GONE }
        splash.addView(splashLogo, if (DeviceLayout.phone) FrameLayout.LayoutParams(dp(320), dp(110), Gravity.CENTER).apply { bottomMargin = dp(40) }
            else FrameLayout.LayoutParams(dp(420), dp(160), Gravity.CENTER))
        splashTitle = TextView(this).apply {
            textSize = 40f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; maxLines = 2
            typeface = android.graphics.Typeface.create("sans-serif-black", android.graphics.Typeface.BOLD)
            setPadding(dp(40), 0, dp(40), 0)
        }
        splash.addView(splashTitle, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        loadingStrip = FrameStrip(this, accent)
        loadingLine = TextView(this).apply { setTextColor(0xFF9AA3AF.toInt()); textSize = 16f; gravity = Gravity.CENTER; maxLines = 2; setPadding(dp(40), 0, dp(40), 0) }
        // The release's format: a quieter line of its own under the status ("7z 🔒 · 29 parts").
        loadingFormat = TextView(this).apply { setTextColor(0xFF6E7781.toInt()); textSize = 14f; gravity = Gravity.CENTER; maxLines = 2; letterSpacing = 0.03f; visibility = View.GONE }
        loadingPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = View.GONE
            addView(loadingStrip, LinearLayout.LayoutParams(-2, -2))
            addView(loadingLine, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
            addView(loadingFormat, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
            addView(LinearLayout(this@PlayerActivity).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@PlayerActivity).apply {
                    text = "BACK"; setTextColor(0xFFE6EAF0.toInt()); textSize = 11f; letterSpacing = 0.08f
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    setPadding(dp(7), dp(2), dp(7), dp(2))
                    background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setStroke(dp(1), 0x99E6EAF0.toInt()) }
                })
                addView(TextView(this@PlayerActivity).apply { text = getString(R.string.t_leave); setTextColor(0xFF9AA3AF.toInt()); textSize = 14f },
                    LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(if (DeviceLayout.phone) 14 else 22) })
        }
        // A phone held sideways is short: the panel sits closer under the logo so the format line ("7z · 29 parts")
        // doesn't push the Back hint off the bottom of the screen.
        splash.addView(loadingPanel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { topMargin = dp(if (DeviceLayout.phone) 110 else 150) })
        requireNotNull(view.overlayFrameLayout).addView(splash, 0, FrameLayout.LayoutParams(-1, -1))
        // Under the loading screen, so that one always covers it.
        bufferingRing = FrameRing(this, accent).apply { isFocusable = false; visibility = View.GONE; alpha = 0f }
        requireNotNull(view.overlayFrameLayout).addView(bufferingRing, 0, FrameLayout.LayoutParams(dp(61), dp(61), Gravity.CENTER))
        pauseLogoArt = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true; maxWidth = dp(190); maxHeight = dp(70) }
        pauseEpisode = TextView(this).apply {
            setTextColor(0xFFE3E8EF.toInt()); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (DeviceLayout.tv) 20f else 16f)
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(6).toFloat(), 0f, dp(1).toFloat(), 0xCC000000.toInt())
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = dp(420); visibility = View.GONE
        }
        // No logo: the name in the logo's box (190 × 70 dp), shrunk to fit, on up to two lines.
        pauseName = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
            setShadowLayer(dp(6).toFloat(), 0f, dp(1).toFloat(), 0xCC000000.toInt())
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.START or Gravity.BOTTOM; visibility = View.GONE
            setAutoSizeTextTypeUniformWithConfiguration(14, if (DeviceLayout.tv) 34 else 28, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        pauseLogo = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE; alpha = 0f; isFocusable = false
            addView(pauseLogoArt, LinearLayout.LayoutParams(-2, -2))
            addView(pauseName, LinearLayout.LayoutParams(dp(190), dp(70)))
            addView(pauseEpisode, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        }
        showEpisodeLine()
        requireNotNull(view.overlayFrameLayout).addView(pauseLogo, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            topMargin = dp(30); leftMargin = dp(30)
        })
        // Skip / Next episode sits just above the title row and the streaming service's badge (the controls' 130 dp
        // bottom panel), right-aligned with the badge, and is drawn above the controls. Up from the seek bar reaches it.
        skipPill = SkipPill(this, DeviceLayout.tv).apply { setOnClickListener { skipAction?.run?.invoke() } }
        // 48 dp button plus 9 dp of glow on each side; the margins place the outline itself 28 dp in and 132 dp up.
        view.addView(skipPill, FrameLayout.LayoutParams(-2, dp(66), Gravity.BOTTOM or Gravity.END).apply {
            rightMargin = dp(19); bottomMargin = dp(123)
        })
        loadChannelLogo()
        val imdb = try { intent.getStringExtra("identity")?.let { org.json.JSONObject(it).optString("imdbId") } } catch (_: Exception) { null }
        if (imdb != null && imdb.matches(Regex("tt\\d+"))) {
            fun onSplash(bitmap: android.graphics.Bitmap) {
                splashLogo.setImageBitmap(bitmap); splashLogo.visibility = View.VISIBLE; splashTitle.visibility = View.GONE
            }
            fun showLogo(bitmap: android.graphics.Bitmap) {
                // Already written out: the words stay for this opening, the logo takes over once the picture is there.
                if (splashTitle.visibility == View.VISIBLE && splash.visibility == View.VISIBLE && !everReady) lateLogo = { onSplash(bitmap) } else onSplash(bitmap)
                showPauseLogo(bitmap)
            }
            // The opening card's own pictures when it has them: loading them again made them blink.
            val kept = OpeningArtwork.has(imdb)
            OpeningArtwork.art.takeIf { kept }?.let(art::setImageBitmap) ?: loadSplashImage("https://images.metahub.space/background/medium/$imdb/img") { art.setImageBitmap(it) }
            val words = fromCard && OpeningArtwork.inWords
            val logo = OpeningArtwork.logo.takeIf { kept }
            if (logo != null && !words) { onSplash(logo); showPauseLogo(logo) }
            else {
                if (!words) {
                    // A moment without a name, rather than words that turn into the logo.
                    splashTitle.visibility = View.INVISIBLE
                    view.postDelayed({ if (splashLogo.visibility != View.VISIBLE) splashTitle.visibility = View.VISIBLE }, OpeningArtwork.LOGO_WAIT_MS)
                }
                OpeningArtwork.load(this, "https://images.metahub.space/logo/medium/$imdb/img") {
                    if (!isDestroyed) { if (it != null) showLogo(it) else splashTitle.visibility = View.VISIBLE }
                }
            }
        }
    }

    /** The logo came after the title was written out on the loading screen: shown from the next time that appears. */
    private var lateLogo: (() -> Unit)? = null

    /** The pause screen's logo; its soft shadow takes a while to draw, which froze the loading screen on the main thread. */
    private fun showPauseLogo(logo: android.graphics.Bitmap) {
        Thread {
            val shadowed = runCatching { withShadow(logo) }.getOrNull() ?: return@Thread
            runOnUiThread { if (!isDestroyed) { pauseLogoArt.setImageBitmap(shadowed); updatePauseLogo(); updateControls() } }
        }.apply { isDaemon = true }.start()
    }

    private fun loadSplashImage(address: String, transform: (android.graphics.Bitmap) -> android.graphics.Bitmap = { it }, done: (android.graphics.Bitmap) -> Unit) {
        Thread {
            try {
                ArtworkClient.init(applicationContext)
                val bytes = ArtworkClient.bytes(address)
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.let(transform)
                if (bitmap != null) runOnUiThread { if (!isDestroyed) done(bitmap) }
            } catch (_: Exception) { /* The title text remains on the splash. */ }
        }.start()
    }

    private fun setRing(show: Boolean) {
        val ring = bufferingRing ?: return
        if (!show) splashHandler.removeCallbacks(showRingLater)
        if (show == (ring.visibility == View.VISIBLE)) return
        ring.animate().cancel()
        if (show) { ring.visibility = View.VISIBLE; ring.start(); ring.animate().alpha(1f).setDuration(150).start() }
        else { ring.stop(); ring.alpha = 0f; ring.visibility = View.GONE }
    }

    private fun setSplash(show: Boolean) {
        if (!::splash.isInitialized) return
        if (show) {
            splashTitle.text = InAppPlaybackSession.title.ifBlank { getString(R.string.t_loading) }
            if (splash.visibility != View.VISIBLE) { splash.alpha = if (fromCard && !everReady) 1f else 0f; splash.visibility = View.VISIBLE }
            splash.animate().cancel(); splash.animate().alpha(1f).setDuration(220).start()
            splashHandler.removeCallbacks(loadingTick); loadingTick.run()
            if (splashPulse == null) splashPulse = ValueAnimator.ofFloat(1f, 0.35f).apply {
                duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
                addUpdateListener { CardLog.frame("player"); val value = OpeningArtwork.breath(); splashLogo.alpha = value; splashTitle.alpha = value }
                start()
            }
        } else if (splash.visibility == View.VISIBLE) {
            splash.animate().cancel()
            splash.animate().alpha(0f).setDuration(SPLASH_FADE_MS).withEndAction {
                splash.visibility = View.GONE; splashPulse?.cancel(); splashPulse = null
                CardLog.end("loading screen over"); lateLogo?.invoke(); lateLogo = null
                splashHandler.removeCallbacks(loadingTick); loadingStrip.stop()
            }.start()
        }
    }

    /**
     * The loading card: the current step (Usenet: NZB, news servers, release check, archive; debrid and direct links:
     * the service), then how much of the start (or, after a stall, of the cushion) has arrived, filling the strip.
     */
    private fun updateLoadingPanel() {
        if (!::loadingPanel.isInitialized) return
        if (askingSince > 0) {
            loadingPanel.visibility = View.VISIBLE; loadingStrip.travel(); loadingFormat.visibility = View.GONE
            val seconds = (android.os.SystemClock.elapsedRealtime() - askingSince) / 1000
            loadingLine.text = getString(R.string.tc_quality_asking) + if (seconds >= 3) "  $seconds s" else ""
            return
        }
        val exo = player
        if (fromCard && exo == null && InAppPlaybackSession.error == null) {
            loadingPanel.visibility = View.VISIBLE; loadingStrip.travel(); loadingFormat.visibility = View.GONE
            loadingLine.text = intent.getStringExtra("opening_line").orEmpty().takeIf { it.isNotBlank() && it != PlaybackStatus.preparing() } ?: PlaybackStatus.line()
            return
        }
        // Only while a link starts: a seek or a rebuffer later shows the ring alone (a live channel the pulsing logo).
        if (exo == null || InAppPlaybackSession.error != null || !streamStarting) { loadingPanel.visibility = View.GONE; loadingStrip.stop(); return }
        loadingPanel.visibility = View.VISIBLE
        val ahead = if (exo.duration > 0 && exo.bufferedPosition > exo.currentPosition) exo.bufferedPosition - exo.currentPosition else 0L
        val target = if (everReady) 10_000L else 2_500L
        val p2p = p2pStart
        if (p2p != null) {
            // P2P: the engine's share of the start is the bar; the player's own buffer counts once it has some.
            val percent = maxOf(p2p.percent, if (ahead > 0) (ahead * 100 / target).toInt() else 0).coerceIn(0, 99)
            if (percent > 0) loadingStrip.fill(percent) else loadingStrip.travel()
            loadingLine.text = p2p.headline
        } else if (ahead > 0) {
            val percent = (ahead * 100 / target).coerceIn(1, 99).toInt()
            loadingStrip.fill(percent)
            loadingLine.text = (if (everReady) getString(R.string.t_status_buffering) else PlaybackStatus.preparing().removeSuffix("…")) + "  $percent%"
        } else {
            loadingStrip.travel()
            loadingLine.text = if (everReady) getString(R.string.t_status_buffering) else PlaybackStatus.line()
        }
        // A Usenet release's format on its own line under the status, once it is open ("7z 🔒 · 29 parts").
        val format = PlaybackStatus.format
        loadingFormat.text = format.orEmpty(); loadingFormat.visibility = if (format == null) View.GONE else View.VISIBLE
    }

    private fun updateSplash() {
        if (askingSince > 0) return                // TorBox is asked, on the splash
        if (fromCard && player == null && !everReady && InAppPlaybackSession.error == null) return      // about to start
        val state = player?.playbackState
        if (state == Player.STATE_READY) {
            if (!everReady) UsenetStartTimes.firstPicture()?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            // Once ever, on a phone: the first Usenet link that shows a picture says it can be cast to a TV.
            if (!everReady && DeviceLayout.phone && InAppPlaybackSession.sourceAddon?.substringBefore('|') == PlaybackDebrid.USENET) {
                val tips = getSharedPreferences("pov_tips", MODE_PRIVATE)
                if (!tips.getBoolean("cast_usenet", false)) { tips.edit().putBoolean("cast_usenet", true).apply(); Toast.makeText(this, getString(R.string.t_cast_tip_usenet), Toast.LENGTH_LONG).show() }
            }
            // The pause screen (Settings → Player → Info screen on pause) is ready before a pause.
            if (!everReady && PauseInfoPreferences(this).enabled) panelIdentity()?.let(PlayerPanels::preloadPaused)
            // Previews are looked for with the first picture, not at the next look.
            if (!everReady) { view.removeCallbacks(seekrLookup); view.post(seekrLookup) }
            everReady = true; streamStarting = false; controlsAfterLoading()
            if (LinkLanguage.unsure != null) view.post { if (!stopped) checkLinkLanguage() }
            linkShowedPicture = true; splashHandler.removeCallbacks(startTimeout)
        }
        // A failure before the first picture: the controls (Retry, Streams) are needed after all.
        if (InAppPlaybackSession.error != null) controlsAfterLoading()
        val live = intent.getBooleanExtra("live", false)
        val waiting = InAppPlaybackSession.error == null && player != null &&
            (state == Player.STATE_BUFFERING || (state == Player.STATE_IDLE && !everReady) ||
                // The same link is about to be tried again after a glitch.
                (state == Player.STATE_IDLE && player?.playerError != null) ||
                // A live channel reconnecting after a drop (see InAppPlaybackSession): the loading screen, not a frozen frame.
                (state == Player.STATE_IDLE && live))
        if (!waiting) { splashHandler.removeCallbacks(showSplashLater); setSplash(false); setRing(false); return }
        // A seek or a stall in a video already showing keeps its picture, with just the ring. Live channels and a link
        // that hasn't shown a picture yet have the loading screen.
        if (everReady && !streamStarting && !live) {
            splashHandler.removeCallbacks(showSplashLater); setSplash(false)
            if (bufferingRing?.visibility != View.VISIBLE) {
                splashHandler.removeCallbacks(showRingLater)
                splashHandler.postDelayed(showRingLater, maxOf(500, (quietSeekUntil - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0)))
            }
            return
        }
        setRing(false)
        // First load shows at once; a rebuffer waits briefly so quick seeks never flash the splash.
        if (!everReady) setSplash(true)
        else if (splash.visibility != View.VISIBLE) {
            splashHandler.removeCallbacks(showSplashLater)
            val quiet = (quietSeekUntil - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0)
            splashHandler.postDelayed(showSplashLater, maxOf(500, quiet))
        }
    }

    private lateinit var skipPill: SkipPill
    private class SkipAction(val key: String, val label: String, val progress: Float, val next: Boolean, val run: () -> Unit)
    private var skipAction: SkipAction? = null
    /** When each segment's button first appeared, so it tucks away after a while if ignored. */
    private val skipFirstSeen = HashMap<String, Long>()
    private val skipUsed = HashSet<String>()
    private val episode: PlaybackIdentity? by lazy {
        try { intent.getStringExtra("identity")?.let { PlaybackIdentity.fromJson(org.json.JSONObject(it)) } } catch (_: Exception) { null }
    }
    private val skipTicker = object : Runnable {
        override fun run() {
            updateSkip()
            if (!stopped) view.postDelayed(this, 250)
        }
    }
    /**
     * Skip intro / recap / credits while inside one, and Next episode once an episode's end credits start (or in its
     * last 40 seconds when the credits aren't known). Ignored, the button tucks away after 12 s while the controls are
     * hidden; it is always there while they show.
     */
    private fun updateSkip() {
        val exo = player
        val duration = exo?.duration?.takeIf { it > 0 && it != C.TIME_UNSET }
        val series = episode?.type == "series"
        val preferences = SkipButtonPreferences(this)
        // Auto-play next episode: an episode that plays to its very end goes straight on to the next.
        if (exo != null && series && preferences.autoNext && exo.playbackState == Player.STATE_ENDED && "next" !in skipUsed &&
            InAppPlaybackSession.error == null) { playNextEpisode(); return }
        // A movie, or an episode with auto-next off, that plays to its end: back to the links after a moment.
        if (exo != null && exo.playbackState == Player.STATE_ENDED && InAppPlaybackSession.error == null && !(series && preferences.autoNext)) {
            if (endedAt == 0L) endedAt = android.os.SystemClock.elapsedRealtime()
            else if (android.os.SystemClock.elapsedRealtime() - endedAt >= END_CLOSE_MS && !isFinishing) { endedAt = 0L; InAppPlaybackSession.stop(); finish(); return }
        } else endedAt = 0L
        if (exo == null || duration == null || !preferences.enabled || seekPreview.active ||
            activeDialog?.isShowing == true || InAppPlaybackSession.error != null) { hideSkip(); nextCountdownFrom = 0L; return }
        InAppPlaybackSession.readyTheSkip(exo)
        val position = exo.currentPosition
        val segments = InAppPlaybackSession.skipSegments
        val segment = segments.firstOrNull { position >= it.startMs && position < (it.endMs ?: duration) - 1_500 }
        val creditsKnown = segments.any { it.kind == SkipKind.CREDITS }
        val action = when {
            series && segment?.kind == SkipKind.CREDITS && segment.endMs == null ->
                SkipAction("next", getString(R.string.t_next_episode), (position - segment.startMs).toFloat() / (duration - segment.startMs), true) { playNextEpisode() }
            segment != null -> {
                val end = segment.endMs ?: duration
                SkipAction("${segment.kind}:${segment.startMs}", segment.kind.label, (position - segment.startMs).toFloat() / (end - segment.startMs), false) {
                    skipUsed += "${segment.kind}:${segment.startMs}"; InAppPlaybackSession.skipTo(exo, end); hideSkip()
                }
            }
            series && !creditsKnown && duration - position in 1..40_000 ->
                SkipAction("next", getString(R.string.t_next_episode), 1f - (duration - position) / 40_000f, true) { playNextEpisode() }
            else -> null
        }
        if (action == null || action.key in skipUsed) { hideSkip(); nextCountdownFrom = 0L; return }
        // Skip automatically: once per part, so going back into it plays it. A part without a known end (a movie's credits,
        // which may hide an extra scene) keeps its button; an episode's last credits go on with Auto-play next episode.
        if (preferences.autoSkip && segment?.endMs != null && action.key != "next") {
            if (!exo.isPlaying) { hideSkip(); return }
            action.run()
            playerNote(getString(when (segment.kind) {
                SkipKind.INTRO -> R.string.sk_intro_skipped
                SkipKind.RECAP -> R.string.sk_recap_skipped
                SkipKind.CREDITS -> R.string.sk_credits_skipped
            }))
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val firstSeen = skipFirstSeen.getOrPut(action.key) { now }
        if (!view.isControllerFullyVisible && action.key != "next" && now - firstSeen > 12_000) { hideSkip(); return }
        skipAction = action
        // Auto-play next episode: a 10 s countdown on the button once the credits start (or in the last 12 s when
        // they aren't known, so the episode itself is never cut short). Rewinding out of the credits cancels it.
        val countdownZone = action.key == "next" && preferences.autoNext && (creditsKnown || duration - position <= NEXT_COUNTDOWN_MS + 2_000)
        val sinceLastTick = now - lastSkipTick
        lastSkipTick = now
        if (!countdownZone) { nextCountdownFrom = 0L; skipPill.show(action.label, null); return }
        if (nextCountdownFrom == 0L) {
            if (!exo.isPlaying) { skipPill.show(action.label, null); return }
            nextCountdownFrom = now
        } else if (!exo.isPlaying) nextCountdownFrom += sinceLastTick // paused: the countdown holds
        val elapsed = now - nextCountdownFrom
        val countdown = if (preferences.autoSkip && creditsKnown) NEXT_COUNTDOWN_MS / 2 else NEXT_COUNTDOWN_MS
        if (elapsed >= countdown) { nextCountdownFrom = 0L; playNextEpisode(); return }
        val seconds = ((countdown - elapsed + 999) / 1000).coerceAtLeast(1)
        skipPill.show(getString(R.string.t_next_episode_in_x, seconds), elapsed.toFloat() / countdown)
    }
    /** When the Next Episode countdown started (0: not counting), moved on while paused so the countdown holds. */
    private var nextCountdownFrom = 0L
    private var lastSkipTick = 0L

    private fun hideSkip() {
        skipAction = null
        if (!::skipPill.isInitialized) return
        // Never leave focus on a button that is going away: hand it back to the seek bar.
        if (skipPill.hasFocus()) view.findViewById<View>(androidx.media3.ui.R.id.exo_progress)?.requestFocus()
        skipPill.hide()
    }

    /** Closes the player and asks Home to play the next episode (or the next season's first). */
    private fun playNextEpisode() {
        val current = intent.getStringExtra("identity") ?: return
        skipUsed += "next"; hideSkip()
        // Home picks this up when it comes back to the front, whether the player was opened for a result or reopened
        // from the mini player.
        nextEpisodeAfter = current
        InAppPlaybackSession.stop(); finish()
    }

    /** P2P playback: peers and download speed in the gap before Audio, every second (gone for any other link). */
    private var p2pStatsBusy = false
    /** The start estimate of the P2P video now opening; a new one for each start. */
    private var p2pStart: dev.pov.tv.data.P2pEngine.StartEstimate? = null
    private val p2pTicker = object : Runnable {
        override fun run() {
            if (stopped) return
            view.postDelayed(this, 1_000)
            // The speed counter, read once a second: the speed line shows it, and Debrid stats keep it while the
            // player is filling its buffer (once the buffer is full it isn't downloading, so that time isn't counted).
            val tickAt = android.os.SystemClock.elapsedRealtime()
            PlaybackSpeed.sample(tickAt)
            player?.let { exo ->
                // A finished fill's average speed is Debrid stats' speed (topping up only shows the video's bitrate).
                PlaybackSpeed.track(tickAt, exo.isLoading, loadedMs(exo))?.let(dev.pov.tv.data.DebridStats::speed)
            }
            val label = view.findViewById<TextView>(R.id.pov_p2p_stats) ?: return
            val space = view.findViewById<View>(R.id.pov_p2p_stats_space)
            fun hide() { label.visibility = View.GONE; space?.visibility = View.GONE }
            val hash = dev.pov.tv.data.P2pEngine.ADDRESS.find(InAppPlaybackSession.sourceUrl)?.groupValues?.get(1)
                ?: return showSpeed(label, space, ::hide)
            if (p2pStatsBusy) return
            p2pStatsBusy = true
            uiScope.launch {
                val stats = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { dev.pov.tv.data.P2pEngine.stats(hash) }
                p2pStatsBusy = false
                if (stats == null) return@launch hide()
                // While the video starts, the loading card says when it will start, and where it comes from.
                if (streamStarting) {
                    val estimate = p2pStart ?: dev.pov.tv.data.P2pEngine.StartEstimate().also { p2pStart = it }
                    estimate.update(stats)
                    PlaybackStatus.stage(estimate.headline)
                    PlaybackStatus.format = listOfNotNull(stats.swarm, estimate.hint).joinToString("\n")
                } else p2pStart = null
                if (label.compoundDrawablesRelative[0] == null) {
                    val size = (18 * resources.displayMetrics.density).toInt()
                    androidx.core.content.ContextCompat.getDrawable(this@PlayerActivity, R.drawable.pov_p2p_logo)?.let { icon ->
                        icon.setBounds(0, 0, size, size); label.setCompoundDrawablesRelative(icon, null, null, null)
                    }
                }
                label.text = "${stats.peers} ${if (stats.peers == 1) "peer" else "peers"}   ·   ${stats.speed}" +
                    if (dev.pov.tv.data.P2pEngine.throughVpn) "   ·   VPN" else ""
                label.visibility = View.VISIBLE; space?.visibility = View.VISIBLE
            }
        }
    }

    /**
     * Show download speed (Settings → Playback, on by default): an arrow and how fast the video arrives, in the P2P
     * line's place (the player's logos already say where it comes from). With the read-ahead full the player isn't
     * downloading: a check mark, the seconds loaded and the last speed it had instead of 0. Usenet over two or more news providers adds each one's share.
     */
    private fun showSpeed(label: TextView, space: View?, hide: () -> Unit) {
        if (!PlaybackSpeed.shown(dev.pov.tv.data.SecureStore(this))) return hide()
        val exo = player ?: return hide()
        label.setCompoundDrawablesRelative(null, null, null, null)
        val line = PlaybackSpeed.line(PlaybackSpeed.latest, loadedMs(exo)?.let { it / 1000 },
            { getString(R.string.t_speed_seconds_loaded, it.toInt()) }, { getString(R.string.t_speed_filled_at, it) }) ?: return
        // With the Chapters button too, an episode's row has no room for the last fill's speed: its last button was cut off.
        label.text = if (chapters.isNotEmpty() && line.startsWith("\u2713")) line.substringBefore(" · ") else line
        label.visibility = View.VISIBLE; space?.visibility = View.VISIBLE
    }

    /** How far the player has loaded past the picture now showing (ms), null when not known. */
    private fun loadedMs(exo: Player): Long? =
        if (exo.duration > 0 && exo.bufferedPosition >= exo.currentPosition) exo.bufferedPosition - exo.currentPosition else null

    private val endTimeTicker = object : Runnable {
        override fun run() { updateEndTime(); if (!stopped) view.postDelayed(this, 15_000) }
    }
    /** "Ends at 9:42 PM": remaining time at the current speed, added to the TV's local clock. */
    private fun updateEndTime() {
        val label = view.findViewById<TextView>(R.id.pov_end_time) ?: return
        // The corner holds the clock, alone and large, the same for every kind of video; "Ends at" beneath it on films and
        // episodes. A live channel has no end (LIVE shows at the end of the seek bar): its guide sits beside the play button.
        val clock = android.text.format.DateFormat.getTimeFormat(this)
        val now = clock.format(java.util.Date())
        label.gravity = Gravity.END
        if (intent.getBooleanExtra("live", false)) { showGuide(); cornerText(label, now, null); return }
        val exo = player
        val remaining = exo?.let { it.duration - it.currentPosition } ?: -1
        if (exo == null || exo.duration <= 0 || remaining <= 0) { cornerText(label, now, null); return }
        val speed = exo.playbackParameters.speed.takeIf { it > 0f } ?: 1f
        val end = java.util.Date(System.currentTimeMillis() + (remaining / speed).toLong())
        cornerText(label, now, getString(R.string.t_ends_at) + clock.format(end))
    }

    /** The clock a third larger than the corner's own text, and an optional smaller grey line beneath. */
    private fun cornerText(label: TextView, time: String, below: String?) {
        val text = android.text.SpannableStringBuilder(time)
        text.setSpan(android.text.style.RelativeSizeSpan(1.6f), 0, time.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (below != null) {
            val from = text.length + 1
            text.append("\n").append(below)
            text.setSpan(android.text.style.RelativeSizeSpan(0.9f), from, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.setSpan(android.text.style.ForegroundColorSpan(0xCCFFFFFF.toInt()), from, text.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        label.text = text; label.maxLines = 2
        label.visibility = View.VISIBLE
    }

    private var swallowBack = false
    /** The controls showing were brought up by Back: another Back leaves (any other way up, Back hides them). */
    private var controlsShownByBack = false
    private var zapTicket = 0
    private var zapToast: Toast? = null

    private fun showZapName(name: String) {
        zapToast?.cancel()
        zapToast = Toast.makeText(this, name, Toast.LENGTH_SHORT).also { it.show() }
    }

    /** Channel up/down: the next channel plays here, in place; the title, logo, badges and guide follow it. */
    private fun switchChannel(next: Intent) {
        failedLiveUrls.clear()
        autoNextTries = 0
        // Back keeps the channel playing for Live TV's picture as before the switch: the page that built [next] may be
        // gone (Android closed it behind the player), and its "keep" state with it.
        if (intent.getBooleanExtra("keep_session", false)) next.putExtra("keep_session", true)
        setIntent(next)
        activeDialog?.dismiss()
        observedError = null
        streamStarting = true; p2pStart = null
        if (!InAppPlaybackSession.start(this, next)) { Toast.makeText(this, getString(R.string.t_this_link_did_not_return_a), Toast.LENGTH_LONG).show(); return }
        InAppPlaybackSession.attachPlayerView(view)
        pauseLogoArt.setImageDrawable(null); splashLogo.setImageDrawable(null); splashLogo.visibility = View.GONE
        splashTitle.text = next.getStringExtra("title").orEmpty(); splashTitle.visibility = View.VISIBLE
        loadChannelLogo()
        armStartTimeout()
        updateControls()
        ensureLiveGuide()
    }

    /** A live channel: its own logo takes the title logo's place (top left, and on the loading screen). */
    private fun loadChannelLogo() {
        intent.getStringExtra("channel_logo")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }?.let { address ->
            loadSplashImage(address, LogoCleanup::clean) {
                // The pulsing logo alone, as for films: the name stays only for a channel without one.
                splashLogo.setImageBitmap(it); splashLogo.visibility = View.VISIBLE; splashTitle.visibility = View.GONE
                showPauseLogo(it)
            }
        }
    }
    private val iptvBadge: String get() {
        val source = intent.getStringExtra("source_name")?.trim().orEmpty().removePrefix("IPTV · ").trim().take(30)
        // The IPTV logo on the right already says IPTV: the badge names the source alone.
        return source.ifEmpty { "IPTV" }
    }

    /** The live channel's programmes from its TV guide (handed over by the channel page): t = title, s/e = start/stop ms. */
    private val guide: List<Triple<String, Long, Long>> get() = guideFor(intent.getStringExtra("epg").orEmpty())
    private var guideCache: Pair<String, List<Triple<String, Long, Long>>> = "" to emptyList()
    private fun guideFor(epg: String): List<Triple<String, Long, Long>> {
        if (guideCache.first == epg) return guideCache.second
        val list = IptvGuide.fromJson(epg)
        guideCache = epg to list
        return list
    }

    /** The late guide answer in flight (account to channel), and the ticket that tells answers apart after a zap. */
    private var guideFetchFor: Pair<String, String>? = null
    private var guideTicket = 0

    /**
     * A live channel opened before its guide landed (the handover carried none): ask Home for it now, and show
     * Now/Next when it arrives. Nothing when there is no channel to ask about, or the answer is already here.
     */
    private fun ensureLiveGuide() {
        if (!intent.getBooleanExtra("live", false) || !intent.getStringExtra("epg").isNullOrBlank()) return
        val account = intent.getStringExtra("epg_account").orEmpty()
        val channel = intent.getStringExtra("epg_channel").orEmpty()
        if (account.isBlank() || channel.isBlank()) return
        val asked = account to channel
        if (guideFetchFor == asked) return
        guideFetchFor = asked
        val ticket = ++guideTicket
        Thread {
            val json = runCatching { PlayerShowInfo.liveGuide?.invoke(account, channel) }.getOrNull()
            runOnUiThread {
                if (guideFetchFor == asked) guideFetchFor = null
                if (isDestroyed || isFinishing || ticket != guideTicket || json.isNullOrBlank()) return@runOnUiThread
                // The channel may have zapped on while the answer was out: only this channel's guide belongs here.
                if (intent.getStringExtra("epg_account").orEmpty() != account || intent.getStringExtra("epg_channel").orEmpty() != channel) return@runOnUiThread
                if (!intent.getStringExtra("epg").isNullOrBlank()) return@runOnUiThread
                intent.putExtra("epg", json)
                updateControls()
            }
        }.apply { isDaemon = true; name = "live-guide" }.start()
    }

    /**
     * Beside the play button, where films keep their jump buttons: "Now: Bigg Boss · until 21:00" with a thin line for how
     * far in it is, and the next programme beneath; nothing without a guide.
     */
    private fun showGuide() {
        val box = view.findViewById<View>(R.id.pov_live_guide) ?: return
        val time = System.currentTimeMillis()
        val index = guide.indexOfFirst { it.second <= time && it.third > time }
        if (index < 0) { box.visibility = View.GONE; return }
        val clock = android.text.format.DateFormat.getTimeFormat(this)
        val on = guide[index]
        view.findViewById<TextView>(R.id.pov_live_now)?.text = getString(R.string.live_guide_now, on.first, clock.format(java.util.Date(on.third)))
        view.findViewById<android.widget.ProgressBar>(R.id.pov_live_progress)?.progress =
            ((time - on.second) * 1000 / (on.third - on.second).coerceAtLeast(1)).toInt().coerceIn(0, 1000)
        val next = guide.getOrNull(index + 1)
        view.findViewById<TextView>(R.id.pov_live_next)?.apply {
            text = next?.let { getString(R.string.live_guide_next, it.first, clock.format(java.util.Date(it.second))) }.orEmpty()
            visibility = if (next == null) View.GONE else View.VISIBLE
        }
        box.visibility = View.VISIBLE
    }

    /** No panel behind the logo: a soft shadow traced from its own shape keeps it readable over a bright frame. */
    private fun withShadow(logo: android.graphics.Bitmap): android.graphics.Bitmap {
        val blur = dp(10)
        val out = android.graphics.Bitmap.createBitmap(logo.width + blur * 2, logo.height + blur * 2, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val shadow = android.graphics.Paint().apply {
            color = Color.BLACK; alpha = 170; maskFilter = android.graphics.BlurMaskFilter(blur.toFloat(), android.graphics.BlurMaskFilter.Blur.NORMAL)
        }
        canvas.drawBitmap(logo.extractAlpha(), blur.toFloat(), blur.toFloat() + dp(2), shadow)
        canvas.drawBitmap(logo, blur.toFloat(), blur.toFloat(), null)
        return out
    }

    /** "S01E03" at once, then " - Title" once Home's (usually cached) episode list answers. */
    private fun showEpisodeLine() {
        val identity = panelIdentity()?.takeIf { it.type == "series" && it.season > 0 } ?: return
        val code = String.format(java.util.Locale.US, "S%02dE%02d", identity.season, identity.episode)
        pauseEpisode.text = code; pauseEpisode.visibility = View.VISIBLE
        Thread {
            val title = runCatching { PlayerShowInfo.details?.invoke(identity)?.episodes
                ?.firstOrNull { it.season == identity.season && it.episode == identity.episode }?.title }.getOrNull()
            if (!title.isNullOrBlank()) runOnUiThread { if (!isDestroyed) pauseEpisode.text = "$code - $title" }
        }.apply { isDaemon = true }.start()
    }

    /** Subtitles move up to just above the badges while the controls show, and back when they hide. */
    private fun placeSubtitles() {
        val panel = view.findViewById<View>(R.id.pov_bottom_scrim)
        val top = if (view.isControllerFullyVisible && panel != null && view.height > 0)
            (view.height - (panel.height.takeIf { it > 0 } ?: panel.layoutParams.height) + panel.paddingTop - dp(6)) / view.height.toFloat() else 1f
        InAppPlaybackSession.keepSubtitlesAbove(if (top in 0.5f..1f) top else 1f)
    }

    /**
     * TV: controls that come up have the seek bar selected, which seeks (Left / Right) and pauses (OK) at once; Down goes
     * to the buttons. Pause where there is nothing to seek (live channels, a length not known yet).
     */
    private fun focusMainControl() {
        val exo = player
        val seeks = DeviceLayout.tv && !intent.getBooleanExtra("live", false) && exo != null && exo.isCurrentMediaItemSeekable && exo.duration > 0
        if (!seeks || !timeline.requestFocus()) view.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause).requestFocus()
    }
    /** Media3 selects Pause whenever its controls appear. */
    private val pauseToBar = Runnable {
        if (DeviceLayout.tv && !isDestroyed && view.isControllerFullyVisible && currentFocus?.id == androidx.media3.ui.R.id.exo_play_pause) focusMainControl()
    }
    /** The film's length was not known yet when the controls first came up; false once it was, or a key was pressed. */
    private var barWhenKnown = true

    private fun updatePauseLogo() {
        if (!::pauseLogo.isInitialized) return
        val exo = player
        // The name stands in for a missing logo.
        val nameOnly = pauseLogoArt.drawable == null && InAppPlaybackSession.title.isNotBlank()
        pauseName.text = InAppPlaybackSession.title
        pauseName.visibility = if (nameOnly) View.VISIBLE else View.GONE
        val show = exo != null && (pauseLogoArt.drawable != null || nameOnly) && exo.playbackState == Player.STATE_READY &&
            // The title logo shows while paused, and also beside the controls while they are open.
            (!exo.playWhenReady || view.isControllerFullyVisible) &&
            !seekPreview.active && splash.visibility != View.VISIBLE && InAppPlaybackSession.error == null
        if (show == (pauseLogo.visibility == View.VISIBLE && pauseLogo.alpha > 0f && pauseLogo.tag != "hiding")) return
        pauseLogo.animate().cancel()
        if (show) {
            pauseLogo.tag = null; pauseLogo.visibility = View.VISIBLE
            pauseLogo.animate().alpha(1f).setDuration(260).start()
        } else {
            pauseLogo.tag = "hiding"
            pauseLogo.animate().alpha(0f).setDuration(160).withEndAction { pauseLogo.visibility = View.GONE; pauseLogo.tag = null }.start()
        }
    }

    /** The language marks last drawn on the Audio and Subtitles buttons, so the icons are only rebuilt on a change. */
    private var trackMarks: Pair<String, String>? = null

    /** The Audio and Subtitles buttons show the chosen track's flag beside their icons (none for subtitles off). */
    private fun updateTrackFlags() {
        val tracks = player?.currentTracks ?: return
        fun chosenTrack(type: Int): String? = tracks.groups.firstOrNull { it.type == type && it.isSelected }?.let { group ->
            (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it).language }
        }
        fun chosen(type: Int): String? = if (type == C.TRACK_TYPE_TEXT) InAppPlaybackSession.overlayFormat()?.language ?: chosenTrack(type) else chosenTrack(type)
        val marks = TrackFlagIcon.markFor(chosen(C.TRACK_TYPE_AUDIO)) to TrackFlagIcon.markFor(chosen(C.TRACK_TYPE_TEXT))
        if (marks == trackMarks) return
        trackMarks = marks
        fun apply(id: Int, icon: Int, mark: String) {
            val button = view.findViewById<android.widget.TextView>(id) ?: return
            val base = androidx.core.content.ContextCompat.getDrawable(this, icon) ?: return
            val drawable = TrackFlagIcon(base, mark).apply { setBounds(0, 0, intrinsicWidth, intrinsicHeight) }
            button.setCompoundDrawablesRelative(drawable, null, null, null)
        }
        apply(R.id.pov_audio, R.drawable.pov_ic_audio, marks.first)
        apply(R.id.pov_subtitles, R.drawable.pov_ic_subtitles, marks.second)
    }

    private fun updateControls() {
        updateTrackFlags()
        if (barWhenKnown && (player?.duration ?: 0L) > 0 && view.isControllerFullyVisible) { barWhenKnown = false; view.post(pauseToBar) }
        // A jump button shows only when the video runs past that point (and on TV: the phone's row has no room).
        val length = player?.duration?.takeIf { it > 0 && it != C.TIME_UNSET } ?: 0L
        // Up to four points spread over this video's own length, so a short episode gets useful buttons too.
        val points = if (DeviceLayout.tv) jumpPoints(length) else emptyList()
        JUMPS.forEachIndexed { index, id ->
            val button = view.findViewById<android.widget.Button>(id) ?: return@forEachIndexed
            val at = points.getOrNull(index)
            button.visibility = if (at == null) View.GONE else View.VISIBLE
            if (at != null && button.tag != at) {
                button.tag = at; button.text = jumpLabel(at); button.contentDescription = getString(R.string.t_jump_to_x, jumpLabel(at))
            }
        }
        updateChapters(length)
        updateSplash()
        updatePauseLogo()
        updateEndTime()
        if (player?.playbackState == Player.STATE_READY) cachedLinkAttempt = false
        // With the title logo (and the episode line) in the corner, the name above the seek bar is left out and the
        // media badges take its place; without a logo the name stays.
        val logoShown = ::pauseLogoArt.isInitialized && (pauseLogoArt.drawable != null || InAppPlaybackSession.title.isNotBlank())
        view.findViewById<TextView>(R.id.pov_playback_title).apply {
            text = InAppPlaybackSession.title.ifBlank { getString(R.string.t_now_playing) }
            visibility = if (logoShown) View.GONE else View.VISIBLE
        }
        view.findViewById<View>(R.id.pov_media_badges)?.let { badges ->
            val params = badges.layoutParams as LinearLayout.LayoutParams
            val start = if (logoShown) 0 else dp(16)
            if (params.marginStart != start) { params.marginStart = start; badges.layoutParams = params }
        }
        PlaybackDebrid.bind(view, InAppPlaybackSession.debridService, InAppPlaybackSession.sourceUrl, InAppPlaybackSession.sourceAddon,
            InAppPlaybackSession.proxied)
        // Usenet links end the row with a USENET badge; their provider and indexer logos sit with the service logos.
        val usenet = InAppPlaybackSession.sourceAddon?.substringBefore('|') == PlaybackDebrid.USENET
        val torboxUsenet = InAppPlaybackSession.sourceAddon?.substringBefore('|') == PlaybackDebrid.TORBOX_USENET
        val deepbridUsenet = InAppPlaybackSession.sourceAddon?.substringBefore('|') == PlaybackDebrid.DEEPBRID_USENET
        // A live channel: no clock times (the stream's few seconds of buffer are not a length); a red LIVE ends the seek bar.
        val live = intent.getBooleanExtra("live", false)
        if (live) {
            view.findViewById<View>(androidx.media3.ui.R.id.exo_position)?.let { if (it.visibility != View.INVISIBLE) it.visibility = View.INVISIBLE }
            view.findViewById<View>(androidx.media3.ui.R.id.exo_duration)?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
            view.findViewById<View>(R.id.pov_live_label)?.let { if (it.visibility != View.VISIBLE) it.visibility = View.VISIBLE }
        }
        view.findViewById<PlayerBadgeRow>(R.id.pov_media_badges)?.show(mediaBadges(playingFormat(C.TRACK_TYPE_VIDEO), playingFormat(C.TRACK_TYPE_AUDIO)) +
            listOfNotNull(PlayerBadge("USENET", PlayerBadgeKind.USENET).takeIf { usenet },
                // A link from one of the viewer's IPTV sources: its badge sits with the others, not with the logos.
                // IPTV: the source's own name in its badge ("IPTV · uncrustable"), for viewers with several sources.
                PlayerBadge(iptvBadge, PlayerBadgeKind.IPTV).takeIf { intent.getBooleanExtra("iptv", false) },
                PlayerBadge("TORBOX USENET", PlayerBadgeKind.USENET).takeIf { torboxUsenet },
                PlayerBadge("DEEPBRID USENET", PlayerBadgeKind.USENET).takeIf { deepbridUsenet },
                PlayerBadge("OFFCLOUD USENET", PlayerBadgeKind.USENET).takeIf { InAppPlaybackSession.sourceAddon?.substringBefore('|') == PlaybackDebrid.OFFCLOUD_USENET },
                PlayerBadge("PREMIUMIZE USENET", PlayerBadgeKind.USENET).takeIf { InAppPlaybackSession.sourceAddon?.substringBefore('|') == PlaybackDebrid.PREMIUMIZE_USENET }))
        val speed = player?.playbackParameters?.speed ?: 1f
        speedButton.text = getString(R.string.t_speed_x, speedLabel(speed))
        (speedButton as? PlayerActionButton)?.phoneText = speedLabel(speed).takeIf { speed != 1f }
        updateQuality()
        controls.refreshPlaybackState()
    }

    /** The format playing for [type]: ExoPlayer's decoder input, or (mpv) the selected track's. */
    /** A converted video is described by what plays: the file's name and size are the original's (4K, Dolby Vision, 87 GB). */
    private fun mediaBadges(video: androidx.media3.common.Format?, audio: androidx.media3.common.Format?): List<PlayerBadge> =
        if (InAppPlaybackSession.quality == 0) PlayerMediaBadges.from(PlayerMediaFacts.from(InAppPlaybackSession.mediaName, InAppPlaybackSession.mediaSize, video, audio))
        else PlayerMediaBadges.from(PlayerMediaFacts.from("", null, video, audio)) +
            PlayerBadge(getString(R.string.tc_transcoded).uppercase(), PlayerBadgeKind.SOURCE)

    /** What the Info sheet shows for the video playing now. */
    private fun streamInfo(): PlayerStreamInfo {
        val video = playingFormat(C.TRACK_TYPE_VIDEO)
        val audio = playingFormat(C.TRACK_TYPE_AUDIO)
        val drawn = InAppPlaybackSession.overlayFormat()
        val subtitle = drawn ?: player?.currentTracks?.groups?.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
            ?.let { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat) }
        // The source: the add-on, indexer or news provider names behind the link, then the debrid service.
        val names = InAppPlaybackSession.sourceAddon.orEmpty().split('|').map(String::trim).filter(String::isNotBlank)
            .map(PlaybackDebrid::describe) + listOfNotNull(InAppPlaybackSession.debridService?.let(PlaybackDebrid::describe))
        val source = PlayerStreamInfo.sourceLabel(names).ifBlank { intent.getStringExtra("source_name").orEmpty() }
        return PlayerStreamInfo(source = source, engine = if (InAppPlaybackSession.usingMpv) "mpv" else "ExoPlayer",
            fileName = InAppPlaybackSession.mediaName, sizeBytes = InAppPlaybackSession.mediaSize.takeIf { InAppPlaybackSession.quality == 0 }, video = video, audio = audio,
            subtitle = subtitle, subtitleAdded = drawn != null || subtitle?.id.orEmpty().startsWith("pov-sub:") || subtitle?.id.orEmpty().contains(":pov-sub:"),
            durationMs = player?.duration ?: C.TIME_UNSET, videoDecoder = InAppPlaybackSession.videoDecoder, audioDecoder = InAppPlaybackSession.audioDecoder)
    }

    /**
     * Sync to speech from the pinned button: the sheet closes and the video plays on while Nabrio listens. A bubble says
     * it started; the session's own bubble gives the result, and one more says so when no clear match came.
     */
    private fun syncToSpeechInBackground() {
        val app = applicationContext
        fun bubble(text: String) = if (!isFinishing && !isDestroyed) playerNote(text) else Toast.makeText(app, text, Toast.LENGTH_SHORT).show()
        bubble(getString(R.string.ssync_speech_starting))
        var said = 0
        InAppPlaybackSession.syncToSpeech(object : InAppPlaybackSession.SpeechSyncListener {
            // A note at 1:00 and 2:00 heard, so the long listen doesn't look stuck.
            override fun progress(heardSeconds: Int, paused: Boolean) {
                val minute = heardSeconds / 60
                if (!paused && minute in 1..2 && minute > said) {
                    said = minute
                    bubble(app.getString(R.string.ssync_speech_listening, String.format(java.util.Locale.US, "%d:%02d", minute, 0)))
                }
            }
            override fun done(result: dev.pov.tv.data.SpeechAligner.Result?) {
                when {
                    // Nothing when listening stopped because the player closed or another video started.
                    result == null -> if (!isFinishing && !isDestroyed && InAppPlaybackSession.canSyncToSpeech()) bubble(app.getString(R.string.ssync_speech_failed))
                    // Too small a change for the session's bubble: still say it is done.
                    kotlin.math.abs(result.offsetMs) < 150 && result.factor == 1.0 -> bubble(app.getString(R.string.ssync_speech_done, SubtitleSync.label()))
                }
            }
        })
    }

    private fun playingFormat(type: Int): androidx.media3.common.Format? {
        val current = player ?: return null
        (current as? ExoPlayer)?.let { return if (type == C.TRACK_TYPE_VIDEO) it.videoFormat else it.audioFormat }
        return current.currentTracks.groups.firstOrNull { it.type == type && it.isSelected }?.getTrackFormat(0)
    }

    private fun showPlaybackFailure(error: PlaybackException) {
        if (stopped || isFinishing || isDestroyed) return
        observedError = error
        // The converted video failed: the file itself is still there, so it plays on from the same spot.
        if (InAppPlaybackSession.quality > 0) {
            DiagLog.i("PovQuality", "${InAppPlaybackSession.quality}p failed (${error.errorCodeName}); back to the original")
            Toast.makeText(this, getString(R.string.tc_quality_failed), Toast.LENGTH_LONG).show()
            playOriginal(); return
        }
        if (cachedLinkAttempt) {
            cachedLinkAttempt = false; setResult(RESULT_FIRST_USER, Intent().putExtra("cached_identity", intent.getStringExtra("identity"))); InAppPlaybackSession.stop(); finish(); return
        }
        // Settings → Playback → Player engine Auto: a format or container this player can't handle plays in mpv,
        // from the same spot, instead of stopping here.
        // Not Dolby Vision Profile 5: mpv shows it green and pink (no HDR10 picture inside, and mpv here can't convert it).
        val dolbyOnly = (error as? VideoCompatibilityException)?.issue?.dolbyProfile == 5
        if (!dolbyOnly && PlayerEngine.get(this) == PlayerEngine.AUTO && !InAppPlaybackSession.usingMpv && deadUsenetKind(error) == null && formatFailure(error)) {
            switchToMpv(); return
        }
        if (dolbyOnly && PlaybackFallback.enabled(this) && playNextLink(error, DeadLink.UNPLAYABLE)) return
        if (error is VideoCompatibilityException) {
            showSheet(getString(R.string.t_choose_a_compatible_video), error.issue.message,
                listOf(PlayerSheetChoice(getString(R.string.t_choose_another_source)) { showStreams() }))
            return
        }
        // A Usenet release that is gone (or can't be streamed): the next link plays by itself; only when none is
        // left does a sheet say so, plainly and without a Retry that can't help.
        val fallback = PlaybackFallback.enabled(this)
        deadUsenetKind(error)?.let { kind ->
            if (fallback && playNextLink(error, kind)) return
            showSheet(getString(R.string.t_playback_stopped),
                if (kind == DeadLink.MISSING) getString(R.string.t_release_missing_pick_another) else usenetReason(error) ?: failureReason(error),
                listOf(PlayerSheetChoice(getString(R.string.t_browse_sources)) { showStreams() }))
            return
        }
        // Settings → Playback → Automatic fallback: any other failure (network, server, timeout) goes to the next link too.
        if (fallback && playNextLink(error, DeadLink.FAILED)) return
        // A live channel has no title identity or link search: its spare links arrived with the channel instead.
        if (fallback && playNextLiveLink(DeadLink.FAILED)) return
        showSheet(getString(R.string.t_playback_stopped), getString(R.string.t_x_code_x, failureReason(error), error.errorCodeName),
            listOf(
                PlayerSheetChoice(getString(R.string.t_retry)) { if (!stopped) { observedError = null; InAppPlaybackSession.retry(); armStartTimeout() } },
                // The title's other links open right here in the Streams panel; picking one continues from the same spot.
                PlayerSheetChoice(getString(R.string.t_browse_sources)) { showStreams() }
            ))
    }

    /** A failure about the file's format (decoder, container), not the network or the link: another engine may play it. */
    private fun formatFailure(error: PlaybackException): Boolean = error is VideoCompatibilityException ||
        error.errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ||
        error.errorCode in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED

    /** Reopens the playing link with mpv, here in this same player screen, at the current spot. */
    private fun switchToMpv() {
        val from = InAppPlaybackSession.startIntent ?: intent
        val at = player?.currentPosition?.takeIf { it > 0 } ?: from.getLongExtra("resume", 0L)
        val next = Intent(from).putExtra("resume", at).putExtra("engine_mpv", true)
        Toast.makeText(this, getString(R.string.t_switching_to_mpv), Toast.LENGTH_LONG).show()
        activeDialog?.dismiss()
        observedError = null
        streamStarting = true; p2pStart = null
        if (!InAppPlaybackSession.start(this, next)) { Toast.makeText(this, getString(R.string.t_mpv_couldnt_play), Toast.LENGTH_LONG).show(); return }
        setIntent(next)
        InAppPlaybackSession.attachPlayerView(view)
        armStartTimeout()
        updateControls()
    }

    private enum class DeadLink { MISSING, UNPLAYABLE, FAILED, TIMEOUT, /** Plays, but without the viewer's audio language. */ LANGUAGE }

    /**
     * A "MULTi" link that doesn't name its languages was chosen by itself for the preferred one: now that it is open its
     * tracks tell. Without the language the next link plays; with nothing else to try this one goes on.
     */
    private fun checkLinkLanguage() {
        val code = LinkLanguage.unsure ?: return
        val sounds = player?.currentTracks?.groups?.filter { it.type == C.TRACK_TYPE_AUDIO }.orEmpty()
        if (sounds.isEmpty()) return
        LinkLanguage.unsure = null
        if (stopped || !PlaybackFallback.enabled(this) || !LinkLanguage.missing(code, sounds.map { it.getTrackFormat(0).language.orEmpty() })) return
        dev.pov.tv.UsenetLog.i("link without the preferred audio language ($code); looking for the next one")
        playNextLink(PlaybackException("no $code audio", null, PlaybackException.ERROR_CODE_UNSPECIFIED), DeadLink.LANGUAGE)
    }

    /** The playing link has shown its first picture (the start timeout no longer applies to it). */
    private var linkShowedPicture = false

    /** Start timeout (Settings → Playback, Off by default): no picture in time → the next link, like a failure. */
    private val startTimeout = Runnable { startTimedOut() }

    /** Starts the start-timeout clock for the link that is starting now. */
    private fun armStartTimeout() {
        splashHandler.removeCallbacks(startTimeout)
        linkShowedPicture = false
        val seconds = PlaybackFallback.timeoutSeconds(this)
        if (seconds <= 0 || !PlaybackFallback.enabled(this)) return
        splashHandler.postDelayed(startTimeout, seconds * 1_000L)
    }

    private fun startTimedOut() {
        if (stopped || isFinishing || isDestroyed || linkShowedPicture || InAppPlaybackSession.error != null) return
        // Seek previews still being made on the loading screen, a sheet open, or a link switch already on its way:
        // look again shortly instead of cutting in.
        if (switching || activeDialog?.isShowing == true) { splashHandler.postDelayed(startTimeout, 2_000); return }
        if (player?.playbackState == Player.STATE_READY) { linkShowedPicture = true; return }
        val error = PlaybackException(getString(R.string.t_the_link_took_too_long_to), null, PlaybackException.ERROR_CODE_TIMEOUT)
        dev.pov.tv.UsenetLog.i("start timeout (${PlaybackFallback.timeoutSeconds(this)} s): no picture yet")
        // A link tried from the link list goes back there, which moves on to the next cached link itself.
        if (cachedLinkAttempt) { showPlaybackFailure(error); return }
        observedError = error
        if (playNextLiveLink(DeadLink.TIMEOUT)) return
        if (!playNextLink(error, DeadLink.TIMEOUT)) showPlaybackFailure(error)
    }

    /** Why a Usenet link can't play: its release gone from the providers, or a set the app can't stream; null otherwise. */
    private fun deadUsenetKind(error: Throwable): DeadLink? {
        var cause: Throwable? = error
        var refused = false
        while (cause != null) {
            when (cause) {
                is dev.pov.tv.usenet.MissingArticleException, is dev.pov.tv.usenet.ReleaseIncompleteException -> return DeadLink.MISSING
                is dev.pov.tv.usenet.UsenetRefusedException, is dev.pov.tv.usenet.UnsupportedSetException -> {
                    refused = true
                    // A link refused earlier this session keeps only its reason's text.
                    if (cause.message?.contains("no longer ha") == true) return DeadLink.MISSING
                }
            }
            cause = cause.cause
        }
        return if (refused) DeadLink.UNPLAYABLE else null
    }

    /** The Usenet reason in viewer terms (a compressed set, a password), when there is one. */
    private fun usenetReason(error: Throwable): String? {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is dev.pov.tv.usenet.UsenetRefusedException || cause is dev.pov.tv.usenet.UnsupportedSetException) return cause.message?.takeIf { it.isNotBlank() }
            cause = cause.cause
        }
        return null
    }

    /** Links tried by themselves after dead ones in this player, and waits for the link search to finish. */
    private var autoNextTries = 0
    private var linkWaits = 0

    /**
     * Plays the next link after the one that just failed as dead ([kind]), at the same spot, skipping links already
     * found dead this session, and says so briefly. False when there is no other link (or enough have been tried).
     */
    private fun playNextLink(error: PlaybackException, kind: DeadLink): Boolean {
        val media = InAppPlaybackSession.playbackIdentity ?: return false
        if (!media.imdbId.startsWith("tt") || autoNextTries >= MAX_AUTO_NEXT || switching) return false
        val ours = StreamChoices.key == StreamChoices.keyOf(media)
        val links = if (ours) StreamChoices.items else null
        if (links == null) {
            // The title's links aren't known yet (playing from Continue Watching): find them, then try again.
            if (!StreamChoices.has(media)) StreamChoices.searcher?.invoke(media)
            if (linkWaits++ < LINK_WAITS && (StreamChoices.searching || !ours)) {
                view.postDelayed({ if (!stopped && observedError === error) showPlaybackFailure(error) }, LINK_WAIT_MS)
                return true
            }
            return false
        }
        val playingUrl = InAppPlaybackSession.sourceUrl
        val playingName = InAppPlaybackSession.mediaName
        val checksOnPlay = dev.pov.tv.data.DebridServices.connected(dev.pov.tv.data.SecureStore(this)).any { it in dev.pov.tv.data.LinkDebrids.CHECK_ON_PLAY }
        val current = links.indexOfFirst { source ->
            (source.directUrl.isNotBlank() && source.directUrl == playingUrl) ||
                (playingName.isNotBlank() && SourceBadges.name(source).let { it.isNotBlank() && playingName.contains(it.take(40)) })
        }
        links.getOrNull(current)?.let { PlaybackFallback.failed += TvChoiceKeys.source(it) }
        val title = StreamChoices.keyOf(media)
        // In the viewer's language first (Preferred audio language in links, or the flag chosen on the links page).
        val rest = LinkLanguage.after(this, title, links, current).filter { source ->
            source.directUrl != playingUrl && !(source.directUrl.isNotBlank() && UsenetPlayback.refused(source.directUrl)) &&
                TvChoiceKeys.source(source) !in PlaybackFallback.failed &&
                // An uncached torrent can't start by itself, unless a service that checks on play may have it.
                (source.directUrl.isNotBlank() || source.cached || checksOnPlay)
        }.toList()
        val next = rest.firstOrNull() ?: run {
            // Links are left, only not in the language they are kept to.
            if (kind != DeadLink.LANGUAGE && LinkLanguage.scope(this, title)?.strict == true && links.size > current + 1)
                Toast.makeText(this, getString(R.string.ll_no_more), Toast.LENGTH_LONG).show()
            return false
        }
        LinkLanguage.picked(this, title, next)
        autoNextTries++
        val at = player?.currentPosition ?: 0L
        val name = SourceBadges.name(next).ifBlank { next.title }.lineSequence().firstOrNull().orEmpty().take(60)
        dev.pov.tv.UsenetLog.i("dead link (${kind.name.lowercase()}); playing the next one by itself: $name")
        val message = when (kind) {
            DeadLink.MISSING -> getString(R.string.t_missing_release_trying_next, name)
            DeadLink.UNPLAYABLE -> getString(R.string.t_link_cant_stream_trying_next, name)
            DeadLink.FAILED -> getString(R.string.t_stream_failed_trying_next, name)
            DeadLink.TIMEOUT -> getString(R.string.t_start_timeout_trying_next, PlaybackFallback.timeoutSeconds(this).toString(), name)
            DeadLink.LANGUAGE -> getString(R.string.ll_not_in_link, LinkLanguage.name(this), name)
        }
        // That one couldn't be prepared either: on to the one after it, and only then the message.
        val skip = { _: String -> PlaybackFallback.failed += TvChoiceKeys.source(next); if (!stopped && kind != DeadLink.LANGUAGE) showPlaybackFailure(error) }
        runSwitch(media, next, at, message, skip) {
            switcher.prepare(next, media, rest)
        }
        return true
    }

    /** Live spare links already found dead in this player (cleared when the channel switches). */
    private val failedLiveUrls = mutableSetOf<String>()

    /**
     * Plays the channel's next spare link after the one that just failed, keeping every live extra of the
     * channel. False for non-live playback, when no spare is left, or enough have been tried.
     */
    private fun playNextLiveLink(kind: DeadLink): Boolean {
        if (stopped || switching || autoNextTries >= MAX_AUTO_NEXT) return false
        if (!intent.getBooleanExtra("live", false)) return false
        val playingUrl = InAppPlaybackSession.sourceUrl
        val backups = PlaybackFallback.decodeBackups(intent.getStringExtra("live_backups"))
        val next = PlaybackFallback.nextBackup(backups, playingUrl, failedLiveUrls) ?: return false
        failedLiveUrls += playingUrl
        autoNextTries++
        val name = next.name.lineSequence().firstOrNull().orEmpty().take(60)
        dev.pov.tv.UsenetLog.i("dead live link (${kind.name.lowercase()}); playing the next one by itself: $name")
        val message = if (kind == DeadLink.TIMEOUT)
            getString(R.string.t_start_timeout_trying_next, PlaybackFallback.timeoutSeconds(this).toString(), name)
        else getString(R.string.t_stream_failed_trying_next, name)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        val from = InAppPlaybackSession.startIntent ?: intent
        val start = Intent(from).putExtra("url", next.url).putExtra("resume", 0L)
            .putExtra("headers", org.json.JSONObject(next.headers).toString())
            .putExtra("media_name", next.name).putExtra("media_size", next.sizeBytes)
        observedError = null
        streamStarting = true
        if (!InAppPlaybackSession.start(this, start)) return false
        InAppPlaybackSession.attachPlayerView(view)
        armStartTimeout()
        updateControls()
        return true
    }

    /** What actually went wrong, from the player's error code, instead of one message for every failure. */
    private fun failureReason(error: PlaybackException): String = when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, PlaybackException.ERROR_CODE_IO_NO_PERMISSION ->
            getString(R.string.t_the_server_refused_this_link_it)
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, PlaybackException.ERROR_CODE_TIMEOUT ->
            getString(R.string.t_the_link_took_too_long_to)
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ->
            L10n.tr(R.string.t_the_connection_to_the_server_was, "The connection to the server was lost. Check the internet connection, then try again.")
        in PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED..PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ->
            L10n.tr(R.string.t_this_file_couldn_t_be_read, "This file couldn't be read. It may be damaged or in an unsupported format: pick another source.")
        in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ->
            getString(R.string.t_this_x_couldn_t_decode_this, if (DeviceLayout.tv) "TV" else "device")
        else -> getString(R.string.t_the_video_stream_stopped_unexpectedly_even)
    }

    private fun trackChoices(exo: Player) = TRACK_TYPES.flatMap { trackChoices(exo, it) }

    /** [type]'s menu choices; subtitles include the ones Nabrio draws itself. */
    private fun trackChoices(exo: Player, type: Int): List<PlayerTrackChoice> {
        val choices = PlayerTrackOptions.choices(exo.currentTracks, exo.trackSelectionParameters, type)
        return if (type == C.TRACK_TYPE_TEXT) PlayerTrackOptions.withAdded(choices, InAppPlaybackSession.overlayChoices()) else choices
    }

    /** One sheet for both: Audio and Subtitles side by side, opened with [type]'s column focused. */
    private fun showTracks(type: Int) {
        val exo = player ?: return
        // Extra online subtitles kept back at the start join now (the sheet refreshes when the tracks arrive).
        InAppPlaybackSession.addPendingSubtitles()
        // Audio and Subtitles are separate buttons, so each opens only its own list.
        val title = if (type == C.TRACK_TYPE_TEXT) getString(R.string.t_subtitles) else getString(R.string.t_audio)
        val loading = exo.playbackState == Player.STATE_IDLE || exo.playbackState == Player.STATE_BUFFERING
        val columns = TRACK_TYPES.filter { it == type }.ifEmpty { listOf(C.TRACK_TYPE_AUDIO) }.map { trackType ->
            val choices = trackChoices(exo, trackType)
            val rows = choices.map { choice -> PlayerSheetChoice(choice.label, choice.checked, selectable = choice.selectable) {
                if (player === exo && !stopped && choice.kind == TrackChoiceKind.ADDED) InAppPlaybackSession.chooseOverlay(choice.index)
                else if (player === exo && !stopped) {
                    // One of the file's own (or Automatic / Off): Nabrio's drawn subtitle goes off first.
                    if (trackType == C.TRACK_TYPE_TEXT) InAppPlaybackSession.chooseOverlay(-1)
                    val stillAvailable = choice.kind != TrackChoiceKind.TRACK || exo.currentTracks.groups.any {
                        it.mediaTrackGroup == choice.group && choice.index in 0 until it.length && it.isTrackSupported(choice.index)
                    }
                    if (stillAvailable) {
                        if (trackType == C.TRACK_TYPE_AUDIO && !choice.checked) InAppPlaybackSession.audioChosen()
                        exo.trackSelectionParameters = PlayerTrackOptions.apply(exo.trackSelectionParameters, choice)
                    }
                    else showSheet(title, getString(R.string.t_tracks_changed_open_this_menu_again),
                        listOf(PlayerSheetChoice(getString(R.string.t_close)) {}))
                }
            } }
            // The column's settings sit pinned above its list, so many tracks never push them out of reach.
            val pinned = if (trackType == C.TRACK_TYPE_TEXT) listOfNotNull(PlayerSheetChoice(getString(R.string.t_subtitle_sync_x, SubtitleSync.label())) { showSubtitleSync() },
                PlayerSheetChoice(getString(R.string.t_subtitle_style)) { showSubtitleStyle() },
                // Only when the subtitle showing can be timed to the speech (an added one, not in mpv).
                PlayerSheetChoice(getString(R.string.ssync_speech)) { syncToSpeechInBackground() }.takeIf { InAppPlaybackSession.canSyncToSpeech() }) else listOf(PlayerSheetChoice(getString(R.string.t_volume_boost_x, boostLabel())) { showBoost() })
            // A subtitle from OpenSubtitles.com's API in the list: their required credit under it (only then).
            val description = PlayerTrackOptions.description(choices, trackType, loading)
            val credit = trackType == C.TRACK_TYPE_TEXT && choices.any { it.label.contains(dev.pov.tv.data.OpenSubtitlesApi.SOURCE) }
            PlayerSheetColumn(if (trackType == C.TRACK_TYPE_AUDIO) getString(R.string.t_audio) else getString(R.string.t_subtitles),
                if (credit) listOf(description, getString(R.string.opensubtitles_credit)).filter { it.isNotBlank() }.joinToString("\n") else description, rows, pinned)
        }
        showSheet(title, "", columns, 0)
        activeTrackType = type
        activeTrackChoices = trackChoices(exo)
        activeTracksLoading = loading
    }

    private fun showSubtitleSync() {
        finishSeek(cancelled = true)
        activeDialog?.dismiss()
        activeTrackType = null
        activeTrackChoices = emptyList()
        activeTracksLoading = false
        // Hide the controls so the subtitles stay in view while they are being moved.
        controls.dismiss()
        activeDialog = SubtitleSyncPicker.show(this, InAppPlaybackSession.chosenAddedSubtitleUrl(), positionMs = { player?.currentPosition ?: 0L },
            dismissed = { activeDialog = null; if (!stopped) controls.show() })
    }

    private fun showSubtitleStyle() {
        val preferences = SubtitlePreferences(this)
        showSheet(getString(R.string.t_subtitle_style), getString(R.string.t_applies_to_text_subtitles_image_subtitles), listOf(
            PlayerSheetChoice(getString(R.string.t_presets_netflix_prime_youtube_style)) { showSubtitlePresets() },
            PlayerSheetChoice(getString(R.string.t_font_x, preferences.fontLabel)) { showSubtitleFonts() },
            PlayerSheetChoice(getString(R.string.t_transparent_background), preferences.transparentBackground) {
                preferences.transparentBackground = !preferences.transparentBackground
                preferences.applyTo(view); InAppPlaybackSession.refreshSubtitleStyle(); showSubtitleStyle()
            },
            PlayerSheetChoice(getString(R.string.t_bold_text), preferences.boldText) {
                preferences.boldText = !preferences.boldText
                preferences.applyTo(view); InAppPlaybackSession.refreshSubtitleStyle(); showSubtitleStyle()
            },
            PlayerSheetChoice(getString(R.string.t_subtitle_size_x, preferences.sizeLabel)) { showSubtitleSize() },
            PlayerSheetChoice(getString(R.string.t_subtitle_position_x, preferences.positionLabel)) { showSubtitlePosition() }
        ))
    }

    private fun showSubtitlePresets() {
        val preferences = SubtitlePreferences(this)
        showSheet(getString(R.string.t_subtitle_presets), getString(R.string.t_sets_the_font_colors_outline_and), SubtitlePreferences.PRESETS.map { (id, label) ->
            PlayerSheetChoice(label) { preferences.applyPreset(id); preferences.applyTo(view); InAppPlaybackSession.refreshSubtitleStyle(); showSubtitleStyle() }
        })
    }

    private fun showSubtitleFonts() {
        val preferences = SubtitlePreferences(this)
        val fonts = listOf(SubtitlePreferences.Companion.Font("", getString(R.string.t_device_default), getString(R.string.t_your_tv_s_caption_font))) + SubtitlePreferences.FONTS
        showSheet(getString(R.string.t_subtitle_font), getString(R.string.t_free_look_alikes_of_the_fonts), fonts.map { font ->
            PlayerSheetChoice(font.label, preferences.font == font.id) {
                preferences.font = font.id; preferences.applyTo(view); InAppPlaybackSession.refreshSubtitleStyle(); showSubtitleFonts()
            }
        })
    }

    private fun showSubtitlePosition() {
        finishSeek(cancelled = true)
        activeDialog?.dismiss()
        activeTrackType = null
        activeTrackChoices = emptyList()
        activeTracksLoading = false
        activeDialog = SubtitlePositionPicker.show(this, liveVideo = true,
            changed = { SubtitlePreferences(this).applyTo(view); InAppPlaybackSession.refreshSubtitleStyle() },
            dismissed = { activeDialog = null; if (!stopped) controls.show() })
    }

    private fun showSubtitleSize() {
        val preferences = SubtitlePreferences(this)
        showSheet(getString(R.string.t_subtitle_size), getString(R.string.t_medium_keeps_the_original_size), SubtitlePreferences.SIZES.mapIndexed { index, size ->
            PlayerSheetChoice(SubtitlePreferences.SIZE_LABELS[index], preferences.sizePercent == size) {
                preferences.sizePercent = size
                preferences.applyTo(view); InAppPlaybackSession.refreshSubtitleStyle(); showSubtitleStyle()
            }
        })
    }

    private fun boostLabel() = when {
        boost.gainDb == 0 -> getString(R.string.t_off)
        boost.state == VolumeBoostState.UNAVAILABLE -> getString(R.string.t_unavailable)
        else -> getString(R.string.t_x_db, boost.gainDb)
    }

    private fun showBoost() {
        showSheet(getString(R.string.t_volume_boost),
            getString(R.string.t_boost_decoded_pcm_audio_in_software),
            SessionVolumeBoost.STEPS.map { db -> PlayerSheetChoice(
                if (db == 0) getString(R.string.t_off_normal_audio_2) else getString(R.string.t_x_db, db), boost.gainDb == db
            ) {
                if (player != null && !stopped) {
                    val state = InAppPlaybackSession.setVolumeBoostGain(db)
                    updateControls()
                    val result = when (state) {
                        VolumeBoostState.OFF -> getString(R.string.t_volume_boost_off)
                        VolumeBoostState.WAITING_FOR_AUDIO -> getString(R.string.t_software_boost_will_start_when_decoded)
                        VolumeBoostState.UNAVAILABLE -> getString(R.string.t_software_boost_is_unavailable_on_this)
                        VolumeBoostState.REQUESTED -> getString(R.string.t_x_db_software_boost_active, boost.gainDb)
                    }
                    Toast.makeText(this, result, Toast.LENGTH_SHORT).show()
                }
            } })
    }

    /** Kodi-style tempo: audio is time-stretched with its pitch kept, for this playback only. */
    private fun showSpeed() {
        val current = player?.playbackParameters?.speed ?: 1f
        showSheet(getString(R.string.t_playback_speed),
            getString(R.string.t_voices_keep_their_normal_pitch_applies),
            SPEEDS.map { speed -> PlayerSheetChoice(if (speed == 1f) getString(R.string.t_normal_1) else speedLabel(speed), current == speed) { applySpeed(speed) } })
    }

    /** 1× → 1.25× → 1.5× → 1.75× → 2× → 1×; from a slower speed (picked in the full list) the next step is 1×. */
    private fun cycleSpeed() {
        val current = player?.playbackParameters?.speed ?: 1f
        val next = SPEED_CYCLE.firstOrNull { it > current + 0.01f } ?: 1f
        applySpeed(next)
        // The new speed flashes briefly in the middle of the screen.
        if (!seekPreview.active) {
            seekLabel.removeCallbacks(hideSpeedFlash)
            seekLabel.text = if (next == 1f) getString(R.string.t_normal_1) else speedLabel(next)
            seekLabel.visibility = View.VISIBLE
            seekLabel.announceForAccessibility(seekLabel.text)
            seekLabel.postDelayed(hideSpeedFlash, 900)
        }
    }
    private val hideSpeedFlash = Runnable { if (!seekPreview.active) seekLabel.visibility = View.GONE }

    /** "TorBox 1080p" picked on the link itself: TorBox is asked first, and the original is never opened. */
    // [usual]: from Settings, so only a file bigger than [height] is converted and any other just plays.
    private fun convertThenStart(height: Int, usual: Boolean) {
        if (InAppPlaybackSession.hasActive()) { InAppPlaybackSession.leaveTorrent(); InAppPlaybackSession.stop() }
        setSplash(true)
        splashTitle.text = intent.getStringExtra("title").orEmpty().ifBlank { getString(R.string.t_loading) }
        view.hideController(); view.useController = false
        val link = intent.getStringExtra("url").orEmpty(); val app = applicationContext
        val name = intent.getStringExtra("media_name").orEmpty()
        val language = AudioPreferences(this).language.takeIf { it.isNotBlank() }
        val began = android.os.SystemClock.elapsedRealtime()
        Thread {
            val api = dev.pov.tv.data.TorBoxApi(dev.pov.tv.data.SecureStore(app))
            if (usual && !runCatching { api.biggerThan(link, name, height) }.getOrDefault(false)) {
                runCatching { api.removeConverted() }       // kept for a conversion that isn't needed after all
                runOnUiThread { if (!isFinishing && !isDestroyed) startOriginal() }
                return@Thread
            }
            runOnUiThread { if (!isFinishing && !isDestroyed) { askingSince = began; updateLoadingPanel() } }
            val result = runCatching { api.convert(link, height, language) }
            DiagLog.i("PovQuality", "${height}p from the link: " + result.fold({ "ready after ${android.os.SystemClock.elapsedRealtime() - began} ms · audio ${it.audio + 1} of ${it.audios} (${it.times})" },
                { "refused (${(it as? dev.pov.tv.data.ApiException)?.errorKey.orEmpty().ifBlank { it.javaClass.simpleName }})" }))
            if (isFinishing || isDestroyed) { runCatching { api.removeConverted() }; return@Thread }
            runOnUiThread {
                if (isFinishing || isDestroyed) { Thread { runCatching { api.removeConverted() } }.start(); return@runOnUiThread }
                askingSince = 0L
                intent.removeExtra("start_quality")
                result.onSuccess { intent.putExtra("url", it.url).putExtra("quality", height).putExtra("quality_of", link); startSession() }
                    // Not possible (no Pro plan, TorBox busy): the film still plays, as it is.
                    .onFailure { Toast.makeText(this, uiErrorMessage(it as? Exception ?: Exception(it)) + " " + getString(R.string.tc_plays_original), Toast.LENGTH_LONG).show(); startOriginal() }
            }
        }.start()
    }

    /** The file as it is after all. */
    private fun startOriginal() = startSession()

    /** The link the Quality button was last decided for. */
    private var qualityCheckedFor = ""
    private var changingQuality = false

    /** Quality shows only for a file in the viewer's TorBox: TorBox is who converts it. */
    private fun updateQuality() {
        val quality = InAppPlaybackSession.quality
        qualityButton.text = getString(R.string.tc_quality_x, if (quality == 0) getString(R.string.tc_quality_original) else "${quality}p")
        (qualityButton as? PlayerActionButton)?.phoneText = "${quality}p".takeIf { quality > 0 }
        val link = InAppPlaybackSession.fileUrl
        if (link == qualityCheckedFor) return
        qualityCheckedFor = link
        qualityButton.visibility = View.GONE
        if (InAppPlaybackSession.debridService != "torbox" || intent.getBooleanExtra("live", false) || link.isEmpty()) return
        val app = applicationContext
        Thread {
            val found = runCatching { dev.pov.tv.data.TorBoxApi(dev.pov.tv.data.SecureStore(app)).canConvert(link) }.getOrDefault(false)
            if (found) runOnUiThread { if (!isDestroyed && qualityCheckedFor == link) qualityButton.visibility = View.VISIBLE }
        }.start()
    }

    /** Original, or a smaller picture TorBox makes of it for a slow connection; nothing is ever made larger. */
    private fun showQuality() {
        val now = InAppPlaybackSession.quality
        val width = if (now > 0) InAppPlaybackSession.qualityWidth else playingFormat(C.TRACK_TYPE_VIDEO)?.width?.takeIf { it > 0 } ?: 0
        val smaller = listOf(1080 to 1920, 720 to 1280, 480 to 854).filter { (_, wide) -> width == 0 || width > wide }.map { it.first }
        showSheet(getString(R.string.tc_quality), getString(R.string.tc_quality_hint),
            listOf(PlayerSheetChoice(getString(R.string.tc_quality_original), now == 0) { if (now != 0) playOriginal() }) +
                smaller.map { height -> PlayerSheetChoice("${height}p (${getString(R.string.tc_transcoded)})", now == height) { if (now != height) playConverted(height, width) } })
    }

    private fun playConverted(height: Int, width: Int) {
        if (changingQuality || switching) return
        val exo = player ?: return
        val link = InAppPlaybackSession.fileUrl
        val sounds = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        // Its place among the file's sound tracks; a converted copy holds only one, so there the language alone says it.
        val track = if (InAppPlaybackSession.quality > 0) -1 else sounds.indexOfFirst { it.isSelected }
        val language = sounds.firstOrNull { it.isSelected }
            ?.let { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it).language } }
        changingQuality = true
        activeDialog?.dismiss()
        Toast.makeText(this, getString(R.string.tc_quality_asking), Toast.LENGTH_SHORT).show()
        val app = applicationContext; val began = android.os.SystemClock.elapsedRealtime()
        Thread {
            val result = runCatching { dev.pov.tv.data.TorBoxApi(dev.pov.tv.data.SecureStore(app)).convert(link, height, language, track) }
            result.onSuccess { DiagLog.i("PovQuality", "${height}p ready after ${android.os.SystemClock.elapsedRealtime() - began} ms · audio ${it.audio + 1} of ${it.audios} (${it.times})") }
                .onFailure { DiagLog.i("PovQuality", "${height}p refused: ${(it as? dev.pov.tv.data.ApiException)?.errorKey.orEmpty().ifBlank { it.javaClass.simpleName }}") }
            runOnUiThread {
                changingQuality = false
                // The viewer left, or picked another link meanwhile: the torrent added for this isn't needed.
                if (isFinishing || isDestroyed || InAppPlaybackSession.fileUrl != link) {
                    if (InAppPlaybackSession.quality == 0) Thread { runCatching { dev.pov.tv.data.TorBoxApi(dev.pov.tv.data.SecureStore(app)).removeConverted() } }.start()
                    return@runOnUiThread
                }
                result.onSuccess { startQuality(it.url, height, link, width) }
                    .onFailure { Toast.makeText(this, uiErrorMessage(it as? Exception ?: Exception(it)), Toast.LENGTH_LONG).show() }
            }
        }.start()
    }

    private fun playOriginal() { activeDialog?.dismiss(); startQuality(InAppPlaybackSession.fileUrl, 0, "", 0) }

    /** The same video from [url] in this player, at the same spot. */
    private fun startQuality(url: String, height: Int, original: String, width: Int) {
        val next = InAppPlaybackSession.currentIntent(this) ?: return
        next.removeExtra("reuse_session")
        next.putExtra("url", url).putExtra("quality", height).putExtra("quality_of", original).putExtra("quality_width", width)
        observedError = null
        streamStarting = true; p2pStart = null
        if (!InAppPlaybackSession.start(this, next)) { Toast.makeText(this, getString(R.string.t_this_link_did_not_return_a), Toast.LENGTH_LONG).show(); return }
        setIntent(next)
        InAppPlaybackSession.attachPlayerView(view)
        armStartTimeout()
        updateControls()
    }

    private var screenFit = PlayerScreenFit.FIT

    /** Applies Fit / Fill / Stretch; a change the viewer made is remembered and flashed in the middle like Speed. */
    private fun setScreenFit(fit: PlayerScreenFit, announce: Boolean) {
        screenFit = fit
        view.resizeMode = fit.resizeMode
        view.findViewById<Button>(R.id.pov_screen_fit).text = getString(R.string.t_screen_x, getString(fit.label))
        if (!announce) return
        PlayerScreenFit.save(this, fit)
        seekLabel.removeCallbacks(hideSpeedFlash)
        seekLabel.text = getString(R.string.t_screen_x, getString(fit.label))
        seekLabel.visibility = View.VISIBLE
        seekLabel.announceForAccessibility(seekLabel.text)
        seekLabel.postDelayed(hideSpeedFlash, 900)
        controls.userInteraction()
    }

    /** The speed the viewer last chose: a later choice cancels the check on an earlier one. */
    private var requestedSpeed = 1f
    private fun applySpeed(speed: Float) {
        val exo = player ?: return
        if (stopped) return
        InAppPlaybackSession.setPlaybackSpeed(speed)
        requestedSpeed = speed
        updateControls()
        // Passthrough is switched to in-app decoding first; if the video still moves at 1x, say so. Judged by how far it
        // actually went in 3 s of playing (the player's own speed value can lag behind a change that worked).
        if (speed == 1f) return
        val fromPosition = exo.currentPosition; val fromTime = android.os.SystemClock.elapsedRealtime()
        view.postDelayed({
            if (player !== exo || stopped || !exo.isPlaying || requestedSpeed != speed) return@postDelayed
            val wall = android.os.SystemClock.elapsedRealtime() - fromTime
            val moved = exo.currentPosition - fromPosition
            // Halfway between 1x and the chosen speed: clearly still at 1x when below it (above it for slow speeds).
            val expected = wall * (1f + (speed - 1f) / 2f)
            val stuck = if (speed > 1f) moved < expected else moved > expected
            if (wall > 0 && moved >= 0 && stuck) {
                updateControls()
                Toast.makeText(this, getString(R.string.t_this_audio_can_t_be_played), Toast.LENGTH_LONG).show()
            }
        }, 3_000)
    }

    private fun speedLabel(speed: Float) =
        (if (speed == speed.toInt().toFloat()) speed.toInt().toString() else speed.toString().trimEnd('0')) + "×"

    private fun showOptionsMenu() {
        showSheet(getString(R.string.t_playback_options), getString(R.string.t_choose_an_action_playback_continues_while),
            listOf(
                PlayerSheetChoice(getString(R.string.t_audio)) { showTracks(C.TRACK_TYPE_AUDIO) }, PlayerSheetChoice(getString(R.string.t_subtitles)) { showTracks(C.TRACK_TYPE_TEXT) },
                PlayerSheetChoice(getString(R.string.t_subtitle_style)) { showSubtitleStyle() },
                PlayerSheetChoice(getString(R.string.t_volume_boost)) { showBoost() },
                PlayerSheetChoice(getString(R.string.t_playback_speed)) { showSpeed() },
                PlayerSheetChoice(getString(R.string.t_browse_while_playing)) { finish() },
                PlayerSheetChoice(getString(R.string.t_stop_playback)) { InAppPlaybackSession.stop(); finish() }
            ))
    }

    /**
     * The title's other links over the video. Picking one closes the player for a moment (the video carries on in the
     * mini player) while the link is prepared, then it continues from the same spot.
     */
    private fun showStreams() {
        val media = InAppPlaybackSession.playbackIdentity
        if (media == null || !media.imdbId.startsWith("tt")) {
            showSheet(getString(R.string.t_streams_2), getString(R.string.t_other_links_are_available_for_titles, BuildConfig.APP_SHORT), listOf(PlayerSheetChoice(getString(R.string.t_close)) { activeDialog?.dismiss() }))
            streamsDialog = activeDialog; return
        }
        if (!StreamChoices.has(media)) StreamChoices.searcher?.invoke(media)
        val ours = StreamChoices.key == StreamChoices.keyOf(media)
        val links = if (ours) StreamChoices.items else null
        val playing = InAppPlaybackSession.mediaName
        when {
            links == null && ours && StreamChoices.failed ->
                showSheet(getString(R.string.t_streams_2), getString(R.string.t_the_link_search_failed_check_your), listOf(PlayerSheetChoice(getString(R.string.t_try_again_2)) { StreamChoices.searcher?.invoke(media); showStreams() }))
            links == null -> showSheet(getString(R.string.t_streams_2), getString(R.string.t_searching_for_links_they_appear_here), listOf(PlayerSheetChoice(getString(R.string.t_searching), selectable = false) {}))
            links.isEmpty() -> showSheet(getString(R.string.t_streams_2), getString(R.string.t_no_other_links_were_found_for), listOf(PlayerSheetChoice(getString(R.string.t_close)) { activeDialog?.dismiss() }))
            else -> {
                // Quality, size, ≈bitrate (from this video's length), HDR, codec and language badges, as in the source list.
                val languages = SourceSortPreferences(this).languages
                val minutes = player?.duration?.takeIf { it > 0 }?.let { (it / 60_000).toInt() }
                val checkOnPlay = dev.pov.tv.data.DebridServices.connected(dev.pov.tv.data.SecureStore(this)).filter { it in dev.pov.tv.data.LinkDebrids.CHECK_ON_PLAY }
                val proxy = dev.pov.tv.data.MediaFlowProxy(dev.pov.tv.data.SecureStore(this)).load().takeIf { it.ready }
                val playingUrl = InAppPlaybackSession.sourceUrl
                fun isPlaying(source: dev.pov.tv.data.SourceItem): Boolean {
                    val name = SourceBadges.name(source)
                    return (source.directUrl.isNotBlank() && source.directUrl == playingUrl) ||
                        (playing.isNotBlank() && name.isNotBlank() && playing.contains(name.take(40)))
                }
                // The link now playing goes first (once), the rest keep their order.
                val nowPlaying = links.firstOrNull(::isPlaying)
                val ordered = listOfNotNull(nowPlaying) + links.filter { it !== nowPlaying }.take(STREAMS_SHOWN)
                val p2pOn = dev.pov.tv.data.P2p.enabled(dev.pov.tv.data.SecureStore(this@PlayerActivity))
                val entries = ordered.map { source ->
                    val name = SourceBadges.name(source)
                    val current = source === nowPlaying
                    // Only the badges, the release name and the source's own name, as in the source list.
                    StreamsPanel.Entry(source.provider.split(" + ").map(String::trim).filter(String::isNotBlank).ifEmpty { listOf(getString(R.string.t_other)) }, PlayerSheetChoice(name.ifBlank { source.title }, detail = SourceBadges.origin(source),
                        badges = SourceBadges.forRow(source, languages, minutes, checkOnPlay, logos = true),
                        // P2P's logo too, as in the link list, on torrents that would play over P2P.
                        logos = PlaybackDebrid.withP2p(source, PlaybackDebrid.rowLogos(source, checkOnPlay, proxy).first, p2pOn),
                        fadedLogos = PlaybackDebrid.rowLogos(source, checkOnPlay, proxy).second, playing = current,
                        hold = PlaybackDebrid.choices(source, checkOnPlay).takeIf { it.isNotEmpty() }?.let { services -> { pickDebrid(media, source, services) } }) {
                        if (!current) pickStream(media, source)
                    }, current)
                }
                showStreamsPanel(InAppPlaybackSession.title.ifBlank { media.title }, entries)
            }
        }
        streamsDialog = activeDialog
    }

    private val switcher by lazy { StreamSwitcher(this) }
    private var switching = false

    /** Prepares the picked link here in the player and switches to it at the same spot; the player never closes. */
    private fun pickStream(media: PlaybackIdentity, source: dev.pov.tv.data.SourceItem) {
        if (switching) { Toast.makeText(this, getString(R.string.t_preparing_the_link_you_picked), Toast.LENGTH_SHORT).show(); return }
        // After a failure the player may already be gone; the saved position still lets the new link continue.
        val at = player?.currentPosition ?: 0L
        val ordered = StreamChoices.items.orEmpty()
        activeDialog?.dismiss()
        UsenetPlayback.forgive(source.directUrl)                     // picked by the viewer: an earlier failure doesn't block it
        runSwitch(media, source, at, getString(R.string.t_preparing_x, source.title.lineSequence().firstOrNull().orEmpty().take(60))) { switcher.prepare(source, media, ordered) }
    }

    /** Hold OK on a link in Streams: pick the debrid service it plays on, continuing at the same spot. */
    private fun pickDebrid(media: PlaybackIdentity, source: dev.pov.tv.data.SourceItem, services: List<Pair<String, String>>) {
        showSheet(getString(R.string.t_play_with), SourceBadges.name(source).ifBlank { source.title }.take(80), services.map { (service, label) ->
            PlayerSheetChoice(label) {
                if (switching) { Toast.makeText(this, getString(R.string.t_preparing_the_link_you_picked), Toast.LENGTH_SHORT).show(); return@PlayerSheetChoice }
                val at = player?.currentPosition ?: 0L
                activeDialog?.dismiss()
                UsenetPlayback.forgive(source.directUrl)
                runSwitch(media, source, at, getString(R.string.t_preparing_on_x, dev.pov.tv.data.DebridServices.name(service))) {
                    switcher.prepare(source, media, StreamChoices.items.orEmpty(), only = service)
                }
            }
        })
        streamsDialog = activeDialog
    }

    private fun runSwitch(media: PlaybackIdentity, source: dev.pov.tv.data.SourceItem, at: Long, message: String,
                          /** Automatic fallback: called instead of showing why the link couldn't be prepared. */ failed: ((String) -> Unit)? = null,
                          work: () -> StreamSwitcher.Result) {
        val previous = player
        switching = true
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        Thread {
            val result = runCatching(work).getOrElse { StreamSwitcher.Result.Failed(it.message ?: getString(R.string.t_this_link_could_not_be_prepared)) }
            runOnUiThread {
                switching = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (result) {
                    is StreamSwitcher.Result.Ready -> {
                        // The picked link was skipped and a later one plays: say which, briefly.
                        result.source?.takeIf { it !== source && TvChoiceKeys.source(it) != TvChoiceKeys.source(source) }?.let { played ->
                            Toast.makeText(this, getString(R.string.t_playing_the_next_link_x, SourceBadges.name(played).ifBlank { played.title }.take(80)), Toast.LENGTH_SHORT).show()
                        }
                        // The old source may have kept playing while the chosen one was resolving.
                        val latest = previous?.takeIf { it === player && it.playerError == null }?.currentPosition
                        startSwitchedStream(media, result, latest?.takeIf { it >= 0 } ?: at, source)
                    }
                    is StreamSwitcher.Result.Failed -> if (failed != null) failed(result.message) else Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                    is StreamSwitcher.Result.ChooseFile -> showSheet(getString(R.string.t_choose_a_file), getString(R.string.t_this_link_has_several_videos_pick),
                        result.files.map { (id, name, size) ->
                            PlayerSheetChoice(name, detail = if (size > 0) getString(R.string.t_2f_gb).format(java.util.Locale.ROOT, size / 1_000_000_000.0) else "") {
                                runSwitch(media, source, at, getString(R.string.t_preparing_x, name.take(60))) { switcher.file(result.prepared, source, id) }
                            }
                        })
                }
            }
        }.start()
    }

    /** Starts the new link in this player at [at]; the session's old link is saved and released first. */
    private fun startSwitchedStream(media: PlaybackIdentity, ready: StreamSwitcher.Result.Ready, at: Long, source: dev.pov.tv.data.SourceItem) {
        val service = PlaybackDebrid.normalize(ready.service)
        val intent = Intent().putExtra("url", ready.url).putExtra("title", InAppPlaybackSession.title.ifBlank { media.title })
            .putExtra("identity", media.toJson().toString()).putExtra("key", "media:${media.imdbId}:${media.season}:${media.episode}")
            .putExtra("resume", at).putExtra("debrid_service", service)
            .putExtra("playback_account", dev.pov.tv.data.LastPlayedLinks(dev.pov.tv.data.SecureStore(this)).scope(service))
            .putExtra("media_name", ready.name).putExtra("media_size", ready.size)
            .putExtra("headers", org.json.JSONObject(ready.headers).toString())
            .putExtra("source_origin", dev.pov.tv.data.MediaFlowProxy.Origin.of(ready.source ?: source).encode())
            .putExtra("stream_subtitles", dev.pov.tv.data.StreamSubtitle.toJson((ready.source ?: source).subtitles))
            // The playing link's logos: an add-on's own (and the service behind it), or the scraper that found the torrent.
            .putExtra("source_addon", (ready.source ?: source).let { played -> if (played.directUrl.isNotEmpty()) PlaybackDebrid.tag(played) else played.scraper })
            .putExtra("source_provider", (ready.source ?: source).provider)
            .putExtra("pressed_at", android.os.SystemClock.elapsedRealtime())
        observedError = null
        streamStarting = true; p2pStart = null
        // A link picked in the Streams panel becomes the title's Last played (its next episode plays the same release).
        runCatching { LastPickStore(this).remember(media, ready.source ?: source) }
        // A link picked in Streams always starts playing, even over a paused video: staying paused looked like the
        // new link had not worked.
        if (!InAppPlaybackSession.start(this, intent)) {
            Toast.makeText(this, getString(R.string.t_this_link_did_not_return_a), Toast.LENGTH_LONG).show(); return
        }
        // Keep the activity intent on the picked link (like a channel switch), so a recreation or a process
        // restore continues it instead of the first link.
        setIntent(intent)
        InAppPlaybackSession.attachPlayerView(view)
        armStartTimeout()
        updateControls()
    }

    private fun showSheet(title: String, detail: String, choices: List<PlayerSheetChoice>) =
        showSheet(title, detail, listOf(PlayerSheetColumn("", "", choices)), 0)

    private fun showSheet(title: String, detail: String, columns: List<PlayerSheetColumn>, focusColumn: Int) {
        finishSeek(cancelled = true)
        activeDialog?.dismiss()
        activeTrackType = null
        activeTrackChoices = emptyList()
        activeTracksLoading = false
        if (isFinishing || isDestroyed) return
        controls.show()
        val dialog = PlayerOptionSheet.create(this, title, detail, columns, accent, focusColumn)
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) {
                activeDialog = null
                activeTrackType = null
                activeTrackChoices = emptyList()
                activeTracksLoading = false
                if (!stopped) controls.show()
            }
        }
        dialog.show()
    }

    /** The see-through Streams panel; it takes the place of the bottom sheet for links. */
    private fun panelIdentity(): PlaybackIdentity? = try {
        intent.getStringExtra("identity")?.let { PlaybackIdentity.fromJson(org.json.JSONObject(it)) }?.takeIf { it.imdbId.startsWith("tt") }
    } catch (_: Exception) { null }

    // The file's own chapters: gaps in the seek bar, their names while seeking, and the Chapters button.
    private var chapters: List<VideoChapter> = emptyList()
    private fun updateChapters(length: Long) {
        val found = player?.takeIf { length > 0 && !intent.getBooleanExtra("live", false) }?.let { Chapters.of(it.currentTracks, length) }.orEmpty()
        if (found == chapters) return
        chapters = found; chapterChosen = null
        timeline.setChapters(LongArray(found.size) { found[it].startMs })
        val button = view.findViewById<View>(R.id.pov_chapters)
        if (found.isEmpty() && button.hasFocus()) timeline.requestFocus()
        button.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
        if (found.isNotEmpty()) dev.pov.tv.DiagLog.i("PovPlayer", "${found.size} chapters, ${found.count { it.name != null }} with a name (${player?.currentTracks?.let(Chapters::asWritten)})")
    }
    private fun chapterName(position: Long): String? =
        Chapters.indexAt(chapters, position).takeIf { it >= 0 }?.let { ChaptersPanel.label(this, chapters, it) }

    private var chapterChosen: Long? = null
    private var chaptersPanel: ChaptersPanel? = null
    /** Keeps the playing mark right, and asks again for pictures held back while the film had too little loaded. */
    private val chaptersTick = object : Runnable {
        override fun run() {
            val panel = chaptersPanel ?: return
            player?.let { panel.playing(Chapters.playing(chapters, it.currentPosition, chapterChosen)) }
            panel.refresh()
            view.postDelayed(this, 1_000)
        }
    }

    /** Resting on the Chapters button: the pictures its panel opens on are begun, once the film has enough loaded. */
    private val chaptersSoon = Runnable {
        val exo = player ?: return@Runnable
        if (chapters.isEmpty() || activeSeekr != null || !picturesPossible() || exo.bufferedPosition - exo.currentPosition < CHAPTER_CUSHION_MS) return@Runnable
        val playing = Chapters.playing(chapters, exo.currentPosition, chapterChosen).coerceAtLeast(0)
        BuiltInSeekPreviews.want(chapters.drop(playing / 4 * 4).take(8).map { chapterSpot(it, exo.duration) })
    }

    /** Some way into the chapter: many begin on a fade from black, whose keyframe is all black. A short one: its middle. */
    private fun chapterSpot(chapter: VideoChapter, durationMs: Long): Long {
        val end = chapters.firstOrNull { it.startMs > chapter.startMs }?.startMs ?: durationMs.coerceAtLeast(chapter.startMs)
        return chapter.startMs + minOf(CHAPTER_PICTURE_MS, (end - chapter.startMs) / 2)
    }

    private fun showChapters() {
        val exo = player ?: return
        val list = chapters
        if (list.isEmpty()) return
        val shots = HashMap<Int, android.graphics.Bitmap>()
        val asked = HashMap<Int, kotlinx.coroutines.Job>()
        fun spot(index: Int) = chapterSpot(list[index], exo.duration)
        val panel = ChaptersPanel(this, InAppPlaybackSession.title.ifBlank { getString(R.string.t_now_playing) }, list, accent, picturesPossible(),
            wanted = { shown ->
                val track = activeSeekr
                // The film plays on behind the panel and its own loading comes first.
                val short = exo.isPlaying && exo.bufferedPosition - exo.currentPosition < CHAPTER_CUSHION_MS
                if (track == null) BuiltInSeekPreviews.want(if (short) emptyList() else shown.map(::spot))
                else for (index in shown) if (index !in asked && index !in shots) asked[index] = uiScope.launch {
                    val shot = runCatching { nearestSeekrFrame(track, spot(index)) }.getOrNull()
                    if (shot != null) { shots[index] = withoutBlackBars(track, shot); chaptersPanel?.refresh() }
                    // Asked again by the next tick when it failed, not at once.
                    asked.remove(index)
                }
            },
            picture = { index ->
                if (activeSeekr != null) shots.remove(index)
                else BuiltInSeekPreviews.picture(InAppPlaybackSession.sourceUrl, spot(index))?.let { withoutBlackBars(InAppPlaybackSession.sourceUrl, it) }
            },
            picked = { chapterChosen = it.startMs; jumpTo(it.startMs) })
        panel.playing(Chapters.playing(list, exo.currentPosition, chapterChosen).coerceAtLeast(0))
        showPanel(panel.dialog) {
            if (chaptersPanel === panel) { chaptersPanel = null; view.removeCallbacks(chaptersTick) }
            asked.values.toList().forEach { it.cancel() }
            BuiltInSeekPreviews.rest()
        }
        if (!panel.dialog.isShowing) return
        chaptersPanel = panel
        view.removeCallbacks(chaptersTick); view.postDelayed(chaptersTick, 1_000)
    }

    /** Info / Episodes: full-screen panels over the playing video; the controls come back when they close. */
    private fun showPanel(dialog: Dialog, closed: () -> Unit = {}) {
        finishSeek(cancelled = true)
        activeDialog?.dismiss()
        if (isFinishing || isDestroyed) return
        controls.dismiss()
        activeDialog = dialog
        dialog.setOnDismissListener {
            closed()
            if (activeDialog === dialog) { activeDialog = null; if (!stopped) controls.show() }
        }
        dialog.show()
    }

    /** An episode picked in the Episodes panel: close the player; Home searches its links and plays the best one. */
    private fun playEpisode(current: PlaybackIdentity, picked: dev.pov.tv.data.EpisodeData) {
        PlayerShowInfo.pickedEpisode = current.copy(season = picked.season, episode = picked.episode)
        hideSkip()
        InAppPlaybackSession.stop(); finish()
    }

    private fun showStreamsPanel(title: String, entries: List<StreamsPanel.Entry>) {
        finishSeek(cancelled = true)
        activeDialog?.dismiss()
        activeTrackType = null; activeTrackChoices = emptyList(); activeTracksLoading = false
        if (isFinishing || isDestroyed) return
        // The panel covers the controls; the video keeps playing behind it.
        controls.dismiss()
        val dialog = StreamsPanel.create(this, title, entries)
        activeDialog = dialog
        dialog.setOnDismissListener {
            if (activeDialog === dialog) { activeDialog = null; if (!stopped) controls.show() }
        }
        dialog.show()
    }

    /** This seek shows the row of pictures and waits for OK. */
    private var seekOnOk = false

    private fun beginOrMoveSeek(keyCode: Int): Boolean {
        val exo = player ?: return false
        if (!exo.isCurrentMediaItemSeekable || exo.duration <= 0) return false
        if (!seekPreview.active) {
            seekPreview.stepMs = SkipStepPreferences(this).milliseconds
            if (!seekPreview.begin(exo.currentPosition, exo.duration)) return false
            pendingSeekResume = null
            seekOnOk = stripPossible()
            resumeAfterSeek = exo.playWhenReady
            exo.pause()
        }
        view.removeCallbacks(commitSeek)
        if (seekKey == KeyEvent.KEYCODE_UNKNOWN || pressStarted) seekPreview.newPress()
        pressStarted = false
        seekKey = keyCode
        seekPreview.step(if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1)
        controls.show(); timeline.requestFocus()
        timeline.previewPosition = seekPreview.position
        if (seekOnOk) { showStrip(seekPreview.position, exo.duration); return true }
        seekLabel.text = "${DpadSeekPreview.time(seekPreview.position)}\n${DpadSeekPreview.offset(seekPreview.offsetSeconds * 1000)}  ·  ${DpadSeekPreview.time(exo.duration)}" +
            chapterName(seekPreview.position)?.let { "\n$it" }.orEmpty()
        seekLabel.visibility = View.VISIBLE
        showThumb(seekPreview.position)
        return true
    }

    /**
     * Looks the playing title up on Seekr once its length is known and the first picture is up (its sheets downloaded
     * during the start and took the line from the video's opening). The row of pictures doesn't wait for the answer.
     */
    private val seekrLookup: Runnable = object : Runnable {
        override fun run() {
            if (stopped) return
            player?.takeIf { everReady && it.duration > 0 }?.let { loadSeekr(it.duration) }
            view.postDelayed(this, SEEKR_LOOKUP_MS)
        }
    }

    /** Looks the title up on Seekr once and downloads its preview sheets in the background, so scrubbing is instant. */
    private fun loadSeekr(durationMs: Long) {
        if (!seekrPrefs.enabled) { startOwnPreviews(); return }
        val key = InAppPlaybackSession.secureValue(SeekrPreferences.KEY).ifBlank { BuildConfig.SEEKR_KEY }
        val media = InAppPlaybackSession.playbackIdentity
        if (media == null || key.isBlank() || !media.imdbId.startsWith("tt")) { startOwnPreviews(); return }
        val id = "${media.imdbId}:${media.season}:${media.episode}"
        if (id == seekrFor) { if (seekrTrack == null && seekrLoad?.isActive != true) startOwnPreviews(); return }
        seekrFor = id; seekrTrack = null; seekrLoad?.cancel()
        val content = if (media.type == "series" && media.season > 0 && media.episode > 0)
            tv.seekr.previews.core.SeekrContent.Episode(showImdbId = media.imdbId, season = media.season, episode = media.episode)
        else tv.seekr.previews.core.SeekrContent.Movie(imdbId = media.imdbId)
        seekrLoad = uiScope.launch {
            val started = android.os.SystemClock.elapsedRealtime()
            val track = runCatching { tv.seekr.previews.android.Seekr.create(key).loadTrack(content, durationMs) }
                .onFailure { android.util.Log.w(SeekrPreferences.TAG, getString(R.string.t_seekr_lookup_failed), it) }.getOrNull()?.takeIf { !it.isEmpty }
            dev.pov.tv.DiagLog.i(SeekrPreferences.TAG, getString(R.string.t_seekr_x_previews_for_x_x, if (track != null) "has" else "has no", id, android.os.SystemClock.elapsedRealtime() - started))
            if (track == null) { startOwnPreviews(); return@launch }
            seekrTrack = track
            refreshStrip()
            val sheets = android.os.SystemClock.elapsedRealtime()
            runCatching { track.prefetchSheets() }
            dev.pov.tv.DiagLog.i(SeekrPreferences.TAG, getString(R.string.t_seekr_sprite_sheets_ready_in_x, android.os.SystemClock.elapsedRealtime() - sheets))
        }
    }

    /** Previews made here from the video itself, for a title Seekr doesn't have: only its index is read until a seek. */
    private fun startOwnPreviews() {
        if (stopped || !ownPreviewsAllowed()) return
        BuiltInSeekPreviews.onReady = { if (!isDestroyed) { refreshStrip(); chaptersPanel?.refresh() } }
        BuiltInSeekPreviews.onPicture = {
            if (!isDestroyed) { chaptersPanel?.refresh(); if (stripShown) filmStrip.invalidate() else ownPreviewAt?.let { if (seekCard.visibility == View.VISIBLE || seekCardTime.visibility == View.VISIBLE) showThumb(it) } }
        }
        BuiltInSeekPreviews.start(this, InAppPlaybackSession.sourceUrl, InAppPlaybackSession.previewHeaders())
    }
    private fun ownPreviewsAllowed() = BuiltInPreviewPreferences(this).enabled && !intent.getBooleanExtra("live", false) && InAppPlaybackSession.quality == 0 &&
        // Not when one connection is all this account has, or the link only works through the viewer's proxy.
        !intent.getBooleanExtra("single_connection", false) && !InAppPlaybackSession.proxied
    /** Where the single preview card (a finger on the seek bar) is showing an own picture. */
    private var ownPreviewAt: Long? = null

    // The row of pictures above the seek bar (Left / Right on a TV): the film stays where it is until OK.
    private lateinit var filmStrip: SeekFilmStrip
    private var stripShown = false
    /** Seekr's pictures for the row, by position; null while one is on its way. */
    private val stripShots = android.util.LruCache<Long, android.graphics.Bitmap>(24)
    private val stripAsked = HashMap<Long, kotlinx.coroutines.Job>()
    private var stripTrack: Any? = null

    /**
     * Whether there are pictures to choose from, or may be in a moment: the row opens at once and they fill in. Only when
     * this video is known to have none does a seek land as the key is let go, as it always did.
     */
    private fun stripPossible(): Boolean = DeviceLayout.tv && picturesPossible()
    private fun picturesPossible(): Boolean {
        if ((player?.duration ?: 0) <= 0 || intent.getBooleanExtra("live", false)) return false
        val address = InAppPlaybackSession.sourceUrl
        if (activeSeekr != null || BuiltInSeekPreviews.ready(address)) return true
        if (ownPreviewsAllowed() && BuiltInSeekPreviews.opening(address)) return true
        // Seekr: not asked yet, or its answer is on the way.
        val media = InAppPlaybackSession.playbackIdentity
        return seekrPrefs.enabled && media != null && media.imdbId.startsWith("tt") &&
            (BuildConfig.SEEKR_KEY.isNotBlank() || InAppPlaybackSession.secureValue(SeekrPreferences.KEY).isNotBlank()) &&
            (seekrFor != "${media.imdbId}:${media.season}:${media.episode}" || seekrLoad?.isActive == true && seekrTrack == null)
    }

    /** The pictures' source has just turned up while the row waits: it is asked for the ones on screen. */
    private fun refreshStrip() { if (stripShown && seekPreview.active) player?.let { showStrip(seekPreview.position, it.duration) } }

    private fun showStrip(position: Long, durationMs: Long) {
        val overlay = view.overlayFrameLayout ?: return
        if (!::filmStrip.isInitialized) {
            filmStrip = SeekFilmStrip(this, accent).apply { visibility = View.GONE; chapter = ::chapterName; settled = ::refreshStrip }
            overlay.addView(filmStrip, FrameLayout.LayoutParams(-1, filmStrip.fullHeight, Gravity.TOP))
        }
        val first = !stripShown
        if (first) {
            stripShown = true
            view.removeCallbacks(hideCard); seekCard.animate().cancel(); seekCard.visibility = View.GONE; seekCardTime.visibility = View.GONE
            filmStrip.animate().cancel(); filmStrip.alpha = 1f; filmStrip.visibility = View.VISIBLE
            titleRow()?.alpha = 0f                                          // the row takes the title's place
        }
        seekLabel.visibility = View.GONE
        val o = IntArray(2); overlay.getLocationInWindow(o)
        val b = IntArray(2); timeline.getLocationInWindow(b)
        filmStrip.y = (b[1] - o[1] - filmStrip.fullHeight + dp(2)).toFloat()
        val track = activeSeekr
        filmStrip.show(position, seekPreview.stepMs, durationMs, first)
        if (track == null) {
            filmStrip.picture = { BuiltInSeekPreviews.picture(InAppPlaybackSession.sourceUrl, it) }
            // Racing along: a few pictures where the viewer is heading, and the closest one there is on screen.
            filmStrip.closest = { if (filmStrip.roaming) BuiltInSeekPreviews.nearest(InAppPlaybackSession.sourceUrl, it, BuiltInSeekPreviews.reach(filmStrip.pace)) else null }
            BuiltInSeekPreviews.want(if (filmStrip.roaming) BuiltInSeekPreviews.ahead(position, filmStrip.pace, durationMs) else filmStrip.spots())
            return
        }
        filmStrip.closest = { null }
        if (stripTrack !== track) { stripTrack = track; stripShots.evictAll(); stripAsked.values.forEach { it.cancel() }; stripAsked.clear() }
        filmStrip.picture = { stripShots.get(it) }
        for (spot in filmStrip.spots()) {
            if (stripShots.get(spot) != null || spot in stripAsked) continue
            stripAsked[spot] = uiScope.launch {
                val shot = runCatching { nearestSeekrFrame(track, spot) }.getOrNull()
                stripAsked.remove(spot)
                if (shot != null && stripTrack === track) { withoutBlackBars(track, shot).let { stripShots.put(spot, it); filmStrip.arrived(it) } }
            }
        }
    }

    private fun hideStrip() {
        if (!stripShown) return
        stripShown = false
        BuiltInSeekPreviews.rest()
        titleRow()?.animate()?.alpha(1f)?.setDuration(CARD_FADE_MS)?.start()
        filmStrip.animate().alpha(0f).setDuration(CARD_FADE_MS).withEndAction { if (!stripShown) filmStrip.visibility = View.GONE }.start()
    }
    private fun titleRow() = view.findViewById<View>(R.id.pov_playback_title)?.parent as? View

    /** The Seekr thumbnail nearest [position] above the seek label, or hide it when null. */
    private val hideCard = Runnable { showThumb(null) }
    private fun showThumb(position: Long?) {
        view.removeCallbacks(hideCard)
        ownPreviewAt = position
        if (position == null) {
            seekrFrame?.cancel(); if (!stripShown) BuiltInSeekPreviews.rest()
            // Both fade out rather than vanishing.
            for (part in listOf<View>(seekCard, seekCardTime)) if (part.visibility == View.VISIBLE)
                part.animate().alpha(0f).setDuration(CARD_FADE_MS).withEndAction {
                    part.visibility = View.GONE; part.alpha = 1f; if (part === seekCard) seekThumb.setImageDrawable(null)
                }.start()
            return
        }
        for (part in listOf<View>(seekCard, seekCardTime)) { part.animate().cancel(); part.alpha = 1f }
        val track = activeSeekr
        val onBar = seekBarShown()
        // The pill carries the time on the seek bar, so the big centre label steps aside. When the bar is hidden (a
        // phone swipe) the label stays and only the picture shows.
        if (onBar) seekLabel.visibility = View.GONE
        // Only the target time: the jump size made the pill wide enough to cover the bar and subtitles.
        seekCardTime.text = DpadSeekPreview.time(position)
        seekCardTime.visibility = if (onBar) View.VISIBLE else View.GONE
        // Seekr first; otherwise the built-in previews made on this device, when there are any.
        if (track == null) BuiltInSeekPreviews.want(listOf(position))          // what the viewer looks at is made next
        val local = if (track == null) BuiltInSeekPreviews.nearest(InAppPlaybackSession.sourceUrl, position) else null
        seekCard.visibility = if (track != null || local != null) View.VISIBLE else View.GONE
        placeSeekCard(position)
        seekrFrame?.cancel()
        if (local != null) {
            // The same black-bar trim as Seekr's pictures: the card shows the picture itself, not the letterbox.
            val local = withoutBlackBars(InAppPlaybackSession.sourceUrl, local)
            val params = seekThumb.layoutParams
            val width = (params.height.toLong() * local.width / local.height.coerceAtLeast(1)).toInt()
            if (params.width != width) { params.width = width; seekThumb.layoutParams = params }
            seekThumb.setImageBitmap(local)
            placeSeekCard(position)
            return
        }
        if (track == null) return
        seekrFrame = uiScope.launch {
            val raw = runCatching { nearestSeekrFrame(track, position) }.getOrNull()
            if (raw != null && seekCard.visibility == View.VISIBLE) {
                val frame = withoutBlackBars(track, raw)
                // The card takes the picture's own shape at a fixed height, so a wide film gets a wide card.
                val params = seekThumb.layoutParams
                val width = (params.height.toLong() * frame.width / frame.height.coerceAtLeast(1)).toInt()
                if (params.width != width) { params.width = width; seekThumb.layoutParams = params }
                seekThumb.setImageBitmap(frame)
                placeSeekCard(position)
            }
        }
    }

    private fun seekBarShown(): Boolean = timeline?.let { it.isShown && it.width > 0 } == true && (player?.duration ?: 0L) > 0

    /**
     * The black bars Seekr keeps in its 16:9 pictures of wider (or narrower) films, learned per title. The thinnest bars
     * seen win, because a dark scene looks like all bar.
     */
    private var barsFor: Any? = null
    private var bars = android.graphics.Rect()

    /** Trims the film's letterbox or pillarbox bars off a Seekr picture, so the card shows only the picture. */
    private fun withoutBlackBars(track: Any, frame: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = frame.width; val h = frame.height
        if (w < 16 || h < 16) return frame
        val pixels = IntArray(w * h).also { frame.getPixels(it, 0, w, 0, 0, w, h) }
        fun dark(p: Int) = maxOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF) < 28
        fun rowDark(y: Int) = (0 until w step 2).all { dark(pixels[y * w + it]) }
        fun colDark(x: Int) = (0 until h step 2).all { dark(pixels[it * w + x]) }
        var top = 0; while (top < h / 2 && rowDark(top)) top++
        var bottom = h - 1; while (bottom > h / 2 && rowDark(bottom)) bottom--
        var left = 0; while (left < w / 2 && colDark(left)) left++
        var right = w - 1; while (right > w / 2 && colDark(right)) right--
        val found = android.graphics.Rect(left, top, right + 1, bottom + 1)
        // An all-dark scene says nothing about the bars.
        val usable = found.height() >= h * 0.35f && found.width() >= w * 0.35f
        if (barsFor !== track) { barsFor = track; bars = if (usable) found else android.graphics.Rect(0, 0, w, h) }
        else if (usable) bars = android.graphics.Rect(minOf(bars.left, found.left), minOf(bars.top, found.top),
            maxOf(bars.right, found.right), maxOf(bars.bottom, found.bottom))
        val crop = android.graphics.Rect(bars)
        if (!crop.intersect(0, 0, w, h) || (crop.width() >= w - 2 && crop.height() >= h - 2)) return frame
        return android.graphics.Bitmap.createBitmap(frame, crop.left, crop.top, crop.width(), crop.height())
    }

    /**
     * Seekr has a picture every ~10 s and looks up the one at or before a position; past the middle of that interval the
     * next picture is closer to what the viewer lands on, so it is shown instead (never more than ~5 s off).
     */
    private suspend fun nearestSeekrFrame(track: tv.seekr.previews.android.SeekrTrack, position: Long): android.graphics.Bitmap? {
        val cue = track.thumbnailFor(position) ?: return null
        val laterIsCloser = cue.cueEndMs > cue.cueStartMs && position - cue.cueStartMs > cue.cueEndMs - position
        return if (laterIsCloser) track.thumbnailFor(cue.cueEndMs)?.bitmap ?: cue.bitmap else cue.bitmap
    }

    /** The pill on the seek bar at [position] and the picture just above it, kept on screen; centred when the bar is hidden. */
    private fun placeSeekCard(position: Long) {
        val overlay = view.overlayFrameLayout ?: return
        val duration = player?.duration ?: 0L
        seekCard.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = seekCard.measuredWidth; val h = seekCard.measuredHeight
        val bar: View? = timeline
        if (bar != null && seekBarShown()) {
            val o = IntArray(2); overlay.getLocationInWindow(o)
            val b = IntArray(2); bar.getLocationInWindow(b)
            val inset = dp(8) // the bar is drawn inside the time bar's scrubber padding
            val fraction = (position.toFloat() / duration).coerceIn(0f, 1f)
            val centreInWindow = b[0] + inset + fraction * (bar.width - 2 * inset)
            val margin = dp(16).toFloat()
            seekCard.x = (centreInWindow - o[0] - w / 2f).coerceIn(margin, (overlay.width - w - margin).coerceAtLeast(margin))
            // The picture's bottom sits a little above the bar, clear of the pill.
            seekCard.y = (b[1] - o[1] - h - dp(6)).toFloat()
            (seekCardTime.parent as? View)?.let { controls ->
                val c = IntArray(2); controls.getLocationInWindow(c)
                seekCardTime.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
                val pw = seekCardTime.measuredWidth; val ph = seekCardTime.measuredHeight
                val lo = (b[0] - c[0]).toFloat(); val hi = (b[0] - c[0] + bar.width - pw).toFloat().coerceAtLeast(lo)
                seekCardTime.x = (centreInWindow - c[0] - pw / 2f).coerceIn(lo, hi)
                seekCardTime.y = b[1] - c[1] + bar.height / 2f - ph / 2f
            }
        } else {
            seekCard.x = (overlay.width - w) / 2f
            seekCard.y = (overlay.height - h) / 2f - dp(90)
        }
    }

    /** A Jump button: lands on the keyframe nearest to [target], as a long seek does ([finishSeek]). */
    private fun jumpTo(target: Long) {
        val exo = player ?: return
        val far = farSnapMs(kotlin.math.abs(target - exo.currentPosition)) * 1000
        (exo as? ExoPlayer)?.setSeekParameters(androidx.media3.exoplayer.SeekParameters(far, far))
        exo.seekTo(target)
        (exo as? ExoPlayer)?.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
    }

    private fun farSnapMs(distance: Long) = minOf(SEEK_FAR_SNAP_MS, distance / 8)

    private fun finishSeek(cancelled: Boolean = false, restorePlayback: Boolean = true) {
        view.removeCallbacks(commitSeek)
        if (!seekPreview.active) return
        val resume = resumeAfterSeek
        resumeAfterSeek = false
        val target = seekPreview.finish(cancelled)
        timeline.previewPosition = null
        seekLabel.visibility = View.GONE
        // A landed seek keeps its preview for a moment, then it fades; a cancelled one goes at once.
        if (seekOnOk) { seekOnOk = false; hideStrip() }
        else if (target == null) showThumb(null) else { view.removeCallbacks(hideCard); view.postDelayed(hideCard, SEEK_LINGER_MS) }
        seekKey = KeyEvent.KEYCODE_UNKNOWN
        if (!restorePlayback && resume) pendingSeekResume = player
        player?.let { exo ->
            if (target != null) {
                timeline.setPosition(target)
                val from = exo.currentPosition
                // Video starts from a keyframe; landing off one makes the TV decode forward to the spot, which is slow even
                // when that video is loaded. So the seek lands on the keyframe closest to the target inside a window that
                // always moves the way the viewer pressed: never back past where they were, at most 6 s beyond the target (4K releases often have keyframes 4-5 s apart)
                // and 5 s short of it. A short tap into loaded video then plays at once.
                val distance = kotlin.math.abs(target - from)
                val short = minOf(SEEK_SHORT_OF_MS, (distance - SEEK_KEEP_MOVING_MS).coerceAtLeast(0)) * 1000
                val beyond = SEEK_SNAP_MS * 1000
                val near = if (target >= from) androidx.media3.exoplayer.SeekParameters(short, beyond)
                    else androidx.media3.exoplayer.SeekParameters(beyond, short)
                // A long jump may land further off: with keyframes ~10 s apart none was inside the window, and the whole
                // stretch from the one before had to load first (23 MB more, 5.6-9.9 s instead of 2-4 s; 2026-12-26).
                val far = farSnapMs(distance) * 1000
                (exo as? ExoPlayer)?.setSeekParameters(if (far > beyond) androidx.media3.exoplayer.SeekParameters(far, far) else near)
                if (target >= from - ReadAheadPreferences.BACK_BUFFER_MS && target <= exo.bufferedPosition)
                    quietSeekUntil = android.os.SystemClock.uptimeMillis() + QUIET_SEEK_MS
                exo.seekTo(target)
                // Skip intro and other exact jumps use what was set last: never the wide window.
                (exo as? ExoPlayer)?.setSeekParameters(near)
            }
            if (restorePlayback && resume) exo.play()
            if (target != null) view.announceForAccessibility(DpadSeekPreview.time(target))
        }
        controls.show()
    }

    /** Foreground return after an interrupted preview: restart only what focus loss/Home stopped. */
    private fun resumePendingSeek() {
        val interrupted = pendingSeekResume ?: return
        if (!shouldResumeInterruptedSeek(interrupted === player, !stopped && hasWindowFocus())) return
        pendingSeekResume = null
        if (isFinishing || isDestroyed || interrupted.playerError != null) return
        interrupted.play()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) finishSeek(cancelled = true, restorePlayback = false) else resumePendingSeek()
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) controls.userInteraction()
        if (activeDialog?.isShowing != true && gestures?.onTouch(event) == true) return true
        return super.dispatchTouchEvent(event)
    }

    // Holding Back leaves the player for Settings; the video keeps its mini-player session.
    private val backHold = BackHoldGesture { BackHoldGesture.settingsRequested = true; if (seekPreview.active) finishSeek(cancelled = true); finish() }
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Controls hidden again since Back brought them up: the next Back shows them, not leaves.
        if (!view.isControllerFullyVisible) controlsShownByBack = false
        // Opened by holding Back in the TV Guide: the rest of that press is not a Back here.
        if (swallowBack && event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP) swallowBack = false; return true }
        if (backHold.intercept(event)) return true
        val horizontal = event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (event.action == KeyEvent.ACTION_UP && horizontal && seekPreview.active) {
            // Releasing the key seeks at once (buffered video plays instantly); the preview stays up a moment so the scene
            // can be seen, and another press fine-tunes from there.
            // With the row of pictures the film waits for OK instead.
            if (!seekOnOk && event.keyCode == seekKey) finishSeek(cancelled = event.isCanceled)
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && seekPreview.active && !horizontal) {
            if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                finishSeek(cancelled = true); revealKey = KeyEvent.KEYCODE_BACK; return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER) {
                finishSeek(); revealKey = event.keyCode; return true // OK lands on the previewed scene now
            }
            if (seekOnOk) {
                if (event.keyCode in LOUDNESS_KEYS) return super.dispatchKeyEvent(event)
                // Play goes to the chosen scene too; anything else leaves the film where it was.
                val play = event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                finishSeek(cancelled = !play); revealKey = event.keyCode; return true
            }
            finishSeek()
        }
        if (event.action == KeyEvent.ACTION_DOWN && horizontal && event.repeatCount == 0) pressStarted = true
        if (event.action == KeyEvent.ACTION_DOWN && horizontal && activeDialog?.isShowing != true &&
            (seekPreview.active || !view.isControllerFullyVisible || currentFocus?.id == androidx.media3.ui.R.id.exo_progress || currentFocus === view)) {
            if (beginOrMoveSeek(event.keyCode)) return true
        }
        if (event.action == KeyEvent.ACTION_UP && event.keyCode == revealKey) {
            revealKey = KeyEvent.KEYCODE_UNKNOWN
            return true
        }
        // OK on the seek bar plays/pauses, like the Play button (OK while previewing a seek is handled above).
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && !seekPreview.active && view.isControllerFullyVisible &&
            activeDialog?.isShowing != true && currentFocus?.id == androidx.media3.ui.R.id.exo_progress &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
            view.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause).performClick()
            revealKey = event.keyCode; return true
        }
        // With the controls hidden, OK presses the Skip / Next episode button while it shows.
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && skipPill.showing && !view.isControllerFullyVisible &&
            activeDialog?.isShowing != true && (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER)) {
            skipAction?.run?.invoke(); revealKey = event.keyCode; return true
        }
        if (event.action == KeyEvent.ACTION_DOWN) { barWhenKnown = false; controls.userInteraction() }
        // Left/Right along the buttons skips the ones a stream can't use (Rewind and Forward on a live or otherwise
        // unseekable stream). The default search stopped at a disabled button, leaving focus stuck on Pause.
        if (event.action == KeyEvent.ACTION_DOWN && horizontal && !seekPreview.active && activeDialog?.isShowing != true) {
            val index = rowIds.indexOf(currentFocus?.id ?: View.NO_ID)
            if (index >= 0) {
                val step = if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                generateSequence(index + step) { it + step }.takeWhile { it in rowIds.indices }
                    .mapNotNull { view.findViewById<View>(rowIds[it]) }
                    .firstOrNull { it.isShown && it.isEnabled && it.isFocusable }?.requestFocus()
                return true
            }
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU || event.keyCode == KeyEvent.KEYCODE_CAPTIONS) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (event.keyCode == KeyEvent.KEYCODE_CAPTIONS) showTracks(C.TRACK_TYPE_TEXT) else showOptionsMenu()
            }
            return true
        }
        // Live channels: Up / Down with the controls hidden (and the remote's channel keys at any time) switch channel.
        val channelKey = event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP || event.keyCode == KeyEvent.KEYCODE_CHANNEL_DOWN
        val upDown = event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        // (A live stream has nothing to seek, so Up / Down change channel with the controls showing too.)
        if (intent.getBooleanExtra("live", false) && LiveZap.enabled && activeDialog?.isShowing != true && (channelKey || upDown)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val step = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_CHANNEL_UP) -1 else 1
                // Switched here in the player: this channel plays on while the next one's link is found.
                val ticket = ++zapTicket
                val asked = LiveZap.next?.find(step, { name -> showZapName(if (step < 0) "▲  $name" else "▼  $name") }) { next ->
                    if (ticket != zapTicket || isFinishing || isDestroyed) return@find
                    if (next == null) Toast.makeText(this, getString(R.string.t_this_link_did_not_return_a), Toast.LENGTH_SHORT).show()
                    else switchChannel(next)
                } ?: false
                if (asked) return true
                LiveZap.pending = step
                // The channel is let go entirely (no mini player left behind) before the next one connects.
                InAppPlaybackSession.stop()
                finish()
                @Suppress("DEPRECATION") overridePendingTransition(0, 0)
            }
            return true
        }
        val dpad = event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER)
        if (event.action == KeyEvent.ACTION_DOWN && dpad) {
            if (!view.isControllerFullyVisible) {
                controls.show()
                focusMainControl()
                revealKey = event.keyCode
                return true
            }
            val focused = currentFocus
            // Up from the seek bar reaches the Skip / Next episode button while it shows; Down comes back.
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && skipPill.showing &&
                (focused?.id == androidx.media3.ui.R.id.exo_progress || (focused != null && focused.id in rowIds))) {
                skipPill.requestFocus(); return true
            }
            if (focused === skipPill) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> { view.findViewById<View>(androidx.media3.ui.R.id.exo_progress).requestFocus(); return true }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
                }
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP && focused != null && focused.id in rowIds) {
                view.findViewById<View>(androidx.media3.ui.R.id.exo_progress).requestFocus()
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && focused?.id == androidx.media3.ui.R.id.exo_progress) {
                view.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause).requestFocus()
                return true
            }
        }
        if (view.dispatchMediaKeyEvent(event)) {
            if (event.action == KeyEvent.ACTION_DOWN) controls.show()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            seekPreview.active -> finishSeek(cancelled = true)
            // Still loading (no controls yet): Back leaves, as the card's hint says.
            stillLoading() -> { InAppPlaybackSession.stop(); finish() }
            else -> when (
                decidePlayerBack(
                    isTv = DeviceLayout.tv,
                    pausedByViewer = pausedByViewer(),
                    sheetOpen = activeDialog?.isShowing == true,
                    controlsVisible = view.isControllerFullyVisible,
                    controlsShownByBack = controlsShownByBack,
                    live = intent.getBooleanExtra("live", false),
                )
            ) {
                // A real sheet (Info, Episodes, tracks, Streams) closes first; the next Back then leaves.
                PlayerBackAction.DISMISS_SHEET -> activeDialog?.dismiss()
                PlayerBackAction.SHOW_CONTROLS -> {
                    controls.show(); controlsShownByBack = true
                    focusMainControl()
                }
                PlayerBackAction.HIDE_CONTROLS -> view.hideController()
                // Leaving for the mini player, or stopping the video (saving its progress, like Stop) when it is off.
                PlayerBackAction.EXIT_PLAYER -> { if (!miniPlayer) InAppPlaybackSession.stop(); finish() }
            }
        }
    }

    /**
     * A black curtain over everything, video included, fades the player in on open and out before it closes.
     * SurfaceView video and Activity window animations do not compose smoothly on older TVs, so the motion
     * happens inside the window instead.
     */
    private var curtain: View? = null
    private var closing = false

    private fun openCurtain() {
        val cover = View(this).apply { setBackgroundColor(Color.BLACK); isFocusable = false; isClickable = false }
        (window.decorView as android.view.ViewGroup).addView(cover, android.view.ViewGroup.LayoutParams(-1, -1))
        curtain = cover
        // The opening card is on screen: no black in between (the cover is still used to close).
        if (fromCard) { cover.alpha = 0f; cover.visibility = View.GONE; return }
        view.scaleX = 0.96f; view.scaleY = 0.96f
        cover.post {
            view.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
            cover.animate().alpha(0f).setDuration(280).withEndAction { cover.visibility = View.GONE }.start()
        }
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        if (!isFinishing && InAppPlaybackSession.error is VideoCompatibilityException) InAppPlaybackSession.stop()
        val cover = curtain
        if (closing || cover == null || isDestroyed || !window.decorView.isAttachedToWindow) { closeNow(); return }
        closing = true
        cover.animate().cancel(); cover.visibility = View.VISIBLE
        cover.animate().alpha(1f).setDuration(180).withEndAction { closeNow() }.start()
    }

    @Suppress("DEPRECATION")
    private fun closeNow() {
        closing = true
        super.finish()
        overridePendingTransition(0, 0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        InAppPlaybackSession.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    /** The video (by link) the display mode was last chosen for, so the TV is asked once per video. */
    private var frameRateFor = ""

    /** Match frame rate "Always": the display mode whose refresh rate fits the playing video (FrameRateMatch). */
    private fun matchFrameRate() {
        val exo = player ?: return
        val fps = ((exo as? ExoPlayer)?.videoFormat?.frameRate ?: (exo as? MpvPlayer)?.frameRate)?.takeIf { it > 0f } ?: return
        val link = InAppPlaybackSession.sourceUrl
        if (link == frameRateFor || FrameRateMatch.mode(this) != FrameRateMatch.ALWAYS) return
        frameRateFor = link
        @Suppress("DEPRECATION")
        val display = (if (android.os.Build.VERSION.SDK_INT >= 30) display else windowManager.defaultDisplay) ?: return
        fun mode(m: android.view.Display.Mode) = FrameRateMatch.Mode(m.modeId, m.physicalWidth, m.physicalHeight, m.refreshRate)
        val best = FrameRateMatch.best(display.supportedModes.map(::mode), mode(display.mode), fps) ?: return
        dev.pov.tv.DiagLog.i("PovFrameRate", "video ${"%.3f".format(fps)} fps: display ${display.mode.refreshRate} Hz -> ${best.refresh} Hz")
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.id }
    }

    /** Hands the display back to the TV's own mode. */
    private fun releaseFrameRate() {
        if (window.attributes.preferredDisplayModeId != 0) window.attributes = window.attributes.apply { preferredDisplayModeId = 0 }
        frameRateFor = ""
    }

    override fun onStop() {
        if (InAppPlaybackSession.notes === sessionNotes) InAppPlaybackSession.notes = null
        releaseFrameRate()
        view.removeCallbacks(seekrLookup)
        view.removeCallbacks(skipTicker)
        view.removeCallbacks(p2pTicker)
        finishSeek(cancelled = true, restorePlayback = false)
        stopped = true
        controls.stop()
        view.removeCallbacks(showPauseInfo); pauseInfoPosted = false; pauseInfo?.dismiss(); pauseInfo = null
        activeDialog?.dismiss(); activeDialog = null
        InAppPlaybackSession.removeListener(sessionListener)
        StreamChoices.removeListener(streamsChanged)
        InAppPlaybackSession.detachPlayerView(view)
        super.onStop()
    }

    override fun onDestroy() {
        splashHandler.removeCallbacks(showSplashLater); splashHandler.removeCallbacks(startTimeout); splashPulse?.cancel()
        controls.release()
        BuiltInSeekPreviews.onPicture = null; BuiltInSeekPreviews.onReady = null
        InAppPlaybackSession.removeListener(sessionListener)
        uiScope.cancel()
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    /** A short note at the top of the player (clear of subtitles), shown for [ms]: Sync to speech progress and results. */
    private var noteView: TextView? = null
    private val hideNote = Runnable { noteView?.visibility = android.view.View.GONE }
    internal fun playerNote(text: String, ms: Long = 3_000L) {
        val root = findViewById<FrameLayout>(android.R.id.content) ?: return
        val note = noteView ?: TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply { setColor(0xE6202226.toInt()); cornerRadius = dp(22).toFloat() }
            elevation = dp(8).toFloat(); isFocusable = false
        }.also { root.addView(it, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(28) }); noteView = it }
        note.text = text
        note.visibility = android.view.View.VISIBLE
        note.bringToFront()
        note.removeCallbacks(hideNote); note.postDelayed(hideNote, ms)
    }
    private val sessionNotes: (String) -> Unit = { text -> if (!isFinishing && !isDestroyed) playerNote(text) }

    companion object {
        private val LOUDNESS_KEYS = setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE, KeyEvent.KEYCODE_MUTE)
        private const val SEEKR_LOOKUP_MS = 3_000L
        private const val CHAPTER_PICTURE_MS = 12_000L
        private const val CHAPTER_CUSHION_MS = 6_000L
        private const val PAUSE_INFO_MS = 700L
        /** How long the seek preview stays after the key or finger is released, before the video jumps there. */
        private const val SPLASH_FADE_MS = 260L
        private const val SEEK_LINGER_MS = 1_000L
        private const val CARD_FADE_MS = 200L
        private val SPEED_CYCLE = listOf(1f, 1.25f, 1.5f, 1.75f, 2f)
        private const val STREAMS_SHOWN = 60
        /** Dead links skipped by themselves in one player before the sheet shows. */
        private const val MAX_AUTO_NEXT = 5
        private const val LINK_WAITS = 20; private const val LINK_WAIT_MS = 500L
        /** A seek may land up to this far past its target, on a keyframe. */
        const val SEEK_SNAP_MS = 6_000L
        /** The furthest a long jump may land from its target, and never more than an eighth of the jump. */
        const val SEEK_FAR_SNAP_MS = 12_000L
        /** ...or up to this far short of it, but never back past where playback was. */
        const val SEEK_SHORT_OF_MS = 5_000L
        const val SEEK_KEEP_MOVING_MS = 500L
        const val QUIET_SEEK_MS = 4_000L
        /** Auto-play next episode: how long the Next Episode button counts down before starting it. */
        const val NEXT_COUNTDOWN_MS = 10_000L
        /** How long the player waits on a finished video before going back to the links. */
        const val END_CLOSE_MS = 3_000L
        private val JUMPS = listOf(R.id.pov_jump_30, R.id.pov_jump_60, R.id.pov_jump_90, R.id.pov_jump_120)

        /**
         * The jump points for a video [lengthMs] long: about 20, 40, 60 and 80 % of the way, rounded to 5 minutes (to
         * 1 minute under 25 minutes), each at least a minute before the end. Empty while the length is unknown.
         */
        internal fun jumpPoints(lengthMs: Long): List<Long> {
            if (lengthMs < 4 * 60_000L) return emptyList()
            val step = if (lengthMs >= 25 * 60_000L) 5 * 60_000L else 60_000L
            return listOf(0.2, 0.4, 0.6, 0.8).map { share -> Math.round(lengthMs * share / step) * step }
                .filter { it >= step && it <= lengthMs - 60_000L }.distinct()
        }

        /**
         * Whether a (re)created player keeps the shared session instead of starting its intent: the mini-player
         * reopening ([reuseSession]), or any recreation while the session is live. A recreation must not compare
         * intents: after an in-player switch the session plays the picked link, which the first intent does not name.
         */
        internal fun shouldReuseSession(hasActive: Boolean, reuseSession: Boolean, recreated: Boolean): Boolean =
            hasActive && (reuseSession || recreated)

        /** "10m", "1h", "1h 25m". */
        internal fun jumpLabel(atMs: Long): String {
            val minutes = (atMs / 60_000L).toInt()
            return when { minutes < 60 -> "${minutes}m"; minutes % 60 == 0 -> "${minutes / 60}h"; else -> "${minutes / 60}h ${minutes % 60}m" }
        }
        val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
        val TRACK_TYPES = listOf(C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)
        /** Set by Next episode: the identity (JSON) of the episode that just ended; Home consumes it once. */
        @Volatile var nextEpisodeAfter: String? = null
        /** Set when a Back hold opens the player: the rest of that press is not a Back there. */
        @Volatile var swallowNextBack = false

        fun openCurrent(context: Context): Boolean {
            val intent = InAppPlaybackSession.currentIntent(context) ?: return false
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            @Suppress("DEPRECATION")
            if (context is Activity) context.overridePendingTransition(0, 0)
            return true
        }
    }
}

