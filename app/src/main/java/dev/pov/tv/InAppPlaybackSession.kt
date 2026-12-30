package dev.pov.tv

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewTreeObserver
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import androidx.media3.ui.PlayerView
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SecureStore
import dev.pov.tv.data.WeTrakrApi
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * One in-app playback session shared by browsing and fullscreen.
 * No background service: playback pauses when all application activities leave the foreground.
 * Views borrow the player; destroying an Activity does not destroy the session.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
object InAppPlaybackSession {
    private var application: Application? = null
    private var player: Player? = null
    /** The loopback server mpv reads the link from (Usenet, Easynews, headers, the proxy route); null with ExoPlayer. */
    private var mpvServer: LocalStreamServer? = null
    /** True while mpv plays this video (Settings → Player engine, or the Auto switch after a format failure). */
    var usingMpv = false; private set
    /** mpv plays the present video. */
    val onMpv: Boolean get() = player is MpvPlayer
    /** The decoders the player picked for this video (for the Info panel: hardware or software), and frames it dropped. */
    @Volatile var videoDecoder = ""; private set
    @Volatile var audioDecoder = ""; private set
    @Volatile var droppedFrames = 0; private set
    private var mediaSession: MediaSession? = null
    private var targetView: WeakReference<PlayerView>? = null
    private lateinit var history: PlaybackStore
    private lateinit var secureStore: SecureStore
    private val trackerApis = java.util.concurrent.ConcurrentHashMap<String, dev.pov.tv.data.Tracker>()
    private val trackerOutboxes = java.util.concurrent.ConcurrentHashMap<String, PlaybackStore>()
    private fun trackerApi(id: String) = trackerApis.computeIfAbsent(id) { dev.pov.tv.data.Trackers.create(secureStore, id) }
    private fun trackerOutbox(id: String) = trackerOutboxes.computeIfAbsent(id) { PlaybackStore(application!!, dev.pov.tv.data.Trackers.outboxKey(id)) }
    var sourceUrl = ""
        private set
    val hasSource get() = sourceUrl.isNotEmpty()
    /** TorBox sends the video converted to this height (the player's Quality); 0 plays the file itself. */
    var quality = 0
        private set
    /** The file's own link and picture width, while a converted copy plays. */
    private var qualityOf = ""
    var qualityWidth = 0
        private set
    /** The link of the file itself: what is remembered, compared and looked up, whatever quality plays. */
    val fileUrl get() = qualityOf.ifEmpty { sourceUrl }
    private var sourceKey = ""
    private var sourceHeaders = emptyMap<String, String>()
    /** Subtitles the link's add-on sent with the stream. */
    private var streamSubtitles = emptyList<dev.pov.tv.data.StreamSubtitle>()
    /** MediaFlowProxy.Origin of the link, encoded; [proxied] is true while it streams through the viewer's MediaFlow Proxy. */
    private var sourceOrigin = ""
    var proxied = false; private set
    private var playbackAccount: String? = null
    private var lastLinkSaved = false
    /** The automatic forced-subtitle check runs once per video. */
    private var subtitlesChecked = false
    private var externalSubtitlesChecked = false
    /** The subtitles Nabrio added to this video (track ids "pov-sub:<index>"), and the one auto sync last handled. */
    private var addedSubtitles: List<dev.pov.tv.data.ExternalSubtitle> = emptyList()
    /**
     * Extra online subtitles found for a video that already has the viewer's language built in. Adding a subtitle
     * reloads the video (Media3 rebuilds the source), which made every start reopen the file once more for choices
     * nobody had asked for; they are added when the viewer opens the subtitle menu instead ([addPendingSubtitles]).
     */
    private var pendingSubtitles: (() -> Unit)? = null
    /** Online and add-on subtitles drawn by Nabrio over ExoPlayer's video, so adding one never reopens it (see OverlaySubtitles). */
    private val overlay = OverlaySubtitles()
    /** The lines last drawn from [overlay]; null makes the next tick draw again. */
    private var overlayShown: List<androidx.media3.common.text.Cue>? = null
    private val overlayTick = object : Runnable {
        override fun run() {
            val exo = player
            if (exo == null || releasing || usingMpv || overlay.active == null) { clearOverlayView(); return }
            val cues = overlay.cuesAt(exo.currentPosition)
            if (cues != overlayShown) {
                overlayShown = cues
                targetView?.get()?.let { target -> target.subtitleView?.setCues(SubtitlePreferences(target.context).positionedCues(cues)) }
            }
            handler.postDelayed(this, OVERLAY_TICK_MS)
        }
    }

    private fun clearOverlayView() {
        handler.removeCallbacks(overlayTick)
        if (!overlayShown.isNullOrEmpty()) targetView?.get()?.subtitleView?.setCues(emptyList())
        overlayShown = null
    }

    private fun tickOverlay() { handler.removeCallbacks(overlayTick); overlayShown = null; handler.post(overlayTick) }
    const val WYZIE_KEY = "subtitles.wyzie_key"
    /** How often Nabrio's own subtitle checks the position for the next line. */
    private const val OVERLAY_TICK_MS = 80L
    const val SUBDL_KEY = "subtitles.subdl_key"
    /** The viewer's own OpenSubtitles.com account (VIP members get far more downloads a day). */
    const val OPENSUBTITLES_USER = "subtitles.opensubtitles_user"
    /** A link to Easynews' own web streaming servers (members.easynews.com and its farms). */
    internal fun isEasynewsWeb(address: String) = runCatching { java.net.URI(address).host.orEmpty().lowercase() }
        .getOrDefault("").let { it == "easynews.com" || it.endsWith(".easynews.com") }
    const val OPENSUBTITLES_PASSWORD = "subtitles.opensubtitles_password"
    var debridService: String? = null
    /** The add-on whose own badge shows for this video (PenguPlay), when it has one. */
    var sourceAddon: String? = null
        private set
    private var identity: PlaybackIdentity? = null
    var title: String = ""
    /** File name/release text and size of the link being played, for the player's badges. */
    var mediaName: String = ""
    var mediaSize: Long? = null
        private set
    var error: PlaybackException? = null
        private set
    val playerOrNull: Player? get() = player
    internal val playbackIdentity: PlaybackIdentity? get() = identity
    internal fun secureValue(key: String): String = if (::secureStore.isInitialized) secureStore.get(key) else ""
    internal val volumeBoost = SessionVolumeBoost(
        dispatchToMain = { task -> handler.post { task() } },
        onStateChanged = { notifyChanged() },
    )
    private var remotePercent = 0.0
    private var releasing = false
    private var lastSyncAction = ""
    private var lastSyncAt = 0L
    /** Titles finished (watched) in the player since Home last looked: Home marks them ✓ and re-reads the tracker. */
    val finished = java.util.concurrent.ConcurrentLinkedQueue<dev.pov.tv.data.PlaybackIdentity>()
    private var tvRecovery = TvPlaybackRecovery(false)
    private var resumeAfterBackground = false
    private var backgroundPause = false
    private val listeners = linkedSetOf<() -> Unit>()
    private val handler = Handler(Looper.getMainLooper())
    private const val MIN_SERVER_SIZE = 50L * 1024 * 1024
    private const val QUIET_RETRY_WINDOW_MS = 15_000L
    private const val QUIET_RETRY_DELAY_MS = 1_500L
    private const val MAX_QUIET_RETRIES = 3
    /** The furthest a resume may start before where the viewer left off. */
    private const val RESUME_SNAP_MS = 12_000L
    private const val SOURCE_RETRY_DELAY_MS = 1_000L
    private const val MAX_SOURCE_RETRIES = 2
    /** A live channel: quiet re-opens in a row (reset once it plays again) before an error shows, each waiting longer. */
    private const val MAX_LIVE_RETRIES = 6
    private const val LIVE_RETRY_DELAY_MS = 1_500L
    /** Above this average bitrate a Usenet video counts as heavy for the quick start (see RebufferGuard). */
    private const val HEAVY_BITS_PER_SECOND = 12_000_000L
    /** Quiet re-opens per video after a "stuck playing" error before it is shown. */
    private const val MAX_STUCK_RETRIES = 3
    private const val CACHED_CONNECT_TIMEOUT_MS = 8_000
    /** Device recoveries (decoders, audio output) per video before the error is shown. */
    private const val MAX_DEVICE_RECOVERIES = 5
    private const val AIO_SOURCE_RETRIES = 6
    private const val AIO_RETRY_DELAY_MS = 2_000L
    private val surfaceAttachment = SurfaceReadyAttachment<Player, PlayerView>(
        currentSession = { player?.takeUnless { releasing } },
        isReady = { view ->
            view.isAttachedToWindow && view.isShown && view.windowVisibility == View.VISIBLE &&
                (view.videoSurfaceView as? SurfaceView)?.holder?.surface?.isValid == true
        },
        observeReadiness = { view, ready -> observeSurfaceReadiness(view, ready) },
        attach = { exo, view ->
            val previous = targetView?.get()
            if (previous === view) {
                if (view.player !== exo) view.player = exo
            } else PlayerView.switchTargetView(exo, previous, view)
            previous?.keepScreenOn = false
            targetView = WeakReference(view)
            SubtitlePreferences(view.context).applyTo(view)
            // A new view: Nabrio's own subtitle is drawn on it from the next tick.
            if (overlay.active != null && !usingMpv) tickOverlay()
            view.keepScreenOn = exo.isPlaying
            // Pending attachment can finish after Activity.onStart. Refresh controller scheduling
            // only after ownership is committed; same-target reentry below does not notify again.
            notifyChanged()
        },
    )
    private val syncWorker = Executors.newSingleThreadExecutor()
    private val checkpoint = object : Runnable {
        override fun run() {
            if (player == null || releasing) return
            saveLocal()
            handler.postDelayed(this, 15_000)
        }
    }
    private val foregroundGate = PlaybackForegroundGate(
        schedule = { handler.postDelayed(it, 350) },
        cancel = { handler.removeCallbacks(it) },
        onBackground = {
            val current = player
            resumeAfterBackground = current != null && current.playWhenReady &&
                current.playbackState != Player.STATE_ENDED && current.playerError == null && error == null
            backgroundPause = true
            current?.pause()
            backgroundPause = false
            inBackground = true
            handler.removeCallbacks(checkpoint)
        },
        onForeground = {
            inBackground = false
            foregroundAt = android.os.SystemClock.elapsedRealtime()
            val exo = player
            if (exo != null && networkRetryPending) {
                // Some phones (e.g. Transsion) freeze background apps and cut their network, so a buffer load
                // fails while away. Back in front, the same link continues from where it stopped.
                networkRetryPending = false
                exo.prepare()
            }
            if (resumeAfterBackground && error == null && player?.playerError == null && player?.playbackState != Player.STATE_ENDED) player?.play()
            resumeAfterBackground = false
            restartCheckpoint()
        }
    )
    private var inBackground = false
    private var foregroundAt = 0L
    private var networkRetryPending = false
    /** The last seek's time and target, for the "seek … playing after" line in the Usenet log. */
    private var seekStartedAt = 0L
    private var seekTargetMs = 0L
    /** A resume still to be moved to its keyframe ([snapResume]), or 0. */
    private var snapResumeAt = 0L
    private var resumeSnapping = false
    /** The Usenet player's load control, told of seeks so resuming there needs less buffered (null: not Usenet). */
    private var loadGuard: RebufferGuard? = null
    private var quietRetries = 0
    /** Quiet retries after a source error in the foreground; reset once the video is playing again. */
    private var sourceRetries = 0
    /** Where the last source failure was: a new one near it is the same trouble (a damaged file), not a fresh one. */
    private var sourceFailedAt = 0L
    /** The damaged parts skipped in [gapsFor]'s video; kept when the same link is opened again. */
    private var gaps = MkvGaps()
    private var gapsFor = ""
    /** The playing link is a live channel (no end, no seeking back far). */
    private var liveStream = false
    private var liveRetries = 0
    /** Quiet re-opens after the player said it was stuck (playing, clock not moving); per video, not reset by READY. */
    private var stuckRetries = 0
    /** The playing link comes from AIOStreams (its add-on tag), which gets longer waits and more quiet retries. */
    private val aioStreams get() = sourceAddon?.startsWith(dev.pov.tv.data.AddonBadges.AIOSTREAMS) == true
    /** Set when parallel Easynews downloads keep failing for the current video; cleared when another video starts. */
    @Volatile private var easynewsSingle = false
    /** A saved Continue Watching link on its first try: fail fast so a dead one falls through to a fresh search. */
    @Volatile private var cachedReplay = false
    private fun isNetworkFailure(failure: PlaybackException) =
        (failure.errorCode in PlaybackException.ERROR_CODE_IO_UNSPECIFIED..PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            failure.errorCode == PlaybackException.ERROR_CODE_TIMEOUT) && !refusedUsenet(failure)

