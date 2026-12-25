package dev.pov.tv

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.images.WebImage
import dev.pov.tv.data.Easynews
import dev.pov.tv.data.MediaFlowProxy
import dev.pov.tv.data.SecureStore
import dev.pov.tv.data.UsenetLinks
import dev.pov.tv.data.UsenetSearch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Casting from the phone app to a Chromecast or Google TV, with the standard media receiver every such device has.
 *
 * While a device is connected, anything the viewer plays goes to the TV instead of the phone's player. Links the TV can
 * open by itself (debrid, plain https, MediaFlow Proxy) are handed over as they are; Usenet, Easynews and links that
 * need request headers are served from this phone on the home network ([ExternalPlayer.serveForCast]). Progress comes
 * from the position the TV reports, for Continue Watching and the trackers ([CastProgress]).
 */
internal object Casting {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private var cast: CastContext? = null
    private var app: Context? = null
    private var progress: CastProgress? = null
    /** The address the current video was loaded from: status for anything else (an older video) is ignored. */
    private var loaded: String? = null
    /** True while this phone serves the current video to the TV (stopped with it). */
    private var serving = false
    private var client: RemoteMediaClient? = null
    private const val WARM_BYTES = 4 * 1024 * 1024
    private const val PROGRESS_MS = 5_000L

