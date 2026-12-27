package dev.pov.tv

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.media3.datasource.DefaultHttpDataSource
import dev.pov.tv.data.Easynews
import dev.pov.tv.data.MediaFlowProxy
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SecureStore
import dev.pov.tv.data.StreamSubtitle

/**
 * Play with (Settings → Playback): the built-in player, or another app on this device such as Kodi, Dune HD Media
 * Center or VLC. Those players bring their own video pipeline (Dolby Vision Profile 7 on Amlogic boxes, their own
 * audio passthrough), which Android's MediaCodec doesn't offer apps.
 *
 * Every link is served to the other app from this device by [LocalStreamServer], plain debrid links too: that is how
 * Nabrio knows where the other app is in the video (the byte it reads, against the video's length from its header),
 * for Continue Watching and Trakt/Simkl. Usenet (news providers, RAR, 7z), Easynews (saved login), MediaFlow Proxy and
 * links that need request headers work the same way, without any login in the address the other app gets.
 *
 * Players that close at the end and report where they stopped (MX Player, Just Player, VLC) return straight to Nabrio
 * with the exact position. Kodi and Dune HD Media Center stay open; when they stop reading for a few seconds the video
 * has stopped, so progress is saved and Nabrio comes back to the front (Android allows that only with "Display over
 * other apps").
 */
internal object ExternalPlayer {
    /** A link was handed to another app's player and Nabrio hasn't come back yet: IPTV file reads wait meanwhile. */
    @Volatile var handedOver = false

    const val BUILT_IN = ""
    const val ASK = "ask"
    const val REQUEST = 704
    private const val VLC = "org.videolan.vlc"
    private const val PREFS = "pov_player"
    private const val KEY = "external_player"

