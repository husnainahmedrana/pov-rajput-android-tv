package dev.pov.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.Utils
import java.util.Locale

/**
 * mpv behind the standard player interface, so the app's own player screen (controls, seek bar, audio and subtitle
 * menus, speed, Streams, progress and tracker sync) drives it exactly as it drives ExoPlayer. mpv draws into the player
 * screen's surface and decodes in hardware where the chip can, in software (its own FFmpeg) where it can't; it renders
 * subtitles itself (libass). Its tracks are offered as ordinary tracks; picking one sets mpv's aid/sid.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class MpvPlayer(
    context: Context,
    private val extendedReadAhead: Boolean,
    /** Why the link itself can't be read (a Usenet release gone or unplayable), when mpv's opening fails. */
    private val linkFailure: () -> Throwable? = { null },
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val mpv: MPV = Engine.get(context)

    private var item: MediaItem? = null
    private val opening = MpvOpeningPosition()
    private var prepared = false
    private var loading = false
    private var loaded = false
    /** mpv started this player's file: end events before that belong to the video before (the shared mpv). */
    private var started = false
    private var playWhenReady = false
    private var error: PlaybackException? = null
    private var trackParameters: TrackSelectionParameters = TrackSelectionParameters.DEFAULT
    // The shared engine keeps the last player's speed; this player's reset and choices go through here (see MpvPlaybackSpeed).
    private val playbackSpeed = MpvPlaybackSpeed { mpv.setPropertyDouble("speed", it.toDouble()) }
    private var volume = 1f

    // Last values mpv reported (its thread), read when the state is built (main thread).
    @Volatile private var positionS = 0.0
    @Volatile private var durationS = 0.0
    @Volatile private var cacheS = 0.0
    @Volatile private var paused = true
    @Volatile private var waiting = true
    @Volatile private var ended = false
    /** The video's frame rate from its container (0 until known): for Match frame rate. */
    @Volatile var frameRate = 0f; private set
    @Volatile private var width = 0
    @Volatile private var height = 0
    private var firstFrame = false
    private var reportedFirstFrame = false
    /** Moved to another view, which keeps its own black shutter until it hears of a first picture too. */
    private var movedView = false
    private var movedAt = 0L
    private var tracks = Tracks.EMPTY
    /** Each offered track group's mpv track: its type ("video", "audio", "sub") and id. */
    private val mpvTracks = HashMap<TrackGroup, Pair<String, Int>>()

    private var surface: Surface? = null
    private var holder: SurfaceHolder? = null
    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = attach(holder.surface)
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            mpv.setPropertyString("android-surface-size", "${width}x$height")
        }
        override fun surfaceDestroyed(holder: SurfaceHolder) = detach()
    }

    private val observer = object : MPV.EventObserver {
        override fun eventProperty(property: String) { if (property == "track-list") main.post { refreshTracks() } }
        override fun eventProperty(property: String, value: Long) {
            when (property) { "dwidth" -> width = value.toInt(); "dheight" -> height = value.toInt() }
            changed()
        }
        override fun eventProperty(property: String, value: Boolean) {
            when (property) {
                "pause" -> paused = value
                "paused-for-cache", "seeking" -> waiting = value || mpv.getPropertyBoolean("seeking") == true || mpv.getPropertyBoolean("paused-for-cache") == true
                "eof-reached" -> ended = value
            }
            changed()
        }
        override fun eventProperty(property: String, value: String) = Unit
        override fun eventProperty(property: String, value: Double) {
            when (property) {
                "time-pos" -> { positionS = value; syncSubtitles() }
                "duration" -> durationS = value
                "demuxer-cache-time" -> cacheS = value
                "container-fps" -> { frameRate = value.toFloat(); main.post { applyFrameRate() } }
            }
            if (property != "time-pos" && property != "demuxer-cache-time") changed()
        }
        override fun eventProperty(property: String, value: MPVNode) = Unit
        override fun event(eventId: Int, data: MPVNode) {
            when (eventId) {
                MPV.mpvEvent.MPV_EVENT_START_FILE -> main.post { if (prepared) started = true }
                MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> main.post {
                    if (!prepared || !started) return@post
                    loaded = true
                    loading = false
                    opening.takePendingSeek()?.let(::seekLoaded)
                    addSubtitles()
                    refreshTracks()
                    invalidateState()
                }
                MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> main.post {
                    waiting = false
                    if (!firstFrame) firstFrame = true
                    else if (movedView && surface != null) {
                        reportedFirstFrame = false
                        PerfLog.i { "mpv: picture on the new view ${android.os.SystemClock.elapsedRealtime() - movedAt} ms after the move" }
                    }
                    if (surface != null) movedView = false
                    invalidateState()
                }
                MPV.mpvEvent.MPV_EVENT_END_FILE -> main.post {
                    if (started && !loaded && prepared && error == null) {
                        // The link's own reason (a Usenet release gone, an archive that can't stream) when there is one,
                        // so the player screen says so and plays the next link, as with the main player.
                        val cause = runCatching { linkFailure() }.getOrNull()
                        error = PlaybackException(cause?.message ?: L10n.tr(R.string.t_mpv_couldnt_play, "mpv couldn't play this link either. Pick another source."),
                            cause, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
                        loading = false
                        invalidateState()
                    }
                }
            }
        }
    }

    init {
        // Per video: paused until asked, at 1x (the shared engine still has the last player's speed), the viewer's
        // sound and subtitle settings, and this player's listener.
        mpv.setPropertyString("pause", "yes")
        playbackSpeed.resetForNewPlayer()
        configureAudio()
        applySubtitleStyle()
        mpv.addObserver(observer)
    }

    /**
     * One mpv for the whole app, set up once and reused for every video. Tearing mpv down (its graphics context goes
     * with it, in the app's own process) while the screen was still drawing crashed the app now and then on Back, and
     * the teardown is what made Stop take 1-2 s; between videos it now only stops and lets go of the picture.
     */
    private object Engine {
        @Volatile private var instance: MPV? = null
        fun get(context: Context): MPV = instance ?: synchronized(this) {
            instance ?: create(context.applicationContext).also { instance = it }
        }
        private fun create(app: Context): MPV {
            Utils.copyAssets(app)
            val mpv = MPV(app, app.filesDir.path, app.cacheDir.path)
            mpv.command("apply-profile", "fast")
            mpv.setOptionString("vo", "null")
            mpv.setOptionString("force-window", "no")
            mpv.setOptionString("gpu-context", "android")
            mpv.setOptionString("opengl-es", "yes")
            // Hardware decoding straight to the picture where the chip can, copied back where it can't; software after that.
            // Phones and tablets, and anything on Android 15+, use the copy mode only: mpv's direct path (AImageReader)
            // hands a frame's sync fence back the wrong way, and Android 16's fd checker kills the app for it (Infinix
            // NOTE 60 Pro: "fdsan: failed to exchange ownership" in Fence::unflatten the moment mpv took over).
            mpv.setOptionString("hwdec", MpvHwdec.choice(DeviceLayout.tv, android.os.Build.VERSION.SDK_INT))
            mpv.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
            mpv.setOptionString("ao", "audiotrack,opensles")
            mpv.setOptionString("audio-set-media-role", "yes")
            mpv.setOptionString("tls-verify", "yes")
            mpv.setOptionString("tls-ca-file", "${app.filesDir.path}/cacert.pem")
            mpv.setOptionString("sub-codepage", "auto:utf-8")
            mpv.setOptionString("sub-use-margins", "yes")
            mpv.setOptionString("cache-on-disk", "no")
            // Stays on the last frame at the end, so the end is reported (and saved) like the main player's.
            mpv.setOptionString("keep-open", "yes")
            mpv.setOptionString("save-position-on-quit", "no")
            mpv.setOptionString("idle", "yes")
            mpv.setOptionString("pause", "yes")
            mpv.setOptionString("msg-level", "all=warn")
            // The player screen sizes the surface to the picture (and to Zoom / Stretch); mpv fills it exactly.
            mpv.setOptionString("keepaspect", "no")
            for ((name, format) in listOf("time-pos" to MPV.mpvFormat.MPV_FORMAT_DOUBLE, "duration" to MPV.mpvFormat.MPV_FORMAT_DOUBLE,
                    "demuxer-cache-time" to MPV.mpvFormat.MPV_FORMAT_DOUBLE, "pause" to MPV.mpvFormat.MPV_FORMAT_FLAG,
                    "paused-for-cache" to MPV.mpvFormat.MPV_FORMAT_FLAG, "seeking" to MPV.mpvFormat.MPV_FORMAT_FLAG,
                    "eof-reached" to MPV.mpvFormat.MPV_FORMAT_FLAG, "dwidth" to MPV.mpvFormat.MPV_FORMAT_INT64,
                    "dheight" to MPV.mpvFormat.MPV_FORMAT_INT64, "track-list" to MPV.mpvFormat.MPV_FORMAT_NONE,
                    "container-fps" to MPV.mpvFormat.MPV_FORMAT_DOUBLE)) mpv.observeProperty(name, format)
            return mpv
        }
    }

    private fun changed() { main.post { invalidateState() } }

    /**
     * mpv decodes every audio format itself (its passthrough output never opened on the onn: playback hung at "getting
     * ready"), without Dolby's dynamic range compression (which made dialogue quiet), with a downmix that keeps the
     * level, and with the default volume boost. Passthrough stays with the main player.
     */
    private fun configureAudio() {
        mpv.setOptionString("audio-spdif", "")
        mpv.setOptionString("ad-lavc-ac3drc", "0")
        mpv.setOptionString("audio-normalize-downmix", "no")
        mpv.setOptionString("volume-gain-max", "30")
        VolumeBoostPreferences(app).defaultDb.takeIf { it > 0 }?.let { setBoost(it) }
    }

    /** The player's Volume boost (dB), as mpv's gain. */
    fun setBoost(db: Int) { mpv.setPropertyDouble("volume-gain", db.toDouble()) }

    /** Subtitle sync (the player's Sync menu or auto sync): mpv's sub-delay and sub-speed follow it. */
    @Volatile private var appliedDelay = Long.MIN_VALUE
    @Volatile private var appliedSpeed = 0.0
    private fun syncSubtitles() {
        val offset = SubtitleSync.offsetMs; val factor = SubtitleSync.factor
        if (offset == appliedDelay && factor == appliedSpeed) return
        appliedDelay = offset; appliedSpeed = factor
        main.post {
            mpv.setPropertyDouble("sub-delay", offset / 1000.0)
            mpv.setPropertyDouble("sub-speed", factor)
        }
    }

    /** Match frame rate "Seamless": asks for the video's rate on the surface where the TV can switch without a blink. */
    private fun applyFrameRate() {
        val target = surface ?: return
        if (frameRate <= 0f || android.os.Build.VERSION.SDK_INT < 30 || FrameRateMatch.mode(app) != FrameRateMatch.SEAMLESS) return
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 31) target.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
            else target.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
        }
        invalidateState()
    }

    /**
     * The viewer's subtitle look (Settings, Subtitles and the player's Style menu): font, size, position, colors, outline,
     * shadow and box, as close to the main player's as mpv draws them. Sizes follow the main player's (5.33% of the
     * picture height at Medium, in mpv's 720-line units).
     */
    fun applySubtitleStyle() {
        val style = SubtitlePreferences(app)
        fun set(name: String, value: String) { mpv.setPropertyString(name, value) }
        fun color(argb: Int) = String.format(Locale.ROOT, "#%08X", argb)
        val captions = app.getSystemService(Context.CAPTIONING_SERVICE) as? android.view.accessibility.CaptioningManager
        set("sub-font-size", String.format(Locale.ROOT, "%.1f", 38.4 * style.sizePercent / 100.0 * (captions?.fontScale ?: 1f)))
        set("sub-bold", if (style.boldText) "yes" else "no")
        subtitleFont(style.font)?.let { set("sub-font", it) }
        set("sub-color", color(style.textColor ?: android.graphics.Color.WHITE))
        val edge = style.edgeColor ?: android.graphics.Color.BLACK
        val (outline, shadow) = when (style.edgeType) {
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE -> 0.0 to 0.0
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE -> 2.5 to 0.0
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW -> 0.0 to 2.0
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_RAISED, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DEPRESSED -> 0.5 to 1.5
            else -> 2.5 to 0.0
        }
        // Both spellings: newer mpv calls the border an outline.
        for (name in listOf("sub-outline-size", "sub-border-size")) set(name, outline.toString())
        for (name in listOf("sub-outline-color", "sub-border-color")) set(name, color(edge))
        set("sub-shadow-offset", shadow.toString())
        set("sub-shadow-color", color(edge))
        val opacity = style.backgroundOpacity
        if (opacity > 0) {
            set("sub-border-style", "background-box")
            set("sub-back-color", color((style.backgroundColor and 0x00FFFFFF) or ((opacity * 255 / 100) shl 24)))
        } else set("sub-border-style", "outline-and-shadow")
        placeSubtitles()
        // Styled (ASS) subtitles take the viewer's look too, keeping their own placement, as the main player does.
        set("sub-ass-override", "yes")
    }

    /** The viewer's subtitle height, or higher while the controls cover it. */
    fun placeSubtitles() {
        val position = SubtitlePreferences(app).positionPercent
        val top = (SubtitlePreferences.limit * 100).toInt()
        val (place, margin) = if (position >= 0) minOf(100 - position, top) to 0 else if (top < 100) top to 0 else 100 to 22
        mpv.setPropertyString("sub-pos", place.toString()); mpv.setPropertyString("sub-margin-y", margin.toString())
    }

    /** The chosen font's family for mpv; its files are copied once from the app's assets to a folder mpv reads. */
    private fun subtitleFont(id: String): String? {
        val family = mapOf("lato" to "Lato", "inter" to "Inter", "arimo" to "Arimo", "open-sans" to "Open Sans", "noto-sans" to "Noto Sans")[id]
            ?: return when (id) { "roboto", "" -> "Roboto"; "mono" -> "monospace"; "serif" -> "serif"; else -> null }
        val folder = java.io.File(app.filesDir, "mpv-fonts").apply { mkdirs() }
        for (weight in listOf("regular", "bold")) {
            val target = java.io.File(folder, "$id-$weight.ttf")
            if (!target.isFile) runCatching { app.assets.open("subtitle-fonts/$id-$weight.ttf").use { input -> target.outputStream().use { input.copyTo(it) } } }
        }
        mpv.setPropertyString("sub-fonts-dir", folder.path)
        return family
    }

    private val commands = Player.Commands.Builder().addAll(
        Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP, Player.COMMAND_RELEASE,
        Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_BACK,
        Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SET_SPEED_AND_PITCH, Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
        Player.COMMAND_GET_TIMELINE, Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS, Player.COMMAND_GET_TRACKS,
        Player.COMMAND_SET_TRACK_SELECTION_PARAMETERS, Player.COMMAND_SET_VIDEO_SURFACE, Player.COMMAND_GET_VOLUME,
        Player.COMMAND_SET_VOLUME, Player.COMMAND_GET_METADATA, Player.COMMAND_GET_AUDIO_ATTRIBUTES).build()

    override fun getState(): State {
        val state = when {
            error != null || !prepared || item == null -> Player.STATE_IDLE
            ended -> Player.STATE_ENDED
            !loaded || waiting || !firstFrame -> Player.STATE_BUFFERING
            else -> Player.STATE_READY
        }
        val builder = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(state)
            .setPlayerError(error)
            // Only while it plays or waits: the player library refuses "loading" when idle or ended (that crashed on exit).
            .setIsLoading((state == Player.STATE_BUFFERING || state == Player.STATE_READY) && (loading || loaded))
            .setPlaybackParameters(PlaybackParameters(playbackSpeed.speed))
            .setTrackSelectionParameters(trackParameters)
            .setVolume(volume)
            .setVideoSize(if (width > 0 && height > 0) VideoSize(width, height) else VideoSize.UNKNOWN)
        // The player screen hides its black shutter on the first picture.
        if (firstFrame && !reportedFirstFrame) { reportedFirstFrame = true; builder.setNewlyRenderedFirstFrame(true) }
        item?.let { media ->
            val data = MediaItemData.Builder("mpv").setMediaItem(media).setIsSeekable(MpvSeekTarget.isSeekable(durationS)).setTracks(tracks)
                .setDurationUs(if (durationS > 0) (durationS * 1_000_000).toLong() else C.TIME_UNSET)
            builder.setPlaylist(listOf(data.build()))
            builder.setContentPositionMs(PositionSupplier { if (loaded) (positionS * 1000).toLong() else opening.targetMs })
            builder.setContentBufferedPositionMs(PositionSupplier { if (loaded) (maxOf(cacheS, positionS) * 1000).toLong() else opening.targetMs })
        }
        return builder.build()
    }

    /** Subtitle files already handed to mpv (add-on and OpenSubtitles ones arrive by re-setting the same item). */
    private val addedSubtitles = HashSet<String>()

    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        val next = mediaItems.getOrNull(maxOf(startIndex, 0))
        val sameFile = next != null && item?.localConfiguration?.uri == next.localConfiguration?.uri
        if (sameFile && next != null) {
            // The same video with subtitles added: give mpv the new files, keep playing.
            item = next
            if (loaded) addSubtitles()
            return Futures.immediateVoidFuture()
        }
        addedSubtitles.clear()
        item = next
        opening.targetMs = startPositionMs.coerceAtLeast(0)
        loaded = false; ended = false; firstFrame = false; reportedFirstFrame = false; started = false
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        if (item == null) return Futures.immediateVoidFuture()
        error = null; prepared = true; loading = true
        if (surface != null && !loaded) load()
        return Futures.immediateVoidFuture()
    }

    /** Loads the file once a surface is there to draw into (mpv's video output needs it from the start). */
    private fun load() {
        // The native engine is shared. Restore both limits for every load, including after a TV file.
        val aheadMiB = if (extendedReadAhead) 80 else 64
        mpv.setOptionString("demuxer-max-bytes", (aheadMiB * 1024 * 1024).toString())
        mpv.setOptionString("demuxer-max-back-bytes", ((96 - aheadMiB) * 1024 * 1024).toString())
        val uri = item?.localConfiguration?.uri?.toString() ?: return
        val startMs = opening.beginLoad()
        setHwdec(MpvHwdec.choice(DeviceLayout.tv, android.os.Build.VERSION.SDK_INT))
        mpv.setOptionString("start", if (startMs > 0) String.format(Locale.US, "+%.3f", startMs / 1000.0) else "none")
        playbackSpeed.applyOnLoad()
        mpv.setPropertyBoolean("pause", !playWhenReady)
        mpv.command("loadfile", uri, "replace")
    }

    /** The shared engine keeps it from video to video. Set while a file plays, mpv opens its decoder again. */
    private fun setHwdec(mode: String) {
        if (mode == hwdec) return
        hwdec = mode
        mpv.setPropertyString("hwdec", mode)
    }
    private var hwdec = ""

    private fun addSubtitles() {
        val configs = item?.localConfiguration?.subtitleConfigurations ?: return
        for (config in configs) {
            val uri = config.uri.toString()
            if (!addedSubtitles.add(uri)) continue
            val title = config.label?.toString() ?: config.language ?: "Subtitles"
            mpv.command("sub-add", uri, "auto", title, config.language ?: "")
        }
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        mpv.setPropertyBoolean("pause", !playWhenReady)
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val target = MpvSeekTarget.clamp(if (positionMs == C.TIME_UNSET) 0L else positionMs, durationS)
        if (loaded) seekLoaded(target) else opening.targetMs = target
        return Futures.immediateVoidFuture()
    }

    private fun seekLoaded(rawTarget: Long) {
        val target = MpvSeekTarget.clamp(rawTarget, durationS)
        ended = false; waiting = true
        positionS = target / 1000.0
        mpv.command("seek", String.format(Locale.US, "%.3f", target / 1000.0), "absolute")
    }

    override fun handleSetPlaybackParameters(playbackParameters: PlaybackParameters): ListenableFuture<*> {
        playbackSpeed.set(playbackParameters.speed)
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVolume(volume: Float, volumeOperationType: Int): ListenableFuture<*> {
        this.volume = volume
        mpv.setPropertyDouble("volume", (volume * 100).toDouble())
        return Futures.immediateVoidFuture()
    }

    /** The app's audio/subtitle menus pick a track (an override) or turn a type off; mpv gets the matching id. */
    override fun handleSetTrackSelectionParameters(trackSelectionParameters: TrackSelectionParameters): ListenableFuture<*> {
        trackParameters = trackSelectionParameters
        // The viewer's preferred languages (Settings → Audio & Subtitles) for mpv's own choice when a file loads.
        trackSelectionParameters.preferredAudioLanguages.takeIf { it.isNotEmpty() }?.let { mpv.setOptionString("alang", it.joinToString(",")) }
        trackSelectionParameters.preferredTextLanguages.takeIf { it.isNotEmpty() }?.let { mpv.setOptionString("slang", it.flatMap { code -> if (code.equals(SubtitlePreferences.BRAZILIAN, true)) listOf(code, "pob", "pt", "por") else listOf(code) }.joinToString(",")) }
        for ((property, type, mpvType) in listOf(Triple("aid", C.TRACK_TYPE_AUDIO, "audio"), Triple("sid", C.TRACK_TYPE_TEXT, "sub"))) {
            // Automatic must write "auto" explicitly: after Off left "no" (or a chosen track id), writing nothing
            // would leave mpv there while the menu says Automatic.
            when (val value = MpvTrackSelection.valueFor(trackSelectionParameters, type, mpvType, mpvTracks)) {
                MpvTrackSelection.Value.Disabled -> mpv.setPropertyString(property, "no")
                MpvTrackSelection.Value.Automatic -> mpv.setPropertyString(property, "auto")
                is MpvTrackSelection.Value.Track -> mpv.setPropertyInt(property, value.mpvId)
                null -> Unit
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetVideoOutput(videoOutput: Any): ListenableFuture<*> {
        when (videoOutput) {
            is SurfaceView -> useHolder(videoOutput.holder)
            is SurfaceHolder -> useHolder(videoOutput)
            is Surface -> attach(videoOutput)
        }
        return Futures.immediateVoidFuture()
    }

    /**
     * Going between the full player and the small one, the new view is set first and the old one cleared after it: only the
     * output in use may be cleared, or the new view loses the picture while the sound goes on.
     */
    override fun handleClearVideoOutput(videoOutput: Any?): ListenableFuture<*> {
        if (!MpvOutput.inUse(videoOutput, holder, surface)) return Futures.immediateVoidFuture()
        holder?.removeCallback(surfaceCallback); holder = null
        detach()
        return Futures.immediateVoidFuture()
    }

    private fun useHolder(next: SurfaceHolder) {
        holder?.removeCallback(surfaceCallback)
        holder = next
        next.addCallback(surfaceCallback)
        next.surface?.takeIf { it.isValid }?.let { ready ->
            // A surface already on screen reports no change, and the shared engine would draw at the last video's size.
            next.surfaceFrame.takeIf { !it.isEmpty }?.let { mpv.setPropertyString("android-surface-size", "${it.width()}x${it.height()}") }
            attach(ready)
        }
    }

    private fun attach(next: Surface) {
        if (surface === next) return
        // mpv keeps drawing on the surface it opened: moving to another one closes its video output first.
        detach()
        surface = next
        // mpv opens its output again and seeks to where it was: its restart event says the picture is there.
        movedView = firstFrame; movedAt = android.os.SystemClock.elapsedRealtime()
        mpv.attachSurface(next)
        mpv.setOptionString("force-window", "yes")
        mpv.setPropertyString("vo", "gpu")
        applyFrameRate()
        if (prepared && !loaded) load()
    }

    private fun detach() {
        if (surface == null) return
        surface = null
        mpv.setPropertyString("vo", "null")
        mpv.setOptionString("force-window", "no")
        mpv.detachSurface()
    }

    override fun handleStop(): ListenableFuture<*> {
        prepared = false; loaded = false; loading = false; started = false
        mpv.command("stop")
        return Futures.immediateVoidFuture()
    }

    override fun handleRelease(): ListenableFuture<*> {
        prepared = false
        holder?.removeCallback(surfaceCallback); holder = null
        runCatching { mpv.removeObserver(observer) }
        runCatching { mpv.command("stop") }
        detach()
        // Kept for the next video (see [Engine]): never closed while the app runs.
        return Futures.immediateVoidFuture()
    }

    /** mpv's track list as ordinary track groups (one track each), with the current ones marked selected. */
    private fun refreshTracks() {
        val count = mpv.getPropertyInt("track-list/count") ?: 0
        val groups = ArrayList<Tracks.Group>()
        // Chapters travel with the first track, as ExoPlayer's do.
        var chapters = (0 until (mpv.getPropertyInt("chapter-list/count") ?: 0)).mapNotNull { index ->
            val at = mpv.getPropertyDouble("chapter-list/$index/time") ?: return@mapNotNull null
            androidx.media3.extractor.metadata.Chapter.Builder().setStartTimeMs((at * 1000).toLong().coerceAtLeast(0))
                .setTitle(mpv.getPropertyString("chapter-list/$index/title")?.takeIf(String::isNotBlank)?.let { androidx.media3.common.Label(null, it) }).build()
        }.takeIf { it.isNotEmpty() }?.let { androidx.media3.common.Metadata(it) }
        mpvTracks.clear()
        for (index in 0 until count) {
            val type = mpv.getPropertyString("track-list/$index/type") ?: continue
            val id = mpv.getPropertyInt("track-list/$index/id") ?: continue
            val codec = mpv.getPropertyString("track-list/$index/codec").orEmpty().lowercase(Locale.ROOT)
            val format = Format.Builder().setId("mpv:$type:$id")
                .setSampleMimeType(mime(type, codec) ?: continue)
                .setCodecs(codec.ifBlank { null })
                .setLanguage(mpv.getPropertyString("track-list/$index/lang"))
                .setLabel(mpv.getPropertyString("track-list/$index/title"))
                .apply {
                    if (type == "audio") mpv.getPropertyInt("track-list/$index/demux-channel-count")?.takeIf { it > 0 }?.let(::setChannelCount)
                    if (type == "video") {
                        val w = mpv.getPropertyInt("track-list/$index/demux-w") ?: 0
                        val h = mpv.getPropertyInt("track-list/$index/demux-h") ?: 0
                        if (w > 0) setWidth(w)
                        if (h > 0) setHeight(h)
                        if (loaded && mpv.getPropertyBoolean("track-list/$index/selected") == true)
                            setHwdec(MpvHwdec.forSize(DeviceLayout.tv, android.os.Build.VERSION.SDK_INT, w, h))
                    }
                    if (mpv.getPropertyBoolean("track-list/$index/default") == true) setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                    if (mpv.getPropertyBoolean("track-list/$index/forced") == true) setSelectionFlags(C.SELECTION_FLAG_FORCED)
                    chapters?.let(::setMetadata); chapters = null
                }.build()
            val group = TrackGroup("mpv-$type-$id", format)
            mpvTracks[group] = type to id
            val selected = mpv.getPropertyBoolean("track-list/$index/selected") == true
            groups += Tracks.Group(group, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(selected))
        }
        tracks = Tracks(groups)
        invalidateState()
    }

    private fun mime(type: String, codec: String): String? = when (type) {
        "video" -> when (codec) {
            "h264" -> MimeTypes.VIDEO_H264; "hevc" -> MimeTypes.VIDEO_H265; "av1" -> MimeTypes.VIDEO_AV1; "vp9" -> MimeTypes.VIDEO_VP9
            "vp8" -> MimeTypes.VIDEO_VP8; "mpeg2video" -> MimeTypes.VIDEO_MPEG2; "mpeg4" -> MimeTypes.VIDEO_MP4V; "vc1" -> MimeTypes.VIDEO_VC1
            else -> "video/x-mpv-$codec"
        }
        "audio" -> when (codec) {
            "aac" -> MimeTypes.AUDIO_AAC; "ac3" -> MimeTypes.AUDIO_AC3; "eac3" -> MimeTypes.AUDIO_E_AC3; "dts" -> MimeTypes.AUDIO_DTS
            "truehd" -> MimeTypes.AUDIO_TRUEHD; "opus" -> MimeTypes.AUDIO_OPUS; "flac" -> MimeTypes.AUDIO_FLAC; "mp3" -> MimeTypes.AUDIO_MPEG
            "vorbis" -> MimeTypes.AUDIO_VORBIS; "pcm_s16le", "pcm_s24le" -> MimeTypes.AUDIO_RAW
            else -> "audio/x-mpv-$codec"
        }
        "sub" -> when (codec) {
            "subrip" -> MimeTypes.APPLICATION_SUBRIP; "ass", "ssa" -> MimeTypes.TEXT_SSA; "webvtt" -> MimeTypes.TEXT_VTT
            "hdmv_pgs_subtitle" -> MimeTypes.APPLICATION_PGS; "dvd_subtitle" -> MimeTypes.APPLICATION_VOBSUB; "mov_text" -> MimeTypes.APPLICATION_TX3G
            else -> "text/x-mpv-$codec"
        }
        else -> null
    }
}

/**
 * What to write to mpv's aid/sid for one track type: "no" when disabled, "auto" for Automatic (no override), or the
 * chosen mpv track id. Null when an override names a track mpv has not offered, so the current selection stays.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal object MpvTrackSelection {
    sealed interface Value {
        object Disabled : Value
        object Automatic : Value
        data class Track(val mpvId: Int) : Value
    }

    fun valueFor(
        parameters: TrackSelectionParameters,
        type: Int,
        mpvType: String,
        mpvTracks: Map<TrackGroup, Pair<String, Int>>,
    ): Value? {
        if (type in parameters.disabledTrackTypes) return Value.Disabled
        val typeOverrides = parameters.overrides.values.filter { it.type == type }
        if (typeOverrides.isEmpty()) return Value.Automatic
        val chosen = typeOverrides.firstOrNull { mpvTracks[it.mediaTrackGroup]?.first == mpvType } ?: return null
        return mpvTracks[chosen.mediaTrackGroup]?.second?.let { Value.Track(it) }
    }
}

/** Live and unknown-duration items are not seekable; a known duration bounds every seek to the file end. */
internal object MpvSeekTarget {
    fun isSeekable(durationS: Double): Boolean = durationS > 0 && durationS.isFinite()

    fun clamp(targetMs: Long, durationS: Double): Long {
        val atLeastZero = targetMs.coerceAtLeast(0)
        if (!isSeekable(durationS)) return atLeastZero
        return atLeastZero.coerceAtMost((durationS * 1000).toLong())
    }
}

/** loadfile already received its start option. Apply only a newer seek once the file opens. */
internal class MpvOpeningPosition {
    var targetMs = 0L
    private var sentMs: Long? = null

    fun beginLoad(): Long = targetMs.also { sentMs = it }

    fun takePendingSeek(): Long? {
        val sent = sentMs ?: return null
        sentMs = null
        return targetMs.takeIf { it != sent }
    }
}

internal object MpvOutput {
    /** Whether [cleared] (null: any) is what mpv draws on now. */
    fun inUse(cleared: Any?, holder: SurfaceHolder?, surface: Surface?): Boolean = when (cleared) {
        null -> true
        is SurfaceView -> cleared.holder === holder
        is SurfaceHolder -> cleared === holder
        else -> cleared === surface
    }
}