    /** Sets Cast up once (main thread). Phones without Google Play services simply get no Cast button. */
    fun init(context: Context) {
        if (cast != null) return
        app = context.applicationContext
        if (GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) != ConnectionResult.SUCCESS) return
        cast = try {
            @Suppress("DEPRECATION") CastContext.getSharedInstance(context.applicationContext)
        } catch (_: Exception) { null } ?: return
        cast?.sessionManager?.addSessionManagerListener(sessions, CastSession::class.java)
        cast?.sessionManager?.currentCastSession?.let(::attach)
    }

    fun available(): Boolean = cast != null
    private fun session(): CastSession? = cast?.sessionManager?.currentCastSession?.takeIf { it.isConnected }
    fun connected(): Boolean = session() != null
    fun deviceName(): String? = session()?.castDevice?.friendlyName
    fun nowPlaying(): String? = session()?.remoteMediaClient?.mediaInfo?.metadata?.getString(MediaMetadata.KEY_TITLE)
    fun paused(): Boolean = session()?.remoteMediaClient?.isPaused == true
    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }
    private fun changed() { main.post { listeners.forEach { it() } } }

    private val selector by lazy {
        MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()
    }

    /** Looks for Cast devices on the network until closed; [onChange] gets (route id, name) pairs on the main thread. */
    fun scan(context: Context, onChange: (List<Pair<String, String>>) -> Unit): AutoCloseable {
        val router = MediaRouter.getInstance(context.applicationContext)
        fun report() = onChange(router.routes.filter { !it.isDefault && !it.isBluetooth && it.isEnabled && it.matchesSelector(selector) }
            .map { it.id to it.name.toString() }.distinctBy { it.first }.sortedBy { it.second.lowercase() })
        val callback = object : MediaRouter.Callback() {
            override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = report()
            override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = report()
            override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = report()
        }
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        report()
        return AutoCloseable { router.removeCallback(callback) }
    }

    /** Connects to the device picked from [scan]; the Cast framework starts the session. */
    fun connect(context: Context, id: String) {
        val router = MediaRouter.getInstance(context.applicationContext)
        router.routes.firstOrNull { it.id == id }?.let(router::selectRoute)
    }

    fun disconnect() { cast?.sessionManager?.endCurrentSession(true) }
    fun togglePause() { session()?.remoteMediaClient?.togglePlayback() }
    fun stopVideo() { session()?.remoteMediaClient?.stop() }
    /** Jumps [deltaMs] forward (or back, negative) from where the TV is. */
    fun seekBy(deltaMs: Long) {
        val remote = session()?.remoteMediaClient ?: return
        val target = (remote.approximateStreamPosition + deltaMs).coerceIn(0, remote.streamDuration.takeIf { it > 0 } ?: Long.MAX_VALUE)
        remote.seek(com.google.android.gms.cast.MediaSeekOptions.Builder().setPosition(target).build())
    }
    fun positionMs(): Long = session()?.remoteMediaClient?.approximateStreamPosition ?: 0L
    fun seekTo(positionMs: Long) {
        session()?.remoteMediaClient?.seek(com.google.android.gms.cast.MediaSeekOptions.Builder().setPosition(positionMs.coerceAtLeast(0)).build())
    }
    /** Playback speed on the TV (1.0 = normal). */
    fun speed(): Double = session()?.remoteMediaClient?.mediaStatus?.playbackRate?.takeIf { it > 0 } ?: 1.0
    fun setSpeed(rate: Double) { session()?.remoteMediaClient?.setPlaybackRate(rate.coerceIn(0.5, 2.0)) }
    /** Whether the TV's Cast player changes speed (many Google TV devices ignore it). */
    fun supportsSpeed(): Boolean = session()?.remoteMediaClient?.mediaStatus?.isMediaCommandSupported(MediaStatus.COMMAND_PLAYBACK_RATE) == true
    /** Whether the device takes volume from Cast; Google TV devices usually have fixed volume (their own remote sets it). */
    fun supportsVolume(): Boolean = app?.let { context ->
        runCatching { MediaRouter.getInstance(context).selectedRoute.volumeHandling == MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE }.getOrDefault(false)
    } == true
    /** The Cast device's volume, 0.0 to 1.0. */
    fun volume(): Double = session()?.volume ?: 0.0
    fun setVolume(level: Double) { runCatching { session()?.setVolume(level.coerceIn(0.0, 1.0)) } }
    /** A switchable track on the TV: its Cast id, a name for the menu, and whether it is on now. */
    data class Track(val id: Long, val label: String, val active: Boolean)

    /** The audio ("audio") or subtitle ("text") tracks of what plays now, as the TV lists them. */
    fun tracks(kind: String): List<Track> {
        val remote = session()?.remoteMediaClient ?: return emptyList()
        val type = if (kind == "audio") com.google.android.gms.cast.MediaTrack.TYPE_AUDIO else com.google.android.gms.cast.MediaTrack.TYPE_TEXT
        val active = remote.mediaStatus?.activeTrackIds?.toSet().orEmpty()
        return remote.mediaInfo?.mediaTracks.orEmpty().filter { it.type == type }.mapIndexed { index, track ->
            val language = track.language?.takeIf { it.isNotBlank() }?.let { java.util.Locale.forLanguageTag(it).displayLanguage.ifBlank { it } }
            Track(track.id, track.name?.takeIf { it.isNotBlank() } ?: language ?: "${index + 1}", track.id in active)
        }
    }

    /** Switches to track [id] of [kind] ("audio" or "text"); null [id] turns subtitles off. Other kinds stay as they are. */
    fun selectTrack(kind: String, id: Long?) {
        val remote = session()?.remoteMediaClient ?: return
        val type = if (kind == "audio") com.google.android.gms.cast.MediaTrack.TYPE_AUDIO else com.google.android.gms.cast.MediaTrack.TYPE_TEXT
        val ofKind = remote.mediaInfo?.mediaTracks.orEmpty().filter { it.type == type }.map { it.id }.toSet()
        val keep = remote.mediaStatus?.activeTrackIds?.filter { it !in ofKind }.orEmpty()
        remote.setActiveMediaTracks((keep + listOfNotNull(id)).toLongArray())
        // The viewer chose: the automatic audio pick no longer applies to this video.
        if (kind == "audio") audioPending = false
    }
    fun durationMs(): Long = session()?.remoteMediaClient?.streamDuration ?: 0L

    /**
     * Plays [request] on the connected device. False when none is connected (the caller plays it on the phone).
     * [status] shows the wait (a line and the share read, -1 while connecting; "" when done), [cancelled] is Back,
     * [failed] says why it couldn't start. Main thread.
     */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    fun play(activity: Activity, request: CastRequest, status: (String, Int) -> Unit, cancelled: () -> Boolean,
             failed: (Exception) -> Unit): Boolean {
        val remote = session()?.remoteMediaClient ?: return false
        val context = activity.applicationContext
        val store = SecureStore(context)
        val routed = if (request.converted) MediaFlowProxy.Route(request.url, emptyMap(), false) else MediaFlowProxy(store).route(request.url, request.headers, PlaybackDebrid.normalize(request.debridService),
            MediaFlowProxy.Origin.decode(request.origin))
        val name = request.mediaName.substringBefore(" · ").lineSequence().first().trim().ifBlank { request.title }
        // The TV can open plain links itself; everything that needs this phone's logins or headers is served from here.
        val direct = routed.headers.isEmpty() && !UsenetLinks.isNzb(routed.url) && !Easynews.isHost(routed.url)
        // The next converted video may use the same torrent; one it doesn't use was taken out when its own was added.
        if (request.converted) converted = false
        endCurrent()
        converted = request.converted
        // Subtitles are served from this phone too (the TV reads WebVTT only, from servers that allow it): Wi-Fi needed.
        val host = ExternalPlayer.lanAddress(context)
        if (!direct && host == null) { failed(IllegalStateException(activity.getString(R.string.t_cast_needs_wifi))); return true }
        status(activity.getString(if (UsenetLinks.isNzb(request.url)) R.string.t_connecting_to_your_news_provider else R.string.t_opening_the_stream), -1)
        val served = if (direct) { ExternalPlayer.stop(context); null } else try { ExternalPlayer.serveForCast(context, routed.url, routed.headers, name, host!!) }
            catch (error: Exception) { failed(error); return true }
        serving = served != null
        val subtitleLanguage = CastSubtitles.language(context)
        Thread({
            // Subtitles are fetched and converted while the stream's start is read (so the TV's first requests are answered at once).
            val subtitles = java.util.concurrent.FutureTask {
                if (host == null) emptyList() else runCatching { CastSubtitles.prepare(request.subtitles, request.identity, subtitleLanguage, name) }.getOrDefault(emptyList())
            }.also { Thread(it, "cast-subtitles-fetch").start() }
            val error = try {
                served?.warm(WARM_BYTES) { percent -> activity.runOnUiThread { if (!cancelled()) status(activity.getString(R.string.t_opening_the_stream), percent) } }
                null
            } catch (error: Exception) { error }
            val tracks = runCatching { subtitles.get(SUBTITLE_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())
            activity.runOnUiThread {
                if (cancelled() || activity.isFinishing || activity.isDestroyed) { stopServing(); return@runOnUiThread }
                if (error != null) { stopServing(); failed(error); return@runOnUiThread }
                load(activity, remote, request, served?.address ?: routed.url, name, tracks, host, subtitleLanguage, status, cancelled, failed)
            }
        }, "cast-prepare").start()
        return true
    }

    private const val SUBTITLE_WAIT_MS = 8_000L
    private var subtitleServer: CastSubtitles.Server? = null
    /** Set after a load until the TV has listed the file's audio tracks: then the viewer's audio language is picked. */
    private var audioPending = false
    private var audioWanted: List<String> = emptyList()

    /** The viewer's caption look (Settings → Subtitles) for the TV's own subtitle renderer. */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun textStyle(context: Context): com.google.android.gms.cast.TextTrackStyle {
        val prefs = SubtitlePreferences(context)
        val style = com.google.android.gms.cast.TextTrackStyle()
        style.fontScale = prefs.sizePercent / 100f
        style.fontGenericFamily = com.google.android.gms.cast.TextTrackStyle.FONT_FAMILY_SANS_SERIF
        style.fontStyle = if (prefs.boldText) com.google.android.gms.cast.TextTrackStyle.FONT_STYLE_BOLD else com.google.android.gms.cast.TextTrackStyle.FONT_STYLE_NORMAL
        style.foregroundColor = prefs.textColor ?: android.graphics.Color.WHITE
        style.edgeColor = prefs.edgeColor ?: android.graphics.Color.BLACK
        style.edgeType = when (prefs.edgeType) {
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE -> com.google.android.gms.cast.TextTrackStyle.EDGE_TYPE_OUTLINE
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW -> com.google.android.gms.cast.TextTrackStyle.EDGE_TYPE_DROP_SHADOW
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_RAISED -> com.google.android.gms.cast.TextTrackStyle.EDGE_TYPE_RAISED
            androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DEPRESSED -> com.google.android.gms.cast.TextTrackStyle.EDGE_TYPE_DEPRESSED
            else -> com.google.android.gms.cast.TextTrackStyle.EDGE_TYPE_NONE
        }
        val opacity = prefs.backgroundOpacity
        style.backgroundColor = if (opacity > 0) (prefs.backgroundColor and 0x00FFFFFF) or ((opacity * 255 / 100) shl 24) else android.graphics.Color.TRANSPARENT
        style.windowType = com.google.android.gms.cast.TextTrackStyle.WINDOW_TYPE_NONE
        return style
    }

    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun load(activity: Activity, remote: RemoteMediaClient, request: CastRequest, address: String, name: String,
                     subtitles: List<CastSubtitles.Track>, host: String?, subtitleLanguage: String,
                     status: (String, Int) -> Unit, cancelled: () -> Boolean, failed: (Exception) -> Unit) {
        if (cancelled()) { stopServing(); return }
        val identity = request.identity
        subtitleServer?.close(); subtitleServer = null
        val server = if (subtitles.isNotEmpty() && host != null) runCatching { CastSubtitles.Server(host, subtitles) }.getOrNull() else null
        subtitleServer = server
        val textTracks = if (server == null) emptyList() else subtitles.mapIndexed { index, track ->
            com.google.android.gms.cast.MediaTrack.Builder(index + 1L, com.google.android.gms.cast.MediaTrack.TYPE_TEXT)
                .setSubtype(com.google.android.gms.cast.MediaTrack.SUBTYPE_SUBTITLES)
                .setContentId(server.address(index)).setContentType("text/vtt")
                .setLanguage(track.language).setName(track.label).build()
        }
        // The viewer's subtitle language is switched on; none when it is "automatic" or off.
        val wanted = dev.pov.tv.data.ExternalSubtitles.iso3(subtitleLanguage)
        val activeText = if (subtitleLanguage.length == 2) textTracks.firstOrNull { dev.pov.tv.data.ExternalSubtitles.iso3(it.language.orEmpty()) == wanted }?.id else null
        val audio = AudioPreferences(activity)
        audioWanted = listOf(audio.language, audio.secondLanguage, "en").filter { it.isNotBlank() }.distinct()
        audioPending = audioWanted.isNotEmpty()
        val metadata = MediaMetadata(if (identity?.type == "series") MediaMetadata.MEDIA_TYPE_TV_SHOW else MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, request.title)
            if (identity?.type == "series" && identity.episode > 0) {
                putInt(MediaMetadata.KEY_SEASON_NUMBER, identity.season); putInt(MediaMetadata.KEY_EPISODE_NUMBER, identity.episode)
            }
            request.posterUrl.takeIf { it.startsWith("https://") }?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val info = MediaInfo.Builder(address).setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(if (request.converted) "application/x-mpegurl" else CastRequest.contentType(name, address)).setMetadata(metadata)
            .setMediaTracks(textTracks).setTextTrackStyle(textStyle(activity)).build()
        val context = activity.applicationContext
        val history = PlaybackStore(context)
        val scrobbles = TrackerScrobbles(context)
        val tracked = identity?.takeUnless(UsenetSearch::isNameSearch)
        progress = CastProgress(
            save = { position, duration -> worker.execute {
                if (request.key.isNotBlank() && !UsenetSearch.isNameSearch(identity)) runCatching { history.save(request.key, request.title, identity, position, duration) }
            } },
            scrobble = { action, percent -> worker.execute { tracked?.let { scrobbles.send(it, action, percent, "cast") } } },
            begin = { worker.execute {
                if (!UsenetSearch.isNameSearch(identity)) runCatching { history.show(request.key, identity) }
                tracked?.let(scrobbles::allow)
            } })
        loaded = address
        attachClient(remote)
        val load = MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).setCurrentTime(request.resumeMs.coerceAtLeast(0))
            .apply { activeText?.let { setActiveTrackIds(longArrayOf(it)) } }.build()
        remote.load(load).setResultCallback { result ->
            if (result.status.isSuccess) { status("", 100); changed() }
            else { progress = null; loaded = null; stopServing(); failed(IllegalStateException(activity.getString(R.string.t_cast_tv_could_not_play))) }
        }
    }

    private val mediaCallback = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() { pickAudio(); report(); changed() }
        override fun onMetadataUpdated() { pickAudio() }
    }
    private val progressListener = RemoteMediaClient.ProgressListener { _, _ -> report(); changed() }

    /**
     * The viewer's audio language (then the second one, then English), once the TV lists the file's audio tracks.
     * Receivers list them for most MP4, HLS and DASH files; for others the file's default track plays.
     */
    private fun pickAudio() {
        if (!audioPending) return
        val remote = client ?: return
        val info = remote.mediaInfo?.takeIf { it.contentId == loaded } ?: return
        val tracks = info.mediaTracks.orEmpty().filter { it.type == com.google.android.gms.cast.MediaTrack.TYPE_AUDIO }
        if (tracks.isEmpty()) {
            // Playing without any listed: this file's audio can't be switched from here.
            if (remote.playerState == MediaStatus.PLAYER_STATE_PLAYING) audioPending = false
            return
        }
        audioPending = false
        val chosen = audioWanted.firstNotNullOfOrNull { code ->
            val wanted = dev.pov.tv.data.ExternalSubtitles.iso3(code)
            tracks.firstOrNull { dev.pov.tv.data.ExternalSubtitles.iso3(it.language.orEmpty()) == wanted }
        } ?: return
        val active = remote.mediaStatus?.activeTrackIds?.toList().orEmpty()
        if (chosen.id in active) return
        val others = active.filter { id -> tracks.none { it.id == id } }
        remote.setActiveMediaTracks((others + chosen.id).toLongArray())
    }

    private fun attachClient(remote: RemoteMediaClient) {
        if (client === remote) return
        client?.unregisterCallback(mediaCallback); client?.removeProgressListener(progressListener)
        client = remote
        remote.registerCallback(mediaCallback)
        remote.addProgressListener(progressListener, PROGRESS_MS)
    }

    /** Feeds the TV's latest state to this video's progress. */
    private fun report() {
        val remote = client ?: return
        val tracked = progress ?: return
        if (loaded == null || remote.mediaInfo?.contentId != loaded) {
            // Another video took over on the TV (another phone, its own app): this one is over.
            if (remote.mediaInfo != null && remote.mediaInfo?.contentId != loaded && remote.playerState != MediaStatus.PLAYER_STATE_IDLE) endCurrent()
            return
        }
        val position = remote.approximateStreamPosition
        val duration = remote.streamDuration
        when (remote.playerState) {
            MediaStatus.PLAYER_STATE_PLAYING -> tracked.update(CastProgress.State.PLAYING, position, duration)
            MediaStatus.PLAYER_STATE_PAUSED -> tracked.update(CastProgress.State.PAUSED, position, duration)
            MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> tracked.update(CastProgress.State.BUFFERING, position, duration)
            MediaStatus.PLAYER_STATE_IDLE -> when (remote.idleReason) {
                MediaStatus.IDLE_REASON_FINISHED -> { tracked.update(CastProgress.State.ENDED, position, duration); progress = null; stopServing() }
                MediaStatus.IDLE_REASON_ERROR -> {
                    endCurrent()
                    app?.let { context -> main.post { android.widget.Toast.makeText(context, context.getString(R.string.t_cast_tv_could_not_play), android.widget.Toast.LENGTH_LONG).show() } }
                }
                MediaStatus.IDLE_REASON_CANCELED, MediaStatus.IDLE_REASON_INTERRUPTED -> endCurrent()
                else -> Unit
            }
        }
    }

    /** The current video is over (stopped, replaced, disconnected): final progress, and the phone stops serving it. */
    /** The current video is TorBox's converted one: the torrent kept for it leaves the library when it ends. */
    private var converted = false

    private fun endCurrent() {
        if (converted) app?.let { context -> converted = false; worker.execute { runCatching { dev.pov.tv.data.TorBoxApi(SecureStore(context)).removeConverted() } } }
        progress?.finish(); progress = null; loaded = null
        stopServing()
    }

    private fun stopServing() {
        subtitleServer?.close(); subtitleServer = null; audioPending = false
        if (!serving) return
        serving = false
        app?.let { ExternalPlayer.stop(it) }
    }

    private fun attach(session: CastSession) { session.remoteMediaClient?.let(::attachClient); changed() }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) = attach(session)
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = attach(session)
        override fun onSessionEnded(session: CastSession, error: Int) {
            endCurrent()
            client?.unregisterCallback(mediaCallback); client?.removeProgressListener(progressListener); client = null
            changed()
        }
        override fun onSessionSuspended(session: CastSession, reason: Int) = changed()
        override fun onSessionStarting(session: CastSession) = changed()
        override fun onSessionStartFailed(session: CastSession, error: Int) = changed()
        override fun onSessionEnding(session: CastSession) = Unit
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumeFailed(session: CastSession, error: Int) = changed()
    }
}