    /** [BUILT_IN], [ASK] or the package name of the chosen app. */
    fun choice(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, BUILT_IN).orEmpty()
    fun set(context: Context, value: String) { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, value).apply() }
    fun enabled(context: Context): Boolean = choice(context) != BUILT_IN

    /** Apps on this device that open a video address, by label (Nabrio itself left out). */
    fun players(context: Context): List<Pair<String, String>> {
        val probe = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("http://127.0.0.1/video.mkv"), "video/*")
        val pm = context.packageManager
        val found = runCatching {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrDefault(emptyList())
        return found.map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != context.packageName }.distinctBy { it.first }.sortedBy { it.second.lowercase() }
    }

    fun label(context: Context, value: String = choice(context)): String = when (value) {
        BUILT_IN -> context.getString(R.string.t_built_in_player)
        ASK -> context.getString(R.string.t_ask_each_time)
        else -> players(context).firstOrNull { it.first == value }?.second ?: value
    }

    /** True when Android lets Nabrio come back to the front by itself after another app stops playing. */
    fun canReturn(context: Context): Boolean = Build.VERSION.SDK_INT < 29 || android.provider.Settings.canDrawOverlays(context)

    /** Opens Android's "Display over other apps" page for Nabrio; false when this device has no such page. */
    fun openReturnSettings(activity: Activity): Boolean = runCatching {
        activity.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${activity.packageName}")))
    }.isSuccess

    private var server: LocalStreamServer? = null
    @Volatile private var tracked: ExternalProgress? = null
    /** Set from MainActivity's onResume/onPause: Nabrio is on screen. */
    @Volatile var appVisible = false
    /** A video in another app ended since Nabrio was last on screen: its rows need refreshing. */
    @Volatile var endedUnseen = false

    /**
     * Opens [url] in the chosen app. Returns false (and the caller plays it in the built-in player) when there is no
     * chosen app any more. Called on the main thread.
     */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    fun launch(activity: Activity, url: String, headers: Map<String, String>, title: String, mediaName: String, resumeMs: Long,
               debridService: String?, origin: String, subtitles: List<StreamSubtitle> = emptyList(),
               key: String = "", identity: PlaybackIdentity? = null, runtimeMs: Long? = null,
               status: (String, Int) -> Unit = { _, _ -> }, cancelled: () -> Boolean = { false }, failed: (Exception) -> Unit = {}): Boolean {
        val chosen = choice(activity)
        if (chosen == BUILT_IN) return false
        if (chosen != ASK && players(activity).none { it.first == chosen }) return false
        val store = SecureStore(activity.applicationContext)
        val routed = MediaFlowProxy(store).route(url, headers, PlaybackDebrid.normalize(debridService), MediaFlowProxy.Origin.decode(origin))
        // The release's own name (the link list joins it with its details line): other players show it as the title.
        val name = mediaName.substringBefore(" · ").lineSequence().first().trim().ifBlank { title }
        finishTracking(activity)
        val served = serve(activity, store, routed.url, routed.headers, name)
        // Only Kodi's reading pause means it stopped (and its remote control confirms it). Other players (Vimu, VLC, MX,
        // Just Player) read far ahead and pause reading whenever their buffer is full; taking that as a stop marked
        // episodes watched and pulled Nabrio to the front mid-episode. They report where they stopped when they close.
        tracked = ExternalProgress(activity.applicationContext, served, key, title, identity, runtimeMs,
            readPauseMeansStop = chosen == KodiResume.PACKAGE)
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(served.address), LocalStreamServer.contentType(LocalStreamServer.safeName(name)))
            .putExtra("title", title).putExtra(Intent.EXTRA_TITLE, title)
            .putExtra("return_result", true).putExtra("from_start", resumeMs <= 0)
        // Where to start: MX Player and Just Player read "position" as a whole number of ms, VLC as a long; Kodi takes
        // none from other apps and is sought through its remote control instead ([KodiResume]).
        if (chosen == VLC) view.putExtra("position", resumeMs.coerceAtLeast(0))
        else view.putExtra("position", resumeMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
        addSubtitles(view, orderSubtitles(subtitles, SubtitlePreferences(activity).language))
        if (chosen != ASK) view.setPackage(chosen)
        // The stream is opened (and its start read) first, so the other app's first request is answered at once; then
        // the app opens. [status] shows the wait, [cancelled] (Back) stops it, [failed] says why it couldn't open.
        // [status] gets a line and the share read (-1 while connecting, before the first bytes).
        status(activity.getString(if (dev.pov.tv.data.UsenetLinks.isNzb(url)) R.string.t_connecting_to_your_news_provider
            else R.string.t_opening_the_stream), -1)
        Thread({
            val error = try {
                served.warm(WARM_BYTES) { percent ->
                    activity.runOnUiThread { if (!cancelled()) status(activity.getString(R.string.t_opening_the_stream), percent) }
                }
                runCatching { served.durationMs() }; null
            } catch (error: Exception) { error }
            activity.runOnUiThread {
                if (cancelled() || activity.isFinishing || activity.isDestroyed) { stop(activity); return@runOnUiThread }
                if (error != null) { stop(activity); failed(error); return@runOnUiThread }
                try {
                    // For a result, in Nabrio's own task: a player that closes at the end lands back on this page.
                    launchedAt = SystemClock.elapsedRealtime()
                    handedOver = true; dev.pov.tv.data.IptvReads.playing = true
                    @Suppress("DEPRECATION")
                    activity.startActivityForResult(if (chosen == ASK) Intent.createChooser(view, activity.getString(R.string.t_play_with)) else view, REQUEST)
                    status("", 100)
                    if (chosen == KodiResume.PACKAGE) {
                        KodiResume.start(activity, served, resumeMs)
                        // Stop in Kodi brings the viewer back to this page.
                        KodiResume.watchStop(activity, generation = { tracked?.let { server === served } ?: false }) {
                            tick(activity.applicationContext); bringBack(activity.applicationContext)
                        }
                    }
                } catch (launch: Exception) {
                    // Nothing was handed over after all: IPTV file reads may run again.
                    handedOver = false; dev.pov.tv.data.IptvReads.playing = InAppPlaybackSession.hasSource
                    stop(activity); failed(launch)
                }
            }
        }, "external-warm").start()
        return true
    }

    /** When the other app was opened: Kodi and Dune open in their own task, and Android reports them "closed" at once. */
    @Volatile private var launchedAt = 0L
    private const val WARM_BYTES = 4 * 1024 * 1024

    /**
     * The other app closed and came back to Nabrio. MX Player and Just Player send "position"/"duration" (and
     * "end_by"), VLC "extra_position"/"extra_duration": exact values beat the estimate from the bytes read.
     */
    fun returned(context: Context, data: Intent?) {
        val progress = tracked ?: return
        // An answer within seconds and without a position is Android's for an app that opened in its own task (Kodi,
        // Dune), not the end of the video: tracking carries on from the bytes it reads.
        val reported = data?.extras?.let { it.containsKey("position") || it.containsKey("extra_position") } == true
        if (!reported && SystemClock.elapsedRealtime() - launchedAt < INSTANT_RESULT_MS) return
        fun number(vararg names: String): Long? = names.firstNotNullOfOrNull { name ->
            data?.extras?.get(name)?.let { (it as? Number)?.toLong() }
        }
        val duration = number("duration", "extra_duration")?.takeIf { it > 0 }
        val position = if (data?.getStringExtra("end_by") == "playback_completion") duration
            else number("position", "extra_position")?.takeIf { it >= 0 }
        progress.finish(position, duration)
        endedUnseen = true
    }

    /** Called every few seconds by [ExternalStreamService]: saves progress and notices the other app stopping. */
    internal fun tick(context: Context) {
        val progress = tracked ?: return
        if (progress.tick() && !appVisible) bringBack(context)
    }

    private fun bringBack(context: Context) {
        endedUnseen = true
        if (!canReturn(context)) return
        runCatching {
            context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    /**
     * Subtitles from the viewer's add-ons, the chosen subtitle language first ("" and "off" keep the add-ons' order;
     * "off" sends none). Subtitles inside the video file need nothing: every player shows those itself.
     */
    fun orderSubtitles(subtitles: List<StreamSubtitle>, language: String): List<StreamSubtitle> {
        if (SubtitlePreferences.noFullSubtitles(language)) return emptyList()
        val usable = subtitles.filter { Uri.parse(it.url).scheme in setOf("http", "https") }.distinctBy { it.url }.take(MAX_SUBTITLES)
        if (language.isEmpty()) return usable
        fun matches(code: String) = code.isNotBlank() && (code.equals(language, true) ||
            runCatching { java.util.Locale(code).isO3Language.equals(java.util.Locale(language).isO3Language, true) }.getOrDefault(false))
        if (language == "pt" || language == SubtitlePreferences.BRAZILIAN) {
            fun code(it: StreamSubtitle) = dev.pov.tv.data.ExternalSubtitles.variant(language, it.language)
            val (portuguese, others) = usable.partition { dev.pov.tv.data.ExternalSubtitles.iso3(it.language) == "por" }
            return portuguese.sortedByDescending { code(it) == language } + others
        }
        return usable.filter { matches(it.language) } + usable.filterNot { matches(it.language) }
    }

    /**
     * The extras other players read: MX Player and Just Player take a list ("subs", the first switched on), VLC one
     * ("subtitles_location"). Kodi and Dune HD Media Center take none from other apps; they find subtitles themselves.
     */
    private fun addSubtitles(view: Intent, subtitles: List<StreamSubtitle>) {
        if (subtitles.isEmpty()) return
        val uris = subtitles.map { Uri.parse(it.url) }
        view.putExtra("subs", uris.toTypedArray<android.os.Parcelable>())
            .putExtra("subs.name", subtitles.map { listOf(it.language, it.source).filter(String::isNotBlank).joinToString(" · ").ifBlank { "Subtitles" } }.toTypedArray())
            .putExtra("subs.enable", arrayOf<android.os.Parcelable>(uris.first()))
            .putExtra("subtitles_location", subtitles.first().url)
    }

    private const val MAX_SUBTITLES = 20
    private const val INSTANT_RESULT_MS = 6_000L

    /**
     * The same sources the built-in player reads, outside the player: Usenet (news providers), Easynews with the saved
     * login, and plain links with their request headers. Used by the local stream server and built-in seek previews,
     * which bring their own reader for [plain] links.
     */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    fun sources(context: Context, store: SecureStore, headers: Map<String, String>,
                plain: androidx.media3.datasource.DataSource.Factory? = null): androidx.media3.datasource.DataSource.Factory {
        val app = context.applicationContext
        val main = Handler(Looper.getMainLooper())
        val http = plain ?: DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000).setReadTimeoutMs(60_000).setDefaultRequestProperties(headers)
        return EasynewsRoutingDataSource.Factory(http, { Easynews.connections(store) },
            usenet = { address -> UsenetPlayback.session(address, store, app.cacheDir) { note ->
                main.post { android.widget.Toast.makeText(app, note, android.widget.Toast.LENGTH_LONG).show() } } }) {
            Easynews.credentials(store)?.let { (user, password) -> runCatching { Easynews.auth(user, password) }.getOrNull() }
        }
    }

    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun serve(context: Context, store: SecureStore, url: String, headers: Map<String, String>, name: String,
                      lanHost: String? = null): LocalStreamServer {
        val app = context.applicationContext
        val source = sources(app, store, headers)
        synchronized(this) {
            server?.close()
            val made = LocalStreamServer(source, Uri.parse(url), name, lanHost) { dev.pov.tv.DiagLog.i("PovExternal", it) }
            server = made
            runCatching { androidx.core.content.ContextCompat.startForegroundService(app,
                Intent(app, ExternalStreamService::class.java).putExtra(ExternalStreamService.EXTRA_CAST, lanHost != null)) }
            return made
        }
    }

    /**
     * Serves a link to a Cast device on the home network (Usenet, Easynews, links with request headers: anything the TV
     * can't open by itself), at this phone's Wi-Fi address. The foreground service keeps it going with the screen off.
     */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    fun serveForCast(context: Context, url: String, headers: Map<String, String>, name: String, lanHost: String): LocalStreamServer {
        finishTracking(context)
        return serve(context, SecureStore(context.applicationContext), url, headers, name, lanHost)
    }

    /** This phone's IPv4 address on Wi-Fi or Ethernet (the network a Cast device shares), or null when there is none. */
    fun lanAddress(context: Context): String? = runCatching {
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        val networks = listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks.toList()
        networks.distinct().firstNotNullOfOrNull { network ->
            val caps = connectivity.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) return@firstNotNullOfOrNull null
            connectivity.getLinkProperties(network)?.linkAddresses?.map { it.address }
                ?.firstOrNull { it is java.net.Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress
        }
    }.getOrNull()

    /** The last video in another app: its progress is final (saved, scrobble stopped) before anything else plays. */
    private fun finishTracking(context: Context?) {
        tracked?.let { it.finish(null, null); tracked = null }
    }

    /** Ends the stream served to another app (Stop in the notification, the built-in player starting, idle). */
    fun stop(context: Context?) {
        finishTracking(context)
        val running = synchronized(this) { server.also { server = null } } ?: return
        running.close()
        context?.applicationContext?.let { runCatching { it.stopService(Intent(it, ExternalStreamService::class.java)) } }
        // The news connections would otherwise stay with the account until they time out.
        UsenetSessions.close()
    }

    /** Milliseconds since the served stream was last read, or null when nothing is served or a read is going on. */
    internal fun idleMs(): Long? = synchronized(this) { server }?.let { if (it.busy > 0) 0L else System.currentTimeMillis() - it.lastActive.get() }
}