    /**
     * Whether Android reports a working internet connection (a network that passed its connectivity check). When the
     * answer can't be had, it counts as online, so failures are remembered as before.
     */
    private fun deviceOnline(context: Context): Boolean = runCatching {
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return@runCatching true
        val caps = connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities) ?: return@runCatching false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)

    /** A Usenet link already found unplayable this session: no retry of any kind brings it back. */
    private fun refusedUsenet(error: Throwable?): Boolean {
        var cause = error
        while (cause != null) { if (cause is dev.pov.tv.usenet.UsenetRefusedException) return true; cause = cause.cause }
        return false
    }

    fun initialize(context: Context) {
        if (application != null) return
        val app = context.applicationContext as Application
        application = app
        UsenetSessions.online = { deviceOnline(app) }
        dev.pov.tv.data.TorrentFiles.dir = java.io.File(app.filesDir, "torrents")
        dev.pov.tv.data.Torznab.capsFile = java.io.File(app.filesDir, "torznab-caps.json")
        dev.pov.tv.usenet.UsenetStats.file = java.io.File(app.filesDir, "usenet-stats.json")
        dev.pov.tv.data.DebridStats.file = java.io.File(app.filesDir, "debrid-stats.json")
        dev.pov.tv.data.UnseekableHosts.file = java.io.File(app.filesDir, "unseekable-hosts.txt")
        history = PlaybackStore(app)
        secureStore = SecureStore(app)
        dev.pov.tv.data.MediaFlowProxy.install(secureStore)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { foregroundGate.started(activity) }
            override fun onActivityStopped(activity: Activity) { foregroundGate.stopped(activity) }
            override fun onActivityDestroyed(activity: Activity) { foregroundGate.stopped(activity) }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        })
    }

    fun hasActive(): Boolean = player != null
    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }

    /** Returns false for an invalid link without disturbing an existing session. */
    /** The intent the playing link was started with (the first link, or one picked in Streams): mpv reopens it. */
    @Volatile var startIntent: Intent? = null; private set

    internal fun start(context: Context, intent: Intent, saved: Bundle? = null): Boolean {
        val mpvFallback = intent.getBooleanExtra("engine_mpv", false)
        if (DeviceLayout.tv && mpvFallback && saved == null && player != null) {
            tvRecovery.applyToMpv(intent)
        }
        startIntent = intent
        initialize(context)
        val address = intent.getStringExtra("url").orEmpty()
        val uri = try { Uri.parse(address) } catch (_: RuntimeException) { null }
        if (uri == null || uri.scheme !in setOf("https", "http") || uri.host.isNullOrBlank() || uri.userInfo != null) return false
        val wasConverted = quality > 0
        stopInternal(notify = false)
        OpenSteps.mark("previous video")
        sourceUrl = address
        quality = intent.getIntExtra("quality", 0); qualityOf = intent.getStringExtra("quality_of").orEmpty(); qualityWidth = intent.getIntExtra("quality_width", 0)
        if (wasConverted && quality == 0) removeConverted()
        keptTorrent = if (quality > 0) dev.pov.tv.data.TorBoxApi(SecureStore(context.applicationContext)).converted() else ""
        // The player gets the IPTV account's connection to itself: file reads stop and wait until playback ends.
        dev.pov.tv.data.IptvReads.playing = true
        easynewsSingle = false
        failedDecoders.clear(); deviceRecoveries = 0
        skipSegments = emptyList(); skipLookupFor = ""
        sourceKey = intent.getStringExtra("key").orEmpty()
        cachedReplay = saved == null && intent.getBooleanExtra("cached_playback", false)
        sourceHeaders = runCatching { JSONObject(intent.getStringExtra("headers") ?: "{}").let { json ->
            json.keys().asSequence().associateWith { json.getString(it) } } }.getOrDefault(emptyMap())
        playbackAccount = saved?.getString("playback_account") ?: intent.getStringExtra("playback_account")
        lastLinkSaved = false
        debridService = PlaybackDebrid.normalize(saved?.getString("debrid_service") ?: intent.getStringExtra("debrid_service"))
        // Debrid stats: timed from when play was pressed (the app's link list or the Streams panel), else from now.
        if (saved == null) dev.pov.tv.data.DebridStats.beginPlay(debridService, intent.getLongExtra("pressed_at", 0L))
        // Preview builds: Play to first picture, by where the video comes from (PovPerf).
        if (saved == null) PerfLog.playStarted(intent.getLongExtra("pressed_at", 0L), when {
            dev.pov.tv.data.UsenetLinks.isNzb(sourceUrl) -> "Usenet"
            dev.pov.tv.data.P2pEngine.ADDRESS.matches(sourceUrl) -> "P2P"
            else -> debridService?.let(dev.pov.tv.data.DebridServices::name) ?: intent.getStringExtra("source_provider")?.takeIf { it.isNotBlank() }?.take(30) ?: "direct link"
        })
        // The loading card's first line: Usenet links report their own steps; the rest name where the video comes from.
        if (saved == null) { if (dev.pov.tv.data.UsenetLinks.isNzb(sourceUrl)) UsenetStartTimes.begin() else UsenetStartTimes.cancel() }
        PlaybackStatus.reset(PlaybackStatus.connecting(sourceUrl, debridService, intent.getStringExtra("source_provider")))
        sourceAddon = saved?.getString("source_addon") ?: intent.getStringExtra("source_addon")
        sourceOrigin = saved?.getString("source_origin") ?: intent.getStringExtra("source_origin").orEmpty()
        streamSubtitles = dev.pov.tv.data.StreamSubtitle.fromJson(intent.getStringExtra("stream_subtitles"))
        title = intent.getStringExtra("title").orEmpty()
        liveStream = intent.getBooleanExtra("live", false); liveRetries = 0; sourceRetries = 0; sourceFailedAt = 0L
        if (saved == null) { SubtitleSync.reset(); speech.timeline.reset(); speechJob = null; speechWaiters.clear() }
        subtitlesChecked = saved != null
        latinAudioChecked = saved != null
        externalSubtitlesChecked = false
        pendingSubtitles = null
        if (saved == null) { addedSubtitles = emptyList(); overlay.reset(); clearOverlayView() }
        mediaName = intent.getStringExtra("media_name").orEmpty().take(4000)
        mediaSize = intent.getLongExtra("media_size", 0L).takeIf { it > 0 }
        identity = try { intent.getStringExtra("identity")?.let { PlaybackIdentity.fromJson(JSONObject(it)) } } catch (_: Exception) { null }
        // A Usenet name-search link has no catalog title: no history, Continue Watching or trackers.
        if (saved == null && !dev.pov.tv.data.UsenetSearch.isNameSearch(identity)) { history.show(sourceKey, identity)
            // A deliberate new play lifts a Continue Watching removal on every tracker that gets this play, not only the main one.
            // On the trackers' own queue, ahead of this play's first update: encrypting and saving it for each tracker
            // held the screen, and the opening card with it, for up to 0.6 s on a TV.
            identity?.let { media -> syncWorker.execute { runCatching {
                dev.pov.tv.data.Trackers.historyTargets(secureStore).forEach { id -> runCatching { trackerApi(id).allowPlayback(media) } } } } }
        }
        OpenSteps.mark("history and trackers")
        val position = (saved?.getLong("position") ?: intent.getLongExtra("resume", 0L)).coerceAtLeast(0)
        remotePercent = saved?.getDouble("remotePercent") ?: if (position == 0L) intent.getDoubleExtra("resume_percent", 0.0) else 0.0
        if (!remotePercent.isFinite() || remotePercent !in 0.0..100.0) remotePercent = 0.0
        val shouldPlay = saved?.getBoolean("playWhenReady", true) ?: intent.getBooleanExtra("playWhenReady", true)
        tvRecovery = TvPlaybackRecovery(shouldPlay)
        val parameters = try { saved?.getBundle("tracks")?.let(TrackSelectionParameters::fromBundle) } catch (_: RuntimeException) { null }
        releasing = false
        error = null
        decodeForSpeed = false; encodedOutput = false; passthroughParked = false; decodeForSync = false; passthroughParkedForSync = false
        lastSyncAction = ""
        lastSyncAt = 0L
        // Creating the processor and applying the default boost change the boost state, but this start replaces the
        // previous video (see stopInternal(notify = false) above) and the new player is not assigned yet: listeners
        // such as the player screen finish themselves when no session is active. Stay quiet here; the refresh at the
        // end of start() covers them.
        // Settings → Audio → Audio passthrough: formats the viewer chose to decode in the app (static on some sound bars).
        val passthroughMode = AudioPassthrough.mode(application!!)
        val gainProcessor = volumeBoost.withoutNotifications {
            volumeBoost.createAudioProcessor().also {
                // Volume boost by default (Settings → Audio & Subtitles); the player's Volume boost still changes it per video.
                VolumeBoostPreferences(application!!).defaultDb.takeIf { it > 0 }?.let { db -> volumeBoost.setGain(db) }
            }
        }
        val renderers = object : DefaultRenderersFactory(application!!) {
            init {
                setMediaCodecSelector(skipFailedDecoders)
                setEnableDecoderFallback(true)
                // Software audio decoders (FFmpeg) are tried only after the device's own
                // decoders and passthrough, so links that already play are unaffected.
                setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
            }
            override fun buildVideoRenderers(context: Context, extensionRendererMode: Int,
                mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector, enableDecoderFallback: Boolean,
                eventHandler: Handler, eventListener: androidx.media3.exoplayer.video.VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long, out: ArrayList<androidx.media3.exoplayer.Renderer>) {
                val builder = androidx.media3.exoplayer.video.MediaCodecVideoRenderer.Builder(context)
                    .setCodecAdapterFactory(codecAdapterFactory).setMediaCodecSelector(mediaCodecSelector)
                    .setEnableDecoderFallback(enableDecoderFallback).setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
                    .setEventHandler(eventHandler).setEventListener(eventListener).setMaxDroppedFramesToNotify(50)
                out.add(DolbyVisionVideoRenderer(builder, context, VideoCompatibilityPreferences(context).mode))
            }
            override fun buildTextRenderers(context: Context, output: androidx.media3.exoplayer.text.TextOutput, outputLooper: Looper,
                extensionRendererMode: Int, out: ArrayList<androidx.media3.exoplayer.Renderer>) {
                val built = ArrayList<androidx.media3.exoplayer.Renderer>()
                super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, built)
                built.mapTo(out, ::SubtitleSyncRenderer)
            }
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean): AudioSink {
                val sink = DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(gainProcessor))
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(false)
                    .setAudioOffloadSupportProvider { _, _ -> AudioOffloadSupport.DEFAULT_UNSUPPORTED }
                    .build()
                return object : ForwardingAudioSink(sink) {
                    private var encodedRoute = false
                    // While a speed other than 1x is chosen, for a format whose passthrough this device advertised
                    // but then refused to open, or for a format the viewer chose to decode in Settings, refuse
                    // passthrough so the renderer decodes to PCM.
                    private fun decode(format: Format) = format.sampleMimeType != MimeTypes.AUDIO_RAW &&
                        (decodeForSpeed || decodeForSync || format.sampleMimeType in refusedPassthrough ||
                            AudioPassthrough.decodes(passthroughMode, format.sampleMimeType))
                    override fun supportsFormat(format: Format) = !decode(format) && super.supportsFormat(format)
                    override fun getFormatSupport(format: Format) =
                        if (decode(format)) AudioSink.SINK_FORMAT_UNSUPPORTED else super.getFormatSupport(format)
                    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
                        super.configure(audioSinkConfig)
                        // Keep device-supported encoded passthrough playable; it bypasses PCM DSP.
                        encodedRoute = audioSinkConfig.format.sampleMimeType != MimeTypes.AUDIO_RAW
                        encodedOutput = encodedRoute
                        if (encodedRoute) gainProcessor.onEncodedPassthrough()
                        // Speech sync hears decoded sound only (passthrough goes out still encoded).
                        audioSinkConfig.format.let { speech.configure(if (encodedRoute) 0 else it.pcmEncoding, it.channelCount, it.sampleRate) }
                        dev.pov.tv.DiagLog.i("PovSpeech", "sink configure: mime=${audioSinkConfig.format.sampleMimeType} codecs=${audioSinkConfig.format.codecs} encodedRoute=$encodedRoute decodeForSync=$decodeForSync -> ${speech.describe()}")
                    }
                    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
                        speech.setOutputStreamOffsetUs(outputStreamOffsetUs); super.setOutputStreamOffsetUs(outputStreamOffsetUs)
                    }
                    override fun flush() { speech.flush(); super.flush() }
                    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
                        if (!encodedRoute) speech.feed(buffer, presentationTimeUs)
                        val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
                        // A pending format switch may drain old PCM during this call. The selected
                        // encoded route still must finish with an honest bypass status.
                        if (encodedRoute) gainProcessor.onEncodedPassthrough()
                        return handled
                    }
                }
            }
        }
        // Direct links often redirect http <-> https (e.g. 307 to a CDN); ExoPlayer refuses
        // cross-protocol redirects by default, while Stremio and VLC follow them.
        val playing = sourceUrl
        // Chosen debrid services and add-ons stream through the viewer's MediaFlow Proxy; the saved link stays the original.
        // A converted video is a playlist made for this device: it isn't sent through the proxy, which carries files.
        val routed = if (quality > 0) dev.pov.tv.data.MediaFlowProxy.Route(playing, emptyMap(), false) else dev.pov.tv.data.MediaFlowProxy(secureStore).route(playing, sourceHeaders, debridService,
            dev.pov.tv.data.MediaFlowProxy.Origin.decode(if (RarSlice.marked(playing)) "" else sourceOrigin))
        proxied = routed.proxied
        // Debrid and Usenet-backed links can take well over the default 8 s to send their first bytes.
        // AIOStreams (Usenet especially) fetches a seek's new spot from the news server first: it gets twice as long.
        // Publish the response size to this player's loading thread before the UI handler runs.
        val fileBytes = java.util.concurrent.atomic.AtomicReference<Long?>(mediaSize)
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(if (cachedReplay) CACHED_CONNECT_TIMEOUT_MS else 15_000).setReadTimeoutMs(if (aioStreams) 60_000 else 30_000)
            .setTransferListener(sizeFromServer(playing, routed.url, fileBytes))
            .setDefaultRequestProperties(routed.headers)
        // Debrid and direct videos over several connections: one connection to a far CDN is often capped below the
        // film's bitrate (Kodi, asking in parallel through Nabrio, played the same Offcloud remux smoothly).
        val fast = ParallelHttpDataSource.Factory(http, routed.headers, connections = PlaybackConnections.count(application!!),
            listener = sizeFromServer(playing, routed.url, fileBytes),
            // A server that sends the whole file for a range request can't seek: its links are hidden from then on.
            // Only the link's own host is noted; a proxy in between would otherwise hide every link it carries.
            noRanges = { if (!routed.proxied) dev.pov.tv.data.UnseekableHosts.learn(playing) })
        var below: androidx.media3.datasource.DataSource.Factory? = null
        val playerSources = DefaultDataSource.Factory(application!!,
                // What the player read while opening is kept, so a re-open (an online subtitle added) reads it from memory.
                StartBytes.Factory(
                // A bloated MKV seek index (a point for nearly every frame) is thinned to about one a second.
                MkvCueThinning.Factory(
                // MKVs that list their seek index only through a second seek head get it pointed at, or can't seek.
                MkvChainedIndex.Factory(
                // Easynews links get the saved login inside the player; it is never in the link or the intent.
                // A video inside a single stored RAR is read as if it were the file itself.
                RarSlice.Factory(EasynewsRoutingDataSource.Factory(TailAhead.Factory(if (quality > 0) http else fast), { if (easynewsSingle) 1 else dev.pov.tv.data.Easynews.connections(secureStore) },
                    usenet = { address -> UsenetPlayback.session(address, secureStore, application?.cacheDir) { note -> UsenetLog.i("failure: $note") } }) { dev.pov.tv.data.Easynews.credentials(secureStore)?.let { (user, password) ->
                    runCatching { dev.pov.tv.data.Easynews.auth(user, password) }.getOrNull() } }))).also { below = it }))
        // Every byte the player gets is counted for Show download speed (Settings → Playback).
        PlaybackSpeed.reset()
        // Debrid and direct files keep their opening bytes; Usenet has its own memory budget, and live channels never
        // re-read the same bytes, so nothing is kept for either.
        StartBytes.reset(if (liveStream || quality > 0 || dev.pov.tv.data.UsenetLinks.isNzb(playing)) "" else routed.url,
            // A second connection beside the film's own: debrid services take it, some other servers allow only one.
            parking = !routed.proxied && !easynewsSingle && debridService in dev.pov.tv.data.DebridServices.IDS && PlaybackConnections.count(application!!) > 1)
        // A debrid file's end (its seek index) is fetched while its start opens; other servers may allow one connection only.
        TailAhead.begin(RarSlice.last(routed.url).takeIf { !liveStream && quality == 0 && !routed.proxied && debridService in dev.pov.tv.data.DebridServices.IDS &&
            !dev.pov.tv.data.UsenetLinks.isNzb(playing) && PlaybackConnections.count(application!!) > 1 }, routed.headers)
        // Skip intro without loading: only for plain files, and not where one connection is all there is.
        SkipAhead.reset(if (liveStream || quality > 0 || easynewsSingle || PlaybackConnections.count(application!!) < 2) "" else routed.url, below)
        if (gapsFor != playing) { gapsFor = playing; gaps = MkvGaps() }
        val mediaSources = DefaultMediaSourceFactory(PlaybackSpeed.counting(playerSources),
            // A hole in an MKV is passed instead of ending the video.
            IndexWatchingExtractors(GapSkippingExtractors(androidx.media3.extractor.DefaultExtractorsFactory(), gaps)))
            // A Usenet link already found unplayable fails straight away instead of being asked three more times.
            .setLoadErrorHandlingPolicy(object : androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy() {
                override fun getRetryDelayMsFor(info: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo): Long =
                    if (refusedUsenet(info.exception)) C.TIME_UNSET else super.getRetryDelayMsFor(info)
            })
        // Settings → Playback → Player engine mpv, or the Auto switch after this player couldn't play the file: mpv
        // behind the same player interface, reading the link through a loopback server built from the same sources.
        usingMpv = quality == 0 && (mpvFallback || PlayerEngine.get(application!!) == PlayerEngine.MPV)
        mpvServer?.close(); mpvServer = null
        if (usingMpv) {
            val name = mediaName.substringBefore(" · ").lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { title }
            mpvServer = try { LocalStreamServer(PlaybackSpeed.counting(playerSources), Uri.parse(routed.url), name) { dev.pov.tv.DiagLog.i("PovMpv", it) } }
                catch (failure: Exception) { android.util.Log.w("PovMpv", "local server failed", failure); usingMpv = false; null }
        }
        // Eligible before the build (back buffer is fixed at construction): TV, positively http/https, not live,
        // not adaptive, not Usenet. LONG/MAXIMUM gates the guard below; STANDARD keeps 10 s inside loadControl.
        val usenetPlaying = dev.pov.tv.data.UsenetLinks.isNzb(playing)
        val readAhead = ReadAheadPreferences(application!!)
        val tvProgressiveFile = DeviceLayout.tv && !liveStream && !usenetPlaying && quality == 0 &&
            ReadAheadPreferences.isHttpUrl(playing) && !ReadAheadPreferences.isAdaptiveStreamingUrl(playing)
        val remuxGuard = tvProgressiveFile && readAhead.mode != ReadAhead.STANDARD
        loadGuard = null
        OpenSteps.mark("sources")
        val exo: Player = if (usingMpv) MpvPlayer(application!!, extendedReadAhead = remuxGuard) { UsenetPlayback.refusal(playing) } else ExoPlayer.Builder(application!!, renderers)
            .setMediaSourceFactory(mediaSources)
            // A bigger cushion after each stall (Kodi-like) for links that only just keep up with the film's bitrate.
            .setLoadControl(RebufferGuard(readAhead.loadControl(usenet = usenetPlaying, tvProgressiveFile = tvProgressiveFile),
                quickStartMs = RebufferGuard.USENET_QUICK_START_MS.takeIf { usenetPlaying },
                quickStartIf = ::heavyVideo,
                fileSizeBytes = if (remuxGuard) fileBytes::get else null,
                highBitrateStartMs = if (remuxGuard) RebufferGuard.HIGH_BITRATE_START_MS else 0L)
                .also { guard -> loadGuard = guard.takeIf { usenetPlaying || remuxGuard } })
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(SkipStepPreferences(application!!).milliseconds).setSeekForwardIncrementMs(SkipStepPreferences(application!!).milliseconds).build()
        player = exo
        videoDecoder = ""; audioDecoder = ""; droppedFrames = 0
        (exo as? ExoPlayer)?.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onVideoDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String,
                                                   initializedTimestampMs: Long, initializationDurationMs: Long) { videoDecoder = decoderName }
            override fun onAudioTrackInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig) = realignChosenAudio(exo)
            override fun onAudioDecoderInitialized(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, decoderName: String,
                                                   initializedTimestampMs: Long, initializationDurationMs: Long) { audioDecoder = decoderName }
            override fun onDroppedVideoFrames(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                this@InAppPlaybackSession.droppedFrames += droppedFrames
            }
        })
        // Match frame rate: Off keeps the TV as it is; otherwise Android may switch where it's seamless. "Always" is
        // done by the player screen itself (FrameRateMatch), which asks the TV for a fitting display mode.
        (exo as? ExoPlayer)?.videoChangeFrameRateStrategy = if (FrameRateMatch.mode(application!!) == FrameRateMatch.SEAMLESS)
            C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS else C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
        exo.trackSelectionParameters = SubtitlePreferences(application!!).trackParameters(exo.trackSelectionParameters)
        exo.trackSelectionParameters = AudioPreferences(application!!).trackParameters(exo.trackSelectionParameters)
        parameters?.let { exo.trackSelectionParameters = it }
        val openApp = PendingIntent.getActivity(application, 0, Intent(application, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        mediaSession = MediaSession.Builder(application!!, exo).setSessionActivity(openApp).build()
        OpenSteps.mark("player")
        exo.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                // PlayerView has received onCues before this batched callback. Apply custom
                // text positions last so embedded cue regions cannot restore the old location.
                // Nabrio's own subtitle is on: ExoPlayer's (empty) cues must not wipe it.
                if (isCurrent(exo) && events.contains(Player.EVENT_CUES) && overlay.active != null && !usingMpv) {
                    targetView?.get()?.let { target -> target.subtitleView?.setCues(SubtitlePreferences(target.context).positionedCues(overlayShown.orEmpty())) }
                } else if (isCurrent(exo) && events.contains(Player.EVENT_CUES)) {
                    targetView?.get()?.let { target -> target.subtitleView?.setCues(
                        SubtitlePreferences(target.context).positionedCues(player.currentCues.cues)) }
                }
            }
            override fun onTracksChanged(tracks: Tracks) {
                if (!isCurrent(exo) || enforceVideoCompatibility(exo, tracks)) return
                // The Spanish audio choice comes first: a changed audio track reports its tracks again, and the subtitle
                // choice (Forced only follows the audio's language and variant) waits for that.
                if (!preferLatinSpanishAudio(exo, tracks)) preferFullSubtitles(exo, tracks)
                autoSyncSubtitles(exo, tracks)
                findMissingSubtitles(exo, tracks)
                notifyChanged()
            }
            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) {
                // A subtitle of the file's own turned on: Nabrio's drawn one goes off (only one shows at a time).
                if (isCurrent(exo) && overlay.active != null && C.TRACK_TYPE_TEXT !in parameters.disabledTrackTypes) { overlay.choose(-1); clearOverlayView() }
                if (isCurrent(exo)) notifyChanged()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isCurrent(exo)) return
                dev.pov.tv.data.DebridStats.playing(isPlaying)
                if (isPlaying && enforceVideoCompatibility(exo)) return
                targetView?.get()?.keepScreenOn = isPlaying
                // Buffering is not a user pause. Only genuine playback starts are recorded here.
                if (isPlaying && exo.duration > 0) { saveLocal(); sync("start") }
                notifyChanged()
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!isCurrent(exo)) return
                tvRecovery.changed(playWhenReady, backgroundPause || inBackground, error != null)
                if (playWhenReady && enforceVideoCompatibility(exo)) return
                // Another app taking audio focus while POV is away is not a user pause: coming back still resumes.
                if (!backgroundPause && !playWhenReady && reason != Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) resumeAfterBackground = false
                if (!playWhenReady && exo.playbackState != Player.STATE_ENDED && exo.duration > 0) {
                    saveLocal(); sync("pause")
                }
                notifyChanged()
            }
            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                if (isCurrent(exo) && playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE && exo.duration > 0) {
                    saveLocal(); sync("pause")
                }
            }
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                if (isCurrent(exo)) snapResume(exo, timeline)
            }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (!isCurrent(exo) || reason != Player.DISCONTINUITY_REASON_SEEK) return
                if (!resumeSnapping) { seekStartedAt = android.os.SystemClock.elapsedRealtime(); seekTargetMs = newPosition.positionMs }
                // Only a seek once the video has played: the jump to the resume point at a start keeps the start's buffer.
                if (lastLinkSaved) { loadGuard?.seeked(alreadyReady = exo.playbackState == Player.STATE_READY); dev.pov.tv.usenet.UsenetStream.seekPending = true }
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (!isCurrent(exo)) return
                if (state != Player.STATE_ENDED && enforceVideoCompatibility(exo)) return
                // The film ran dry by itself (a seek or a skip loads too, but that is expected).
                val clock = android.os.SystemClock.elapsedRealtime()
                if (state == Player.STATE_BUFFERING && lastLinkSaved && clock - seekStartedAt > 1_000) dryAt = clock
                else if (dryAt > 0) { val since = dryAt; dryAt = 0L; DiagLog.i("PovSkip") { "the film itself stopped to load for ${clock - since} ms, at ${exo.currentPosition} ms" } }
                if (state == Player.STATE_READY) { dev.pov.tv.data.DebridStats.picture(); PerfLog.firstPicture() }
                if (state == Player.STATE_READY) { cachedReplay = false; quietRetries = 0; liveRetries = 0; lookUpSkips(exo); loadGuard?.ready() }
                // How long a Usenet seek took to play again (its first bytes are logged by the data source), to compare
                // seeks between builds and apps. A seek inside what is already buffered never leaves READY: not logged.
                if (state == Player.STATE_READY && seekStartedAt > 0) {
                    val took = android.os.SystemClock.elapsedRealtime() - seekStartedAt
                    seekStartedAt = 0L
                    if (took < 120_000 && dev.pov.tv.data.UsenetLinks.isNzb(sourceUrl))
                        UsenetLog.i("seek to ${seekTargetMs / 60_000}:${"%02d".format(java.util.Locale.ROOT, seekTargetMs / 1000 % 60)}: playing after ${"%.1f".format(java.util.Locale.ROOT, took / 1000.0)} s, landed ${"%+.1f".format(java.util.Locale.ROOT, (exo.currentPosition - seekTargetMs) / 1000.0)} s off, ${"%.1f".format(java.util.Locale.ROOT, (exo.bufferedPosition - exo.currentPosition) / 1000.0)} s loaded")
                }
                if (state == Player.STATE_READY && !lastLinkSaved) {
                    lastLinkSaved = true
                    val media = identity; val account = playbackAccount
                    // Header-bound links keep their headers; if those have expired, resuming falls back to a fresh search.
                    if (media != null && account != null) runCatching {
                        dev.pov.tv.data.LastPlayedLinks(SecureStore(application!!)).save(media, fileUrl, sourceKey, debridService, account, mediaName, mediaSize, sourceHeaders, sourceAddon, sourceOrigin, quality = keptQuality)
                    }
                    // The release now playing becomes the title's Last played, however it was opened.
                    if (media != null && media.imdbId.startsWith("tt") && mediaName.isNotBlank()) runCatching { LastPickStore(application!!).played(media, mediaName) }
                }
                if (state == Player.STATE_READY && remotePercent > 0 && exo.duration > 0) {
                    val percent = remotePercent
                    remotePercent = 0.0
                    exo.seekTo((exo.duration * percent / 100).toLong())
                }
                if (state == Player.STATE_ENDED) {
                    saveLocal(); sync("stop")
                    volumeBoost.resetGain()
                    targetView?.get()?.keepScreenOn = false
                    handler.removeCallbacks(checkpoint)
                }
                notifyChanged()
            }
            override fun onPlayerError(failure: PlaybackException) {
                if (!isCurrent(exo)) return
                if (recoverOnDevice(exo, failure)) return
                // The TV (or its sound bar) advertised passthrough for this audio, such as DTS-HD, then refused to open
                // it. Decode that format in the app instead, for the rest of this app session, and carry on at the
                // same spot: the device's own decoder or the built-in FFmpeg decoder takes over.
                val audioFormat = (failure as? androidx.media3.exoplayer.ExoPlaybackException)?.rendererFormat?.sampleMimeType
                if (failure.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED && error == null &&
                    audioFormat != null && audioFormat != MimeTypes.AUDIO_RAW && refusedPassthrough.add(audioFormat)) {
                    android.util.Log.w("PovPlayer", "Passthrough of $audioFormat could not be opened; decoding it in the app instead")
                    val parameters = exo.trackSelectionParameters
                    exo.trackSelectionParameters = parameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
                    exo.prepare()
                    handler.post { if (isCurrent(exo)) { exo.trackSelectionParameters = parameters; resumeAfterRendererRecovery(exo) } }
                    return
                }
                // "Player stuck playing with no progress": the player had started, then the next data came late (one
                // slow Usenet article) and with the sound passed through to the TV its clock just stopped, still
                // "playing", until the player gave up after 10 s. The stream itself is fine: open it again at the
                // same spot, quietly, instead of showing an error.
                if (error == null && stuckRetries < MAX_STUCK_RETRIES && failure.cause?.javaClass?.simpleName == "StuckPlayerException") {
                    stuckRetries++
                    android.util.Log.w("PovPlayer", "Player stuck with no progress; re-opening at the same spot ($stuckRetries of $MAX_STUCK_RETRIES)")
                    if (dev.pov.tv.data.UsenetLinks.isNzb(sourceUrl)) dev.pov.tv.UsenetLog.i("player was stuck with no progress; re-opening at the same spot")
                    retrySource(exo)
                    notifyChanged()
                    return
                }
                val justBack = android.os.SystemClock.elapsedRealtime() - foregroundAt < QUIET_RETRY_WINDOW_MS
                if (isNetworkFailure(failure) && error == null && quietRetries < MAX_QUIET_RETRIES && (inBackground || justBack)) {
                    // The network was cut while the app was away (or is still coming back): retry the same link quietly.
                    quietRetries++
                    saveLocal()
                    if (inBackground) networkRetryPending = true
                    else handler.postDelayed({
                        if (isCurrent(exo) && exo.playerError != null && error == null) retrySource(exo)
                    }, QUIET_RETRY_DELAY_MS)
                    notifyChanged()
                    return
                }
                // A live channel that drops mid-play (the IPTV server closed the connection, a segment came back 403/404/5xx
                // while its token rotated, or the player fell behind the live window): open the channel again at the live
                // point, quietly and a few times in a row, waiting a little longer each time. The link itself is asked
                // for again, so a provider's fresh redirect token is used.
                val failureKind = (failure as? androidx.media3.exoplayer.ExoPlaybackException)?.type
                if (liveStream && error == null && liveRetries < MAX_LIVE_RETRIES && !refusedUsenet(failure) &&
                    (failureKind == androidx.media3.exoplayer.ExoPlaybackException.TYPE_SOURCE || isNetworkFailure(failure) ||
                        failure.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW)) {
                    liveRetries++
                    android.util.Log.w("PovPlayer", "Live stream dropped (${failure.errorCodeName}); re-opening at the live point ($liveRetries of $MAX_LIVE_RETRIES)")
                    handler.postDelayed({
                        if (isCurrent(exo) && exo.playerError != null && error == null) retrySource(exo, atLiveEdge = true)
                    }, LIVE_RETRY_DELAY_MS * liveRetries)
                    notifyChanged()
                    return
                }
                // A stream that stops for a source reason (a dropped connection, a read glitch such as the MKV reader's
                // intermittent "Source error") usually plays on a second try, as a manual Retry showed: retry the same
                // link at the same spot quietly before showing an error. A refused link (403/404) won't recover.
                // AIOStreams links get more tries, also for an "unexpected" failure: after a seek its reply can come
                // back short while it is still fetching from Usenet, which a second request usually gets past.
                val failureType = (failure as? androidx.media3.exoplayer.ExoPlaybackException)?.type
                val sourceFailure = failureType == androidx.media3.exoplayer.ExoPlaybackException.TYPE_SOURCE ||
                    (aioStreams && failureType == androidx.media3.exoplayer.ExoPlaybackException.TYPE_UNEXPECTED)
                val maxRetries = if (aioStreams) AIO_SOURCE_RETRIES else MAX_SOURCE_RETRIES
                // The tries start over only once playback got past the trouble. Merely being ready again isn't enough: a
                // file with missing parts played a second and failed at the same place, over and over (2026-12-26).
                if (kotlin.math.abs(exo.currentPosition - sourceFailedAt) > 15_000) sourceRetries = 0
                sourceFailedAt = exo.currentPosition
                if (sourceFailure && !cachedReplay && error == null && sourceRetries < maxRetries && !refusedUsenet(failure) &&
                    failure.errorCode !in setOf(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                        PlaybackException.ERROR_CODE_IO_NO_PERMISSION)) {
                    sourceRetries++
                    // A second failure on an Easynews video: fall back to one connection for this video only.
                    if (sourceRetries >= 2 && dev.pov.tv.data.Easynews.isHost(sourceUrl) && !easynewsSingle) {
                        easynewsSingle = true
                        android.util.Log.w("PovPlayer", "Easynews keeps failing over parallel connections; retrying this video over one")
                    }
                    android.util.Log.w("PovPlayer", "Source error ${failure.errorCodeName}; quiet retry $sourceRetries of $maxRetries", failure)
                    handler.postDelayed({
                        if (isCurrent(exo) && exo.playerError != null && error == null) retrySource(exo)
                    }, if (aioStreams) AIO_RETRY_DELAY_MS else SOURCE_RETRY_DELAY_MS)
                    notifyChanged()
                    return
                }
                // The full reason, so a link that keeps failing can be diagnosed from the log.
                android.util.Log.e("PovPlayer", "Playback failed: ${failure.errorCodeName} (${failure.cause?.javaClass?.simpleName}: ${failure.cause?.message})" +
                    if (aioStreams) L10n.tr(R.string.t_aiostreams_link, " · AIOStreams link") else "", failure)
                if (error !is VideoCompatibilityException) { error = failure; dev.pov.tv.data.DebridStats.failedStart(dev.pov.tv.data.DebridStats.reasonOf(failure)) }
                saveLocal(); sync("pause")
                exo.pause()
                volumeBoost.resetGain()
                handler.removeCallbacks(checkpoint)
                notifyChanged()
            }
        })
        // A resume (Continue watching, a link switched mid-film) doesn't want the Usenet video's opening fetched early.
        dev.pov.tv.usenet.UsenetMedia.fetchOpening = position <= 0L && remotePercent <= 0.0
        dev.pov.tv.usenet.UsenetStream.seekPending = false
        // The session's media id is the launcher resume link (identity only), so a remote can reopen this film or episode.
        exo.setMediaItem(MediaItem.Builder().setUri(mpvServer?.address ?: routed.url)
            .setMimeType(if (quality > 0) MimeTypes.APPLICATION_M3U8 else null)
            .setMediaId(identity?.let { LauncherResumeLink.uri(application!!, it).toString() } ?: MediaItem.DEFAULT_MEDIA_ID)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build()).build())
        exo.seekTo(position)
        // Usenet only: another host would have to answer a second request, which costs what this saves.
        snapResumeAt = if (position > RESUME_SNAP_MS && quality <= 0 && mpvServer == null && dev.pov.tv.data.UsenetLinks.isNzb(sourceUrl)) position else 0L
        exo.prepare()
        if (DeviceLayout.tv && inBackground && mpvFallback) {
            exo.playWhenReady = false
            resumeAfterBackground = shouldPlay
        } else {
            exo.playWhenReady = shouldPlay
        }
        restartCheckpoint()
        notifyChanged()
        return true
    }

    internal fun matches(intent: Intent): Boolean = player != null &&
        sourceUrl == intent.getStringExtra("url").orEmpty() && sourceKey == intent.getStringExtra("key").orEmpty()

    fun refreshAudioLanguage() {
        val context = application ?: return
        player?.let { it.trackSelectionParameters = AudioPreferences(context).trackParameters(it.trackSelectionParameters) }
    }

    /** Adds the extra online subtitles kept back at the start (see [pendingSubtitles]); true when it did. */
    internal fun addPendingSubtitles(): Boolean {
        val add = pendingSubtitles ?: return false
        pendingSubtitles = null
        add()
        return true
    }

    fun refreshSubtitleLanguage() {
        val context = application ?: return
        player?.let { it.trackSelectionParameters = SubtitlePreferences(context).trackParameters(it.trackSelectionParameters) }
    }

    fun refreshSubtitleStyle() {
        targetView?.get()?.let { SubtitlePreferences(it.context).applyTo(it) }
        (player as? MpvPlayer)?.applySubtitleStyle()
    }

    /** Subtitles stay above [limit] (a fraction of the picture's height; 1 = no limit), while the controls cover what is below. */
    fun keepSubtitlesAbove(limit: Float) {
        if (SubtitlePreferences.limit == limit) return
        SubtitlePreferences.limit = limit
        val exo = player ?: return
        (exo as? MpvPlayer)?.let { it.placeSubtitles(); return }
        targetView?.get()?.let { target ->
            val cues = if (overlay.active != null) overlayShown.orEmpty() else exo.currentCues.cues
            target.subtitleView?.setCues(SubtitlePreferences(target.context).positionedCues(cues))
        }
    }

    fun attachPlayerView(view: PlayerView) {
        SubtitlePreferences(view.context).applyTo(view)
        val exo = player ?: run { view.player = null; return }
        if (targetView?.get() === view && view.player === exo) {
            view.keepScreenOn = exo.isPlaying
            return
        }
        surfaceAttachment.request(exo, view)
    }

    fun detachPlayerView(view: PlayerView) {
        surfaceAttachment.cancel(view)
        if (targetView?.get() === view) targetView = null
        if (view.player != null) view.player = null
        view.keepScreenOn = false
    }

    private fun resumeAfterRendererRecovery(exo: Player) {
        if (DeviceLayout.phone) { exo.play(); return }
        tvRecovery.rendererReady(exo, inBackground) { resumeAfterBackground = it }
    }

    /**
     * A resumed Usenet film starts on the keyframe before the resume point, once the file's index is known: starting at the
     * exact second, everything from that keyframe on had to load first, and only then the start buffer (7-10 s on the
     * onn, 2026-12-26). The viewer sees a few seconds again.
     */
    private fun snapResume(exo: Player, timeline: androidx.media3.common.Timeline) {
        val at = snapResumeAt
        if (at <= 0L || timeline.isEmpty) return
        val window = timeline.getWindow(exo.currentMediaItemIndex, androidx.media3.common.Timeline.Window())
        if (window.isPlaceholder) return
        snapResumeAt = 0L
        val player = exo as? ExoPlayer ?: return
        // Not when the viewer moved on already, or the picture is there.
        if (!window.isSeekable || window.isLive || lastLinkSaved || exo.playbackState != Player.STATE_BUFFERING || kotlin.math.abs(exo.currentPosition - at) > 1_000) return
        val before = player.seekParameters
        resumeSnapping = true
        try {
            player.setSeekParameters(androidx.media3.exoplayer.SeekParameters(RESUME_SNAP_MS * 1000, 0))
            player.seekTo(at)
            player.setSeekParameters(before)
        } finally { resumeSnapping = false }
    }

    private fun retrySource(exo: Player, atLiveEdge: Boolean = false) {
        // Phone VOD keeps its immediate prepare-and-play. A phone live retry goes through the same
        // deferral as TV: seek now, and if Home was pressed during the delay, the foreground gate
        // prepares and plays only when the latest pause choice (tracked in tvRecovery) asked to play.
        if (DeviceLayout.phone && !atLiveEdge) {
            exo.prepare()
            exo.play()
            return
        }
        tvRecovery.retry(exo, inBackground, atLiveEdge) { resume ->
            networkRetryPending = true
            resumeAfterBackground = resume
        }
    }

    fun retry() {
        val exo = player ?: return
        // A decoder capability failure is deterministic for this copy; don't restart audio only.
        if (error is VideoCompatibilityException) { notifyChanged(); return }
        error = null
        exo.prepare(); exo.play()
        restartCheckpoint()
        notifyChanged()
    }

    fun stop() = stopInternal(notify = true)

    /**
     * Another video is about to open while this one still plays (the mini player): its decoder is let go on the player's
     * own thread first and [done] follows on the main one. Closing it in one go held the screen, and the opening card
     * with it, for about 2 s on a TV. [done] comes at once when there is nothing to wait for, and after
     * [WIND_DOWN_MS] in any case; [stop] or [start] then closes what is left.
     */
    fun windDown(done: () -> Unit) {
        val exo = player as? ExoPlayer
        if (exo == null || exo.playbackState == Player.STATE_IDLE) { done(); return }
        saveLocal()
        releasing = true                                              // nothing it reports from here on is news
        handler.removeCallbacks(checkpoint)
        var told = false
        val once = Runnable { if (!told) { told = true; done() } }
        val began = android.os.SystemClock.elapsedRealtime()
        exo.stop()
        // Messages are handled in order: this one after the stop has let the decoder go.
        exo.createMessage { _, _ -> handler.post {
            if (!told) dev.pov.tv.DiagLog.i("PovStart") { "previous video let go in ${android.os.SystemClock.elapsedRealtime() - began} ms" }
            once.run()
        } }.send()
        handler.postDelayed(once, WIND_DOWN_MS)
    }
    private const val WIND_DOWN_MS = 2_500L

    private fun stopInternal(notify: Boolean) {
        dev.pov.tv.data.DebridStats.endPlay()
        // Usenet stats: the stream stays open for resuming, so its provider figures are saved now (off the main thread).
        Thread { UsenetSessions.flushStats() }.start()
        val exo = player
        if (exo != null) {
            saveLocal()
            if (exo.playbackState != Player.STATE_ENDED) {
                val watched = exo.duration > 0 && exo.currentPosition.toDouble() / exo.duration >= 0.80
                sync(if (watched) "stop" else "pause")
            }
        }
        releasing = true
        SkipAhead.reset("", null); BuiltInSeekPreviews.clear(); dryAt = 0L
        surfaceAttachment.cancelAll()
        handler.removeCallbacks(checkpoint)
        resumeAfterBackground = false
        networkRetryPending = false; quietRetries = 0; sourceRetries = 0; stuckRetries = 0
        // The notify at the end of stopInternal (when asked) is the only refresh listeners get for a stop or restart.
        volumeBoost.withoutNotifications { volumeBoost.close() }
        targetView?.get()?.let { it.player = null; it.keepScreenOn = false }
        targetView = null
        mediaSession?.release(); mediaSession = null
        // mpv's reads end at once when its loopback server closes first (Stop no longer waits on a news server).
        mpvServer?.close(); mpvServer = null
        exo?.release(); player = null
        StartBytes.letGo()
        usingMpv = false
        UsenetSessions.close()
        // The player closed: the torrent added for the converted video goes (a restart decides for itself).
        if (notify && quality > 0) removeConverted()
        quality = 0; qualityOf = ""; qualityWidth = 0
        sourceUrl = ""; sourceKey = ""; sourceHeaders = emptyMap(); streamSubtitles = emptyList(); title = ""; mediaName = ""; mediaSize = null; identity = null; debridService = null; sourceAddon = null; sourceOrigin = ""; proxied = false; playbackAccount = null; lastLinkSaved = false
        remotePercent = 0.0; error = null
        dev.pov.tv.data.IptvReads.playing = ExternalPlayer.handedOver
        if (notify) notifyChanged()
    }

    /** What a resume starts with: this converted size, or the original when it plays although Settings converts big files. */
    private val keptQuality: Int get() = if (quality > 0) quality
        else if (debridService == "torbox" && dev.pov.tv.data.TorBoxApi(SecureStore(application!!)).startHeight() > 0) -1 else 0

    /** The torrent this converted video plays from; another video may add its own before this one has ended. */
    private var keptTorrent = ""
    /** The next video is a converted one too and may use the same torrent: nothing is taken out when this one stops. */
    fun leaveTorrent() { keptTorrent = "" }

    private fun removeConverted() {
        val app = application ?: return
        val kept = keptTorrent.ifBlank { return }
        Thread { runCatching { dev.pov.tv.data.TorBoxApi(SecureStore(app)).removeConverted(kept) }
            .onFailure { dev.pov.tv.DiagLog.i("PovQuality", "the added torrent stays in TorBox (${it.javaClass.simpleName})") } }.start()
    }

    internal fun saveState(out: Bundle) {
        val exo = player ?: return
        out.putLong("position", exo.currentPosition.coerceAtLeast(0))
        out.putString("debrid_service", debridService)
        out.putString("source_addon", sourceAddon)
        out.putString("source_origin", sourceOrigin)
        out.putString("playback_account", playbackAccount)
        out.putBoolean("playWhenReady", exo.playWhenReady && exo.playbackState != Player.STATE_ENDED)
        out.putDouble("remotePercent", remotePercent)
        out.putBundle("tracks", exo.trackSelectionParameters.toBundle())
    }

    internal fun currentIntent(context: Context): Intent? {
        val exo = player ?: return null
        return Intent(context, PlayerActivity::class.java).putExtra("reuse_session", true)
            .putExtra("url", sourceUrl).putExtra("title", title).putExtra("key", sourceKey)
            .putExtra("quality", quality).putExtra("quality_of", qualityOf).putExtra("quality_width", qualityWidth)
            .putExtra("headers", JSONObject(sourceHeaders).toString())
            .putExtra("media_name", mediaName).putExtra("media_size", mediaSize ?: 0L)
            .putExtra("debrid_service", debridService).putExtra("playback_account", playbackAccount).putExtra("source_addon", sourceAddon)
            .putExtra("source_origin", sourceOrigin)
            .putExtra("stream_subtitles", dev.pov.tv.data.StreamSubtitle.toJson(streamSubtitles))
            .putExtra("resume", exo.currentPosition).putExtra("resume_percent", remotePercent)
            .putExtra("playWhenReady", exo.playWhenReady)
            .also { value -> identity?.let { value.putExtra("identity", it.toJson().toString()) } }
            // A live channel keeps what made it one (LIVE, channel up/down, guide, logo, badge, staying alive on Back),
            // however many times it goes back to full screen.
            .also { value ->
                startIntent?.extras?.let { saved -> value.putExtras(liveExtrasCopy(saved)) }
            }
    }
    private val LIVE_EXTRAS = setOf("live", "single_connection", "channel_logo", "epg", "epg_account", "epg_channel", "source_name", "iptv", "keep_session", "live_backups")

    /** Only the extras that make a channel live, copied onto a rebuilt player intent (a reopen must keep the guide's channel too). */
    internal fun liveExtrasCopy(saved: Bundle): Bundle {
        val kept = Bundle(saved)
        kept.keySet().toList().forEach { if (it !in LIVE_EXTRAS) kept.remove(it) }
        return kept
    }

    /**
     * A heavy video for the line (4K and the like): over [HEAVY_BITS_PER_SECOND] on average from its size and length,
     * or, when the size isn't known, a picture about 4K tall. Read on the player's own thread while it buffers.
     */
    private fun heavyVideo(): Boolean {
        if (quality > 0) return false
        val current = player ?: return false
        val durationMs = runCatching { current.duration }.getOrDefault(C.TIME_UNSET)
        val size = mediaSize ?: 0L
        if (size > 0 && durationMs > 0) return size * 8_000L / durationMs > HEAVY_BITS_PER_SECOND
        return ((current as? ExoPlayer)?.videoFormat?.height ?: 0) >= 2000
    }

    internal fun setVolumeBoostGain(db: Int): VolumeBoostState {
        val result = volumeBoost.setGain(db)
        (player as? MpvPlayer)?.setBoost(db)
        notifyChanged()
        return result
    }

    /**
     * Decoders (by codec name) that failed during this video. They are left out when the player picks a decoder again,
     * so the next one takes over: another hardware decoder, the device's software decoder, or, for audio with no
     * decoder left, the built-in FFmpeg decoder. Cleared for every new video: a failure can be a one-off.
     */
    private val failedDecoders: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())
    private val skipFailedDecoders = androidx.media3.exoplayer.mediacodec.MediaCodecSelector { mime, secure, tunneling ->
        androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            .filterNot { it.name in failedDecoders }
    }
    /** Recoveries in this video from device failures (decoders, audio output); a cap keeps a broken file from looping. */
    private var deviceRecoveries = 0

    /** The codec named in a decoder failure, when the player says which one it was. */
    private fun failedCodec(failure: Throwable?): String? {
        var cause = failure
        while (cause != null) {
            when (cause) {
                is androidx.media3.exoplayer.mediacodec.MediaCodecRenderer.DecoderInitializationException -> cause.codecInfo?.name?.let { return it }
                is androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException -> cause.codecInfo?.name?.let { return it }
            }
            cause = cause.cause
        }
        return null
    }

    /**
     * Device failures that a second try usually gets past, handled at the same spot without an error:
     * - a video or audio decoder that failed to start or failed mid-video: that decoder is skipped and the next one
     *   (a software decoder, or FFmpeg for audio) takes over;
     * - audio output that failed mid-video (a sound bar switched off, the HDMI audio route changed, plain PCM that
     *   would not open): the audio is opened again.
     * Encoded passthrough the device refuses to open is handled after this, by decoding that format in the app.
     */
    private fun recoverOnDevice(exo: Player, failure: PlaybackException): Boolean {
        if (error != null || deviceRecoveries >= MAX_DEVICE_RECOVERIES) return false
        val playback = failure as? androidx.media3.exoplayer.ExoPlaybackException ?: return false
        if (playback.type != androidx.media3.exoplayer.ExoPlaybackException.TYPE_RENDERER) return false
        val type = runCatching { (exo as? ExoPlayer)?.getRendererType(playback.rendererIndex) ?: C.TRACK_TYPE_UNKNOWN }.getOrDefault(C.TRACK_TYPE_UNKNOWN)
        val code = failure.errorCode
        val decoderFailure = code in setOf(PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED, PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED)
        val reason = when {
            decoderFailure && (type == C.TRACK_TYPE_VIDEO || type == C.TRACK_TYPE_AUDIO) -> {
                val codec = failedCodec(failure)
                // A reclaimed decoder (another app took it) is fine to use again; any other failure skips it.
                if (codec != null && code != PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED) failedDecoders += codec
                else if (codec == null && code != PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED) return false
                "${if (type == C.TRACK_TYPE_VIDEO) "video" else "audio"} decoder ${codec ?: ""} ${failure.errorCodeName}".trim()
            }
            type == C.TRACK_TYPE_AUDIO && code == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> "audio output write failed"
            // PCM that would not open, or an encoded format already switched to in-app decoding: open the audio again.
            type == C.TRACK_TYPE_AUDIO && code == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED &&
                playback.rendererFormat?.sampleMimeType.let { it == null || it == MimeTypes.AUDIO_RAW || it in refusedPassthrough } ->
                "audio output could not open"
            else -> return false
        }
        deviceRecoveries++
        android.util.Log.w("PovPlayer", "Recovering from $reason ($deviceRecoveries of $MAX_DEVICE_RECOVERIES)", failure)
        // Turning the track type off and on makes the player choose its decoder and audio route again.
        val trackType = if (type == C.TRACK_TYPE_VIDEO) C.TRACK_TYPE_VIDEO else C.TRACK_TYPE_AUDIO
        val parameters = exo.trackSelectionParameters
        exo.trackSelectionParameters = parameters.buildUpon().setTrackTypeDisabled(trackType, true).build()
        exo.prepare()
        handler.postDelayed({ if (isCurrent(exo)) { exo.trackSelectionParameters = parameters; resumeAfterRendererRecovery(exo) } },
            if (code == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED || code == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED) 800L else 0L)
        notifyChanged()
        return true
    }

    /**
     * Encoded audio formats (MIME types) whose passthrough this device advertised but then failed to open. Kept for the
     * app's lifetime, so the next video with that audio decodes at once instead of failing first. Read on the playback thread.
     */
    private val refusedPassthrough: MutableSet<String> = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap())

    /** Read on the playback thread by the audio sink: while true, encoded passthrough is refused so audio decodes to PCM. */
    @Volatile private var decodeForSpeed = false
    /** Written by the audio sink: the current audio goes out encoded (passthrough), not as PCM. */
    @Volatile private var encodedOutput = false
    /** Passthrough was given up for a speed change and comes back at 1x. */
    private var passthroughParked = false
    /** Read on the playback thread by the audio sink: while a speech sync listens, audio decodes to PCM so it can be heard. */
    @Volatile private var decodeForSync = false
    /** Passthrough was given up while speech sync listened and comes back when it is done. */
    private var passthroughParkedForSync = false

    /**
     * The audio renderer picks its route again (passthrough or decoded) by being turned off for a moment, as a speed
     * change does.
     */
    private fun rerouteAudio(exo: Player) {
        val parameters = exo.trackSelectionParameters
        exo.trackSelectionParameters = parameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
        handler.post { if (isCurrent(exo)) exo.trackSelectionParameters = parameters }
    }

    /** Speech sync listening: decode in the app while true; passthrough returns (unless a speed still needs PCM) after. */
    private fun setDecodeForSync(decode: Boolean) {
        val exo = player ?: return
        if (decodeForSync == decode) return
        decodeForSync = decode
        dev.pov.tv.DiagLog.i("PovSpeech", "decodeForSync=$decode encodedOutput=$encodedOutput")
        if (decode) { if (encodedOutput) { passthroughParkedForSync = true; rerouteAudio(exo) } }
        else if (passthroughParkedForSync) {
            passthroughParkedForSync = false
            // A speed other than 1x still needs PCM: the speed change brings passthrough back at 1x.
            if (decodeForSpeed) passthroughParked = true else rerouteAudio(exo)
        }
    }

    /**
     * Encoded passthrough (Dolby/DTS to the TV's decoder or a receiver) cannot be time-stretched, so any speed
     * but 1x decodes the audio in the app instead; 1x hands it back to passthrough. Briefly disabling the audio
     * renderer makes it pick its route again.
     */
    internal fun setPlaybackSpeed(speed: Float) {
        val exo = player ?: return
        val decode = speed != 1f
        decodeForSpeed = decode
        val reroute = if (decode) encodedOutput.also { if (it) passthroughParked = true }
            else passthroughParked.also { passthroughParked = false }
        if (reroute) {
            val parameters = exo.trackSelectionParameters
            exo.trackSelectionParameters = parameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
            handler.post { if (isCurrent(exo)) exo.trackSelectionParameters = parameters }
        }
        exo.setPlaybackSpeed(speed)
        notifyChanged()
    }

    private fun isCurrent(exo: Player) = !releasing && player === exo

    /** When the viewer last picked an audio track whose new output hasn't started yet (elapsed time), or 0. */
    private var audioChosenAt = 0L
    private val REALIGN_BACK_MS = 500L

    /** The viewer picked another audio track: its output is lined up with the picture once it starts. */
    internal fun audioChosen() { audioChosenAt = if (liveStream) 0L else android.os.SystemClock.elapsedRealtime() }

    /**
     * Passthrough only: the onn's new audio output starts out reporting the old track's clock, and sound and picture
     * stay apart until a seek (2026-12-26, Tamil to Hindi, E-AC3). So one short seek back, once it is running. Not to the
     * same spot: ExoPlayer ignores a seek to the position it is at, and the audio output would not be restarted.
     */
    private fun realignChosenAudio(exo: Player) {
        val chosen = audioChosenAt
        audioChosenAt = 0L
        if (chosen == 0L || android.os.SystemClock.elapsedRealtime() - chosen > 5_000 || !encodedOutput) return
        handler.postDelayed({
            if (isCurrent(exo) && error == null && exo.playbackState == Player.STATE_READY) {
                dev.pov.tv.DiagLog.i("PovPlayer", "audio changed over passthrough: lining it up with the picture")
                exo.seekTo((exo.currentPosition - REALIGN_BACK_MS).coerceAtLeast(0))
            }
        }, 400)
    }

    /** Intro, recap and credits times for the current video, once found (the player shows Skip buttons for them). */
    @Volatile var skipSegments: List<dev.pov.tv.data.SkipSegment> = emptyList()
        private set
    private var skipLookupFor = ""
    /** When the film last ran dry while playing (0: it hasn't). */
    private var dryAt = 0L

    /**
     * While an intro or recap plays (or is about to), the start of what follows it is fetched, so skipping it needs no
     * loading. The film comes first: only once it has a good stretch of its own loaded.
     */
    fun readyTheSkip(exo: Player) {
        if (exo !is ExoPlayer) return
        val at = exo.currentPosition; val loaded = exo.bufferedPosition
        SkipAhead.reserve(loaded - at)
        if (!exo.isPlaying) return
        val end = skipSegments.firstOrNull { it.endMs != null && at >= it.startMs - SKIP_NOTICE_MS && at < it.endMs - 3_000 }?.endMs
        if (end == null) { SkipAhead.done(); return }
        // Already loaded that far: the player lands there by itself.
        if (end + 2_000 <= loaded || loaded - at < SKIP_CUSHION_MS || end >= exo.duration - 10_000) return
        SkipAhead.prepare(end, mediaSize, exo.duration)
    }
    private const val SKIP_NOTICE_MS = 40_000L
    private const val SKIP_CUSHION_MS = 12_000L

    /** Goes to the end of a skipped part: the keyframe beside it, which shows at once, when there is one. */
    fun skipTo(exo: Player, endMs: Long) {
        val target = if (exo is ExoPlayer && endMs < exo.duration - 10_000) SkipAhead.landing(endMs) else endMs
        (exo as? ExoPlayer)?.setSeekParameters(androidx.media3.exoplayer.SeekParameters.EXACT)
        exo.seekTo(target)
    }

    /** The link's request headers, for the preview maker. */
    fun previewHeaders(): Map<String, String> = sourceHeaders

    /** Once per video, when its length is known: the length picks the matching cut in the skip databases. */
    private fun lookUpSkips(exo: Player) {
        val media = identity ?: return
        val app = application ?: return
        val duration = exo.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: return
        val lookup = sourceUrl
        if (lookup.isEmpty() || skipLookupFor == lookup || !SkipButtonPreferences(app).enabled) return
        skipLookupFor = lookup
        val anime = dev.pov.tv.data.AnimeEpisodeRefs.find(app, media)
        Thread {
            val found = runCatching { dev.pov.tv.data.SkipSegmentsApi().segments(media, duration, anime) }.getOrDefault(emptyList())
            dev.pov.tv.DiagLog.i("PovSkip", "${found.size} skip segments (${if (anime != null) "anime" else "show/movie"}): " +
                found.joinToString { "${it.kind} ${it.startMs / 1000}-${it.endMs?.div(1000) ?: "end"}s" })
            handler.post { if (sourceUrl == lookup && isCurrent(exo)) { skipSegments = found; notifyChanged() } }
        }.apply { isDaemon = true }.start()
    }

    /**
     * Without a known size (a link saved before sizes were kept), the size the server reports for the video file
     * itself fills the badge. Playlists and subtitles are other addresses, and anything under 50 MB is ignored.
     */
    private fun sizeFromServer(playing: String, opened: String, fileBytes: java.util.concurrent.atomic.AtomicReference<Long?>) = object : androidx.media3.datasource.TransferListener {
        override fun onTransferInitializing(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
        override fun onTransferStart(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {
            if (fileBytes.get() != null || dataSpec.uri.toString() != opened) return
            val headers = (source as? androidx.media3.datasource.HttpDataSource)?.responseHeaders ?: return
            fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
            // "Content-Range: bytes 0-1023/4567890" carries the whole file's size; otherwise a full response's length.
            val total = header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                ?: header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { dataSpec.position == 0L }
            if (total == null || total < MIN_SERVER_SIZE || !fileBytes.compareAndSet(null, total)) return
            handler.post { if (sourceUrl == playing && mediaSize == null) { mediaSize = total; notifyChanged() } }
        }
        override fun onBytesTransferred(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean, bytesTransferred: Int) {}
        override fun onTransferEnd(source: androidx.media3.datasource.DataSource, dataSpec: androidx.media3.datasource.DataSpec, isNetwork: Boolean) {}
    }

    /**
     * Files often carry a "Forced" subtitle track (signs and foreign lines only) marked as the default, which
     * the player then prefers over the full track in the same language, so most dialogue shows no text.
     * When the automatic choice is forced and a full track in that language exists, the full track is used.
     * A subtitle the viewer picked is never changed.
     */
    /**
     * A video without subtitles in the viewer's language (or English, with English fallback on) gets the best matches
     * from OpenSubtitles, Wyzie/SubDL with the viewer's keys, the viewer's own subtitle add-ons and the subtitles the
     * link's add-on sent with it, added as extra subtitle tracks. The first one is chosen.
     */
    private fun findMissingSubtitles(exo: Player, tracks: Tracks) {
        if (externalSubtitlesChecked || tracks.groups.none { it.type == C.TRACK_TYPE_VIDEO || it.type == C.TRACK_TYPE_AUDIO }) return
        externalSubtitlesChecked = true
        val app = application ?: return
        val preferences = SubtitlePreferences(app)
        val wanted = preferences.language
        val media = identity ?: return
        if (wanted.isEmpty() || SubtitlePreferences.noFullSubtitles(wanted)) return
        // Header-bound links: the player sends their headers with every web request, so the subtitles found are saved
        // on the device first and played from there (they used to be skipped, leaving such links with none at all).
        val headerBound = sourceHeaders.isNotEmpty()
        val embedded = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { group ->
            (0 until group.length).filter(group::isTrackSupported).map { group.getTrackFormat(it) }
        }.filter { it.selectionFlags and C.SELECTION_FLAG_FORCED == 0 && it.label?.contains("forced", true) != true }
            .map { dev.pov.tv.data.ExternalSubtitles.iso3(it.language.orEmpty()) }.toSet()
        // The chosen language built in (or auto-fetch off): online searches are skipped, but subtitles from the viewer's own
        // add-ons and those sent with the stream are still added as extra choices, without being selected.
        // The English fallback must not stop the search: a video with English built in but no Spanish still gets Spanish
        // online first, and falls back to English (built in, or online when it isn't) only when no Spanish is found anywhere.
        val extrasOnly = !preferences.autoFetch || dev.pov.tv.data.ExternalSubtitles.iso3(wanted) in embedded
        val fallbacks = SubtitlePreferences(app).withFallback(wanted).toList()
        val candidates = if (extrasOnly) listOf(wanted) else fallbacks.takeWhile { dev.pov.tv.data.ExternalSubtitles.iso3(it) !in embedded }
        val playing = sourceUrl; val fileName = mediaName; val key = secureStore.get(WYZIE_KEY); val subdlKey = secureStore.get(SUBDL_KEY)
        val osLogin = secureStore.get(OPENSUBTITLES_USER).takeIf { it.isNotBlank() }?.let { it to secureStore.get(OPENSUBTITLES_PASSWORD) }
        val osApi = dev.pov.tv.data.OpenSubtitlesApi.forApp()
        dev.pov.tv.data.OpenSubtitlesApi.onUsedUp = { signedIn ->
            val message = if (signedIn) "Today's OpenSubtitles.com downloads for your account are used. They reset at midnight UTC."
                else "Today's 5 free OpenSubtitles.com subtitles are used. Sign in under Settings → OpenSubtitles.com for 20 a day."
            handler.post { android.widget.Toast.makeText(app, message, android.widget.Toast.LENGTH_LONG).show() }
        }
        val subtitleCache = java.io.File(app.cacheDir, "subtitles")
        val attached = streamSubtitles
        Thread {
            val finder = dev.pov.tv.data.ExternalSubtitles(cacheDir = subtitleCache)
            val addons = subtitleAddons()
            val online = candidates.firstNotNullOfOrNull { language ->
                runCatching { finder.find(media, language, fileName, key, subdlKey = subdlKey, addons = addons, attached = attached, builtIn = !extrasOnly,
                    openSubtitlesApi = osApi, openSubtitlesLogin = osLogin) }.getOrNull()?.takeIf { it.isNotEmpty() }
            }.orEmpty()
            val found = if (headerBound && online.isNotEmpty()) finder.localCopies(online, java.io.File(subtitleCache, "local")) else online
            handler.post {
                if (found.isEmpty() || !isCurrent(exo) || sourceUrl != playing) return@post
                // ExoPlayer: drawn by Nabrio, no reload. mpv adds files itself; a format Media3 can't read goes the old way.
                if (!usingMpv && found.all { OverlaySubtitles.supports(it.mime) }) { showOverlay(exo, found, choose = !extrasOnly, wanted = wanted); return@post }
                val add = add@{
                    if (!isCurrent(exo) || sourceUrl != playing) return@add
                    val item = exo.currentMediaItem ?: return@add
                    dev.pov.tv.DiagLog.i("PovSubtitles", "added ${found.size} online subtitles (${found.first().label})")
                    val configs = found.mapIndexed { index, subtitle ->
                        MediaItem.SubtitleConfiguration.Builder(Uri.parse(subtitle.url)).setMimeType(subtitle.mime).setId("pov-sub:$index")
                            .setLanguage(subtitle.language).setLabel(if (found.size > 1) "${subtitle.label} ${index + 1}" else subtitle.label)
                            .setSelectionFlags(if (index == 0 && !extrasOnly) C.SELECTION_FLAG_DEFAULT else 0).build()
                    }
                    addedSubtitles = found
                    exo.setMediaItem(item.buildUpon().setSubtitleConfigurations(configs).build(), false)
                    exo.prepare()
                }
                // Needed (no subtitle in the viewer's language): now. Only extra choices, or subtitles off at the start: when
                // the subtitle menu opens.
                if (extrasOnly || preferences.startOff && C.TRACK_TYPE_TEXT in exo.trackSelectionParameters.disabledTrackTypes) { pendingSubtitles = add; dev.pov.tv.DiagLog.i("PovSubtitles", "${found.size} extra online subtitles kept for the subtitle menu") }
                else add()
            }
        }.apply { isDaemon = true; name = "pov-subtitles" }.start()
    }

    /** Reads [found] in the background and lists them in the subtitle menu; [choose]: shows the first once it's read. */
    private fun showOverlay(exo: Player, found: List<dev.pov.tv.data.ExternalSubtitle>, choose: Boolean, wanted: String) {
        val app = application ?: return
        val items = found.mapIndexed { index, subtitle -> OverlaySubtitles.Item(subtitle, if (found.size > 1) "${subtitle.label} ${index + 1}" else subtitle.label) }
        // The player was rebuilt for the same video (its saved choices kept): the subtitle that showed comes back.
        val wasShowing = overlay.active?.subtitle?.url
        addedSubtitles = found
        overlay.set(items)
        dev.pov.tv.DiagLog.i("PovSubtitles", "added ${found.size} online subtitles (${found.first().label}), drawn over the video")
        Thread {
            items.forEachIndexed { index, item ->
                item.lines = runCatching { OverlaySubtitles.parse(readSubtitle(app, item.subtitle.url), item.subtitle.mime) }
                    .onFailure { android.util.Log.w("PovSubtitles", "couldn't read ${item.label}: ${it.javaClass.simpleName}") }.getOrNull()
                handler.post {
                    if (!isCurrent(exo) || overlay.items !== items) return@post
                    // Needed (no subtitle in the viewer's language): the first one shows, unless the viewer chose otherwise.
                    val parameters = exo.trackSelectionParameters
                    val again = item.lines != null && item.subtitle.url == wasShowing
                    // A subtitle of the file's own in another language (the file's default, or its full track put in place
                    // of a forced one) gives way: only one in the viewer's language counts as their choice.
                    val showing = exo.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                        .firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it) } }
                    val theirs = showing != null && dev.pov.tv.data.ExternalSubtitles.iso3(showing.language.orEmpty()) == dev.pov.tv.data.ExternalSubtitles.iso3(wanted)
                    if (again || choose && overlay.active == null && item.lines != null && index == items.indexOfFirst { it.lines != null } &&
                        C.TRACK_TYPE_TEXT !in parameters.disabledTrackTypes && !theirs) {
                        chooseOverlay(index)
                    } else notifyChanged()
                }
            }
        }.apply { isDaemon = true; name = "pov-subtitle-read" }.start()
    }

    private fun readSubtitle(app: Context, url: String): ByteArray {
        val http = androidx.media3.datasource.DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000).setReadTimeoutMs(15_000)
        val source = androidx.media3.datasource.DefaultDataSource.Factory(app, http).createDataSource()
        try {
            source.open(androidx.media3.datasource.DataSpec(Uri.parse(url)))
            return androidx.media3.datasource.DataSourceUtil.readToEnd(source)
        } finally { runCatching { source.close() } }
    }

    /** The subtitle menu's added subtitles: format (for the label), shown now, read and ready. */
    internal fun overlayChoices(): List<Triple<Format, Boolean, Boolean>> =
        if (usingMpv) emptyList() else overlay.items.mapIndexed { index, item -> Triple(item.format, index == overlay.chosen, item.lines != null) }

    /** The added subtitle shown now, as a Format (Info sheet, language flag); null when none. */
    internal fun overlayFormat(): Format? = if (usingMpv) null else overlay.active?.format

    /** Shows added subtitle [index] (-1: none). Turns the file's own subtitles off while one shows. */
    internal fun chooseOverlay(index: Int): Boolean {
        val exo = player ?: return false
        if (index < 0 && overlay.active == null) return true
        if (!overlay.choose(index)) return false
        if (index >= 0) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            tickOverlay()
        } else clearOverlayView()
        autoSyncSubtitles(exo, exo.currentTracks)
        notifyChanged()
        return true
    }

    /** The chosen subtitle when it is one Nabrio added: drawn by Nabrio, or (mpv, older path) one of the player's tracks. */
    private fun chosenAdded(tracks: Tracks?): dev.pov.tv.data.ExternalSubtitle? {
        overlay.active?.let { if (!usingMpv) return it.subtitle }
        val chosen = tracks?.groups?.filter { it.type == C.TRACK_TYPE_TEXT }
            ?.firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it) } }
        return chosen?.id?.let { Regex("pov-sub:(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }?.let { addedSubtitles.getOrNull(it) }
    }

    /** The viewer's add-ons (source providers that are on, and catalog add-ons) that may offer subtitles. */
    private fun subtitleAddons(): List<dev.pov.tv.data.SubtitleAddon> {
        val sources = runCatching { dev.pov.tv.data.SourceProviders(secureStore).load().filter { it.enabled }
            .map { dev.pov.tv.data.SubtitleAddon(it.name, dev.pov.tv.data.SourceProviders.endpoint(it.address)) } }.getOrDefault(emptyList())
        val catalogs = runCatching { dev.pov.tv.data.CatalogAddons(secureStore).load().map { dev.pov.tv.data.SubtitleAddon(it.name, it.address) } }.getOrDefault(emptyList())
        // Add-ons whose manifest is known to offer subtitles come first: with many add-ons installed, subtitle add-ons
        // (usually added last) were the ones left out by the limit.
        return (sources + catalogs).distinctBy { it.base }
            .sortedByDescending { dev.pov.tv.data.AddonManifests.peek(it.base)?.offers("subtitles") == true }.take(40)
    }

    /** The address of the chosen subtitle when it is one Nabrio added (a whole file it can read), else null. */
    fun chosenAddedSubtitleUrl(): String? = chosenAdded(player?.currentTracks)?.url

    /**
     * Auto subtitle sync: a subtitle Nabrio added (not the file's own, not one sent with the stream) is lined up with a
     * subtitle made for this exact file, once per subtitle, unless the viewer has moved the timing by hand.
     */
    private fun autoSyncSubtitles(exo: Player, tracks: Tracks) {
        val subtitle = chosenAdded(tracks)
        // The correction belongs to the one added subtitle it was worked out for: an embedded track (or none)
        // clears it, and coming back to that subtitle applies its stored answer again (see SubtitleSync).
        // Speech is heard only while the viewer's own Sync to speech listens.
        speech.enabled = speechJob != null
        if (!SubtitleSync.autoTrackChanged(subtitle?.url)) return
        val added = subtitle ?: return
        val app = application ?: return
        val attached = streamSubtitles.map { AutoSubtitleSync.Subtitle(it.url, it.language, true) }
        AutoSubtitleSync.run(app, AutoSubtitleSync.Subtitle(added.url, added.language, added.score == Int.MAX_VALUE), attached,
            identity, fileUrl, sourceHeaders, mediaSize) { result, _ ->
            handler.post {
                if (!isCurrent(exo)) return@post
                val applied = SubtitleSync.autoResult(added.url, result?.offsetMs ?: 0L, result?.factor ?: 1.0)
                if (result != null && applied) {
                    dev.pov.tv.DiagLog.i("PovSubtitles", "auto sync: ${result.offsetMs} ms × ${result.factor} (${if (result.byWords) "words" else "timing"})")
                    syncedBubble(app, R.string.t_subtitles_synced_automatically_x, result.offsetMs, result.factor)
                }
            }
        }
    }

    /** The short note shown when subtitles were moved automatically (not for a change too small to notice). */
    private fun syncedBubble(app: Application, message: Int, offsetMs: Long, factor: Double) {
        if (kotlin.math.abs(offsetMs) < 150 && factor == 1.0) return
        note(app, app.getString(message, SubtitleSync.label()))
    }

    /** Set by the open player: its own 3-second note at the top. Without a player, a plain toast. */
    @Volatile internal var notes: ((String) -> Unit)? = null
    private fun note(app: Application, text: String) {
        val sink = notes
        if (sink != null) handler.post { sink(text) }
        else android.widget.Toast.makeText(app, text, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** Speech heard in the playing video (see [dev.pov.tv.data.SpeechListener]), fed by the audio sink. */
    internal val speech = dev.pov.tv.data.SpeechListener()

    /** What the sync panel shows while speech sync listens. */
    interface SpeechSyncListener {
        fun progress(heardSeconds: Int, paused: Boolean)
        /** The timing applied, or null when no clear answer came (or listening stopped). */
        fun done(result: dev.pov.tv.data.SpeechAligner.Result?)
    }

    /** One subtitle being lined up with speech, which only starts when the viewer asks (sound is decoded in the app meanwhile). */
    private class SpeechJob(val url: String) {
        var lines: List<dev.pov.tv.data.SubtitleAligner.Line>? = null
        var listenedMs = 0L
        var triedAtHeardMs = -1L
        var busy = false
        /** Near-misses of the last tries: the same one three tries running is taken. */
        val candidates = ArrayList<dev.pov.tv.data.SpeechAligner.Result>()
        /** The previous try's leading answer: a clear answer is taken only when it is the same twice running. */
        var previousTop: dev.pov.tv.data.SpeechAligner.Result? = null
    }
    private var speechJob: SpeechJob? = null
    private val speechWaiters = ArrayList<SpeechSyncListener>()

    /** The sync panel's Sync to speech: possible for a subtitle Nabrio added, in the built-in player. */
    fun canSyncToSpeech(): Boolean = !usingMpv && player != null && chosenAddedSubtitleUrl() != null

    fun syncToSpeech(listener: SpeechSyncListener) {
        val exo = player; val url = chosenAddedSubtitleUrl()
        if (exo == null || url == null || usingMpv) { listener.done(null); return }
        startSpeechSync(exo, url, listener)
    }

    /** The sync panel closed: listening goes on, and its answer still arrives as a short note. */
    fun stopWatchingSpeechSync(listener: SpeechSyncListener) { speechWaiters.remove(listener) }

    private fun startSpeechSync(exo: Player, url: String, listener: SpeechSyncListener) {
        val job = speechJob?.takeIf { it.url == url } ?: SpeechJob(url).also { fresh ->
            endSpeechSync(null)
            speechJob = fresh
            handler.post { speechTick(exo, fresh) }
            Thread({
                val lines = runCatching { dev.pov.tv.data.SubtitleAligner.parse(AutoSubtitleSync.text(url)) }.getOrDefault(emptyList())
                dev.pov.tv.DiagLog.i("PovSpeech", "subtitle lines parsed: ${lines.size} (first ${lines.firstOrNull()?.startMs} ms, last ${lines.lastOrNull()?.endMs} ms) url=$url")
                handler.post { if (speechJob === fresh) fresh.lines = lines }
            }, "pov-speech-lines").apply { isDaemon = true }.start()
        }
        // A fresh request listens for up to 4 minutes from now, and tries again at once with what was heard.
        job.listenedMs = 0L; job.triedAtHeardMs = -1L
        setDecodeForSync(true)
        if (listener !in speechWaiters) speechWaiters += listener
        speech.enabled = true
    }

    /** Every second while [job] listens; a replaced job's checks just stop. */
    private fun speechTick(exo: Player, job: SpeechJob) {
        if (speechJob !== job) return
        // A new video or another subtitle: stop.
        if (!isCurrent(exo) || chosenAddedSubtitleUrl() != job.url) { endSpeechSync(null); return }
        val step = 1_000L
        if (exo.isPlaying) job.listenedMs += step
        val heardMs = speech.timeline.heardSeconds() * 1000L
        if (job.listenedMs % 10_000L == 0L) dev.pov.tv.DiagLog.i("PovSpeech", "tick playing=${exo.isPlaying} pos=${exo.currentPosition} listened=${job.listenedMs / 1000}s heard=${heardMs / 1000}s lines=${job.lines?.size} busy=${job.busy} encodedOutput=$encodedOutput sync=${SubtitleSync.label()} | ${speech.describe()} | ${speech.takeStats()}")
        speechWaiters.toList().forEach { it.progress((heardMs / 1000).toInt(), !exo.isPlaying) }
        val lines = job.lines
        // Tried first once 90 s are heard, then again every 15 s more.
        val again = if (job.triedAtHeardMs < 0) true else heardMs - job.triedAtHeardMs >= 15_000L
        if (lines != null && !job.busy && heardMs >= dev.pov.tv.data.SpeechAligner.MIN_HEARD_MS && again) {
            job.busy = true; job.triedAtHeardMs = heardMs
            Thread({
                val aligned = runCatching { dev.pov.tv.data.SpeechAligner.align(lines, speech.timeline.snapshot()) }.getOrNull()
                fun same(a: dev.pov.tv.data.SpeechAligner.Result?, b: dev.pov.tv.data.SpeechAligner.Result?) =
                    a != null && b != null && a.factor == b.factor && kotlin.math.abs(a.offsetMs - b.offsetMs) <= 500
                val top = dev.pov.tv.data.SpeechAligner.lastTop
                // A clear answer counts once the try before led with the same one (a lucky shift rarely wins twice).
                val confirmed = aligned?.takeIf { same(it, job.previousTop) }
                job.previousTop = top
                val candidate = aligned ?: dev.pov.tv.data.SpeechAligner.lastCandidate
                // Three tries in a row agreeing (same speed, within half a second) on a near-miss: that is the answer.
                val result = confirmed ?: synchronized(job.candidates) {
                    if (candidate == null) { job.candidates.clear(); null } else {
                        job.candidates += candidate
                        val last = job.candidates.takeLast(3)
                        if (last.size == 3 && last.all { it.factor == candidate.factor && kotlin.math.abs(it.offsetMs - candidate.offsetMs) <= 500 }) candidate else null
                    }
                }
                dev.pov.tv.DiagLog.i("PovSubtitles", "speech sync after ${heardMs / 1000} s heard: ${result ?: "no clear answer yet"}")
                dev.pov.tv.DiagLog.i("PovSpeech", "align: ${dev.pov.tv.data.SpeechAligner.lastDetail}")
                handler.post {
                    job.busy = false
                    if (result != null && speechJob === job && isCurrent(exo)) {
                        val app = application
                        SubtitleSync.applyHeard(result.offsetMs, result.factor)
                        if (app != null) syncedBubble(app, R.string.t_subtitles_synced_to_speech_x, result.offsetMs, result.factor)
                        endSpeechSync(result)
                    }
                }
            }, "pov-speech-sync").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        }
        // Up to 4 minutes of playing.
        val giveUp = job.listenedMs >= 240_000L
        if (giveUp && !job.busy) { endSpeechSync(null); return }
        handler.postDelayed({ speechTick(exo, job) }, step)
    }

    private fun endSpeechSync(result: dev.pov.tv.data.SpeechAligner.Result?) {
        if (speechJob == null) return
        dev.pov.tv.DiagLog.i("PovSpeech", "end speech sync: result=$result")
        speechJob = null
        setDecodeForSync(false)
        speech.enabled = false
        val waiting = speechWaiters.toList(); speechWaiters.clear()
        waiting.forEach { it.done(result) }
    }

    private var latinAudioChecked = false

    /**
     * Several Spanish audio tracks, often all tagged "spa": Spanish (Latin America) gets the one named Latino / Latin /
     * LAT / México / es-419, plain Spanish (Spain) the one named Castellano / España / Spain / es-ES (else the one that
     * isn't Latino). Once per video, never over the viewer's own pick. In mpv too: an override sets its audio id.
     */
    /** True when it changed the audio track (its tracks are reported again). */
    private fun preferLatinSpanishAudio(exo: Player, tracks: Tracks): Boolean {
        if (latinAudioChecked) return false
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (audio.isEmpty()) return false
        latinAudioChecked = true
        val wanted = AudioPreferences(application!!).language
        if (wanted != dev.pov.tv.data.SourceLanguages.LATIN_SPANISH && wanted != "es") return false
        val parameters = exo.trackSelectionParameters
        if (parameters.overrides.keys.any { it.type == C.TRACK_TYPE_AUDIO }) return false
        val all = audio.flatMap { group -> (0 until group.length).filter(group::isTrackSupported).map { group to it } }
        val pick = SubtitleChoice.spanishVariant(all.map { (group, index) -> group.getTrackFormat(index) },
            latinAmerica = wanted == dev.pov.tv.data.SourceLanguages.LATIN_SPANISH)?.let(all::get) ?: return false
        if (pick.first.isTrackSelected(pick.second)) return false
        dev.pov.tv.DiagLog.i("PovAudio", "Spanish (${if (wanted == "es") "Spain" else "Latin America"}): choosing the ${pick.first.getTrackFormat(pick.second).label} track")
        exo.trackSelectionParameters = parameters.buildUpon()
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second)).build()
        return true
    }

    /**
     * Subtitles "Forced only": the forced track (signs, foreign-language lines) in the language of the audio playing is
     * turned on; a video without one keeps subtitles off. Full subtitles are never chosen. Runs once per video, and a
     * subtitle the viewer picks in the player stays theirs.
     */
    private fun chooseForcedSubtitles(exo: Player, tracks: Tracks) {
        val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { group -> (0 until group.length).filter(group::isTrackSupported).map { group to it } }
        val playing = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            .firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat) }
        val audio = playing?.language?.takeUnless { it.isBlank() || it == "und" } ?: AudioPreferences(application!!).language.ifEmpty { null }
        val pick = SubtitleChoice.forcedFor(text.map { (group, index) -> group.getTrackFormat(index) }, audio, playing)?.let(text::get)
        val parameters = exo.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (pick == null) {
            dev.pov.tv.DiagLog.i("PovSubtitles", "forced only: no forced track for audio ${audio ?: "?"}; subtitles stay off")
            if (C.TRACK_TYPE_TEXT !in exo.trackSelectionParameters.disabledTrackTypes)
                exo.trackSelectionParameters = parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            return
        }
        dev.pov.tv.DiagLog.i("PovSubtitles", "forced only: ${pick.first.getTrackFormat(pick.second).label ?: pick.first.getTrackFormat(pick.second).language} for audio ${audio ?: "?"}")
        exo.trackSelectionParameters = parameters.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second)).build()
    }

    /**
     * A full Spanish subtitle was chosen and the file has several: the Spain one (Castellano / España / es-ES) for viewers
     * whose audio is plain Spanish, the Latino one for Spanish (Latin America). Other languages are left alone.
     */
    private fun preferSpanishSubtitleVariant(exo: Player, text: List<Tracks.Group>, chosen: Format) {
        if (!SubtitleChoice.spanish(chosen)) return
        val audio = AudioPreferences(application!!).language
        val latinAmerica = audio == dev.pov.tv.data.SourceLanguages.LATIN_SPANISH
        if (!latinAmerica && audio != "es" && audio.isNotEmpty()) return
        val full = text.flatMap { group -> (0 until group.length).filter { group.isTrackSupported(it) && !SubtitleChoice.forced(group.getTrackFormat(it)) }.map { group to it } }
        val pick = SubtitleChoice.spanishVariant(full.map { (group, index) -> group.getTrackFormat(index) }, latinAmerica)?.let(full::get) ?: return
        if (pick.first.isTrackSelected(pick.second)) return
        dev.pov.tv.DiagLog.i("PovSubtitles", "Spanish (${if (latinAmerica) "Latin America" else "Spain"}) subtitles: ${pick.first.getTrackFormat(pick.second).label}")
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second)).build()
    }

    /** The file has both Portuguese subtitles, often tagged alike ("por") and told apart only by name: the viewer's one. */
    private fun preferPortugueseSubtitleVariant(exo: Player, text: List<Tracks.Group>, chosen: Format) {
        val wanted = SubtitlePreferences(application!!).language
        if (wanted != "pt" && wanted != SubtitlePreferences.BRAZILIAN || dev.pov.tv.data.ExternalSubtitles.iso3(chosen.language.orEmpty()) != "por") return
        val full = text.flatMap { group -> (0 until group.length).filter { group.isTrackSupported(it) && !SubtitleChoice.forced(group.getTrackFormat(it)) }.map { group to it } }
        val pick = SubtitleChoice.portugueseVariant(full.map { (group, index) -> group.getTrackFormat(index) }, wanted == SubtitlePreferences.BRAZILIAN)?.let(full::get) ?: return
        if (pick.first.isTrackSelected(pick.second)) return
        dev.pov.tv.DiagLog.i("PovSubtitles", "Portuguese ($wanted) subtitles: ${pick.first.getTrackFormat(pick.second).label}")
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(pick.first.mediaTrackGroup, pick.second)).build()
    }

    /** Settings → Subtitles → Automatic: see [SubtitleChoice.automatic]. */
    private fun automaticSubtitles(exo: Player, tracks: Tracks, text: List<Tracks.Group>) {
        val all = text.flatMap { group -> (0 until group.length).filter(group::isTrackSupported).map { group to it } }
        val chosen = all.indexOfFirst { (group, index) -> group.isTrackSelected(index) }.takeIf { it >= 0 } ?: return
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.firstNotNullOfOrNull { group ->
            (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it).language } }
        val device = application!!.resources.configuration.locales[0].language
        val pick = SubtitleChoice.automatic(all.map { (group, index) -> group.getTrackFormat(index) }, chosen, device, audio) ?: return
        dev.pov.tv.DiagLog.i("PovSubtitles", "automatic: " + if (pick == SubtitleChoice.OFF) "the forced default isn't the audio's ($audio); off" else "the device's language ($device)")
        val builder = exo.trackSelectionParameters.buildUpon()
        exo.trackSelectionParameters = (if (pick == SubtitleChoice.OFF) builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            else all[pick].let { (group, index) -> builder.setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, index)) }).build()
    }

    private fun preferFullSubtitles(exo: Player, tracks: Tracks) {
        if (subtitlesChecked) return
        val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (text.isEmpty()) return
        // Start with subtitles off: nothing is chosen (a forced track included) until the viewer turns subtitles on.
        if (C.TRACK_TYPE_TEXT in exo.trackSelectionParameters.disabledTrackTypes && SubtitlePreferences(application!!).startOff) return
        subtitlesChecked = true
        text.forEach { group -> (0 until group.length).forEach { index -> val format = group.getTrackFormat(index)
            dev.pov.tv.DiagLog.i("PovSubtitles", "track lang=${format.language} label=${format.label} flags=${format.selectionFlags} " +
                "mime=${format.sampleMimeType ?: format.codecs} supported=${group.isTrackSupported(index)} selected=${group.isTrackSelected(index)}") } }
        val parameters = exo.trackSelectionParameters
        if (parameters.overrides.keys.any { it.type == C.TRACK_TYPE_TEXT }) return
        if (SubtitlePreferences(application!!).language == SubtitlePreferences.FORCED_ONLY) { chooseForcedSubtitles(exo, tracks); return }
        if (C.TRACK_TYPE_TEXT in parameters.disabledTrackTypes) return
        fun forced(format: Format) = SubtitleChoice.forced(format)
        val chosen = text.firstNotNullOfOrNull { group -> (0 until group.length).firstOrNull(group::isTrackSelected)?.let { group.getTrackFormat(it) } } ?: return
        if (SubtitlePreferences(application!!).language.isEmpty()) { automaticSubtitles(exo, tracks, text); return }
        if (!forced(chosen)) { preferSpanishSubtitleVariant(exo, text, chosen); preferPortugueseSubtitleVariant(exo, text, chosen); return }
        // A forced track in another language (the file's default, when the viewer's language isn't in it) isn't swapped for
        // that language's full track: the online search for the viewer's language follows and replaces it.
        val wantedLanguage = SubtitlePreferences(application!!).language
        if ((wantedLanguage.length in 2..3 || wantedLanguage == SubtitlePreferences.BRAZILIAN) && dev.pov.tv.data.ExternalSubtitles.iso3(chosen.language.orEmpty()) != dev.pov.tv.data.ExternalSubtitles.iso3(wantedLanguage)) return
        val full = text.flatMap { group -> (0 until group.length).map { group to it } }.firstOrNull { (group, index) ->
            val format = group.getTrackFormat(index)
            group.isTrackSupported(index) && !forced(format) && (chosen.language == null || format.language == chosen.language)
        } ?: return
        dev.pov.tv.DiagLog.i("PovSubtitles", "forced track was chosen; using the full ${chosen.language} track instead")
        exo.trackSelectionParameters = parameters.buildUpon()
            .setOverrideForType(androidx.media3.common.TrackSelectionOverride(full.first.mediaTrackGroup, full.second)).build()
    }
    private fun observeSurfaceReadiness(view: PlayerView, ready: () -> Unit): () -> Unit {
        val holder = (view.videoSurfaceView as? SurfaceView)?.holder
        val surfaceCallback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { ready() }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { ready() }
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        }
        // Creation can precede visible-window/layout state. The first eligible draw retries the
        // same pending request; no surface is attached while its holder is still invalid.
        val observer = view.viewTreeObserver
        val preDraw = ViewTreeObserver.OnPreDrawListener { ready(); true }
        holder?.addCallback(surfaceCallback)
        observer.addOnPreDrawListener(preDraw)
        return {
            holder?.removeCallback(surfaceCallback)
            if (observer.isAlive) observer.removeOnPreDrawListener(preDraw)
            else view.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
        }
    }
    private fun enforceVideoCompatibility(exo: Player, tracks: Tracks = exo.currentTracks): Boolean {
        val existing = error as? VideoCompatibilityException
        val issue = existing?.issue ?: VideoPlaybackCompatibility.issue(tracks, exo.playbackState, (exo as? ExoPlayer)?.videoFormat)
        if (issue == null) return false
        if (existing == null) error = VideoCompatibilityException(issue)
        resumeAfterBackground = false
        exo.pause()
        volumeBoost.resetGain()
        targetView?.get()?.keepScreenOn = false
        handler.removeCallbacks(checkpoint)
        notifyChanged()
        return true
    }
    private fun notifyChanged() { listeners.toList().forEach { it() } }
    private fun restartCheckpoint() {
        handler.removeCallbacks(checkpoint)
        if (player != null && player?.playbackState != Player.STATE_ENDED && error == null) handler.postDelayed(checkpoint, 15_000)
    }
    private fun saveLocal() {
        if (error is VideoCompatibilityException) return
        // Public-stream audits and other transient playback must not create history entries.
        if (sourceKey.isBlank() || dev.pov.tv.data.UsenetSearch.isNameSearch(identity)) return
        val exo = player ?: return
        if (exo.duration <= 0) return
        try { history.save(sourceKey, title, identity, exo.currentPosition.coerceAtLeast(0), exo.duration) }
        catch (_: Exception) { /* Preserve playback if local storage is unavailable. */ }
    }
    private fun sync(action: String) {
        if (error is VideoCompatibilityException) return
        val media = identity ?: return
        if (dev.pov.tv.data.UsenetSearch.isNameSearch(media)) return
        val exo = player ?: return
        if (exo.duration <= 0) return
        if (history.isHidden(identity = media)) return
        // A finish the trackers count as watched (80% and up): the app's own ✓ marks show it on return, without
        // waiting for the next history download.
        if (action == "stop" && exo.currentPosition.toDouble() / exo.duration >= 0.80) { if (finished.size < 50) finished.add(media) }
        // The main tracker and every other signed-in tracker that also keeps watch history, each with its own queue.
        val targets = dev.pov.tv.data.Trackers.historyTargets(secureStore).mapNotNull { id ->
            try { trackerApi(id).takeIf { it.connected() && it.scrobblingEnabled() }?.let { Triple(it, it.accountRevision(), id) } } catch (_: Exception) { null }
        }
        if (targets.isEmpty()) return
        val percent = (exo.currentPosition.toDouble() * 100 / exo.duration).coerceIn(0.0, 100.0)
        val now = android.os.SystemClock.elapsedRealtime()
        if (action == lastSyncAction && (action == "start" || now - lastSyncAt < 3_000)) return
        lastSyncAction = action; lastSyncAt = now
        val updates = targets.map { (client, account, id) ->
            val outbox = trackerOutbox(id)
            val scrobbleRevision = client.scrobbleRevision()
            val revision = try { if (action != "start") outbox.queue(media, percent, action, account, scrobbleRevision = scrobbleRevision) else null } catch (_: Exception) { null }
            listOf(client, account, outbox, revision, scrobbleRevision)
        }
        syncWorker.execute {
            updates.forEach { update ->
                val client = update[0] as dev.pov.tv.data.Tracker; val account = update[1] as String
                val outbox = update[2] as PlaybackStore; val revision = update[3] as String?; val scrobbleRevision = update[4] as String
                try {
                    if (!history.isHidden(identity = media) && client.progressForAccount(media, percent, action, account, scrobbleRevision) && revision != null) outbox.acknowledge(media, revision)
                } catch (error: Exception) {
                    // Each provider keeps its own final-state retry; preview builds log why a scrobble didn't go through.
                    dev.pov.tv.data.Trackers.logFailure("${client.name} $action at ${"%.1f".format(java.util.Locale.ROOT, percent)}%", error)
                }
            }
        }
    }
}