/**
 * Progress of one video playing in another app, saved like the built-in player's: Continue Watching (every 15 s and at
 * the end) and the chosen tracker's scrobbles (start when reading begins, stop when it ends, start again if it resumes).
 */
internal class ExternalProgress(
    context: Context,
    private val server: LocalStreamServer,
    private val key: String,
    private val title: String,
    private val identity: PlaybackIdentity?,
    private val runtimeMs: Long?,
    /** True only for players whose reading pause means they stopped (Kodi); others pause reading when their buffer is full. */
    private val readPauseMeansStop: Boolean = false,
) {
    private val history = PlaybackStore(context)
    private val scrobbles = TrackerScrobbles(context)
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var started = false
    private var playing = false
    private var finished = false
    private var lastSave = 0L
    private var idleSince = 0L
    private var duration: Long? = null

    /** Updates progress; true the moment the other app stops reading (the video stopped or ended). */
    @Synchronized fun tick(): Boolean {
        if (finished) return false
        val now = System.currentTimeMillis()
        if (!started && server.playhead >= 0) {
            started = true; playing = true
            worker.execute {
                duration = server.durationMs() ?: runtimeMs
                if (!dev.pov.tv.data.UsenetSearch.isNameSearch(identity)) runCatching { history.show(key, identity) }
                identity?.takeUnless(dev.pov.tv.data.UsenetSearch::isNameSearch)?.let(scrobbles::allow)
                scrobble("start", percent() ?: 0.0)
            }
            return false
        }
        if (!started) return false
        if (server.busy > 0) {
            idleSince = 0
            if (!playing) { playing = true; worker.execute { scrobble("start", percent() ?: 0.0) } }
            if (now - lastSave >= SAVE_MS) { lastSave = now; worker.execute { save(position()) } }
            return false
        }
        if (idleSince == 0L) idleSince = now
        // A full buffer, not a stop: wait for the player to close and say where it stopped.
        if (!readPauseMeansStop) return false
        if (playing && now - idleSince >= STOPPED_MS) {
            playing = false
            worker.execute { val at = position(); save(at); scrobble("stop", percent(at) ?: 0.0) }
            return true
        }
        return false
    }

    /** The other app is done with this video ([position]/[length] when it said where it stopped). */
    @Synchronized fun finish(position: Long?, length: Long?) {
        if (finished) return
        finished = true
        if (!started && position == null) { worker.shutdown(); return }
        length?.let { duration = it }
        val wasPlaying = playing || position != null
        playing = false
        worker.execute {
            if (duration == null) duration = server.durationMs() ?: runtimeMs
            val at = position ?: position()
            save(at)
            // Without a position from the player, the only guess is how far it read ahead (near the end with a big
            // buffer): pause there for the trackers, never a stop that could mark it watched.
            if (wasPlaying) {
                if (position != null || readPauseMeansStop) scrobble("stop", percent(at) ?: 0.0)
                else scrobble("pause", minOf(percent(at) ?: 0.0, 79.0))
            }
        }
        worker.shutdown()
    }

    private fun position(): Long? {
        val total = duration ?: return null
        val size = server.knownSize.takeIf { it > 0 } ?: return null
        val head = server.playhead.takeIf { it >= 0 } ?: return null
        return (head.toDouble() / size * total).toLong().coerceIn(0, total)
    }

    private fun percent(at: Long? = position()): Double? {
        val total = duration?.takeIf { it > 0 } ?: return null
        return ((at ?: return null).toDouble() * 100 / total).coerceIn(0.0, 100.0)
    }

    private fun save(at: Long?) {
        val total = duration ?: return
        // A Usenet name-search link has no catalog title: no history, Continue Watching or trackers.
        if (key.isBlank() || at == null || dev.pov.tv.data.UsenetSearch.isNameSearch(identity)) return
        runCatching { history.save(key, title, identity, at, total) }
    }

    private fun scrobble(action: String, percent: Double) {
        identity?.let { scrobbles.send(it, action, percent, "external player") }
    }

    private companion object {
        const val SAVE_MS = 15_000L
        /** Kodi and Dune keep the connection open while paused; closed for this long means the video stopped. */
        const val STOPPED_MS = 8_000L
    }
}

/** Keeps Nabrio running while another app plays a video it serves; Stop ends it, and it ends itself when left idle. */
class ExternalStreamService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    /** While a Cast device reads from this phone: CPU and Wi-Fi stay up with the screen off, or the TV would stall. */
    private var wakeLock: android.os.PowerManager.WakeLock? = null
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    private val check = object : Runnable {
        override fun run() {
            ExternalPlayer.tick(this@ExternalStreamService)
            val idle = ExternalPlayer.idleMs()
            if (idle == null || idle > IDLE_STOP_MS) { ExternalPlayer.stop(this@ExternalStreamService); stopSelf(); return }
            handler.postDelayed(this, CHECK_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { ExternalPlayer.stop(this); stopSelf(); return START_NOT_STICKY }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.t_external_player), NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, ExternalStreamService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.pov_ic_screen)
            .setContentTitle(getString(R.string.t_streaming_to_another_player))
            .setContentText(getString(R.string.t_nabrio_keeps_serving_this_video))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.t_stop), stop).build())
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(NOTIFICATION, notification)
        } catch (_: Exception) { /* Not allowed right now: the stream still works while Nabrio stays in memory. */ }
        if (intent?.getBooleanExtra(EXTRA_CAST, false) == true) holdLocks() else releaseLocks()
        handler.removeCallbacks(check); handler.postDelayed(check, CHECK_MS)
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun holdLocks() {
        runCatching {
            if (wakeLock == null) wakeLock = getSystemService(android.os.PowerManager::class.java)
                .newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Nabrio:cast-stream").apply { setReferenceCounted(false); acquire(IDLE_STOP_MS) }
            if (wifiLock == null) wifiLock = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
                .createWifiLock(if (Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    else android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Nabrio:cast-stream").apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }; wakeLock = null
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }; wifiLock = null
    }

    override fun onDestroy() { handler.removeCallbacks(check); releaseLocks(); super.onDestroy() }

    companion object {
        /** True when the stream is for a Cast device on the network: hold the wake and Wi-Fi locks. */
        const val EXTRA_CAST = "cast"
        private const val CHANNEL = "external_player"
        private const val NOTIFICATION = 7301
        private const val ACTION_STOP = "dev.pov.tv.STOP_EXTERNAL_STREAM"
        private const val CHECK_MS = 4_000L
        /** A paused video in Kodi still holds its connection; this long with none open means it's gone. */
        private const val IDLE_STOP_MS = 30L * 60 * 1000
    }
}
