package dev.pov.tv

import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import androidx.media3.ui.PlayerView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import dev.pov.tv.data.*
import kotlin.math.roundToInt
import java.util.Calendar
import java.util.concurrent.Executors

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class MainActivity : Activity() {
    private lateinit var store: SecureStore
    private lateinit var torbox: TorBoxApi
    private val trackerApis = java.util.concurrent.ConcurrentHashMap<String, Tracker>()
    private val trackerOutboxes = java.util.concurrent.ConcurrentHashMap<String, PlaybackStore>()
    /** The tracker chosen in Settings (WeTrakr, Trakt or Simkl). Every tracking feature below goes through it. */
    private fun trackerApi(id: String) = trackerApis.computeIfAbsent(id) { Trackers.create(store, id) }
    private fun trackerOutbox(id: String) = trackerOutboxes.computeIfAbsent(id) { PlaybackStore(this, Trackers.outboxKey(id)) }
    private val wetrakr: Tracker get() = trackerApi(trackerChoice)
    private val wetrakrOutbox: PlaybackStore get() = trackerOutbox(trackerChoice)
    /** Signed-in, switched-on trackers other than the main one that also keep watch history. */
    private fun historyMirrors(): List<Tracker> = Trackers.historyTargets(store).filter { it != trackerChoice }.map(::trackerApi).filter { runCatching { it.connected() }.getOrDefault(false) }
    /** After the main tracker accepted a watched mark, the others get it too (best effort, never shown as an error). */
    private fun mirrorHistory(write: (Tracker) -> Unit) {
        val mirrors = historyMirrors(); if (mirrors.isEmpty()) return
        worker.execute { mirrors.forEach { tracker -> try { write(tracker) } catch (_: Exception) { } } }
    }
    /** Trackers with lists whose liked lists Home shows: the main one first, then any other signed-in one. */
    private fun likedListSources(): List<Tracker> = (listOf(trackerChoice) + Trackers.ALL.filter { it != trackerChoice }).map(::trackerApi)
        .filter { it.supportsLists && runCatching { it.connected() }.getOrDefault(false) }
    /** Read once (encrypted settings decrypt on every read) and updated when the service changes. */
    @Volatile private var trackerChoice = Trackers.WETRAKR
    private fun trackerId() = trackerChoice
    /** The account's watched history behind the ✓ badges on cards and episodes. */
    private var watched = WatchedState.EMPTY
    /** Watched marks made on this device that the service's history may not show yet (main thread only). */
    private val localWatched = mutableListOf<PlaybackIdentity>()
    private val watchedCache by lazy { WatchedCache(java.io.File(filesDir, "watched.json")) }
    @Volatile private var watchedLoading = false
    /** Re-reads the Continue Watching row on Home in place; set while that row exists. */
    /** Refills Home's Continue Watching row; [force] refills it even while it has focus (just back from the player). */
    private var refreshContinue: ((force: Boolean) -> Unit)? = null
    private var continueRefreshedAt = 0L
    /** Something played since the row was last refilled: Home refreshes it when it comes back on screen. */
    private var continueStale = false
    private var playerClosedAt = 0L
    /** The local (no tracker) Continue Watching row on Home, and the pageRevision() that Home was built at. */
    private var localContinueRow: LinearLayout? = null
    private var homeRevision = ""
    /** The player was opened from here, so returning to this screen refreshes Continue Watching. */
    private var playerShown = false
    private var watchedCheckedAt = 0L
    private lateinit var resolver: SourceResolver
    /** Search and details: the chosen add-on (e.g. a self-hosted AIOMetadata) when set, else Cinemeta. */
    private var metadataSource: MetadataSource? = null
    private val catalog = CatalogApi(source = { metadataSource }, publicJson = Net::publicJson)
    private lateinit var history: PlaybackStore
    private lateinit var body: LinearLayout
    private lateinit var themePreferences: ThemePreferences
    private var theme = ThemeSpec.FLIX
    private lateinit var shellRoot: FrameLayout
    private lateinit var heroBackdrop: FrameLayout
    private lateinit var backdropArt: ImageView
    /** The link list's own layers: the phone's poster art and a dimming scrim over the artwork. */
    private lateinit var sourcesArt: ImageView
    private lateinit var sourcesScrim: View
    private var sourcesPage = false
    private lateinit var scroller: ScrollView
    private val navigationViews = mutableMapOf<String, View>()
    private var destination = "home"
    private var isHome = false
    /** Home and the Movies/Shows tabs: the focused title fills the pinned feature (synopsis, backdrop, trailer). */
    private var featurePage = false
    // Debug capture uses public discovery only; no account state or viewing history is shown.
    private var publicPreview = false
    private lateinit var anime: AnimeCatalogApi
    private val worker = Executors.newFixedThreadPool(4)
    // Artwork decodes at background priority so the UI thread always wins the CPU while scrolling.
    private val backgroundThreads = java.util.concurrent.ThreadFactory { work ->
        Thread { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); work.run() }
    }
    /** Artwork for the page in front of the viewer loads first, top to bottom; older pages wait. */
    private class ImageTask(val page: Int, val order: Long, val work: Runnable) : Runnable, Comparable<ImageTask> {
        override fun run() = work.run()
        override fun compareTo(other: ImageTask) = if (page != other.page) other.page.compareTo(page) else order.compareTo(other.order)
    }
    private var imageOrder = 0L
    // Artwork servers answer slowly but in parallel, so a screen of posters loads several at a time.
    private val images = java.util.concurrent.ThreadPoolExecutor(8, 8, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
        java.util.concurrent.PriorityBlockingQueue<Runnable>(), backgroundThreads)
    // Feature artwork never waits behind a page full of shelf thumbnails.
    private val featureImages = Executors.newFixedThreadPool(2, backgroundThreads)
    private val metadataWorker = Executors.newSingleThreadExecutor()
    /** IMDb scores have their own thread: a slow IMDb answer never holds up the cast or other details work. */
    private val imdbWorker = Executors.newSingleThreadExecutor()
    private val cloudArtwork = mutableMapOf<String, MediaItemData?>()
    private val artworkTrimmer by lazy { ArtworkTrimmer(window.decorView) }
    private val bitmapCache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 6).toInt().coerceIn(18 * 1024 * 1024, 64 * 1024 * 1024)) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private var authorization: DeviceAuthorizationDialog? = null
    private var apiKeyDialog: ApiKeyDialog? = null
    @Volatile private var generation = 0
    private lateinit var focusController: TvFocusController
    private val contentFocusChanged = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, _ ->
        if (::focusController.isInitialized) focusController.revealCurrent()
        if (flix && android.os.SystemClock.uptimeMillis() < menuHoldUntil && destination == "home" && navigationViews.values.none { it.hasFocus() }) body.post { openMenu() }
        else if (flix) setRailExpanded(navigationViews.values.any { it.hasFocus() })
        if (::body.isInitialized) refreshHeroTrailer()
    }
    private data class RetainedPage(val children: List<View>, val padding: IntArray, val home: Boolean, val generation: Int,
        val heroVisibility: Int, val heroHeight: Int, val heroArt: android.graphics.drawable.Drawable?, val heroAddress: String?, val revision: String,
        val sources: Boolean = false)
    private data class NavigationSnapshot(val screen: () -> Unit, val focus: TvFocusSnapshot, val destination: String, val retained: RetainedPage?)
    private var pageSequence = 0
    private val pendingLoads = mutableMapOf<Int, Int>()
    private var cachedPlayback: PlaybackIdentity? = null
    private var searchDialog: android.app.Dialog? = null
    private var pendingFocus: TvFocusSnapshot? = null
    private var wantsContentFocus = false
    private var resumed = false
    private var miniPlayer: PlayerView? = null
    private var miniFrame: FrameLayout? = null
    private var miniLabel: TextView? = null
    private var miniFocus: MiniPlayerFocusRouter? = null
    internal var currentPlaybackOptionsDialog: AlertDialog? = null
    /** The running auto-tune: closing it (or the activity going away) stops its test thread. */
    private var autoTuneDialog: AlertDialog? = null
        private set
    private val playbackChanged: () -> Unit = { runOnUiThread { if (resumed && !isDestroyed) { updateMiniPlayer(); refreshHeroTrailer() } } }
    /** The phone's Cast button (top right): its icon shows whether a TV is connected. */
    private var castButton: ImageView? = null
    private val castChanged: () -> Unit = {
        castButton?.setImageResource(if (Casting.connected()) R.drawable.pov_ic_cast_connected else R.drawable.pov_ic_cast)
        updateCastBar()
    }
    /** True while the link list is on screen: its rows carry service logos in the top-right corner the Cast button uses. */
    private var onLinksPage = false
    /** The Cast button floats top right on every page except the link list. */
    private fun updateCastButton() { castButton?.visibility = if (onLinksPage) View.GONE else View.VISIBLE }
    /** The phone's casting bar above the tab bar: what plays on the TV, with back 10 s, play/pause, forward 30 s and stop. */
    private var castBar: LinearLayout? = null
    private var castBarTitle: TextView? = null
    private var castBarDevice: TextView? = null
    private var castBarPlay: ImageView? = null
    private var castBarProgress: View? = null
    private val authWorker = Executors.newSingleThreadExecutor()
    private val selectedSeasons = mutableMapOf<String, Int>()
    private val catalogOffsets = mutableMapOf<String, ArrayDeque<Int>>()
    private var resolvingGeneration: Int? = null
    private var launchingPlayer = false
    /** Release text and size of the link about to play; the chosen file's name is added once it is known. */
    private var playingSourceText = ""
    private var playingMedia: Pair<String, Long?>? = null
    /** The add-on badge (PenguPlay) for the direct link about to play. */
    private var playingAddon: String? = null
    /** The link about to play came from an IPTV source: the player shows an IPTV badge. Used once by the next play(). */
    private var playingIptv = false
    /** The live channel's TV guide (JSON: t = title, s/e = start/stop ms) handed to the player with the next play. */
    private var playingGuide = ""
    /** The IPTV source's name for the player ("IPTV · uncrustable"). */
    private var playingSourceName = ""
    private val guidePool by lazy { java.util.concurrent.Executors.newFixedThreadPool(4) }
    /** MediaFlowProxy.Origin of the link being started (add-on, serving debrid, Usenet), for the proxy route. */
    private var playingOrigin = ""
    /** Subtitles the playing link's add-on sent with it, handed to the player. */
    private var playingSubtitles = emptyList<dev.pov.tv.data.StreamSubtitle>()
    private fun mediaFile(name: String, size: Long?) {
        playingMedia = listOf(name, playingSourceText).filter { it.isNotBlank() }.distinct().joinToString(" · ") to size?.takeIf { it > 0 }
    }
    private val backStack = ArrayDeque<NavigationSnapshot>()
    private var current: () -> Unit = { home() }
    private val remoteProgress = mutableMapOf<String, Double>()
    private val bg get() = theme.palette.background
    private val panel get() = theme.palette.panel
    private val muted get() = theme.palette.muted
    private val accent get() = theme.palette.accent
    private val ink get() = theme.palette.text
    private val flix get() = theme == ThemeSpec.FLIX
    private var rail: LinearLayout? = null
    private var railExpanded = false
    private var railAnimator: ValueAnimator? = null
    private val railLabels = mutableListOf<View>()
    private val detailsTrailerChrome by lazy { DetailsTrailerChrome({ DeviceLayout.tv && !featurePage && trailerPermitted() }, ::hideDetailsTrailerChrome, ::showDetailsTrailerChrome) }
    private val fadedTrailerViews = java.util.IdentityHashMap<View, Float>()
    private var trailerBackdropY = 0f
    private var trailerFadeGeneration = -1
    private var homeTrailerFocus: View? = null
    private var heroTrailer: HeroTrailerPreview? = null
    private val trailerCatalog = HeroTrailerCatalog()
    private fun heroTrailersEnabled() = getSharedPreferences("pov_hero_trailers", 0).getBoolean("enabled", true)
    private fun heroTrailerFillEnabled() = getSharedPreferences("pov_hero_trailers", 0).getBoolean("fill_screen", true)
    private fun heroTrailerHighQuality() = getSharedPreferences("pov_hero_trailers", 0).getBoolean("high_quality", true)
    private fun heroTrailerSoundEnabled() = getSharedPreferences("pov_hero_trailers", 0).getBoolean("sound", true)
    private var featureShown: MediaItemData? = null
    private val featureHandler = Handler(Looper.getMainLooper())
    private val rotationHandler = Handler(Looper.getMainLooper())
    private var heroRotation: Runnable? = null

    /** Phone title page: the trailer shown full screen in landscape (null when it isn't). */
    private var trailerFullscreen: FrameLayout? = null
    private var trailerSavedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    /** The phone has been sideways since full screen began: turning it upright again ends full screen. */
    private var trailerSeenSideways = false
    private var trailerFullscreenButton: View? = null
    private val trailerTilt by lazy {
        object : android.view.OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) { trailerTiltChanged(orientation) }
        }
    }

    private fun detailsTrailerPlaying() = DeviceLayout.phone && flix && !featurePage && heroTrailer?.status == "playing"

    /** Turning the phone sideways while a title page's trailer plays shows it full screen; upright again ends it. */
    private fun trailerTiltChanged(orientation: Int) {
        if (orientation == android.view.OrientationEventListener.ORIENTATION_UNKNOWN) return
        val sideways = orientation in 60..120 || orientation in 240..300
        val upright = orientation <= 25 || orientation >= 335
        if (trailerFullscreen == null) { if (sideways && detailsTrailerPlaying()) enterTrailerFullscreen() }
        else if (sideways) trailerSeenSideways = true
        else if (upright && trailerSeenSideways) exitTrailerFullscreen()
    }

    private fun enterTrailerFullscreen() {
        if (trailerFullscreen != null || !detailsTrailerPlaying()) return
        val root = window.decorView as? FrameLayout ?: return
        val box = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); isClickable = true; elevation = dp(40).toFloat() }
        root.addView(box, FrameLayout.LayoutParams(-1, -1))
        if (heroTrailer?.enterFullscreen(box) != true) { root.removeView(box); return }
        // A Back button on screen as well, for gesture navigation.
        box.addView(TextView(this).apply {
            text = "\u2190"; textSize = 22f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x66000000) }
            contentDescription = getString(R.string.t_back); isClickable = true
            setOnClickListener { exitTrailerFullscreen() }
        }, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP or Gravity.START).apply { topMargin = dp(16); leftMargin = dp(16) })
        trailerFullscreen = box
        trailerSeenSideways = false
        trailerSavedOrientation = requestedOrientation
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        systemBars(false)
    }

    private fun exitTrailerFullscreen() {
        val box = trailerFullscreen ?: return
        trailerFullscreen = null
        heroTrailer?.exitFullscreen()
        (box.parent as? ViewGroup)?.removeView(box)
        requestedOrientation = trailerSavedOrientation
        systemBars(true)
    }

    private fun systemBars(show: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= 30) window.insetsController?.let { controller ->
            if (show) controller.show(android.view.WindowInsets.Type.systemBars())
            else { controller.hide(android.view.WindowInsets.Type.systemBars()); controller.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
        } else @Suppress("DEPRECATION") {
            window.decorView.systemUiVisibility = if (show) View.SYSTEM_UI_FLAG_VISIBLE
                else View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    /** Phone title page: a full-screen button on the trailer while it plays. */
    private fun showTrailerFullscreenButton(show: Boolean) {
        trailerFullscreenButton?.let { (it.parent as? ViewGroup)?.removeView(it) }; trailerFullscreenButton = null
        if (!show || !DeviceLayout.phone || featurePage) return
        val frame = trailerHero() ?: return
        val size = dp(40)
        val button = FullscreenIconView(this).apply {
            contentDescription = getString(R.string.t_trailer_full_screen)
            setOnClickListener { enterTrailerFullscreen() }
        }
        val top = (heroBackdrop.height - size - dp(10)).coerceAtLeast(dp(10))
        frame.addView(button, FrameLayout.LayoutParams(size, size, Gravity.TOP or Gravity.END).apply { topMargin = top; rightMargin = dp(12) })
        trailerFullscreenButton = button
    }
    /** Moves the Home feature along by the given number of titles (the phone's swipe and trailer end). */
    private var featureMove: ((Int) -> Unit)? = null

    // The app's own language (Settings → Language); "Device language" leaves the context as it is.
    override fun attachBaseContext(newBase: android.content.Context) {
        L10n.attach(AppLanguage.wrap(newBase.applicationContext ?: newBase))
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        DeviceLayout.fit(resources)
        super.onCreate(savedInstanceState)
        markUnsupportedPrefer()
        if (packageName.endsWith(".preview")) {
            // Preview-only test switches: start with an empty artwork cache, and choose card image size.
            if (intent.getBooleanExtra("clear_artwork_cache", false)) java.io.File(cacheDir, "artwork-http").deleteRecursively()
        }
        ArtworkClient.init(this)
        val debug = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val sourcePreview = debug && intent.getBooleanExtra("source_choice_preview", false)
        publicPreview = debug && (intent.getBooleanExtra("public_preview", false) || sourcePreview)
        if (DeviceLayout.tv) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        else { window.statusBarColor = 0xFF141414.toInt(); window.navigationBarColor = PHONE_BAR_COLOR }
        store = SecureStore(this)
        // Same account on several devices: settings another device changed last load now, before anything reads them,
        // so they are in use from the first screen without a restart.
        if (savedInstanceState == null && !publicPreview && !sourcePreview) syncAtStart()
        runCatching { PosterServices.reload(store) }; runCatching { loadPosterQuality() }
        // Debrid API calls of the services ticked under MediaFlow Proxy go through the viewer's server.
        MediaFlowProxy.install(store)
        // Saved accounts the device can no longer decrypt (its Keystore key was lost) would crash every read below.
        val lostAccounts = runCatching { store.recoverUnreadable() }.getOrDefault(0)
        if (lostAccounts > 0) window.decorView.post { toast(getString(R.string.t_saved_accounts_unreadable, lostAccounts)) }
        metadataSource = MetadataSource.fromJson(store.get(MetadataSource.KEY))?.takeIf { store.get(METADATA_ON) != "false" }; torbox = TorBoxApi(store)
        trackerChoice = Trackers.selected(store)
        resolver = SourceResolver(store, torbox); history = PlaybackStore(this)
        // IPTV sources answer as add-ons inside the app (Live TV, channel search, movie and show links).
        Net.localAddon = { url -> if (IptvAccounts.idOf(url) != null) iptv.handle(url) else null }
        iptv.refreshHosts()
        StreamChoices.searcher = { identity -> searchStreamsInBackground(identity, delayMs = 0) }
        // The player's Info / Episodes panels read the same cached details and TMDB key as the details page.
        PlayerShowInfo.details = { identity ->
            val item = MediaItemData(identity.imdbId, identity.type, identity.title)
            runCatching { cachedDetails(item) ?: fetchDetails(item) }.getOrNull()
        }
        applyMetadataLanguage()
        PlayerShowInfo.tmdb = { if (publicPreview) null else store.get(TMDB_KEY).takeIf { it.isNotBlank() }?.let { TmdbCatalog(this, it, tmdbRegion()) } }
        // Usenet searches in the audio language: the language and the title in it (TMDB, with the viewer's key).
        val appContext = applicationContext; val secure = store
        dev.pov.tv.data.UsenetSearch.audioLanguage = { AudioPreferences(appContext).language }
        // Season packs' share per episode: TMDB's count too (Cinemeta often lists only the first episodes of a new season).
        // Torznab: a title's other names (Pakistani and Indian shows are often filed under their Urdu or Hindi name).
        dev.pov.tv.data.Torznab.alternativeTitles = { imdb, type ->
            secure.get(TMDB_KEY).takeIf { it.isNotBlank() }?.let { TmdbCatalog(appContext, it, "US").otherTitles(imdb, type) } ?: emptyList() }
        dev.pov.tv.data.SeasonPacks.tmdbEpisodes = { imdb, season ->
            secure.get(TMDB_KEY).takeIf { it.isNotBlank() }?.let { TmdbCatalog(appContext, it, "US").seasonEpisodeCount(imdb, season) } }
        dev.pov.tv.data.UsenetSearch.localTitle = { imdb, type, language ->
            secure.get(TMDB_KEY).takeIf { it.isNotBlank() }?.let { TmdbCatalog(appContext, it, "US").localTitle(imdb, type, language) } }
        themePreferences = ThemePreferences(this); ThemeSpec.posterSize = themePreferences.posterSize; theme = themePreferences.selected()
        // Retire the old tracker locally; never replay its queued updates after this upgrade.
        if (store.get("tracking.wetrakr_only") != "true") {
            listOf("trakt.client_id", "trakt.redirect_uri", "trakt.access_token", "trakt.refresh_token", "trakt.expires_at", "trakt.account_revision", "trakt.refresh_pending").forEach(store::remove)
            store.remove("tracking.library"); history.clearPending(); store.put("tracking.wetrakr_only", "true")
        }
        anime = AnimeCatalogApi()
        InAppPlaybackSession.initialize(this)
        InAppPlaybackSession.addListener(playbackChanged)
        // Phone app: a Cast button, and while a TV is connected whatever is played goes to it.
        Casting.init(this); Casting.addListener(castChanged)
        // Indexer season searches (Usenet season packs) are kept on disk for a few days, not only while the app runs.
        dev.pov.tv.data.Newznab.diskDir = java.io.File(cacheDir, "season-search")
        if (savedInstanceState == null && !publicPreview && !sourcePreview) showSplash()
        if (!publicPreview) refreshWatched()
        shell(); if (sourcePreview) sourceChoiceAudit() else home(); body.post { openLauncherResume(intent); openAddonLink(intent) }; if (!publicPreview) { retrySync(); remindRelink(); checkStartupUpdate() }
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener(contentFocusChanged)
        if (!publicPreview) watchSettings(true)
        // A restore reopens the app; say what happened once it is back.
        store.get(ACCOUNT_NOTICE).takeIf { it.isNotBlank() }?.let { notice -> store.remove(ACCOUNT_NOTICE); body.postDelayed({ toast(notice) }, 1_800) }
    }

    private val cloud by lazy { CloudAccount(this, store) }
    private val accountDialogs by lazy { AccountDialogs(this, cloud, worker, { if (destination == "settings") refreshSettings() }, ::restartAfterRestore) }

    /** Restored values are read by many screens and singletons: start the app afresh so every one of them sees them. */
    private fun restartAfterRestore(message: String) {
        store.put(ACCOUNT_NOTICE, message)
        InAppPlaybackSession.stop()
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            ?: Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        startActivity(launch)
        finishAffinity()
        Runtime.getRuntime().exit(0)
    }

    /** Offered once, after Home first appears, to anyone without an account. */
    private fun offerAccount() {
        if (publicPreview || isDestroyed || cloud.signedIn || cloud.welcomeDone) return
        if (!isHome || window.decorView.hasWindowFocus().not()) { body.postDelayed({ offerAccount() }, 3_000); return }
        accountDialogs.welcome()
    }

    private var backupCheckedAt = 0L
    private var backupAskedFor = 0L
    /** When the app last came to the front, and whether a key or tap came since (a reload then would interrupt). */
    private var resumedAt = 0L
    private var touchedSinceResume = false

    /**
     * Cold start, signed in with automatic backup on: reads the account's backup (at most [START_SYNC_MS], so an
     * offline or slow start isn't held up) and, when another device changed its settings last, loads them in place.
     */
    private fun syncAtStart() {
        val account = cloud
        if (!account.signedIn || !account.autoBackup) return
        val began = android.os.SystemClock.elapsedRealtime()
        val task = java.util.concurrent.FutureTask { account.fetch() }
        Thread(task, "pov-sync-start").start()
        val remote = try { task.get(START_SYNC_MS, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: Exception) { null }
        var loaded = false
        if (remote != null) {
            backupCheckedAt = android.os.SystemClock.elapsedRealtime()
            if (runCatching { account.remoteWins(remote) }.getOrDefault(false)) {
                loaded = runCatching { account.load(remote) }.isSuccess
                if (loaded) store.put(ACCOUNT_NOTICE, getString(R.string.bk_synced))
            }
        }
        android.util.Log.i("PovSync", "start sync ${android.os.SystemClock.elapsedRealtime() - began} ms, " +
            (if (remote == null) "no answer" else if (loaded) "loaded newer settings" else "up to date"))
    }

    /**
     * Same account on several devices: when another one saved newer settings, offer to load them here. Checked on
     * launch and when the app comes back, at most every 30 seconds, never during playback; each newer backup is
     * offered once per app session (Back leaves it for the next launch).
     */
    private fun checkNewerBackup() {
        if (publicPreview || !::store.isInitialized) return
        val account = cloud
        val now = android.os.SystemClock.elapsedRealtime()
        if (!account.signedIn || (backupCheckedAt != 0L && now - backupCheckedAt < RESUME_CHECK_MS)) return
        backupCheckedAt = now
        worker.execute {
            val remote = try { account.fetch() } catch (_: Exception) { return@execute }
            if (!account.newerElsewhere(remote) || remote.updated == backupAskedFor) return@execute
            val changedHere = runCatching { account.changedHere() }.getOrDefault(false)
            val auto = account.autoBackup
            val wins = auto && runCatching { account.remoteWins(remote) }.getOrDefault(false)
            runOnUiThread {
                if (isDestroyed || isFinishing || !resumed || InAppPlaybackSession.hasActive() || launchingPlayer) { backupCheckedAt = 0L; return@runOnUiThread }
                if (auto) {
                    // Automatic sync, the last change wins. This device changed something later: its own backup
                    // replaces the other one when it goes to the background.
                    if (!wins) return@runOnUiThread
                    // Just back in the app, nothing pressed yet: load now. Otherwise the next return (or start) loads them.
                    if (!touchedSinceResume && android.os.SystemClock.elapsedRealtime() - resumedAt < RESUME_SYNC_MS) {
                        backupAskedFor = remote.updated; accountDialogs.loadNewer(remote)
                    } else backupCheckedAt = 0L
                    return@runOnUiThread
                }
                backupAskedFor = remote.updated
                accountDialogs.newerBackup(remote, changedHere)
            }
        }
    }

    /** Backups run one at a time, so two never race over which device's settings are newer. */
    private val backupRunner = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val backupSoon = Runnable { backupInBackground() }

    /**
     * A setting changed (in any screen): it is backed up a few seconds later, while the app is still open, so the
     * other devices get it straight away instead of only after this one goes to the background. Quick changes in a
     * row are sent together; live watch progress isn't watched here (it goes when the app goes to the background).
     */
    private val settingsChanged = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != null && BackupSnapshot.excluded(key)) return@OnSharedPreferenceChangeListener
        mainHandler.removeCallbacks(backupSoon); mainHandler.postDelayed(backupSoon, LIVE_BACKUP_MS)
    }
    private val watchedSettingFiles = BackupSnapshot.SETTINGS_FILES.filter { it != "playback" } + "pov_accounts_encrypted"

    private fun watchSettings(on: Boolean) = watchedSettingFiles.forEach { file ->
        getSharedPreferences(file, MODE_PRIVATE).let {
            if (on) it.registerOnSharedPreferenceChangeListener(settingsChanged) else it.unregisterOnSharedPreferenceChangeListener(settingsChanged)
        }
    }

    /** Automatic backup when the app goes to the background or a setting changed; nothing is sent when nothing changed. */
    private fun backupInBackground() {
        if (publicPreview || !::store.isInitialized) return
        val account = cloud
        if (!account.signedIn || !account.autoBackup) return
        mainHandler.removeCallbacks(backupSoon)
        backupRunner.execute {
            try { account.markChangedHere(); account.backup() }
            catch (newer: CloudAccount.NewerElsewhere) {
                // The last change wins: changes made here after the other device saved replace its backup.
                try { if (!account.remoteWins(newer.remote)) account.backup(overwrite = true) } catch (_: Exception) {}
            } catch (_: Exception) { /* Tried again after the next change, or when the app goes to the background. */ }
        }
    }

    override fun onResume() {
        super.onResume(); resumed = true; launchingPlayer = false
        // Channel up/down from the player: the next channel opens at once, and the guide's picture stays off meanwhile.
        val zap = LiveZap.pending.also { LiveZap.pending = 0 }
        if (zap != 0 && zapChannels.size > 1) {
            val (owner, next) = zapChannels[Math.floorMod(zapIndex + zap, zapChannels.size)]
            zapOpen?.invoke(next) ?: playChannel(owner, next)
        } else guideResume?.let { resume -> body.postDelayed({ resume() }, 600) }
        if (DeviceLayout.phone && trailerTilt.canDetectOrientation()) trailerTilt.enable()
        resumedAt = android.os.SystemClock.elapsedRealtime(); touchedSinceResume = false
        ExternalPlayer.appVisible = true
        TorBoxUsenetPlayback.refresh(store, DebridServices.connected(store))
        // Episodes and films finished in the player: ✓ at once, then the tracker's history is read again (twice, as
        // Trakt and the others can take a few seconds to record a finish) so season marks and the rest catch up.
        if (!publicPreview && ::store.isInitialized) {
            val done = generateSequence { InAppPlaybackSession.finished.poll() }.toList()
            if (done.isNotEmpty()) {
                if (wetrakr.connected()) { localWatched += done; watched = done.fold(watched) { state, identity -> state.with(identity) }; refreshBadges() }
                listOf(6_000L, 20_000L).forEach { delay -> window.decorView.postDelayed({ if (!isDestroyed) refreshWatched() }, delay) }
            }
        }
        // A video that ended in another app (Kodi, Dune…): Continue Watching and watched marks catch up.
        if (ExternalPlayer.endedUnseen && !publicPreview) {
            ExternalPlayer.endedUnseen = false
            window.decorView.postDelayed({ if (!isDestroyed) refreshWatched() }, 3_000)
        }
        // Links that arrived while the player was in front: the list catches up once, now that it is seen.
        activeSearch?.let { search ->
            // A Usenet link that failed in the player shows UNAVAILABLE as soon as the list is back.
            val failed = search.items.count { UsenetPlayback.failed(it.directUrl) }
            if (failed != search.failedUsenet) { search.failedUsenet = failed; search.needsRender = true }
            if (search.needsRender && search.rendered && generation == search.generation) { search.needsRender = false; renderSearch(search) }
        }
        if (!publicPreview) { TvContinueWatching.schedule(this); TvContinueWatching.request(this) }
        // Back from approving a sign-in code in the browser: check for it straight away.
        authorization?.takeIf { it.isShowing }?.pollNow()
        checkNewerBackup()
        if (playerShown) { playerShown = false; continueStale = true; playerClosedAt = android.os.SystemClock.elapsedRealtime(); scheduleContinueRefresh() }
        if (!publicPreview && ::store.isInitialized && android.os.SystemClock.elapsedRealtime() - watchedCheckedAt > 10 * 60_000) refreshWatched()
        if (::shellRoot.isInitialized) { updateMiniPlayer(); refreshHeroTrailer() }
        if (BackHoldGesture.settingsRequested && ::shellRoot.isInitialized) { BackHoldGesture.settingsRequested = false; openSettingsAnywhere() }
        PlayerShowInfo.pickedEpisode?.let { picked ->
            PlayerShowInfo.pickedEpisode = null
            if (::shellRoot.isInitialized) {
                toast(getString(R.string.t_playing_s_x_e_x, picked.season, picked.episode))
                navigate { showSources(picked, autoplayNext = true) }
            }
        }
        PlayerActivity.nextEpisodeAfter?.let { finished ->
            PlayerActivity.nextEpisodeAfter = null
            if (::shellRoot.isInitialized) runCatching { PlaybackIdentity.fromJson(org.json.JSONObject(finished)) }.getOrNull()?.let(::playNextEpisode)
        }
    }

    /**
     * The player's Next episode: the following episode of the same season, else the next season's first (specials
     * skipped), from the show's episode list. Its links are searched and the best one starts, as with Auto-play.
     */
    private fun playNextEpisode(finished: PlaybackIdentity) {
        if (finished.type != "series") return
        val show = MediaItemData(finished.imdbId, "series", finished.title)
        load(generation, { cachedDetails(show) ?: fetchDetails(show) }) { details ->
            val today = java.time.LocalDate.now().toString()
            val next = details.episodes.filter { it.season > 0 && (it.released.isBlank() || it.released.take(10) <= today) }
                .sortedWith(compareBy({ it.season }, { it.episode }))
                .firstOrNull { it.season > finished.season || (it.season == finished.season && it.episode > finished.episode) }
            if (next == null) { toast(getString(R.string.t_that_was_the_latest_episode_available)); return@load }
            toast(getString(R.string.t_playing_s_x_e_x_x, next.season, next.episode, if (next.title.isNotBlank()) " · ${next.title}" else ""))
            navigate { showSources(finished.copy(season = next.season, episode = next.episode), autoplayNext = true) }
        }
    }
    override fun onPause() {
        // Keep the outgoing target until the incoming fullscreen view can attach first.
        heroTrailer?.stop()
        detailsTrailerChrome.stop()
        guidePreview?.stop()
        resumed = false; miniFrame?.setTag(R.id.pov_mini_shown, false); ExternalPlayer.appVisible = false
        if (DeviceLayout.phone) { trailerTilt.disable(); exitTrailerFullscreen() }
        super.onPause()
    }
    override fun onStart() {
        super.onStart()
        artworkTrimmer.stopped = false
    }
    override fun onStop() {
        miniPlayer?.let(InAppPlaybackSession::detachPlayerView)
        backupInBackground()
        // The player (or another app) is in front: keep only the pictures on screen, so playback has the memory.
        artworkTrimmer.stopped = true
        bitmapCache.evictAll()
        super.onStop()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        @Suppress("DEPRECATION")
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) bitmapCache.trimToSize(bitmapCache.maxSize() / 2)
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // A full-screen trailer keeps playing through the brief focus loss of turning the screen and hiding the bars.
        if (trailerFullscreen != null) return
        if (!hasFocus) heroTrailer?.stop() else if (::body.isInitialized) refreshHeroTrailer()
    }
    override fun onDestroy() {
        Casting.removeListener(castChanged)
        if (!publicPreview && ::store.isInitialized) watchSettings(false)
        heroTrailer?.stop(); heroTrailer = null
        detailsTrailerChrome.stop()
        window.decorView.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(contentFocusChanged)
        currentPlaybackOptionsDialog?.dismiss(); currentPlaybackOptionsDialog = null
        autoTuneDialog?.dismiss(); autoTuneDialog = null                     // its dismiss stops the test thread
        searchDialog?.dismiss(); authorization?.dismiss(); apiKeyDialog?.dismiss(); miniPlayer?.let(InAppPlaybackSession::detachPlayerView)
        InAppPlaybackSession.removeListener(playbackChanged)
        StreamChoices.searcher = null
        PlayerShowInfo.details = null; PlayerShowInfo.tmdb = null
        rotationHandler.removeCallbacksAndMessages(null); featureHandler.removeCallbacksAndMessages(null)
        worker.shutdownNow(); metadataWorker.shutdownNow(); imdbWorker.shutdownNow(); shelfWarmer.shutdownNow(); images.shutdownNow(); featureImages.shutdownNow(); authWorker.shutdownNow(); bitmapCache.evictAll()
        super.onDestroy()
    }
    @Deprecated("Android TV Back handling") override fun onBackPressed() {
        // TV Guide: Back first returns focus to the channel in the small picture, then goes to the same source's cards
        // (its playlists and categories), not out of Live TV.
        guideBack?.let { back -> back(); return }
        // Live TV cards: Back from far down the grid first returns to its top, instead of a long scroll back up.
        if (liveCardsBack?.invoke() == true) return
        stopGuidePreview()
        if (DeviceLayout.phone && backStack.isEmpty() && destination != "home") { openDestination(destinations().first { it.key == "home" }); return }
        // Flix: content → menu → exit; other top-level pages (Settings, Movies…) return to Home's content, so the
        // rows are right there instead of one or more presses away in the menu.
        if (flix && DeviceLayout.tv && backStack.isEmpty()) {
            val inMenu = navigationViews.values.any { it.hasFocus() }
            if (destination != "home") { openHomeContent(); return }
            if (!inMenu && openMenu()) return
        }
        if (backStack.isNotEmpty()) {
            val saved = backStack.removeLast(); current = saved.screen; destination = saved.destination
            pendingFocus = saved.focus
            // A page redrawn below sets this again when it is the link list.
            onLinksPage = saved.retained?.sources == true; updateCastButton()
            val cached = saved.retained
            // Settings pages are always redrawn: switches on their sub-pages change values a kept copy would show stale.
            if (cached != null && cached.revision == pageRevision() && saved.destination != "settings") {
                restorePage(cached)
                wantsContentFocus = true; focusAfterRender(generation)
            } else {
                current()
                // A redrawn page that doesn't restore focus itself (Settings) gets the row the viewer left from;
                // without this nothing was focused and the next key press jumped to the first tab.
                if (pendingFocus != null) focusAfterRender(generation)
            }
            refreshNavigation()
        } else AlertDialog.Builder(this).setTitle(getString(R.string.t_leave_x, BuildConfig.APP_SHORT))
            .setPositiveButton(if (InAppPlaybackSession.hasActive()) getString(R.string.t_stop_and_leave) else getString(R.string.t_leave)) { _, _ -> InAppPlaybackSession.stop(); finish() }
            .setNegativeButton(getString(R.string.t_stay), null).show()
    }
    private var splash: View? = null
    private var splashShownAt = 0L
    /**
     * Launch splash: the app logo, continuing the system launch screen, held until Home's shelves are on
     * screen. It sits on the window itself, above every page, so theme rebuilds never cover it.
     */
    private fun showSplash() {
        val root = window.decorView as? FrameLayout ?: return
        val overlay = FrameLayout(this).apply { setBackgroundColor(0xFF141414.toInt()); isClickable = true; elevation = 100f }
        val size = if (DeviceLayout.phone) dp(120) else (resources.displayMetrics.widthPixels * 0.11f).roundToInt()
        // A soft glow in the brand red (Nabrio's ring), breathing behind the logo.
        val brand = BuildConfig.BRAND_ACCENT and 0x00FFFFFF
        val glow = View(this).apply {
            background = GradientDrawable().apply {
                gradientType = GradientDrawable.RADIAL_GRADIENT; gradientRadius = size * 1.1f
                colors = intArrayOf(0x66000000 or brand, 0x26000000 or brand, 0x00141414)
            }
            alpha = 0f
        }
        overlay.addView(glow, FrameLayout.LayoutParams(size * 3, size * 3, Gravity.CENTER))
        // The logo sits in a clipped frame so a light sweep can glide across it.
        val badge = FrameLayout(this).apply {
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                // A round brand logo is clipped to a circle, so the shine never shows past its edge.
                override fun getOutline(view: View, outline: android.graphics.Outline) =
                    if (resources.getBoolean(R.bool.pov_logo_round)) outline.setOval(0, 0, view.width, view.height)
                    else outline.setRoundRect(0, 0, view.width, view.height, view.width * 0.06f)
            }
        }
        badge.addView(ImageView(this).apply { setImageResource(R.drawable.pov_logo); scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "POV" }, FrameLayout.LayoutParams(-1, -1))
        val shine = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(0x00FFFFFF, 0x55FFFFFF, 0x00FFFFFF))
            rotation = 20f; translationX = -size * 1.2f
        }
        badge.addView(shine, FrameLayout.LayoutParams(size / 3, size * 2, Gravity.CENTER))
        overlay.addView(badge, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
        root.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        splash = overlay; splashShownAt = android.os.SystemClock.uptimeMillis()

        val running = mutableListOf<android.animation.Animator>()
        overlay.tag = running
        fun loop(animator: ValueAnimator) = animator.apply { repeatCount = ValueAnimator.INFINITE; start() }.also(running::add)
        // Spring in: from small and slightly tilted to upright, overshooting a touch.
        badge.alpha = 0f; badge.scaleX = 0.55f; badge.scaleY = 0.55f; badge.rotation = -10f
        badge.animate().alpha(1f).scaleX(1f).scaleY(1f).rotation(0f).setDuration(650)
            .setInterpolator(android.view.animation.OvershootInterpolator(1.8f)).withEndAction {
                if (splash !== overlay) return@withEndAction
                loop(ValueAnimator.ofFloat(1f, 1.05f).apply {
                    duration = 1_100; repeatMode = ValueAnimator.REVERSE
                    interpolator = android.view.animation.AccelerateDecelerateInterpolator()
                    addUpdateListener { badge.scaleX = it.animatedValue as Float; badge.scaleY = badge.scaleX }
                })
                loop(ValueAnimator.ofFloat(-size * 1.2f, size * 1.2f).apply {
                    duration = 1_400; startDelay = 200; repeatMode = ValueAnimator.RESTART
                    interpolator = android.view.animation.DecelerateInterpolator()
                    addUpdateListener { shine.translationX = it.animatedValue as Float }
                })
            }.start()
        glow.animate().alpha(1f).setDuration(700).withEndAction {
            if (splash !== overlay) return@withEndAction
            loop(ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1_300; repeatMode = ValueAnimator.REVERSE
                addUpdateListener { val f = it.animatedValue as Float; glow.scaleX = 0.9f + f * 0.25f; glow.scaleY = glow.scaleX; glow.alpha = 0.55f + f * 0.45f }
            })
        }.start()
        // Normally Home's first shelves dismiss it; this only guards against a load that never returns.
        overlay.postDelayed({ dismissSplash() }, 10_000)
    }

    private fun dismissSplash() {
        val overlay = splash ?: return
        // Never flash: keep the logo up long enough to finish its entrance.
        val wait = 1_200 - (android.os.SystemClock.uptimeMillis() - splashShownAt)
        if (wait > 0) { overlay.postDelayed({ dismissSplash() }, wait); return }
        splash = null
        body.postDelayed({ offerAccount() }, 1_500)
        @Suppress("UNCHECKED_CAST") (overlay.tag as? List<android.animation.Animator>)?.forEach { it.cancel() }
        // Exit: the logo pushes forward as the splash dissolves into Home.
        (overlay as? ViewGroup)?.let { group -> (0 until group.childCount).map(group::getChildAt).forEach {
            it.animate().scaleX(it.scaleX * 1.18f).scaleY(it.scaleY * 1.18f).setDuration(380).start()
        } }
        overlay.animate().alpha(0f).setDuration(380).withEndAction { (overlay.parent as? ViewGroup)?.removeView(overlay); refreshHeroTrailer() }.start()
    }

    private var lastRepeatAt = 0L
    // Holding Back opens Settings; in the TV Guide it goes full screen to the channel in the small picture instead.
    private val backHold = BackHoldGesture { if (guideHold?.invoke() != true) openSettingsAnywhere() }
    /** Hold Back for one second: Settings, from whatever page is open. */
    private fun openSettingsAnywhere() {
        searchDialog?.dismiss()
        if (destination == "settings") return
        // Opened like any other page: Back from Settings returns to the page and card where Back was held.
        navigate { destination = "settings"; current = { settings() }; settings(); refreshNavigation() }
        if (flix) body.post { if (!focusController.first()) wantsContentFocus = true }
    }
    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        touchedSinceResume = true
        // The details page faded away for its trailer: a tap brings it back (and isn't passed on as a click).
        if (trailerFullscreen == null && detailsTrailerChrome.touch(event)) return true
        // A tap during the auto-play countdown stops it (the tapped link, if any, still opens).
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN && autoplayCountdown != null && cancelAutoplayCountdown()) toast(getString(R.string.t_auto_play_stopped_choose_a_link))
        return super.dispatchTouchEvent(event)
    }

    /** The stream is being opened for another app (Kodi, Just Player…): Back cancels it. */
    private var externalOverlay: ExternalOpeningOverlay? = null
    @Volatile private var externalCancelled = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        touchedSinceResume = true
        if (trailerFullscreen != null && (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE)) {
            if (event.action == KeyEvent.ACTION_UP) exitTrailerFullscreen()
            return true
        }
        val back = event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE
        externalOverlay?.takeIf { it.showing }?.let { overlay ->
            if (back && event.action == KeyEvent.ACTION_DOWN) { externalCancelled = true; overlay.dismiss(); externalOverlay = null; swallowBackUp = true }
            return true                                                    // nothing else reacts while it opens
        }
        if (swallowBackUp && back && event.action == KeyEvent.ACTION_UP) { swallowBackUp = false; return true }
        // Any key during the auto-play countdown stops it; Back stops it without leaving the link list.
        if (event.action == KeyEvent.ACTION_DOWN && autoplayCountdown != null && cancelAutoplayCountdown()) {
            toast(getString(R.string.t_auto_play_stopped_choose_a_link))
            if (back) { swallowBackUp = true; return true }
        }
        if (back && event.action == KeyEvent.ACTION_DOWN && clearSourceFilter?.invoke() == true) { swallowBackUp = true; return true }
        if (detailsTrailerChrome.key(event)) return true
        if (backHold.intercept(event)) return true
        // Show page: one Down from the buttons goes to the next episode's card (and brings the season tabs into view).
        if (flix && event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            val target = episodeDownTarget; val actions = episodeActions
            if (target != null && actions != null && target.isAttachedToWindow && actions.isAttachedToWindow && actions.findFocus() != null) {
                target.requestFocus(); return true
            }
        }
        // Holding the D-pad on Home moves at a readable pace instead of racing ahead of the scroll.
        if (flix && isHome && event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 && ::body.isInitialized && body.hasFocus() && event.keyCode in setOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            val now = android.os.SystemClock.uptimeMillis()
            // Up and down step a whole shelf with a short scroll (HOME_ROW_SCROLL_MS), so they can repeat nearly as fast as sideways.
            val gap = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 150 else 140
            if (now - lastRepeatAt < gap) return true
            lastRepeatAt = now
        }
        // A held ◀/▶ makes the shelf flow at an even speed instead of easing to a stop between steps.
        if (event.action == KeyEvent.ACTION_DOWN && (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT))
            sideHeld = event.repeatCount > 0
        if (event.keyCode == KeyEvent.KEYCODE_MENU && InAppPlaybackSession.hasActive()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) playbackOptions()
            return true
        }
        // The TV Guide moves between its top buttons and its grid itself: the page-wide Up/Down below would take those keys.
        if (event.action == KeyEvent.ACTION_DOWN && guideKeys?.invoke(event) == true) return true
        if (event.action == KeyEvent.ACTION_DOWN && ::focusController.isInitialized) {
            val direction = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
                KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
                KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                else -> null
            }
            if (direction != null && miniFocus?.route(direction, currentFocus) == true) return true
            if (flix && (direction == View.FOCUS_UP || direction == View.FOCUS_DOWN)) {
                // The menu stops at its first and last entries instead of leaving for the content.
                val menu = navigationViews.values.filter { it.isShown }.sortedBy { it.top }
                val index = menu.indexOfFirst { it.hasFocus() }
                if (index >= 0) {
                    val next = menu.getOrNull(index + if (direction == View.FOCUS_DOWN) 1 else -1) ?: return true
                    next.requestFocus(); return true
                }
            }
            // Settings: from any setting under the section cards, Right and Left go straight to the next and previous
            // section (focus on its card, at the top); Left on the first section opens the menu. Up from the top setting
            // returns to the shown section's card instead of jumping diagonally onto another one.
            if (destination == "settings" && direction != null && direction != View.FOCUS_DOWN && inSettingsContent(currentFocus)) {
                val target = focusController.next(direction)
                val ontoCard = (target?.tag as? String)?.startsWith("settings-section:") == true
                when {
                    direction == View.FOCUS_RIGHT || direction == View.FOCUS_LEFT -> {
                        val index = settingsSections.indexOfFirst { it.first == settingsSection }
                        val next = settingsSections.getOrNull(index + if (direction == View.FOCUS_RIGHT) 1 else -1)?.first
                        if (next == null) {
                            if (direction == View.FOCUS_LEFT && theme.layout.navigation == NavigationPlacement.LEFT_RAIL) {
                                if (flix) openMenu() else navigationViews[destination]?.requestFocus()
                            }
                            return true
                        }
                        settingsChoose?.invoke(next)
                        body.findViewWithTag<View>("settings-section:$next")?.requestFocus()
                        scroller.smoothScrollTo(0, 0)
                        return true
                    }
                    ontoCard || target == null -> {
                        body.findViewWithTag<View>("settings-section:$settingsSection")?.requestFocus()
                        scroller.smoothScrollTo(0, 0)
                        return true
                    }
                }
            }
            // A shelf ends at its last card ("See all"); with poster cards Right there goes back to the shelf's first
            // title (never to another row, even when a card of the next row lies further right).
            if (direction == View.FOCUS_RIGHT && body.hasFocus() && atRowEnd(currentFocus)) {
                if (flix && ThemeSpec.posterSize.isNotEmpty()) shelfOf(currentFocus)?.let { row ->
                    row.setTag(R.id.pov_row_wrap, true)
                    (0 until row.childCount).map(row::getChildAt).firstOrNull { it.isShown && (it.isFocusable || it.hasFocusable()) }?.requestFocus()
                }
                return true
            }
            if (flix && direction == View.FOCUS_RIGHT && body.hasFocus() && focusController.next(direction) == null) return true
            if (body.hasFocus() && direction != null && focusController.next(direction) == null) {
                val leaving = (theme.layout.navigation == NavigationPlacement.TOP_BAR && direction == View.FOCUS_UP) ||
                    (theme.layout.navigation == NavigationPlacement.LEFT_RAIL && direction == View.FOCUS_LEFT)
                if (leaving && (if (flix) openMenu() else (navigationViews["nowplaying"] ?: navigationViews[destination])?.requestFocus() == true)) {
                    if (direction == View.FOCUS_UP) scroller.scrollTo(0, 0)
                    return true
                }
            }
            if (body.hasFocus() && event.keyCode in setOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP))
                return focusController.move(if (event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) View.FOCUS_DOWN else View.FOCUS_UP)
            val entering = (theme.layout.navigation == NavigationPlacement.LEFT_RAIL && event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) ||
                (theme.layout.navigation == NavigationPlacement.TOP_BAR && event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
            if (entering && navigationViews.values.any { it.hasFocus() } && focusController.first()) return true
        }
        return super.dispatchKeyEvent(event)
    }

    private data class Destination(val key: String, val label: String, val screen: () -> Unit)
    /** On TV, Now playing heads the menu so the video is one press away; the phone's tab bar keeps it last. */
    private fun destinations(): List<Destination> {
        val pages = listOf(
            Destination("home", getString(R.string.t_home)) { home() }, Destination("movie", getString(R.string.t_movies)) { catalogPage("movie") },
            Destination("series", getString(R.string.t_shows)) { catalogPage("series") }, Destination("anime", getString(R.string.t_anime)) { animePage() }) +
            // Live TV only appears once a catalog add-on with live channels is picked (Settings → Home rows).
            (if (!publicPreview && liveSources().isNotEmpty()) listOf(Destination("live", getString(R.string.live_tv)) { livePage() }) else emptyList()) + listOf(
            Destination("library", getString(R.string.t_library)) { selectedCloud() }, Destination("search", getString(R.string.t_search)) { search() },
            Destination("wetrakr", wetrakr.name) { weTrakrPage() }, Destination("settings", getString(R.string.t_settings)) { settings() })
        // TV: Search heads the menu, one press above Home, wherever the menu is opened.
        val ordered = if (DeviceLayout.tv) pages.sortedBy { if (it.key == "search") 0 else 1 } else pages
        if (publicPreview || !InAppPlaybackSession.hasActive()) return ordered
        val playing = Destination("nowplaying", getString(R.string.t_now_playing)) { returnToVideo() }
        return if (DeviceLayout.tv) listOf(playing) + ordered else ordered + playing
    }

    /** Status bar height on the phone (0 on TV), added to each page's top padding. */
    private var systemTop = 0
    private var statusScrim: View? = null

    private fun shell() {
        heroTrailer?.stop(); heroTrailer = null
        miniPlayer?.let(InAppPlaybackSession::detachPlayerView)
        miniPlayer = null; miniFrame = null; miniLabel = null; miniFocus = null
        navigationViews.clear(); rail = null; railExpanded = false; railLabels.clear(); notice = null
        shellRoot = FrameLayout(this).apply { setBackgroundColor(bg); clipChildren = false }
        // Flix draws the page colour once from the window, and the backdrop as one pre-shaded image.
        if (flix) { window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(bg)); shellRoot.background = null }
        heroBackdrop = FrameLayout(this).apply { visibility = View.GONE }
        backdropArt = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        heroBackdrop.addView(backdropArt, FrameLayout.LayoutParams(-1, -1))
        sourcesArt = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE }
        heroBackdrop.addView(sourcesArt, FrameLayout.LayoutParams(-1, -1))
        sourcesScrim = View(this).apply { visibility = View.GONE }
        heroBackdrop.addView(sourcesScrim, FrameLayout.LayoutParams(-1, -1))
        if (!flix) {
            heroBackdrop.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(bg, withAlpha(bg, 180), Color.TRANSPARENT)) }, FrameLayout.LayoutParams(-1, -1))
            heroBackdrop.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(bg, Color.TRANSPARENT, Color.TRANSPARENT)) }, FrameLayout.LayoutParams(-1, -1))
        }
        // The flix layout keeps a full-screen living backdrop behind every row.
        shellRoot.addView(heroBackdrop, FrameLayout.LayoutParams(-1, if (flix) -1 else dp(325)))
        scroller = TvScrollView(this) { !(flix && featurePage) }.apply { isFillViewport = true; isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false }
        body = CullingLinearLayout(this, resources.displayMetrics.heightPixels / 2).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        scroller.addView(body)
        focusController = TvFocusController(body, scroller, ::placeFlixRow) {
            val rect = android.graphics.Rect()
            miniFrame?.takeIf { it.isShown && it.getGlobalVisibleRect(rect) }?.let { rect }
        }
        scroller.setOnScrollChangeListener { _, _, y, _, _ ->
            // The feature copy stays pinned while rows slide beneath it.
            statusScrim?.alpha = (y / dp(40).toFloat()).coerceIn(0f, 1f)
            // On the phone the banner and its copy scroll away with the page.
            // The link list's art stays put behind the list.
            if (flix && DeviceLayout.tv) featureHero()?.translationY = y.toFloat() else if (!sourcesPage) placePhoneBanner(y)
            // The phone's trailer scrolls with the banner and stops by itself once it is off screen.
            if (DeviceLayout.tv) heroTrailer?.stop()
            body.removeCallbacks(trailerAfterScroll); body.postDelayed(trailerAfterScroll, 400)
            body.invalidate()
            checkAutoMore()
        }
        val layout = theme.layout
        shellRoot.addView(scroller, FrameLayout.LayoutParams(-1, -1).apply {
            leftMargin = dp(layout.railWidthDp + layout.contentInsetDp)
            rightMargin = dp(layout.contentInsetDp)
            topMargin = dp(layout.headerHeightDp)
            if (layout.navigation == NavigationPlacement.BOTTOM_BAR) bottomMargin = dp(BOTTOM_BAR_HEIGHT)
        })
        if (layout.navigation == NavigationPlacement.BOTTOM_BAR) {
            // A floating pill: five tabs, the current one a brand-coloured pill with its name, the rest icons only.
            val bar = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(6), 0, dp(6), 0); elevation = dp(12).toFloat()
                background = GradientDrawable().apply { cornerRadius = dp(PILL_BAR_HEIGHT / 2).toFloat(); setColor(0xF2161616.toInt()); setStroke(dp(1), 0x1FFFFFFF) }
            }
            shellRoot.addView(bar, FrameLayout.LayoutParams(-1, dp(PILL_BAR_HEIGHT), Gravity.BOTTOM).apply {
                leftMargin = dp(14); rightMargin = dp(14); bottomMargin = dp(BOTTOM_BAR_HEIGHT - PILL_BAR_HEIGHT - 2)
            })
            pillBar = bar
            phoneTabs().forEach { tab -> bar.addView(pillTab(tab), LinearLayout.LayoutParams(0, -1, 1f)) }
        } else if (layout.navigation == NavigationPlacement.LEFT_RAIL) {
            val rail = column().apply {
                setPadding(dp(12), dp(22), dp(1), dp(13))
                background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(bg, withAlpha(bg, 235)))
            }
            if (flix) {
                // Hidden until Back or Left from the first column; it then slides in over the content.
                rail.setPadding(dp(14), dp(20), dp(8), dp(13)); rail.background = railBackground(false); this.rail = rail
                rail.visibility = View.VISIBLE; rail.clipChildren = true
            }
            shellRoot.addView(rail, FrameLayout.LayoutParams(dp(layout.railWidthDp), -1))
            if (flix) rail.addView(logo(), margin(40, 40, bottom = 34).apply { leftMargin = dp(10) })
            else rail.addView(logo(), margin(61, 58, bottom = 24).apply { leftMargin = dp(10) })
            destinations().forEach { target -> rail.addView(navigation(target, false), margin(-1, 35, bottom = 4)) }
            rail.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        } else {
            val header = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(layout.contentInsetDp), dp(5), dp(16), dp(5))
            }
            shellRoot.addView(header, FrameLayout.LayoutParams(-1, dp(layout.headerHeightDp)))
            header.addView(logo(), margin(45, 45, right = 22))
            destinations().forEach { target -> header.addView(navigation(target, true), LinearLayout.LayoutParams(0, dp(38), 1f)) }
        }
        if (DeviceLayout.phone) shellRoot.setOnApplyWindowInsetsListener { root, insets ->
            // Android 15 draws apps edge to edge: Home's banner may sit under the status bar, but page
            // titles move below it, and the tab bar, mini player and notices stay above the gesture bar.
            @Suppress("DEPRECATION") val top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION") val bottom = insets.systemWindowInsetBottom
            root.setPadding(0, 0, 0, bottom)
            statusScrim?.let { scrim -> if (scrim.layoutParams.height != top) scrim.layoutParams = scrim.layoutParams.apply { height = top } }
            castButton?.let { button ->
                val params = button.layoutParams as FrameLayout.LayoutParams
                if (params.topMargin != top + dp(10)) { params.topMargin = top + dp(10); button.layoutParams = params }
            }
            if (top != systemTop) {
                if (!isHome) body.setPadding(body.paddingLeft, body.paddingTop + top - systemTop, body.paddingRight, body.paddingBottom)
                systemTop = top
            }
            insets
        }
        statusScrim = if (DeviceLayout.phone) View(this).apply { setBackgroundColor(bg); alpha = 0f; elevation = dp(5).toFloat() }
            .also { shellRoot.addView(it, FrameLayout.LayoutParams(-1, systemTop, Gravity.TOP)) } else null
        castButton = if (BuildConfig.MOBILE && !DeviceLayout.tv) ImageView(this).apply {
            setImageResource(if (Casting.connected()) R.drawable.pov_ic_cast_connected else R.drawable.pov_ic_cast)
            // A bare icon like other apps' Cast buttons; the tap ripple is the only feedback.
            setPadding(dp(9), dp(9), dp(9), dp(9)); elevation = dp(8).toFloat()
            background = android.util.TypedValue().let { value ->
                this@MainActivity.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true)
                getDrawable(value.resourceId)
            }
            contentDescription = getString(R.string.t_cast_button); isClickable = true; setOnClickListener { castDialog() }
        }.also { shellRoot.addView(it, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.TOP or Gravity.END).apply { topMargin = systemTop + dp(10); rightMargin = dp(12) }) }
        else null
        updateCastButton()
        castBar = if (castButton != null) castBar().also { bar ->
            shellRoot.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
                leftMargin = dp(14); rightMargin = dp(14); bottomMargin = dp(BOTTOM_BAR_HEIGHT + 6)
            })
        } else null
        updateCastBar()
        setContentView(shellRoot)
        refreshNavigation()
        if (resumed) updateMiniPlayer()
    }

    private fun logo() = ImageView(this).apply {
        setImageResource(R.drawable.pov_logo); scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "POV"
    }

    private fun navigation(target: Destination, top: Boolean): View {
        val frame = FrameLayout(this).apply {
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; contentDescription = target.label
            tag = "nav:${target.key}"
        }
        val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        if (!top) {
            line.addView(NavigationIconView(this, target.key, muted), margin(19, 19, right = 12))
            line.setPadding(dp(11), 0, 0, 0)
        } else line.gravity = Gravity.CENTER
        val label = text(target.label, if (top) 12 else 12, muted)
        if (flix && !top) {
            label.visibility = if (railExpanded) View.VISIBLE else View.GONE; label.maxLines = 1; railLabels += label
        }
        if (target.key == "wetrakr" && wetrakr is WeTrakrApi && !(flix && !top)) {
            if (!top && line.childCount > 0) line.removeViewAt(0)
            line.addView(ImageView(this).apply {
                setImageResource(R.drawable.wetrakr_logo)
                scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = getString(R.string.t_wetrakr)
            }, LinearLayout.LayoutParams(if (top) dp(85) else -1, dp(26)))
        } else line.addView(label, LinearLayout.LayoutParams(-2, -2))
        frame.addView(line, FrameLayout.LayoutParams(-1, -1))
        val indicator = View(this).apply { tag = "indicator"; background = rounded(accent, 2) }
        frame.addView(indicator, if (top) FrameLayout.LayoutParams(dp(31), dp(2), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            else FrameLayout.LayoutParams(dp(3), dp(29), Gravity.START or Gravity.CENTER_VERTICAL))
        fun paint(focused: Boolean) {
            val selected = destination == target.key
            val color = if (selected || focused) ink else muted
            label.setTextColor(color); label.typeface = Typeface.create("sans-serif", if (selected) Typeface.BOLD else Typeface.NORMAL)
            for (index in 0 until line.childCount) (line.getChildAt(index) as? NavigationIconView)?.tint = color
            indicator.visibility = if (selected) View.VISIBLE else View.INVISIBLE
            if (flix) {
                frame.background = rounded(if (focused) theme.palette.navSelected else Color.TRANSPARENT, 4)
                frame.foreground = null
                return
            }
            frame.background = rounded(if (focused || (!top && selected)) theme.palette.navSelected else Color.TRANSPARENT, 7)
            frame.foreground = if (focused) FocusRingDrawable(accent, dp(7).toFloat(), true, dp(1).toFloat()) else null
        }
        frame.setOnFocusChangeListener { _, focused -> paint(focused) }
        frame.setOnClickListener { openDestination(target) }
        navigationViews[target.key] = frame
        paint(false)
        return frame
    }

    private fun openDestination(target: Destination) {
        if (target.key == "search" || target.key == "nowplaying") target.screen()
        else {
            if (target.key != "home") retainHome()
            destination = target.key; backStack.clear(); current = target.screen; onLinksPage = false; updateCastButton(); current(); refreshNavigation()
            // The chosen page takes focus and the menu tucks away; pages still loading claim it when ready.
            if (flix && DeviceLayout.tv) body.post { if (!focusController.first()) wantsContentFocus = true }
        }
    }

    /** Phone navigation: an icon over a short label, the current tab in white. */
    private fun bottomNavigation(target: Destination): View {
        val cell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; isClickable = true
            tag = "nav:${target.key}"; contentDescription = target.label
            background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), null, null)
        }
        val icon = NavigationIconView(this, target.key, muted)
        cell.addView(icon, margin(21, 21))
        val label = text(if (target.key == "nowplaying") getString(R.string.t_playing) else target.label, 9, muted).apply { maxLines = 1; gravity = Gravity.CENTER }
        cell.addView(label, margin(-2, -2, top = 3))
        fun paint() {
            val color = if (destination == target.key) ink else muted
            label.setTextColor(color); icon.tint = color
            label.typeface = Typeface.create("sans-serif", if (destination == target.key) Typeface.BOLD else Typeface.NORMAL)
        }
        // refreshNavigation() repaints every tab through this listener.
        cell.setOnFocusChangeListener { _, _ -> paint() }
        cell.setOnClickListener { openDestination(target) }
        navigationViews[target.key] = cell
        paint()
        return cell
    }

    /** The phone's floating tab bar, and the Movies | Shows | Anime switch over the Browse pages. */
    private var pillBar: LinearLayout? = null
    private var browseSwitch: LinearLayout? = null

    private class PhoneTab(val key: String, val label: String, val icon: String, val open: () -> Unit)

    private fun phoneTabs(): List<PhoneTab> = listOf(
        PhoneTab("home", getString(R.string.t_home), "home") { openTab("home") },
        PhoneTab("search", getString(R.string.t_search), "search") { openTab("search") },
        PhoneTab("browse", getString(R.string.t_browse), "movie") { openTab(getSharedPreferences("pov_ui", 0).getString("browse_tab", "movie") ?: "movie") },
        PhoneTab("library", getString(R.string.t_library), "library") { openTab("library") },
        PhoneTab("more", getString(R.string.t_more), "more") { showMoreSheet() })

    private fun openTab(key: String) { destinations().firstOrNull { it.key == key }?.let(::openDestination) }

    /** Which of the five tabs the page on screen belongs to. */
    private fun activeTab() = when (destination) { in BROWSE_KEYS -> "browse"; "wetrakr", "settings", "live" -> "more"; else -> destination }

    private fun pillTab(tab: PhoneTab): View {
        val cell = LinearLayout(this).apply {
            gravity = Gravity.CENTER; isClickable = true; tag = "nav:${tab.key}"; contentDescription = tab.label
        }
        val pill = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(14), 0) }
        val icon = NavigationIconView(this, tab.icon, muted)
        pill.addView(icon, margin(21, 21))
        val label = text(tab.label, 13, Color.WHITE, true).apply { maxLines = 1 }
        pill.addView(label, margin(-2, -2).apply { leftMargin = dp(7) })
        cell.addView(pill, LinearLayout.LayoutParams(-2, dp(40)))
        fun paint() {
            val on = activeTab() == tab.key
            pill.background = if (on) rounded(accent, 20) else null
            icon.tint = if (on) Color.WHITE else muted
            label.visibility = if (on) View.VISIBLE else View.GONE
            (cell.layoutParams as? LinearLayout.LayoutParams)?.let { if (it.weight != (if (on) 2.2f else 1f)) { it.weight = if (on) 2.2f else 1f; cell.layoutParams = it } }
        }
        cell.setOnFocusChangeListener { _, _ -> paint() }
        cell.setOnClickListener { tab.open() }
        navigationViews[tab.key] = cell
        cell.post { paint() }
        return cell
    }

    /** More: the tracker and Settings, in a sheet over the tab bar. */
    private fun showMoreSheet() {
        val dialog = android.app.Dialog(this)
        val list = column().apply {
            setPadding(dp(8), dp(10), dp(8), dp(10))
            background = rounded(0xFF1A1A1A.toInt(), 22)
        }
        (listOfNotNull(("live" to getString(R.string.live_tv)).takeIf { !publicPreview && liveSources().isNotEmpty() }) +
            listOf("wetrakr" to wetrakr.name, "settings" to getString(R.string.t_settings))).forEach { (key, name) ->
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), 0); isClickable = true
                background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE, 14))
                setOnClickListener { dialog.dismiss(); openTab(key) }
            }
            row.addView(NavigationIconView(this, key, if (destination == key) accent else ink), margin(22, 22))
            row.addView(text(name, 16, if (destination == key) accent else ink, destination == key), margin(-2, -2).apply { leftMargin = dp(16) })
            list.addView(row, margin(-1, 52))
        }
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(list)
        dialog.window?.let { window ->
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            window.setGravity(Gravity.BOTTOM)
            window.setLayout(resources.displayMetrics.widthPixels - dp(28), -2)
            window.attributes = window.attributes.apply { y = dp(BOTTOM_BAR_HEIGHT + 6) }
        }
        dialog.show()
    }

    /** Phone Browse pages: a Movies | Shows | Anime switch at the top. */
    private fun updateBrowseSwitch() {
        if (theme.layout.navigation != NavigationPlacement.BOTTOM_BAR || !::shellRoot.isInitialized) return
        val show = destination in BROWSE_KEYS && backStack.isEmpty()
        if (!show) { browseSwitch?.visibility = View.GONE; return }
        val switch = browseSwitch ?: LinearLayout(this).apply {
            setPadding(dp(4), dp(4), dp(4), dp(4)); elevation = dp(8).toFloat()
            background = rounded(0xD9161616.toInt(), 20)
            listOf("movie" to getString(R.string.t_movies), "series" to getString(R.string.t_shows), "anime" to getString(R.string.t_anime)).forEach { (key, name) ->
                addView(text(name, 13, Color.WHITE, true).apply {
                    tag = key; gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); isClickable = true
                    setOnClickListener {
                        if (destination == key) return@setOnClickListener
                        getSharedPreferences("pov_ui", 0).edit().putString("browse_tab", key).apply()
                        openTab(key)
                    }
                }, LinearLayout.LayoutParams(-2, dp(32)))
            }
            shellRoot.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = systemTop + dp(8) })
            browseSwitch = this
        }
        for (i in 0 until switch.childCount) {
            val segment = switch.getChildAt(i) as TextView
            val on = segment.tag == destination
            segment.background = if (on) rounded(accent, 16) else null
            segment.setTextColor(if (on) Color.WHITE else muted)
        }
        (switch.layoutParams as? FrameLayout.LayoutParams)?.let { if (it.topMargin != systemTop + dp(8)) { it.topMargin = systemTop + dp(8); switch.layoutParams = it } }
        switch.visibility = View.VISIBLE
        switch.bringToFront()
    }

    private fun refreshNavigation() {
        pillBar?.let { android.transition.TransitionManager.beginDelayedTransition(it, android.transition.ChangeBounds().setDuration(180)) }
        updateBrowseSwitch()
        // Rebuilding a nav cell's state does not steal focus from remote navigation.
        navigationViews.values.forEach { view -> view.onFocusChangeListener?.onFocusChange(view, view.hasFocus()) }
    }

    private var retainedHome: RetainedPage? = null
    private var retainedHomeAt = 0L
    /** Keeps the built Home page (from screen or from the back stack) when the menu leads elsewhere. */
    private fun retainHome() {
        val page = if (isHome && pendingLoads[generation].orZero() == 0) retainPage() else backStack.firstOrNull { it.retained?.home == true }?.retained
        if (page != null) { retainedHome = page; retainedHomeAt = android.os.SystemClock.elapsedRealtime() }
    }
    private fun retainPage() = RetainedPage(
        (0 until body.childCount).map(body::getChildAt), intArrayOf(body.paddingLeft, body.paddingTop, body.paddingRight, body.paddingBottom),
        isHome, generation, heroBackdrop.visibility, heroBackdrop.layoutParams.height, backdropArt.drawable, backdropArt.tag as? String, pageRevision(), sourcesPage)
    private fun restorePage(cached: RetainedPage) {
        stopGuidePreview()
        homeTrailerFocus = null
        heroTrailer?.stop()
        generation = cached.generation; resolvingGeneration = null; isHome = cached.home; featurePage = cached.home; flixScrollTarget = -1
        focusController.reset(); body.removeAllViews()
        body.animate().cancel(); body.alpha = 1f; body.translationY = 0f
        body.setPadding(cached.padding[0], cached.padding[1], cached.padding[2], cached.padding[3])
        cached.children.forEach { (it.parent as? ViewGroup)?.removeView(it); body.addView(it) }
        heroBackdrop.animate().cancel(); heroBackdrop.alpha = 1f; heroBackdrop.scaleX = 1f; heroBackdrop.scaleY = 1f
        heroBackdrop.visibility = cached.heroVisibility; heroBackdrop.layoutParams.height = cached.heroHeight
        if (cached.sources && flix) { sourcesPage = true; sourcesLayers() } else leaveSourcesBackdrop()
        placeBackdrop(home = cached.home)
        backdropArt.tag = cached.heroAddress; backdropArt.setImageDrawable(cached.heroArt)
        backdropArt.setTag(R.id.pov_backdrop_key, cached.heroAddress?.let { if (cached.home) "backdrop-corner:$it" else "backdrop:$it" })
        if (cached.heroArt == null) cached.heroAddress?.let { image(backdropArt, it) }
        heroBackdrop.requestLayout(); featureShown = null; backdropArt.alpha = 1f
        body.post { refreshHeroTrailer() }
        // A kept Home from before playback: its Continue Watching row catches up now that it is on screen again.
        if (cached.home && continueStale) body.post { refreshContinueAfterPlayback() }
    }

    /**
     * Refills Continue Watching after playback, even under focus. A tracker records the stop a few seconds after the
     * player closes, so a Home shown soon after closing is refreshed once more a little later.
     */
    private fun refreshContinueAfterPlayback() {
        if (isDestroyed || !isHome || publicPreview) return
        if (!wetrakr.connected() && localContinueRow == null) { if (homeRevision != pageRevision()) home(); return }
        refreshContinue?.invoke(true)
        if (wetrakr.connected() && android.os.SystemClock.elapsedRealtime() - playerClosedAt < 9_000)
            body.postDelayed({ if (!isDestroyed && isHome) refreshContinue?.invoke(true) }, 6_000)
    }

    private fun navigate(screen: () -> Unit) {
        val retained = if (pendingLoads[generation].orZero() == 0) retainPage() else null
        backStack.addLast(NavigationSnapshot(current, focusController.capture(), destination, retained))
        while (backStack.count { it.retained != null } > 4) {
            val oldest = backStack.indexOfFirst { it.retained != null }; backStack[oldest] = backStack[oldest].copy(retained = null)
        }
        pendingFocus = null; current = screen; onLinksPage = false; updateCastButton(); screen()
    }

    private fun Int?.orZero() = this ?: 0
    private fun pageRevision() = java.security.MessageDigest.getInstance("SHA-256").digest(
        listOf(theme.id, wetrakr.accountRevision(), wetrakr.connected().toString(), store.get("offcloud.key"), store.get("torbox.token"), store.get("wetrakr.home_liked_opt_in"), store.get("sources.endpoint"), store.get(SourceProviders.KEY), store.get(TMDB_KEY), store.get(TMDB_REGION), TmdbCatalog.language, store.get(TVDB_KEY), store.get(TVDB_SHOWS), store.get(RESUME_CARDS), store.get(CatalogAddons.KEY), homeRows.revision, PosterServices.active.let { "${it.service}|${it.key}|${it.custom}|${it.profile}|${it.base}" }, posterQuality,
            // Without a tracker, Home and title pages show local progress, so a kept copy is stale once something was watched.
            if (publicPreview || wetrakr.connected()) "" else history.continueRevision()).joinToString("\u0000").toByteArray()
    ).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun focusAfterRender(id: Int) {
        body.post {
            if (id != generation || isDestroyed) return@post
            val restore = pendingFocus
            if (restore != null) {
                // Back to a page rebuilt from scratch (Home not kept): its rows arrive one load at a time, so the card
                // the viewer left from may not exist yet. Keep waiting while loads are pending instead of falling back
                // to the first card, which scrolled Home to its top; only a card that never comes falls back.
                if (focusController.restore(restore)) { pendingFocus = null; wantsContentFocus = false }
                else if (pendingLoads[id].orZero() > 0) Unit
                else if (focusController.restore(null)) { pendingFocus = null; wantsContentFocus = false }
            } else if (wantsContentFocus && !focusController.hasVisibleLeafFocus()) {
                if (focusController.restore(null)) wantsContentFocus = false
            }
        }
    }
    private fun page(title: String, subtitle: String = ""): Int {
        clearPickedTile(); exitTrailerFullscreen(); showTrailerFullscreenButton(false)
        stopGuidePreview(); liveListing = { emptyList() }; zapOpen = null
        body.post { updateBrowseSwitch() }
        // Leaving the link list stops its auto-play countdown; the list re-rendering itself keeps it.
        if (!renderingSearch) cancelAutoplayCountdown()
        homeTrailerFocus = null
        heroTrailer?.stop()
        generation = ++pageSequence; resolvingGeneration = null; isHome = false; featurePage = false; wantsContentFocus = true; flixScrollTarget = -1
        featureHandler.removeCallbacksAndMessages(null); featureShown = null; backdropArt.alpha = 1f
        bottomAligner?.let(body::removeOnLayoutChangeListener); bottomAligner = null
        for (index in 0 until body.childCount) body.getChildAt(index).animate().cancel()
        heroBackdrop.animate().cancel(); heroBackdrop.alpha = 1f; heroBackdrop.scaleX = 1f; heroBackdrop.scaleY = 1f
        focusController.reset(); body.removeAllViews(); heroBackdrop.visibility = View.GONE; leaveSourcesBackdrop()
        body.animate().cancel(); body.alpha = 1f; body.translationY = 0f
        body.setPadding(0, systemTop + dp(when (theme.layout.navigation) { NavigationPlacement.LEFT_RAIL -> 63; NavigationPlacement.BOTTOM_BAR -> 16; else -> 15 }), 0, contentBottomPadding())
        scroller.scrollTo(0, 0); heroBackdrop.translationY = 0f
        if (title.isNotBlank()) body.addView(text(title, if (DeviceLayout.phone) 24 else 29, ink, true), margin(-1, -2, bottom = 5))
        if (subtitle.isNotBlank()) body.addView(text(subtitle, 12, muted), margin(-1, -2, bottom = 18))
        return generation
    }

    private fun home() {
        current = { home() }
        destination = "home"; refreshNavigation()
        val kept = retainedHome; retainedHome = null
        if (kept != null && kept.revision == pageRevision() && android.os.SystemClock.elapsedRealtime() - retainedHomeAt < HOME_KEEP_MS) {
            // Coming back through the menu shows the same Home at once, from the top.
            restorePage(kept); homeRevision = kept.revision
            scroller.scrollTo(0, 0)
            if (flix) {
                featureHero()?.let { hero -> hero.translationY = 0f; hero.findViewWithTag<View>("feature-actions")?.alpha = 1f }
                for (index in 0 until body.childCount) body.getChildAt(index).let { it.animate().cancel(); it.alpha = 1f }
            }
            if (homeMenuFocus) { homeMenuFocus = false; wantsContentFocus = false; openMenu() }
            else { wantsContentFocus = true; focusAfterRender(generation) }
            return
        }
        val id = page(""); isHome = true; featurePage = true; body.setPadding(0, 0, 0, contentBottomPadding())
        localContinueRow = null; homeRevision = pageRevision()
        val remoteHome = !publicPreview && wetrakr.connected()
        val recent = if (publicPreview || remoteHome) emptyList() else history.continueWatching()
        // Something in progress: the feature trims so the first screen ends on a complete row.
        val compact = flix && if (remoteHome) !cachedContinueWatching().isNullOrEmpty() else recent.isNotEmpty()
        fun render(shelves: List<CatalogApi.HomeShelf>) {
            // Shelves saved before the Top 10 lineup still name their charts "Popular …".
            val movies = (shelves.firstOrNull { it.title == TOP10_MOVIES } ?: shelves.firstOrNull { it.title == "Popular Movies" })?.items.orEmpty()
            val series = (shelves.firstOrNull { it.title == TOP10_SHOWS } ?: shelves.firstOrNull { it.title == "Popular Shows" })?.items.orEmpty()
            val rotation = if (flix) (0 until 10).flatMap { listOfNotNull(movies.getOrNull(it), series.getOrNull(it)) } else emptyList()
            (movies.firstOrNull() ?: shelves.firstOrNull { it.items.isNotEmpty() }?.items?.firstOrNull())?.let { if (flix) streamingHero(it, true, rotation, compact) else hero(it) }
            if (remoteHome) { homeContinueWatching(id); homeUpNext(id) } else {
                runCatching { android.util.Log.i("PovUpNext", "no tracker connected: no Up Next row") }
                if (recent.isNotEmpty()) resumeRow(recent)
            }
            if (flix && !compact) {
                rankedRow(getString(R.string.t_top_10_movies), movies)
                rankedRow(getString(R.string.t_top_10_shows), series)
            }
            var topTenPending = flix && compact
            shelves.filter { it.title != TOP10_MOVIES && it.title != TOP10_SHOWS }.forEach { shelf ->
                if (shelf.id.startsWith(LIKED_ROW)) { likedShelf(id, shelf.id); return@forEach }
                if (shelf.items.isNotEmpty()) {
                    mediaRow(shelfTitle(shelf.title), shelf.items, seeAll = if (rowPageable(shelf.id)) ({ navigate { rowGrid(shelf) } }) else null)
                    // With Continue Watching on the first screen, the tall Top 10 shelves follow the first regular row.
                    if (topTenPending) { topTenPending = false; rankedRow(getString(R.string.t_top_10_movies), movies); rankedRow(getString(R.string.t_top_10_shows), series) }
                } else {
                    body.addView(button("${shelfTitle(shelf.title)}  ›") { navigate { shelfGrid(shelfTitle(shelf.title), shelf.items) } }
                        .apply { tag = "shelf:${shelf.title}" }, margin(-1, 40, top = 10, bottom = 7))
                    body.addView(text(if (shelf.unavailable) getString(R.string.t_this_catalog_is_temporarily_unavailable) else getString(R.string.t_no_titles_returned_for_this_catalog), 13, muted))
                    if (shelf.unavailable) body.addView(button(getString(R.string.t_retry_x, shelfTitle(shelf.title))) { home() }, margin(240, 38, bottom = 10))
                }
            }
            if (!publicPreview && wetrakr.connected() && store.get("wetrakr.home_liked_opt_in") == "true") homeLikedLists(id)
            // Credits live in Settings → About; Home ends at its last shelf. The feature's Play starts focused.
            body.post { dismissSplash() }
            if (flix) warmUpHome((movies.take(3) + series.take(3) + shelves.filter { it.title != TOP10_MOVIES && it.title != TOP10_SHOWS }
                .take(2).flatMap { it.items.take(2) }).distinct())
            if (flix) {
                if (homeMenuFocus) { homeMenuFocus = false; wantsContentFocus = false; if (navigationViews.values.none { it.hasFocus() }) openMenu() } else focusAfterRender(id)
            }
        }
        // Home opens with the rows saved from the last visit (like Netflix and YouTube), then refreshes them quietly.
        val revision = shelfRevision()
        val saved = if (publicPreview || skipHomeRefresh) null else shelfCache.load(revision)
        val refreshed = skipHomeRefresh; skipHomeRefresh = false
        if (saved != null) {
            render(saved); focusAfterRender(id)
            worker.execute {
                val fresh = try { homeShelves() } catch (_: Exception) { return@execute }
                shelfCache.save(revision, fresh)
                runOnUiThread {
                    // New rows replace the saved ones only while the viewer is still at the top of Home; otherwise
                    // they wait for the next visit, so nothing moves under a browsing viewer.
                    if (id == generation && isHome && !isFinishing && !isDestroyed && scroller.scrollY == 0 &&
                        !HomeShelfCache.sameRows(saved, fresh)) { pendingShelves = fresh; skipHomeRefresh = true; home() }
                }
            }
        } else {
            val ready = pendingShelves.takeIf { refreshed }; pendingShelves = null
            if (ready != null) { render(ready); focusAfterRender(id) }
            else read(id, { homeShelves().also { if (!publicPreview) shelfCache.save(revision, it) } }) { shelves -> render(shelves) }
        }
    }

    private val shelfCache by lazy { HomeShelfCache(java.io.File(filesDir, "home_shelves.json")) }
    private var skipHomeRefresh = false
    private var pendingShelves: List<CatalogApi.HomeShelf>? = null
    /** Saved rows belong to one catalog setup: changing the TMDB key, country or theme starts fresh. */
    private fun shelfRevision() = java.security.MessageDigest.getInstance("SHA-256")
        .digest(listOf(SHELF_SET_VERSION, theme.id, store.get(TMDB_KEY), tmdbRegion(), store.get(CatalogAddons.KEY), store.get(MdbListLists.LISTS_KEY), store.get(MdbListRatings.KEY).isNotBlank(), homeRows.revision).joinToString("\u0000").toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun cachedContinueWatching(): List<Pair<PlaybackIdentity, Double>>? = try {
        org.json.JSONObject(store.get(CONTINUE_CACHE)).takeIf { it.optString("revision") == wetrakr.accountRevision() }?.optJSONArray("items")?.let { items ->
            (0 until items.length()).map { index -> items.getJSONObject(index).let { PlaybackIdentity.fromJson(it.getJSONObject("id")) to it.getDouble("percent") } }
        }
    } catch (_: Exception) { null }

    /**
     * Home's lineup. Top 10 is a daily chart: TMDB Trending Today with a key, Queued Up's global trending without one
     * (Cinemeta's new releases if Queued Up is down). Latest Releases come from Queued Up (falling back to TMDB's or
     * Cinemeta's newest), and no list used for Top 10 is shown again as a row.
     */
    private fun homeShelves(): List<CatalogApi.HomeShelf> {
        val key = if (publicPreview) "" else store.get(TMDB_KEY)
        val queued = QueuedUpCatalog(this)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
        try {
            fun ask(list: () -> List<MediaItemData>?) = pool.submit(java.util.concurrent.Callable { runCatching(list).getOrNull() })
            val trending = listOf("movie", "series").associateWith { type -> ask { queued.trending(type) } }
            val latest = listOf("movie", "series").associateWith { type -> ask { queued.latest(type) } }
            // The viewer's catalog add-ons load alongside; each is someone else's service, so a failure only marks its row.
            val addonTasks = if (publicPreview) emptyList() else catalogAddons.load().flatMap { addon -> addon.catalogs.filterNot { it.live }.map { catalog ->
                Triple(addon, catalog, pool.submit(java.util.concurrent.Callable { runCatching { catalogAddons.items(addon, catalog) } })) } }
            // MDBList lists the viewer picked (Settings → Home rows): one cached request each.
            val mdbTasks = if (publicPreview) emptyList() else mdbLists().map { list ->
                list to pool.submit(java.util.concurrent.Callable { runCatching { mdbListApi.items(list.id) } }) }
            // A slow Queued Up must not hold Home back; past this wait its rows use the fallbacks.
            fun answer(task: java.util.concurrent.Future<List<MediaItemData>?>?) =
                try { task?.get(6, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) { null }?.takeIf { it.isNotEmpty() }
            fun addonRows() = addonTasks.map { (addon, catalog, task) ->
                val result = try { task.get(8, java.util.concurrent.TimeUnit.SECONDS) } catch (failure: Exception) { Result.failure(failure) }
                CatalogApi.HomeShelf(catalog.name, catalog.type, result.getOrDefault(emptyList()), result.isFailure, CatalogAddons.rowId(addon, catalog))
            } + mdbTasks.map { (list, task) ->
                val result = try { task.get(8, java.util.concurrent.TimeUnit.SECONDS) } catch (failure: Exception) { Result.failure(failure) }
                CatalogApi.HomeShelf(list.name, "mixed", result.getOrDefault(emptyList()), result.isFailure, MdbListLists.rowId(list))
            }
            fun row(id: String, title: String, type: String, items: List<MediaItemData>) = CatalogApi.HomeShelf(title, type, items, id = id)
            fun CatalogApi.HomeShelf?.named(id: String) = this?.copy(id = id)
            if (key.isNotBlank()) {
                val tmdb = TmdbCatalog(this, key, tmdbRegion())
                val shelves = tmdb.homeShelves()
                if (shelves.any { !it.unavailable && it.items.isNotEmpty() }) {
                    fun shelf(title: String) = shelves.firstOrNull { it.title == title }
                    // Queued Up's lists are English only: in another metadata language each title is translated through TMDB.
                    fun newest(type: String) = answer(latest[type])?.let(tmdb::localizeAll) ?: runCatching { tmdb.discover(type, "", TmdbCatalog.SORT_NEWEST, 1) }.getOrDefault(emptyList())
                    return homeLineup(shelf("Trending Movies Today")?.items.orEmpty(), shelf("Trending Shows Today")?.items.orEmpty(), listOf(
                        row(ROW_LATEST_MOVIES, LATEST_MOVIES, "movie", newest("movie")), shelf("Now Playing in Cinemas").named(ROW_CINEMAS),
                        row(ROW_LATEST_SHOWS, LATEST_SHOWS, "series", newest("series")), shelf("Popular Movies").named(ROW_POPULAR_MOVIES),
                        shelf("Popular Shows").named(ROW_POPULAR_SHOWS)) + addonRows())
                }
                runOnUiThread { toast(getString(R.string.t_tmdb_is_unavailable_showing_cinemeta_catalogs)) }
            }
            val shelves = catalog.homeShelves()
            fun shelf(title: String) = shelves.firstOrNull { it.title == title }
            val newMovies = shelf("New Movies")?.items.orEmpty()
            val newShows = shelf("New Shows")?.items.orEmpty()
            return homeLineup(answer(trending["movie"]) ?: newMovies, answer(trending["series"]) ?: newShows, listOf(
                row(ROW_LATEST_MOVIES, LATEST_MOVIES, "movie", answer(latest["movie"]) ?: newMovies),
                row(ROW_LATEST_SHOWS, LATEST_SHOWS, "series", answer(latest["series"]) ?: newShows),
                shelf("Featured Movies").named(ROW_FEATURED_MOVIES), shelf("Featured Shows").named(ROW_FEATURED_SHOWS),
                shelf("Popular Movies").named(ROW_POPULAR_MOVIES), shelf("Popular Shows").named(ROW_POPULAR_SHOWS)) + addonRows())
        } finally { pool.shutdownNow() }
    }

    private val homeRows by lazy {
        val preferences = getSharedPreferences("pov_home_rows", MODE_PRIVATE)
        HomeRows({ preferences.getString(it, null) }, { key, value -> preferences.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply() })
    }
    private val catalogAddons get() = CatalogAddons(store)
    private val mdbListApi by lazy { MdbListLists(this, store) }
    private fun mdbLists(): List<MdbList> = MdbListLists.load(store.get(MdbListLists.LISTS_KEY))

    /** Every row the viewer can place on Home right now, in default order: built-in rows for this setup, then add-on rows. */
    private fun editableHomeRows(): List<HomeRow> {
        val builtIn = if (store.get(TMDB_KEY).isNotBlank()) listOf(
            HomeRow(ROW_LATEST_MOVIES, LATEST_MOVIES), HomeRow(ROW_CINEMAS, getString(R.string.t_now_playing_in_cinemas)), HomeRow(ROW_LATEST_SHOWS, LATEST_SHOWS),
            HomeRow(ROW_POPULAR_MOVIES, getString(R.string.t_popular_movies)), HomeRow(ROW_POPULAR_SHOWS, getString(R.string.t_popular_shows)))
        else listOf(HomeRow(ROW_LATEST_MOVIES, LATEST_MOVIES), HomeRow(ROW_LATEST_SHOWS, LATEST_SHOWS),
            HomeRow(ROW_FEATURED_MOVIES, getString(R.string.t_featured_movies)), HomeRow(ROW_FEATURED_SHOWS, getString(R.string.t_featured_shows)),
            HomeRow(ROW_POPULAR_MOVIES, getString(R.string.t_popular_movies)), HomeRow(ROW_POPULAR_SHOWS, getString(R.string.t_popular_shows)))
        val addons = catalogAddons.load().flatMap { addon -> addon.catalogs.filterNot { it.live }.map { HomeRow(CatalogAddons.rowId(addon, it), "${it.name} (${addon.name})") } } +
            mdbLists().map { HomeRow(MdbListLists.rowId(it), "${it.name} (MDBList)") }
        // Liked lists on Home (Trakt and the other trackers) can be moved and switched off like any other row.
        val liked = if (likedOnHome()) likedRowsCache().map { HomeRow(it.id, "${it.title} (${it.trackerName})") } else emptyList()
        return builtIn + addons + liked
    }

    private fun rowPageable(id: String) = id.isNotBlank() && id != ROW_CINEMAS

    /**
     * One page of a Home row's catalog for "See all": [page] counts pages from 1 (TMDB), [skip] counts titles
     * (Stremio catalogs). Call on a worker.
     */
    private fun rowPage(id: String, page: Int, skip: Int): List<MediaItemData> {
        val key = if (publicPreview) "" else store.get(TMDB_KEY)
        val tmdb = if (key.isNotBlank()) TmdbCatalog(this, key, tmdbRegion()) else null
        val type = id.substringAfter(':').substringBefore(':')
        return when {
            id.startsWith("latest:") -> QueuedUpCatalog(this).newest(type, "", skip)
                ?: tmdb?.discover(type, "", TmdbCatalog.SORT_NEWEST, page)
                ?: if (skip == 0) catalog.newReleases(type) else emptyList()
            id.startsWith("popular:") -> tmdb?.discover(type, "", TmdbCatalog.SORT_POPULAR, page) ?: catalog.popular(type, skip)
            id.startsWith("featured:") -> catalog.discover(type, "", CatalogApi.SORT_FEATURED, skip)
            id.startsWith(MdbListLists.ROW) -> {
                val list = MdbListLists.listId(id)?.takeIf { wanted -> mdbLists().any { it.id == wanted } } ?: throw IllegalStateException(getString(R.string.mdbl_removed))
                mdbListApi.items(list, offset = skip)
            }
            id.startsWith("addon:") -> {
                val parts = id.split(":", limit = 4)
                val addon = catalogAddons.load().firstOrNull { it.id == parts.getOrNull(1) } ?: throw IllegalStateException(getString(R.string.t_this_catalog_add_on_was_removed))
                val chosen = addon.catalogs.firstOrNull { CatalogAddons.rowId(addon, it) == id } ?: throw IllegalStateException(getString(R.string.t_this_catalog_was_removed))
                catalogAddons.items(addon, chosen, skip)
            }
            else -> emptyList()
        }
    }

    /**
     * The page's "More titles" button, pressed by itself once the page scrolls within two screens of it: lists load
     * on as they are scrolled. The button stays as it is for a load that failed, or a press of its own.
     */
    private var autoMore: View? = null
    private fun autoMore(button: View) { autoMore = button; body.post { checkAutoMore() } }
    private fun checkAutoMore() {
        val button = autoMore ?: return
        if (!button.isAttachedToWindow) { autoMore = null; return }
        if (!button.isEnabled || button.height == 0) return
        if (topInBody(button) - scroller.scrollY > scroller.height * 2) return
        autoMore = null; button.performClick()
    }

    /** "See all" for a Home row: its whole catalog, a page at a time, loading on as it is scrolled. */
    private fun rowGrid(shelf: CatalogApi.HomeShelf) {
        current = { rowGrid(shelf) }; val id = page(shelfTitle(shelf.title))
        val host = column(); body.addView(host)
        val seen = mutableSetOf<String>()
        /** [pressed]: the button had focus (pressed, or reached before the page loaded), so focus moves on to the new titles. */
        fun more(page: Int, skip: Int, pressed: Boolean = false) {
            read(id, { rowPage(shelf.id, page, skip) }) { items ->
                val fresh = items.filter { seen.add(it.type + it.imdbId) }
                if (page == 1 && fresh.isEmpty()) { mediaGrid(shelf.items, host = host); focusAfterRender(id); return@read }
                val before = host.childCount
                if (fresh.isNotEmpty()) mediaGrid(fresh, host = host)
                if (page == 1) focusAfterRender(id)
                else if (pressed) (host.getChildAt(before) as? ViewGroup)?.getChildAt(0)?.takeIf { DeviceLayout.tv }?.requestFocus()
                if (fresh.isNotEmpty()) host.addView(button(getString(R.string.t_more_titles)) {}.apply {
                    tag = "row-more"
                    setOnClickListener { val focused = isFocused; host.removeView(this); more(page + 1, skip + items.size, focused) }
                    autoMore(this)
                }, margin(180, 42, top = 20))
            }
        }
        more(1, 0)
    }

    /** Settings → Home rows: order and switch off the rows after Top 10, and manage catalog add-ons. */
    private fun homeRowsPage(focusTag: String? = null) {
        val keepScroll = scroller.scrollY
        current = { homeRowsPage() }
        destination = "settings"; refreshNavigation()
        page(getString(R.string.t_home_rows), getString(R.string.t_continue_watching_and_top_10_stay))
        val rows = homeRows.arrange(editableHomeRows()) { it.id }
        val ids = rows.map { it.id }
        val hidden = homeRows.hidden
        val list = settingsGroup(getString(R.string.t_rows_after_top_10), "home")
        rows.forEachIndexed { index, row ->
            settingsDivider(list)
            val on = row.id !in hidden
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(8), dp(8), dp(8)) }
            line.addView(text(shelfTitle(row.title), 14, if (on) ink else muted, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, -2, 1f))
            fun control(label: String, tagName: String, description: String, enabled: Boolean, action: () -> Unit) {
                line.addView(button(label) { if (enabled) action() }.apply {
                    gravity = Gravity.CENTER; tag = "$tagName:${row.id}"; contentDescription = description
                    alpha = if (enabled) 1f else 0.3f; isFocusable = enabled
                }, margin(if (label.length > 2) 64 else 46, 38).apply { leftMargin = dp(6) })
            }
            control("▲", "row-up", getString(R.string.t_move_x_up, shelfTitle(row.title)), index > 0) { homeRows.move(ids, row.id, true); homeRowsPage("row-up:${row.id}") }
            control("▼", "row-down", getString(R.string.t_move_x_down, shelfTitle(row.title)), index < rows.lastIndex) { homeRows.move(ids, row.id, false); homeRowsPage("row-down:${row.id}") }
            control(if (on) getString(R.string.t_on) else getString(R.string.t_off), "row-on", "${shelfTitle(row.title)} · ${if (on) getString(R.string.t_on) else getString(R.string.t_off)}", true) { homeRows.setVisible(row.id, !on); homeRowsPage("row-on:${row.id}") }
            list.addView(line, margin(-1, -2))
        }
        settingsRow(list, getString(R.string.t_reset_to_default_order), "", getString(R.string.t_default_order_every_row_on)) {
            confirm(getString(R.string.t_reset_home_rows_to_the_default)) { homeRows.reset(); homeRowsPage() }
        }

        val addons = settingsGroup(getString(R.string.t_catalog_add_ons), "library")
        catalogAddons.load().forEach { addon ->
            val rows = addon.catalogs.count { !it.live }; val channels = addon.catalogs.count { it.live }
            settingsRow(addons, addon.name, listOfNotNull("$rows ${if (rows == 1) "row" else "rows"}".takeIf { rows > 0 || channels == 0 },
                getString(R.string.live_sources_count, channels).takeIf { channels > 0 }).joinToString(" · "), getString(R.string.t_select_to_choose_its_rows_or)) { catalogAddonActions(addon) }
        }
        settingsRow(addons, getString(R.string.t_add_catalog_add_on), "", getString(R.string.t_paste_a_stremio_catalog_add_on)) { addCatalogAddon() }
        settingsRow(addons, getString(R.string.t_catalogs_from_your_add_ons), "", getString(R.string.t_catalogs_from_your_add_ons_hint)) { catalogsFromSourceAddons() }

        val mdb = settingsGroup(getString(R.string.mdbl_group), "library")
        val mdbConnected = store.get(MdbListRatings.KEY).isNotBlank()
        mdbLists().forEach { list ->
            settingsRow(mdb, list.name, list.owner, getString(R.string.mdbl_row_remove_detail)) {
                confirm(getString(R.string.mdbl_remove_confirm, list.name)) {
                    store.put(MdbListLists.LISTS_KEY, MdbListLists.save(mdbLists().filterNot { it.id == list.id }))
                    homeRows.forget(MdbListLists.rowId(list)); homeRowsPage()
                }
            }
        }
        settingsRow(mdb, getString(R.string.mdbl_add), if (mdbConnected) "" else getString(R.string.t_not_set),
            getString(if (mdbConnected) R.string.mdbl_add_detail else R.string.mdbl_needs_key)) { if (mdbConnected) addMdbLists() else addMdbKeyThenLists() }
        body.addView(View(this), margin(-1, 24))
        if (focusTag != null) keepPlace(generation, focusTag, keepScroll) else focusAfterRender(generation)
    }

    /** No MDBList key yet: ask for it (it also turns on the extra ratings), then go on to the lists. */
    private fun addMdbKeyThenLists() {
        inputSetting(getString(R.string.mdb_key_title), getString(R.string.mdb_key_hint), "", secret = true) { key ->
            load(generation, { MdbListRatings().validate(key) }) {
                store.put(MdbListRatings.KEY, key.trim()); mdbRatings.evictAll(); toast(getString(R.string.mdb_connected)); addMdbLists()
            }
        }
    }

    /** Settings → Home rows → Add MDBList list: the viewer's own, liked or top lists, or a pasted link. */
    private fun addMdbLists() {
        val sources = arrayOf(getString(R.string.mdbl_source_mine), getString(R.string.mdbl_source_liked),
            getString(R.string.mdbl_source_top), getString(R.string.mdbl_source_link))
        AlertDialog.Builder(this).setTitle(getString(R.string.mdbl_add))
            .setItems(sources) { _, index ->
                when (index) {
                    0 -> load(generation, { mdbListApi.mine() }) { pickMdbLists(it) }
                    1 -> load(generation, { mdbListApi.liked() }) { pickMdbLists(it) }
                    2 -> load(generation, { mdbListApi.top() }) { pickMdbLists(it) }
                    else -> inputSetting(getString(R.string.mdbl_source_link), getString(R.string.mdbl_link_hint), "") { link ->
                        load(generation, { mdbListApi.resolve(link) }) { saveMdbLists(listOf(it)) }
                    }
                }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun pickMdbLists(found: List<MdbList>) {
        if (found.isEmpty()) { toast(getString(R.string.mdbl_none_found)); return }
        val shown = mdbLists().map { it.id }.toSet()
        val ticked = BooleanArray(found.size) { found[it].id in shown }
        val labels = found.map { list -> listOfNotNull(list.name, list.owner.takeIf { it.isNotBlank() }, list.items.takeIf { it > 0 }?.let { getString(R.string.mdbl_titles, it) }).joinToString(" · ") }
        AlertDialog.Builder(this).setTitle(getString(R.string.mdbl_pick))
            .setMultiChoiceItems(labels.toTypedArray(), ticked) { _, index, checked -> ticked[index] = checked }
            .setPositiveButton(getString(R.string.t_save)) { _, _ ->
                // Unticking a list that was on Home takes it off; saved lists not offered here stay.
                val saved = mdbLists()
                val kept = saved.filter { old -> found.indexOfFirst { it.id == old.id }.let { at -> at < 0 || ticked[at] } }
                val added = found.filterIndexed { index, list -> ticked[index] && list.id !in shown }
                saved.filterNot { old -> kept.any { it.id == old.id } }.forEach { homeRows.forget(MdbListLists.rowId(it)) }
                saveMdbLists(added, kept)
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun saveMdbLists(added: List<MdbList>, base: List<MdbList> = mdbLists()) {
        try {
            val fresh = added.filter { list -> base.none { it.id == list.id } }
            if (added.isNotEmpty() && fresh.isEmpty() && base.size == mdbLists().size) { toast(getString(R.string.mdbl_already)); return }
            store.put(MdbListLists.LISTS_KEY, MdbListLists.save(base + fresh))
            if (fresh.isNotEmpty()) toast(getString(R.string.mdbl_added, fresh.size))
            homeRowsPage()
        } catch (error: Exception) { toast(uiErrorMessage(error)) }
    }

    private fun addCatalogAddon() {
        inputSetting(getString(R.string.t_add_catalog_add_on), getString(R.string.t_https_add_on_or_manifest_json), "") { address ->
            load(generation, { address to catalogAddons.inspect(address) }) { (url, found) ->
                val (name, catalogs) = found
                if (catalogs.isEmpty()) toast(getString(R.string.t_x_has_no_movie_or_tv, name))
                else pickAddonCatalogs(null, url, name, catalogs)
            }
        }
    }

    /**
     * Catalogs that the viewer's source add-ons (Settings → Add-ons) also offer, so one installed add-on gives both links
     * and Home rows without adding it a second time. Add-ons already added as catalog add-ons are left out.
     */
    private fun catalogsFromSourceAddons() {
        val added = catalogAddons.load().map { it.address }.toSet()
        val providers = runCatching { SourceProviders(store).load() }.getOrDefault(emptyList())
            .filter { SourceProviders.endpoint(it.address) !in added }.distinctBy { SourceProviders.endpoint(it.address) }
        if (providers.isEmpty()) { toast(getString(R.string.t_no_add_on_catalogs)); return }
        load(generation, {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(providers.size.coerceIn(1, 6))
            try {
                providers.map { provider -> pool.submit(java.util.concurrent.Callable { runCatching { provider to catalogAddons.inspect(provider.address) }.getOrNull() }) }
                    .mapNotNull { runCatching { it.get(20, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull() }
                    .filter { (_, found) -> found.second.isNotEmpty() }
            } finally { pool.shutdownNow() }
        }) { offers ->
            if (offers.isEmpty()) { toast(getString(R.string.t_no_add_on_catalogs)); return@load }
            val names = offers.map { (provider, found) -> "${found.first.ifBlank { provider.name }}  ·  ${found.second.size}" }
            AlertDialog.Builder(this).setTitle(getString(R.string.t_catalogs_from_your_add_ons))
                .setItems(names.toTypedArray()) { _, index ->
                    val (provider, found) = offers[index]
                    pickAddonCatalogs(null, provider.address, found.first.ifBlank { provider.name }, found.second)
                }.setNegativeButton(getString(R.string.t_cancel), null).show()
        }
    }

    private fun pickAddonCatalogs(existing: CatalogAddon?, address: String, name: String, found: List<AddonCatalog>) {
        // Three kinds, each named in its label: movie and show rows, rows of titles only this add-on plays, live channels.
        val catalogs = found.filter { it.native } + found.filter { !it.native && !it.live } + found.filter { it.live }
        val firstNative = catalogs.filter { it.native && it.filter == null }.take(4).toSet()
        val picked = BooleanArray(catalogs.size) { index ->
            // New add-on: its first four movie/show rows and its live channels start ticked; add-on titles are opt-in.
            existing?.catalogs?.any { it.type == catalogs[index].type && it.id == catalogs[index].id } ?: (catalogs[index] in firstNative || catalogs[index].live)
        }
        // A catalog that needs a filter value says so; after Save, the viewer picks its values (each value a row).
        val labels = catalogs.map { catalog ->
            val label = catalog.filter?.let { getString(R.string.hr_choose_filter, catalog.name, filterLabel(it.name)) } ?: catalog.name
            when {
                catalog.live -> getString(R.string.live_picker_label, label)
                !catalog.native -> getString(R.string.addon_titles_picker_label, label)
                else -> label
            }
        }
        AlertDialog.Builder(this).setTitle(getString(R.string.t_x_rows_for_home, name))
            .setMultiChoiceItems(labels.toTypedArray(), picked) { _, index, checked -> picked[index] = checked }
            .setPositiveButton(getString(R.string.t_save)) { _, _ ->
                val chosen = catalogs.filterIndexed { index, _ -> picked[index] }
                if (chosen.isEmpty()) { toast(getString(R.string.t_pick_at_least_one_catalog)); return@setPositiveButton }
                pickFilterValues(existing, chosen.filter { it.filter == null }, chosen.filter { it.filter != null }) { rows ->
                    if (rows.isEmpty()) { toast(getString(R.string.t_pick_at_least_one_catalog)); return@pickFilterValues }
                    saveAddonCatalogs(existing, address, name, rows)
                }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /** One question per filtered catalog: which values (genres, years…) become rows. Values already shown stay ticked. */
    private fun pickFilterValues(existing: CatalogAddon?, done: List<AddonCatalog>, waiting: List<AddonCatalog>, finish: (List<AddonCatalog>) -> Unit) {
        val catalog = waiting.firstOrNull() ?: return finish(done)
        val filter = catalog.filter ?: return pickFilterValues(existing, done + catalog, waiting.drop(1), finish)
        val shown = existing?.catalogs.orEmpty().filter { it.type == catalog.type && it.id == catalog.id }.map { it.extra.substringAfter('=', "") }.toSet()
        val ticked = BooleanArray(filter.options.size) { index -> if (shown.isEmpty()) index == 0 else filter.options[index] in shown }
        AlertDialog.Builder(this).setTitle(getString(R.string.hr_pick_values, catalog.name, filterLabel(filter.name)))
            .setMultiChoiceItems(filter.options.toTypedArray(), ticked) { _, index, checked -> ticked[index] = checked }
            .setPositiveButton(getString(R.string.t_save)) { _, _ ->
                val rows = filter.options.filterIndexed { index, _ -> ticked[index] }.map { catalog.withValue(it) }
                pickFilterValues(existing, done + rows, waiting.drop(1), finish)
            }
            .setNegativeButton(getString(R.string.t_cancel)) { _, _ -> pickFilterValues(existing, done, waiting.drop(1), finish) }
            .show()
    }

    private fun filterLabel(name: String) = when (name.lowercase()) {
        "genre" -> getString(R.string.hr_filter_genre)
        "year" -> getString(R.string.hr_filter_year)
        else -> name
    }

    private fun saveAddonCatalogs(existing: CatalogAddon?, address: String, name: String, chosen: List<AddonCatalog>) {
        try {
            val hadLive = liveSources().isNotEmpty()
            val all = catalogAddons.load()
            if (existing == null) {
                require(all.none { it.address == SourceProviders.endpoint(address) }) { getString(R.string.t_this_add_on_is_already_added) }
                catalogAddons.save(all + catalogAddons.create(address, name, chosen))
            } else {
                catalogAddons.save(all.map { if (it.id == existing.id) it.copy(catalogs = chosen) else it })
                val kept = chosen.map { CatalogAddons.rowId(existing, it) }.toSet()
                existing.catalogs.map { CatalogAddons.rowId(existing, it) }.filterNot { gone -> kept.any { it.startsWith(gone) } }.forEach { homeRows.forget(it) }
            }
            toast(getString(R.string.t_x_x_from_x_added_to, chosen.size, if (chosen.size == 1) "row" else "rows", name))
            // The menu gains or loses its Live TV entry, so it is rebuilt around this page.
            if (hadLive != liveSources().isNotEmpty()) updateLiveNavigation()
            homeRowsPage()
        } catch (error: Exception) { toast(uiErrorMessage(error)) }
    }

    private fun catalogAddonActions(addon: CatalogAddon) {
        AlertDialog.Builder(this).setTitle(addon.name)
            .setItems(arrayOf(getString(R.string.t_choose_rows), getString(R.string.t_remove))) { _, index ->
                if (index == 0) load(generation, { catalogAddons.inspect(addon.address) }) { (_, catalogs) ->
                    if (catalogs.isEmpty()) toast(getString(R.string.t_x_has_no_movie_or_tv_2, addon.name))
                    else pickAddonCatalogs(addon, addon.address, addon.name, catalogs)
                }
                else confirm(getString(R.string.t_remove_x_and_its_rows_from, addon.name)) {
                    val hadLive = liveSources().isNotEmpty()
                    catalogAddons.save(catalogAddons.load().filterNot { it.id == addon.id })
                    if (hadLive != liveSources().isNotEmpty()) updateLiveNavigation()
                    homeRows.forget("addon:${addon.id}:"); homeRowsPage()
                }
            }.setNegativeButton(getString(R.string.t_back), null).show()
    }

    // ---- IPTV: M3U playlists and Xtream logins, as add-ons inside the app (data/Iptv.kt) ----

    private val iptv by lazy { Iptv({ IptvAccounts(store).load() }, java.io.File(cacheDir, "iptv"), switchedOn = { iptvOn() }) }
    private fun iptvOn() = store.get(IptvAccounts.OFF) != "true"

    /** Turns one IPTV source on or off: its Live TV source and its movie and show links together. */
    private fun setIptvEnabled(account: IptvAccount, on: Boolean) {
        val accounts = IptvAccounts(store)
        accounts.save(accounts.load().map { if (it.id == account.id) it.copy(enabled = on) else it })
        runCatching { SourceProviders(store).let { config -> config.save(config.load().map { if (it.address == account.address) it.copy(enabled = on) else it }) } }
        updateLiveNavigation()
        sourceProvidersPage("iptv-on:${account.id}")
    }

    /**
     * Add or edit an IPTV source on one page: M3U playlist or Xtream login, every field at once, Test connection to try
     * it without saving, Save (which checks it too), and Remove for a saved source.
     */
    private fun iptvEditPage(existing: IptvAccount?) {
        current = { iptvEditPage(existing) }
        destination = "settings"; refreshNavigation()
        val id = page(getString(if (existing == null) R.string.iptv_add else R.string.iptv_edit), getString(R.string.iptv_add_hint))
        var xtream = existing?.xtream ?: false
        // One width for the whole form: fields, the kind choice and the buttons line up (the phone: the screen's width).
        val formWidth = if (DeviceLayout.phone) -1 else 620
        fun field(label: String, value: String, hintText: String, secret: Boolean = false, uri: Boolean = false): TvEditText {
            val host = column()
            host.addView(text(label, 12, muted, true), margin(-1, -2, bottom = 4))
            val input = TvEditText(this).apply {
                setText(value); hint = hintText; setSingleLine(); setTextColor(ink); setHintTextColor(muted); textSize = 15f
                background = rounded(withAlpha(Color.WHITE, 18), 8); setPadding(dp(12), dp(9), dp(12), dp(9))
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or when {
                    secret -> InputType.TYPE_TEXT_VARIATION_PASSWORD
                    uri -> InputType.TYPE_TEXT_VARIATION_URI
                    else -> 0
                }
            }
            host.addView(input, margin(-1, -2))
            body.addView(host, margin(formWidth, -2, bottom = 12))
            return input
        }
        fun buttonRow(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
            .also { body.addView(it, margin(formWidth, -2, bottom = 14)) }
        /** Equal shares of the row, the same height, the same gap. */
        fun share(last: Boolean) = LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (!last) rightMargin = dp(10) }
        val kinds = buttonRow()
        val name = field(getString(R.string.iptv_name), existing?.name.orEmpty(), getString(R.string.iptv_name_hint))
        val link = field(getString(R.string.iptv_m3u_link), if (existing?.xtream == false) existing.server else "", "https://…/playlist.m3u", uri = true)
        val guideLink = field(getString(R.string.iptv_guide_link), existing?.guide.orEmpty(), getString(R.string.iptv_guide_link_hint), uri = true)
        val server = field(getString(R.string.iptv_server), if (existing?.xtream == true) existing.server else "", getString(R.string.iptv_server_hint), uri = true)
        val user = field(getString(R.string.iptv_username), existing?.username.orEmpty(), "")
        val password = field(getString(R.string.iptv_password), existing?.password.orEmpty(), "", secret = true)
        val status = text("", 14, muted)
        body.addView(status, margin(formWidth, -2, bottom = 10))
        val kindButtons = mutableListOf<TextView>()
        fun showKind() {
            (link.parent as View).visibility = if (xtream) View.GONE else View.VISIBLE
            (guideLink.parent as View).visibility = if (xtream) View.GONE else View.VISIBLE
            listOf(server, user, password).forEach { (it.parent as View).visibility = if (xtream) View.VISIBLE else View.GONE }
            kindButtons.forEachIndexed { index, view ->
                val label = getString(if (index == 0) R.string.iptv_kind_m3u else R.string.iptv_kind_xtream)
                view.text = if ((index == 1) == xtream) "●  $label" else label
            }
        }
        listOf(false, true).forEach { kind ->
            kindButtons += button("") { if (xtream != kind) { xtream = kind; status.text = ""; showKind() } }.apply {
                tag = "iptv-kind:$kind"; gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; textSize = 14f
            }.also { kinds.addView(it, share(last = kind)) }
        }
        showKind()
        /** The source as typed (keeping a saved source's id), or null with the problem shown. An Xtream playlist link becomes its login. */
        fun typed(): IptvAccount? {
            val label = name.text.toString().trim().ifBlank { getString(R.string.iptv_title) }
            if (!xtream) {
                val address = link.text.toString().trim()
                IptvAccounts.xtreamFromLink(address)?.let { (host, login, secret) ->
                    xtream = true; server.setText(host); user.setText(login); password.setText(secret); showKind()
                    status.text = getString(R.string.iptv_link_was_xtream)
                }
                if (!xtream) {
                    if (!address.startsWith("http://", true) && !address.startsWith("https://", true)) { status.text = getString(R.string.iptv_bad_link); link.requestFocus(); return null }
                    val guide = guideLink.text.toString().trim()
                    if (guide.isNotEmpty() && !guide.startsWith("http://", true) && !guide.startsWith("https://", true)) { status.text = getString(R.string.iptv_bad_link); guideLink.requestFocus(); return null }
                    return (existing?.copy(name = label, kind = IptvAccount.M3U, server = address, username = "", password = "", guide = guide)
                        ?: IptvAccounts.create(label, IptvAccount.M3U, address).copy(guide = guide))
                }
            }
            val host = runCatching { IptvAccounts.server(server.text.toString()) }.getOrElse { status.text = getString(R.string.iptv_bad_link); server.requestFocus(); return null }
            val login = user.text.toString().trim(); val secret = password.text.toString().trim()
            if (login.isBlank() || secret.isBlank()) { status.text = getString(R.string.iptv_bad_login); (if (login.isBlank()) user else password).requestFocus(); return null }
            return existing?.copy(name = label, kind = IptvAccount.XTREAM, server = host, username = login, password = secret, guide = "")
                ?: IptvAccounts.create(label, IptvAccount.XTREAM, host, login, secret)
        }
        // A test that passed is reused by Save when nothing was changed since, so the lists aren't downloaded twice.
        var tested: Pair<IptvAccount, IptvSummary>? = null
        var draftId = existing?.id
        lateinit var testButton: TextView
        lateinit var saveButton: TextView
        fun run(save: Boolean) {
            val built = typed() ?: return
            // A new source keeps one id across Test and Save, so Save can reuse the test.
            val account = if (existing == null) built.copy(id = draftId ?: built.id).also { draftId = it.id } else built
            val reuse = tested?.takeIf { it.first == account }?.second
            if (save && reuse != null) { saveIptv(account, reuse); return }
            status.text = getString(R.string.iptv_testing); status.setTextColor(muted)
            testButton.isEnabled = false; saveButton.isEnabled = false
            val numbers = java.text.NumberFormat.getIntegerInstance()
            fun line(progress: IptvProgress): String {
                if (progress.step == "login" && "login" !in progress.done) return getString(R.string.iptv_signing_in)
                fun part(label: Int, step: String, count: Int) = getString(label, when {
                    step in progress.done -> "${numbers.format(count)} ✓"
                    progress.step == step -> "${numbers.format(count)}…"
                    else -> "—"
                })
                val parts = mutableListOf(part(R.string.iptv_count_channels, "channels", progress.channels))
                if (account.xtream) { parts += part(R.string.iptv_count_films, "movie", progress.movies); parts += part(R.string.iptv_count_shows, "series", progress.shows) }
                return parts.joinToString("   ·   ")
            }
            // The numbers roll smoothly towards the latest counts (eased every frame) instead of jumping between reports.
            var target = IptvProgress("login")
            var shownChannels = 0.0; var shownMovies = 0.0; var shownShows = 0.0
            val ticker = object : Runnable {
                override fun run() {
                    if (id != generation || isDestroyed || testButton.isEnabled) return
                    fun ease(shown: Double, goal: Int) = if (goal <= shown) goal.toDouble() else shown + maxOf(1.0, (goal - shown) * 0.18)
                    shownChannels = ease(shownChannels, target.channels); shownMovies = ease(shownMovies, target.movies); shownShows = ease(shownShows, target.shows)
                    status.text = line(target.copy(channels = shownChannels.toInt(), movies = shownMovies.toInt(), shows = shownShows.toInt()))
                    status.postOnAnimation(this)
                }
            }
            status.postOnAnimation(ticker)
            worker.execute {
                val result = runCatching {
                    iptv.check(account) { progress -> runOnUiThread { target = progress } }
                }
                runOnUiThread {
                    if (id != generation || isDestroyed) return@runOnUiThread
                    status.removeCallbacks(ticker)
                    testButton.isEnabled = true; saveButton.isEnabled = true
                    result.onSuccess { summary ->
                        tested = account to summary
                        val expiry = summary.expires?.let { getString(R.string.iptv_expires, java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(it))) }.orEmpty()
                        status.text = getString(R.string.iptv_works, summary.channels, summary.movies, summary.shows) + expiry
                        status.setTextColor(0xFF46D369.toInt())
                        if (save) saveIptv(account, summary)
                    }.onFailure { error ->
                        status.text = uiErrorMessage(error as? Exception ?: Exception(error)); status.setTextColor(Color.rgb(255, 185, 170))
                    }
                }
            }
        }
        val actions = buttonRow()
        fun fit(view: TextView) = view.apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(8), 0, dp(8), 0); textSize = 14f }
        testButton = fit(button(getString(R.string.iptv_test)) { run(save = false) }).apply { tag = "iptv-test" }
        saveButton = fit(primaryButton(getString(R.string.t_save)) { run(save = true) }).apply { tag = "iptv-save" }
        val remove = existing?.let { saved -> fit(button(getString(R.string.iptv_remove)) { removeIptv(saved) }).apply { tag = "iptv-remove" } }
        actions.addView(testButton, share(last = false))
        actions.addView(saveButton, share(last = remove == null))
        remove?.let { actions.addView(it, share(last = true)) }
        focusAfterRender(id)
    }

    private fun saveIptv(account: IptvAccount, summary: IptvSummary) {
        val accounts = IptvAccounts(store)
        val saved = accounts.load()
        accounts.save(if (saved.any { it.id == account.id }) saved.map { if (it.id == account.id) account else it } else saved + account)
        registerIptv(account, summary.groups)
        toast(getString(R.string.iptv_added, account.name, summary.channels, summary.movies, summary.shows))
        updateLiveNavigation()
        sourceProvidersPage("setting:${account.name}")
    }

    private fun removeIptv(account: IptvAccount) {
        val accounts = IptvAccounts(store)
        accounts.save(accounts.load().filterNot { it.id == account.id })
        catalogAddons.save(catalogAddons.load().filterNot { it.id == account.id })
        runCatching { SourceProviders(store).let { config -> config.save(config.load().filterNot { it.address == account.address }) } }
        iptv.forget(account)
        toast(getString(R.string.iptv_removed, account.name))
        updateLiveNavigation()
        sourceProvidersPage()
    }

    /** The source's Live TV catalog (its groups as categories) and, for Xtream, its place among the source add-ons. */
    private fun registerIptv(account: IptvAccount, groups: List<String>) {
        val catalog = AddonCatalog(CatalogAddons.LIVE, Iptv.LIVE_CATALOG, account.name, genres = groups)
        catalogAddons.save(catalogAddons.load().filterNot { it.id == account.id } + CatalogAddon(account.id, account.name, account.address, listOf(catalog)))
        val config = SourceProviders(store)
        val saved = config.load()
        val others = saved.filterNot { it.address == account.address }
        if (account.xtream) {
            // An edited source keeps its place, and whether it is on.
            val provider = saved.firstOrNull { it.address == account.address }?.copy(name = "IPTV · ${account.name}".take(50))
                ?: SourceProvider("iptv-${account.id}", "IPTV · ${account.name}".take(50), account.address)
            config.save(if (saved.any { it.address == account.address }) saved.map { if (it.address == account.address) provider else it } else others + provider)
        } else if (others.size != saved.size) config.save(others)
        iptv.refreshHosts()
    }

    // ---- Live TV and add-on titles: catalogs whose ids only their own add-on knows (live channels, "cnc:…" titles) ----

    /** Every live catalog the viewer picked (Settings → Home rows), with its add-on, in the order they were added. */
    private fun liveSources(): List<Pair<CatalogAddon, AddonCatalog>> {
        // IPTV sources that are off (or all of them, with IPTV switched off) leave Live TV until turned back on.
        val iptvOff = IptvAccounts(store).load().filter { !it.enabled || !iptvOn() }.map { it.id }.toSet()
        return runCatching { catalogAddons.load() }.getOrDefault(emptyList()).filter { it.id !in iptvOff }
            .flatMap { addon -> addon.catalogs.filter { it.live }.map { addon to it } }
    }

    private val addonContent by lazy { AddonContent() }
    private val livePrefs get() = getSharedPreferences("pov_live_tv", MODE_PRIVATE)

    private data class FavouriteChannel(val addonId: String, val channel: LiveChannel)

    private fun favouriteChannels(): List<FavouriteChannel> = try {
        val array = org.json.JSONArray(livePrefs.getString("favourites", "[]") ?: "[]")
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }.map {
            FavouriteChannel(it.getString("addon"), LiveChannel(it.getString("id"), it.optString("type", CatalogAddons.LIVE), it.optString("name"), it.optString("logo")))
        }
    } catch (_: Exception) { emptyList() }

    private fun saveFavouriteChannels(list: List<FavouriteChannel>) {
        livePrefs.edit().putString("favourites", org.json.JSONArray().apply {
            list.take(LIVE_FAVOURITES_MAX).forEach { put(org.json.JSONObject().put("addon", it.addonId).put("id", it.channel.id).put("type", it.channel.type)
                .put("name", it.channel.name).put("logo", it.channel.logo)) }
        }.toString()).apply()
    }

    // ---- Hidden channels (hold OK → Hide channel), per source; brought back from the category picker ----
    private fun hiddenChannels(addon: CatalogAddon): Set<String> =
        (livePrefs.getString("hidden-channels:${addon.id}", "") ?: "").split('\n').filter { it.isNotBlank() }.toSet()
    private fun hiddenChannelNames(addon: CatalogAddon): Map<String, String> = try {
        val json = org.json.JSONObject(livePrefs.getString("hidden-channel-names:${addon.id}", "{}") ?: "{}")
        json.keys().asSequence().associateWith { json.optString(it) }
    } catch (_: Exception) { emptyMap() }
    private fun hideChannel(addon: CatalogAddon, channel: LiveChannel, changed: () -> Unit) {
        val names = org.json.JSONObject(hiddenChannelNames(addon)).put(channel.id, channel.name)
        livePrefs.edit().putString("hidden-channels:${addon.id}", (hiddenChannels(addon) + channel.id).joinToString("\n"))
            .putString("hidden-channel-names:${addon.id}", names.toString()).apply()
        toast(getString(R.string.live_channel_hidden, channel.name)); changed()
    }
    private fun unhideChannels(addon: CatalogAddon, changed: () -> Unit) {
        val hidden = hiddenChannels(addon).toList(); if (hidden.isEmpty()) return
        val names = hiddenChannelNames(addon)
        val labels = hidden.map { names[it]?.ifBlank { null } ?: it }
        pickFromList(getString(R.string.live_hidden_channels_title), labels) { at ->
            livePrefs.edit().putString("hidden-channels:${addon.id}", (hiddenChannels(addon) - hidden[at]).joinToString("\n")).apply()
            toast(getString(R.string.live_category_shown, labels[at])); changed()
        }
    }

    /**
     * Live TV: Search, then the viewer's live catalogs as sources along the top, the chosen source's categories as chips,
     * then its channels as a grid that grows a page at a time. Favourite channels (hold OK) head the page. Picking a
     * source or category only reloads what is below it, so focus stays on the chip that was pressed.
     */
    private fun livePage(source: Int = -1, genre: String? = null) {
        current = { livePage(source, genre) }
        destination = "live"; refreshNavigation()
        val sources = liveSources()
        val id = page("")
        // The title line carries Search and Favourites on the right; the row below holds only the sources.
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        body.addView(header, margin(-1, -2, bottom = 14))
        header.addView(text(getString(R.string.live_tv), if (DeviceLayout.phone) 24 else 29, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
        if (sources.isEmpty()) { body.addView(text(getString(R.string.live_none), 14, muted)); focusAfterRender(id); return }
        val saved = livePrefs.getString("source", "")
        // Favourite channels (from any source) are their own entry in the sources row: index LIVE_FAVOURITES shows them.
        val favourites = favouriteChannels().mapNotNull { favourite -> sources.firstOrNull { it.first.id == favourite.addonId }?.let { it.first to favourite.channel } }
        var index = when {
            source == LIVE_FAVOURITES || (source < 0 && saved == "favourites" && favourites.isNotEmpty()) -> LIVE_FAVOURITES
            source >= 0 -> source.coerceIn(0, sources.lastIndex)
            else -> sources.indexOfFirst { (addon, catalog) -> "${addon.id}:${catalog.id}" == saved }.coerceIn(0, sources.lastIndex)
        }
        var chosen = genre.orEmpty()
        // A source last seen in the TV Guide opens there again.
        if (source < 0 && DeviceLayout.tv && index >= 0 && hasGuide(sources[index].first) && livePrefs.getBoolean(guideViewKey(sources[index].first), false)) {
            liveGuidePage(index, chosen); return
        }
        fun label(text: String, selected: Boolean) = if (selected) "●  $text" else text
        header.addView(button("🔍  " + getString(R.string.live_search_short)) { searchChannels() }.apply { tag = "live-search" }, margin(-2, 38, right = 8))
        // Cards / Guide: the guide is offered on the TV for IPTV sources that sent guide data.
        val guideButton = if (!DeviceLayout.tv) null else button("▦  " + getString(R.string.live_view_guide)) {
            if (index >= 0) { livePrefs.edit().putBoolean(guideViewKey(sources[index].first), true).apply(); liveGuidePage(index, chosen) }
        }.apply { tag = "live-guide"; visibility = View.GONE }.also { header.addView(it, margin(-2, 38, right = 8)) }
        liveGuideButton = guideButton
        fun showGuideButton() {
            val owner = sources.getOrNull(index)?.first
            liveGuideAddon = owner?.id.orEmpty()
            guideButton?.visibility = if (owner != null && IptvAccounts.idOf(owner.address) != null && hasGuide(owner)) View.VISIBLE else View.GONE
        }
        val sourceRow = horizontalRow()
        var selectSource: (Int) -> Unit = {}
        val sourceChips = mutableListOf<TextView>()
        var favouritesChip: TextView? = null
        fun favouritesLabel() = label("★  " + getString(R.string.live_favourites), index == LIVE_FAVOURITES)
        val categoryHost = column(); body.addView(categoryHost)
        val gridHost = column(); body.addView(gridHost, margin(-1, -2, top = 6))
        liveCardsBack = back@{
            if (!gridHost.isAttachedToWindow || !gridHost.hasFocus()) return@back false
            val rows = (0 until gridHost.childCount).map(gridHost::getChildAt).filter { it.tag == "media-grid-row" }
            val first = rows.firstOrNull() as? ViewGroup ?: return@back false
            if (first.hasFocus()) return@back false
            scroller.scrollTo(0, 0)
            (0 until first.childCount).map(first::getChildAt).firstOrNull { it.isFocusable }?.requestFocus()
            true
        }
        var load = 0
        fun loadGrid() {
            showGuideButton()
            if (index == LIVE_FAVOURITES) {
                current = { livePage(LIVE_FAVOURITES) }
                load++
                gridHost.removeAllViews()
                if (favourites.isEmpty()) gridHost.addView(text(getString(R.string.live_favourites_empty), 14, muted), margin(-1, -2, top = 16))
                // Channel up/down from a favourite steps through the favourites, whatever source each comes from.
                liveListing = { favourites }
                val (width, count) = channelColumns()
                val (_, height) = channelCardSize()
                favourites.chunked(count).forEach { chunk ->
                    val row = LinearLayout(this).apply { tag = "media-grid-row"; clipChildren = false }
                    gridHost.addView(row, margin(-1, -2, top = 12))
                    chunk.forEach { (owner, channel) -> row.addView(channelCard(owner, channel), margin(width, height, right = theme.layout.cardGapDp)) }
                }
                focusAfterRender(id)
                return
            }
            val (addon, catalog) = sources[index]
            current = { livePage(index, chosen) }
            val ask = ++load
            gridHost.removeAllViews()
            gridHost.addView(text(getString(R.string.t_loading_2), 13, muted), margin(-1, -2, top = 12))
            worker.execute {
                val result = runCatching { addonContent.channels(addon, catalog, chosen) }
                runOnUiThread {
                    if (id != generation || ask != load || isDestroyed) return@runOnUiThread
                    gridHost.removeAllViews()
                    result.onSuccess { first -> fillChannelGrid(gridHost, addon, catalog, chosen, first, id) }
                        .onFailure { error -> gridHost.addView(text(uiErrorMessage(error as? Exception ?: Exception(error)), 14, Color.rgb(255, 185, 170)), margin(-1, -2, top = 12)) }
                    focusAfterRender(id)
                }
            }
        }
        fun showCategories() {
            if (index == LIVE_FAVOURITES) { categoryHost.removeAllViews(); return }
            val (owner0, catalog) = sources[index]
            val genres = shownGenres(owner0, catalog)
            if (chosen !in genres) chosen = if (catalog.needsGenre) genres.firstOrNull().orEmpty() else ""
            categoryHost.removeAllViews()
            // An add-on with several live lists: one chip on top for the add-on, its lists in a picker here.
            val group = sources.indices.filter { sources[it].first.id == owner0.id }
            if (group.size <= 1 && catalog.genres.isEmpty()) return
            val row = horizontalRow(categoryHost)
            if (group.size > 1) row.addView(button("☰  " + getString(R.string.live_list, catalog.name).take(48) + "  ▾") {
                pickFromList(getString(R.string.live_lists_title, owner0.name), group.map { sources[it].second.name }) { at -> selectSource(group[at]) }
            }.apply { tag = "live-list"; maxLines = 1 }, margin(-2, 36, right = 12))
            if (catalog.genres.isEmpty()) return
            val chips = mutableListOf<Pair<String, TextView>>()
            val names = (if (catalog.needsGenre) emptyList() else listOf("")) + genres
            // A long list (IPTV providers have hundreds) is one Category button with a filterable picker, beside the last
            // few categories picked here; a short one stays as chips.
            if (names.size > LIVE_CHIPS_MAX) {
                val (owner, live) = sources[index]
                val recentKey = "recent-genres:${owner.id}:${live.id}"
                fun allLabel(value: String) = value.ifEmpty { getString(R.string.live_all_channels) }
                fun pick(value: String) {
                    if (value != chosen) {
                        chosen = value
                        val recent = (listOf(value) + (livePrefs.getString(recentKey, "") ?: "").split('\n')).filter { it.isNotBlank() && it in genres }.distinct().take(4)
                        livePrefs.edit().putString(recentKey, recent.joinToString("\n")).apply()
                    }
                    showCategories()
                    categoryHost.findViewWithTag<View>("live-category")?.requestFocus()
                    loadGrid()
                }
                row.addView(button("☰  " + getString(R.string.live_category, allLabel(chosen)) + "  ▾") {
                    pickCategory(owner, live, names, ::allLabel, { pick(it) }) { livePage(index, chosen) }
                }.apply { tag = "live-category"; maxLines = 1 }, margin(-2, 36, right = 12))
                (livePrefs.getString(recentKey, "") ?: "").split('\n').filter { it.isNotBlank() && it in genres && it != chosen }.take(4).forEach { recent ->
                    row.addView(button(recent) { pick(recent) }.apply { tag = "live-genre:$recent"; maxLines = 1 }, margin(-2, 36, right = 8))
                }
                if (chosen.isNotEmpty() && !catalog.needsGenre) row.addView(button(getString(R.string.live_all_channels)) { pick("") }.apply { tag = "live-genre:" }, margin(-2, 36, right = 8))
                // Hidden categories are one press away here too, not only at the bottom of the picker.
                val hiddenLong = hiddenGenres(owner0, catalog).size
                if (hiddenLong > 0) row.addView(button(getString(R.string.live_hidden_categories, hiddenLong)) {
                    unhideCategories(owner0, catalog) { livePage(index, chosen) }
                }.apply { tag = "live-hidden-genres"; maxLines = 1 }, margin(-2, 36, right = 8))
                return
            }
            names.forEach { name ->
                val shown = name.ifEmpty { getString(R.string.live_all_channels) }
                val chip = button(label(shown, name == chosen)) {
                    if (name == chosen) return@button
                    chosen = name
                    chips.forEach { (value, view) -> view.text = label(value.ifEmpty { getString(R.string.live_all_channels) }, value == chosen) }
                    loadGrid()
                }.apply { tag = "live-genre:$name" }
                // Hold OK on a category: hide it, or sort them A to Z.
                chip.setOnLongClickListener {
                    holdMenu(shown, listOfNotNull(
                        (getString(R.string.live_hide_category) to {
                            setHiddenGenres(owner0, catalog, hiddenGenres(owner0, catalog) + name)
                            toast(getString(R.string.live_category_hidden, name)); livePage(index, if (chosen == name) "" else chosen)
                        }).takeIf { name.isNotEmpty() },
                        sortGenresLabel(owner0, catalog) to { toggleGenresAz(owner0, catalog); livePage(index, chosen) }))
                    true
                }
                chips += name to chip
                row.addView(chip, margin(-2, 36, right = 8))
            }
            val hiddenCount = hiddenGenres(owner0, catalog).size
            if (hiddenCount > 0) row.addView(button(getString(R.string.live_hidden_categories, hiddenCount)) {
                unhideCategories(owner0, catalog) { livePage(index, chosen) }
            }.apply { tag = "live-hidden-genres" }, margin(-2, 36, right = 8))
        }
        // The top row: one chip per source (an add-on with several lists is one chip; its lists are picked below).
        val groups = sources.indices.groupBy { sources[it].first.id }.values.toList()
        fun groupName(group: List<Int>) = if (group.size == 1) sources[group[0]].second.name else sources[group[0]].first.name
        fun refreshChips() {
            favouritesChip?.text = favouritesLabel()
            sourceChips.forEachIndexed { position, view -> view.text = label(groupName(groups[position]), index in groups[position]) }
        }
        selectSource = { at ->
            if (at != index) {
                index = at; chosen = ""
                val (owner, live) = sources[at]
                livePrefs.edit().putString("source", "${owner.id}:${live.id}").putString("last-list:${owner.id}", live.id).apply()
                refreshChips(); showCategories(); loadGrid()
            }
        }
        favouritesChip = button(favouritesLabel()) {
            if (index == LIVE_FAVOURITES) return@button
            index = LIVE_FAVOURITES; chosen = ""
            livePrefs.edit().putString("source", "favourites").apply()
            refreshChips()
            showCategories(); loadGrid()
        }.apply { tag = "live-favourites" }.also { header.addView(it, margin(-2, 38)) }
        if (sources.size > 1) groups.forEach { group ->
            val owner = sources[group[0]].first
            val chip = button(label(groupName(group), index in group)) {
                if (index in group) return@button
                // The list last watched in this add-on, else its first.
                val last = livePrefs.getString("last-list:${owner.id}", "")
                selectSource(group.firstOrNull { sources[it].second.id == last } ?: group[0])
            }.apply { tag = "live-source:${owner.id}" }
            sourceChips += chip
            sourceRow.addView(chip, margin(-2, 38, right = 8))
        }
        livePrefs.edit().putString("source", if (index == LIVE_FAVOURITES) "favourites" else "${sources[index].first.id}:${sources[index].second.id}").apply()
        showCategories(); loadGrid()
        focusAfterRender(id)
    }

    // ---- Live TV categories: hidden ones and A-Z, remembered per source ----

    private fun genreKey(addon: CatalogAddon, catalog: AddonCatalog) = "${addon.id}:${catalog.id}"
    private fun hiddenGenres(addon: CatalogAddon, catalog: AddonCatalog): Set<String> =
        (livePrefs.getString("hidden-genres:${genreKey(addon, catalog)}", "") ?: "").split('\n').filter { it.isNotBlank() }.toSet()
    private fun setHiddenGenres(addon: CatalogAddon, catalog: AddonCatalog, hidden: Set<String>) =
        livePrefs.edit().putString("hidden-genres:${genreKey(addon, catalog)}", hidden.joinToString("\n")).apply()
    private fun genresAz(addon: CatalogAddon, catalog: AddonCatalog) = livePrefs.getBoolean("genres-az:${genreKey(addon, catalog)}", false)
    private fun toggleGenresAz(addon: CatalogAddon, catalog: AddonCatalog) =
        livePrefs.edit().putBoolean("genres-az:${genreKey(addon, catalog)}", !genresAz(addon, catalog)).apply()
    /** The source's categories as the viewer wants them: without the hidden ones, A to Z when they asked for it. */
    private fun shownGenres(addon: CatalogAddon, catalog: AddonCatalog): List<String> {
        val hidden = hiddenGenres(addon, catalog)
        val list = catalog.genres.filter { it !in hidden }
        return if (genresAz(addon, catalog)) list.sortedWith(String.CASE_INSENSITIVE_ORDER) else list
    }
    private fun sortGenresLabel(addon: CatalogAddon, catalog: AddonCatalog) =
        "⇅  " + getString(if (genresAz(addon, catalog)) R.string.live_sort_provider else R.string.live_sort_az)

    /**
     * The category picker: A-Z / provider order first, then the categories (hold OK on one to hide it), then the
     * hidden ones, to bring back. [names] holds "" for All channels.
     */
    private fun pickCategory(addon: CatalogAddon, catalog: AddonCatalog, names: List<String>, label: (String) -> String,
                             picked: (String) -> Unit, changed: () -> Unit) {
        val hidden = hiddenGenres(addon, catalog)
        val hiddenChannelCount = hiddenChannels(addon).size
        val items = listOf(sortGenresLabel(addon, catalog)) + names.map(label) +
            listOfNotNull(getString(R.string.live_hidden_categories, hidden.size).takeIf { hidden.isNotEmpty() }) +
            listOfNotNull(getString(R.string.live_hidden_channels, hiddenChannelCount).takeIf { hiddenChannelCount > 0 })
        pickFromList(getString(R.string.live_categories_hold), items, held = { at ->
            val name = names.getOrNull(at - 1)
            if (!name.isNullOrEmpty()) { setHiddenGenres(addon, catalog, hiddenGenres(addon, catalog) + name); toast(getString(R.string.live_category_hidden, name)); changed() }
        }) { at ->
            when {
                at == 0 -> { toggleGenresAz(addon, catalog); changed() }
                at - 1 in names.indices -> picked(names[at - 1])
                at == names.size + 1 && hidden.isNotEmpty() -> unhideCategories(addon, catalog, changed)
                else -> unhideChannels(addon, changed)
            }
        }
    }

    private fun unhideCategories(addon: CatalogAddon, catalog: AddonCatalog, changed: () -> Unit) {
        val hidden = hiddenGenres(addon, catalog).sortedWith(String.CASE_INSENSITIVE_ORDER)
        if (hidden.isEmpty()) return
        pickFromList(getString(R.string.live_hidden_title), hidden) { at ->
            setHiddenGenres(addon, catalog, hiddenGenres(addon, catalog) - hidden[at]); toast(getString(R.string.live_category_shown, hidden[at])); changed()
        }
    }

    /**
     * A long list to pick from, with a filter box on top: typing (or the keyboard's mic) narrows the list as it goes.
     * [picked] gets the position in [items].
     */
    private fun pickFromList(title: String, items: List<String>, held: ((Int) -> Unit)? = null, picked: (Int) -> Unit) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), 0) }
        val filter = TvEditText(this).apply {
            hint = getString(R.string.live_filter_hint); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val shown = items.indices.toMutableList()
        val adapter = object : android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, items.toMutableList()) {}
        val list = android.widget.ListView(this).apply {
            this.adapter = adapter; isFocusable = true; itemsCanFocus = false; dividerHeight = 0
            // A clear highlight on the focused row (the default one barely shows on the dark dialog).
            selector = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), rounded(0x40FFFFFF, 8))
                addState(intArrayOf(android.R.attr.state_selected), rounded(0x40FFFFFF, 8))
                addState(intArrayOf(android.R.attr.state_pressed), rounded(0x55FFFFFF, 8))
                addState(intArrayOf(), android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            }
            setDrawSelectorOnTop(false)
        }
        content.addView(filter, margin(-1, -2))
        // Sized to the screen: a list taller than the dialog has room for runs on under the buttons, and the focused
        // row slips out of sight there.
        val listHeight = minOf(dp(if (DeviceLayout.phone) 380 else 420), (resources.displayMetrics.heightPixels * 0.5f).toInt())
        content.addView(list, LinearLayout.LayoutParams(-1, listHeight).apply { topMargin = dp(8) })
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(content).setNegativeButton(getString(R.string.t_cancel), null).create()
        filter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(text: android.text.Editable?) {
                val query = text?.toString().orEmpty().trim()
                shown.clear(); shown += items.indices.filter { query.isEmpty() || LiveSearch.matches(items[it], query) || items[it].contains(query, ignoreCase = true) }
                adapter.clear(); adapter.addAll(shown.map { items[it] }); adapter.notifyDataSetChanged()
            }
        })
        list.setOnItemClickListener { _, _, position, _ -> shown.getOrNull(position)?.let { at -> dialog.dismiss(); picked(at) } }
        if (held != null) list.setOnItemLongClickListener { _, _, position, _ -> shown.getOrNull(position)?.let { at -> dialog.dismiss(); held(at) }; true }
        dialog.show()
        // The list first, so the remote goes straight down it; Up reaches the filter box.
        list.requestFocus()
    }

    /** The channel grid, LIVE_PAGE cards at a time; the add-on is asked for its next page only once those run out. */
    private fun fillChannelGrid(host: LinearLayout, addon: CatalogAddon, catalog: AddonCatalog, genre: String, first0: List<LiveChannel>, id: Int) {
        val hidden = hiddenChannels(addon)
        val first = first0.filter { it.id !in hidden }
        if (first.isEmpty()) { host.addView(text(getString(R.string.live_no_channels), 14, muted), margin(-1, -2, top = 16)); return }
        val all = first.toMutableList(); val seen = first.map { it.id }.toMutableSet()
        liveListing = { all.map { addon to it } }
        var shown = 0; var exhausted = false; var auto = false
        val more = button(getString(R.string.live_more_channels)) {}.apply { tag = "live-more" }
        fun showNext() {
            host.removeView(more)
            val before = host.childCount
            channelGrid(host, addon, all.subList(shown, minOf(all.size, shown + LIVE_PAGE)))
            // Pressed: focus moves to the new cards. Reached by scrolling: focus stays where the viewer is.
            if (shown > 0 && !auto) (host.getChildAt(before) as? ViewGroup)?.getChildAt(0)?.takeIf { DeviceLayout.tv }?.requestFocus()
            auto = false
            shown = minOf(all.size, shown + LIVE_PAGE)
            if (shown < all.size || !exhausted) host.addView(more, margin(200, 42, top = 18))
        }
        more.setOnClickListener {
            if (shown < all.size) { showNext(); return@setOnClickListener }
            more.isEnabled = false
            worker.execute {
                val next = runCatching { addonContent.channels(addon, catalog, genre, all.size + hidden.size) }.getOrDefault(emptyList()).filter { seen.add(it.id) && it.id !in hidden }
                runOnUiThread {
                    if (id != generation || isDestroyed) return@runOnUiThread
                    more.isEnabled = true
                    if (next.isEmpty()) { exhausted = true; host.removeView(more); toast(getString(R.string.live_no_more_channels)) }
                    else { all += next; showNext() }
                }
            }
        }
        // Endless scroll: reaching the last row of cards loads the next page by itself.
        val watch = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, focused ->
            if (id != generation || focused == null || !more.isEnabled || more.parent !== host) return@OnGlobalFocusChangeListener
            var child: View? = focused
            while (child != null && child.parent !== host) child = child.parent as? View
            val at = child?.let(host::indexOfChild) ?: return@OnGlobalFocusChangeListener
            if (child !== more && at >= host.indexOfChild(more) - 1) { auto = true; more.performClick() }
        }
        host.viewTreeObserver.addOnGlobalFocusChangeListener(watch)
        host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = Unit
            override fun onViewDetachedFromWindow(view: View) { view.viewTreeObserver.removeOnGlobalFocusChangeListener(watch) }
        })
        showNext()
    }

    /** Search channels: asks for a name (the TV keyboard's mic works here), offering the last few searches. */
    private fun searchChannels() {
        val recent = recentChannelSearches()
        if (recent.isEmpty()) { askChannelSearch(); return }
        AlertDialog.Builder(this).setTitle(getString(R.string.live_search_title))
            .setItems((listOf(getString(R.string.live_search_new)) + recent).toTypedArray()) { _, index ->
                if (index == 0) askChannelSearch() else navigate { liveSearchPage(recent[index - 1]) }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun askChannelSearch() {
        inputSetting(getString(R.string.live_search_title), getString(R.string.live_search_hint), "") { query ->
            if (query.isNotBlank()) navigate { liveSearchPage(query.trim().take(80)) }
        }
    }

    private fun recentChannelSearches(): List<String> = try {
        val array = org.json.JSONArray(livePrefs.getString("searches", "[]") ?: "[]")
        (0 until array.length()).map(array::optString).filter(String::isNotBlank)
    } catch (_: Exception) { emptyList() }

    private fun rememberChannelSearch(query: String) {
        val list = (listOf(query) + recentChannelSearches().filterNot { it.equals(query, ignoreCase = true) }).take(6)
        livePrefs.edit().putString("searches", org.json.JSONArray(list).toString()).apply()
    }

    /**
     * Channels matching [query] in every live source at once. Each source is asked through its own search (which can
     * find channels not yet on screen); a source without search, or one that ignores it, is filtered by name instead.
     */
    private fun liveSearchPage(query: String) {
        current = { liveSearchPage(query) }
        destination = "live"; refreshNavigation()
        rememberChannelSearch(query)
        val id = page(getString(R.string.live_search_results, query))
        body.addView(button(getString(R.string.live_search_again)) { askChannelSearch() }.apply { tag = "live-search-again" }, margin(-2, 38, bottom = 8))
        val sources = liveSources()
        read(id, {
            val pool = java.util.concurrent.Executors.newFixedThreadPool(sources.size.coerceIn(1, 6))
            try {
                sources.map { (addon, catalog) -> pool.submit(java.util.concurrent.Callable {
                    val searched = runCatching { addonContent.channels(addon, catalog, search = query) }.getOrDefault(emptyList())
                    val found = searched.filter { LiveSearch.matches(it.name, query) }.ifEmpty {
                        runCatching { addonContent.channels(addon, catalog) }.getOrDefault(emptyList()).filter { LiveSearch.matches(it.name, query) }
                    }
                    Triple(addon, catalog, found)
                }) }.mapNotNull { runCatching { it.get(25, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull() }
            } finally { pool.shutdownNow() }
        }) { groups ->
            val hits = groups.filter { it.third.isNotEmpty() }
            if (hits.isEmpty()) { body.addView(text(getString(R.string.live_search_none, query), 14, muted), margin(-1, -2, top = 12)); return@read }
            hits.forEach { (addon, catalog, found) ->
                body.addView(text("${catalog.name}  ·  ${found.size}", theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 2))
                channelGrid(body, addon, found.take(LIVE_PAGE))
            }
        }
    }

    /** Channel cards: a wide tile with the logo on top and the name beneath, sized to fill the row evenly. */
    private fun channelCardSize(): Pair<Int, Int> {
        val (width, _) = channelColumns()
        // Smaller cards (about seven to a row on the TV) need a little more height for the name and the guide line.
        return width to (width * 9 / 10)
    }

    private fun channelColumns(): Pair<Int, Int> {
        val content = DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2 - 6
        val gap = theme.layout.cardGapDp
        val count = ((content + gap) / (LIVE_CARD_DP + gap)).coerceIn(2, 8)
        return (content - (count - 1) * gap) / count to count
    }

    private fun channelGrid(host: LinearLayout, addon: CatalogAddon, channels: List<LiveChannel>) {
        val (width, count) = channelColumns()
        val (_, height) = channelCardSize()
        channels.chunked(count).forEach { chunk ->
            val row = LinearLayout(this).apply { tag = "media-grid-row"; clipChildren = false }
            host.addView(row, margin(-1, -2, top = 12))
            chunk.forEach { channel -> row.addView(channelCard(addon, channel), margin(width, height, right = theme.layout.cardGapDp)) }
        }
    }

    private fun channelCard(addon: CatalogAddon, channel: LiveChannel): View {
        val radius = LIVE_CARD_RADIUS  // rounder than posters: logo tiles, matching the pill chips
        val frame = FrameLayout(this).apply {
            background = rounded(panel, radius); isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
            contentDescription = channel.name; tag = "live:${addon.id}:${channel.id.take(120)}"
        }
        val inner = column().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(8), dp(8), dp(8), dp(6)) }
        val logo = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        // No logo, or one that won't load: the channel's short name stands in its place.
        val stand = text(LiveSearch.shortName(channel.name), 14, muted, true).apply {
            gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; visibility = View.GONE
        }
        val art = FrameLayout(this).apply {
            addView(logo, FrameLayout.LayoutParams(-1, -1)); addView(stand, FrameLayout.LayoutParams(-1, -1))
        }
        inner.addView(art, LinearLayout.LayoutParams(-1, 0, 1f))
        inner.addView(text(channel.name, 11, ink, true).apply { gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 5))
        // IPTV channels with a TV guide: what is on now, and how far into it (a thin bar).
        if (IptvAccounts.idOf(addon.address) != null) {
            val now = text("", 10, muted).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; visibility = View.GONE }
            val fill = View(this).apply { background = rounded(accent, 1) }
            val rest = View(this)
            val bar = LinearLayout(this).apply { background = rounded(Color.argb(70, 255, 255, 255), 1); visibility = View.GONE
                addView(fill, LinearLayout.LayoutParams(0, -1, 0f)); addView(rest, LinearLayout.LayoutParams(0, -1, 1f)) }
            inner.addView(now, margin(-1, -2, top = 2))
            inner.addView(bar, margin(-1, 2, top = 3))
            fun show(list: List<IptvProgramme>) {
                val time = System.currentTimeMillis()
                val on = list.firstOrNull { it.start <= time && it.stop > time } ?: return
                val done = ((time - on.start).toFloat() / (on.stop - on.start)).coerceIn(0.02f, 1f)
                now.text = on.title; now.visibility = View.VISIBLE
                noteGuide(addon)
                (fill.layoutParams as LinearLayout.LayoutParams).weight = done; (rest.layoutParams as LinearLayout.LayoutParams).weight = 1f - done
                bar.visibility = View.VISIBLE; bar.requestLayout()
            }
            val kept = iptv.guideKept(addon.id, channel.id)
            if (kept.isNotEmpty()) show(kept) else {
                val request = generation
                guidePool.execute {
                    if (request != generation) return@execute
                    val list = runCatching { iptv.guide(addon.id, channel.id) }.getOrDefault(emptyList())
                    if (list.isNotEmpty()) runOnUiThread { if (request == generation && !isDestroyed) show(list) }
                }
            }
        }
        frame.addView(inner, FrameLayout.LayoutParams(-1, -1))
        if (channel.logo.startsWith("https://") || channel.logo.startsWith("http://")) image(logo, channel.logo, cleanLogo = true) { ok -> if (!ok) stand.visibility = View.VISIBLE }
        else stand.visibility = View.VISIBLE
        val favourite = favouriteChannels().any { it.addonId == addon.id && it.channel.id == channel.id }
        if (favourite) frame.addView(text("★", 13, accent, true), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(4); rightMargin = dp(7) })
        frame.foreground = if (flix) null else FocusRingDrawable(theme.palette.border, dp(radius).toFloat(), false, dp(1).toFloat())
        frame.setOnFocusChangeListener { view, focused ->
            if (flix) FadeDrawable.foreground(view, if (focused) FocusRingDrawable(Color.WHITE, dp(radius).toFloat(), true, dp(1).toFloat()) else null)
            else view.foreground = FocusRingDrawable(if (focused) accent else theme.palette.border, dp(radius).toFloat(), focused, dp(1).toFloat())
            view.animate().scaleX(if (focused) 1.05f else 1f).scaleY(if (focused) 1.05f else 1f).setDuration(120).start()
        }
        frame.setOnClickListener { playChannel(addon, channel) }
        frame.setOnLongClickListener {
            val saved = favouriteChannels()
            holdMenu(channel.name, listOf(
                getString(if (favourite) R.string.live_unfavourite else R.string.live_favourite) to {
                    saveFavouriteChannels(if (favourite) saved.filterNot { it.addonId == addon.id && it.channel.id == channel.id } else listOf(FavouriteChannel(addon.id, channel)) + saved)
                    toast(getString(if (favourite) R.string.live_unfavourited else R.string.live_favourited, channel.name))
                    if (destination == "live") current()
                },
                getString(R.string.t_streams) to { navigate { showSources(channelTarget(addon, channel), manual = true) } },
                getString(R.string.live_hide_channel) to { hideChannel(addon, channel) { if (destination == "live") current() } }))
            true
        }
        return frame.pressable(radius)
    }

    // ---- TV Guide: channels down the side, programmes across time, the focused channel previewed top right ----

    private var guidePreview: GuidePreview? = null
    /** How far the TV Guide sits up into the page's top margin (dp). */
    private val GUIDE_RAISE = 30
    /** Restarts the guide's preview when the app comes back (the full-screen player had the connection). */
    private var guideResume: (() -> Unit)? = null
    private var guideFocusRow = 0
    private var guideFocusTime = 0L
    private var guideWindowStart = 0L
    private var guideKey = ""
    private var liveGuideButton: View? = null
    private var liveGuideAddon = ""

    private fun guideViewKey(addon: CatalogAddon) = "guide-view:${addon.id}"
    private fun hasGuide(addon: CatalogAddon) = livePrefs.getBoolean("has-guide:${addon.id}", false)

    /** A source showed guide data once: its Cards / Guide switch appears from now on. */
    private fun noteGuide(addon: CatalogAddon) {
        if (hasGuide(addon)) return
        livePrefs.edit().putBoolean("has-guide:${addon.id}", true).apply()
        if (destination == "live" && liveGuideAddon == addon.id) liveGuideButton?.visibility = View.VISIBLE
    }

    /** Set while the TV Guide is open: Up from its top row to its buttons, Down from the buttons back to the grid. */
    private var guideKeys: ((KeyEvent) -> Boolean)? = null
    private fun stopGuidePreview() {
        guidePreview?.stop(); guidePreview = null; guideResume = null; guideBack = null; guideHold = null; guideKeys = null
        guideSessionDetach?.invoke(); guideSessionDetach = null
        // Leaving the guide with its channel still playing: the floating mini player takes it over, or (mini player
        // switched off) the channel stops, as Back from the player would have stopped it.
        val guideStream = guideSessionChannel.isNotEmpty() && InAppPlaybackSession.hasActive()
        guideOwnsSession = false
        if (guideStream && !MiniPlayerPreferences(this).enabled) { guideSessionChannel = ""; InAppPlaybackSession.stop() }
        else if (guideStream && ::shellRoot.isInitialized) { guideSessionChannel = ""; updateMiniPlayer() }
    }
    /** Set while the TV Guide is open: holding Back watches the previewed channel full screen (false: nothing previewed). */
    private var guideHold: (() -> Boolean)? = null
    /** The live channel the guide opened full screen: after Back it keeps playing in the guide's picture. */
    private var guideSessionChannel = ""
    private var pendingGuideChannel = ""
    /** The guide's picture shows the playing session, so the floating mini player stays hidden. */
    private var guideOwnsSession = false
    private var guideSessionDetach: (() -> Unit)? = null
    /** The channel last watched full screen from the TV Guide: the small picture starts with it when the guide opens again. */
    private var guideWatched = ""
    /** Set while the TV Guide is open: what Back does there. */
    private var guideBack: (() -> Unit)? = null
    /** Cable-box style: the live picture changes only when OK is pressed (OK again: full screen), not as focus moves. */
    private fun guidePreviewOnOk() = livePrefs.getBoolean("guide-preview-on-ok", true)

    private class GuideRow(val index: Int, val channel: LiveChannel, val cells: LinearLayout, val nowLine: View) {
        /** Null while the guide is being asked; empty when the channel has none. */
        var programmes: List<IptvProgramme>? = null
        var spans: List<Pair<Long, Long>> = emptyList()
    }

    private fun liveGuidePage(source: Int, genre: String) {
        val sources = liveSources()
        if (source !in sources.indices) { livePage(); return }
        val (addon, catalog) = sources[source]
        val chosen = when {
            genre in catalog.genres -> genre
            catalog.needsGenre -> catalog.genres.firstOrNull().orEmpty()
            else -> ""
        }
        current = { liveGuidePage(source, chosen) }
        destination = "live"; refreshNavigation()
        livePrefs.edit().putString("source", "${addon.id}:${catalog.id}").apply()
        val id = page("")
        val clock = android.text.format.DateFormat.getTimeFormat(this)
        val viewKey = "${addon.id}:${catalog.id}:$chosen"
        if (viewKey != guideKey) { guideKey = viewKey; guideFocusRow = 0; guideFocusTime = 0L; guideWindowStart = 0L }
        val iptvSource = IptvAccounts.idOf(addon.address) != null

        // One compact band on top: on the left the title with its buttons, then the focused programme; on the right the
        // live picture. Everything below it is channels.
        val previewWidth = 300; val previewHeight = previewWidth * 9 / 16
        val top = LinearLayout(this)
        // Raised into the page's top margin (still inside the TV's safe edge): a bigger picture without fewer channels.
        body.addView(top, margin(-1, previewHeight, bottom = 8).apply { topMargin = -dp(GUIDE_RAISE) })
        val info = column()
        top.addView(info, LinearLayout.LayoutParams(0, -1, 1f).apply { rightMargin = dp(16) })
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        info.addView(header, margin(-1, 32, bottom = 6))
        header.addView(text(getString(R.string.live_guide_title), 18, ink, true), margin(-2, -2, right = 14))
        // The buttons sit centred in the room beside the title, not pressed up against it.
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        val names = (if (catalog.needsGenre) emptyList() else listOf("")) + shownGenres(addon, catalog)
        fun allLabel(value: String) = value.ifEmpty { getString(R.string.live_all_channels) }
        val openCategories = {
            pickCategory(addon, catalog, names, ::allLabel, { if (it != chosen) liveGuidePage(source, it) }) { liveGuidePage(source, chosen) }
        }
        val categoryButton = if (catalog.genres.isEmpty()) null else button("☰  " + allLabel(chosen).take(24) + "  ▾") { openCategories() }
        if (categoryButton != null) header.addView(categoryButton
            .apply { tag = "guide-category"; maxLines = 1; setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12).toFloat()) }, margin(-2, 30, right = 10))
        val onOk = guidePreviewOnOk()
        val previewButton = button("▶  " + getString(if (onOk) R.string.live_preview_on_ok else R.string.live_preview_follows)) {
            livePrefs.edit().putBoolean("guide-preview-on-ok", !onOk).apply()
            toast(getString(if (onOk) R.string.live_preview_follows_hint else R.string.live_preview_on_ok_hint))
            liveGuidePage(source, chosen)
        }.apply { tag = "guide-preview-mode"; maxLines = 1; setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12).toFloat()) }
        header.addView(previewButton, margin(-2, 30, right = 10))
        val cardsButton = button("▤  " + getString(R.string.live_view_cards)) {
            livePrefs.edit().putBoolean(guideViewKey(addon), false).apply()
            stopGuidePreview()
            livePage(source, chosen)
        }.apply { tag = "guide-cards"; setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(12).toFloat()) }
        header.addView(cardsButton, margin(-2, 30))
        header.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        // The buttons move among themselves by hand: the page's own focus search skipped them. Down goes back to the grid.
        var focusGrid: () -> Unit = {}
        val headerButtons = listOfNotNull(categoryButton, previewButton, cardsButton)
        headerButtons.forEachIndexed { at, header ->
            header.setOnKeyListener { _, code, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { headerButtons.getOrNull(at + 1)?.requestFocus(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> { headerButtons.getOrNull(at - 1)?.requestFocus() ?: return@setOnKeyListener false; true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { focusGrid(); true }
                    KeyEvent.KEYCODE_DPAD_UP -> true
                    else -> false
                }
            }
        }

        val content = DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2 - 6
        val infoChannel = text("", 11, muted, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val infoTitle = text("", 17, ink, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        val infoTime = text("", 11, ink)
        val infoDescription = text("", 11, muted).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        info.addView(infoChannel, margin(-1, -2)); info.addView(infoTitle, margin(-1, -2, top = 1))
        info.addView(infoTime, margin(-1, -2, top = 2)); info.addView(infoDescription, margin(-1, -2, top = 3))
        val previewHost = FrameLayout(this).apply { background = rounded(Color.BLACK, 10); clipToOutline = true }
        val previewLabel = text(getString(R.string.live_guide_preview), 12, muted).apply { gravity = Gravity.CENTER; setPadding(dp(14), 0, dp(14), 0) }
        previewHost.addView(previewLabel, FrameLayout.LayoutParams(-1, -1))
        // The channel watched full screen keeps playing here after Back: the same playback, not a new connection.
        val sessionView = PlayerView(this).apply {
            useController = false; setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            isFocusable = false; isFocusableInTouchMode = false; visibility = View.GONE
        }
        previewHost.addView(sessionView, FrameLayout.LayoutParams(-1, -1))
        top.addView(previewHost, LinearLayout.LayoutParams(dp(previewWidth), -1))
        val targets = java.util.concurrent.ConcurrentHashMap<String, Pair<PlaybackIdentity, AddonLinkTarget>>()
        // The link the small picture found: going full screen on that channel reuses it instead of asking again.
        val previewLinks = java.util.concurrent.ConcurrentHashMap<String, SourceItem>()
        val preview = GuidePreview(this, previewHost, { channelId ->
            targets[channelId]?.let { (identity, target) -> addonLinks(identity, target).firstOrNull()?.also { previewLinks[channelId] = it }?.let { it.directUrl to it.headers } }
        }, { guidePool.execute(it) }, stateChanged@{ state ->
            if (id != generation) return@stateChanged
            previewLabel.text = getString(when (state) {
                GuidePreview.State.FAILED -> R.string.live_guide_preview_failed
                GuidePreview.State.LOADING -> R.string.t_loading_2
                else -> R.string.live_guide_preview
            })
            previewLabel.visibility = if (state == GuidePreview.State.PLAYING) View.GONE else View.VISIBLE
        })
        stopGuidePreview(); guidePreview = preview
        guideBack = { stopGuidePreview(); livePage(source, chosen) }

        // Time across (two hours at a time), channels down: the rows scroll beneath the fixed panel.
        val channelColumn = 170
        val timeline = content - channelColumn
        val windowMinutes = 120
        val halfHour = 30 * 60_000L
        val nowAtOpen = System.currentTimeMillis()
        val earliest = nowAtOpen - nowAtOpen % halfHour
        val latest = earliest + 24 * 60 * 60_000L
        if (guideWindowStart < earliest || guideWindowStart > latest) guideWindowStart = earliest
        val pxPerMinute = dp(timeline).toFloat() / windowMinutes
        val timeHeader = LinearLayout(this)
        body.addView(timeHeader, margin(-1, 18, bottom = 2))
        val rowsHost = column()
        // The page lets focused cards spill over their edges (clipChildren off); the guide's rows must stay inside their
        // box, or scrolled rows draw over the title, the info panel and the live picture.
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; clipChildren = true; clipToPadding = true
            outlineProvider = android.view.ViewOutlineProvider.BOUNDS; clipToOutline = true
            addView(rowsHost, FrameLayout.LayoutParams(-1, -2))
        }
        val available = resources.displayMetrics.heightPixels - body.paddingTop - body.paddingBottom - dp(previewHeight - GUIDE_RAISE + 8 + 18 + 2 + 8)
        body.addView(scroll, LinearLayout.LayoutParams(-1, available.coerceAtLeast(dp(160))))
        val rows = ArrayList<GuideRow>()
        fun sessionHere() = InAppPlaybackSession.hasActive() && guideSessionChannel.isNotEmpty() && rows.any { it.channel.id == guideSessionChannel }
        /** The guide's channel still playing (after Back from full screen): shown in the picture, without reconnecting. */
        fun showSession(): Boolean {
            if (id != generation || !sessionHere()) return false
            preview.stop()
            guideOwnsSession = true; sessionView.visibility = View.VISIBLE; previewLabel.visibility = View.GONE
            InAppPlaybackSession.attachPlayerView(sessionView); updateMiniPlayer()
            return true
        }
        /** Another channel takes the picture: the playing one is let go first (one connection). */
        fun endSession() {
            if (!guideOwnsSession) return
            InAppPlaybackSession.detachPlayerView(sessionView); sessionView.visibility = View.GONE
            guideOwnsSession = false; guideSessionChannel = ""
            if (InAppPlaybackSession.hasActive()) InAppPlaybackSession.stop()
        }
        guideSessionDetach = { InAppPlaybackSession.detachPlayerView(sessionView) }
        fun playingNow() = if (guideOwnsSession && InAppPlaybackSession.hasActive()) guideSessionChannel else preview.playing
        /** Full screen: the picture's connection is let go first (logins often allow one); a link already found is reused. */
        fun openFull(channel: LiveChannel) {
            // The channel already playing here goes back to full screen as it is.
            if (guideOwnsSession && channel.id == guideSessionChannel && InAppPlaybackSession.hasActive()) {
                guideWatched = channel.id; returnToVideo(); return
            }
            endSession(); preview.stop(); guideWatched = channel.id; pendingGuideChannel = channel.id
            liveListing = { rows.map { addon to it.channel } }; noteZap(addon, channel)
            // Channel up/down lands here: the guide follows along, so Back from the player finds that channel.
            zapOpen = { next -> if (id == generation) { guideFocusRow = rows.indexOfFirst { it.channel.id == next.id }.coerceAtLeast(0); openFull(next) } }
            val known = previewLinks[channel.id]; val target = targets[channel.id]?.second
            if (known != null && target != null) playAddonLink(known, target) else playChannel(addon, channel)
        }
        fun windowEnd() = guideWindowStart + windowMinutes * 60_000L

        fun renderHeader() {
            timeHeader.removeAllViews()
            timeHeader.addView(View(this), LinearLayout.LayoutParams(dp(channelColumn), -1))
            for (step in 0 until windowMinutes / 30) timeHeader.addView(text(clock.format(java.util.Date(guideWindowStart + step * halfHour)), 12, muted, true),
                LinearLayout.LayoutParams(dp(timeline) / (windowMinutes / 30), -1))
        }

        fun showInfo(row: GuideRow, programme: IptvProgramme?) {
            infoChannel.text = row.channel.name
            if (programme == null) {
                infoTitle.text = getString(if (row.programmes == null) R.string.t_loading_2 else R.string.live_guide_none)
                infoTime.text = ""; infoDescription.text = ""; return
            }
            infoTitle.text = programme.title
            infoTime.text = getString(R.string.live_guide_time, clock.format(java.util.Date(programme.start)), clock.format(java.util.Date(programme.stop)))
            infoDescription.text = programme.description
        }

        lateinit var shift: (Int, Long) -> Unit
        fun focusCell(row: GuideRow, time: Long) {
            val at = row.spans.indexOfFirst { time >= it.first && time < it.second }.takeIf { it >= 0 } ?: if (time >= windowEnd()) row.spans.lastIndex else 0
            row.cells.getChildAt(at.coerceAtLeast(0))?.requestFocus()
        }

        fun renderRow(row: GuideRow, keepFocus: Boolean = false) {
            row.cells.removeAllViews()
            val start = guideWindowStart; val end = windowEnd()
            val pieces = ArrayList<Triple<IptvProgramme?, Long, Long>>()
            var cursor = start
            row.programmes.orEmpty().sortedBy { it.start }.forEach { programme ->
                if (programme.stop <= cursor || programme.start >= end) return@forEach
                if (programme.start > cursor) { pieces += Triple(null, cursor, programme.start); cursor = programme.start }
                val stop = minOf(programme.stop, end); pieces += Triple(programme, cursor, stop); cursor = stop
            }
            if (cursor < end) pieces += Triple(null, cursor, end)
            row.spans = pieces.map { it.second to it.third }
            val total = dp(timeline); var used = 0
            pieces.forEachIndexed { at, (programme, from, to) ->
                val width = if (at == pieces.lastIndex) total - used else ((to - from) / 60_000f * pxPerMinute).roundToInt().coerceAtLeast(dp(8))
                used += width
                val label = programme?.title ?: if (pieces.size == 1) getString(if (row.programmes == null) R.string.t_loading_2 else R.string.live_guide_none) else ""
                val cell = text(label, 12, ink).apply {
                    maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), 0, dp(8), 0)
                    background = rounded(panel, 6); isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
                    tag = "guide:${row.index}:$from"
                }
                cell.setOnFocusChangeListener { view, focused ->
                    view.background = rounded(if (focused) Color.WHITE else panel, 6)
                    (view as TextView).setTextColor(if (focused) Color.BLACK else ink)
                    if (!focused) return@setOnFocusChangeListener
                    guideFocusRow = row.index
                    val time = System.currentTimeMillis()
                    guideFocusTime = if (time in from until to) time else from
                    showInfo(row, programme)
                    if (!onOk && !InAppPlaybackSession.hasActive()) preview.select(row.channel.id)
                }
                cell.setOnKeyListener { _, code, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when {
                        code == KeyEvent.KEYCODE_DPAD_RIGHT && at == pieces.lastIndex && end < latest -> { shift(60, to); true }
                        code == KeyEvent.KEYCODE_DPAD_LEFT && at == 0 && start > earliest -> { shift(-60, from - 1); true }
                        // At the start of the guide, LEFT opens the categories (groups), as cable-box guides do.
                        code == KeyEvent.KEYCODE_DPAD_LEFT && at == 0 && catalog.genres.isNotEmpty() -> { openCategories(); true }
                        // Channel keys (or Rewind / Fast-forward): a screenful of channels up or down.
                        code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_MEDIA_REWIND ||
                            code == KeyEvent.KEYCODE_CHANNEL_DOWN || code == KeyEvent.KEYCODE_PAGE_DOWN || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                            val up = code == KeyEvent.KEYCODE_CHANNEL_UP || code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_MEDIA_REWIND
                            val page = (scroll.height / dp(42)).coerceAtLeast(1)
                            rows.getOrNull((row.index + if (up) -page else page).coerceIn(0, rows.lastIndex))?.let { focusCell(it, System.currentTimeMillis()) }
                            true
                        }
                        // The top row: UP reaches the Category and Cards buttons (the info panel between has nothing to focus).
                        code == KeyEvent.KEYCODE_DPAD_UP && row.index == 0 -> { (categoryButton ?: cardsButton).requestFocus(); true }
                        else -> false
                    }
                }
                cell.setOnLongClickListener {
                    val favourite = favouriteChannels().any { it.addonId == addon.id && it.channel.id == row.channel.id }
                    holdMenu(row.channel.name, listOf(
                        getString(R.string.live_watch_full) to { guideFocusRow = row.index; openFull(row.channel) },
                        getString(if (favourite) R.string.live_unfavourite else R.string.live_favourite) to {
                            val saved = favouriteChannels()
                            saveFavouriteChannels(if (favourite) saved.filterNot { it.addonId == addon.id && it.channel.id == row.channel.id } else listOf(FavouriteChannel(addon.id, row.channel)) + saved)
                            toast(getString(if (favourite) R.string.live_unfavourited else R.string.live_favourited, row.channel.name))
                        },
                        getString(R.string.live_hide_channel) to { hideChannel(addon, row.channel) { liveGuidePage(source, chosen) } }))
                    true
                }
                cell.setOnClickListener {
                    guideFocusRow = row.index
                    // Cable-box style: the first OK on a channel plays it in the small picture; OK on that channel again opens it.
                    if (onOk && playingNow() != row.channel.id && (guideOwnsSession || !InAppPlaybackSession.hasActive())) {
                        endSession(); preview.select(row.channel.id, 0L); return@setOnClickListener
                    }
                    openFull(row.channel)
                }
                row.cells.addView(cell, LinearLayout.LayoutParams((width - dp(3)).coerceAtLeast(dp(4)), -1).apply { rightMargin = dp(3) })
            }
            val time = System.currentTimeMillis()
            row.nowLine.visibility = if (time in start until end) View.VISIBLE else View.GONE
            (row.nowLine.layoutParams as FrameLayout.LayoutParams).leftMargin = ((time - start) / 60_000f * pxPerMinute).roundToInt()
            row.nowLine.requestLayout()
            if (keepFocus) focusCell(row, guideFocusTime)
        }

        shift = { minutes, target ->
            guideWindowStart = (guideWindowStart + minutes * 60_000L).coerceIn(earliest, latest)
            renderHeader(); rows.forEach { renderRow(it) }
            rows.getOrNull(guideFocusRow)?.let { focusCell(it, target) }
        }

        fun addRow(channel: LiveChannel) {
            val index = rows.size
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val side = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, dp(8), 0) }
            val logo = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            side.addView(logo, LinearLayout.LayoutParams(dp(44), dp(28)).apply { rightMargin = dp(8) })
            side.addView(text(channel.name, 11, ink, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            // No usable logo: the name alone.
            if (channel.logo.startsWith("https://") || channel.logo.startsWith("http://")) image(logo, channel.logo, cleanLogo = true) { ok -> if (!ok) logo.visibility = View.GONE }
            else logo.visibility = View.GONE
            line.addView(side, LinearLayout.LayoutParams(dp(channelColumn), -1))
            val track = FrameLayout(this)
            val cells = LinearLayout(this)
            track.addView(cells, FrameLayout.LayoutParams(-1, -1))
            val nowLine = View(this).apply { setBackgroundColor(Color.rgb(255, 69, 58)); isFocusable = false }
            track.addView(nowLine, FrameLayout.LayoutParams(dp(2), -1))
            line.addView(track, LinearLayout.LayoutParams(dp(timeline), -1))
            rowsHost.addView(line, index, LinearLayout.LayoutParams(-1, dp(38)).apply { topMargin = dp(4) })
            val row = GuideRow(index, channel, cells, nowLine)
            rows += row
            val identity = channelTarget(addon, channel)
            addonLinkTargets[identityKey(identity)]?.let { targets[channel.id] = identity to it }
            if (!iptvSource) row.programmes = emptyList()
            else iptv.guideKept(addon.id, channel.id).takeIf { it.isNotEmpty() }?.let { row.programmes = it }
            renderRow(row)
            if (!iptvSource) return
            guidePool.execute {
                if (id != generation) return@execute
                val list = runCatching { iptv.guide(addon.id, channel.id) }.getOrDefault(emptyList())
                runOnUiThread {
                    if (id != generation || isDestroyed) return@runOnUiThread
                    val focused = row.cells.hasFocus()
                    row.programmes = list
                    renderRow(row, keepFocus = focused)
                    if (list.isNotEmpty()) noteGuide(addon)
                }
            }
        }

        renderHeader()
        var skip = 0
        var loadMore: () -> Unit = {}
        val more = button(getString(R.string.live_more_channels)) { loadMore() }.apply { tag = "guide-more"; visibility = View.GONE }
        rowsHost.addView(more, margin(-2, 38, top = 10, bottom = 6))
        fun loadPage(first: Boolean) {
            more.visibility = View.GONE
            read(id, { addonContent.channels(addon, catalog, chosen, skip) }) { list ->
                val seen = rows.map { it.channel.id }.toSet()
                val hiddenNow = hiddenChannels(addon)
                val fresh = list.filter { it.id !in seen && it.id !in hiddenNow }
                skip += list.size
                fresh.forEach(::addRow)
                if (rows.isEmpty()) rowsHost.addView(text(getString(R.string.live_no_channels), 14, muted), 0, margin(-1, -2, top = 12))
                more.visibility = if (fresh.isNotEmpty()) View.VISIBLE else View.GONE
                if (first) rows.getOrNull(guideFocusRow).let { it ?: rows.firstOrNull() }?.let { row ->
                    rowsHost.post { focusCell(row, guideFocusTime.takeIf { it > 0 } ?: System.currentTimeMillis()) }
                    // Press-OK mode: the small picture carries on with the channel last watched, wherever focus goes.
                    if (!showSession() && onOk && !InAppPlaybackSession.hasActive()) rows.firstOrNull { it.channel.id == guideWatched }?.let { preview.select(it.channel.id) }
                } else rows.getOrNull(rows.size - fresh.size)?.let { row -> rowsHost.post { focusCell(row, guideFocusTime) } }
            }
        }
        loadMore = { loadPage(false) }
        focusGrid = { rows.getOrNull(guideFocusRow)?.let { focusCell(it, guideFocusTime.takeIf { t -> t > 0 } ?: System.currentTimeMillis()) } }
        guideKeys = keys@{ event ->
            if (id != generation) return@keys false
            when {
                event.keyCode == KeyEvent.KEYCODE_DPAD_UP && rows.firstOrNull()?.cells?.hasFocus() == true -> {
                    (categoryButton ?: previewButton).requestFocus(); true
                }
                event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && headerButtons.any { it.hasFocus() } -> { focusGrid(); true }
                event.keyCode == KeyEvent.KEYCODE_DPAD_UP && headerButtons.any { it.hasFocus() } -> true
                else -> false
            }
        }
        guideBack = back@{
            // Step by step: the channel in the picture, then the top of the list, then out to the source's cards.
            val playing = rows.indexOfFirst { it.channel.id == playingNow() }
            if (id == generation && playing >= 0 && !rows[playing].cells.hasFocus()) {
                rows[playing].let { row -> focusCell(row, System.currentTimeMillis()) }; return@back
            }
            if (id == generation && rows.isNotEmpty() && !rows[0].cells.hasFocus()) {
                scroll.scrollTo(0, 0); focusCell(rows[0], System.currentTimeMillis()); return@back
            }
            stopGuidePreview(); livePage(source, chosen)
        }
        guideHold = hold@{
            if (id != generation) return@hold false
            val channel = rows.firstOrNull { it.channel.id == playingNow() }?.channel ?: return@hold false
            guideFocusRow = rows.indexOfFirst { it.channel.id == channel.id }.coerceAtLeast(0)
            // Opens at once; the player ignores the rest of this press, and the hold here is closed (its release goes there).
            if (launchingPlayer) return@hold true
            PlayerActivity.swallowNextBack = true; backHold.consume(); openFull(channel); true
        }
        guideResume = {
            if (id == generation && !showSession()) rows.getOrNull(guideFocusRow)?.takeIf { it.cells.hasFocus() && !InAppPlaybackSession.hasActive() }?.let { preview.select(it.channel.id) }
        }
        loadPage(true)
    }

    /**
     * What a link list or a quick play needs for an id only its add-on knows: where to ask, what to call the video, the
     * key its progress is kept under ("" for live channels: none), and the picture behind the list.
     */
    private data class AddonLinkTarget(val address: String, val addonName: String, val type: String, val videoId: String,
                                       val playerTitle: String, val key: String, val live: Boolean, val art: String)
    private val addonLinkTargets = java.util.concurrent.ConcurrentHashMap<String, AddonLinkTarget>()

    /** Registers [target] and returns the identity the link list is opened with. */
    private fun addonIdentity(cardId: String, type: String, title: String, target: AddonLinkTarget): PlaybackIdentity {
        // The video id goes in the card id so each episode has its own entry.
        val identity = PlaybackIdentity("$cardId#${target.videoId}", type, title)
        if (addonLinkTargets.size > 500) addonLinkTargets.clear()
        addonLinkTargets[identityKey(identity)] = target
        return identity
    }

    private fun channelTarget(addon: CatalogAddon, channel: LiveChannel) = addonIdentity(AddonContent.itemId(addon.id, channel.id), channel.type, channel.name,
        AddonLinkTarget(addon.address, addon.name, channel.type, channel.id, channel.name, "", true, channel.logo))

    /** The add-on's links for one video, parsed like any add-on's and in the viewer's usual order (best first). */
    private fun addonLinks(identity: PlaybackIdentity, target: AddonLinkTarget): List<SourceItem> {
        val links = resolver.addonLinks(Net.json("${target.address}/stream/${Net.encode(target.type)}/${Net.encode(target.videoId)}.json"), target.addonName, target.address)
        // Link rules (hidden qualities, words, release groups) are for film and episode releases: a live channel's links
        // have no quality or release name, and the rules would hide them all. They keep the add-on's own order.
        return if (target.live) links else orderForStreams(links, identity)
    }

    /** A live channel plays at once from the add-on's best link. No resume, no trackers. */
    private fun playChannel(addon: CatalogAddon, channel: LiveChannel) { noteZap(addon, channel); quickPlay(channelTarget(addon, channel)) }

    // ---- Channel up/down in the player: the list the playing channel was picked from ----
    /** The channels on screen where the viewer picks (the category's cards, the guide's rows, the favourites), each with its source. */
    private var liveListing: () -> List<Pair<CatalogAddon, LiveChannel>> = { emptyList() }
    /** Set by the Live TV cards page: Back returns to the grid's top first (false when already there or elsewhere). */
    private var liveCardsBack: (() -> Boolean)? = null
    private var zapChannels: List<Pair<CatalogAddon, LiveChannel>> = emptyList()
    private var zapIndex = 0
    /** Set by the TV Guide: opens a channel its own way (reusing the picture's link, following it with focus). */
    private var zapOpen: ((LiveChannel) -> Unit)? = null
    private fun noteZap(addon: CatalogAddon, channel: LiveChannel) {
        val list = liveListing()
        val at = list.indexOfFirst { it.first.id == addon.id && it.second.id == channel.id }
        zapChannels = if (at >= 0) list else emptyList(); zapIndex = at.coerceAtLeast(0)
        LiveZap.enabled = zapChannels.size > 1
        LiveZap.next = LiveZap.Next { step, named, ready ->
            val channels = zapChannels
            if (channels.size < 2) return@Next false
            zapIndex = Math.floorMod(zapIndex + step, channels.size)
            val (owner, channel) = channels[zapIndex]
            named(channel.name)
            // The guide follows along: Back from the player finds this channel, still playing in its picture.
            if (guideSessionChannel.isNotEmpty()) guideSessionChannel = channel.id
            guideWatched = channel.id; guideFocusRow = zapIndex
            val identity = channelTarget(owner, channel)
            val target = addonLinkTargets[identityKey(identity)] ?: run { ready(null); return@Next true }
            worker.execute {
                val best = runCatching { addonLinks(identity, target).firstOrNull() }.getOrNull()
                val intent = best?.let { liveZapIntent(it, target, liveGuideJson(target, fetch = true)) }
                runOnUiThread { ready(intent) }
            }
            true
        }
    }

    /** Plays the best link for an add-on video straight away (a notice while the add-on is asked). */
    private fun quickPlay(identity: PlaybackIdentity) {
        val target = addonLinkTargets[identityKey(identity)] ?: return
        val request = generation
        toast(getString(R.string.live_opening, identity.title))
        worker.execute {
            val result = runCatching { addonLinks(identity, target) }
            runOnUiThread {
                if (isFinishing || isDestroyed || request != generation) return@runOnUiThread
                val links = result.getOrElse { toast(uiErrorMessage(it as? Exception ?: Exception(it))); return@runOnUiThread }
                val best = links.firstOrNull() ?: run { toast(getString(R.string.live_no_stream, identity.title)); return@runOnUiThread }
                playAddonLink(best, target)
            }
        }
    }

    private fun playAddonLink(source: SourceItem, target: AddonLinkTarget) {
        cancelAutoplayCountdown()
        playingSourceText = "${source.title} · ${source.detail}"; playingMedia = playingSourceText to source.sizeBytes
        playingAddon = source.addon; playingSubtitles = source.subtitles; playingIptv = source.providerId.startsWith("iptv-")
        playingSourceName = if (IptvAccounts.idOf(target.address) != null) target.addonName else ""
        playingGuide = liveGuideJson(target, fetch = false)
        play(source.directUrl, target.playerTitle, null, target.key, headers = source.headers, live = target.live,
            logo = if (target.live) target.art else "")
    }

    /** A live IPTV channel's programmes for the player ("t"/"s"/"e"); [fetch] asks the provider when none are kept (not on the main thread). */
    private fun liveGuideJson(target: AddonLinkTarget, fetch: Boolean): String = if (!target.live) "" else IptvAccounts.idOf(target.address)?.let { account ->
        val list = iptv.guideKept(account, target.videoId).ifEmpty { if (fetch) runCatching { iptv.guide(account, target.videoId) }.getOrDefault(emptyList()) else emptyList() }
        org.json.JSONArray().apply { list.forEach { put(org.json.JSONObject().put("t", it.title).put("s", it.start).put("e", it.stop)) } }
            .takeIf { it.length() > 0 }?.toString()
    }.orEmpty()

    /** The player's intent for a live channel switched to in the player (channel up/down): what [play] would give it. */
    private fun liveZapIntent(source: SourceItem, target: AddonLinkTarget, guide: String): Intent =
        Intent(this, PlayerActivity::class.java).putExtra("url", source.directUrl).putExtra("title", target.playerTitle)
            .putExtra("key", target.key).putExtra("resume", 0L).putExtra("headers", org.json.JSONObject(source.headers).toString())
            .putExtra("media_name", "${source.title} · ${source.detail}").putExtra("media_size", source.sizeBytes ?: 0L)
            .putExtra("source_addon", source.addon).putExtra("live", true).putExtra("single_connection", true)
            .putExtra("channel_logo", target.art).putExtra("epg", guide)
            .putExtra("source_name", if (IptvAccounts.idOf(target.address) != null) target.addonName else "")
            .putExtra("iptv", source.providerId.startsWith("iptv-") || Iptv.isIptvLink(source.directUrl))
            .putExtra("stream_subtitles", dev.pov.tv.data.StreamSubtitle.toJson(source.subtitles))
            .putExtra("keep_session", guideSessionChannel.isNotEmpty())

    /** The normal link list (logos, badges, sorting) for an add-on video: only that add-on's links. */
    private fun addonSources(identity: PlaybackIdentity, target: AddonLinkTarget) {
        val reopen = { showSources(identity, manual = true) }
        current = reopen
        onLinksPage = true; updateCastButton()
        val id = page(identity.title)
        if (flix) { sourcesBackdrop(identity, keep = heroBackdrop.visibility == View.VISIBLE); if (target.art.startsWith("https://")) image(sourcesArt, target.art, feature = true) }
        val status = text(getString(R.string.t_searching_for_links), 13, muted)
        body.addView(status, margin(-1, -2, top = 12, bottom = 12))
        focusAfterRender(id)
        worker.execute {
            val result = runCatching { addonLinks(identity, target) }
            runOnUiThread {
                if (id != generation || isDestroyed) return@runOnUiThread
                body.removeView(status)
                result.onSuccess { links ->
                    if (links.isEmpty()) { body.addView(text(getString(R.string.live_no_stream, identity.title), 15, muted), margin(-1, -2, top = 8)); focusAfterRender(id); return@onSuccess }
                    sourceResults(identity, links, emptyList(), reopen = reopen, allLinks = true,
                        extraTop = { body.addView(text(getString(R.string.addon_links_note, target.addonName), 12, muted), margin(-1, -2, bottom = 12)) })
                    if (flix && target.art.startsWith("https://")) image(sourcesArt, target.art, feature = true)
                }.onFailure { error -> showError(error as? Exception ?: Exception(error)); focusAfterRender(id) }
            }
        }
    }

    /** The saved-progress key for one video of an add-on title: "addon:<type>:<card id>#<video id>". */
    private fun addonVideoKey(item: MediaItemData, videoId: String) = "addon:${item.type}:${item.imdbId}#$videoId"

    /** The add-on title a saved-progress key belongs to (Continue Watching opens its page), or null for other keys. */
    private fun addonResumeTarget(key: String, title: String = ""): MediaItemData? {
        if (!key.startsWith("addon:")) return null
        val rest = key.removePrefix("addon:")
        val type = rest.substringBefore(':', "").takeIf { it.isNotBlank() } ?: return null
        val card = rest.substringAfter(':').substringBeforeLast('#')
        return if (AddonContent.parseItem(card) != null) MediaItemData(card, type, title.substringBefore(" · ")) else null
    }

    /** Saved progress (0..1) for one add-on video, or null when it hasn't been started. */
    private fun addonProgress(key: String): Double? = history.recent().firstOrNull { it.key == key }
        ?.takeIf { it.duration > 0 && it.position > 30_000 }?.let { (it.position.toDouble() / it.duration).coerceIn(0.0, 1.0) }

    /** Add-on details already fetched this session, so going back to a page opens it at once. */
    private val addonMetaCache = LruCache<String, AddonMeta>(40)
    /** Add-on titles matched to an IMDb title, kept on this device: card id → "tt…|type", or "-" for no match. */
    private val addonMatchPrefs get() = getSharedPreferences("pov_addon_matches", MODE_PRIVATE)

    /** The first IMDb title of [type] with the same name and year, with its full details (logo, ratings, cast). */
    private fun findAddonMatch(name: String, type: String, year: String): MediaItemData? =
        catalog.search(name, type).firstOrNull { AddonMatch.same(it.title, name) && AddonMatch.sameYear(it.year, year) }
            ?.let { cachedDetails(it) ?: runCatching { fetchDetails(it) }.getOrDefault(it) }

    /**
     * An add-on title's details and the IMDb title it is (same name and year), for its logo, cast photos, ratings and
     * trailer. The add-on and the search are asked at the same time; a match (or no match) is remembered on this device,
     * so the next visit skips the search. Only a confident match counts; playback always stays with the add-on.
     */
    private fun loadAddonTitle(address: String, item: MediaItemData, ownId: String): Pair<AddonMeta, MediaItemData?> {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val metaTask = pool.submit(java.util.concurrent.Callable {
                synchronized(addonMetaCache) { addonMetaCache.get(item.imdbId) } ?: addonContent.meta(address, item.type, ownId)
                    .also { synchronized(addonMetaCache) { addonMetaCache.put(item.imdbId, it) } }
            })
            val saved = addonMatchPrefs.getString(item.imdbId, null)
            if (saved == "-") return metaTask.get() to null
            if (saved != null) {
                val known = MediaItemData(saved.substringBefore('|'), saved.substringAfter('|', "movie"), item.title)
                val details = pool.submit(java.util.concurrent.Callable { cachedDetails(known) ?: runCatching { fetchDetails(known) }.getOrNull() })
                return metaTask.get() to details.get()
            }
            // Not seen before: search films and shows by the card's name while the add-on is asked for details.
            val cardName = AddonMatch.cleanTitle(item.title)
            val early = if (cardName.isBlank()) emptyMap() else listOf("movie", "series").associateWith { type ->
                pool.submit(java.util.concurrent.Callable { findAddonMatch(cardName, type, item.year) })
            }
            val meta = metaTask.get()
            val type = if (meta.videos.any { it.season > 0 || it.episode > 0 } || meta.videos.size > 1) "series" else "movie"
            val metaName = AddonMatch.cleanTitle(meta.name.ifBlank { item.title })
            val year = meta.year.ifBlank { item.year }
            var failed = false
            var found = early[type]?.let { task -> runCatching { task.get(20, java.util.concurrent.TimeUnit.SECONDS) }.onFailure { failed = true }.getOrNull() }
                ?.takeIf { AddonMatch.sameYear(it.year, year) }
            // The add-on's own name differs from the card's (or the card had none): search once more by that name.
            if (found == null && metaName.isNotBlank() && !AddonMatch.same(metaName, cardName))
                found = runCatching { findAddonMatch(metaName, type, year) }.onFailure { failed = true }.getOrNull()
            // A failed search is not remembered as "no match": the next visit tries again.
            if (found != null || !failed) addonMatchPrefs.edit().apply {
                if (addonMatchPrefs.all.size > 3000) clear()
                putString(item.imdbId, found?.let { "${it.imdbId}|${it.type}" } ?: "-")
            }.apply()
            return meta to found
        } finally { pool.shutdownNow() }
    }

    /**
     * An add-on title's own page. When it matches an IMDb title the page looks like any other (logo, ratings, cast
     * photos, trailer); otherwise the add-on's own details. Episodes are thumbnail cards; links come from the add-on only.
     * Progress is kept on this device per video; nothing goes to the trackers.
     */
    private fun addonTitlePage(item: MediaItemData) {
        current = { addonTitlePage(item) }
        val (addonId, ownId) = AddonContent.parseItem(item.imdbId) ?: return
        val addon = catalogAddons.load().firstOrNull { it.id == addonId }
        val id = page("")
        if (flix) { placeBackdrop(home = false); heroBackdrop.visibility = View.VISIBLE; backdropStandIn(item); image(backdropArt, backdropFor(item), feature = true) }
        if (addon == null) {
            body.addView(text(item.title, if (DeviceLayout.phone) 24 else 29, ink, true), margin(-1, -2, bottom = 8))
            body.addView(text(getString(R.string.t_this_catalog_add_on_was_removed), 14, muted)); focusAfterRender(id); return
        }
        read(id, { loadAddonTitle(addon.address, item, ownId) }) { (meta, match) ->
            val name = meta.name.ifBlank { item.title }
            val shown = item.copy(title = name, poster = meta.poster.ifBlank { item.poster }, background = meta.background.ifBlank { item.background },
                description = meta.description.ifBlank { item.description })
            val type = meta.type.ifBlank { item.type }
            val copyWidth = if (DeviceLayout.phone) -1 else 560
            if (match != null) {
                // The matched title's own header: logo, facts, ratings, synopsis (and its trailer behind, as usual).
                hero(match.copy(background = match.background.ifBlank { shown.background }), false, if (DeviceLayout.phone) 4 else 3)
            } else {
                if (flix && backdropFor(shown) != backdropFor(item)) image(backdropArt, backdropFor(shown), feature = true)
                body.addView(text(name, if (DeviceLayout.phone) 24 else 29, ink, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, margin(copyWidth, -2, bottom = 6))
                val facts = listOf(meta.year, meta.genres.take(3).joinToString(", ")).filter(String::isNotBlank).joinToString("  ·  ")
                if (facts.isNotBlank()) body.addView(text(facts, 12, muted), margin(copyWidth, -2, bottom = 10))
                if (shown.description.isNotBlank()) body.addView(text(shown.description, 14, ink).apply { maxLines = if (DeviceLayout.phone) 6 else 4; ellipsize = TextUtils.TruncateAt.END; setLineSpacing(dp(3).toFloat(), 1f) }, margin(copyWidth, -2, bottom = 8))
            }
            body.addView(text(getString(R.string.addon_title_from, addon.name), 12, muted), margin(copyWidth, -2, top = 2, bottom = 10))
            fun episodeName(video: AddonVideo) = when {
                video.season > 0 && video.episode > 0 -> "S${video.season} E${video.episode}"
                video.episode > 0 -> getString(R.string.t_episode_x, video.episode)
                else -> video.title
            }
            fun identityFor(videoId: String, label: String) = addonIdentity(item.imdbId, type, label,
                AddonLinkTarget(addon.address, addon.name, type, videoId, label, addonVideoKey(shown, videoId), false, backdropFor(shown)))
            fun playVideo(videoId: String, label: String) = quickPlay(identityFor(videoId, label))
            fun streamsFor(videoId: String, label: String) = navigate { showSources(identityFor(videoId, label), manual = true) }
            // A film (or a title with one video) plays straight away; a series lists its episodes as cards.
            val episodes = meta.videos.filter { meta.videos.size > 1 || it.season > 0 || it.episode > 0 }
            val actions = horizontalRow()
            if (episodes.isEmpty()) {
                val videoId = meta.videos.singleOrNull()?.id ?: meta.id
                val resume = history.resume(addonVideoKey(shown, videoId)) > 0
                actions.addView(primaryButton(getString(if (resume) R.string.addon_resume else R.string.t_play)) { playVideo(videoId, name) }, margin(150, 40, right = 12))
                actions.addView(button(getString(R.string.t_streams)) { streamsFor(videoId, name) }.apply { gravity = Gravity.CENTER }, margin(130, 40))
            } else {
                // Play picks up the episode last left part-way, else the first one.
                val next = episodes.firstOrNull { history.resume(addonVideoKey(shown, it.id)) > 0 } ?: episodes.first()
                val resume = history.resume(addonVideoKey(shown, next.id)) > 0
                actions.addView(primaryButton("${getString(if (resume) R.string.addon_resume else R.string.t_play)}  ${episodeName(next)}") {
                    playVideo(next.id, "$name · ${episodeName(next)}")
                }.apply { setPadding(dp(18), 0, dp(18), 0) }, margin(-2, 40, right = 12))
                actions.addView(button(getString(R.string.t_streams)) { streamsFor(next.id, "$name · ${episodeName(next)}") }.apply { gravity = Gravity.CENTER }, margin(130, 40))
                addonEpisodes(item, shown, episodes, next, ::episodeName, { video -> playVideo(video.id, "$name · ${episodeName(video)}") },
                    { video -> streamsFor(video.id, "$name · ${episodeName(video)}") })
            }
            // The matched title's cast with photos, as on any title page.
            if (match != null) castRow(id, match) else if (meta.cast.isNotEmpty())
                body.addView(text(getString(R.string.addon_title_cast, meta.cast.take(6).joinToString(", ")), 12, muted).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, margin(copyWidth, -2, top = 12))
            moreFromAddon(id, addon, item)
            body.addView(text(getString(R.string.addon_title_note), 11, muted), margin(copyWidth, -2, top = 16))
        }
    }

    /** Season tabs over a sideways row of episode thumbnail cards (the phone: a list with stills), like any show's. */
    private fun addonEpisodes(item: MediaItemData, show: MediaItemData, episodes: List<AddonVideo>, next: AddonVideo, name: (AddonVideo) -> String,
                              play: (AddonVideo) -> Unit, streams: (AddonVideo) -> Unit) {
        val seasons = episodes.map { it.season }.distinct()
        val key = "addon:${item.imdbId}"
        var season = selectedSeasons[key]?.takeIf { it in seasons } ?: next.season
        val host = column()
        fun render() {
            host.removeAllViews()
            val list = episodes.filter { it.season == season }
            if (DeviceLayout.tv) {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false; setPadding(dp(12), dp(10), dp(24), dp(12)) }
                val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; clipChildren = false; clipToPadding = false; addView(row) }
                list.forEach { video -> row.addView(addonEpisodeCard(video, show, name(video), play, streams), margin(250, 141, right = 14)) }
                // The row opens on the episode to watch next.
                val at = list.indexOfFirst { it.id == next.id }
                if (at > 0) row.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                    override fun onLayoutChange(view: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                        val card = row.getChildAt(at) ?: return
                        if (card.width == 0) return
                        row.removeOnLayoutChangeListener(this)
                        scroll.scrollTo((card.left - dp(12)).coerceAtLeast(0), 0)
                    }
                })
                host.addView(scroll, margin(-1, -2).apply { leftMargin = -dp(12) })
            } else list.forEach { video -> host.addView(addonEpisodeRow(video, show, name(video), play, streams), margin(-1, -2, bottom = 8)) }
        }
        if (seasons.size > 1) {
            val tabs = horizontalRow()
            val views = mutableListOf<Pair<Int, TextView>>()
            seasons.forEach { number ->
                val tab = text(getString(R.string.t_season_x, number), 13, ink, true).apply {
                    gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
                    tag = "addon-season:$number"
                }
                tab.setOnFocusChangeListener { _, focused -> paintSeasonTab(tab, number == season, focused) }
                tab.setOnClickListener {
                    if (number == season) return@setOnClickListener
                    season = number; selectedSeasons[key] = number
                    views.forEach { (value, view) -> paintSeasonTab(view, value == season, view.hasFocus()) }
                    render()
                }
                paintSeasonTab(tab, number == season, false)
                views += number to tab
                tabs.addView(tab, margin(-2, 36, right = 8))
            }
        }
        body.addView(host, margin(-1, -2, top = 8))
        render()
    }

    private fun addonEpisodeCard(video: AddonVideo, show: MediaItemData, label: String, play: (AddonVideo) -> Unit, streams: (AddonVideo) -> Unit): View {
        val frame = FrameLayout(this).apply {
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; clipChildren = false
            tag = "addon-episode:${video.id.take(120)}"; contentDescription = "$label. ${video.title}"
        }
        val artFrame = FrameLayout(this).apply { background = rounded(panel, 8); clipToOutline = true }
        val art = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        artFrame.addView(art, FrameLayout.LayoutParams(-1, -1))
        image(art, thumbnail(video.thumbnail.ifBlank { backdropFor(show) }))
        artFrame.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, 0xD9000000.toInt())) }, FrameLayout.LayoutParams(-1, -1))
        val copy = column().apply { setPadding(dp(10), 0, dp(10), dp(10)) }
        copy.addView(text(video.title.ifBlank { label }, 13, Color.WHITE, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2))
        copy.addView(text(listOf(label, video.released).filter(String::isNotBlank).joinToString("  ·  "), 11, 0xFFD0D0D0.toInt()), margin(-1, -2, top = 2))
        artFrame.addView(copy, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        frame.addView(artFrame, FrameLayout.LayoutParams(-1, -1))
        addonProgress(addonVideoKey(show, video.id))?.let { progress -> frame.addView(progressBar(progress), FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM).apply { leftMargin = dp(9); rightMargin = dp(9); bottomMargin = dp(4) }) }
        frame.setOnFocusChangeListener { view, focused ->
            val glide = posterGlide(view, radius = 8, scale = 1.05f)
            if (glide != null) glide.focusChanged(view, focused)
            else if (flix) FadeDrawable.foreground(view, if (focused) FocusRingDrawable(Color.WHITE, dp(8).toFloat(), true, dp(1).toFloat()) else null)
            view.animate().scaleX(if (focused) 1.05f else 1f).scaleY(if (focused) 1.05f else 1f).setDuration(130).start()
            if (focused) keepCardInRow(view)
        }
        frame.setOnClickListener { play(video) }
        frame.setOnLongClickListener {
            holdMenu("${show.title} · $label", listOf(getString(R.string.t_play) to { play(video) }, getString(R.string.t_streams) to { streams(video) }))
            true
        }
        return frame.pressable(8)
    }

    private fun addonEpisodeRow(video: AddonVideo, show: MediaItemData, label: String, play: (AddonVideo) -> Unit, streams: (AddonVideo) -> Unit): View {
        val row = LinearLayout(this).apply {
            gravity = Gravity.TOP; minimumHeight = dp(80); setPadding(dp(6), dp(6), dp(12), dp(6)); background = rounded(withAlpha(Color.WHITE, 14), 6)
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
            tag = "addon-episode:${video.id.take(120)}"; contentDescription = "$label. ${video.title}"
        }
        val still = FrameLayout(this).apply { background = rounded(panel, 4); clipToOutline = true }
        val art = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        still.addView(art, FrameLayout.LayoutParams(-1, -1))
        image(art, video.thumbnail.ifBlank { backdropFor(show) }, feature = true)
        addonProgress(addonVideoKey(show, video.id))?.let { progress -> still.addView(progressBar(progress), FrameLayout.LayoutParams(-1, dp(3), Gravity.BOTTOM)) }
        row.addView(still, LinearLayout.LayoutParams(dp(120), dp(68)))
        val copy = column().apply { setPadding(dp(10), dp(2), 0, 0) }
        copy.addView(text(listOf(label, video.released).filter(String::isNotBlank).joinToString("  ·  "), 11, muted, true))
        copy.addView(text(video.title, 15, ink, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 4))
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        row.setOnClickListener { play(video) }
        row.setOnLongClickListener {
            holdMenu("${show.title} · $label", listOf(getString(R.string.t_play) to { play(video) }, getString(R.string.t_streams) to { streams(video) }))
            true
        }
        return row.pressable(6)
    }

    private fun progressBar(progress: Double): View = FrameLayout(this).apply {
        background = rounded(0xFF34424D.toInt(), 3)
        val fill = View(this@MainActivity).apply { background = rounded(theme.palette.progress, 3) }
        addView(fill, FrameLayout.LayoutParams(0, -1))
        addOnLayoutChangeListener { track, _, _, _, _, _, _, _, _ ->
            val width = (track.width * progress).roundToInt()
            if (fill.layoutParams.width != width) fill.layoutParams = fill.layoutParams.apply { this.width = width }
        }
    }

    /** "More from <catalog>": other titles from the add-on's first add-on-title catalog, as a poster row. */
    private fun moreFromAddon(id: Int, addon: CatalogAddon, item: MediaItemData) {
        val catalog = addon.catalogs.firstOrNull { !it.native && !it.live } ?: return
        val slot = column(); body.addView(slot, margin(-1, -2, top = 6))
        worker.execute {
            val items = runCatching { catalogAddons.items(addon, catalog) }.getOrDefault(emptyList()).filter { it.imdbId != item.imdbId }
            runOnUiThread {
                if (id != generation || isDestroyed || items.isEmpty() || !slot.isAttachedToWindow) return@runOnUiThread
                mediaRow(getString(R.string.addon_more_from, catalog.name), items, host = slot)
            }
        }
    }

    /** After a source add-on is added: if it also has catalogs (rows or live channels), offer them right away. */
    private fun offerAddonCatalogs(provider: SourceProvider) {
        val address = SourceProviders.endpoint(provider.address)
        if (catalogAddons.load().any { it.address == address }) return
        worker.execute {
            val found = runCatching { catalogAddons.inspect(address) }.getOrNull() ?: return@execute
            if (found.second.isEmpty()) return@execute
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val live = found.second.count { it.live }; val rows = found.second.size - live
                val name = found.first.ifBlank { provider.name }
                val summary = listOfNotNull(getString(R.string.live_offer_rows, rows).takeIf { rows > 0 }, getString(R.string.live_offer_live, live).takeIf { live > 0 }).joinToString(", ")
                AlertDialog.Builder(this).setTitle(getString(R.string.live_offer_title, name)).setMessage(getString(R.string.live_offer_message, name, summary))
                    .setPositiveButton(getString(R.string.live_offer_pick)) { _, _ -> pickAddonCatalogs(null, address, name, found.second) }
                    .setNegativeButton(getString(R.string.live_offer_later), null).show()
            }
        }
    }

    /** Top 10 shelves first; titles already in a Top 10 leave the other rows, and a row emptied that way is dropped. */
    private fun homeLineup(movies: List<MediaItemData>, shows: List<MediaItemData>, rows: List<CatalogApi.HomeShelf?>): List<CatalogApi.HomeShelf> {
        val ranked = mapOf("movie" to movies.take(10).map { it.imdbId }.toSet(), "series" to shows.take(10).map { it.imdbId }.toSet())
        // Rows after Top 10 follow the viewer's order from Settings → Home rows, without the ones they switched off.
        val liked = if (flix && likedOnHome()) likedRowsCache().map { CatalogApi.HomeShelf(it.title, "liked", emptyList(), id = it.id) } else emptyList()
        val others = homeRows.visible(rows.filterNotNull() + liked) { it.id }.mapNotNull { row ->
            if (row.id.startsWith(LIKED_ROW)) return@mapNotNull row
            if (row.unavailable) return@mapNotNull row
            // An add-on row that came back with nothing playable stays, saying so, instead of silently vanishing.
            if (row.items.isEmpty() && row.id.startsWith("addon:")) return@mapNotNull row
            // An MDBList list is the viewer's own pick: shown whole, in its own order, even titles in a Top 10.
            if (row.id.startsWith(MdbListLists.ROW)) return@mapNotNull row
            row.copy(items = row.items.filter { it.imdbId !in ranked[row.type].orEmpty() }).takeIf { it.items.isNotEmpty() }
        }
        return listOf(CatalogApi.HomeShelf(TOP10_MOVIES, "movie", movies), CatalogApi.HomeShelf(TOP10_SHOWS, "series", shows)) + others
    }
    private fun tmdbRegion() = store.get(TMDB_REGION).ifBlank { java.util.Locale.getDefault().country.ifBlank { "US" } }
    private fun countryName(code: String) = java.util.Locale("", code).getDisplayCountry(java.util.Locale.ENGLISH).ifBlank { code }

    private fun homeContinueWatching(id: Int) {
        val host = column().apply { tag = "wetrakr-home-continue" }
        body.addView(host, margin(-1, -2, top = 10))
        host.addView(text(getString(R.string.t_continue_watching_x, wetrakr.name), if (flix) theme.layout.sectionTitleSizeSp else 20, ink, true), margin(-1, -2, bottom = if (flix) 6 else 8))
        val row = if (flix) horizontalRow(host) else LinearLayout(this).apply { setPadding(dp(3), dp(4), dp(10), dp(4)); clipChildren = false }
        if (!flix) {
            val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; isFocusable = false }
            scroll.addView(row); host.addView(scroll)
        }
        fun fill(progress: List<Pair<PlaybackIdentity, Double>>) {
            row.removeAllViews(); host.findViewWithTag<View>("wetrakr-empty")?.let(host::removeView)
            // WeTrakr is authoritative here, including progress made on other devices.
            if (progress.isEmpty()) host.addView(text(getString(R.string.t_nothing_in_progress_on_x, wetrakr.name), 13, muted).apply { tag = "wetrakr-empty" })
            progress.forEach { (identity, percent) -> remoteProgress[identityKey(identity)] = percent }
            // A tracker can hold hundreds of paused titles; Home shows the most recent ones.
            progress.take(CONTINUE_LIMIT).forEach { (identity, percent) ->
                val caption = listOf(if (identity.type == "series") "S${identity.season} E${identity.episode}" else "", "${percent.toInt()}%").filter { it.isNotBlank() }.joinToString(" · ")
                val item = MediaItemData(identity.imdbId, identity.type, identity.title)
                val open: () -> Unit = { continuePlayback(identity) }
                row.addView((if (resumeCards()) resumeCard(item, percent / 100, episodeLine(identity), getString(R.string.t_x_watched, percent.toInt()), open) else tile(item, wide = true, progress = percent / 100, caption = caption, action = open))
                    .apply { continueOptions(this, "", identity, identity.title) }, continueSlot())
            }
        }
        // The last list is kept encrypted with the account revision, so the row shows instantly on launch.
        val revision = wetrakr.accountRevision()
        refreshContinue = refresh@{ force ->
            val tracker = wetrakr
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - continueRefreshedAt < 6_000) return@refresh
            continueRefreshedAt = now
            worker.execute {
                val fresh = try { tracker.refreshContinueWatching(); tracker.continueWatching() } catch (_: Exception) { null }
                runOnUiThread {
                    if (fresh == null || isDestroyed || tracker.accountRevision() != revision || !row.isAttachedToWindow) return@runOnUiThread
                    TvContinueWatching.rememberRemote(this,revision,fresh)
                    // Back from the player, focus is still on the card that was played: refill anyway, and keep focus
                    // in the row on its first card (the title just watched).
                    val focused = row.hasFocus()
                    if (!focused || force) { fill(fresh); continueStale = false; if (focused) row.getChildAt(0)?.requestFocus() }
                }
            }
        }
        val cached = cachedContinueWatching()
        cached?.let(::fill)
        read(id, { wetrakr.continueWatching() }) { progress ->
            TvContinueWatching.rememberRemote(this,revision,progress)
            // Refreshing never pulls the row out from under a viewer who is browsing it.
            if (progress != cached && !row.hasFocus()) fill(progress)
        }
    }

    /**
     * Up Next on Home, under Continue Watching: the next episode of each show being watched on the tracker (Trakt,
     * WeTrakr or Simkl). Shown only when there is something; Settings → Home can turn it off.
     */
    private fun homeUpNext(id: Int) {
        if (!upNextOnHome()) { runCatching { android.util.Log.i("PovUpNext", "Up Next on Home is off") }; return }
        val host = column().apply { tag = "wetrakr-home-up-next" }
        body.addView(host, margin(-1, -2, top = 10))
        read(id, { try { wetrakr.nextEpisodes() } catch (error: Exception) {
            runCatching { android.util.Log.w("PovUpNext", "${wetrakr.name}: ${error.message}", error) }; throw error } }) { next ->
            runCatching { android.util.Log.i("PovUpNext", "${wetrakr.name}: ${next.size} next episodes for Home") }
            if (next.isEmpty()) return@read
            host.addView(text(getString(R.string.t_up_next_x, wetrakr.name), if (flix) theme.layout.sectionTitleSizeSp else 20, ink, true),
                margin(-1, -2, bottom = if (flix) 6 else 8))
            val row = horizontalRow(host)
            next.take(CONTINUE_LIMIT).forEach { identity ->
                row.addView(tile(MediaItemData(identity.imdbId, "series", identity.title), caption = "S${identity.season} E${identity.episode}") { navigate { showSources(identity) } },
                    margin(cardWidth(), theme.layout.cardHeightDp, right = theme.layout.cardGapDp))
            }
        }
    }
    private fun upNextOnHome() = store.get(UP_NEXT_HOME) != "false"  // on unless the viewer turns it off

    private fun homeLikedLists(id: Int) {
        if (!likedOnHome()) return
        if (!flix) { likedListSources().forEach { likedLists(id, true, it) }; return }
        // Lists already known have their place in the viewer's order (see homeLineup); new ones join at the end.
        val known = likedRowsCache().map { it.id }.toSet()
        likedListSources().forEach { tracker ->
            read(id, { tracker.likedLists() }) { lists ->
                saveLikedRows(tracker, lists)
                val hidden = homeRows.hidden
                lists.filter { (listId, _) -> likedRowId(tracker, listId).let { it !in known && it !in hidden } }.forEach { (listId, title) ->
                    val slot = column().apply { tag = "liked-slot:${likedRowId(tracker, listId)}" }
                    body.addView(slot, margin(-1, -2))
                    fillLikedShelf(id, slot, tracker, listId, title)
                }
            }
        }
    }

    private data class LikedRow(val id: String, val tracker: String, val trackerName: String, val listId: String, val title: String)
    private fun likedOnHome() = !publicPreview && ::store.isInitialized && store.get("wetrakr.home_liked_opt_in") == "true"
    private fun likedRowId(tracker: Tracker, listId: String) = "$LIKED_ROW${tracker.name.lowercase()}:$listId"

    /** The liked lists Home showed last, so Settings → Home rows can order them and Home can place them before they load. */
    private fun likedRowsCache(): List<LikedRow> = runCatching {
        val array = org.json.JSONArray(store.get(LIKED_ROWS_KEY).ifBlank { "[]" })
        (0 until array.length()).map { index -> array.getJSONObject(index).let {
            LikedRow(it.getString("id"), it.getString("tracker"), it.optString("name"), it.getString("list"), it.getString("title")) } }
    }.getOrDefault(emptyList())

    private fun saveLikedRows(tracker: Tracker, lists: List<Pair<String, String>>) {
        val key = tracker.name.lowercase()
        val rows = likedRowsCache().filter { it.tracker != key } + lists.map { (listId, title) -> LikedRow(likedRowId(tracker, listId), key, tracker.name, listId, title) }
        store.put(LIKED_ROWS_KEY, org.json.JSONArray(rows.map { row ->
            org.json.JSONObject().put("id", row.id).put("tracker", row.tracker).put("name", row.trackerName).put("list", row.listId).put("title", row.title)
        }).toString())
    }

    /** A known liked list in its place on Home: an empty slot now, its titles when they arrive. */
    private fun likedShelf(id: Int, rowId: String) {
        val row = likedRowsCache().firstOrNull { it.id == rowId } ?: return
        val tracker = likedListSources().firstOrNull { it.name.lowercase() == row.tracker } ?: return
        val slot = column().apply { tag = "liked-slot:$rowId" }
        body.addView(slot, margin(-1, -2))
        fillLikedShelf(id, slot, tracker, row.listId, row.title)
    }

    private fun fillLikedShelf(id: Int, slot: LinearLayout, tracker: Tracker, listId: String, title: String) {
        // A liked list its owner made private or deleted answers 401/403 while the account is fine: drop that shelf.
        read(id, { try { tracker.likedListPreview(listId) } catch (_: Exception) { null } }) { items ->
            if (items == null) { body.removeView(slot); return@read }
            mediaRow(title, items, slot) {
                navigate { val pageId = page(title, getString(R.string.t_liked_list_wetrakr)); read(pageId, { tracker.likedListItems(listId) }) { mediaGrid(it) } }
            }
        }
    }

    private fun likedLists(id: Int, home: Boolean, wetrakr: Tracker = this.wetrakr) {
        val host = column().apply { tag = if (home) "wetrakr-home-liked:${wetrakr.name}" else "wetrakr-section-liked" }
        body.addView(host, margin(-1, -2, top = 10))
        if (flix) { flixLikedLists(id, host, wetrakr); return }
        read(id, { wetrakr.likedLists() }) { lists ->
            if (lists.isEmpty() && !home) host.addView(text(getString(R.string.t_no_liked_lists_on_x_yet, wetrakr.name), 13, muted))
            if (lists.isNotEmpty()) {
                host.addView(text(getString(R.string.t_liked_lists_x, wetrakr.name), 20, ink, true), margin(-1, -2, bottom = 8))
                lists.forEach { (listId, title) ->
                    host.addView(button("$title  ›") {
                        navigate { val pageId = page(title, getString(R.string.t_liked_list_wetrakr)); read(pageId, { wetrakr.likedListItems(listId) }) { mediaGrid(it) } }
                    }, margin(-1, 40, bottom = 4))
                    val row = LinearLayout(this).apply { setPadding(dp(3), dp(4), dp(10), dp(4)); clipChildren = false }
                    host.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; clipChildren = false; addView(row) })
                    read(id, { wetrakr.likedListPreview(listId) }) { items ->
                        items.forEach { item -> row.addView(card(item), margin(cardWidth(), theme.layout.cardHeightDp, right = theme.layout.cardGapDp)) }
                    }
                }
            }
        }
    }

    /**
     * Flix: every liked list becomes an ordinary shelf (title, cards, "See all" for the whole list). Each shelf is
     * its own page section so it tucks away under the feature like the others; slots keep the lists' order.
     */
    private fun flixLikedLists(id: Int, anchor: LinearLayout, wetrakr: Tracker = this.wetrakr) {
        read(id, { wetrakr.likedLists() }) { lists ->
            var index = body.indexOfChild(anchor)
            lists.forEach { (listId, title) ->
                val slot = column().apply { tag = "wetrakr-liked:${wetrakr.name}:$listId" }
                body.addView(slot, ++index, margin(-1, -2))
                // A liked list its owner made private or deleted answers 401/403 while the account is fine:
                // drop that shelf instead of a page-wide "authorization expired" error.
                read(id, { try { wetrakr.likedListPreview(listId) } catch (_: Exception) { null } }) { items ->
                    if (items == null) { body.removeView(slot); return@read }
                    mediaRow(title, items, slot) {
                        navigate { val pageId = page(title, getString(R.string.t_liked_list_wetrakr)); read(pageId, { wetrakr.likedListItems(listId) }) { mediaGrid(it) } }
                    }
                }
            }
        }
    }

    private fun hero(item: MediaItemData, showAction: Boolean = true) = hero(item, showAction, 0)
    private fun hero(item: MediaItemData, showAction: Boolean, synopsisLines: Int) {
        if (flix) { streamingHero(item, showAction, synopsisLines = synopsisLines); return }
        val layout = theme.layout
        val split = layout.hero == HeroComposition.SPLIT
        val full = layout.hero == HeroComposition.FULL_BLEED
        val height = if (!showAction) 262 else layout.heroHeightDp
        val frame = FrameLayout(this).apply { clipChildren = false; tag = "featured-hero" }
        val art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        val address = item.background.ifBlank { item.poster }
        if (full) {
            heroBackdrop.layoutParams.height = dp(height + layout.headerHeightDp + 22) + body.paddingTop
            heroBackdrop.requestLayout()
            heroBackdrop.visibility = View.VISIBLE
            image(backdropArt, address)
        } else {
            val artFrame = FrameLayout(this).apply { background = rounded(panel, layout.cornerRadiusDp); clipToOutline = true }
            artFrame.addView(art, FrameLayout.LayoutParams(-1, -1)); image(art, address)
            if (!split) artFrame.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.BLACK, withAlpha(Color.BLACK, 130), Color.TRANSPARENT)) }, FrameLayout.LayoutParams(-1, -1))
            frame.addView(artFrame, FrameLayout.LayoutParams(if (split) dp(577) else -1, -1, Gravity.END))
        }
        val copy = column()
        val copyWidth = if (split) 311 else 410
        val title = text(item.title.uppercase(), layout.titleSizeSp, ink).apply {
            typeface = Typeface.create(layout.titleTypeface, Typeface.NORMAL)
            letterSpacing = layout.titleLetterSpacing; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            val measured = paint.measureText(text.toString()) + (text.length - 1).coerceAtLeast(0) * letterSpacing * textSize
            val ratio = (dp(copyWidth).toFloat() / measured.coerceAtLeast(1f)).coerceIn(0.58f, 1f)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, textSize * ratio)
        }
        if (split && showAction) copy.addView(text(greeting(), 16, ink), margin(-1, -2, bottom = 6))
        copy.addView(title, margin(-1, -2))
        copy.addView(text(listOf(item.year, UiText.of(item.genres.firstOrNull().orEmpty()), item.runtime).filter(String::isNotBlank).joinToString("  ·  "), 13, muted), margin(-1, -2, top = 5))
        val description = text(item.description, 13, muted).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END; setLineSpacing(dp(2).toFloat(), 1f)
        }
        if (item.description.isNotBlank()) copy.addView(description, margin(if (split) -1 else 345, -2, top = 10))
        val left = 0
        val copyTop = if (!showAction) 15 else 8
        val actionBottom = if (split) 10 else 16
        val availableCopy = dp(if (showAction) height - actionBottom - 38 - copyTop - 8 else height - copyTop - 10)
        repeat(10) {
            copy.measure(View.MeasureSpec.makeMeasureSpec(dp(copyWidth), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            if (copy.measuredHeight > availableCopy) {
                if (description.maxLines > 1) description.maxLines--
                else title.setTextSize(TypedValue.COMPLEX_UNIT_PX, (title.textSize * 0.9f).coerceAtLeast(dp(18).toFloat()))
            }
        }
        frame.addView(copy, FrameLayout.LayoutParams(dp(copyWidth), -2).apply { leftMargin = dp(left); topMargin = dp(copyTop) })
        if (showAction) {
            val actions = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val saved = if (publicPreview) null else history.continueWatching().firstOrNull { it.identity?.imdbId == item.imdbId }
            actions.addView(primaryButton(if (saved != null) getString(R.string.t_play) else getString(R.string.t_explore)) {
                if (saved?.identity != null) navigate { showSources(saved.identity) } else navigate { details(item) }
            }, margin(160, 38, right = 17))
            if (!split) actions.addView(button(getString(R.string.t_add_to_library)) {
                val tracker = weTrakrClient()
                if (tracker.connected()) load(generation, { tracker.setWatchlist(PlaybackIdentity(item.imdbId, item.type, item.title), true) }) { toast(getString(R.string.t_added_to_your_x_watchlist, tracker.name)) }
                else { toast(getString(R.string.t_connect_a_tracker_to_save_titles)); navigate { weTrakrPage() } }
            }.apply { background = rounded(withAlpha(panel, 90), 24) }, margin(159, 38))
            frame.addView(actions, FrameLayout.LayoutParams(dp(copyWidth), dp(38), Gravity.BOTTOM or Gravity.START).apply {
                leftMargin = dp(left); bottomMargin = dp(actionBottom)
            })
        }
        body.addView(frame, margin(-1, height, bottom = if (split) 10 else 0))
    }

    private var homeMenuFocus = false
    private var menuHoldUntil = 0L

    /** Home with focus on its content (the feature's Play, as at launch), the menu closed. */
    private fun openHomeContent() {
        if (retainedHome == null) retainHome()
        homeMenuFocus = false; destination = "home"; backStack.clear(); current = { home() }
        // Back pressed from the open menu: close it, so focus lands on the rows instead of staying in the menu.
        if (navigationViews.values.any { it.hasFocus() }) { setRailExpanded(false, animate = false); currentFocus?.clearFocus() }
        wantsContentFocus = true
        home(); refreshNavigation()
    }

    /** Android refuses focus to zero-width views, so the hidden menu opens before taking focus. */
    private fun openMenu(): Boolean {
        heroTrailer?.stop()
        val view = rail ?: return false
        // While a video plays, the menu opens on Now playing so it is one press away.
        val target = navigationViews["nowplaying"] ?: navigationViews[destination] ?: navigationViews["home"] ?: return false
        setRailExpanded(true, animate = false)
        fun attempt() { if (!target.requestFocus()) setRailExpanded(false) }
        // Focus only once the widened menu has been laid out; until then its items have no size.
        if (!view.isLayoutRequested && view.width > 0) view.post(::attempt)
        else view.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                v.removeOnLayoutChangeListener(this); v.post(::attempt)
            }
        })
        return true
    }

    private var bottomAligner: View.OnLayoutChangeListener? = null

    /**
     * Details open with their parts rising into place one after another: title, buttons, season tabs, episodes.
     * Each part moves on its own (never the whole page), briefly, so it stays smooth on TV hardware.
     */
    private fun riseIn() {
        val lift = dp(24).toFloat()
        for (index in 0 until minOf(body.childCount, 6)) {
            val child = body.getChildAt(index)
            child.animate().cancel(); child.alpha = 0f; child.translationY = lift
            child.animate().alpha(1f).translationY(0f).setStartDelay(index * 40L).setDuration(260).setInterpolator(EASE_OUT).start()
        }
    }
    /**
     * Movie details sit at the foot of the screen so the backdrop stays open above them. Re-applied on
     * layout, because the title logo arriving changes the content height.
     */
    private fun alignToBottom(id: Int, reveal: () -> Unit = {}) {
        // The details stay hidden until they sit at the foot of the screen, so they never drop into place.
        var placed = false
        fun reveal() {
            if (placed || id != generation) return
            placed = true; body.alpha = 1f; reveal()
        }
        body.animate().cancel(); body.alpha = 0f; body.translationY = 0f
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (id != generation || scroller.height == 0) return@OnLayoutChangeListener
            var content = 0
            for (index in 0 until body.childCount) {
                val child = body.getChildAt(index); val params = child.layoutParams as ViewGroup.MarginLayoutParams
                if (child.visibility != View.GONE) content += child.height + params.topMargin + params.bottomMargin
            }
            val top = (scroller.height - content - body.paddingBottom - dp(10)).coerceAtLeast(dp(20))
            if (kotlin.math.abs(top - body.paddingTop) > 2) body.post {
                if (id != generation) return@post
                body.setPadding(body.paddingLeft, top, body.paddingRight, body.paddingBottom)
                if (!placed) body.post(::reveal)
            } else body.post(::reveal)
        }
        bottomAligner?.let(body::removeOnLayoutChangeListener)
        bottomAligner = listener; body.addOnLayoutChangeListener(listener); body.requestLayout()
        // Never leave the page hidden if layout settles without another pass.
        body.postDelayed(::reveal, 1_200)
    }

    private fun streamingHero(item: MediaItemData, showAction: Boolean, rotation: List<MediaItemData> = emptyList(), compact: Boolean = false, synopsisLines: Int = 0, at: Int = -1,
                              extra: Pair<String, () -> Unit>? = null) {
        val layout = theme.layout
        val height = if (!showAction) 250 else if (compact) COMPACT_HERO_HEIGHT else layout.heroHeightDp
        val frame = (if (showAction && DeviceLayout.tv) LayoutBoundaryFrame(this) else if (showAction && DeviceLayout.phone) HeroSwipeFrame(this) else FrameLayout(this)).apply { clipChildren = false; tag = "featured-hero"; setTag(R.id.pov_feature_item, item) }
        placeBackdrop(home = showAction)
        heroBackdrop.visibility = View.VISIBLE
        image(backdropArt, backdropFor(item), feature = true)
        // Shadowed display text is rasterized into one layer, redrawn only when the feature changes.
        val copy = column().apply { tag = "feature-copy"; setLayerType(View.LAYER_TYPE_HARDWARE, null) }
        // The phone sizes the logo to its own shape, so a wide logo leaves no empty band beneath it.
        if (DeviceLayout.phone) copy.addView(ImageView(this).apply {
            adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_START; visibility = View.GONE; maxWidth = dp(240); maxHeight = dp(64)
        }, margin(-2, -2))
        else copy.addView(FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.FIT_START; visibility = View.GONE }, margin(350, if (compact) 72 else 88))
        copy.addView(text("", layout.titleSizeSp, ink, true).apply {
            tag = "feature-title"; typeface = Typeface.create(layout.titleTypeface, Typeface.BOLD); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(dp(8).toFloat(), 0f, dp(1).toFloat(), 0xB0000000.toInt())
        }, margin(-1, -2))
        // Rating badges (IMDb, and with an MDBList key TMDB, Trakt, Letterboxd, Rotten Tomatoes, Metacritic), then year · genres · runtime.
        // Badges on their own line (seven of them fill it); a badge that would not fit whole is left out, never squeezed.
        val metaRow = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; tag = "feature-meta-row" }
        val ratingsLine = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; tag = "feature-ratings" }
        ratingsLine.addOnLayoutChangeListener { line, _, _, _, _, _, _, _, _ ->
            val group = line as ViewGroup
            // Before the page is laid out the line has no width yet: judging then hid every badge for good (the
            // Movies and Shows pages and details showed none). A badge hidden for room comes back once it fits.
            if (group.width <= 0) return@addOnLayoutChangeListener
            (0 until group.childCount).map(group::getChildAt).forEach { badge ->
                val fits = badge.right <= group.width && badge.width >= badge.measuredWidth
                val wanted = if (fits) View.VISIBLE else View.INVISIBLE
                if (badge.visibility != wanted) group.post { badge.visibility = wanted }
            }
        }
        // A fixed height, kept while empty, so badges arriving never push the synopsis down.
        metaRow.addView(ratingsLine, LinearLayout.LayoutParams(-1, dp(20)).apply { bottomMargin = dp(6) })
        val metaText = text("", 12, Color.WHITE, true).apply { tag = "feature-meta"; maxLines = 1 }
        // The shorter feature (Movies, Shows, Anime) has no room for a second line: year · genres · runtime follow
        // the badges on theirs, and are left out whole when the badges fill it.
        if (compact && showAction && DeviceLayout.tv) ratingsLine.addView(metaText, LinearLayout.LayoutParams(-2, -2))
        else metaRow.addView(metaText, LinearLayout.LayoutParams(-2, -2))
        copy.addView(metaRow, margin(-1, -2, top = 10))
        copy.addView(text("", 13, 0xFFE6E6E6.toInt()).apply {
            tag = "feature-description"; setLineSpacing(dp(2).toFloat(), 1f)
            if (showAction) { maxLines = if (compact && DeviceLayout.tv) 2 else 3; ellipsize = TextUtils.TruncateAt.END }
            else if (synopsisLines > 0) { maxLines = synopsisLines; ellipsize = TextUtils.TruncateAt.END }
            setShadowLayer(dp(4).toFloat(), 0f, 0f, 0xB0000000.toInt())
        }, margin(-1, -2, top = 8))
        // A shortened synopsis keeps the rest one press away.
        if (!showAction && synopsisLines > 0 && item.description.length > SYNOPSIS_MORE_CHARS) copy.addView(button(getString(R.string.t_more)) {
            // Whatever the header shows now: the show's synopsis, or the focused episode's.
            synopsisDialog(item.title, copy.findViewWithTag<TextView>("feature-description")?.text?.toString()?.ifBlank { null } ?: item.description)
        }.apply { gravity = Gravity.CENTER; tag = TvFocusController.SKIP_FIRST }, margin(90, 34, top = 10))
        if (DeviceLayout.phone) frame.addView(copy, FrameLayout.LayoutParams(if (DeviceLayout.wide) dp(DeviceLayout.PHONE_SHORT_SIDE) else -1, -2).apply { topMargin = dp(if (DeviceLayout.wide) PHONE_WIDE_COPY_TOP else PHONE_COPY_TOP) })
        else frame.addView(copy, FrameLayout.LayoutParams(dp(if (showAction) 420 else 560), -2).apply { topMargin = dp(if (!showAction) 12 else if (compact) 24 else 30) })
        if (showAction) {
            val actions = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; tag = "feature-actions"; clipChildren = false }
            // Actions follow whichever title the rotating feature currently shows.
            fun shown() = frame.getTag(R.id.pov_feature_item) as? MediaItemData ?: item
            actions.addView(primaryButton(playLabel(item)) {
                val current = shown()
                animeFeatures[current.imdbId]?.let { title -> navigate { animeDetails(title) }; return@primaryButton }
                val saved = savedFor(current)
                when {
                    // Only Continue Watching reuses the saved link; Play always finds fresh links (and still resumes).
                    saved?.identity != null -> navigate { showSources(saved.identity) }
                    current.type == "movie" -> navigate { showSources(PlaybackIdentity(current.imdbId, current.type, current.title)) }
                    else -> navigate { details(current) }
                }
            }, margin(if (DeviceLayout.phone) 108 else 122, 38, right = if (DeviceLayout.phone) 8 else 12))
            actions.addView(button(getString(R.string.t_more_info)) { val current = shown(); animeFeatures[current.imdbId]?.let { title -> navigate { animeDetails(title) } } ?: navigate { details(current) } }.apply { gravity = Gravity.CENTER; maxLines = 1; minWidth = dp(if (DeviceLayout.phone) 124 else 136) },
                margin(-2, 38, right = if (DeviceLayout.phone) 8 else 12))
            // The phone has room for three buttons: there the tabs' filter takes My list's place.
            if ((extra == null || DeviceLayout.tv) && !item.imdbId.startsWith(KITSU_ITEM)) actions.addView(button(getString(R.string.t_my_list)) {
                val item = shown()
                if (AddonContent.isItem(item.imdbId)) { toast(getString(R.string.addon_title_no_tracker)); return@button }
                val tracker = weTrakrClient()
                if (tracker.connected()) load(generation, { tracker.setWatchlist(PlaybackIdentity(item.imdbId, item.type, item.title), true) }) { toast(getString(R.string.t_added_to_your_x_watchlist, tracker.name)) }
                else { toast(getString(R.string.t_connect_a_tracker_to_save_titles)); navigate { weTrakrPage() } }
            }.apply { gravity = Gravity.CENTER }, margin(if (DeviceLayout.phone) 108 else 122, 38))
            extra?.let { (label, action) ->
                actions.addView(button(label, action).apply { gravity = Gravity.CENTER; maxLines = 1; tag = "feature-filter" },
                    margin(-2, 38).apply { leftMargin = dp(if (DeviceLayout.phone) 8 else 12) })
            }
            if (DeviceLayout.phone) copy.addView(actions, margin(-1, 38, top = 14))
            // The shorter feature (Movies, Shows, Anime) sets its buttons lower, so a two-line synopsis keeps clear of them.
            else frame.addView(actions, FrameLayout.LayoutParams(-2, dp(38), Gravity.BOTTOM or Gravity.START).apply { bottomMargin = dp(if (compact) 10 else 26) })
        }
        // Details pages grow to fit the complete synopsis, as does the phone's Home feature.
        body.addView(frame, at, margin(-1, if (showAction && DeviceLayout.tv) height else -2).apply { if (!showAction || DeviceLayout.phone) bottomMargin = dp(14) })
        renderFeature(frame, item)
        if (!showAction) {
            // Details: the chips (with their own live IMDb score and votes), then the MDBList badges beneath them.
            val meta = frame.findViewWithTag<View>("feature-meta-row")
            frame.findViewWithTag<View>("feature-meta").visibility = View.GONE
            copy.addView(metaChips(item), copy.indexOfChild(meta), margin(-1, -2, top = 12))
            frame.findViewWithTag<LinearLayout>("feature-ratings")?.let { line -> line.setTag(R.id.pov_details_ratings, true); heroRatings(line, item) }
        }
        if (showAction && rotation.size > 1) rotateFeature(frame, rotation)
        frame.post { if (body.findViewWithTag<View>("featured-hero") === frame) refreshHeroTrailer() }

    }

    private fun savedFor(item: MediaItemData) = if (publicPreview) null else history.continueWatching().firstOrNull { it.identity?.imdbId == item.imdbId }
    /** Outside Continue Watching the action is always Play: a fresh link search that still resumes the saved position. */
    private fun playLabel(@Suppress("UNUSED_PARAMETER") item: MediaItemData) = getString(R.string.t_play)

    /** Cycles the billboard through the Top 10 titles every five seconds while no shelf is in use. */
    private fun rotateFeature(frame: FrameLayout, rotation: List<MediaItemData>) {
        heroRotation?.let(rotationHandler::removeCallbacks)
        var index = rotation.indexOfFirst { it.imdbId == (frame.getTag(R.id.pov_feature_item) as? MediaItemData)?.imdbId }.coerceAtLeast(0)
        lateinit var step: Runnable
        /** Shows the title [by] places along (swipe, the end of its trailer, or the timer). */
        fun move(by: Int) {
                if (heroRotation !== step || isDestroyed || !resumed || !flix || featureHero() !== frame) return
                rotationHandler.removeCallbacks(step); rotationHandler.postDelayed(step, FEATURE_INTERVAL_MS)
                index = ((index + by) % rotation.size + rotation.size) % rotation.size
                clearPickedTile()
                val next = rotation[index]
                homeTrailerFocus = null
                rotation[(index + 1) % rotation.size].let { prefetch(backdropFor(it), backdrop = true); prefetch(logoFor(it)) }
                frame.setTag(R.id.pov_feature_item, next)
                (frame.findViewWithTag<LinearLayout>("feature-actions")?.getChildAt(0) as? TextView)?.text = playLabel(next)
                val copy = frame.findViewWithTag<View>("feature-copy")
                heroTrailer?.stop()
                copy.animate().alpha(0f).setDuration(180).withEndAction {
                    showFeature(next); copy.animate().alpha(1f).setDuration(260).start()
                }.start()
        }
        step = object : Runnable {
            override fun run() {
                if (heroRotation !== this || isDestroyed) return
                rotationHandler.postDelayed(this, FEATURE_INTERVAL_MS)
                val focus = currentFocus
                val inShelves = focus != null && within(focus, body) && !within(focus, frame)
                if (!resumed || !flix || featureHero() !== frame || inShelves) return
                // Phone: the title waits while its trailer loads or plays; the trailer's end moves it on.
                if (DeviceLayout.phone && heroTrailer?.status in PHONE_TRAILER_BUSY) return
                move(1)
            }
        }
        featureMove = ::move
        (frame as? HeroSwipeFrame)?.onSwipe = { by -> move(by) }
        heroRotation = step
        rotation.getOrNull(1)?.let { prefetch(backdropFor(it), backdrop = true); prefetch(logoFor(it)) }
        rotationHandler.postDelayed(step, FEATURE_INTERVAL_MS)
    }

    /** Details badges: the IMDb score (live from IMDb when it answers), year, runtime and type chips, then genre pills. */
    private fun metaChips(item: MediaItemData): View {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        fun chip(label: String, fill: Int, ink: Int, outline: Int = Color.TRANSPARENT) = text(label, 11, ink, true).apply {
            gravity = Gravity.CENTER; setPadding(dp(10), dp(4), dp(10), dp(4)); background = rounded(fill, CHIP_RADIUS, outline)
        }
        val imdb = imdbChip()
        row.addView(imdb, margin(-2, -2, right = 8))
        item.rating.takeIf { it.isNotBlank() && it != "0" }?.let { setImdbBase(imdb, it, "") }
        // A show's live score arrives with its season's episode scores (seasonPicker).
        if (item.type == "movie") loadTitleImdb(item)
        listOf(item.year, item.runtime, if (item.type == "series") getString(R.string.t_series) else getString(R.string.t_movie)).filter(String::isNotBlank).forEach {
            row.addView(chip(it, Color.TRANSPARENT, ink, withAlpha(Color.WHITE, 90)), margin(-2, -2, right = 8))
        }
        item.genres.take(if (DeviceLayout.phone) 1 else 3).forEach { row.addView(chip(UiText.of(it), withAlpha(Color.WHITE, 30), ink), margin(-2, -2, right = 8)) }
        return row
    }

    /**
     * With nothing half-watched: the episode after the furthest one finished here (95% or more played) or marked
     * watched on the tracker, so a show 69 episodes in opens on episode 70 instead of episode 1. Null before the first
     * episode is watched.
     */
    private fun nextAfterWatched(result: MediaItemData): PlaybackIdentity? {
        if (publicPreview || result.type != "series") return null
        val finished = history.recent().filter { it.duration > 0 && it.position >= it.duration * 0.95 }.mapNotNull { it.identity }
            .filter { it.imdbId == result.imdbId && it.type == "series" }.map { it.season to it.episode }
        val prefix = "${result.imdbId}:"
        val marked = watched.episodes.filter { it.startsWith(prefix) }.mapNotNull { key ->
            val parts = key.split(':')
            if (parts.size != 3) null else parts[1].toIntOrNull()?.let { season -> parts[2].toIntOrNull()?.let { season to it } }
        }
        return EpisodePresentation.nextAfterWatched(result.episodes, finished + marked)
            ?.let { PlaybackIdentity(result.imdbId, "series", result.title, it.season, it.episode) }
    }

    /** Where Play should start on a show: the episode in progress, the one after the last watched, else the first released one of the chosen season. */
    private fun playTarget(result: MediaItemData): Pair<PlaybackIdentity, Boolean>? {
        if (result.type != "series") return null
        savedFor(result)?.identity?.takeIf { it.season > 0 || it.episode > 0 }?.let { return it to true }
        nextAfterWatched(result)?.let { return it to false }
        val season = EpisodePresentation.selectedSeason(result.episodes, selectedSeasons[result.imdbId]) ?: return null
        val first = result.episodes.filter { it.season == season }.sortedBy { it.episode }.firstOrNull { !EpisodePresentation.future(it.released) } ?: return null
        return PlaybackIdentity(result.imdbId, "series", result.title, first.season, first.episode) to false
    }

    /**
     * Home's backdrop sits in the top-right 70% of the screen, its baked-in shading fading into the page,
     * leaving the left and lower area darker for the copy and rows; details pages keep it full-screen.
     */
    /** The phone's Home banner is pinned as a slim strip at the top (see [placePhoneBanner]). */
    private var phoneBannerPinned = false

    /**
     * Phone, scrolled to [y]. Home with trailers on: the banner shrinks to a slim strip of its middle, pinned at the
     * top, so the trailer keeps playing while the rows slide beneath it; a tap on the strip goes back to the top.
     * Elsewhere the banner scrolls away with the page.
     */
    private fun placePhoneBanner(y: Int) {
        val full = heroBackdrop.height
        if (!PHONE_HOME_TRAILERS || !DeviceLayout.phone || !flix || !featurePage || !heroTrailersEnabled() || full == 0) { resetPhoneBanner(); heroBackdrop.translationY = -y.toFloat(); return }
        val slim = (full * PHONE_SLIM_BANNER).toInt()
        val shown = (full - y).coerceIn(slim, full)
        val top = (full - shown) / 2
        heroBackdrop.clipBounds = if (shown < full) android.graphics.Rect(0, top, heroBackdrop.width, top + shown) else null
        // While it shrinks, the strip slides down below the status bar (whose scrim fades in as the page scrolls).
        val progress = if (full > slim) (full - shown).toFloat() / (full - slim) else 1f
        heroBackdrop.translationY = -top + systemTop * progress
        val pinned = shown == slim
        if (pinned == phoneBannerPinned) return
        phoneBannerPinned = pinned
        // Pinned, the strip sits above the rows (which then pass beneath it) and a tap on it scrolls back up.
        heroBackdrop.translationZ = if (pinned) dp(4).toFloat() else 0f
        if (pinned) heroBackdrop.setOnClickListener { scroller.smoothScrollTo(0, 0) }
        else { heroBackdrop.setOnClickListener(null); heroBackdrop.isClickable = false }
    }

    private fun resetPhoneBanner() {
        if (!::heroBackdrop.isInitialized) return
        heroBackdrop.clipBounds = null; heroBackdrop.translationZ = 0f
        if (phoneBannerPinned) { phoneBannerPinned = false; heroBackdrop.setOnClickListener(null); heroBackdrop.isClickable = false }
    }

    private fun placeBackdrop(home: Boolean) {
        if (!flix) return
        val params = heroBackdrop.layoutParams as FrameLayout.LayoutParams
        if (DeviceLayout.phone) {
            resetPhoneBanner()
            // The link list's art fills the phone; other pages use the banner.
            val height = if (sourcesPage) -1 else dp(DeviceLayout.PHONE_SHORT_SIDE) * 9 / 16
            if (params.width != -1 || params.height != height) {
                params.width = -1; params.height = height; params.gravity = Gravity.TOP; heroBackdrop.layoutParams = params
            }
            return
        }
        val width = if (home) (resources.displayMetrics.widthPixels * HOME_BACKDROP_SCALE).toInt() else -1
        val height = if (home) width * 9 / 16 else -1
        val growsFromCorner = !home && params.width > 0
        // Opened from a page without a backdrop (Movies, Shows, search, lists): fade in while settling from a
        // slight zoom, so every details page arrives the way it does from Home.
        if (!home && !growsFromCorner && heroBackdrop.visibility != View.VISIBLE) {
            heroBackdrop.animate().cancel()
            heroBackdrop.pivotX = resources.displayMetrics.widthPixels / 2f; heroBackdrop.pivotY = 0f
            heroBackdrop.alpha = 0f; heroBackdrop.scaleX = 1.06f; heroBackdrop.scaleY = 1.06f
            heroBackdrop.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(420).setInterpolator(EASE_OUT).start()
        }
        if (params.width != width || params.height != height) {
            val wasCorner = params.width > 0
            params.width = width; params.height = height; params.gravity = Gravity.TOP or Gravity.END
            heroBackdrop.layoutParams = params
            // Grow from Home's corner to full screen (or settle back), scaling about the top-right corner
            // where the two layouts meet, instead of snapping between sizes.
            if (wasCorner != home) {
                val screen = resources.displayMetrics.widthPixels.toFloat()
                heroBackdrop.animate().cancel()
                heroBackdrop.pivotX = if (home) width.toFloat() else screen; heroBackdrop.pivotY = 0f
                val from = if (home) 1f / HOME_BACKDROP_SCALE else HOME_BACKDROP_SCALE
                heroBackdrop.scaleX = from; heroBackdrop.scaleY = from
                heroBackdrop.animate().scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(EASE_OUT).start()
            }
        }
    }

    private fun featureHero(): FrameLayout? = if (featurePage) body.findViewWithTag("featured-hero") else null
    // TMDB backdrops use the 780 px file the cards already load, so opening a title reuses the card's image.
    private fun backdropFor(item: MediaItemData) = item.background.replace("/t/p/w1280/", "/t/p/w780/").ifBlank {
        if (item.imdbId.matches(Regex("tt\\d+"))) "https://images.metahub.space/background/medium/${item.imdbId}/img" else item.poster
    }
    private fun logoFor(item: MediaItemData) =
        if (item.imdbId.matches(Regex("tt\\d+"))) "https://images.metahub.space/logo/medium/${item.imdbId}/img" else ""

    /** Writes a title into the pinned feature copy, preferring its artwork logo once it arrives. */
    private fun renderFeature(frame: View, item: MediaItemData) {
        frame.setTag(R.id.pov_feature_item, item)
        val copy = frame.findViewWithTag<LinearLayout>("feature-copy")
        // The image loader owns the logo's view tag, so the logo is found by position.
        val logo = copy.getChildAt(0) as ImageView
        val title = frame.findViewWithTag<TextView>("feature-title")
        title.text = item.title
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(when {
            item.title.length > 30 -> if (DeviceLayout.phone) 21 else 28
            item.title.length > 16 -> if (DeviceLayout.phone) 25 else 36
            else -> theme.layout.titleSizeSp }).toFloat())
        logo.setTag(R.id.pov_feature_item, item)
        // The logo's space is held empty while it loads; plain text appears only if there is no logo,
        // so the title never flashes as text and then swaps to artwork.
        fun useText() { if (logo.getTag(R.id.pov_feature_item) == item && logo.visibility != View.VISIBLE) { logo.visibility = View.GONE; title.visibility = View.VISIBLE } }
        logo.visibility = View.INVISIBLE; title.visibility = View.GONE
        logo.removeCallbacks(logo.getTag(R.id.pov_logo_fallback) as? Runnable)
        val fallback = Runnable(::useText).also { logo.setTag(R.id.pov_logo_fallback, it) }
        image(logo, logoFor(item), feature = true) { loaded ->
            if (logo.getTag(R.id.pov_feature_item) != item) return@image
            logo.removeCallbacks(fallback)
            if (loaded) { logo.visibility = View.VISIBLE; title.visibility = View.GONE } else useText()
        }
        if (logo.visibility != View.VISIBLE && title.visibility != View.VISIBLE) logo.postDelayed(fallback, 1_500)
        frame.findViewWithTag<LinearLayout>("feature-ratings")?.let { heroRatings(it, item) }
        frame.findViewWithTag<TextView>("feature-meta").text = listOf(item.year, item.genres.take(2).joinToString(" · "), item.runtime)
            .filter(String::isNotBlank).joinToString("   ")
        frame.findViewWithTag<TextView>("feature-description").apply { text = item.description; visibility = if (item.description.isBlank()) View.GONE else View.VISIBLE }
        // A longer description may now reach the shelf above the focused one.
        if (featurePage && flixScrollTarget > 0) frame.post { if (featurePage && flixScrollTarget > 0) fadeShelvesAbove(maxOf(flixScrollTarget + featureCopyBottom(), flixShelfTop), flixShelfBottom) }
    }

    private var warmedUp = false
    /**
     * After Home appears, while the viewer looks: prepare the hero backdrops of the first posters (download and shade),
     * and run the focus animation code once off-screen, so the first move isn't the one that pays for all of it.
     */
    private fun warmUpHome(items: List<MediaItemData>) {
        window.decorView.postDelayed({
            if (isDestroyed || !isHome) return@postDelayed
            if (!warmedUp) {
                warmedUp = true
                runCatching {
                    val probe = FrameLayout(this)
                    FadeDrawable.foreground(probe, FocusRingDrawable(Color.WHITE, dp(4).toFloat(), true, dp(1).toFloat()))
                    SlidingFocusPill(LinearLayout(this), fadeText = false, ring = 2f).focusChanged(probe, false)
                    android.graphics.drawable.TransitionDrawable(arrayOf(android.graphics.drawable.ColorDrawable(0), android.graphics.drawable.ColorDrawable(0))).startTransition(1)
                    android.animation.ValueAnimator.ofFloat(0f, 1f).setDuration(16).start()
                }
            }
            items.take(WARM_BACKDROPS).forEach { item ->
                val address = backdropFor(item)
                val key = "backdrop-corner:$address"
                if (address.startsWith("https://") && bitmapCache.get(key) == null) featureImages.execute {
                    runCatching { fetchBitmap(address, BACKDROP_WIDTH)?.let { shadedBackdrop(it, true) }?.let { bitmapCache.put(key, it) } }
                }
            }
        }, 1_500)
    }

    private fun scheduleFeature(item: MediaItemData) {
        prefetchDetails(item)
        if (!flix || !featurePage) return
        heroTrailer?.stop()
        homeTrailerFocus = currentFocus
        featureHandler.removeCallbacksAndMessages(null)
        featureHandler.postDelayed({ showFeature(item) }, 280)
    }

    private fun hideDetailsTrailerChrome() {
        if (isHome || !::shellRoot.isInitialized) return
        trailerFadeGeneration = generation
        trailerBackdropY = heroBackdrop.translationY
        for (i in 0 until shellRoot.childCount) {
            val view = shellRoot.getChildAt(i)
            if (view === heroBackdrop) continue
            fadedTrailerViews[view] = view.alpha
            view.animate().cancel(); view.animate().alpha(0f).setDuration(350).start()
        }
        heroBackdrop.animate().cancel(); heroBackdrop.animate().translationY(0f).setDuration(350).start()
        heroTrailer?.setUnobstructed(true)
    }
    private fun showDetailsTrailerChrome() {
        fadedTrailerViews.forEach { (view, alpha) ->
            view.animate().cancel(); view.animate().alpha(alpha).setDuration(180).start()
        }
        fadedTrailerViews.clear()
        if (::heroBackdrop.isInitialized && trailerFadeGeneration == generation) {
            heroBackdrop.animate().cancel(); heroBackdrop.animate().translationY(trailerBackdropY).setDuration(180).start()
        }
        heroTrailer?.setUnobstructed(false)
        trailerFadeGeneration = -1
    }

    private fun trailerHero(): FrameLayout? = if (flix && !sourcesPage && ::body.isInitialized) body.findViewWithTag("featured-hero") else null

    /** Native video shares the backdrop layer beneath Home or details copy and controls. */
    private fun trailerArea(): android.graphics.Rect? {
        if (!flix || !::heroBackdrop.isInitialized) return null
        if (trailerHero() == null || !heroBackdrop.isShown || heroBackdrop.width == 0 || heroBackdrop.height == 0) return null
        if (!heroBackdrop.getGlobalVisibleRect(android.graphics.Rect())) return null
        if (featurePage && DeviceLayout.tv) {
            // One wide moving hero, weighted to the right and kept near the visible shelf line.
            val height = minOf(dp(FLIX_ROW_LINE + 32), heroBackdrop.height)
            return android.graphics.Rect(0, 0, heroBackdrop.width, height)
        }
        return android.graphics.Rect(0, 0, heroBackdrop.width, heroBackdrop.height)
    }
    private fun trailerPermitted() = trailerFullscreen != null || heroTrailersEnabled() && (if (DeviceLayout.phone) !featurePage else (!featurePage || (homeTrailerFocus != null && currentFocus === homeTrailerFocus))) && resumed && hasWindowFocus() && trailerHero() != null && flix &&
        !InAppPlaybackSession.hasActive() && !isDestroyed && splash == null && navigationViews.values.none { it.hasFocus() }

    private val trailerAfterScroll = Runnable { refreshHeroTrailer() }

    private fun refreshHeroTrailer() {
        if (!trailerPermitted()) { heroTrailer?.stop(); return }
        val item = (if (featurePage) featureShown else null) ?: trailerHero()?.getTag(R.id.pov_feature_item) as? MediaItemData ?: return
        scheduleHeroTrailer(item)
    }
    private fun onHeroTrailerPlaying(playing: Boolean) {
        detailsTrailerChrome.playbackChanged(playing)
        if (DeviceLayout.phone) {
            if (!playing) exitTrailerFullscreen()
            showTrailerFullscreenButton(playing && !featurePage)
        }
        if (!::backdropArt.isInitialized) return
        backdropArt.animate().cancel()
        if (featurePage && playing) backdropArt.animate().alpha(0f).setDuration(450).start()
        else backdropArt.alpha = 1f
    }
    private fun scheduleHeroTrailer(item: MediaItemData) {
        if (!trailerPermitted()) { heroTrailer?.stop(); return }
        if (heroTrailer == null) heroTrailer = HeroTrailerPreview(this, heroBackdrop, worker, ::heroTrailerVideos, ::trailerArea, ::trailerPermitted, bg, ::heroTrailerSoundEnabled, ::onHeroTrailerPlaying, ::heroTrailerFillEnabled, ::heroTrailerHighQuality,
            { item -> TrailerLanguage.get(this).takeIf { it.isNotEmpty() }?.let { TrailerLanguage.searched(item, it) }.orEmpty() },
            { TrailerLanguage.get(this) },
            { if (DeviceLayout.phone && featurePage) featureMove?.invoke(1) })
        heroTrailer?.select(item)
    }

    /** Hero trailers: Cinemeta's for films and shows, Kitsu's own for anime (which has no IMDb id there). */
    private fun heroTrailerVideos(item: MediaItemData): List<String> =
        if (item.imdbId.startsWith(KITSU_ITEM)) listOfNotNull(animeFeatures[item.imdbId]?.youtubeId?.takeIf { it.isNotBlank() })
        else {
            // Settings → Trailers → Trailer language: that language's trailers first, the English one after them.
            val english = trailerCatalog.videos(item)
            val code = TrailerLanguage.get(this)
            if (code.isEmpty()) english
            else (TrailerLanguage.videos(item, code, store.get(TMDB_KEY).takeIf { it.isNotBlank() }?.let { TmdbCatalog(this, it, tmdbRegion()) }) + english).distinct()
        }

    private fun showFeature(item: MediaItemData) {
        scheduleHeroTrailer(item)
        if (item == featureShown || isDestroyed) return
        featureShown = item
        featureHero()?.let { renderFeature(it, item) }
        val address = backdropFor(item)
        if (address.isBlank() || backdropArt.tag == address) return
        // The previous artwork stays until the next arrives; image() then cross-fades old into new.
        fun reveal(loaded: Boolean) {
            if (!loaded || featureShown != item) return
            backdropArt.animate().cancel()
            backdropArt.alpha = if (featurePage && heroTrailer?.status == "playing") 0f else 1f
        }
        image(backdropArt, address, keep = true, feature = true) { loaded ->
            if (loaded) reveal(true)
            else if (featureShown == item && item.poster.startsWith("https://")) image(backdropArt, item.poster, keep = true, feature = true, loaded = ::reveal)
        }
    }

    /** Flix home: focused shelves rise to a fixed line beneath the pinned feature copy. */
    private fun placeFlixRow(view: View): Boolean {
        if (!flix || !featurePage) return false
        val hero = featureHero() ?: return false
        val actions = hero.findViewWithTag<View>("feature-actions")
        if (within(view, hero)) {
            actions?.animate()?.alpha(1f)?.setDuration(160)?.start()
            flixScrollTarget = -1
            flixShelfBottom = Int.MAX_VALUE; flixShelfTop = Int.MIN_VALUE
            fadeShelvesAbove(Int.MIN_VALUE)
            scrollHomeTo(0)
            featureHandler.removeCallbacksAndMessages(null)
            (hero.getTag(R.id.pov_feature_item) as? MediaItemData)?.let(::showFeature)
            return true
        }
        var strip: View? = view
        while (strip != null && strip !is HorizontalScrollView) strip = strip.parent as? View
        if (strip !is HorizontalScrollView) {
            val gridRow = (view.parent as? View)?.takeIf { it.tag == "media-grid-row" } ?: return false
            actions?.animate()?.alpha(0f)?.setDuration(160)?.start()
            val target = (topInBody(gridRow) - dp(FLIX_ROW_LINE)).coerceIn(0, (body.height - scroller.height).coerceAtLeast(0))
            flixScrollTarget = target; flixShelfBottom = Int.MAX_VALUE; flixShelfTop = Int.MIN_VALUE
            fadeShelvesAbove(target + featureCopyBottom())
            scrollHomeTo(target)
            return true
        }
        val row = strip.getChildAt(0) as? ViewGroup ?: return false
        warmShelf(row)
        var card = view
        while (card.parent !== row) card = card.parent as? View ?: return false
        // Rows read left to right from the focused title.
        // Expanded focus: cards before the focused one end up as posters, so its final place is known from its index
        // even while the previous card is still narrowing.
        // In a shelf of expanding cards every place is known from its index (cards before it end up as posters), even
        // for See all, whose own left edge is still stale while the card before it narrows.
        val stepCard = if (card.getTag(R.id.pov_expands) == true) card
            else (0 until row.childCount).map(row::getChildAt).firstOrNull { it.getTag(R.id.pov_expands) == true }
        val step = stepCard?.let { source -> (source.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
            ((source.getTag(R.id.pov_expand_base) as? Int) ?: dp(theme.layout.cardWidthDp)) + it.leftMargin + it.rightMargin } }
        if (step != null) {
            var index = row.indexOfChild(card)
            var previous = row.getTag(R.id.pov_row_index) as? Int
            // Endless shelf: near the end, the titles long scrolled off the left move (unseen) to after See all, so
            // the row carries on 1, 2, 3… instead of ending or jumping back to its start.
            val ahead = row.childCount - 1 - index
            val moved = if (ahead < SHELF_LOOP_AHEAD) minOf(SHELF_LOOP_AHEAD - ahead, index - 1).coerceAtLeast(0) else 0
            if (moved > 0) {
                val shift = (0 until moved).sumOf { shelfSlot(row.getChildAt(it)) }
                repeat(moved) { val first = row.getChildAt(0); row.removeViewAt(0); row.addView(first) }
                index -= moved; previous = previous?.minus(moved)
                rowGlides.remove(strip)?.cancel()
                strip.scrollTo((strip.scrollX - shift).coerceAtLeast(0), 0)
            }
            row.setTag(R.id.pov_row_index, index); row.setTag(R.id.pov_row_wrap, null)
            // Each card's place comes from the resting widths before it (Top 10's last card is wider), so it is right
            // even while the card before it still narrows.
            val place = (0 until index).sumOf { shelfSlot(row.getChildAt(it)) }
            // A single press widens the card gradually; a held ◀/▶ switches it at once and slides the posters, which
            // keeps flowing (widening on every repeat looked jerky).
            if (EXPAND_ANIMATED && !sideHeld) {
                // Widening animation: the cards change width gradually, so the shelf glides to the new place instead.
                slideShelf(row, index, 0); glideRow(strip, place)
            } else {
                rowGlides.remove(strip)?.cancel()
                strip.scrollTo(place, 0)
                // Neighbours ignore removed (GONE) cards between them, so stepping over one still slides.
                fun hiddenBetween(from: Int, to: Int) = (from + 1 until to).all { row.getChildAt(it)?.visibility == View.GONE }
                val offset = when {
                    previous != null && previous < index && hiddenBetween(previous, index) -> shelfSlot(row.getChildAt(previous))
                    previous != null && previous > index && hiddenBetween(index, previous) -> -shelfSlot(card)
                    else -> 0
                }
                slideShelf(row, index, offset)
            }
            // The next titles' backdrops are fetched ahead, so the wide card has its picture as it arrives.
            for (next in listOf(index + 1, index + 2, index - 1)) (row.getChildAt(next)?.getTag(R.id.pov_tile_item) as? MediaItemData)?.let { neighbour ->
                prefetch(thumbnail(backdropFor(neighbour), wide = true)); logoFor(neighbour).takeIf { it.isNotBlank() }?.let { prefetch(it) }
            }
        } else if (flix && isHome && DeviceLayout.tv && ThemeSpec.posterSize.isNotEmpty()) {
            // Small, Medium and Large posters loop endlessly too: the same unseen move of the titles long scrolled
            // off the left to after See all, then the usual glide to the focused poster.
            var index = row.indexOfChild(card)
            val ahead = row.childCount - 1 - index
            val moved = if (ahead < SHELF_LOOP_AHEAD) minOf(SHELF_LOOP_AHEAD - ahead, index - 1).coerceAtLeast(0) else 0
            if (moved > 0) {
                val shift = (0 until moved).sumOf { shelfSlot(row.getChildAt(it)) }
                repeat(moved) { val first = row.getChildAt(0); row.removeViewAt(0); row.addView(first) }
                index -= moved
                rowGlides.remove(strip)?.cancel()
                strip.scrollTo((strip.scrollX - shift).coerceAtLeast(0), 0)
            }
            glideRow(strip, (0 until index).sumOf { shelfSlot(row.getChildAt(it)) })
        } else glideRow(strip, (card.left - row.paddingLeft).coerceAtLeast(0))
        val parent = strip.parent as ViewGroup
        val header = parent.getChildAt(parent.indexOfChild(strip) - 1)?.takeIf { it !is HorizontalScrollView }
        val top = topInBody(header ?: strip)
        actions?.animate()?.alpha(0f)?.setDuration(160)?.start()
        // The last shelves cannot rise all the way to the line, so hide only what would really sit under the feature copy.
        // The shelf's cards end the same distance above the screen's foot whatever their size: smaller cards sit lower
        // instead of leaving a tall empty band beneath them (big posters keep the line under the feature text).
        val cardsBottom = topInBody(strip) + strip.height - row.paddingBottom
        // Poster card shapes only: wide backdrop cards keep 0.4.13's Home (the usual line, the next shelves in view).
        val posterHome = ThemeSpec.posterSize.isNotEmpty()
        val line = if (posterHome) maxOf(dp(FLIX_ROW_LINE), scroller.height - dp(FLIX_SHELF_FOOT) - (cardsBottom - top)) else dp(FLIX_ROW_LINE)
        val target = (top - line).coerceIn(0, (body.height - scroller.height).coerceAtLeast(0))
        flixScrollTarget = target
        // Only the focused shelf shows: the top of the next one peeking in at the screen's foot looked unfinished.
        // A short shelf that can't come down that far (Continue Watching at the top of Home) would leave an empty band
        // below it: there the next shelf shows again, running off the screen's foot.
        val shortShelf = cardsBottom - target < scroller.height - dp(FLIX_SHELF_FOOT + 60)
        flixShelfBottom = if (shortShelf || !posterHome) Int.MAX_VALUE else topInBody(strip) + strip.height
        // Every shelf above the focused one hides at once. Measuring the feature text alone missed a shelf on the way
        // down (the next title's longer text isn't laid out yet), so it slid up over the artwork and vanished late.
        var first: View = header ?: strip
        while (first.parent !== body) first = first.parent as? View ?: break
        flixShelfTop = if (first.parent === body) first.top else Int.MIN_VALUE
        fadeShelvesAbove(maxOf(target + featureCopyBottom(), flixShelfTop), flixShelfBottom)
        scrollHomeTo(target)
        return true
    }

    private var homeScroll: ValueAnimator? = null
    private val rowGlides = java.util.WeakHashMap<HorizontalScrollView, ValueAnimator>()
    private val shelfSlides = java.util.WeakHashMap<ViewGroup, ValueAnimator>()
    /** Shelves whose posters were already fetched to disk this session. */
    private val warmedShelves = java.util.WeakHashMap<ViewGroup, Boolean>()
    private val shelfWarmer = java.util.concurrent.Executors.newFixedThreadPool(3, backgroundThreads)

    /**
     * The first time a shelf takes focus, every poster on it is downloaded into the image disk cache in the background
     * (files only, nothing decoded, so memory stays low). A held ▶ then finds each poster a disk read away instead of
     * a download, even from a slow poster service.
     */
    private fun warmShelf(row: ViewGroup) {
        if (publicPreview || warmedShelves.put(row, true) != null) return
        fun addresses(view: View): List<String> = when (view) {
            is ImageView -> listOfNotNull((view.tag as? String)?.takeIf { it.startsWith("https://") })
            is ViewGroup -> (0 until view.childCount).flatMap { addresses(view.getChildAt(it)) }
            else -> emptyList()
        }
        val all = (0 until row.childCount).flatMap { addresses(row.getChildAt(it)) }.distinct()
        all.forEach { address -> shelfWarmer.execute { runCatching { ArtworkClient.bytes(address) } } }
    }
    /** ◀/▶ is being held (key repeats): shelves move at an even pace, each step flowing into the next. */
    private var sideHeld = false
    private fun shelfMotion(): Pair<Long, android.animation.TimeInterpolator> =
        if (sideHeld) ROW_FLOW_MS to android.view.animation.LinearInterpolator()
        else ROW_GLIDE_MS to android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)

    /** A shelf card's resting width with its margins: a poster (or Top 10 number + poster) even while it is wide. */
    private fun shelfSlot(child: View?): Int {
        // A card removed from Continue Watching stays in the row as GONE: it takes no room, so it adds nothing to
        // the place of the cards after it (counting it left every later card one slot off-screen to the left).
        if (child == null || child.visibility == View.GONE) return 0
        val params = child.layoutParams as? ViewGroup.MarginLayoutParams ?: return child.width
        val width = (child.getTag(R.id.pov_expand_base) as? Int)
            ?: if (child.getTag(R.id.pov_expands) == true) dp(theme.layout.cardWidthDp) else params.width.takeIf { it > 0 } ?: child.width
        return width + params.leftMargin + params.rightMargin
    }

    /**
     * Expanded focus: the shelf jumped one poster so the focused title sits in the wide card; the posters after it
     * start [offset] px back where they were and slide into place. Only translations change (no layout), and a held
     * button adds each step to what is still sliding, so the row keeps moving smoothly.
     */
    private fun slideShelf(row: ViewGroup, focused: Int, offset: Int) {
        val running = shelfSlides.remove(row)
        val carried = (running?.animatedValue as? Float) ?: 0f
        running?.cancel()
        val start = (carried + offset).coerceIn(-2f * expandedWidth(), 2f * expandedWidth())
        fun apply(value: Float) { for (index in 0 until row.childCount) row.getChildAt(index).translationX = if (index > focused) value else 0f }
        if (start == 0f) { apply(0f); return }
        apply(start)
        shelfSlides[row] = ValueAnimator.ofFloat(start, 0f).apply {
            val (time, curve) = shelfMotion(); duration = time; interpolator = curve
            addUpdateListener { apply(it.animatedValue as Float); row.invalidate() }
            start()
        }
    }

    /**
     * A shelf slides sideways with one short eased move per step, like Home's up/down. The platform's smooth scroll
     * (about 250 ms, and an instant jump when presses come faster) made held ◀/▶ jerk; a new step now starts from
     * wherever the last one had got to, so a held button glides.
     */
    private fun glideRow(strip: HorizontalScrollView, x: Int) {
        rowGlides.remove(strip)?.cancel()
        val from = strip.scrollX
        if (from == x) return
        rowGlides[strip] = ValueAnimator.ofInt(from, x).apply {
            val (time, curve) = shelfMotion(); duration = time; interpolator = curve
            addUpdateListener { strip.scrollTo(it.animatedValue as Int, 0) }
            start()
        }
    }

    /**
     * Home's shelves move with one short eased scroll per step. The platform's smooth scroll (about 250 ms, and an
     * instant jump when presses come faster) made held Up/Down feel slow and uneven.
     */
    private fun scrollHomeTo(target: Int) {
        homeScroll?.cancel()
        val from = scroller.scrollY
        if (from == target) return
        homeScroll = ValueAnimator.ofInt(from, target).apply {
            duration = HOME_ROW_SCROLL_MS; interpolator = EASE_OUT
            addUpdateListener { scroller.scrollTo(0, it.animatedValue as Int) }
            start()
        }
    }

    private var flixScrollTarget = -1
    /** Bottom of the focused shelf (body coordinates): shelves starting below it are hidden. */
    private var flixShelfBottom = Int.MAX_VALUE
    /** Top of the focused shelf (body coordinates): shelves starting above it are hidden. */
    private var flixShelfTop = Int.MIN_VALUE

    /** Where the pinned feature text ends on screen: a short title leaves room for the shelf above the last one. */
    private fun featureCopyBottom(): Int {
        val copy = featureHero()?.findViewWithTag<View>("feature-copy") ?: return dp(FLIX_ROW_LINE)
        val here = IntArray(2); val origin = IntArray(2)
        copy.getLocationOnScreen(here); scroller.getLocationOnScreen(origin)
        return (here[1] - origin[1] + copy.height + dp(8)).coerceAtMost(dp(FLIX_ROW_LINE))
    }

    /**
     * Hides every shelf that starts above [cutoff] (body coordinates), i.e. that would overlap the pinned feature copy,
     * and every shelf that starts at or below [below] (the focused shelf's bottom).
     */
    private fun fadeShelvesAbove(cutoff: Int, below: Int = Int.MAX_VALUE) {
        for (index in 0 until body.childCount) {
            val child = body.getChildAt(index)
            if (child.tag == "featured-hero") continue
            val target = if (child.top < cutoff || child.top >= below) 0f else 1f
            // A shelf leaving upward hides at once: it already touches the feature artwork, so any fade showed it sliding over it.
            // A returning one fades in gently, in clear space.
            if (child.alpha == target) continue
            child.animate().cancel()
            if (target == 0f) child.alpha = 0f else child.animate().alpha(1f).setDuration(160).withLayer().start()
        }
    }
    private fun within(view: View, parent: View): Boolean {
        var node: View? = view
        while (node != null) { if (node === parent) return true; node = node.parent as? View }
        return false
    }
    private fun topInBody(view: View): Int {
        var y = 0; var node: View? = view
        while (node != null && node !== body) { y += node.top; node = node.parent as? View }
        return y
    }

    private fun railBackground(expanded: Boolean) = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
        if (expanded) intArrayOf(Color.BLACK, withAlpha(Color.BLACK, 235), withAlpha(Color.BLACK, 0)) else intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT))

    /**
     * The hidden menu slides and fades over the content as one piece (GPU only). It used to animate its width, which
     * re-measured the whole screen every frame and dropped its labels and shade at once, so closing looked choppy.
     * Its width changes only while it is invisible: full width before it slides in, none after it has faded out.
     */
    private fun setRailExpanded(expanded: Boolean, animate: Boolean = true) {
        val view = rail ?: return
        if (railExpanded == expanded) return
        railExpanded = expanded
        railAnimator?.cancel(); railAnimator = null
        view.animate().cancel()
        val full = dp(270)
        val offset = -dp(40).toFloat()
        fun showContent() {
            railLabels.forEach { it.visibility = View.VISIBLE }
            view.background = railBackground(true)
            if (view.layoutParams.width != full) view.layoutParams = view.layoutParams.apply { width = full }
        }
        fun settleCollapsed() {
            railLabels.forEach { it.visibility = View.GONE }
            view.background = railBackground(false)
            view.layoutParams = view.layoutParams.apply { width = 0 }
            view.translationX = 0f; view.alpha = 1f
        }
        if (!animate) { if (expanded) { showContent(); view.translationX = 0f; view.alpha = 1f } else settleCollapsed(); return }
        if (expanded) {
            // From fully hidden, start a little to the left and transparent; a reopen mid-fade continues from where it is.
            if (view.layoutParams.width != full) { view.translationX = offset; view.alpha = 0f }
            showContent()
            view.animate().translationX(0f).alpha(1f).setDuration(180)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).withLayer().start()
        } else {
            view.animate().translationX(offset).alpha(0f).setDuration(150)
                .setInterpolator(android.view.animation.AccelerateInterpolator()).withLayer()
                .withEndAction { if (!railExpanded) settleCollapsed() }.start()
        }
    }

    /** Built-in Home rows are named in English by their catalogs (the names are lookup keys); shown in the app's language. */
    private fun shelfTitle(title: String): String = when (title) {
        TOP10_MOVIES -> getString(R.string.t_top_10_movies); TOP10_SHOWS -> getString(R.string.t_top_10_shows)
        LATEST_MOVIES -> getString(R.string.t_latest_releases_movies); LATEST_SHOWS -> getString(R.string.t_latest_releases_shows)
        "New Movies" -> getString(R.string.t_new_movies); "New Shows" -> getString(R.string.t_new_shows)
        "Featured Movies" -> getString(R.string.t_featured_movies); "Featured Shows" -> getString(R.string.t_featured_shows)
        "Popular Movies" -> getString(R.string.t_popular_movies); "Popular Shows" -> getString(R.string.t_popular_shows)
        "Trending Movies Today" -> getString(R.string.t_trending_movies_today); "Trending Shows Today" -> getString(R.string.t_trending_shows_today)
        "Now Playing in Cinemas" -> getString(R.string.t_now_playing_in_cinemas)
        else -> title
    }

    /** Top 10 poster width: the chosen poster size with poster cards, else the usual (84 phone, 96 TV). */
    private fun topTenPosterWidth() = if (ThemeSpec.posterSize.isEmpty()) (if (DeviceLayout.phone) 84 else 96)
        else ThemeSpec.posterWidth(ThemeSpec.posterSize, DeviceLayout.phone)

    private fun rankedRow(title: String, items: List<MediaItemData>) {
        if (items.isEmpty()) return
        body.addView(text(title, theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 6))
        val row = horizontalRow()
        // The poster follows Card shape: with poster cards it is as wide as the other rows' posters; the rank number
        // keeps its room beside it (two digits need a little more for 10).
        val poster = topTenPosterWidth()
        val tall = poster * 3 / 2
        val narrow = poster + if (DeviceLayout.phone) 62 else 74
        val wide = narrow + if (DeviceLayout.phone) 24 else 30
        items.take(10).forEachIndexed { index, item ->
            row.addView(rankTile(item, index + 1).apply { setTag(R.id.pov_expand_base, dp(narrow)) }, margin(if (index == 9) wide else narrow, tall, right = 4))
        }
    }

    private fun rankTile(item: MediaItemData, rank: Int): View {
        val frame = FrameLayout(this).apply {
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; clipChildren = false
            tag = "top10:${item.type}:${item.imdbId}"; contentDescription = getString(R.string.t_number_x_x, rank, item.title)
        }
        val posterWidth = dp(topTenPosterWidth())
        frame.addView(RankNumberView(this, rank.toString(), bg, 0xFF8C8C8C.toInt()).apply { posterInset = posterWidth - dp(16).toFloat() }, FrameLayout.LayoutParams(-1, -1))
        val poster = FrameLayout(this).apply { background = rounded(panel, 4); clipToOutline = true }
        val art = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        poster.addView(art, FrameLayout.LayoutParams(-1, -1))
        posterImage(art, item.imdbId, item.type, thumbnail(item.poster.ifBlank { if (item.imdbId.matches(Regex("tt\\d+"))) "https://images.metahub.space/poster/medium/${item.imdbId}/img" else "" }, wide = false))
        frame.addView(poster, FrameLayout.LayoutParams(posterWidth, -1, Gravity.END))
        watchedBadge(if (item.type == "movie") "movie" else "series", item.imdbId)?.let {
            poster.addView(it, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply { topMargin = dp(5); rightMargin = dp(5) })
        }
        poster.tag = "rank-poster"
        if (flix && ThemeSpec.expandedFocus) { frame.setTag(R.id.pov_expands, true); frame.setTag(R.id.pov_tile_item, item) }
        frame.setOnFocusChangeListener { view, focused ->
            if (flix && ThemeSpec.expandedFocus && view.parent?.parent is HorizontalScrollView) {
                // Expanded focus: the poster widens into the backdrop card; the rank number stays beside it.
                expandTile(frame, item, focused, host = poster, base = (frame.getTag(R.id.pov_expand_base) as? Int) ?: frame.width)
                FadeDrawable.foreground(poster, if (focused) FocusRingDrawable(Color.WHITE, dp(4).toFloat(), true, dp(1).toFloat()) else null)
                if (focused) scheduleFeature(item)
                return@setOnFocusChangeListener
            }
            // One outline glides along the Top 10 row, around the poster only (not the rank number).
            val glide = if (flix) posterGlide(view, radius = 4, scale = 1.07f) { card -> card.findViewWithTag("rank-poster") } else null
            if (glide != null) glide.focusChanged(view, focused)
            else poster.foreground = if (focused) FocusRingDrawable(Color.WHITE, dp(4).toFloat(), true, dp(1).toFloat()) else null
            view.animate().scaleX(if (focused) 1.07f else 1f).scaleY(if (focused) 1.07f else 1f).setDuration(140).start()
            if (focused) scheduleFeature(item)
        }
        frame.setOnClickListener { phoneTrailerPick(frame, item) { navigate { details(item) } } }
        frame.setOnLongClickListener { titleMenu(item) { navigate { details(item) } }; true }
        return frame.pressable(4)
    }

    private fun greeting(): String = when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
        in 5..11 -> getString(R.string.t_good_morning); in 12..17 -> getString(R.string.t_good_afternoon); else -> getString(R.string.t_good_evening)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent); setIntent(intent); openLauncherResume(intent); openAddonLink(intent)
    }
    /**
     * A stremio:// install link, or an https add-on link shared to POV: "Add source provider" opens with it filled in.
     * Nothing is added until the viewer presses Save, so a web page can't add an add-on on its own.
     */
    private fun openAddonLink(launch: Intent) {
        if (publicPreview || !::store.isInitialized) return
        val link = AddonLinks.from(launch.action, launch.data?.toString(), launch.getStringExtra(Intent.EXTRA_TEXT)) ?: run {
            if (launch.action == Intent.ACTION_SEND) toast(getString(R.string.t_that_isn_t_an_add_on))
            return
        }
        // Consume once so rotating or resuming can't open it again.
        intent = Intent(this, MainActivity::class.java)
        editSourceProvider(null, link)
    }

    private fun openLauncherResume(launch: Intent) {
        val identity = LauncherResumeLink.parse(this,launch) ?: return
        // Consume once so rotating/resuming the activity cannot start it again.
        intent = Intent(this,MainActivity::class.java)
        continuePlayback(identity)
    }
    private fun continuePlayback(identity: PlaybackIdentity) {
        val link = LastPlayedLinks(store).find(identity)
        if (link == null) { navigate { showSources(identity) }; return }
        cachedPlayback = identity
        // The saved file name and size give the resumed video its badges.
        playingMedia = link.name to link.size
        // The logos it played with (an add-on's, or Usenet's provider and indexer) come back with it.
        playingAddon = link.addon.ifBlank { null }
        playingOrigin = link.origin
        play(link.url, identity.title, identity, link.key, link.service, resumeImmediately = true, headers = link.headers)
    }
    private fun retainedRoots(): List<View> = listOf(body) + backStack.flatMap { it.retained?.children.orEmpty() }
    private fun hideContinue(marker: String) {
        fun hide(root: View) {
            if (root.getTag(R.id.pov_continue_identity) == marker) root.visibility = View.GONE
            if (root is ViewGroup) (0 until root.childCount).map(root::getChildAt).forEach(::hide)
        }
        retainedRoots().forEach(::hide)
    }
    private fun removeContinueViews(view: View) {
        val parent = view.parent as? ViewGroup
        val index = parent?.indexOfChild(view) ?: 0
        hideContinue(view.getTag(R.id.pov_continue_identity).toString())
        // Rows run newest first: focus moves to the newer card on the left, or the next one when this was first.
        val target = parent?.let { group -> (index - 1 downTo 0).map(group::getChildAt).firstOrNull { it.visibility == View.VISIBLE && it.isFocusable }
            ?: (index until group.childCount).map(group::getChildAt).firstOrNull { it.visibility == View.VISIBLE && it.isFocusable } }
        target?.requestFocus()
        if (!focusController.hasVisibleLeafFocus()) focusController.first()
        // The cards after the removed one shift left but the row keeps its scroll, which would leave the focused
        // card off-screen. Once the row has laid out again, it scrolls to the focused card, as the remote would.
        if (target != null && parent != null) parent.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                parent.viewTreeObserver.removeOnGlobalLayoutListener(this)
                if (isDestroyed || !target.isAttachedToWindow) return
                if (!placeFlixRow(target)) (parent.parent as? HorizontalScrollView)?.let { glideRow(it, (target.left - parent.paddingLeft).coerceAtLeast(0)) }
            }
        })
        parent?.requestLayout()
    }
    private fun continueOptions(view: View, key: String, identity: PlaybackIdentity?, title: String) {
        view.setTag(R.id.pov_continue_identity, identity?.let(::identityKey) ?: key)
        view.setOnLongClickListener {
            val account = wetrakr.accountRevision()
            val options = mutableListOf<Pair<String, () -> Unit>>(getString(R.string.t_open_media) to {
                if (identity != null) {
                    if (identity.type == "series") selectedSeasons[identity.imdbId] = identity.season
                    navigate { detailsFor(MediaItemData(identity.imdbId, identity.type, identity.title), identity.takeIf { it.type == "series" }) }
                } else navigate { selectedCloud() }
            })
            if (identity != null) options += getString(R.string.t_streams) to { startOverFor = null; navigate { showSources(identity, manual = true) } }
            if (identity != null && hasResumePoint(identity)) options += startOverOption(identity)
            options += getString(R.string.t_remove_from_continue_watching) to {
                if (identity != null && wetrakr.connected()) {
                    load(generation, {
                        wetrakr.removeContinueWatching(identity, account)
                        wetrakrOutbox.discard(identity)
                        history.hide(key, identity)
                    }) { remoteProgress.remove(identityKey(identity)); toast(getString(R.string.t_removed_from_x_continue_watching, wetrakr.name)); removeContinueViews(view) }
                } else { history.hide(key, identity); toast(getString(R.string.t_removed_from_continue_watching_on_this)); removeContinueViews(view) }
            }
            holdMenu(title, options)
            true
        }
    }

    private fun checkStartupUpdate() {
        if (store.get("updates.startup") == "false") return  // on unless the viewer turns it off
        worker.execute {
            val latest = try { GitHubUpdates(this).latest() } catch (_: Exception) { null }
            if (latest != null) runOnUiThread {
                if (resumed && !isDestroyed && !isFinishing && !InAppPlaybackSession.hasActive()) {
                    SpacedChoiceDialog.show(this, getString(R.string.t_update_available_x, latest.version.removeSuffix("-rajput")),
                        getString(R.string.t_a_new_published_release_of_x, BuildConfig.APP_NAME), getString(R.string.t_view_update), getString(R.string.t_later)) {
                        startActivity(Intent(this, UpdateActivity::class.java))
                    }
                }
            }
        }
    }

    private fun resumeRow(recent: List<PlaybackStore.Recent>) {
        section(getString(R.string.t_continue_watching))
        val row = horizontalRow(); localContinueRow = row
        refreshContinue = { force ->
            val focused = row.hasFocus()
            if (row.isAttachedToWindow && (force || !focused)) {
                row.removeAllViews(); fillResumeRow(row, history.continueWatching()); continueStale = false
                if (focused) row.getChildAt(0)?.requestFocus()
            }
        }
        fillResumeRow(row, recent)
    }

    private fun fillResumeRow(row: LinearLayout, recent: List<PlaybackStore.Recent>) {
        recent.take(12).forEach { saved ->
            val identity = saved.identity
            val item = MediaItemData(identity?.imdbId.orEmpty(), identity?.type ?: "movie", saved.title,
                background = identity?.imdbId?.let { "https://images.metahub.space/background/medium/$it/img" }.orEmpty())
            val remaining = listOf(identity?.takeIf { it.type == "series" }?.let { "S${it.season} E${it.episode}" }.orEmpty(),
                getString(R.string.t_x_m_left, ((saved.duration - saved.position).coerceAtLeast(0) / 60000))).filter(String::isNotBlank).joinToString(" · ")
            val action: () -> Unit = {
                resumeSaved(saved)
            }
            val progress = saved.position.toDouble() / saved.duration.coerceAtLeast(1)
            val timeLeft = getString(R.string.t_x_m_left, ((saved.duration - saved.position).coerceAtLeast(0) / 60000))
            row.addView((if (resumeCards()) resumeCard(item, progress, identity?.let(::episodeLine) ?: getString(R.string.t_cloud_video), timeLeft, action) else tile(item, wide = true, progress = progress, caption = remaining, action = action))
                .apply { tag = "resume:${saved.key}"; continueOptions(this, saved.key, saved.identity, saved.title) }, continueSlot())
        }
    }


    private fun resumeSaved(saved: PlaybackStore.Recent) {
        addonResumeTarget(saved.key)?.let { item -> navigate { addonTitlePage(item) }; return }
        if (saved.key.startsWith("cloud:")) {
            val parts = saved.key.split(':')
            val folder = parts.getOrNull(2)?.toLongOrNull(); val file = parts.getOrNull(3)?.toLongOrNull()
            val kind = parts.getOrNull(1)
            if (parts.size == 4 && kind in setOf("torrents", "usenet", "webdl") && folder != null && file != null) {
                read(generation, { torbox.streamUrl(kind!!, folder, file) }) { url -> play(url, saved.title, saved.identity, saved.key, "torbox") }
                return
            }
        }
        saved.identity?.let { identity -> continuePlayback(identity) } ?: navigate { selectedCloud() }
    }

    private fun returnToVideo() {
        if (!InAppPlaybackSession.hasActive()) return
        if (PlayerActivity.openCurrent(this)) playerShown = true
    }

    private fun playbackOptions() {
        if (!InAppPlaybackSession.hasActive() || currentPlaybackOptionsDialog?.isShowing == true) return
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.t_now_playing_x, InAppPlaybackSession.title))
            .setItems(arrayOf(getString(R.string.t_return_to_video), getString(R.string.t_stop_playback))) { _, choice ->
                if (choice == 0) returnToVideo() else { InAppPlaybackSession.stop(); scheduleContinueRefresh() }
            }.setNegativeButton(getString(R.string.t_keep_browsing), null).create()
        dialog.setOnShowListener { dialog.window?.decorView?.tag = "pov_mini_playback_options" }
        currentPlaybackOptionsDialog = dialog
        dialog.setOnDismissListener { if (currentPlaybackOptionsDialog === dialog) currentPlaybackOptionsDialog = null }
        dialog.show()
    }

    private fun updateMiniPlayer() {
        val active = !publicPreview && InAppPlaybackSession.hasActive()
        updatePlaybackNavigation(active)
        val bottomPadding = contentBottomPadding()
        if (body.paddingBottom != bottomPadding) body.setPadding(body.paddingLeft, body.paddingTop, body.paddingRight, bottomPadding)
        if (!active) {
            miniPlayer?.let(InAppPlaybackSession::detachPlayerView); miniFrame?.visibility = View.GONE; miniFrame?.setTag(R.id.pov_mini_shown, false)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            return
        }
        val exo = InAppPlaybackSession.playerOrNull
        if (exo?.playWhenReady == true && exo.playerError == null && exo.playbackState != androidx.media3.common.Player.STATE_ENDED)
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // The TV Guide shows this playback in its own picture: no second, floating one.
        // (Also in the moment between coming back from full screen and the guide taking the picture over.)
        if (guideOwnsSession || (guidePreview != null && guideSessionChannel.isNotEmpty())) {
            miniPlayer?.let(InAppPlaybackSession::detachPlayerView); miniFrame?.visibility = View.GONE; miniFrame?.setTag(R.id.pov_mini_shown, false)
            return
        }
        if (miniFrame == null) {
            val frame = FrameLayout(this).apply {
                background = rounded(Color.BLACK, 8); clipToOutline = true; isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
                tag = "return-to-video"; contentDescription = getString(R.string.t_now_playing_select_to_return_to)
            }
            val video = PlayerView(this).apply {
                useController = false; setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                isFocusable = false; isFocusableInTouchMode = false
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
            frame.addView(video, FrameLayout.LayoutParams(-1, -1))
            val caption = column().apply {
                setBackgroundColor(0xB0000000.toInt()); setPadding(dp(8), dp(6), dp(8), dp(6))
            }
            val label = text("", 11, Color.WHITE, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            caption.addView(label)
            caption.addView(text(if (DeviceLayout.phone) getString(R.string.t_tap_to_return_hold_for_options) else getString(R.string.t_select_to_return_hold_select_for), 9, 0xFFD3DFED.toInt()).apply { maxLines = 1 })
            frame.addView(caption, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            frame.setOnFocusChangeListener { view, focused ->
                if (focused) { pendingFocus = null; wantsContentFocus = false }
                // Flix: a white ring and a neutral caption, matching the app's other focused controls.
                view.foreground = if (!focused) null else if (flix) crispOutline(8) else FocusRingDrawable(accent, dp(8).toFloat(), true, dp(2).toFloat())
                caption.setBackgroundColor(if (focused) (if (flix) 0xE6000000.toInt() else 0xF0091824.toInt()) else 0xB0000000.toInt())
            }
            frame.setOnClickListener { returnToVideo() }
            frame.setOnLongClickListener { playbackOptions(); true }
            if (DeviceLayout.phone) shellRoot.addView(frame, FrameLayout.LayoutParams(dp(176), dp(99), Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(10); bottomMargin = dp(BOTTOM_BAR_HEIGHT + 8)
            }) else shellRoot.addView(frame, FrameLayout.LayoutParams(dp(247), dp(145), Gravity.BOTTOM or Gravity.END).apply {
                rightMargin = dp(20); bottomMargin = dp(15)
            })
            miniFrame = frame; miniPlayer = video; miniLabel = label
            miniFocus = MiniPlayerFocusRouter(body, frame)
            frame.post { focusController.revealCurrent() }
        }
        miniFrame?.let { frame ->
            if (frame.visibility != View.VISIBLE || frame.getTag(R.id.pov_mini_shown) != true) {
                // Arriving from the full player: the mini player grows into its corner instead of appearing.
                frame.setTag(R.id.pov_mini_shown, true); frame.visibility = View.VISIBLE
                frame.pivotX = frame.layoutParams.width.toFloat(); frame.pivotY = frame.layoutParams.height.toFloat()
                frame.alpha = 0f; frame.scaleX = 0.6f; frame.scaleY = 0.6f
                frame.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(EASE_OUT).start()
            }
        }
        val status = when {
            exo?.playerError != null -> getString(R.string.t_playback_stopped)
            exo?.playbackState == androidx.media3.common.Player.STATE_ENDED -> getString(R.string.t_finished)
            exo?.isPlaying == true -> getString(R.string.t_playing)
            exo?.playWhenReady == true && exo.playbackState == androidx.media3.common.Player.STATE_BUFFERING -> getString(R.string.t_loading)
            else -> getString(R.string.t_paused)
        }
        miniLabel?.text = "$status · ${InAppPlaybackSession.title}"
        miniPlayer?.let(InAppPlaybackSession::attachPlayerView)
    }

    /**
     * Adds or removes the menu's Live TV entry in place. Rebuilding the shell for it opened a new window, which
     * handed focus to the page's first control for a moment. The phone's tab bar is still rebuilt.
     */
    private fun updateLiveNavigation() {
        val wanted = destinations().firstOrNull { it.key == "live" }
        val existing = navigationViews["live"]
        if ((wanted != null) == (existing != null)) return
        val host = navigationViews["home"]?.parent as? LinearLayout
        if (pillBar != null || host == null) { shell(); return }
        if (wanted == null) {
            val hadFocus = existing?.hasFocus() == true
            (existing?.parent as? ViewGroup)?.removeView(existing); navigationViews.remove("live")
            if (hadFocus) navigationViews[destination]?.requestFocus()
            return
        }
        // Where destinations() puts it: before the next entry already in the menu, else after the last one.
        val keys = destinations().map { it.key }
        val next = keys.drop(keys.indexOf("live") + 1).firstNotNullOfOrNull { key -> navigationViews[key]?.takeIf { it.parent === host } }
        val lastEntry = (0 until host.childCount).lastOrNull { (host.getChildAt(it).tag as? String)?.startsWith("nav:") == true } ?: return
        val top = theme.layout.navigation == NavigationPlacement.TOP_BAR
        host.addView(navigation(wanted, top), next?.let(host::indexOfChild) ?: (lastEntry + 1),
            if (top) LinearLayout.LayoutParams(0, dp(38), 1f) else margin(-1, 35, bottom = 4))
    }

    private fun updatePlaybackNavigation(active: Boolean) {
        val existing = navigationViews["nowplaying"]
        if (active == (existing != null)) return
        if (!active) {
            val restoreFocus = existing?.hasFocus() == true
            (existing?.parent as? ViewGroup)?.removeView(existing)
            navigationViews.remove("nowplaying")
            if (restoreFocus) navigationViews[destination]?.requestFocus()
            return
        }
        if (pillBar != null) return
        val host = navigationViews["home"]?.parent as? LinearLayout ?: return
        val navigationIndexes = (0 until host.childCount).filter { (host.getChildAt(it).tag as? String)?.startsWith("nav:") == true }
        if (navigationIndexes.isEmpty()) return
        val top = theme.layout.navigation == NavigationPlacement.TOP_BAR
        val bottom = theme.layout.navigation == NavigationPlacement.BOTTOM_BAR
        val target = Destination("nowplaying", getString(R.string.t_now_playing)) { returnToVideo() }
        val cell = if (bottom) bottomNavigation(target) else navigation(target, top)
        val params = if (bottom) LinearLayout.LayoutParams(0, -1, 1f) else if (top) LinearLayout.LayoutParams(0, dp(38), 1f) else margin(-1, 35, bottom = 4)
        // TV: above Home; phone: the last tab.
        host.addView(cell, if (DeviceLayout.tv) navigationIndexes.first() else navigationIndexes.last() + 1, params)
    }

    private fun contentBottomPadding() = dp((if (!publicPreview && InAppPlaybackSession.hasActive()) (if (DeviceLayout.phone) 120 else 184) else 24) +
        (if (pillBar != null) BOTTOM_BAR_HEIGHT else 0))


    private fun animePage(type: String = "series", query: String = "", skip: Int = 0) {
        current = { animePage(type, query, skip) }
        destination = "anime"; refreshNavigation()
        // Streaming layout: like Movies and Shows, a pinned feature shows the focused title's synopsis, backdrop,
        // Kitsu score and trailer; the tabs and Search move into its filter button.
        val withFeature = flix && query.isBlank() && !publicPreview
        val tabNames = listOf("series" to getString(R.string.t_series_seasons), "movie" to getString(R.string.t_anime_movies), "special" to getString(R.string.t_specials_ovas))
        val id = if (withFeature) page("").also { featurePage = true; body.setPadding(0, 0, 0, contentBottomPadding()) }
            else page(if (query.isBlank()) getString(R.string.t_anime) else getString(R.string.t_anime_x, query), getString(R.string.t_discover_anime_series_films_and_new))
        fun animeFilters() {
            val options = tabNames.map { (key, title) -> (if (key == type) "●  $title" else title) to { if (key != type) animePage(key) } } +
                listOf(getString(R.string.t_search_anime) to { searchAnime(type) }) +
                (if (skip > 0) listOf(getString(R.string.t_previous_page) to { animePage(type, query, (skip - 20).coerceAtLeast(0)) }) else emptyList())
            AlertDialog.Builder(this).setTitle(getString(R.string.t_anime))
                .setItems(options.map { it.first }.toTypedArray()) { _, index -> options[index].second() }
                .setNegativeButton(getString(R.string.t_cancel), null).show()
        }
        if (withFeature) Unit
        else if (DeviceLayout.phone) {
            // Phone: search first, then three short tabs that fit the width, so nothing hides off-screen.
            body.addView(button(getString(R.string.t_search_anime)) { searchAnime(type) }, margin(-1, 42, bottom = 10))
            phoneTabs(listOf("series" to getString(R.string.t_series), "movie" to getString(R.string.t_movies), "special" to getString(R.string.t_specials)).map { (key, title) ->
                (if (type == key) "●  $title" else title) to { animePage(key) }
            })
        } else {
            val tabs = horizontalRow()
            // Search leads the row, wider than the category tabs.
            tabs.addView(button(getString(R.string.t_search_anime)) { searchAnime(type) }, margin(230, 40, right = 16))
            listOf("series" to getString(R.string.t_series_seasons), "movie" to getString(R.string.t_anime_movies), "special" to getString(R.string.t_specials_ovas)).forEach { (key, title) ->
                tabs.addView(button(if (type == key) "●  $title" else title) { animePage(key) }, margin(153, 40, right = 8))
            }
        }
        read(id, { if (query.isBlank()) anime.popular(type, skip) else anime.search(query, type, skip) }) { result ->
            if (result.items.isEmpty()) body.addView(text(getString(R.string.t_no_anime_found_try_a_different), 14, muted), margin(-1, -2, top = 20))
            val width = DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2
            val posters = theme.layout.cards == CardFormat.POSTER
            val count = if (posters) posterColumns(width) else if (DeviceLayout.phone) DeviceLayout.phoneColumns(width) else (width / (cardWidth() + theme.layout.cardGapDp)).coerceAtLeast(1)
            // Flix columns stretch to the full content width, as the Movies and Shows grids do.
            val tileWidth = if (flix) (width - 6 - (count - 1) * theme.layout.cardGapDp) / count else cardWidth()
            val tileHeight = if (flix) (if (posters) tileWidth * 3 / 2 else tileWidth * 9 / 16) else theme.layout.cardHeightDp
            fun media(title: AnimeTitle) = MediaItemData("$KITSU_ITEM${title.kitsuId}", title.type, title.title, title.year, title.poster, title.background, title.description, title.genres)
                .also { animeFeatures[it.imdbId] = title }
            if (withFeature && result.items.isEmpty()) body.addView(button("${tabNames.firstOrNull { it.first == type }?.second.orEmpty()}  ▾") { animeFilters() }, margin(-2, 40, top = 60))
            if (withFeature && result.items.isNotEmpty() && featureHero() == null) {
                val first = media(result.items.first())
                streamingHero(first, true, if (DeviceLayout.phone) result.items.take(10).map(::media) else emptyList(), compact = true, at = 0,
                    extra = "${tabNames.firstOrNull { it.first == type }?.second.orEmpty()}  ▾" to { animeFilters() })
                featureShown = first
            }
            result.items.chunked(count).forEach { group ->
                val row = LinearLayout(this).apply { tag = "media-grid-row" }; body.addView(row, margin(-1, -2, top = 14))
                group.forEach { title ->
                    val media = media(title)
                    row.addView(tile(media, caption = animeFormat(title)) { navigate { animeDetails(title) } }.apply { tag = "anime:${title.kitsuId}" }, margin(tileWidth, tileHeight, right = theme.layout.cardGapDp))
                }
            }
            val paging = horizontalRow()
            if (skip > 0) paging.addView(button(getString(R.string.t_previous_page)) { animePage(type, query, (skip - 20).coerceAtLeast(0)) }, margin(150, 40, top = 16, right = 10))
            if (result.hasMore) paging.addView(button(getString(R.string.t_more_anime)) { animePage(type, query, result.nextOffset) }, margin(150, 40, top = 16))
            body.addView(text(getString(R.string.t_anime_catalog_kitsu_episode_lists_and), 10, muted), margin(-1, -2, top = 20))
        }
    }

    private fun searchAnime(type: String = "series") {
        val input = TvEditText(this).apply { hint = getString(R.string.t_anime_title); setSingleLine() }
        AlertDialog.Builder(this).setTitle(getString(R.string.t_search_anime_2)).setView(input)
            .setPositiveButton(getString(R.string.t_search)) { _, _ -> input.text.toString().trim().takeIf(String::isNotBlank)?.let { query -> navigate { animePage(type, query) } } }
            .setNegativeButton(getString(R.string.t_cancel), null).show().submitOnEnter(input)
    }

    private fun animeFormat(title: AnimeTitle): String = when (title.category) {
        "movie" -> getString(R.string.t_anime_movie)
        "special" -> if (title.subtype.equals("OVA", true)) getString(R.string.t_ova_extra) else getString(R.string.t_special_story_chapter)
        else -> getString(R.string.t_series_season)
    }

    private fun animeDetails(title: AnimeTitle) {
        current = { animeDetails(title) }
        val id = page(title.title, animeFormat(title))
        if (flix) {
            // The card's own picture shows at once (never the previous title's), then the sharp backdrop
            // fades in while the IMDb match is still being looked up.
            val card = MediaItemData("", title.type, title.title, title.year, title.poster, title.background, title.description, title.genres)
            placeBackdrop(home = false); heroBackdrop.visibility = View.VISIBLE
            backdropStandIn(card); image(backdropArt, backdropFor(card), feature = true)
        }
        body.addView(button(getString(R.string.t_choose_a_matching_title_manually)) { matchAnime(title) }, margin(280, 40, bottom = 10))
        fun render(result: AnimeEpisodeCatalog) {
            // The player asks AniSkip for skip times by this anime's own episode numbers.
            AnimeEpisodeRefs.remember(this, result)
            // Play sits right under the synopsis, then one row of related entries, then the episodes.
            body.removeAllViews(); hero(result.media, false, synopsisLines = if (DeviceLayout.phone) 4 else 3)
            mediaActions(result.media)
            if (!flix) body.addView(text(animeFormat(title) + " · " + result.notice, 12, muted), margin(-1, -2, top = 9, bottom = 12))
            val relatedHost = column(); body.addView(relatedHost, margin(-1, -2, top = 10))
            relatedHost.addView(text(getString(R.string.t_finding_related_seasons_and_films), 12, muted))
            loadRelatedAnime(title, relatedHost, id)
            if (title.type == "series") animeEpisodePicker(result)
            body.addView(button(getString(R.string.t_choose_a_matching_title_manually)) { matchAnime(title) }, margin(280, 40, top = 15))
        }
        val cached = anime.cachedDetails(title)
        if (cached != null) { render(cached); focusAfterRender(id) } else read(id, { anime.details(title) }) { render(it) }
    }

    private fun loadRelatedAnime(title: AnimeTitle, host: LinearLayout, id: Int) {
        worker.execute {
            try {
                val related = anime.related(title)
                runOnUiThread {
                    if (id == generation && !isDestroyed) {
                        host.removeAllViews()
                        // Three wide buttons: the row scrolls sideways on a phone.
                        val row = horizontalRow(host)
                        fun add(short: String, label: String, choices: List<AnimeTitle>, key: String) {
                            row.addView(button("$short (${choices.size})") {
                                if (choices.isEmpty()) toast(getString(R.string.t_no_catalog_linked_x_are_available, label))
                                else AlertDialog.Builder(this).setTitle(label).setItems(choices.map { it.title }.toTypedArray()) { _, index ->
                                    navigate { animeDetails(choices[index]) }
                                }.setNegativeButton(getString(R.string.t_cancel), null).show()
                            }.apply { tag = "related:$key"; gravity = Gravity.CENTER }, margin(150, 38, right = 8))
                        }
                        add(getString(R.string.t_seasons), getString(R.string.t_seasons_story_parts), related.seasons, "seasons")
                        add(getString(R.string.t_movies), getString(R.string.t_anime_movies), related.movies, "movies")
                        add(getString(R.string.t_specials), getString(R.string.t_specials_ovas), related.specials, "specials")
                        if (related.otherSeries.isNotEmpty()) add(getString(R.string.t_spin_offs), getString(R.string.t_spin_off_series), related.otherSeries, "spinoffs")
                        if (related.truncated) host.addView(text(getString(R.string.t_more_related_entries_may_be_available), 11, muted), margin(-1, -2, top = 6))
                        focusAfterRender(id)
                    }
                }
            } catch (_: Exception) { runOnUiThread {
                if (id == generation && !isDestroyed) {
                    host.removeAllViews(); host.addView(button(getString(R.string.t_retry_related_seasons_and_movies)) { loadRelatedAnime(title, host, id) }, margin(310, 40))
                    focusAfterRender(id)
                }
            } }
        }
    }

    private fun animeEpisodePicker(result: AnimeEpisodeCatalog) {
        if (result.groups.isEmpty()) {
            body.addView(text(getString(R.string.t_no_verified_episodes_are_available_for), 14, muted), margin(-1, -2, top = 14)); return
        }
        val key = "anime:${result.anime.kitsuId}"
        val groupIndex = selectedSeasons[key]?.coerceIn(0, result.groups.lastIndex) ?: 0
        val selector = button("") { }
        val host = column()
        fun render(index: Int) {
            selectedSeasons[key] = index
            val group = result.groups[index]
            selector.text = getString(R.string.t_x_x_episodes, group.title, group.episodes.size)
            selector.contentDescription = selector.text; selector.tag = "anime-group:$key"
            host.removeAllViews()
            host.addView(text("${result.anime.title} · ${group.title}", 17, ink, true), margin(-1, -2, top = 15, bottom = 9))
            // Flix: the same sideways row of wide episode cards as shows, with the header following the focused episode.
            if (flix && DeviceLayout.tv) host.addView(episodeStrip(result.media, group.episodes.map { choice ->
                Triple(choice.identity, EpisodeData(choice.identity.season, choice.identity.episode, choice.title, choice.released, choice.thumbnail),
                    getString(R.string.t_episode_x, choice.catalogEpisode))
            }, null), margin(-1, -2))
            else group.episodes.forEach { choice ->
                val identity = choice.identity
                val extra = buildList {
                    if (choice.catalogEpisode != identity.episode) add(getString(R.string.t_part_episode_x, choice.catalogEpisode))
                    choice.absoluteEpisode?.let { add(getString(R.string.t_overall_episode_x, it)) }
                    if (choice.released.isNotBlank()) add(choice.released.take(10))
                }.joinToString(" · ")
                if (flix) host.addView(episodeRow(identity, EpisodeData(identity.season, identity.episode, choice.title, choice.released, choice.thumbnail),
                    result.media, getString(R.string.t_episode_x, choice.catalogEpisode), extra), margin(-1, -2, bottom = 8))
                else host.addView(episodeButton(identity, choice.title, choice.released, extra), margin(-1, 62, bottom = 7))
            }
            focusAfterRender(generation)
        }
        selector.setOnClickListener {
            AlertDialog.Builder(this).setTitle(getString(R.string.t_episodes_in_this_entry)).setSingleChoiceItems(
                result.groups.map { getString(R.string.t_x_x_episodes_2, it.title, it.episodes.size) }.toTypedArray(), selectedSeasons[key] ?: 0
            ) { dialog, index -> dialog.dismiss(); render(index); selector.requestFocus() }.setNegativeButton(getString(R.string.t_cancel), null).show()
        }
        body.addView(selector, margin(if (DeviceLayout.phone) -1 else 380, 42, top = 10)); body.addView(host)
        render(groupIndex)
    }

    private fun matchAnime(title: AnimeTitle) {
        val input = TvEditText(this).apply { setText(title.title); hint = getString(R.string.t_title_to_search); setSingleLine() }
        AlertDialog.Builder(this).setTitle(getString(R.string.t_find_the_correct_x, if (title.type == "movie") "film" else "show"))
            .setMessage(getString(R.string.t_choose_the_matching_catalog_title_for))
            .setView(input).setPositiveButton(getString(R.string.t_search)) { _, _ ->
                val query = input.text.toString().trim()
                if (query.isNotBlank()) load(generation, { catalog.search(query, title.type) }) { matches ->
                    if (matches.isEmpty()) toast(getString(R.string.t_no_match_found_try_the_english))
                    else AlertDialog.Builder(this).setTitle(getString(R.string.t_confirm_the_correct_title))
                        .setItems(matches.map { "${it.title} · ${it.year}" }.toTypedArray()) { _, index -> navigate { details(matches[index]) } }
                        .setNegativeButton(getString(R.string.t_cancel), null).show()
                }
            }.setNegativeButton(getString(R.string.t_cancel), null).show().submitOnEnter(input)
    }

    /**
     * Movies and Shows double as Discover: a sort and a genre narrow the grid. With a TMDB key the lists come from
     * TMDB's discover (paged by 20, [skip] counts pages); without one from Cinemeta's genre catalogs ([skip] counts titles).
     */
    private fun catalogPage(type: String, query: String = "", skip: Int = 0, genre: String = "", sort: String = "") {
        current = { catalogPage(type, query, skip, genre, sort) }
        destination = type; refreshNavigation()
        val tmdbKey = if (publicPreview) "" else store.get(TMDB_KEY)
        val tmdb = tmdbKey.isNotBlank()
        // Newest leads and opens by default; without a TMDB key it comes from Queued Up's latest-release lists.
        val sorts = if (tmdb) listOf(TmdbCatalog.SORT_NEWEST to getString(R.string.t_newest), TmdbCatalog.SORT_POPULAR to getString(R.string.t_popular), TmdbCatalog.SORT_TOP_RATED to getString(R.string.t_top_rated))
            else listOf(SORT_NEWEST to getString(R.string.t_newest), CatalogApi.SORT_POPULAR to getString(R.string.t_popular), CatalogApi.SORT_FEATURED to getString(R.string.t_featured))
        val order = sort.takeIf { wanted -> sorts.any { it.first == wanted } } ?: sorts.first().first
        val genres = when {
            tmdb -> TmdbCatalog.discoverGenres(type).keys.toList()
            order == SORT_NEWEST -> QueuedUpCatalog.GENRES.keys.toList()
            else -> CatalogApi.discoverGenres(type)
        }
        val chosen = genre.takeIf { it in genres }.orEmpty()
        val offsets = "$type|$chosen|$order"
        if (skip == 0 && query.isBlank()) catalogOffsets[offsets]?.clear()
        // Streaming layout: like Home, a pinned feature shows the focused title's synopsis, backdrop and trailer.
        val withFeature = flix && query.isBlank() && !publicPreview
        val id = if (withFeature) page("").also { featurePage = true; body.setPadding(0, 0, 0, contentBottomPadding()) }
            else page(if (query.isBlank()) if (type == "movie") getString(R.string.t_movies) else getString(R.string.t_tv_shows) else getString(R.string.t_results_for_x, query), getString(R.string.t_find_something_worth_your_evening))
        fun open(nextGenre: String = chosen, nextSort: String = order) = catalogPage(type, genre = nextGenre, sort = nextSort)
        fun chip(label: String, selected: Boolean, action: () -> Unit) = button(if (selected) "●  $label" else label, action)
        val sortLabel = sorts.firstOrNull { it.first == order }?.second.orEmpty()
        val genreLabel = if (chosen.isEmpty()) getString(R.string.t_all_genres) else UiText.of(chosen)
        /** Sort, genre, search and the previous page, from the feature's one filter button. */
        fun filters() {
            val options = mutableListOf<Pair<String, () -> Unit>>(
                getString(R.string.t_sort_by_x, sortLabel) to {
                    AlertDialog.Builder(this).setTitle(getString(R.string.t_sort_by))
                        .setSingleChoiceItems(sorts.map { it.second }.toTypedArray(), sorts.indexOfFirst { it.first == order }) { dialog, index ->
                            dialog.dismiss(); if (sorts[index].first != order) open(nextSort = sorts[index].first)
                        }.setNegativeButton(getString(R.string.t_cancel), null).show()
                },
                getString(R.string.t_genre_x, genreLabel) to {
                    val names = listOf("") + genres
                    AlertDialog.Builder(this).setTitle(getString(R.string.t_genres))
                        .setSingleChoiceItems(names.map { if (it.isEmpty()) getString(R.string.t_all_genres) else UiText.of(it) }.toTypedArray(), names.indexOf(chosen).coerceAtLeast(0)) { dialog, index ->
                            dialog.dismiss(); if (names[index] != chosen) open(nextGenre = names[index])
                        }.setNegativeButton(getString(R.string.t_cancel), null).show()
                },
                getString(R.string.t_search_movies_tv_2) to { search() })
            if (skip > 0) options += getString(R.string.t_previous_page) to {
                catalogPage(type, skip = catalogOffsets[offsets]?.removeLastOrNull() ?: 0, genre = chosen, sort = order)
            }
            AlertDialog.Builder(this).setTitle(if (type == "movie") getString(R.string.t_movies) else getString(R.string.t_tv_shows))
                .setItems(options.map { it.first }.toTypedArray()) { _, index -> options[index].second() }
                .setNegativeButton(getString(R.string.t_cancel), null).show()
        }
        val filterLabel = "$sortLabel · $genreLabel  ▾"
        if (query.isBlank() && !withFeature) {
            if (DeviceLayout.phone) {
                body.addView(button(getString(R.string.t_search_movies_tv)) { search() }, margin(-1, 42, bottom = 10))
                phoneTabs(sorts.map { (key, label) -> (if (key == order) "●  $label" else label) to { open(nextSort = key) } })
            } else {
                val actions = horizontalRow()
                actions.addView(button(getString(R.string.t_search_movies_tv_2)) { search() }, margin(190, 38, right = 16))
                sorts.forEach { (key, label) -> actions.addView(chip(label, key == order) { open(nextSort = key) }, margin(-2, 38, right = 8)) }
            }
            val genreRow = horizontalRow()
            genreRow.addView(chip(getString(R.string.t_all_genres), chosen.isEmpty()) { open(nextGenre = "") }.apply { tag = "genre:" }, margin(-2, 36, right = 8))
            genres.forEach { name -> genreRow.addView(chip(UiText.of(name), name == chosen) { open(nextGenre = name) }.apply { tag = "genre:$name" }, margin(-2, 36, right = 8)) }
            if (skip > 0) body.addView(button(getString(R.string.t_previous_page)) {
                catalogPage(type, skip = catalogOffsets[offsets]?.removeLastOrNull() ?: 0, genre = chosen, sort = order)
            }, margin(140, 38, top = 6))
        } else if (!withFeature) horizontalRow().addView(button(getString(R.string.t_search_movies_tv_2)) { search() }, margin(190, 38, right = 8))
        val seen = mutableSetOf<String>()
        // The next pages load below as the grid is scrolled (see autoMore), each under the last.
        fun load(from: Int, pressed: Boolean = false) = read(id, {
            when {
                query.isNotBlank() -> catalog.search(query, type)
                tmdb -> TmdbCatalog(this, tmdbKey, tmdbRegion()).discover(type, chosen, order, from + 1)
                // Queued Up down: this year's Cinemeta releases, narrowed to the genre by each title's own genres.
                order == SORT_NEWEST -> QueuedUpCatalog(this).newest(type, chosen, from) ?: if (from > 0) emptyList() else
                    catalog.newReleases(type).filter { chosen.isEmpty() || it.genres.any { genre -> genre.equals(chosen, true) } }
                chosen.isEmpty() && order == CatalogApi.SORT_POPULAR -> catalog.popular(type, from)
                else -> catalog.discover(type, chosen, order, from)
            }
        }) { loaded ->
            val items = loaded.filter { seen.add(it.type + it.imdbId) }
            if (from != skip) {
                // A later page: its titles below the others, and on again unless it brought nothing new.
                val before = body.childCount
                if (items.isNotEmpty()) mediaGrid(items)
                if (pressed) (body.getChildAt(before) as? ViewGroup)?.getChildAt(0)?.takeIf { DeviceLayout.tv }?.requestFocus()
                if (items.isNotEmpty()) catalogMore(if (tmdb) from + 1 else from + loaded.size, ::load)
                return@read
            }
            if (items.isEmpty()) {
                // No titles, so no feature to hold the filter: a plain button keeps another genre one press away.
                if (withFeature) body.addView(button(filterLabel) { filters() }, margin(-2, 40, top = 60))
                body.addView(text(getString(R.string.t_nothing_here_yet_try_another_genre), 14, muted), margin(-1, -2, top = 20))
            }
            if (withFeature && items.isNotEmpty() && featureHero() == null) {
                // The phone has no focus to follow, so its feature turns through the first titles as Home's does.
                streamingHero(items.first(), true, if (DeviceLayout.phone) items.take(10) else emptyList(), compact = true, at = 0,
                    extra = filterLabel to { filters() })
                featureShown = items.first()
            }
            mediaGrid(items)
            if (query.isBlank() && items.isNotEmpty()) catalogMore(if (tmdb) skip + 1 else skip + loaded.size, ::load)
        }
        load(skip)
    }

    /** The "More titles" button under a grid that loads on by itself (see [autoMore]); [load] gets the next offset. */
    private fun catalogMore(next: Int, load: (Int, Boolean) -> Unit) {
        body.addView(button(getString(R.string.t_more_titles)) {}.apply {
            tag = "catalog-more"
            setOnClickListener { val focused = isFocused; body.removeView(this); load(next, focused) }
            autoMore(this)
        }, margin(180, 42, top = 20))
    }

    /** TV search: the full search page. Phones keep the search overlay (the on-screen keyboard needs the room). */
    private fun search(initialQuery: String = "") {
        if (DeviceLayout.tv) navigate { searchPage(initialQuery) } else searchOverlay(initialQuery)
    }

    /** The search page's Usenet chip is on: the typed name goes to the indexers instead of the catalogs (this session). */
    private var searchUsenet = false
    /** The search page's ✨ AI chip is on: the typed words go to the viewer's own AI, which names titles (this session). */
    private var searchAi = false

    /** What the search page's grid showed for each category this session, so moving through the list is instant. */
    private val searchBrowseCache = HashMap<String, List<MediaItemData>>()
    /** Anime shown as features ("kitsu:<id>" → its Kitsu title): trailer, score and where Play / More info go. */
    private val animeFeatures = HashMap<String, AnimeTitle>()

    /**
     * TV search page: a round mic and a wide field along the top, recent searches as chips beneath, a list of
     * categories on the left (popular movies and shows, then each genre) and a poster grid on the right. Moving
     * through the list shows that category; typing switches the grid to live results after a short pause, and the
     * keyboard's Search opens the full results page.
     */
    private fun searchPage(initialQuery: String = "", initialCategory: Int = 0) {
        current = { searchPage(initialQuery, initialCategory) }
        destination = "search"; refreshNavigation()
        val id = page("")
        body.setPadding(0, systemTop + dp(22), 0, 0)
        val history = SearchHistory(this)
        data class Category(val key: String, val label: String, val load: () -> List<MediaItemData>)
        val categories = listOf(
            Category("popular:movie", getString(R.string.t_popular_movies)) { catalog.popular("movie") },
            Category("popular:series", getString(R.string.t_popular_shows)) { catalog.popular("series") },
        ) + CatalogApi.discoverGenres("movie").map { genre ->
            Category("genre:movie:$genre", getString(R.string.sp_genre_movies, UiText.of(genre))) { catalog.discover("movie", genre, CatalogApi.SORT_POPULAR) }
        }
        var selected = initialCategory.coerceIn(0, categories.lastIndex)

        // Top bar: mic, then the field across the rest of the width.
        val top = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false }
        val mic = FrameLayout(this).apply {
            isFocusable = true; isClickable = true; contentDescription = getString(R.string.t_voice_search)
            background = rounded(withAlpha(Color.WHITE, 34), 28, withAlpha(Color.WHITE, 200))
            setOnClickListener { voiceSearch() }
            setOnFocusChangeListener { view, focused ->
                view.background = rounded(if (focused) Color.WHITE else withAlpha(Color.WHITE, 34), 28, withAlpha(Color.WHITE, 200))
                (view as FrameLayout).removeAllViews()
                view.addView(NavigationIconView(this@MainActivity, "mic", if (focused) Color.BLACK else ink), FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            }
            addView(NavigationIconView(this@MainActivity, "mic", ink), FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
        }
        top.addView(mic, margin(46, 46, right = 12))
        val input = TvEditText(this).apply {
            hint = getString(R.string.sp_hint); setText(initialQuery); setSelection(text.length); setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(17).toFloat()); setTextColor(ink); setHintTextColor(muted)
            setPadding(dp(16), 0, dp(16), 0); includeFontPadding = false; showSoftInputOnFocus = false
            background = rounded(withAlpha(Color.WHITE, 14), 12, withAlpha(Color.WHITE, 60))
        }
        input.setOnFocusChangeListener { view, focused ->
            view.background = rounded(withAlpha(Color.WHITE, if (focused) 30 else 14), 12, if (focused) Color.WHITE else withAlpha(Color.WHITE, 60))
        }
        top.addView(input, LinearLayout.LayoutParams(0, dp(46), 1f))
        // Two chips after the field: Titles (the catalogs, as before) or Usenet (the typed name straight to the indexers
        // and Easynews, for things no catalog lists, like sports events). The choice stays for this session.
        val usenetReady = UsenetSearch.canSearchByName(store)
        if (!usenetReady) searchUsenet = false
        // A third chip, ✨ AI, when the viewer has set up their own AI key: the words describe a title instead of naming it.
        val aiReady = aiSetup() != null
        if (!aiReady) searchAi = false
        var runUsenet: () -> Unit = {}
        var runAi: () -> Unit = {}
        var refreshLive: () -> Unit = {}
        if (usenetReady || aiReady) {
            val titlesChip = button("") {}
            val usenetChip = if (usenetReady) button("") {} else null
            val aiChip = if (aiReady) button("") {} else null
            fun paintModes() {
                titlesChip.text = (if (searchUsenet || searchAi) "" else "✓ ") + getString(R.string.uns_titles)
                usenetChip?.text = (if (searchUsenet) "✓ " else "") + getString(R.string.uns_button)
                aiChip?.text = (if (searchAi) "✓ " else "") + getString(R.string.ai_chip)
            }
            titlesChip.setOnClickListener { if (searchUsenet || searchAi) { searchUsenet = false; searchAi = false; paintModes(); refreshLive() } }
            usenetChip?.setOnClickListener {
                if (!searchUsenet) { searchUsenet = true; searchAi = false; paintModes(); refreshLive() }
                runUsenet()
            }
            aiChip?.setOnClickListener {
                if (!searchAi) { searchAi = true; searchUsenet = false; paintModes(); refreshLive() }
                runAi()
            }
            paintModes()
            listOfNotNull(titlesChip, usenetChip, aiChip).forEach { chip ->
                chip.gravity = Gravity.CENTER; chip.setPadding(dp(18), 0, dp(18), 0); chip.maxLines = 1
                top.addView(chip, LinearLayout.LayoutParams(-2, dp(46)).apply { leftMargin = dp(10) })
            }
        }
        body.addView(top, margin(-1, -2))

        // Recent searches: OK runs one again, hold forgets it, ✕ clears them all.
        val chipsHost = FrameLayout(this)
        body.addView(chipsHost, margin(-1, -2, top = 12))

        // Categories on the left, the grid on the right, each scrolling on its own under the fixed top.
        // Clipping stays on here: a parent's clipChildren also decides whether each child clips its own content, so
        // switching it off let the scrolled category list draw over the top bar and chips.
        val split = LinearLayout(this)
        // Both columns clip to their own area: scrolled away, the list and grid slide under the top bar, never over it.
        val listScroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; isFocusable = false }
        val list = column().apply { setPadding(0, dp(4), dp(6), dp(40)) }
        listScroll.addView(list)
        split.addView(listScroll, margin(SEARCH_LIST_DP, -1, right = 16))
        // TvScrollView scrolls until the whole focused card, its focus growth and a small gap are on screen: a plain
        // ScrollView stopped with the last row touching the edge, so its outline was cut off.
        val gridScroll = TvScrollView(this) { true }.apply { isVerticalScrollBarEnabled = false; isFocusable = false; setPadding(dp(10), dp(10), dp(10), dp(40)); clipToPadding = false
            // The focused card grows into the padding: clipping its children cut the first column's and first row's card
            // (and outline) at the grid's own edge. The split still clips the whole column under the top bar.
            clipChildren = false }
        val grid = column().apply { clipChildren = false }
        gridScroll.addView(grid)
        split.addView(gridScroll, LinearLayout.LayoutParams(0, -1, 1f))
        val splitHeight = resources.displayMetrics.heightPixels - systemTop - dp(22 + 46 + 12 + 40 + 14)
        body.addView(split, LinearLayout.LayoutParams(-1, splitHeight).apply { topMargin = dp(14) })

        // The grid's own side padding (10 + 10) comes off too, or the fifth column ran past the right edge.
        val gridWidth = DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2 - SEARCH_LIST_DP - 16 - 20 - 4
        val columns = 5
        val cardWidth = (gridWidth - (columns - 1) * theme.layout.cardGapDp) / columns
        fun showGrid(items: List<MediaItemData>, captions: Boolean, empty: String) {
            grid.removeAllViews(); gridScroll.scrollTo(0, 0)
            if (items.isEmpty()) { grid.addView(text(empty, 14, muted), margin(-1, -2, top = 8)); return }
            items.chunked(columns).forEach { chunk ->
                val row = LinearLayout(this).apply { clipChildren = false }
                grid.addView(row, margin(-1, -2, bottom = 14))
                chunk.forEach { item ->
                    // Plain posters: a caption would sit on top of a poster service's own title and ratings bar.
                    val view = card(item)
                    row.addView(view, margin(cardWidth, cardWidth * 3 / 2, right = theme.layout.cardGapDp))
                }
            }
        }
        fun loading() { grid.removeAllViews(); grid.addView(text(getString(R.string.t_loading), 14, muted), margin(-1, -2, top = 8)) }

        val rows = mutableListOf<TextView>()
        var browseFor = ""
        fun browse(index: Int) {
            val category = categories[index]
            browseFor = category.key
            searchBrowseCache[category.key]?.let { showGrid(it, false, getString(R.string.t_no_titles_found_try_a_different)); return }
            loading()
            worker.execute {
                val found = runCatching { category.load() }
                runOnUiThread {
                    if (id != generation || browseFor != category.key || input.text.toString().isNotBlank()) return@runOnUiThread
                    found.onSuccess { searchBrowseCache[category.key] = it; showGrid(it, false, getString(R.string.t_no_titles_found_try_a_different)) }
                        .onFailure { grid.removeAllViews(); grid.addView(text(getString(R.string.sp_load_failed), 14, muted), margin(-1, -2, top = 8)) }
                }
            }
        }
        fun paintRows() = rows.forEachIndexed { index, row ->
            val focused = row.isFocused
            row.background = when { focused -> rounded(Color.WHITE, 26); index == selected -> rounded(withAlpha(Color.BLACK, 120), 26); else -> null }
            row.setTextColor(if (focused) Color.BLACK else if (index == selected) Color.WHITE else ink)
        }
        val pick = Runnable { browse(selected) }
        categories.forEachIndexed { index, category ->
            val row = text(category.label, 16, ink, false).apply {
                isFocusable = true; isClickable = true; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                setOnFocusChangeListener { _, focused ->
                    if (focused && selected != index) {
                        // Moving through the list shows each category after a short pause, so held ▼ doesn't load every one.
                        selected = index
                        current = { searchPage(input.text.toString(), index) }
                        if (input.text.toString().isBlank()) { list.removeCallbacks(pick); list.postDelayed(pick, 260) }
                    }
                    paintRows()
                }
                setOnClickListener {
                    if (input.text.toString().isNotBlank()) input.setText("")
                    list.removeCallbacks(pick); browse(index)
                    (grid.getChildAt(0) as? ViewGroup)?.getChildAt(0)?.takeIf { it.isFocusable }?.requestFocus()
                }
            }
            rows += row
            list.addView(row, margin(-1, 40, bottom = 4))
        }
        paintRows()

        // While typing, the chips complete the search: matching past searches, then titles from the live results.
        var completions: List<String> = emptyList()
        fun renderChips() {
            chipsHost.removeAllViews()
            val typed = input.text.toString().trim()
            val past = history.matching(typed, if (typed.isBlank()) 10 else 4)
            val titles = if (typed.isBlank()) emptyList() else completions.filter { title -> past.none { it.equals(title, true) } }
            if (past.isEmpty() && titles.isEmpty()) return
            val strip = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; setPadding(dp(2), dp(2), dp(2), dp(2)) }
            titles.forEach { title ->
                strip.addView(button(title.take(40)) { input.setText(title); input.setSelection(input.text.length) }.apply {
                    gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); maxLines = 1
                }, LinearLayout.LayoutParams(-2, dp(36)).apply { rightMargin = dp(8) })
            }
            past.forEach { query ->
                strip.addView(button(query.take(40)) { input.setText(query); input.setSelection(query.length) }.apply {
                    gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); maxLines = 1
                    contentDescription = getString(R.string.sh_run_or_remove, query)
                    setOnLongClickListener { history.remove(query); renderChips(); true }
                }, LinearLayout.LayoutParams(-2, dp(36)).apply { rightMargin = dp(8) })
            }
            if (typed.isBlank()) strip.addView(button("✕") { confirm(getString(R.string.sh_clear_all_confirm)) { history.clear(); renderChips() } }.apply {
                gravity = Gravity.CENTER; contentDescription = getString(R.string.sh_clear_all)
            }, LinearLayout.LayoutParams(dp(36), dp(36)))
            chipsHost.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; isFocusable = false; addView(strip) })
        }
        renderChips()

        // Typing: live results replace the category after a short pause; an empty field brings the category back.
        var liveFor = ""
        val live = Runnable {
            val typed = input.text.toString().trim()
            // No live AI requests while typing: each costs the viewer a call, so AI runs only on Search or the chip.
            if (typed.length < 2 || searchUsenet || searchAi) { liveFor = ""; completions = emptyList(); renderChips(); browse(selected); return@Runnable }
            liveFor = typed
            loading()
            worker.execute {
                val found = runCatching { catalog.searchAll(typed).items }
                runOnUiThread {
                    if (id != generation || liveFor != typed || input.text.toString().trim() != typed) return@runOnUiThread
                    found.onSuccess { items ->
                        completions = items.map { it.title }.filter { it.isNotBlank() }.distinctBy { it.lowercase() }.take(6)
                        renderChips(); showGrid(items.take(60), true, getString(R.string.t_no_titles_found_try_a_different))
                    }
                        .onFailure { grid.removeAllViews(); grid.addView(text(getString(R.string.sp_load_failed), 14, muted), margin(-1, -2, top = 8)) }
                }
            }
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                current = { searchPage(input.text.toString(), selected) }
                renderChips()
                input.removeCallbacks(live); input.postDelayed(live, 450)
            }
        })
        fun submit() {
            val query = input.text.toString().trim().take(200)
            if (query.isEmpty()) return
            hideKeyboard(input)
            if (searchAi) navigate { aiSearchResults(query) }
            else if (searchUsenet) navigate { usenetNameSearch(query) } else navigate { searchResults(query) }
        }
        runUsenet = {
            val query = input.text.toString().trim().take(200)
            if (query.isEmpty()) input.requestFocus() else { hideKeyboard(input); navigate { usenetNameSearch(query) } }
        }
        runAi = {
            val query = input.text.toString().trim().take(dev.pov.tv.data.AiSearch.MAX_QUERY)
            if (query.isEmpty()) { toast(getString(R.string.ai_type_first)); input.requestFocus() }
            else { hideKeyboard(input); navigate { aiSearchResults(query) } }
        }
        refreshLive = { input.removeCallbacks(live); input.post(live) }
        input.onBack = { hideKeyboard(input) }
        input.setOnEditorActionListener { _, action, event ->
            if (action in setOf(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH, android.view.inputmethod.EditorInfo.IME_ACTION_DONE, android.view.inputmethod.EditorInfo.IME_ACTION_GO)) { submit(); true }
            else if (event?.keyCode in setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) { if (event?.action == KeyEvent.ACTION_UP) submit(); true }
            else false
        }
        input.setOnKeyListener { _, key, event ->
            // The field starts selected with the keyboard closed; OK opens it.
            if (key == KeyEvent.KEYCODE_DPAD_CENTER) {
                if (event.action == KeyEvent.ACTION_UP) (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(input, 0)
                return@setOnKeyListener true
            }
            false
        }

        if (initialQuery.trim().length >= 2) input.post(live) else browse(selected)
        wantsContentFocus = false
        body.post {
            if (id != generation) return@post
            val restore = pendingFocus
            if (restore != null && focusController.restore(restore)) pendingFocus = null
            else { pendingFocus = null; input.requestFocus() }
        }
    }

    private fun searchOverlay(initialQuery: String = "") {
        // A full-screen search overlay: one large field, then Search, Voice search and Cancel.
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        val input = TvEditText(this).apply {
            hint = getString(R.string.t_movie_or_tv_show); setText(initialQuery); setSelection(text.length); setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(18).toFloat()); setTextColor(ink); setHintTextColor(muted)
            background = null; setPadding(dp(10), 0, dp(10), 0); includeFontPadding = false
        }
        fun submit() {
            val query = input.text.toString().trim().take(200)
            if (query.isEmpty()) return
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(input.windowToken, 0)
            dialog.dismiss()
            when {
                searchAi && aiSetup() != null -> navigate { aiSearchResults(query.take(dev.pov.tv.data.AiSearch.MAX_QUERY)) }
                searchUsenet && UsenetSearch.canSearchByName(store) -> navigate { usenetNameSearch(query) }
                else -> navigate { searchResults(query) }
            }
        }
        val root = FrameLayout(this).apply { setBackgroundColor(withAlpha(bg, 242)) }
        val card = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        card.addView(text(getString(R.string.t_search), 30, ink, true), margin(-2, -2))
        card.addView(text(getString(R.string.t_find_movies_and_tv_shows_by), 13, muted), margin(-2, -2, top = 6, bottom = 22))
        val field = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(12), 0)
            background = rounded(withAlpha(Color.WHITE, 26), 28, withAlpha(Color.WHITE, 40))
        }
        field.addView(NavigationIconView(this, "search", ink), margin(22, 22))
        field.addView(input, LinearLayout.LayoutParams(0, -1, 1f))
        input.setOnFocusChangeListener { _, focused ->
            field.background = rounded(withAlpha(Color.WHITE, if (focused) 38 else 26), 28, if (focused) Color.WHITE else withAlpha(Color.WHITE, 40))
        }
        card.addView(field, margin(-1, 56))
        // What to search (Titles · Usenet · ✨ AI, each only when set up) on one row, and Search · Voice · Cancel on the
        // next, every button sharing the row's width: one long row of fixed widths ran off both sides of a phone.
        val usenetReady = UsenetSearch.canSearchByName(store)
        val aiReady = aiSetup() != null
        if (!usenetReady) searchUsenet = false
        if (!aiReady) searchAi = false
        val gap = if (DeviceLayout.phone) 8 else 12
        if (usenetReady || aiReady) {
            val modes = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            val titlesChip = button("") {}
            val usenetChip = if (usenetReady) button("") {} else null
            val aiChip = if (aiReady) button("") {} else null
            fun paintModes() {
                titlesChip.text = (if (searchUsenet || searchAi) "" else "✓ ") + getString(R.string.uns_titles)
                usenetChip?.text = (if (searchUsenet) "✓ " else "") + getString(R.string.uns_button)
                aiChip?.text = (if (searchAi) "✓ " else "") + getString(R.string.ai_chip)
                input.hint = getString(if (searchAi) R.string.ai_hint else R.string.t_movie_or_tv_show)
            }
            titlesChip.setOnClickListener { searchUsenet = false; searchAi = false; paintModes() }
            usenetChip?.setOnClickListener { searchUsenet = true; searchAi = false; paintModes() }
            aiChip?.setOnClickListener { searchAi = true; searchUsenet = false; paintModes() }
            paintModes()
            val chips = listOfNotNull(titlesChip, usenetChip, aiChip)
            chips.forEachIndexed { index, chip ->
                chip.gravity = Gravity.CENTER; chip.maxLines = 1; chip.ellipsize = TextUtils.TruncateAt.END; chip.setPadding(dp(6), 0, dp(6), 0)
                modes.addView(chip, LinearLayout.LayoutParams(0, dp(38), 1f).apply { if (index < chips.lastIndex) rightMargin = dp(gap) })
            }
            card.addView(modes, margin(-1, -2, top = 18))
        }
        val actions = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false }
        val searchAction = primaryButton(getString(R.string.t_search_2)) { submit() }.apply { contentDescription = getString(R.string.t_search) }
        input.onBack = { hideKeyboard(input); searchAction.requestFocus() }
        val voiceAction = button(if (DeviceLayout.phone) getString(R.string.t_voice) else getString(R.string.t_voice_search)) { dialog.dismiss(); voiceSearch() }.apply { tag = "search-voice" }
        val cancelAction = button(getString(R.string.t_cancel)) { dialog.dismiss() }
        listOf(searchAction to 1.3f, voiceAction to 1f, cancelAction to 1f).forEachIndexed { index, (view, weight) ->
            (view as? TextView)?.apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(6), 0, dp(6), 0) }
            actions.addView(view, LinearLayout.LayoutParams(0, dp(44), weight).apply { if (index < 2) rightMargin = dp(gap) })
        }
        card.addView(actions, margin(-1, -2, top = if (usenetReady || aiReady) 10 else 22))
        // Recent searches (tap to run again, hold to forget one, Clear all) and, while typing, suggestions: past
        // searches that match and titles from the catalog.
        val history = SearchHistory(this)
        val recentBox = column()
        card.addView(recentBox, margin(-1, -2, top = 16))
        val titleBox = column()
        card.addView(titleBox, margin(-1, -2))
        fun chipRow(host: LinearLayout, heading: String, chips: List<View>) {
            if (chips.isEmpty()) return
            host.addView(text(heading, 12, muted, true), margin(-2, -2, top = 8, bottom = 4))
            val strip = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; setPadding(dp(2), dp(2), dp(2), dp(2)) }
            chips.forEach { strip.addView(it, LinearLayout.LayoutParams(-2, dp(36)).apply { rightMargin = dp(8) }) }
            host.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; addView(strip) }, margin(-1, -2))
        }
        fun chip(label: String, action: () -> Unit) = button(label.take(40)) { action() }.apply { gravity = Gravity.CENTER; setPadding(dp(14), 0, dp(14), 0); maxLines = 1 }
        fun runPast(query: String) { input.setText(query); submit() }
        fun renderRecent() {
            recentBox.removeAllViews()
            val typed = input.text.toString()
            val past = history.matching(typed, if (typed.isBlank()) 12 else 5)
            val chips = past.map { query -> chip(query) { runPast(query) }.apply {
                contentDescription = getString(R.string.sh_run_or_remove, query)
                setOnLongClickListener { history.remove(query); renderRecent(); true }
            } }
            val heading = if (typed.isBlank()) getString(R.string.sh_recent) else getString(R.string.sh_past_matches)
            chipRow(recentBox, heading, if (chips.isEmpty() || typed.isNotBlank()) chips
                else chips + chip(getString(R.string.sh_clear_all)) { confirm(getString(R.string.sh_clear_all_confirm)) { history.clear(); renderRecent() } })
            if (typed.isBlank() && chips.isNotEmpty()) recentBox.addView(text(getString(R.string.sh_hold_to_remove), 11, muted), margin(-2, -2, top = 4))
        }
        var suggestFor = ""
        val suggest = Runnable {
            val typed = input.text.toString().trim()
            if (typed.length < 2) { titleBox.removeAllViews(); return@Runnable }
            suggestFor = typed
            worker.execute {
                val found = runCatching { catalog.searchAll(typed).items.take(8) }.getOrDefault(emptyList())
                runOnUiThread {
                    if (!dialog.isShowing || suggestFor != typed || input.text.toString().trim() != typed) return@runOnUiThread
                    titleBox.removeAllViews()
                    chipRow(titleBox, getString(R.string.sh_suggestions), found.map { item ->
                        val kind = if (item.type == "movie") getString(R.string.t_movie) else getString(R.string.t_tv_show)
                        chip(listOf(item.title, item.year.take(4)).filter { it.isNotBlank() }.joinToString(" · ") + " · " + kind) {
                            history.add(item.title)
                            hideKeyboard(input); dialog.dismiss(); navigate { details(item) }
                        }
                    })
                }
            }
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                renderRecent()
                input.removeCallbacks(suggest); input.postDelayed(suggest, 450)
            }
        })
        renderRecent()
        if (initialQuery.isNotBlank()) input.postDelayed(suggest, 450)
        if (DeviceLayout.tv) card.addView(text(getString(R.string.t_press_ok_to_type_the_keyboard), 11, muted), margin(-2, -2, top = 18))
        // The phone keeps the field near the top, clear of the on-screen keyboard.
        if (DeviceLayout.phone) root.addView(card, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { topMargin = dp(70); leftMargin = dp(16); rightMargin = dp(16) })
        else root.addView(card, FrameLayout.LayoutParams(dp(560), -2, Gravity.CENTER).apply { bottomMargin = dp(60) })
        dialog.setContentView(root)
        input.setOnEditorActionListener { _, action, event ->
            if (action in setOf(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH, android.view.inputmethod.EditorInfo.IME_ACTION_DONE, android.view.inputmethod.EditorInfo.IME_ACTION_GO)) { submit(); true }
            else if (event?.keyCode in setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                if (event?.action == KeyEvent.ACTION_UP) submit()
                true
            } else false
        }
        input.setOnKeyListener { _, key, event ->
            // TV: the field starts selected with the keyboard closed; OK opens it.
            if (DeviceLayout.tv && key == KeyEvent.KEYCODE_DPAD_CENTER) {
                if (event.action == KeyEvent.ACTION_UP) (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(input, 0)
                return@setOnKeyListener true
            }
            if (key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (event.action == KeyEvent.ACTION_UP) submit()
                true
            } else false
        }
        if (DeviceLayout.phone) dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        else { input.showSoftInputOnFocus = false; dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN) }
        searchDialog = dialog; dialog.show(); input.requestFocus()
    }
    /**
     * Voice search listens in the app with the device's speech service (Google on Android TV), showing a mic
     * and the words as they are heard; the system voice screen is only a fallback when that service is missing.
     */
    private fun voiceSearch() {
        if (android.speech.SpeechRecognizer.isRecognitionAvailable(this)) {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) listen()
            else requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), MIC_REQUEST)
            return
        }
        systemVoiceSearch()
    }

    @Deprecated("Permission result compatibility for Android TV")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        @Suppress("DEPRECATION") super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != MIC_REQUEST) return
        if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) listen()
        else { toast(getString(R.string.t_microphone_access_is_off_using_the)); systemVoiceSearch() }
    }

    private fun listen() {
        val recognizer = android.speech.SpeechRecognizer.createSpeechRecognizer(this)
        val dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        val root = FrameLayout(this).apply { setBackgroundColor(withAlpha(bg, 240)) }
        val column = column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        val micSize = dp(64)
        val micFrame = FrameLayout(this)
        val pulse = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(withAlpha(accent, 70)) } }
        val mic = FrameLayout(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(accent) } }
        mic.addView(MicIconView(this), FrameLayout.LayoutParams(micSize / 2, micSize / 2, Gravity.CENTER))
        micFrame.addView(pulse, FrameLayout.LayoutParams(micSize, micSize, Gravity.CENTER))
        micFrame.addView(mic, FrameLayout.LayoutParams(micSize, micSize, Gravity.CENTER))
        column.addView(micFrame, margin(110, 110))
        val status = text(getString(R.string.t_listening), 15, muted, true)
        val heard = text(getString(R.string.t_say_a_movie_or_show), 30, ink, true).apply { gravity = Gravity.CENTER; maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        column.addView(status, margin(-2, -2, top = 16))
        column.addView(heard, margin(560, -2, top = 12))
        val retry = primaryButton(getString(R.string.t_try_again)) { }.apply { visibility = View.GONE }
        column.addView(retry, margin(170, 40, top = 22))
        root.addView(column, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        dialog.setContentView(root)
        // The pulse follows the speaker's volume.
        val idle = ValueAnimator.ofFloat(1f, 1.18f).apply {
            duration = 900; repeatMode = ValueAnimator.REVERSE; repeatCount = ValueAnimator.INFINITE
            addUpdateListener { pulse.scaleX = it.animatedValue as Float; pulse.scaleY = pulse.scaleX }
        }
        fun start() {
            status.text = getString(R.string.t_listening); heard.text = getString(R.string.t_say_a_movie_or_show); retry.visibility = View.GONE; idle.start()
            recognizer.startListening(Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(android.speech.RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(android.speech.RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName))
        }
        retry.setOnClickListener { start() }
        recognizer.setRecognitionListener(object : android.speech.RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit
            override fun onBeginningOfSpeech() { status.text = getString(R.string.t_listening) }
            override fun onRmsChanged(rmsdB: Float) {
                val level = 1f + (rmsdB.coerceIn(0f, 10f) / 10f) * 0.45f
                idle.pause(); pulse.scaleX = level; pulse.scaleY = level
            }
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() { status.text = getString(R.string.t_searching); idle.resume() }
            override fun onError(error: Int) {
                idle.cancel(); pulse.scaleX = 1f; pulse.scaleY = 1f
                status.text = if (error == android.speech.SpeechRecognizer.ERROR_NO_MATCH || error == android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT) getString(R.string.t_didn_t_catch_that) else getString(R.string.t_voice_search_is_unavailable_right_now)
                heard.text = getString(R.string.t_press_ok_to_try_again); retry.visibility = View.VISIBLE; retry.requestFocus()
            }
            override fun onResults(results: Bundle?) {
                val query = results?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty().take(200)
                if (query.isBlank()) { onError(android.speech.SpeechRecognizer.ERROR_NO_MATCH); return }
                heard.text = query; dialog.dismiss(); navigate { searchResults(query) }
            }
            override fun onPartialResults(partialResults: Bundle?) {
                partialResults?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf(String::isNotBlank)?.let { heard.text = it }
            }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })
        dialog.setOnDismissListener { idle.cancel(); recognizer.cancel(); recognizer.destroy() }
        dialog.show(); start()
    }

    private fun systemVoiceSearch() {
        val intent = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL, android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, getString(R.string.t_search_movies_tv_shows))
        try { @Suppress("DEPRECATION") startActivityForResult(intent, VOICE_REQUEST) }
        catch (_: android.content.ActivityNotFoundException) { toast(getString(R.string.t_voice_search_is_unavailable_on_this)); search() }
    }
    @Deprecated("Activity result compatibility for Android TV")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOICE_REQUEST) {
            val query = data?.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty().take(200)
            if (resultCode == RESULT_OK && query.isNotBlank()) navigate { searchResults(query) } else search()
        } else if (requestCode == ExternalPlayer.REQUEST) {
            // MX Player, Just Player or VLC closed and reported where it stopped.
            ExternalPlayer.returned(this, data)
        } else if (requestCode == PLAYBACK_REQUEST) {
            // A finished title reaches the service's history a few seconds after the player closes.
            if (!publicPreview) window.decorView.postDelayed({ if (!isDestroyed) refreshWatched() }, 8_000)
            val identity = cachedPlayback ?: runCatching { data?.getStringExtra("cached_identity")?.let { PlaybackIdentity.fromJson(org.json.JSONObject(it)) } }.getOrNull()
            cachedPlayback = null; launchingPlayer = false
            StreamChoices.pendingSwitch?.let { (switchIdentity, source, at) ->
                StreamChoices.pendingSwitch = null
                toast(getString(R.string.t_switching_to_x, source.title.lineSequence().first().take(60)))
                switchStream(switchIdentity, source, at)
                return
            }
            if (resultCode == RESULT_FIRST_USER && identity != null) {
                LastPlayedLinks(store).remove(identity); toast(getString(R.string.t_last_stream_unavailable_finding_fresh_sources)); navigate { showSources(identity) }
            }
        }
    }
    private companion object {
        /** Phone Home: trailer states during which the feature doesn't move on by itself. */
        private val PHONE_TRAILER_BUSY = setOf("waiting", "metadata", "loading", "playing")
        /** The pages behind the phone's Browse tab. */
        private val BROWSE_KEYS = setOf("movie", "series", "anime")
        /** Trailers in the phone's Home banner (pinned strip, tap-to-pick posters): off, the user didn't like the strip. */
        private const val PHONE_HOME_TRAILERS = false
        /** Phone Home: the pinned banner strip's height, as a share of the full banner. */
        private const val PHONE_SLIM_BANNER = 0.42f
        private const val QR_DP = 110; const val WARM_BACKDROPS = 6; const val HIDE_UNCACHED = "sources.hide_uncached"; const val BACKDROP_FADE_MS = 220; const val VOICE_REQUEST = 701; const val PLAYBACK_REQUEST = 702; const val MIC_REQUEST = 703; const val FLIX_ROW_LINE = 236; const val FLIX_SHELF_FOOT = 48; const val FEATURE_INTERVAL_MS = 5_000L; const val AUTOPLAY_FIRST = "sources.autoplay_first"; const val AUTOPLAY_MAX_GB = "sources.autoplay_max_gb"; const val AUTOPLAY_MAX_GB_EPISODE = "sources.autoplay_max_gb_episode"; const val AUTOPLAY_MAX_MBPS = "sources.autoplay_max_mbps"; const val AUTOPLAY_LIMIT_ON = "sources.autoplay_limit_on"; const val BACKDROP_WIDTH = 1280; const val CONTINUE_CACHE = "wetrakr.continue_cache"
        const val TMDB_KEY = "tmdb.key"; const val POSTER_QUALITY = "settings.poster_quality"; const val TMDB_REGION = "tmdb.region"
        const val TVDB_KEY = "tvdb.key"; const val TVDB_SHOWS = "tvdb.shows"
        /** "false" keeps the search-and-details add-on saved but switched off. */
        const val METADATA_ON = "metadata.source.on"
        const val IMDB_YELLOW = 0xFFF5C518.toInt()
        /** One Home shelf step up or down. */
        /** Chips and buttons everywhere: fully round ends (a pill) at chip height, softly rounded when taller. */
        const val CHIP_RADIUS = 20
        const val LIVE_CARD_RADIUS = 12
        const val HOME_ROW_SCROLL_MS = 200L; const val ROW_GLIDE_MS = 320L; const val ROW_FLOW_MS = 170L; const val EXPAND_ANIMATED = true; const val SHELF_LOOP_AHEAD = 6; const val KITSU_ITEM = "kitsu:"; const val LIVE_PAGE = 60; const val LIVE_CHIPS_MAX = 12; const val LIVE_FAVOURITES = -2; const val LIVE_CARD_DP = 102; const val LIVE_FAVOURITES_MAX = 100; const val RATING_BADGE = "rating-badge"; const val LIKED_ROW = "liked:"; const val LIKED_ROWS_KEY = "home_rows.liked_lists"; const val SEARCH_LIST_DP = 210
        const val CAST_CARD_WIDTH = 132; const val CAST_PHOTO = 112
        /** Room kept for the cast row while it loads, so the details don't move when it arrives. */
        const val CAST_ROW_HEIGHT = 250
        /** AIOStreams library files loaded per step (its catalog page size). */
        const val AIO_LIBRARY_PAGE = 100
        const val CAST_CARD_WIDTH_PHONE = 108; const val CAST_PHOTO_PHONE = 96; const val CAST_ROW_HEIGHT_PHONE = 210
        /** "round" brings back the 0.3.19 round portraits (sizes below); anything else is the large portraits. */
        const val CAST_STYLE = "ui.cast_style"
        const val ROUND_CAST_WIDTH = 112; const val ROUND_CAST_PHOTO = 92; const val ROUND_CAST_ROW = 202
        const val ROUND_CAST_WIDTH_PHONE = 80; const val ROUND_CAST_PHOTO_PHONE = 62; const val ROUND_CAST_ROW_PHONE = 158
        const val LIBRARY_FIRST = "sources.library_first"
        /** An actor's rows show their 20 most popular titles of each kind; See all shows every one, newest first. */
        const val PERSON_ROW_TITLES = 20
        /** Titles per column on the phone's actor page before See all. */
        const val PERSON_COLUMN_TITLES = 10
        /** Shown once after a restore restarts the app. Never part of a backup (account.* is excluded). */
        const val ACCOUNT_NOTICE = "account.notice"
        /** Longest a cold start waits for the account's backup before going on with this device's settings. */
        const val START_SYNC_MS = 1_500L
        /** Newer settings found this soon after coming back (and before a key press) load at once. */
        const val RESUME_SYNC_MS = 4_000L
        /** A changed setting is backed up this long after the last change (changes in a row go together). */
        const val LIVE_BACKUP_MS = 3_000L
        /** Coming back to the app checks the account for newer settings at most this often. */
        const val RESUME_CHECK_MS = 30_000L
        /** The app's website. Until the site itself exists it forwards to the GitHub page. */
        const val WEBSITE = "https://nabrio.rajput.cc"
        /** Where people reach the developer: forms served by server/backup. */
        const val BUG_PAGE = "https://bug.rajput.cc"
        const val FEATURE_PAGE = "https://feature.rajput.cc"
        const val SETTINGS_SECTION = "settings.section"
        const val HOME_KEEP_MS = 15 * 60_000L
        const val HOME_BACKDROP_SCALE = 0.72f
        const val COMPACT_HERO_HEIGHT = 236
        val EASE_OUT = android.view.animation.DecelerateInterpolator(1.6f)
        const val DETAILS_KEEP_MS = 10 * 60_000L
        /** Bump when the set of Home rows changes, so rows saved under the old set are not shown. */
        // 3: Top 10 charts and Latest Releases (saved shelves from before are not reused).
        const val SHELF_SET_VERSION = "3"
        const val TOP10_MOVIES = "Top 10 Movies"; const val TOP10_SHOWS = "Top 10 Shows"
        const val SORT_NEWEST = "newest"
        const val LATEST_MOVIES = "Latest Releases · Movies"; const val LATEST_SHOWS = "Latest Releases · Shows"
        /** Home row ids (Settings → Home rows order and "See all" paging); never rename, saved orders refer to them. */
        const val ROW_LATEST_MOVIES = "latest:movie"; const val ROW_LATEST_SHOWS = "latest:series"; const val ROW_CINEMAS = "tmdb:now_playing"
        const val ROW_POPULAR_MOVIES = "popular:movie"; const val ROW_POPULAR_SHOWS = "popular:series"
        const val ROW_FEATURED_MOVIES = "featured:movie"; const val ROW_FEATURED_SHOWS = "featured:series"
        const val RESUME_CARD_WIDTH = 300; const val RESUME_CARDS = "home.resume_cards"; const val UP_NEXT_HOME = "home.up_next"
        const val SYNOPSIS_MORE_CHARS = 220; const val CONTINUE_LIMIT = 30
        const val PHONE_INLINE_VALUE = 18; const val BOTTOM_BAR_HEIGHT = 74; const val PILL_BAR_HEIGHT = 58; const val PHONE_BAR_COLOR = 0xFF0B0B0B.toInt()
        /** Where the phone's feature copy starts: over the foot of the 225-unit banner. */
        const val PHONE_COPY_TOP = 150
        /** A landscape screen (car, tablet) starts the feature copy higher, so the shorter banner still frames it. */
        const val PHONE_WIDE_COPY_TOP = 96 }

    private fun searchResults(query: String, filter: String = "all", cached: CatalogApi.SearchResults? = null) {
        current = { searchResults(query, filter, cached) }
        destination = "search"; refreshNavigation()
        if (cached == null && !publicPreview) runCatching { SearchHistory(this).add(query) }
        val id = page(getString(R.string.t_results_for_x, query), getString(R.string.t_movies_and_tv_shows_in_one))
        val actions = horizontalRow()
        for ((value, label) in listOf("all" to getString(R.string.t_all), "movie" to getString(R.string.t_movies), "series" to getString(R.string.t_tv_shows))) {
            actions.addView(button(if (value == filter) "✓ $label" else label) { searchResults(query, value, cached) }, margin(130, 38, right = 8))
        }
        actions.addView(button(getString(R.string.t_new_search)) { search(query) }, margin(150, 38))
        fun render(result: CatalogApi.SearchResults) {
            // Rebind filters to these results so switching categories does not repeat network requests.
            current = { searchResults(query, filter, result) }
            for (index in 0..2) actions.getChildAt(index).setOnClickListener {
                searchResults(query, listOf("all", "movie", "series")[index], result)
            }
            if (result.unavailableTypes.isNotEmpty()) {
                val missing = result.unavailableTypes.joinToString(" and ") { if (it == "movie") getString(R.string.t_movie) else getString(R.string.t_tv_show) }
                body.addView(text(getString(R.string.t_x_results_are_temporarily_unavailable, missing), 13, muted), margin(-1, -2, top = 12))
                body.addView(button(getString(R.string.t_retry_search)) { searchResults(query, filter) }, margin(150, 38))
            }
            mediaGrid(result.items.filter { filter == "all" || it.type == filter }, showType = true)
        }
        if (cached == null) read(id, { catalog.searchAll(query) }, ::render) else { render(cached); focusAfterRender(id) }
    }

    private fun aiSetup(): dev.pov.tv.data.AiSearch.Setup? =
        if (publicPreview || !::store.isInitialized) null else dev.pov.tv.data.AiSearch.load(store::get)

    /** What the AI found for each description this session, so Back or a filter change never pays for a second call. */
    private val aiSearchCache = HashMap<String, List<MediaItemData>>()

    /** The AI names titles for the description; each is looked up in the catalog and kept only when title and year match. */
    private fun aiFind(setup: dev.pov.tv.data.AiSearch.Setup, query: String, shown: List<MediaItemData> = emptyList()): List<MediaItemData> {
        val picks = dev.pov.tv.data.AiSearch().ask(setup, query, shown.map { item -> item.title + item.year.take(4).let { if (it.isEmpty()) "" else " ($it)" } })
        if (picks.isEmpty()) return emptyList()
        val executor = java.util.concurrent.Executors.newFixedThreadPool(6)
        try {
            val futures = picks.map { pick -> executor.submit(java.util.concurrent.Callable {
                runCatching { dev.pov.tv.data.AiSearch.bestMatch(pick, catalog.search(pick.title, pick.type)) }.getOrNull()
            }) }
            return futures.mapNotNull { runCatching { it.get(30, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull() }.distinctBy { it.type to it.imdbId }
        } finally { executor.shutdownNow() }
    }

    private fun aiSearchResults(query: String, filter: String = "all") {
        current = { aiSearchResults(query, filter) }
        destination = "search"; refreshNavigation()
        val setup = aiSetup() ?: run { searchResults(query); return }
        if (!publicPreview) runCatching { SearchHistory(this).add(query) }
        val label = if (setup.provider == dev.pov.tv.data.AiSearch.Provider.CUSTOM) setup.model else setup.provider.label
        val id = page(getString(R.string.ai_results_for, query), getString(R.string.ai_results_sub, label))
        val actions = horizontalRow()
        for ((value, name) in listOf("all" to getString(R.string.t_all), "movie" to getString(R.string.t_movies), "series" to getString(R.string.t_tv_shows))) {
            actions.addView(button(if (value == filter) "✓ $name" else name) { aiSearchResults(query, value) }, margin(130, 38, right = 8))
        }
        actions.addView(button(getString(R.string.t_new_search)) { search(query) }, margin(150, 38))
        fun render(items: List<MediaItemData>) {
            aiSearchCache[query] = items
            var all = items
            fun visible(list: List<MediaItemData>) = list.filter { filter == "all" || it.type == filter }
            // The grid has its own box so More results can rebuild it above the button and focus the first new title.
            val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            body.addView(grid, margin(-1, -2))
            fun fill() {
                grid.removeAllViews()
                val shown = visible(all)
                if (shown.isEmpty()) grid.addView(text(getString(R.string.ai_none), 15, muted), margin(-1, -2, top = 16))
                else mediaGrid(shown, showType = true, host = grid)
            }
            fill()
            if (items.isEmpty()) return
            // More results: one more AI call that is told what is already on screen, so it names new titles.
            lateinit var more: TextView
            var busy = false
            more = button(getString(R.string.ai_more)) {
                if (busy) return@button
                busy = true; more.text = getString(R.string.ai_thinking, label)
                val before = all
                worker.execute {
                    val found = runCatching { aiFind(setup, query, before) }
                    runOnUiThread {
                        if (id != generation) return@runOnUiThread
                        busy = false; more.text = getString(R.string.ai_more)
                        found.onSuccess { extra ->
                            val fresh = extra.filter { new -> before.none { it.type == new.type && it.imdbId == new.imdbId } }
                            if (fresh.isEmpty()) { toast(getString(R.string.ai_no_more)); more.visibility = View.GONE; return@onSuccess }
                            val firstNew = visible(before).size
                            all = before + fresh; aiSearchCache[query] = all
                            fill()
                            // Focus the first new title (or the button when this filter got none), so the place is kept.
                            val tiles = (0 until grid.childCount).mapNotNull { grid.getChildAt(it) as? ViewGroup }
                                .flatMap { row -> (0 until row.childCount).map { row.getChildAt(it) } }
                            (tiles.getOrNull(firstNew) ?: more).requestFocus()
                        }.onFailure { error -> toast((error as? Exception)?.let(::uiErrorMessage)?.takeIf { it.isNotBlank() } ?: getString(R.string.sp_load_failed)) }
                    }
                }
            }
            body.addView(more, margin(220, 42, top = 18, bottom = 30))
        }
        val cached = aiSearchCache[query]
        if (cached != null) { render(cached); focusAfterRender(id) }
        else {
            toast(getString(R.string.ai_thinking, label))
            read(id, { aiFind(setup, query) }, ::render)
        }
    }

    /** Settings → AI search: pick the service, then the key (and for a custom server its address and model). */
    private fun chooseAiSearch() {
        val providers = dev.pov.tv.data.AiSearch.Provider.entries
        val names = providers.map { if (it == dev.pov.tv.data.AiSearch.Provider.CUSTOM) getString(R.string.ai_custom) else it.label }
        val now = dev.pov.tv.data.AiSearch.Provider.of(store.get(dev.pov.tv.data.AiSearch.PROVIDER_KEY))
        AlertDialog.Builder(this).setTitle(getString(R.string.ai_choose))
            .setSingleChoiceItems(names.toTypedArray(), providers.indexOf(now)) { dialog, index ->
                dialog.dismiss()
                val provider = providers[index]
                if (provider == dev.pov.tv.data.AiSearch.Provider.CUSTOM) {
                    inputSetting(getString(R.string.ai_address), getString(R.string.ai_address_hint), store.get(dev.pov.tv.data.AiSearch.ADDRESS_KEY)) { address ->
                        inputSetting(getString(R.string.ai_model), getString(R.string.ai_model_hint, "llama3.1"), store.get(dev.pov.tv.data.AiSearch.MODEL_KEY)) { model ->
                            // The key is optional here (a local server may need none), so an empty field saves too.
                            val input = TvEditText(this).apply { hint = getString(R.string.ai_key_optional); setSingleLine()
                                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
                            AlertDialog.Builder(this).setTitle(getString(R.string.t_x_api_key, getString(R.string.ai_custom))).setView(input)
                                .setPositiveButton(getString(R.string.t_save)) { _, _ ->
                                    saveAiSearch(dev.pov.tv.data.AiSearch.Setup(provider, input.text.toString().trim(), model.trim(), address.trim()))
                                }.setNegativeButton(getString(R.string.t_cancel), null).show().submitOnEnter(input)
                        }
                    }
                } else {
                    inputSetting(getString(R.string.t_x_api_key, provider.label), getString(R.string.t_paste_your_x_api_key, provider.label), "", secret = true) { key ->
                        val models = provider.models
                        val saved = store.get(dev.pov.tv.data.AiSearch.MODEL_KEY).takeIf { now == provider && it in models } ?: provider.defaultModel
                        AlertDialog.Builder(this).setTitle(getString(R.string.ai_model))
                            .setSingleChoiceItems(models.toTypedArray(), models.indexOf(saved)) { modelDialog, modelIndex ->
                                modelDialog.dismiss(); saveAiSearch(dev.pov.tv.data.AiSearch.Setup(provider, key.trim(), models[modelIndex]))
                            }.setNegativeButton(getString(R.string.t_cancel), null).show()
                    }
                }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /** Checks the setup with one real question before saving, so a wrong key or model shows up here, not on the Search page. */
    private fun saveAiSearch(setup: dev.pov.tv.data.AiSearch.Setup) {
        load(generation, { check(dev.pov.tv.data.AiSearch().ask(setup, "Inception").isNotEmpty()) { "The AI answered with no titles." } }) {
            store.putAll(mapOf(dev.pov.tv.data.AiSearch.PROVIDER_KEY to setup.provider.id, dev.pov.tv.data.AiSearch.SECRET_KEY to setup.key,
                dev.pov.tv.data.AiSearch.MODEL_KEY to setup.model, dev.pov.tv.data.AiSearch.ADDRESS_KEY to setup.address))
            aiSearchCache.clear(); toast(getString(R.string.ai_ready)); refreshSettings()
        }
    }

    private fun details(item: MediaItemData) = detailsFor(item, null)
    private fun detailsFor(item: MediaItemData, episode: PlaybackIdentity?) {
        // A title only its add-on knows opens the add-on's own page (its details, episodes and links).
        if (AddonContent.isItem(item.imdbId)) { addonTitlePage(item); return }
        current = { detailsFor(item, episode) }
        fun render(id: Int, result: MediaItemData) {
            body.removeAllViews(); hero(result, false, if (flix && result.type == "series") 3 else 0); mediaActions(result, episode)
            // Shows: on TV the cast sits under the episode row and season tabs; the phone's episodes are a long
            // vertical list, so there the cast comes first.
            // The cast loads first; the keywords and About request (it also carries the credits) waits for it, so the
            // two never download the same credits side by side.
            var startDiscovery: (() -> Unit)? = null
            var castDone = false
            val afterCast = { castDone = true; startDiscovery?.invoke(); Unit }
            if (result.type == "series" && DeviceLayout.phone) { castRow(id, result, afterCast); seasonPicker(result) }
            else { if (result.type == "series") seasonPicker(result); castRow(id, result, afterCast) }
            startDiscovery = detailsDiscovery(id, result)
            if (castDone) startDiscovery()
            if (result.type == "series") { if (flix) body.post { if (id == generation) riseIn() } }
            else if (flix && DeviceLayout.tv) alignToBottom(id, reveal = ::riseIn)
            else if (flix) body.post { if (id == generation) riseIn() }
        }
        // Details fetched while the poster had focus (or opened recently) show at once.
        cachedDetails(item)?.let { result -> val id = page(""); backdropStandIn(item, result); render(id, result); focusAfterRender(id); return }
        // Otherwise the backdrop carries over straight away and the details rise in when they arrive,
        // with no "Loading" page in between.
        val id = page("")
        if (flix) { placeBackdrop(home = false); heroBackdrop.visibility = View.VISIBLE; backdropStandIn(item); image(backdropArt, backdropFor(item), feature = true) }
        load(id, { fetchDetails(item) }, readOnly = true, quiet = flix) { result -> render(id, result) }
    }

    private class CachedDetails(val result: MediaItemData, val at: Long)
    private val detailsCache = LruCache<String, CachedDetails>(60)
    private val detailsInFlight = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val prefetchHandler = Handler(Looper.getMainLooper())
    private fun detailsKey(item: MediaItemData) = "${item.type}:${item.imdbId}"
    private fun cachedDetails(item: MediaItemData): MediaItemData? = synchronized(detailsCache) {
        detailsCache.get(detailsKey(item))?.takeIf { android.os.SystemClock.elapsedRealtime() - it.at < DETAILS_KEEP_MS }?.result
    }
    private fun fetchDetails(item: MediaItemData): MediaItemData = withLocalMetadata(withTvdb(catalog.details(item)), item).also { result ->
        synchronized(detailsCache) { detailsCache.put(detailsKey(item), CachedDetails(result, android.os.SystemClock.elapsedRealtime())) }
    }

    /** The TMDB metadata language for every TMDB request: the saved choice, else the app's own language. */
    private fun applyMetadataLanguage() {
        TmdbCatalog.language = dev.pov.tv.data.MetadataLanguage.resolve(store.get(dev.pov.tv.data.MetadataLanguage.KEY), AppLanguage.tag(this))
    }

    /**
     * With the viewer's TMDB key and a metadata language other than English, the title and description come from
     * TMDB's translation into that language; a title TMDB hasn't translated (or any error) keeps the English text.
     */
    /** Titles whose description is in the metadata language (TMDB translated it). */
    private val translatedTitles: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    private fun withLocalMetadata(result: MediaItemData, shown: MediaItemData? = null): MediaItemData {
        val key = store.get(TMDB_KEY)
        if (publicPreview || key.isBlank() || dev.pov.tv.data.MetadataLanguage.isEnglish(TmdbCatalog.language)) return result
        val found = runCatching { TmdbCatalog(this, key, tmdbRegion()).localized(result.imdbId, result.type) }
        android.util.Log.i("PovMetadata", "${TmdbCatalog.language} ${result.imdbId}: " + found.fold(
            { if (it == null) "no translation" else "translated (title ${it.first.isNotBlank()}, overview ${it.second.isNotBlank()})" },
            { "failed: ${it.javaClass.simpleName}: ${it.message?.take(120)}" }))
        if (found.getOrNull()?.second?.isNotBlank() == true) translatedTitles += result.imdbId
        // No translation found: the text the poster already showed (a TMDB list in this language) is kept over English.
        val (title, overview) = found.getOrNull() ?: (shown?.title.orEmpty() to shown?.description.orEmpty())
        return result.copy(title = title.ifBlank { result.title }, description = overview.ifBlank { result.description })
    }

    /** Settings → Metadata language: TMDB titles, descriptions and lists in another language (Arabic and others). */
    private fun posterServiceLabel(): String {
        val config = PosterServices.active
        val name = PosterServices.ALL.firstOrNull { it.id == config.service }?.name ?: "None"
        return when {
            config.service == PosterServices.NONE -> getString(R.string.ps_none)
            config.service == PosterServices.RPDB && config.key.isBlank() -> getString(R.string.ps_rpdb_free_label)
            else -> name
        }
    }

    /** Settings → Home → Poster service: where every poster in the app comes from (AIOStreams' list, plus BetterPosters). */
    private fun choosePosterService() {
        val services = PosterServices.ALL
        val labels = services.map { service -> when (service.id) {
            PosterServices.NONE -> getString(R.string.ps_none)
            PosterServices.RPDB -> getString(R.string.ps_rpdb_choice)
            PosterServices.BETTERPOSTERS -> getString(R.string.ps_betterposters_choice)
            PosterServices.CUSTOM -> getString(R.string.ps_custom_choice)
            else -> service.name
        } }
        AlertDialog.Builder(this).setTitle(getString(R.string.ps_title))
            .setSingleChoiceItems(labels.toTypedArray(), services.indexOfFirst { it.id == PosterServices.active.service }.coerceAtLeast(0)) { dialog, index ->
                dialog.dismiss()
                val chosen = services[index]
                when (chosen.id) {
                    PosterServices.NONE, PosterServices.BETTERPOSTERS -> savePosterService(chosen.id)
                    else -> editPosterService(chosen)
                }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun savePosterService(id: String, values: Map<String, String> = emptyMap()) {
        store.putAll(values + (PosterServices.SERVICE to id))
        PosterServices.reload(store); retainedHome = null
        toast(getString(R.string.ps_saved, PosterServices.ALL.first { it.id == id }.name))
        refreshSettings()
        // Wide cards show backdrops, which the services don't make: offer poster cards so their posters show on every row.
        if (id != PosterServices.NONE && ThemeSpec.posterSize.isEmpty()) AlertDialog.Builder(this).setTitle(getString(R.string.cs_switch_title))
            .setMessage(getString(R.string.cs_switch_message))
            .setPositiveButton(getString(R.string.cs_switch_yes)) { _, _ -> applyCardShape("medium") }
            .setNegativeButton(getString(R.string.cs_switch_no), null).show()
    }

    private fun cardShapeLabel(size: String = ThemeSpec.posterSize) = when (size) {
        "small" -> getString(R.string.cs_posters_small); "medium" -> getString(R.string.cs_posters_medium)
        "large" -> getString(R.string.cs_posters_large); "expanded" -> getString(R.string.cs_posters_expanded); else -> getString(R.string.cs_wide)
    }

    /** Settings → Home → Card shape: wide backdrops, or poster cards in three sizes (rows, grids, search, library…). */
    private fun chooseCardShape() {
        val choices = listOf("") + ThemeSpec.POSTER_SIZES
        AlertDialog.Builder(this).setTitle(getString(R.string.cs_title))
            .setSingleChoiceItems(choices.map { cardShapeLabel(it) }.toTypedArray(), choices.indexOf(ThemeSpec.posterSize).coerceAtLeast(0)) { dialog, index ->
                dialog.dismiss(); applyCardShape(choices[index])
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /** Saved, then every screen is rebuilt with the new cards (as a language change does). */
    private fun applyCardShape(size: String) {
        if (size == ThemeSpec.posterSize) return
        themePreferences.posterSize = size; ThemeSpec.posterSize = size
        retainedHome = null; recreate()
    }

    /** The key (and the few extras some services take) for a poster service; RPDB can use its free key instead. */
    private fun editPosterService(service: PosterServices.Service) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val custom = service.id == PosterServices.CUSTOM
        val main = if (custom) usenetField(getString(R.string.ps_custom_hint), store.get(PosterServices.CUSTOM_URL), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            else usenetField(if (service.id == PosterServices.RPDB) getString(R.string.ps_key_optional) else getString(R.string.t_api_key), store.get(PosterServices.KEY_PREFIX + service.id), plain)
        content.addView(captioned(main), margin(-1, -2))
        val profile = if (service.id == PosterServices.AIORATINGS) usenetField(getString(R.string.ps_aioratings_profile), store.get(PosterServices.AIORATINGS_PROFILE).ifBlank { "default" }, plain)
            .also { content.addView(captioned(it), margin(-1, -2, top = 4)) } else null
        val server = if (service.id == PosterServices.OPENPOSTERDB) usenetField(getString(R.string.ps_openposterdb_server), store.get(PosterServices.OPENPOSTERDB_URL).ifBlank { PosterServices.DEFAULT_OPENPOSTERDB }, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
            .also { content.addView(captioned(it), margin(-1, -2, top = 4)) } else null
        val status = text(when (service.id) {
            PosterServices.RPDB -> getString(R.string.ps_rpdb_hint, PosterServices.RPDB_FREE_KEY)
            PosterServices.CUSTOM -> getString(R.string.ps_custom_help)
            else -> getString(R.string.ps_key_hint, service.keyHint)
        }, 13, muted)
        val builder = AlertDialog.Builder(this).setTitle(service.name).setView(formWithStatus(content, status))
            .setPositiveButton(getString(R.string.t_save), null).setNegativeButton(getString(R.string.t_cancel), null)
        if (service.id == PosterServices.RPDB) builder.setNeutralButton(getString(R.string.ps_use_free_key), null)
        val dialog = builder.create().apply { window?.setSoftInputMode(formInputMode()) }
        dialog.show()
        main.requestFocus()
        if (service.id == PosterServices.RPDB) dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            dialog.dismiss(); savePosterService(service.id, mapOf(PosterServices.KEY_PREFIX + service.id to ""))
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val typed = main.text.toString().trim()
            val problem = when {
                custom -> PosterServices.customProblem(typed)
                service.needsKey && typed.isBlank() -> getString(R.string.ps_enter_key)
                typed.any { it.isWhitespace() || it == '/' } -> getString(R.string.ps_key_invalid)
                server != null && !PosterServices.validBase(server.text.toString()) -> getString(R.string.ps_server_invalid)
                else -> null
            }
            if (problem != null) { status.text = problem; return@setOnClickListener }
            val values = mutableMapOf<String, String>()
            if (custom) values[PosterServices.CUSTOM_URL] = typed else values[PosterServices.KEY_PREFIX + service.id] = typed
            profile?.let { values[PosterServices.AIORATINGS_PROFILE] = it.text.toString().trim().ifBlank { "default" } }
            server?.let { values[PosterServices.OPENPOSTERDB_URL] = it.text.toString().trim().trimEnd('/') }
            dialog.dismiss(); savePosterService(service.id, values)
        }
    }

    private fun chooseMetadataLanguage() {
        val saved = store.get(dev.pov.tv.data.MetadataLanguage.KEY)
        val choices = listOf("" to getString(R.string.t_same_as_app_language)) + dev.pov.tv.data.MetadataLanguage.CHOICES.map { it.tag to it.name }
        AlertDialog.Builder(this).setTitle(getString(R.string.t_metadata_language))
            .setSingleChoiceItems(choices.map { it.second }.toTypedArray(), choices.indexOfFirst { it.first == saved }.coerceAtLeast(0)) { dialog, index ->
                dialog.dismiss()
                if (choices[index].first == saved) return@setSingleChoiceItems
                store.put(dev.pov.tv.data.MetadataLanguage.KEY, choices[index].first)
                applyMetadataLanguage(); forgetDetails(); discoveryCache.evictAll(); translatedTitles.clear(); refreshSettings()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /**
     * With the viewer's TVDB key (and Use TVDB for shows on), a show's seasons and episodes come from TVDB, usually
     * more complete than Cinemeta's. A still or synopsis TVDB lacks is kept from Cinemeta; a show TVDB doesn't know,
     * or any TVDB error, leaves Cinemeta's list as it was. Call on a worker.
     */
    private fun withTvdb(result: MediaItemData): MediaItemData {
        if (result.type != "series" || publicPreview) return result
        val key = store.get(TVDB_KEY)
        if (key.isBlank() || store.get(TVDB_SHOWS) == "false") return result
        val episodes = runCatching { TvdbApi(this, key).episodes(result.imdbId) }.getOrNull() ?: return result
        val known = result.episodes.associateBy { it.season to it.episode }
        return result.copy(episodes = episodes.map { episode ->
            val old = known[episode.season to episode.episode]
            episode.copy(thumbnail = episode.thumbnail.ifBlank { old?.thumbnail.orEmpty() },
                overview = episode.overview.ifBlank { old?.overview.orEmpty() },
                title = if (episode.title == "Episode ${episode.episode}" && old != null) old.title else episode.title)
        })
    }
    private fun forgetDetails() = synchronized(detailsCache) { detailsCache.evictAll() }

    /** Downloads and shades a details backdrop ahead of time, so the page opens with its picture ready. */
    private fun preloadBackdrop(address: String) {
        if (!flix || !address.startsWith("https://")) return
        val key = "backdrop:$address"
        if (bitmapCache.get(key) != null || !backdropsInFlight.add(key)) return
        featureImages.execute {
            try { fetchBitmap(address, BACKDROP_WIDTH)?.let { shadedBackdrop(it, false) }?.let { bitmapCache.put(key, it) } }
            catch (_: Exception) { /* The page loads it again when opened. */ } finally { backdropsInFlight.remove(key) }
        }
    }
    private val backdropsInFlight = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * Until the sharp backdrop is ready, the card's own picture (already loaded) fills the screen, dimmed,
     * and the backdrop fades in over it; the page never opens on an empty background.
     */
    private fun backdropStandIn(item: MediaItemData, result: MediaItemData = item) {
        if (!flix || bitmapCache.get("backdrop:${backdropFor(result)}") != null) return
        val card = listOf(item.background, backdropFor(item)).filter(String::isNotBlank).map(::thumbnail)
            .firstNotNullOfOrNull { bitmapCache.get(it) }
        backdropArt.animate().cancel(); backdropArt.setTag(R.id.pov_backdrop_key, null)
        // Without this title's own picture, the page opens dark rather than on the previous title's art.
        if (card != null) { backdropArt.setImageBitmap(card); backdropArt.alpha = 0.55f }
        else { backdropArt.setImageDrawable(null); backdropArt.tag = null; backdropArt.alpha = 0f }
    }

    /** A short rest on a poster fetches its details in the background, so opening it is usually instant. */
    private fun prefetchDetails(item: MediaItemData) {
        prefetchHandler.removeCallbacksAndMessages(null)
        if (!item.imdbId.matches(Regex("tt\\d+")) || cachedDetails(item) != null) return
        prefetchHandler.postDelayed({
            val key = detailsKey(item)
            if (cachedDetails(item) != null || !detailsInFlight.add(key)) return@postDelayed
            metadataWorker.execute {
                try { preloadBackdrop(backdropFor(fetchDetails(item))) }
                catch (_: Exception) { /* Opening it fetches again. */ } finally { detailsInFlight.remove(key) }
            }
        }, 300)
    }

    private fun mediaActions(result: MediaItemData, episode: PlaybackIdentity? = null) {
        val identity = PlaybackIdentity(result.imdbId, result.type, result.title)
        val actions = horizontalRow()
        // Flix: one white Play (Resume or the right episode for shows), then compact icon actions.
        fun play(label: String, width: Int, action: () -> Unit) = actions.addView(
            if (flix) primaryButton(label, action) else button(label, action).apply { gravity = Gravity.CENTER }, margin(width, 44, right = 12))
        // Streams sits beside Play: the full link list for picking by hand, never auto-played even with Auto-play on.
        fun streams(target: PlaybackIdentity) = actions.addView(button(getString(R.string.t_streams)) { startOverFor = null; navigate { showSources(target, manual = true) } }
            .apply { gravity = Gravity.CENTER; tag = "details-streams" }, margin(140, 44, right = 12))
        // Start over: shown only when Play would resume; the next link picked for this title plays from 0:00.
        fun startOver(target: PlaybackIdentity) {
            if (!hasResumePoint(target)) return
            actions.addView(button(getString(R.string.t_start_over)) { startOverFor = identityKey(target); navigate { showSources(target) } }
                .apply { gravity = Gravity.CENTER; tag = "details-start-over" }, margin(200, 44, right = 12))
        }
        if (result.type == "movie") {
            val target = savedFor(result)?.identity ?: identity
            play(getString(R.string.t_play), 130) { startOverFor = null; navigate { showSources(target) } }
            streams(target)
            startOver(target)
        }
        if (episode != null) {
            play(getString(R.string.t_play_s_x_e_x, episode.season, episode.episode), 180) { startOverFor = null; navigate { showSources(episode) } }
            streams(episode); startOver(episode)
        }
        else if (flix) playTarget(result)?.let { (target, _) ->
            // On a show page both follow the episode focused in the row below (see episodeFocused).
            episodeTarget = target; episodeActions = actions
            play(getString(R.string.t_play_s_x_e_x, target.season, target.episode), 200) {
                navigate { showSources(episodeTarget ?: target) }
            }
            detailsPlayButton = actions.getChildAt(actions.childCount - 1) as? TextView
            actions.addView(button(getString(R.string.t_streams)) { navigate { showSources(episodeTarget ?: target, manual = true) } }
                .apply { gravity = Gravity.CENTER; tag = "details-streams" }, margin(140, 44, right = 12))
        }
        // The flix details page already shows the full synopsis.
        if (result.description.isNotBlank() && !flix) actions.addView(button(getString(R.string.t_synopsis)) {
            synopsisDialog(result.title, result.description)
        }, margin(110, 44, right = 8))
        val tracker = weTrakrClient()
        if (tracker.connected()) {
            actions.addView(button(getString(R.string.t_manage)) { mediaManagement(result, episode) }.apply {
                gravity = Gravity.CENTER; tag = "details-manage"
            }, margin(150, 44, right = 8))
        }
        if (!publicPreview && store.get(TMDB_KEY).isNotBlank()) actions.addView(button(getString(R.string.t_similar_titles)) {
            navigate { similarTitlesPage(result) }
        }.apply { gravity = Gravity.CENTER; tag = "details-similar" }, margin(170, 44, right = 8))
        if (DeviceLayout.phone) fitActionsToPhone(actions)
    }

    /** One menu preserves the existing tracker actions and confirmations without crowding details. */
    private fun mediaManagement(result: MediaItemData, episode: PlaybackIdentity?) {
        val identity = PlaybackIdentity(result.imdbId, result.type, result.title)
        val tracker = weTrakrClient()
        if (!tracker.connected()) return
        val options = mutableListOf<Pair<String, () -> Unit>>(
            getString(R.string.t_add_to_watchlist) to { load(generation, { tracker.setWatchlist(identity, true) }) { toast(getString(R.string.t_added_to_your_x_watchlist, tracker.name)) } },
            getString(R.string.t_remove_from_watchlist) to { confirm(getString(R.string.t_remove_x_from_your_x_watchlist, result.title, tracker.name)) {
                load(generation, { tracker.setWatchlist(identity, false) }) {
                    removeFromListViews("watchlist:${identity.type}", identity); toast(getString(R.string.t_removed_from_your_x_watchlist, tracker.name))
                }
            } }
        )
        if (result.type == "movie" || episode != null) options += getString(R.string.t_mark_watched) to {
            confirm(getString(R.string.t_mark_x_x_as_watched, result.title, episode?.let { " S${it.season} E${it.episode}" }.orEmpty())) {
                load(generation, { tracker.markWatched(episode ?: identity); mirrorHistory { it.markWatched(episode ?: identity) } }) {
                    hideContinue(identityKey(episode ?: identity)); markedWatched(episode ?: identity); toast(getString(R.string.t_x_history_updated, tracker.name))
                }
            }
        }
        if (tracker.supportsLists) options += getString(R.string.t_remove_from_playlist) to {
                read(generation, { tracker.lists() }) { lists ->
                    if (lists.isEmpty()) toast(getString(R.string.t_no_personal_playlists_on_x, tracker.name)) else AlertDialog.Builder(this).setTitle(getString(R.string.t_choose_your_playlist))
                        .setItems(lists.map { it.second }.toTypedArray()) { _, index ->
                            confirm(getString(R.string.t_remove_x_from_x, result.title, lists[index].second)) {
                                load(generation, { tracker.removeListItem(lists[index].first, identity) }) { removeFromListViews("playlist:${lists[index].first}", identity); toast(getString(R.string.t_removed_from_x, lists[index].second)) }
                            }
                        }.setNegativeButton(getString(R.string.t_cancel), null).show()
                }
        }
        holdMenu(result.title, options)
    }

    /**
     * Phone: the details buttons fit the screen instead of running off its edge. Play and Streams share the first
     * row; the rest (watchlist, watched, playlists) share the rows below, three to a row.
     */
    private fun fitActionsToPhone(actions: LinearLayout) {
        val scroll = actions.parent as? View ?: return
        val host = scroll.parent as? LinearLayout ?: return
        val index = host.indexOfChild(scroll)
        val buttons = (0 until actions.childCount).map(actions::getChildAt)
        actions.removeAllViews()
        val (main, rest) = buttons.partition { view -> (view as? TextView)?.text?.let { it.startsWith("▶") || it.contains(getString(R.string.t_streams_2)) } == true }
        val box = column()
        fun line(views: List<View>) {
            if (views.isEmpty()) return
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            views.forEachIndexed { position, view ->
                (view as? TextView)?.apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER }
                row.addView(view, LinearLayout.LayoutParams(0, dp(44), 1f).apply { if (position < views.lastIndex) rightMargin = dp(8) })
            }
            box.addView(row, margin(-1, -2, bottom = 8))
        }
        line(main); rest.chunked(3).forEach(::line)
        host.removeView(scroll); host.addView(box, index, margin(-1, -2))
    }

    private val castCache = LruCache<String, List<TmdbCatalog.CastMember>>(60)

    /**
     * Up to 7 actors under a title's details, from TMDB (needs the viewer's TMDB key; hidden without one). Loaded after
     * the page shows so it never slows it down. Its room is kept from the start, so it shows on the first screen under
     * the buttons and the details don't move when it arrives; with no cast the room closes.
     */
    private fun castRow(id: Int, result: MediaItemData, then: () -> Unit = {}) {
        val key = if (publicPreview) "" else store.get(TMDB_KEY)
        // Without a TMDB key the row still fills, from TVmaze (shows) and Wikidata (films), with photos where they have them.
        if (publicPreview || !result.imdbId.matches(Regex("tt\\d+")) || result.type !in setOf("movie", "series")) { then(); return }
        val round = roundCast()
        val slot = column().apply { minimumHeight = dp(when {
            round -> if (DeviceLayout.phone) ROUND_CAST_ROW_PHONE else ROUND_CAST_ROW
            else -> if (DeviceLayout.phone) CAST_ROW_HEIGHT_PHONE else CAST_ROW_HEIGHT
        }) }
        body.addView(slot, margin(-1, -2))
        fun show(cast: List<TmdbCatalog.CastMember>) {
            if (id != generation || !slot.isAttachedToWindow) return
            if (cast.isEmpty()) { slot.visibility = View.GONE; return }
            slot.addView(text(getString(R.string.t_cast), theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 10, bottom = 4))
            val row = horizontalRow(slot)
            // The phone shows smaller cards, four and a half at a time, so the row clearly scrolls for more.
            val width = if (round) (if (DeviceLayout.phone) ROUND_CAST_WIDTH_PHONE else ROUND_CAST_WIDTH)
                else if (DeviceLayout.phone) CAST_CARD_WIDTH_PHONE else CAST_CARD_WIDTH
            cast.forEach { member -> row.addView(castCard(member, round), margin(width, -2, right = if (DeviceLayout.phone) 8 else 12)) }
        }
        val cacheKey = detailsKey(result)
        castCache.get(cacheKey)?.let { show(it); then(); return }
        val region = tmdbRegion()
        worker.execute {
            val cast = runCatching { if (key.isBlank()) FreeCast().cast(result.imdbId, result.type) else TmdbCatalog(this, key, region).cast(result.imdbId, result.type) }.getOrNull()
            runOnUiThread { if (isFinishing || isDestroyed) return@runOnUiThread; if (cast != null) castCache.put(cacheKey, cast); show(cast.orEmpty()); then() }
        }
    }

    private fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    private fun roundCast() = store.get(CAST_STYLE) == "round"

    /**
     * Large portrait cards keep faces recognizable on phones and TVs; [round] is the 0.3.19 round portrait with a
     * one-line name (Settings → Home & appearance → Cast cards). Either opens the actor's page.
     */
    /** [photoLoads] collects the portrait download instead of starting it (the crew row loads them when it nears the screen). */
    private fun castCard(member: TmdbCatalog.CastMember, round: Boolean = roundCast(), photoLoads: MutableList<() -> Unit>? = null): View {
        val size = dp(when {
            round -> if (DeviceLayout.phone) ROUND_CAST_PHOTO_PHONE else ROUND_CAST_PHOTO
            else -> if (DeviceLayout.phone) CAST_PHOTO_PHONE else CAST_PHOTO
        })
        val portraitHeight = if (round) size else dp(if (DeviceLayout.phone) 128 else 140)
        val card = LinearLayout(this).apply {
            // Room above the portrait: the focused one grows a little with its white ring, and the row clips at its top.
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, dp(10), 0, dp(4))
            // The grown ring reaches into that padding: draw it there instead of cutting it at the padding's edge.
            clipToPadding = false; clipChildren = false
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; tag = "${if (member.crew) "crew" else "cast"}:${member.personId}"
            contentDescription = if (member.character.isBlank()) member.name else if (member.crew) "${member.name}, ${member.character}" else "${member.name} as ${member.character}"
        }
        val ring = FrameLayout(this).apply { setPadding(dp(3), dp(3), dp(3), dp(3)) }
        val photo = FixedSizeImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = if (round) oval(panel) else rounded(panel, if (DeviceLayout.phone) 8 else 10)
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND; clipToOutline = true
        }
        ring.addView(photo, FrameLayout.LayoutParams(size, portraitHeight))
        if (member.photo.isNotBlank()) { if (photoLoads != null) photoLoads += { image(photo, member.photo) } else image(photo, member.photo) }
        else ring.addView(text(member.name.split(' ').filter(String::isNotBlank).take(2).joinToString("") { it.take(1).uppercase() }, 26, muted, true)
            .apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(size, portraitHeight).apply { gravity = Gravity.CENTER })
        card.addView(ring, LinearLayout.LayoutParams(-2, -2))
        val name = text(member.name, if (round || DeviceLayout.phone) 12 else 14, ink, true).apply {
            gravity = Gravity.CENTER; ellipsize = TextUtils.TruncateAt.END
            if (round) maxLines = 1 else { maxLines = 2; minHeight = dp(if (DeviceLayout.phone) 30 else 34) }
        }
        card.addView(name, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        if (member.character.isNotBlank()) card.addView(text(member.character, if (round || DeviceLayout.phone) 11 else 12, muted).apply {
            gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) })
        card.setOnFocusChangeListener { _, focused ->
            ring.background = if (!focused) null else if (round) oval(Color.WHITE) else rounded(Color.WHITE, if (DeviceLayout.phone) 11 else 13)
            val grow = if (round) 1.06f else 1.04f
            ring.animate().scaleX(if (focused) grow else 1f).scaleY(if (focused) grow else 1f).setDuration(120).start()
        }
        // Free-source people (negative ids) have no TMDB page: their name is searched instead.
        card.setOnClickListener { if (member.personId < 0) navigate { searchResults(member.name) } else navigate { personPage(member) } }
        return card
    }

    private data class TimedDetails<T>(val value: T, val at: Long = android.os.SystemClock.elapsedRealtime())
    private val discoveryCache = LruCache<String, TimedDetails<TmdbCatalog.DetailExtras>>(40)

    /** Optional TMDB discovery alongside the title's existing genres and cast. */
    /** Lays out the genres now; returns the keywords and About fetch for the caller to start once the cast is in. */
    private fun detailsDiscovery(id: Int, item: MediaItemData): () -> Unit {
        val key = if (publicPreview) "" else store.get(TMDB_KEY)
        val host = column().apply { tag = "details-discovery" }
        body.addView(host, margin(-1, -2, bottom = 16))
        val available = if (key.isNotBlank()) TmdbCatalog.discoverGenres(item.type).keys else CatalogApi.discoverGenres(item.type)
        val genres = item.genres.distinct().mapNotNull { genre ->
            val aliases = when (genre.lowercase()) {
                "sci-fi", "science fiction" -> listOf("Science Fiction", "Sci-Fi & Fantasy", "Sci-Fi")
                "fantasy" -> listOf("Fantasy", "Sci-Fi & Fantasy")
                "action", "adventure" -> listOf(genre, "Action & Adventure")
                else -> listOf(genre)
            }
            val filter = aliases.firstNotNullOfOrNull { alias -> available.firstOrNull { it.equals(alias, true) } } ?: return@mapNotNull null
            genre to { navigate { catalogPage(item.type, genre = filter, sort = if (key.isNotBlank()) TmdbCatalog.SORT_POPULAR else CatalogApi.SORT_POPULAR) } }
        }
        if (genres.isNotEmpty()) {
            host.addView(text(getString(R.string.t_genres), theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 8))
            topicChips(host, genres, "genre")
        }
        val topics = column()
        host.addView(topics)
        fun renderExtra(extra: TmdbCatalog.DetailExtras) {
            topics.removeAllViews()
            if (extra.keywords.isNotEmpty()) {
                topics.addView(text(getString(R.string.t_keywords), theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 8))
                topicChips(topics, extra.keywords.map { topic -> topic.name to { navigate { keywordPage(item.type, topic) } } }, "keyword")
            }
            if (extra.crew.isNotEmpty()) {
                topics.addView(text(getString(R.string.t_crew), theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 18, bottom = 6))
                val row = horizontalRow(topics).apply { tag = "details-crew" }
                // Crew portraits wait until the row nears the screen, so they never slow the cast photos above.
                val loads = mutableListOf<() -> Unit>()
                // Same card style as the cast (Settings → Cast & crew cards): large portraits or round.
                val round = roundCast()
                val width = if (round) (if (DeviceLayout.phone) ROUND_CAST_WIDTH_PHONE else ROUND_CAST_WIDTH)
                    else if (DeviceLayout.phone) CAST_CARD_WIDTH_PHONE else CAST_CARD_WIDTH
                extra.crew.forEach { member -> row.addView(castCard(member, round, photoLoads = loads), margin(width, -2, right = if (DeviceLayout.phone) 8 else 12)) }
                loadWhenNear(row, loads)
            }
            if (extra.facts.isNotEmpty()) aboutSection(topics, extra.facts)
        }
        if (key.isBlank() || !item.imdbId.matches(Regex("tt\\d{5,12}"))) return {}
        var started = false
        return start@{
            if (started) return@start
            started = true
            val region = tmdbRegion(); val fullKey = "${key.hashCode()}:$region:${detailsKey(item)}"; val cacheKey = "keywords:$fullKey"
            // A full result cached by the Similar titles page already holds the keywords.
            val cached = (discoveryCache.get(fullKey) ?: discoveryCache.get(cacheKey))
                ?.takeIf { android.os.SystemClock.elapsedRealtime() - it.at < 6 * 60 * 60_000L }
            if (cached != null) renderExtra(cached.value) else worker.execute {
                val extra = runCatching { TmdbCatalog(this, key, region).detailExtras(item.imdbId, item.type, withSimilar = false) }.getOrNull()
                runOnUiThread {
                    if (!isDestroyed && id == generation && host.isAttachedToWindow && extra != null) {
                        discoveryCache.put(cacheKey, TimedDetails(extra)); renderExtra(extra)
                    }
                }
            }
        }
    }

    private val imdbTitleScores = LruCache<String, TimedDetails<ImdbRatings.Score>>(80)
    private val imdbSeasonScores = LruCache<String, TimedDetails<ImdbRatings.SeasonScores>>(60)
    private fun <T> TimedDetails<T>?.fresh(): T? = this?.takeIf { android.os.SystemClock.elapsedRealtime() - it.at < 6 * 60 * 60_000L }?.value
    private val imdbIdPattern = Regex("tt\\d{5,12}")

    /** IMDb's yellow mark, then the score and a muted vote count; hidden until there is a score. */
    private fun imdbChip() = LinearLayout(this).apply {
        tag = "imdb-chip"; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE
        background = rounded(withAlpha(Color.BLACK, 110), 4, withAlpha(IMDB_YELLOW, 150))
        setPadding(dp(2), dp(2), dp(8), dp(2))
        addView(text("IMDb", 11, Color.BLACK, true).apply {
            setPadding(dp(5), dp(1), dp(5), dp(1)); background = rounded(IMDB_YELLOW, 3)
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(7) })
        addView(text("", 13, Color.WHITE, true).apply { tag = "imdb-score" })
        addView(text("", 11, muted).apply { tag = "imdb-votes" }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(6) })
    }

    private fun paintImdb(chip: View, score: String, votes: String) {
        chip.findViewWithTag<TextView>("imdb-score")?.text = score
        chip.findViewWithTag<TextView>("imdb-votes")?.apply { text = votes; visibility = if (votes.isBlank()) View.GONE else View.VISIBLE }
        chip.contentDescription = "IMDb $score" + if (votes.isBlank()) "" else getString(R.string.t_x_votes, votes)
        chip.visibility = if (score.isBlank()) View.GONE else View.VISIBLE
    }

    /** The title's own score: shown now, and again whenever focus is not on an episode that has one. */
    private fun setImdbBase(chip: View, score: String, votes: String) {
        chip.setTag(R.id.pov_imdb_base, score to votes)
        val target = episodeTarget
        val onEpisode = target != null && body.findViewWithTag<View>("episode:${target.imdbId}:${target.season}:${target.episode}")?.hasFocus() == true
        if (!onEpisode || target?.let(::cachedEpisodeScore) == null) paintImdb(chip, score, votes)
    }

    /** On a show page the chip near the title follows the focused episode, as the rest of the header does. */
    private fun paintFocusedImdb(identity: PlaybackIdentity) {
        val chip = body.findViewWithTag<View>("imdb-chip") ?: return
        val episode = cachedEpisodeScore(identity)
        if (episode != null) paintImdb(chip, episode.label, episode.votesLabel)
        else (chip.getTag(R.id.pov_imdb_base) as? Pair<*, *>)?.let { (score, votes) -> paintImdb(chip, score as String, votes as String) }
    }

    private fun cachedEpisodeScore(identity: PlaybackIdentity): ImdbRatings.Score? =
        imdbSeasonScores.get("${identity.imdbId}:${identity.season}").fresh()?.episodes?.get(identity.episode)

    /** A small yellow star and score beside an episode's number; filled in when the season's scores arrive. */
    private fun episodeScoreView(identity: PlaybackIdentity): TextView = text("", 11, IMDB_YELLOW, true).apply {
        tag = "imdb-ep:${identity.imdbId}:${identity.season}:${identity.episode}"
        val score = cachedEpisodeScore(identity)
        if (score != null) { text = "★ ${score.label}"; contentDescription = "IMDb ${score.label}" } else visibility = View.GONE
    }

    private fun loadTitleImdb(item: MediaItemData) {
        if (publicPreview || !item.imdbId.matches(imdbIdPattern)) return
        fun show(score: ImdbRatings.Score) { body.findViewWithTag<View>("imdb-chip")?.let { setImdbBase(it, score.label, score.votesLabel) } }
        imdbTitleScores.get(item.imdbId).fresh()?.let { show(it); return }
        val page = generation
        imdbWorker.execute {
            val score = ImdbRatings().title(item.imdbId)
            runOnUiThread {
                if (isDestroyed || score == null) return@runOnUiThread
                imdbTitleScores.put(item.imdbId, TimedDetails(score))
                if (page == generation) show(score)
            }
        }
    }

    /** One request brings the show's live score and every episode score of [season]. Specials have no IMDb season. */
    private fun loadSeasonImdb(show: MediaItemData, season: Int) {
        if (publicPreview || !show.imdbId.matches(imdbIdPattern)) return
        if (season <= 0) { loadTitleImdb(show); return }
        val key = "${show.imdbId}:$season"
        imdbSeasonScores.get(key).fresh()?.let { applySeasonImdb(show, season, it); return }
        val page = generation
        imdbWorker.execute {
            val scores = ImdbRatings().season(show.imdbId, season)
            runOnUiThread {
                if (isDestroyed || scores == null) return@runOnUiThread
                imdbSeasonScores.put(key, TimedDetails(scores))
                scores.title?.let { imdbTitleScores.put(show.imdbId, TimedDetails(it)) }
                if (page == generation) applySeasonImdb(show, season, scores)
            }
        }
    }

    private fun applySeasonImdb(show: MediaItemData, season: Int, scores: ImdbRatings.SeasonScores) {
        val prefix = "${show.imdbId}:$season:"
        fun visit(view: View) {
            val tag = view.tag as? String
            if (view is TextView && tag?.startsWith("imdb-ep:$prefix") == true) {
                scores.episodes[tag.substringAfterLast(':').toIntOrNull()]?.let {
                    view.text = "★ ${it.label}"; view.contentDescription = "IMDb ${it.label}"; view.visibility = View.VISIBLE
                }
            }
            (view.getTag(R.id.pov_imdb_text) as? Pair<*, *>)?.let { (key, base) ->
                if (view is TextView && key is String && key.startsWith(prefix))
                    scores.episodes[key.substringAfterLast(':').toIntOrNull()]?.let { view.text = "$base  ·  ★ ${it.label}" }
            }
            if (view is TextView && tag?.startsWith("imdb-date:$prefix") == true) {
                scores.airDates[tag.substringAfterLast(':').toIntOrNull()]?.let { date ->
                    view.text = listOf(view.getTag(R.id.pov_episode_number) as? String, EpisodePresentation.shortAirDate(date))
                        .filterNot { it.isNullOrBlank() }.joinToString("  ·  ")
                }
            }
            if (view is ViewGroup) (0 until view.childCount).forEach { visit(view.getChildAt(it)) }
        }
        visit(body)
        val target = episodeTarget; val episode = focusedEpisode
        if (target != null && episode != null && target.imdbId == show.imdbId && target.season == season) paintEpisodeDate(target, episode)
        val chip = body.findViewWithTag<View>("imdb-chip") ?: return
        scores.title?.let { setImdbBase(chip, it.label, it.votesLabel) }
        episodeTarget?.takeIf { it.imdbId == show.imdbId && it.season == season }
            ?.takeIf { body.findViewWithTag<View>("episode:${it.imdbId}:${it.season}:${it.episode}")?.hasFocus() == true }
            ?.let(::paintFocusedImdb)
    }


    /**
     * The page's closing facts (director or creators, dates, runtime, studio, money) in a label-over-value grid,
     * three across on TV and two on the phone. On TV the block takes focus as one quiet target, so Down from the
     * keywords scrolls it into view.
     */
    private fun aboutSection(host: LinearLayout, facts: List<Pair<String, String>>) {
        host.addView(text(getString(R.string.t_about), theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 18, bottom = 6))
        val panel = column().apply {
            tag = "details-about"; setPadding(dp(12), dp(10), dp(12), dp(4))
            if (DeviceLayout.tv) {
                isFocusable = true; isFocusableInTouchMode = true
                contentDescription = facts.joinToString(". ") { "${it.first}: ${it.second}" }
                setOnFocusChangeListener { view, focused ->
                    view.background = if (focused) rounded(withAlpha(Color.WHITE, 14), 10, withAlpha(Color.WHITE, 90)) else null
                }
            }
        }
        val across = if (DeviceLayout.phone) 2 else 3
        facts.chunked(across).forEach { line ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            line.forEach { (label, value) ->
                val cell = column()
                cell.addView(text(label, 12, muted))
                cell.addView(text(value, 14, ink).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 2))
                row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(16) })
            }
            // Keep the last row's cells the same width as the rows above.
            repeat(across - line.size) { row.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f)) }
            panel.addView(row, margin(-1, -2, bottom = 12))
        }
        host.addView(panel, margin(-1, -2, bottom = 8))
    }

    private fun similarTitlesPage(item: MediaItemData, loaded: List<MediaItemData>? = null, nextPage: Int? = 1, tmdbId: Long = 0) {
        current = { similarTitlesPage(item, loaded, nextPage, tmdbId) }
        val id = page(getString(R.string.t_similar_titles_2), getString(R.string.t_related_to_x, item.title))
        val key = store.get(TMDB_KEY); val region = tmdbRegion()
        if (key.isBlank()) { body.addView(text(getString(R.string.t_connect_tmdb_in_settings_to_find), 14, muted)); return }
        val cacheKey = "${key.hashCode()}:$region:${detailsKey(item)}"
        val grid = column(); val controls = column()
        body.addView(grid); body.addView(controls)
        val items = loaded.orEmpty().toMutableList()
        var cursor = nextPage; var knownId = tmdbId
        fun remember() { val snapshot = items.toList(); val page = cursor; val ref = knownId
            current = { similarTitlesPage(item, snapshot, page, ref) }
        }
        fun moreButton() {
            controls.removeAllViews()
            if (cursor == null) {
                controls.addView(text(getString(R.string.t_all_available_similar_titles_loaded), 13, muted), margin(-1, -2, top = 12)); return
            }
            val more = button(getString(R.string.t_more_titles)) {}.apply { tag = "similar-more" }
            controls.addView(more, margin(if (DeviceLayout.phone) -1 else 180, 44, top = 16))
            autoMore(more)
            more.setOnClickListener {
                val start = cursor ?: return@setOnClickListener
                if (!more.isEnabled) return@setOnClickListener
                val pressed = more.isFocused
                more.isEnabled = false; more.text = getString(R.string.t_loading_2)
                val excluded = items.map { it.imdbId }.toSet() + item.imdbId
                val scroll = scroller.scrollY
                worker.execute {
                    val result = runCatching {
                        val api = TmdbCatalog(this, key, region)
                        var page: Int? = start
                        var batch = TmdbCatalog.RelatedPage(emptyList(), page)
                        // Skip a few duplicate-only or unmappable pages without requiring repeated presses.
                        var attempts = 0
                        while (page != null && batch.items.isEmpty() && attempts++ < 3) {
                            batch = api.relatedTitles(item.type, knownId, page, excluded); page = batch.nextPage
                        }
                        batch
                    }
                    runOnUiThread {
                        if (isDestroyed) return@runOnUiThread
                        more.isEnabled = true; more.text = getString(R.string.t_more_titles)
                        if (id != generation || !grid.isAttachedToWindow) return@runOnUiThread
                        result.fold(onSuccess = { batch ->
                            val additions = batch.items.filterNot { it.imdbId in excluded }.distinctBy { it.imdbId }
                            val firstRow = grid.childCount
                            if (additions.isNotEmpty()) { items += additions; mediaGrid(additions, host = grid) }
                            cursor = batch.nextPage; remember(); moreButton()
                            grid.post {
                                if (id != generation) return@post
                                if (DeviceLayout.tv && !pressed) Unit
                                else if (DeviceLayout.tv) {
                                    val row = grid.getChildAt(if (additions.isNotEmpty()) firstRow else grid.childCount - 1) as? ViewGroup
                                    row?.getChildAt(if (additions.isNotEmpty()) 0 else row.childCount - 1)?.requestFocus()
                                    focusController.revealCurrent()
                                } else scroller.scrollTo(0, scroll)
                            }
                        }, onFailure = { toast(getString(R.string.t_could_not_load_more_titles_please)) })
                    }
                }
            }
        }
        fun render(extra: TmdbCatalog.DetailExtras) {
            items.clear(); items += extra.similar.distinctBy { it.imdbId }
            knownId = extra.relatedTmdbId; cursor = if (extra.hasMoreRelated && knownId > 0) 1 else null
            if (items.isEmpty()) grid.addView(text(getString(R.string.t_no_related_titles_are_available_for), 14, muted), margin(-1, -2, top = 16))
            else mediaGrid(items, host = grid)
            remember(); moreButton()
        }
        if (loaded != null) { mediaGrid(items, host = grid); moreButton(); remember(); focusAfterRender(id); return }
        val cached = discoveryCache.get(cacheKey)?.takeIf { android.os.SystemClock.elapsedRealtime() - it.at < 6 * 60 * 60_000L }
        if (cached != null) { render(cached.value); focusAfterRender(id) }
        else read(id, { TmdbCatalog(this, key, region).detailExtras(item.imdbId, item.type) }) { extra ->
            discoveryCache.put(cacheKey, TimedDetails(extra)); render(extra)
        }
    }

    /** Wrap at the actual screen width, with touch-sized chips and normal D-pad focus targets. */
    private fun topicChips(host: LinearLayout, topics: List<Pair<String, () -> Unit>>, kind: String) {
        val width = dp(DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2 - 8)
        var row = LinearLayout(this); var used = 0
        host.addView(row, margin(-1, -2, bottom = 6))
        topics.forEach { (label, action) ->
            val chip = button(if (kind == "genre") UiText.of(label) else label, action).apply {
                tag = "topic:$kind:$label"; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                background = rounded(withAlpha(Color.WHITE, 18), 18, withAlpha(Color.WHITE, 70))
                setOnFocusChangeListener { _, focused ->
                    background = rounded(if (focused) Color.WHITE else withAlpha(Color.WHITE, 18), 18, withAlpha(Color.WHITE, 70))
                    setTextColor(if (focused) Color.BLACK else ink)
                }
            }
            chip.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.AT_MOST), View.MeasureSpec.makeMeasureSpec(dp(44), View.MeasureSpec.EXACTLY))
            val chipWidth = chip.measuredWidth.coerceAtMost(width)
            if (used > 0 && used + chipWidth + dp(8) > width) {
                row = LinearLayout(this); host.addView(row, margin(-1, -2, bottom = 6)); used = 0
            }
            row.addView(chip, LinearLayout.LayoutParams(chipWidth, dp(44)).apply { rightMargin = dp(8) })
            used += chipWidth + dp(8)
        }
    }

    private fun keywordPage(type: String, topic: TmdbCatalog.Topic, number: Int = 1) {
        current = { keywordPage(type, topic, number) }
        val id = page(topic.name, getString(R.string.t_x_with_this_keyword_tmdb, if (type == "movie") L10n.tr(R.string.t_movies, "Movies") else L10n.tr(R.string.t_tv_shows, "TV shows")))
        val key = store.get(TMDB_KEY)
        if (key.isBlank()) { body.addView(text(getString(R.string.t_connect_tmdb_in_settings_to_browse), 14, muted)); return }
        val region = tmdbRegion()
        val seen = mutableSetOf<String>()
        // Later pages load below as the grid is scrolled (see autoMore).
        fun load(page: Int, pressed: Boolean = false): Unit = read(id, { TmdbCatalog(this, key, region).keywordTitles(type, topic.id, page) }) { loaded ->
            val items = loaded.filter { seen.add(it.type + it.imdbId) }
            if (page == number && items.isEmpty()) body.addView(text(if (number == 1) getString(R.string.t_no_titles_found_for_this_keyword) else getString(R.string.t_no_more_titles_found_for_this), 14, muted), margin(-1, -2, top = 16))
            val before = body.childCount
            mediaGrid(items)
            if (pressed) (body.getChildAt(before) as? ViewGroup)?.getChildAt(0)?.takeIf { DeviceLayout.tv }?.requestFocus()
            if (page == number && number > 1) body.addView(button(getString(R.string.t_previous_page)) { keywordPage(type, topic, number - 1) }, margin(180, 44, top = 12))
            if (items.isNotEmpty() && page < 500) catalogMore(page + 1, ::load)
        }
        load(number)
    }

    /** An actor's page: their portrait and name, then a row of their films and a row of their shows. */
    private fun personPage(member: TmdbCatalog.CastMember) {
        current = { personPage(member) }
        val id = page("")
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val size = dp(if (DeviceLayout.phone) 72 else 96)
        val photo = FixedSizeImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; background = oval(panel)
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND; clipToOutline = true
        }
        header.addView(photo, LinearLayout.LayoutParams(size, size))
        if (member.photo.isNotBlank()) image(photo, member.photo)
        val names = column()
        names.addView(text(member.name, if (DeviceLayout.phone) 22 else 28, ink, true))
        names.addView(text(if (member.crew) member.character else getString(R.string.t_movies_and_shows), 13, muted), margin(-1, -2, top = 6))
        header.addView(names, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(18) })
        body.addView(header, margin(-1, -2, bottom = 8))
        val key = if (publicPreview) "" else store.get(TMDB_KEY)
        load(id, { filmography(key, member.personId, PERSON_ROW_TITLES, crew = member.crew) }) { result ->
            if (result.movies.isEmpty() && result.shows.isEmpty()) body.addView(text(getString(R.string.t_tmdb_lists_no_films_or_shows, member.name), 14, muted), margin(-1, -2, top = 12))
            // The rows show the most popular; See all loads the actor's whole list.
            if (flix && DeviceLayout.phone) personColumns(member, result.movies, result.shows)
            else {
                mediaRow(getString(R.string.t_movies), result.movies) { navigate { personGrid(member, "movie") } }
                mediaRow(getString(R.string.t_shows), result.shows) { navigate { personGrid(member, "series") } }
            }
            focusAfterRender(id)
        }
    }

    /**
     * Phone: the actor's movies in the left column and shows in the right, scrolling down with the page, each ending
     * in See all (the full grid). Sideways rows read oddly on a narrow screen.
     */
    private fun personColumns(member: TmdbCatalog.CastMember, movies: List<MediaItemData>, shows: List<MediaItemData>) {
        val width = DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2
        val gap = theme.layout.cardGapDp
        val columnWidth = (width - 6 - gap) / 2
        val cardHeight = columnWidth * 9 / 16
        val columns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; tag = "person-columns" }
        fun addColumn(title: String, type: String, items: List<MediaItemData>, last: Boolean) {
            val host = column()
            host.addView(text(title, theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 6))
            if (items.isEmpty()) host.addView(text(getString(R.string.t_none_listed), 13, muted), margin(-1, -2, top = 4))
            items.take(PERSON_COLUMN_TITLES).forEach { item ->
                host.addView(card(item).apply { tag = "person:$type:${item.imdbId}" }, margin(-1, cardHeight, bottom = gap))
            }
            if (items.isNotEmpty()) host.addView(text(getString(R.string.t_see_all), 13, ink, true).apply {
                gravity = Gravity.CENTER; tag = "person-see-all:$type"; contentDescription = getString(R.string.t_see_all_x, title)
                isFocusable = true; isClickable = true; background = rounded(withAlpha(Color.WHITE, 22), theme.layout.cornerRadiusDp)
                setOnClickListener { navigate { personGrid(member, type) } }
            }.pressable(theme.layout.cornerRadiusDp), margin(-1, 44, top = 2))
            columns.addView(host, LinearLayout.LayoutParams(0, -2, 1f).apply { if (!last) rightMargin = dp(gap) })
        }
        addColumn(getString(R.string.t_movies), "movie", movies, last = false)
        addColumn(getString(R.string.t_shows), "series", shows, last = true)
        body.addView(columns, margin(-1, -2))
    }

    private val filmographyCache = LruCache<String, TmdbCatalog.Filmography>(12)
    /** Call on a worker. Kept per actor so Back and See all don't fetch again. */
    private fun filmography(key: String, personId: Long, limit: Int, byRelease: Boolean = false, crew: Boolean = false): TmdbCatalog.Filmography {
        val cacheKey = "$personId:$limit:$byRelease:$crew"
        filmographyCache.get(cacheKey)?.let { return it }
        return TmdbCatalog(this, key, tmdbRegion()).filmography(personId, limit, byRelease, crew).also { filmographyCache.put(cacheKey, it) }
    }

    /** All of an actor's films (or shows), newest release first. */
    private fun personGrid(member: TmdbCatalog.CastMember, type: String) {
        current = { personGrid(member, type) }
        val id = page("${member.name} · ${if (type == "movie") "Movies" else "Shows"}")
        val key = if (publicPreview) "" else store.get(TMDB_KEY)
        load(id, { filmography(key, member.personId, Int.MAX_VALUE, byRelease = true, crew = member.crew) }) { result ->
            mediaGrid(if (type == "movie") result.movies else result.shows)
            focusAfterRender(id)
        }
    }

    private fun seasonPicker(result: MediaItemData) {
        val seasons = EpisodePresentation.seasons(result.episodes)
        if (seasons.isEmpty()) { body.addView(text(getString(R.string.t_episode_information_is_currently_unavailable), 14, muted), margin(-1, -2, top = 18)); return }
        val selector = button("") { }
        val host = column()
        val tabs = mutableListOf<Pair<Int, TextView>>()
        var shown: Int? = null
        fun render(season: Int) {
            val previous = shown; shown = season
            selectedSeasons[result.imdbId] = season
            val label = if (season == 0) getString(R.string.t_specials_extras) else getString(R.string.t_season_x, season)
            val episodes = result.episodes.filter { it.season == season }.sortedBy { it.episode }
            selector.text = getString(R.string.t_x_x_episodes, label, episodes.size); selector.contentDescription = selector.text; selector.tag = "season:${result.imdbId}"
            host.removeAllViews()
            if (flix) tabs.forEach { (value, tab) -> paintSeasonTab(tab, value == season, tab.hasFocus()) }
            else host.addView(text(label, 18, ink, true), margin(-1, -2, top = 16, bottom = 10))
            // TV: the sideways row of wide cards. Phone: the vertical list (still, title, date, synopsis) suits scrolling.
            if (flix && DeviceLayout.phone) episodes.forEach { episode ->
                host.addView(episodeRow(PlaybackIdentity(result.imdbId, "series", result.title, episode.season, episode.episode), episode, result), margin(-1, -2, bottom = 8))
            }
            else if (flix) host.addView(episodeStrip(result, episodes.map { episode ->
                Triple(PlaybackIdentity(result.imdbId, "series", result.title, episode.season, episode.episode), episode, "S${episode.season} · E${episode.episode}")
            }, episodeTarget), margin(-1, -2))
            else episodes.forEach { episode ->
                val identity = PlaybackIdentity(result.imdbId, "series", result.title, episode.season, episode.episode)
                host.addView(episodeButton(identity, episode.title, episode.released, EpisodePresentation.shortAirDate(airDate(identity, episode))), margin(-1, 62, bottom = 7))
            }
            loadSeasonImdb(result, season)
            // A later season slides in from the right, an earlier one from the left.
            if (flix && previous != null) {
                host.animate().cancel(); host.alpha = 0f; host.translationX = dp(if (season > previous) 36 else -36).toFloat()
                host.animate().alpha(1f).translationX(0f).setDuration(240).setInterpolator(EASE_OUT).start()
            }
            focusAfterRender(generation)
        }
        selector.setOnClickListener {
            val selected = selectedSeasons[result.imdbId]
            AlertDialog.Builder(this).setTitle(getString(R.string.t_choose_a_season)).setSingleChoiceItems(seasons.map { season ->
                if (season == 0) getString(R.string.t_specials_extras) else getString(R.string.t_season_x, season)
            }.toTypedArray(), seasons.indexOf(selected).coerceAtLeast(0)) { dialog, index ->
                dialog.dismiss(); render(seasons[index]); selector.requestFocus()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
        }
        selector.setOnLongClickListener {
            selectedSeasons[result.imdbId]?.let { seasonWatchMenu(result, it) }; true
        }
        if (flix) {
            // The episode row comes first, right under the buttons (no heading, so whole cards fit on the first screen);
            // the seasons sit in a row of tabs beneath it.
            if (DeviceLayout.tv) body.addView(host, margin(-1, -2, top = 14))
            val row = horizontalRow()
            episodeTabs = row.parent as? View ?: row
            seasons.forEach { season ->
                val tab = text(if (season == 0) getString(R.string.t_specials) else getString(R.string.t_season_x, season), 13, ink, true).apply {
                    gravity = Gravity.CENTER; setPadding(dp(18), 0, dp(18), 0); isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
                    tag = "season:${result.imdbId}:$season"; contentDescription = text
                }
                tab.setOnFocusChangeListener { view, focused -> paintSeasonTab(tab, selectedSeasons[result.imdbId] == season, focused)
                    view.animate().scaleX(if (focused) 1.06f else 1f).scaleY(if (focused) 1.06f else 1f).setDuration(120).start() }
                tab.setOnClickListener { if (selectedSeasons[result.imdbId] != season) render(season) }
                tab.setOnLongClickListener { seasonWatchMenu(result, season); true }
                tabs += season to tab
                row.addView(tab, margin(-2, 36, right = 8))
            }
            // On the phone the season tabs sit above the episode list.
            if (DeviceLayout.phone) body.addView(host, margin(-1, -2, top = 8))
        } else { body.addView(selector, margin(370, 44, top = 15)); body.addView(host) }
        // Open on the season of the episode to play next, so the row can land on it; else the season last shown.
        // Coming back to the page (a focus to restore) keeps the season that was being browsed.
        val target = playTarget(result)
        val next = target?.first?.season?.takeIf { it in seasons }
        val start = if (pendingFocus != null) selectedSeasons[result.imdbId] ?: next else next ?: selectedSeasons[result.imdbId]
        render(EpisodePresentation.selectedSeason(result.episodes, start)!!)
        // TV, a show already under way (an episode to resume, or one after the last watched): open with that episode
        // focused, not Play, so OK plays it and Left/Right step through its neighbours.
        val progressed = target != null && (target.second || nextAfterWatched(result) == target.first)
        if (flix && DeviceLayout.tv && progressed && pendingFocus == null) {
            val id = generation
            // Twice posted: after focusAfterRender's own post, which focuses the first button.
            body.post { body.post {
                if (id == generation && !isDestroyed) episodeDownTarget?.takeIf { it.isAttachedToWindow }?.let { if (it.requestFocus()) wantsContentFocus = false }
            } }
        }
    }

    private fun seasonWatchMenu(show: MediaItemData, season: Int) {
        val tracker = weTrakrClient()
        if (!tracker.connected()) { toast(getString(R.string.t_connect_your_tracking_service_in_settings)); return }
        val label = if (season == 0) getString(R.string.t_specials) else getString(R.string.t_season_x, season)
        holdMenu("${show.title} · $label", listOf(getString(R.string.t_mark_season_watched) to {
            val pending = SeasonWatchedSelection.pending(show, season, watched)
            if (pending.isEmpty()) toast(getString(R.string.t_no_unwatched_available_episodes_in_x, label))
            else confirm(getString(R.string.t_mark_x_x_of_x_x, pending.size, if (pending.size == 1) "episode" else "episodes", show.title, label, tracker.name)) {
                val identity = PlaybackIdentity(show.imdbId, "series", show.title)
                load(generation, { tracker.markSeasonWatched(identity, season, pending.map { it.episode }); mirrorHistory { it.markSeasonWatched(identity, season, pending.map { it.episode }) } }) {
                    localWatched += pending; watched = pending.fold(watched) { state, episode -> state.with(episode) }
                    val markers = pending.map(::identityKey).toSet()
                    fun hide(root: View) {
                        if (root.getTag(R.id.pov_continue_identity) in markers) root.visibility = View.GONE
                        if (root is ViewGroup) (0 until root.childCount).forEach { hide(root.getChildAt(it)) }
                    }
                    retainedRoots().forEach(::hide)
                    markers.forEach { remoteProgress.remove(it) }
                    refreshBadges(); scheduleContinueRefresh()
                    toast(getString(R.string.t_x_marked_watched_on_x, label, tracker.name))
                }
            }
        }))
    }

    private var focusedEpisode: EpisodeData? = null

    /** The air date to show: IMDb's original date when this season's scores are in, else Cinemeta's. */
    private fun airDate(identity: PlaybackIdentity, episode: EpisodeData): java.time.LocalDate? =
        imdbSeasonScores.get("${identity.imdbId}:${identity.season}").fresh()?.airDates?.get(identity.episode)
            ?: EpisodePresentation.releaseDate(episode.released)

    /** A quiet line under the focused episode's title in the header: when it aired, or when it airs. */
    private fun paintEpisodeDate(identity: PlaybackIdentity, episode: EpisodeData) {
        val copy = body.findViewWithTag<LinearLayout>("feature-copy") ?: return
        val line = copy.findViewWithTag<TextView>("episode-line") ?: return
        val date = copy.findViewWithTag<TextView>("episode-date") ?: text("", 12, 0xFFD0D0D0.toInt()).apply {
            tag = "episode-date"; maxLines = 1
            setShadowLayer(dp(4).toFloat(), 0f, 0f, 0xB0000000.toInt())
        }.also { copy.addView(it, copy.indexOfChild(line) + 1, margin(-1, -2, top = 3)) }
        date.text = EpisodePresentation.airLine(airDate(identity, episode))
        date.visibility = if (date.text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    /** The episode the show page's Play and Streams buttons act on: the focused one in the episode row. */
    private var episodeTarget: PlaybackIdentity? = null
    /** Down from the show page's buttons lands on [episodeDownTarget] (the next episode), not the nearest card. */
    private var episodeActions: ViewGroup? = null
    private var episodeDownTarget: View? = null
    private var episodeTabs: View? = null

    /**
     * The row scrolls only until a focused card touches its edge; the card then grows and takes its outline, which would
     * be cut off. Keep a gap beside it on either side so the whole card always shows.
     */
    private fun keepCardInRow(card: View) {
        val scroll = card.parent?.parent as? HorizontalScrollView ?: return
        scroll.post {
            if (!card.isAttachedToWindow) return@post
            val gap = dp(24) + (card.width * 0.05f).toInt()
            val right = card.right + gap - scroll.width
            val left = card.left - gap
            when {
                right > scroll.scrollX -> scroll.smoothScrollTo(right, 0)
                left < scroll.scrollX -> scroll.smoothScrollTo(left.coerceAtLeast(0), 0)
            }
        }
    }

    /** With an episode focused, the season tabs beneath the row are scrolled into view too. */
    private fun revealEpisodeTabs() {
        val tabs = episodeTabs?.takeIf { it.isAttachedToWindow } ?: return
        body.post {
            if (!tabs.isAttachedToWindow) return@post
            val rect = android.graphics.Rect(); tabs.getDrawingRect(rect); body.offsetDescendantRectToMyCoords(tabs, rect)
            val needed = body.top + rect.bottom + dp(18) - scroller.height
            if (needed > scroller.scrollY) scroller.smoothScrollTo(0, needed)
        }
    }
    private var detailsPlayButton: TextView? = null

    /**
     * A show's episodes as a sideways row of wide cards (still, title, number). Focusing one updates the page header:
     * its number and title, its synopsis, and the Play / Streams targets. The row opens scrolled to [focusOn].
     */
    private fun episodeStrip(show: MediaItemData, items: List<Triple<PlaybackIdentity, EpisodeData, String>>, focusOn: PlaybackIdentity?): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false; setPadding(dp(12), dp(10), dp(24), dp(12)) }
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; isFocusable = false; clipChildren = false; clipToPadding = false; addView(row) }
        val (width, height) = if (DeviceLayout.phone) 210 to 118 else 250 to 141
        items.forEach { (identity, episode, label) -> row.addView(episodeCard(identity, episode, show, label), margin(width, height, right = 14)) }
        // The next episode to watch (or the first): the row opens on it, the header shows it, and Down lands on it.
        val index = focusOn?.let { target -> items.indexOfFirst { it.first.season == target.season && it.first.episode == target.episode } } ?: -1
        // After the row is laid out (a post can run before that, when every card still sits at 0, leaving episode 1).
        if (index > 0) row.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(view: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                val card = row.getChildAt(index) ?: return
                if (card.width == 0) return
                row.removeOnLayoutChangeListener(this)
                scroll.scrollTo((card.left - dp(12)).coerceAtLeast(0), 0)
            }
        })
        episodeDownTarget = row.getChildAt(index.coerceAtLeast(0))
        items.getOrNull(index.coerceAtLeast(0))?.let { (identity, episode, _) -> body.post { episodeFocused(identity, episode, show, animate = false) } }
        return scroll
    }

    private fun episodeCard(identity: PlaybackIdentity, episode: EpisodeData, show: MediaItemData, label: String): View {
        val future = EpisodePresentation.future(episode.released)
        val frame = FrameLayout(this).apply {
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; clipChildren = false
            tag = "episode:${identity.imdbId}:${identity.season}:${identity.episode}"
            contentDescription = "$label. ${episode.title}" + if (future) getString(R.string.t_not_yet_released) else ""
        }
        val artFrame = FrameLayout(this).apply { background = rounded(panel, 8); clipToOutline = true }
        val art = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        artFrame.addView(art, FrameLayout.LayoutParams(-1, -1))
        image(art, thumbnail(episode.thumbnail.ifBlank { backdropFor(show) }))
        artFrame.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, 0xD9000000.toInt())) }, FrameLayout.LayoutParams(-1, -1))
        val copy = column().apply { setPadding(dp(10), 0, dp(10), dp(8)) }
        copy.addView(text(episode.title.ifBlank { label }, 13, Color.WHITE, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2))
        val labelLine = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        labelLine.addView(text(if (future) getString(R.string.t_x_not_yet_released, label) else label, 11, 0xFFD0D0D0.toInt()))
        if (!future) labelLine.addView(episodeScoreView(identity), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        copy.addView(labelLine, margin(-1, -2, top = 2))
        artFrame.addView(copy, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        frame.addView(artFrame, FrameLayout.LayoutParams(-1, -1))
        // The same watched ✓ as the episode list and posters, in the still's corner.
        watchedBadge("episode", identity.imdbId, identity.season, identity.episode)?.let {
            frame.addView(it, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.TOP or Gravity.END).apply { topMargin = dp(7); rightMargin = dp(7) })
        }
        if (future) artFrame.alpha = 0.55f
        frame.setOnFocusChangeListener { view, focused ->
            val glide = posterGlide(view, radius = 8, scale = 1.05f)
            if (glide != null) glide.focusChanged(view, focused)
            view.animate().scaleX(if (focused) 1.05f else 1f).scaleY(if (focused) 1.05f else 1f).setDuration(130).start()
            if (focused) { episodeFocused(identity, episode, show); revealEpisodeTabs(); keepCardInRow(view) }
        }
        frame.setOnClickListener { if (future) searchUnreleased { navigate { showSources(identity) } } else navigate { showSources(identity) } }
        if (!future) frame.setOnLongClickListener { episodeMenu(identity, "S${identity.season} E${identity.episode}"); true }
        return frame.pressable(8)
    }

    /** The header follows the focused episode: its number and title, its synopsis, and what Play and Streams open. */
    private fun episodeFocused(identity: PlaybackIdentity, episode: EpisodeData, show: MediaItemData, animate: Boolean = true) {
        episodeTarget = identity
        val copy = body.findViewWithTag<LinearLayout>("feature-copy") ?: return
        val description = copy.findViewWithTag<TextView>("feature-description")
        val line = copy.findViewWithTag<TextView>("episode-line") ?: text("", 15, Color.WHITE, true).apply {
            tag = "episode-line"; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(dp(4).toFloat(), 0f, 0f, 0xB0000000.toInt())
        }.also { copy.addView(it, (if (description != null) copy.indexOfChild(description) else copy.childCount), margin(-1, -2, top = 10)) }
        line.text = "S${identity.season} · E${identity.episode}" + if (episode.title.isNotBlank()) "   ${episode.title}" else ""
        focusedEpisode = episode
        paintEpisodeDate(identity, episode)
        // In another metadata language, a show TMDB translated keeps its own description here: the episode synopses
        // (Cinemeta / TVDB) are English only.
        description?.text = if (show.imdbId in translatedTitles && show.description.isNotBlank()) show.description
            else episode.overview.ifBlank { show.description }
        if (animate) listOfNotNull<View>(line, description).forEach { view ->
            view.animate().cancel(); view.alpha = 0.35f; view.animate().alpha(1f).setDuration(140).start()
        }
        detailsPlayButton?.takeIf { it.isAttachedToWindow }?.text = getString(R.string.t_play_s_x_e_x, identity.season, identity.episode)
        paintFocusedImdb(identity)
    }

    private fun paintSeasonTab(tab: TextView, selected: Boolean, focused: Boolean) {
        tab.background = rounded(if (selected) Color.WHITE else withAlpha(Color.WHITE, if (focused) 70 else 24), 18)
        tab.setTextColor(if (selected) Color.BLACK else ink)
        tab.foreground = if (focused) FocusRingDrawable(Color.WHITE, dp(18).toFloat(), true, dp(1).toFloat()) else null
    }

    /** Flix episode list: a still from the episode beside its number, title and air date. */
    private fun episodeRow(identity: PlaybackIdentity, episode: EpisodeData, show: MediaItemData, label: String = "", note: String = ""): View {
        val tracker = weTrakrClient()
        val future = EpisodePresentation.future(episode.released)
        val number = label.ifBlank { if (identity.season == 0) getString(R.string.t_special_x, identity.episode) else getString(R.string.t_episode_x, identity.episode) }
        val detail = if (future) getString(R.string.t_not_yet_released_2) else note.ifBlank { EpisodePresentation.shortAirDate(airDate(identity, episode)) }
        val row = LinearLayout(this).apply {
            gravity = Gravity.TOP; minimumHeight = dp(if (DeviceLayout.phone) 80 else 107); setPadding(dp(6), dp(6), dp(12), dp(6)); background = rounded(withAlpha(Color.WHITE, 14), 6)
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
            tag = "episode:${identity.imdbId}:${identity.season}:${identity.episode}"
            contentDescription = "$number. ${episode.title}. $detail"
        }
        val still = FrameLayout(this).apply { background = rounded(panel, 4); clipToOutline = true }
        val art = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        still.addView(art, FrameLayout.LayoutParams(-1, -1))
        // Stills use the priority pool so they never queue behind the Home page's thumbnails.
        image(art, episode.thumbnail.ifBlank { backdropFor(show) }, feature = true)
        if (future) still.addView(View(this).apply { setBackgroundColor(0x99000000.toInt()) }, FrameLayout.LayoutParams(-1, -1))
        watchedBadge("episode", identity.imdbId, identity.season, identity.episode)?.let {
            still.addView(it, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply { topMargin = dp(5); rightMargin = dp(5) })
        }
        if (DeviceLayout.phone) row.addView(still, LinearLayout.LayoutParams(dp(120), dp(68)))
        else row.addView(still, LinearLayout.LayoutParams(dp(168), dp(95)))
        val copy = column().apply { setPadding(dp(if (DeviceLayout.phone) 10 else 14), dp(2), 0, 0) }
        val numberLine = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        numberLine.addView(text(listOf(number, detail).filter(String::isNotBlank).joinToString("  ·  "), 11, muted, true).apply {
            if (!future && note.isBlank()) { tag = "imdb-date:${identity.imdbId}:${identity.season}:${identity.episode}"; setTag(R.id.pov_episode_number, number) }
        })
        if (!future) numberLine.addView(episodeScoreView(identity), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        copy.addView(numberLine)
        copy.addView(text(episode.title, 15, ink, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 4))
        // Every episode's synopsis is visible in the list, as in a TV guide.
        if (episode.overview.isNotBlank() && !future) copy.addView(text(episode.overview, 12, 0xFFD2D2D2.toInt()).apply {
            maxLines = if (DeviceLayout.phone) 2 else 3; ellipsize = TextUtils.TruncateAt.END; setLineSpacing(dp(2).toFloat(), 1f)
        }, margin(-1, -2, top = 5))
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        row.setOnFocusChangeListener { view, focused ->
            // One highlight glides up and down the episode list instead of each row lighting up on its own.
            listGlide(view)?.focusChanged(view, focused)
            FadeDrawable.foreground(still, if (focused) FocusRingDrawable(Color.WHITE, dp(4).toFloat(), true, dp(1).toFloat()) else null)
        }
        row.setOnClickListener { if (future) searchUnreleased { navigate { showSources(identity) } } else navigate { showSources(identity) } }
        row.pressable(6)
        if (!future) row.setOnLongClickListener { episodeMenu(identity, "S${identity.season} E${identity.episode}"); true }
        return row
    }

    private fun episodeButton(identity: PlaybackIdentity, title: String, released: String, detail: String): View {
        val tracker = weTrakrClient()
        val future = EpisodePresentation.future(released)
        val number = if (identity.season == 0) getString(R.string.t_special_x, identity.episode) else "S${identity.season} · E${identity.episode}"
        val base = "$number   $title\n${if (future) "Not yet released" else detail}"
        return button(base) {
            if (future) searchUnreleased { navigate { showSources(identity) } } else navigate { showSources(identity) }
        }.apply {
            tag = "episode:${identity.imdbId}:${identity.season}:${identity.episode}"
            if (!future) {
                setTag(R.id.pov_imdb_text, "${identity.imdbId}:${identity.season}:${identity.episode}" to base)
                cachedEpisodeScore(identity)?.let { text = "$base  ·  ★ ${it.label}" }
            }
            contentDescription = "$number. $title. ${if (future) "Not yet released" else detail}"
            if (!future) setOnLongClickListener { episodeMenu(identity, number); true }
        }
    }

    /**
     * The link list for [identity]; [manual] (the Streams button) never auto-plays, whatever the Auto-play setting;
     * [autoplayNext] (the player's Next episode) always does, once.
     */
    private fun showSources(identity: PlaybackIdentity, manual: Boolean = false, autoplayNext: Boolean = false) {
        // A live channel or an add-on title: the same list, filled with that add-on's links only.
        addonLinkTargets[identityKey(identity)]?.let { target -> addonSources(identity, target); return }
        current = { showSources(identity, manual) }
        onLinksPage = true; updateCastButton()
        val suffix = if (identity.type == "series") "  ·  S${identity.season} E${identity.episode}" else ""
        val connected = DebridServices.connected(store)
        val order = connected.joinToString(" → ") { DebridServices.name(it) }
        // Without a debrid service, addons can still supply direct links; torrents are left out.
        val artShown = flix && heroBackdrop.visibility == View.VISIBLE
        val id = page(identity.title + suffix, if (connected.isEmpty()) getString(R.string.t_direct_links_only_torrent_sources_need) else getString(R.string.t_cached_source_priority_x, order))
        sourcesBackdrop(identity, keep = artShown)
        // The title's runtime (for each link's estimated bitrate) loads alongside the source search, which takes far
        // longer, so it is ready when the list appears however the sources were opened.
        val title = MediaItemData(identity.imdbId, identity.type, identity.title)
        val details = if (cachedDetails(title) != null) null else metadataWorker.submit(java.util.concurrent.Callable { runCatching { fetchDetails(title) }.getOrNull() })
        val preferences = SourceSearchPreferences(this)
        val chosen = preferences.mode(store.get(AUTOPLAY_FIRST) == "true")
        val search = LinkSearch(identity, id).apply {
            // A manual search never auto-plays; the player's next episode always does, straight away (it counted down already).
            autoplay = when { autoplayNext -> chosen.takeIf { it != SourceSearchPreferences.OFF } ?: SourceSearchPreferences.END; manual -> SourceSearchPreferences.OFF; else -> chosen }
            countdownSeconds = if (autoplayNext) 0 else SourceSearchPreferences.COUNTDOWN_SECONDS
        }
        activeSearch = search
        // The season pack already being watched is on the list at once; the search fills in the rest below it.
        search.pinned = SeasonPackMemory(this).forEpisode(identity)
        val status = text(getString(R.string.t_searching_for_links), 13, muted); body.addView(status, margin(-1, -2, top = 12, bottom = 12))
        if (search.pinned != null) { search.items = search.withPinned(emptyList()); scheduleRender(search) }
        if (search.autoplay == SourceSearchPreferences.WAIT) countdownHandler.postDelayed({
            search.waitOver = true; if (search.rendered && generation == search.generation && !isDestroyed) renderSearch(search)
        }, preferences.waitSeconds * 1000L)
        val limit = preferences.timeLimitSeconds * 1000L
        // Search goal: the time limit only, a number of good links, best per quality full, or whichever comes first.
        val until = preferences.searchUntil(SourceSortPreferences(this).keepSearching)
        val stopAfter = if (until == SourceSearchPreferences.UNTIL_LINKS || until == SourceSearchPreferences.UNTIL_EITHER) preferences.goodLinksNeeded else 0
        val untilBest = until == SourceSearchPreferences.UNTIL_BEST || until == SourceSearchPreferences.UNTIL_EITHER
        worker.execute {
            try {
                val result = resolver.search(identity, limit, timing = { provider, ms -> preferences.record(provider.id, ms) },
                    ownLimitMs = { id -> preferences.ownLimit(id).takeIf { it > 0 }?.let { it * 1000L } }) { step ->
                    runOnUiThread { if (!isDestroyed) { search.take(step); scheduleRender(search) } }
                    val full = untilBest && !step.finished && bestPerQualityFull(step.items, identity)
                    if (full) search.bestFull = true
                    full || (stopAfter > 0 && !step.finished && goodLinkCount(step.items, identity) >= stopAfter)
                }
                runCatching { details?.get(1_500, java.util.concurrent.TimeUnit.MILLISECONDS) }
                // TorBox Usenet: the links TorBox can be asked about without a grab get their CACHED badge.
                runCatching { TorBoxUsenetPlayback.checkKnown(result.items.map { it.directUrl }, torbox, cacheDir) }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    search.items = search.withPinned(result.items); search.unavailable = result.unavailableProviders; search.late = result.lateProviders
                    search.stoppedEarly = result.stoppedEarly
                    search.waiting = emptyList(); search.finished = true
                    if (generation == search.generation) { if (resumed) renderSearch(search) else search.needsRender = true }
                }
            } catch (error: Exception) { runOnUiThread {
                if (!isDestroyed && generation == search.generation) { search.finished = true; body.removeView(status); showError(error); focusAfterRender(generation) }
            } }
        }
    }

    /** A link search, in progress or done: the link list re-renders from it as add-ons answer. */
    private class LinkSearch(val identity: PlaybackIdentity, var generation: Int) {
        var items: List<SourceItem> = emptyList(); var unavailable: List<String> = emptyList(); var late: List<String> = emptyList(); var stoppedEarly = false
        var answered = 0; var total = 0; var waiting: List<String> = emptyList(); var finished = false
        var autoplay = SourceSearchPreferences.OFF; var countdownSeconds = SourceSearchPreferences.COUNTDOWN_SECONDS
        var autoplayDone = false; var waitOver = false; var showHidden = false; var showAll = false; var rendered = false
        /** The viewer asked to see the links Real-Debrid's copyright filter refuses (hidden when only it could play them). */
        var showRefused = false
        /** The source the header logos are filtering to (debrid service or add-on id), or null for all links. */
        var sourceFilter: String? = null
        /** Stop early because Best per quality filled up (not because of the Stop early count). */
        @Volatile var bestFull = false
        var hadLinks = false
        /** The first link's key in the last render: focus on it follows the top spot as better links arrive. */
        var topKey: String? = null
        /** Links arrived while the list was hidden (player in front): redraw once on return. */
        var needsRender = false
        /** How many of its Usenet links had failed when the list was last drawn. */
        var failedUsenet = 0
        var lastRender = 0L; var renderQueued = false; var countdownEndsAt = 0L
        /** Links that may auto-play (play at once, fit this device, under the size limit), best first. */
        var good: List<SourceItem> = emptyList()
        /** Real-Debrid-style candidates when nothing is known to be cached. */
        var tryOnPlay: List<SourceItem> = emptyList()
        var banner: TextView? = null
        /** The remembered season pack for this episode ([SeasonPackMemory]), kept first in [items]. */
        var pinned: SourceItem? = null
        fun withPinned(found: List<SourceItem>): List<SourceItem> = pinned?.let { pack ->
            val key = dev.pov.tv.data.UsenetLinks.nzbKey(pack.directUrl)
            listOf(pack) + found.filterNot { dev.pov.tv.data.UsenetLinks.isNzb(it.directUrl) && dev.pov.tv.data.UsenetLinks.nzbKey(it.directUrl) == key }
        } ?: found
        fun take(step: SourceResolver.SearchProgress) {
            items = withPinned(step.items); unavailable = step.unavailable; answered = step.answered; total = step.total; waiting = step.waiting
        }
    }
    private var activeSearch: LinkSearch? = null
    private var renderingSearch = false
    private val countdownHandler = Handler(Looper.getMainLooper())
    private var autoplayCountdown: Runnable? = null
    private var swallowBackUp = false
    /** Back on a filtered link list shows every link again (true when it did). */
    private var clearSourceFilter: (() -> Boolean)? = null

    /** Re-renders at most about twice a second while add-ons keep answering, keeping focus on the same link. */
    private fun scheduleRender(search: LinkSearch) {
        if (generation != search.generation || search.renderQueued || search.finished) return
        // Behind the player the list is not redrawn: that work would take the TV's processor from the video.
        if (!resumed) { search.needsRender = true; return }
        val wait = (800 - (android.os.SystemClock.elapsedRealtime() - search.lastRender)).coerceAtLeast(0)
        search.renderQueued = true
        countdownHandler.postDelayed({
            search.renderQueued = false
            if (!isDestroyed && generation == search.generation && !search.finished) renderSearch(search)
        }, wait)
    }

    private fun renderSearch(search: LinkSearch) {
        // Until links were on screen there is nothing worth keeping focus on: the first links get it.
        val captured = if (search.rendered && search.hadLinks && generation == search.generation) focusController.capture() else null
        // Still on the top link (the viewer hasn't moved): focus follows the top spot, so a better link that arrives gets it.
        val keep = captured?.takeUnless { it.key != null && it.key == search.topKey }
        if (keep?.key != null && DeviceLayout.tv && pendingFocus == null) pendingFocus = keep
        renderingSearch = true
        try { sourceResults(search.identity, search.items, search.unavailable, animate = !search.rendered, search = search) }
        finally { renderingSearch = false }
        search.rendered = true; search.generation = generation; search.lastRender = android.os.SystemClock.elapsedRealtime()
        search.hadLinks = search.items.isNotEmpty()
        // Touch screens keep their scroll place instead of a focused row.
        if (keep != null && (keep.key == null || !DeviceLayout.tv)) body.post { if (generation == search.generation) scroller.scrollTo(0, keep.scrollY) }
    }

    private fun searchLine(search: LinkSearch): String = if (search.answered == 0) L10n.tr(R.string.t_searching_x_add_ons, "Searching %1\$s add-ons…", search.total.takeIf { it > 0 } ?: "").replace("  ", " ")
        else L10n.tr(R.string.t_searching_x_x_waiting_for_x, "Searching %1\$s/%2\$s · waiting for %3\$s%4\$s", search.answered, search.total, search.waiting.take(3).joinToString(", "), if (search.waiting.size > 3) " +${search.waiting.size - 3}" else "")

    /** Good links (play at once, fit this device) among [items]; run on a worker to decide an early stop. */
    private fun goodLinkCount(items: List<SourceItem>, identity: PlaybackIdentity): Int {
        val caps = DeviceVideoSupport.caps()
        return orderForStreams(items, identity).count { playsAtOnce(it) && DeviceVideoSupport.problem(it, caps) == null && withinAutoplayLimit(it, identity) }
    }

    /** Under the Auto-play size/bitrate limit (always true when the limit is off): the same test Auto-play uses. */
    private fun withinAutoplayLimit(source: SourceItem, identity: PlaybackIdentity): Boolean {
        if (store.get(AUTOPLAY_LIMIT_ON) != "true") return true
        val minutes = AutoplayLimit.runtimeMinutes(cachedDetails(MediaItemData(identity.imdbId, identity.type, identity.title))?.runtime)
        return !AutoplayLimit.tooBig(source.sizeBytes, minutes, autoplayMaxMbps(), autoplayLimitGb(episode = identity.type == "series") * 1_000_000_000L)
    }

    /**
     * With auto-play on and its limit set, links over the limit go below the ones it may play (each group keeps the
     * viewer's sort order), so the link auto-play starts sits at the top. Null when that doesn't apply.
     */
    private fun overAutoplayLimit(identity: PlaybackIdentity): ((SourceItem) -> Boolean)? {
        if (store.get(AUTOPLAY_LIMIT_ON) != "true") return null
        if (SourceSearchPreferences(this).mode(store.get(AUTOPLAY_FIRST) == "true") == SourceSearchPreferences.OFF) return null
        return { source -> !withinAutoplayLimit(source, identity) }
    }

    /**
     * Best per quality is full (Search goal is "Best per quality is full" or "Either one"): 4K, 1080p and 720p (those not
     * switched off in Link filters) each have enough good links. Runs on a worker.
     */
    private fun bestPerQualityFull(items: List<SourceItem>, identity: PlaybackIdentity): Boolean {
        val sorting = SourceSortPreferences(this)
        val perQuality = sorting.bestPerQuality
        if (perQuality <= 0) return false
        val wanted = listOf("4k", "1080", "720").filter { it !in sorting.rules.hiddenQualities }.ifEmpty { return false }
        val caps = DeviceVideoSupport.caps()
        val good = orderForStreams(items, identity).filter { playsAtOnce(it) && DeviceVideoSupport.problem(it, caps) == null && withinAutoplayLimit(it, identity) }
        return wanted.all { key -> good.count { LinkRules.qualityKey(it.qualityHeight) == key } >= perQuality }
    }

    /** A movie's release year from its details (already loaded or loading beside the search), for the year filter. */
    private fun movieYear(identity: PlaybackIdentity?): Int? = identity?.takeIf { it.type == "movie" }?.let { movie ->
        cachedDetails(MediaItemData(movie.imdbId, movie.type, movie.title))?.year?.take(4)?.toIntOrNull()
    }

    /**
     * Hidden by Link filters: the viewer's switches, words and pattern, Dolby Vision only links this device can't play,
     * and movie links naming another year (another film with the same name).
     */
    private fun hiddenByRules(source: SourceItem, rules: LinkRules.Rules, caps: DeviceVideoSupport.Caps, identity: PlaybackIdentity? = null, year: Int? = null): Boolean =
        rules.hides(source.title) || rules.hidesQuality(source.qualityHeight) ||
        (LinkRules.HIDE_DV_ONLY in rules.hidePresets && DeviceVideoSupport.problem(source, caps) == DeviceVideoSupport.dolbyVisionOnlyNote()) ||
        (rules.hideOtherYears && identity != null && year != null && LinkRules.otherYear(source.title, identity.title, year))

    private fun maybeAutoplay(search: LinkSearch, checkOnPlay: Boolean) {
        if (search.autoplayDone || search.autoplay == SourceSearchPreferences.OFF) return
        val ready = when (search.autoplay) {
            SourceSearchPreferences.FIRST -> true
            SourceSearchPreferences.WAIT -> search.waitOver || search.finished
            else -> search.finished
        }
        if (!ready) return
        if (autoplayPick(search) != null) { if (autoplayCountdown == null) startAutoplayCountdown(search) else updateCountdownLine(search) }
        else if (search.finished && checkOnPlay && autoplayCountdown == null && search.tryOnPlay.isNotEmpty()) {
            search.autoplayDone = true; resolveFirstCached(search.tryOnPlay, search.identity, null)
        } else if (search.finished && autoplayCountdown == null) {
            // Nothing found fits: say so once and leave the choice to the viewer.
            search.autoplayDone = true
            toast(if (store.get(AUTOPLAY_LIMIT_ON) == "true") getString(R.string.t_no_link_under_your_auto_play) else getString(R.string.t_no_link_can_auto_play_pick))
        }
    }

    /** The best good link; for a show, the same release group as the last episode when it is as sharp as the best. */
    private fun autoplayPick(search: LinkSearch): SourceItem? {
        val top = search.good.firstOrNull() ?: return null
        if (search.identity.type != "series") return top
        val group = getSharedPreferences("pov_last_group", 0).getString(search.identity.imdbId, null) ?: return top
        return search.good.firstOrNull { LinkRules.releaseGroup(it.title).equals(group, ignoreCase = true) && (it.qualityHeight ?: 0) >= (top.qualityHeight ?: 0) } ?: top
    }

    private fun startAutoplayCountdown(search: LinkSearch) {
        search.countdownEndsAt = android.os.SystemClock.elapsedRealtime() + search.countdownSeconds * 1000L
        val tick = object : Runnable {
            override fun run() {
                if (autoplayCountdown !== this) return
                if (isDestroyed || generation != search.generation) { autoplayCountdown = null; return }
                val left = search.countdownEndsAt - android.os.SystemClock.elapsedRealtime()
                if (left > 0) { updateCountdownLine(search); countdownHandler.postDelayed(this, minOf(left, 1_000L)); return }
                autoplayCountdown = null; search.autoplayDone = true; search.banner?.visibility = View.GONE
                val pick = autoplayPick(search) ?: return
                toast(getString(R.string.t_playing_the_top_result_x, pick.title.take(60))); resolve(pick, search.identity)
            }
        }
        autoplayCountdown = tick
        // No countdown (the player's Next episode): still posted, not run here. This is called while the link list is
        // being drawn, before renderSearch() records the new page's generation, so running now would see a "different
        // page" and silently drop the auto-play.
        if (search.countdownSeconds <= 0) { countdownHandler.post(tick); return }
        updateCountdownLine(search); countdownHandler.postDelayed(tick, 1_000L)
    }

    private fun updateCountdownLine(search: LinkSearch) {
        val pick = autoplayPick(search) ?: return
        val left = ((search.countdownEndsAt - android.os.SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(1)
        search.banner?.apply {
            visibility = View.VISIBLE
            text = getString(R.string.t_playing_x_in_x_x_to, SourceBadges.name(pick).lineSequence().firstOrNull().orEmpty().take(70), left, if (DeviceLayout.tv) L10n.tr(R.string.t_press_any_key, "press any key") else L10n.tr(R.string.t_tap_anywhere, "tap anywhere"))
        }
    }

    /** Stops a running auto-play countdown; true when one was running. */
    private fun cancelAutoplayCountdown(): Boolean {
        val running = autoplayCountdown ?: return false
        autoplayCountdown = null; countdownHandler.removeCallbacks(running)
        activeSearch?.let { it.autoplayDone = true; it.banner?.visibility = View.GONE }
        return true
    }

    private fun sourceResults(identity: PlaybackIdentity, sources: List<SourceItem>) = sourceResults(identity, sources, emptyList())

    /** Usenet name-search results this session, by category and name, so Back and the category chips are instant. */
    private val usenetNameCache = HashMap<String, UsenetSearch.NameResults>()

    /**
     * Usenet search by name: the typed text goes to every enabled indexer (and Easynews) at once, for things no catalog
     * lists, such as sports events. The results use the usual link list, badges and all; they play under a made-up id,
     * so nothing reaches the trackers, history or Continue Watching.
     */
    private fun usenetNameSearch(query: String, category: UsenetSearch.NameCategory = UsenetSearch.NameCategory.ALL) {
        val identity = UsenetSearch.nameIdentity(query)
        val cacheKey = "${category.key}\u0000${identity.title.lowercase()}"
        val reopen = { usenetNameSearch(query, category) }
        fun categories() {
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; setPadding(dp(2), dp(2), dp(2), dp(2)) }
            UsenetSearch.NameCategory.values().forEach { option ->
                val label = getString(when (option) {
                    UsenetSearch.NameCategory.ALL -> R.string.uns_cat_all; UsenetSearch.NameCategory.MOVIES -> R.string.uns_cat_movies
                    UsenetSearch.NameCategory.TV -> R.string.uns_cat_tv; UsenetSearch.NameCategory.SPORTS -> R.string.uns_cat_sports
                })
                row.addView(button(if (option == category) "✓ $label" else label) { if (option != category) usenetNameSearch(query, option) }.apply {
                    gravity = Gravity.CENTER; setPadding(dp(16), 0, dp(16), 0); maxLines = 1
                    tag = "${TvFocusController.SKIP_FIRST}:uns:${option.key}"
                }, LinearLayout.LayoutParams(-2, dp(38)).apply { rightMargin = dp(8) })
            }
            body.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; clipChildren = false; isFocusable = false; addView(row) }, margin(-1, -2, bottom = 8))
        }
        fun show(results: UsenetSearch.NameResults) {
            val searched = results.answers.joinToString(" · ") { answer -> answer.problem?.let { "${answer.name}: $it" } ?: "${answer.name} ${answer.count}" }
            val extra = {
                categories()
                if (searched.isNotEmpty()) body.addView(text(getString(R.string.uns_found_on, searched), 12, muted), margin(-1, -2, bottom = 4))
                body.addView(text(getString(R.string.uns_note), 12, muted), margin(-1, -2, bottom = 12))
            }
            if (results.items.isEmpty()) {
                current = reopen
                val id = page(getString(R.string.uns_title, identity.title))
                extra()
                body.addView(text(if (results.answers.isEmpty()) getString(R.string.uns_nothing_to_search) else getString(R.string.uns_no_results), 15, muted), margin(-1, -2, top = 8))
                focusAfterRender(id)
                return
            }
            // More results: the next page from each source whose page was full; the list grows in place on the first new link.
            val bottom = if (results.more.isEmpty()) null else ({
                var asking = false
                body.addView(button(getString(R.string.uns_more)) {
                    if (asking) return@button
                    asking = true; toast(getString(R.string.uns_searching))
                    val request = generation
                    worker.execute {
                        val grown = runCatching { UsenetSearch.more(store, query, category, results) }
                        runOnUiThread {
                            if (request != generation || isDestroyed) return@runOnUiThread
                            asking = false
                            grown.onSuccess { next ->
                                usenetNameCache[cacheKey] = next
                                next.items.drop(results.items.size).firstOrNull()?.let { pendingFocus = TvFocusSnapshot(TvChoiceKeys.source(it), scroller.scrollY) }
                                    ?: toast(getString(R.string.uns_no_more))
                                show(next)
                            }.onFailure { error -> toast(error.message ?: getString(R.string.sp_load_failed)) }
                        }
                    }
                }, margin(-1, 44, top = 10))
                Unit
            })
            sourceResults(identity.copy(title = getString(R.string.uns_title, identity.title)), results.items, emptyList(), extraTop = extra, reopen = reopen,
                allLinks = true, extraBottom = bottom)
        }
        usenetNameCache[cacheKey]?.let { show(it); return }
        current = reopen
        val id = page(getString(R.string.uns_title, identity.title))
        categories()
        body.addView(text(getString(R.string.uns_searching), 14, muted), margin(-1, -2, top = 8))
        focusAfterRender(id)
        worker.execute {
            val found = runCatching { UsenetSearch.byName(store, query, category) }
            runOnUiThread {
                if (id != generation || isDestroyed) return@runOnUiThread
                found.onSuccess { usenetNameCache[cacheKey] = it; show(it) }.onFailure { error -> showError(error as? Exception ?: Exception(error)); focusAfterRender(id) }
            }
        }
    }

    /** Changes when providers, Easynews or the debrid services in use change, so a kept link list is searched again. */
    private fun sourceRevision() = listOf(store.get(SourceProviders.KEY), store.get("sources.endpoint"), DebridServices.connected(store).joinToString(","),
        Easynews.active(store).toString(), Easynews.server(store)).joinToString("\u0000")

    private fun sourceResults(identity: PlaybackIdentity, sources: List<SourceItem>, unavailable: List<String>, animate: Boolean = false, search: LinkSearch? = null,
                              /** Views a caller adds under the title (the Usenet name search's categories). */ extraTop: (() -> Unit)? = null,
                              /** How to show this page again, when it isn't a title's link search. */ reopen: (() -> Unit)? = null,
                              /** Every link, not the best few per quality (pages with no More links button of their own). */ allLinks: Boolean = false,
                              /** Views a caller adds under the list (the Usenet name search's More results). */ extraBottom: (() -> Unit)? = null) {
        val providerRevision = sourceRevision()
        current = reopen ?: {
            if (providerRevision != sourceRevision()) showSources(identity)
            else if (search != null) renderSearch(search)
            else sourceResults(identity, sources, unavailable)
        }
        val settled = search == null || search.finished
        val connected = DebridServices.connected(store)
        val directOnly = connected.isEmpty()
        val checkOnPlay = connected.filter { it in LinkDebrids.CHECK_ON_PLAY }
        // Hide uncached links: only links known not to be cached go; Real-Debrid-style services can't tell, so theirs stay.
        val hideUncached = store.get(HIDE_UNCACHED) == "true" && checkOnPlay.isEmpty()
        // Cam, telesync and other theatre copies are left out unless the viewer turned that off.
        val hideLow = LowQualityReleases.hidden(store)
        val filtered = (if (directOnly) sources.filter { it.directUrl.isNotEmpty() } else sources)
            .let { all -> if (hideUncached) all.filter(::playsAtOnce) else all }
            .let { all -> if (hideLow) all.filterNot(LowQualityReleases::matches) else all }
        // Link filters (Settings → Playback → Links & sorting); the list can show what they hid.
        val rules = SourceSortPreferences(this).rules
        val ruleCaps = DeviceVideoSupport.caps()
        val ruleYear = movieYear(identity)
        // Names Real-Debrid's copyright filter refuses, when only Real-Debrid could play them: hidden, and counted for the button below.
        val refused = filtered.size - RealDebridFilter.visible(filtered, connected).size
        val allowed = if (search?.showRefused == true) filtered else RealDebridFilter.visible(filtered, connected)
        val ruleHidden = allowed.count { hiddenByRules(it, rules, ruleCaps, identity, ruleYear) }
        val playable = if (search?.showHidden == true) allowed else allowed.filterNot { hiddenByRules(it, rules, ruleCaps, identity, ruleYear) }
        val lowOnly = hideLow && playable.isEmpty() && sources.any(LowQualityReleases::matches)
        val suffix = if (identity.type == "series") "  ·  S${identity.season} E${identity.episode}" else ""
        val artShown = flix && heroBackdrop.visibility == View.VISIBLE
        val id = page("")
        // The title, with the link counts in the top-right corner: each service's logo and its cached links, then the total.
        val counts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL or Gravity.END }
        val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        header.addView(text(identity.title + suffix, if (DeviceLayout.phone) 24 else 29, ink, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val countedServices = connected.size + (if (Easynews.active(store)) 1 else 0)
        // A phone has room for two logos beside the title; more go on their own line, still on the right.
        val ownLine = DeviceLayout.phone && countedServices > 2
        if (!ownLine) header.addView(counts, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) })
        body.addView(header, margin(-1, -2, bottom = 5))
        if (ownLine) body.addView(counts, margin(-1, -2, bottom = 6))
        // Compact list: the service logos up top already say where links are cached, so the priority line goes.
        val compactList = LinkListPreferences.compact(this)
        if (extraTop != null) extraTop()
        else if (directOnly || !compactList) body.addView(text(if (directOnly) getString(R.string.t_direct_links_only_torrent_sources_need)
            else getString(R.string.t_cached_source_priority_x, connected.joinToString(" → ") { DebridServices.name(it) }), 12, muted), margin(-1, -2, bottom = 18))
        else body.addView(View(this), margin(-1, 6))
        sourcesBackdrop(identity, keep = artShown)
        val sorting = SourceSortPreferences(this)
        val sortButton: View = button(getString(R.string.t_sort_x, sorting.label)) {
            SourceSortPreferences.show(this, { if (search != null) renderSearch(search) else sourceResults(identity, sources, unavailable) }) {
                navigate { playbackPage("preferred") }
            }
        }
        // The list opens on its first link, not on Sort above it.
        sortButton.tag = "${TvFocusController.SKIP_FIRST}:sort"
        body.addView(sortButton, margin(-1, if (compactList) 36 else 42, bottom = if (compactList) 6 else 8))
        if (unavailable.isNotEmpty()) body.addView(text(getString(R.string.t_unavailable_providers_x_other_providers_were, unavailable.joinToString(", ")), 14, muted), margin(-1, -2, bottom = 8))
        if (search != null && !search.finished) body.addView(text(searchLine(search), 13, 0xFF46D369.toInt(), true), margin(-1, -2, bottom = 8))
        // Stop early is the viewer's choice, so it gets one short line; only a real time-out names the slow add-ons.
        if (search != null && search.stoppedEarly && search.bestFull) body.addView(text(getString(R.string.t_stopped_best_per_quality_found) +
            getString(R.string.t_x_x_not_waited_for, search.late.size, if (search.late.size == 1) "add-on" else "add-ons"), 13, muted), margin(-1, -2, bottom = 8))
        else if (search != null && search.stoppedEarly) body.addView(text(getString(R.string.t_stopped_x_good_links_found, SourceSearchPreferences(this).goodLinksNeeded) +
            getString(R.string.t_x_x_not_waited_for, search.late.size, if (search.late.size == 1) "add-on" else "add-ons"), 13, muted), margin(-1, -2, bottom = 8))
        else if (search != null && search.late.isNotEmpty()) body.addView(text(getString(R.string.t_no_answer_in_time_x, search.late.joinToString(", ")) +
            getString(R.string.t_give_them_longer_in_settings_playback), 13, muted), margin(-1, -2, bottom = 8))
        if (search != null) {
            val banner = text("", 14, ink, true).apply { visibility = View.GONE; background = rounded(withAlpha(accent, 60), 8); setPadding(dp(12), dp(8), dp(12), dp(8)) }
            body.addView(banner, margin(-1, -2, bottom = 8)); search.banner = banner
        }
        if (!settled) { if (sources.isEmpty()) body.addView(text(getString(R.string.t_waiting_for_the_first_add_on), 15, muted)) }
        else if (sources.isEmpty()) body.addView(text(getString(R.string.t_no_sources_were_returned_try_again), 15, muted))
        else if (lowOnly) {
            body.addView(text(getString(R.string.t_only_cam_or_other_low_quality), 15, muted))
        } else if (playable.isEmpty() && refused > 0 && search?.showRefused != true) {
            body.addView(text(getString(R.string.t_rd_refuses_all_x, refused), 15, muted))
        } else if (playable.isEmpty() && hideUncached) {
            body.addView(text(getString(R.string.t_only_uncached_links_were_found_turn), 15, muted))
        } else if (playable.isEmpty()) {
            body.addView(text(getString(R.string.t_only_torrent_sources_were_found_connect), 15, muted))
            body.addView(button(getString(R.string.t_connect_a_debrid_service_in_settings)) { navigate { debridServicesPage() } }, margin(-1, 44, top = 8))
        }
        val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
        // The title's runtime (from details already loaded) turns each file size into an estimated bitrate.
        val minutes = AutoplayLimit.runtimeMinutes(cachedDetails(MediaItemData(identity.imdbId, identity.type, identity.title))?.runtime)
        // Links this device likely can't decode (too tall for its decoder, Dolby Vision without DV support, 4K 10-bit
        // on a chip without hardware Main 10, a codec it lacks) go last, are marked, and are never auto-played.
        val fit = DeviceVideoSupport.caps()
        val problems = HashMap<SourceItem, String?>()
        fun problem(source: SourceItem) = problems.getOrPut(source) { DeviceVideoSupport.problem(source, fit) }
        fun tooTall(source: SourceItem) = problem(source) != null
        val languages = sorting.languages
        // Auto-play on with a limit: links over it go below the ones it may play, under their own heading.
        val overLimit = overAutoplayLimit(identity)
        val fullOrder = playable.distinctBy(TvChoiceKeys::source).let { unique -> languages?.sorted(unique, sorting.order) ?: sorting.order.sorted(unique) }.let(::cachedFirst)
            .let { all -> overLimit?.let { over -> all.filterNot(over) + all.filter(over) } ?: all }
            .let { all -> all.filterNot(::tooTall) + all.filter(::tooTall) }
        // Logcat (PovSourceOrder): the first links and the languages read from each, and any link in the audio language
        // that went down because this device can't play it or it is over the auto-play limit.
        languages?.let { order -> runCatching {
            fullOrder.take(15).forEachIndexed { index, source -> val found = order.detect(source)
                android.util.Log.i("PovSourceOrder", "${index + 1}. ${source.title.take(70)} · audio ${found.audio} subs ${found.subtitles}" +
                    (problem(source)?.let { " · moved down: $it" } ?: "")) }
            val down = fullOrder.filter { order.audioMatch(it) && (tooTall(it) || overLimit?.invoke(it) == true) }
            if (down.isNotEmpty()) android.util.Log.i("PovSourceOrder", "${down.size} links in the audio language moved down: " +
                down.take(5).joinToString(" | ") { "${it.title.take(50)} (${problem(it) ?: "over the auto-play limit"})" })
        } }
        // Best per quality: the first few of each quality in this order; More links shows the rest.
        val ordered = if (allLinks || search?.showAll == true) fullOrder else SourceSortPreferences.bestPerQuality(fullOrder, sorting.bestPerQuality)
        val moreLinks = fullOrder.size - ordered.size
        search?.topKey = ordered.firstOrNull()?.let(TvChoiceKeys::source)
        // The player's Streams panel offers the same links in the same order.
        StreamChoices.publish(identity, ordered)
        // The top link only, when it is a Usenet link: its NZB downloads now (Settings → Usenet → Prefetch the top link's NZB).
        ordered.firstOrNull()?.directUrl?.takeIf { it.isNotBlank() }?.let { top -> UsenetPlayback.prefetchNzb(top, store, cacheDir) }
        // The logos and counts filter the list: landing on one (TV) or tapping it (phone) shows only that source's links;
        // Down goes into them, and Back or the total shows every link again.
        val rowSources = HashMap<View, SourceItem>()
        val chips = mutableListOf<View>()
        val chipKeys = HashMap<View, String?>()
        val proxySettings = MediaFlowProxy(store).load().takeIf { it.ready }
        val logoCache = HashMap<SourceItem, Pair<List<Int>, Set<Int>>>()
        fun rowLogos(source: SourceItem) = logoCache.getOrPut(source) { PlaybackDebrid.rowLogos(source, checkOnPlay, proxySettings) }
        // Check-on-play services shown as "~N": their chip lists the torrents they would try.
        val tryChips = mutableSetOf<String>()
        fun wouldTry(source: SourceItem, service: String) = source.directUrl.isEmpty() && source.infoHash.isNotBlank() && service !in source.cachedServices &&
            !(service == RealDebridFilter.SERVICE && RealDebridFilter.refused(source))
        fun matchesSource(source: SourceItem, key: String?): Boolean = key == null || when (key) {
            PlaybackDebrid.EASYNEWS -> Easynews.isHost(source.directUrl)
            in DebridServices.IDS -> key in source.cachedServices || source.servedBy == key && source.directUrl.isNotEmpty() ||
                key in tryChips && wouldTry(source, key)
            else -> PlaybackDebrid.addon(source) == key
        }
        val total = text("", 14, muted, true)
        fun paintChips() = chips.forEach { chip ->
            val chosen = chipKeys[chip] == search?.sourceFilter
            chip.background = if (chip.isFocused) rounded(Color.WHITE, CHIP_RADIUS) else if (chosen && search?.sourceFilter != null) rounded(withAlpha(Color.WHITE, 46), CHIP_RADIUS) else null
            (chip as? LinearLayout)?.let { (0 until it.childCount).map(it::getChildAt).filterIsInstance<TextView>().forEach { label -> label.setTextColor(if (chip.isFocused) Color.BLACK else ink) } }
        }
        fun applySourceFilter(key: String?) {
            search?.sourceFilter = key
            var shown = 0
            for (index in 0 until choices.childCount) {
                val row = choices.getChildAt(index); val source = rowSources[row] ?: continue
                val visible = matchesSource(source, key); row.visibility = if (visible) View.VISIBLE else View.GONE; if (visible) shown++
            }
            val all = ordered.size
            total.text = if (key == null) "$all ${if (all == 1) "link" else "links"}" else getString(R.string.t_x_of_x_links, ordered.count { matchesSource(it, key) }, all)
            paintChips()
        }
        fun chip(key: String?, description: String, filters: Boolean): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(8), dp(4))
            contentDescription = description
            if (search != null && filters) {
                tag = "${TvFocusController.SKIP_SOURCE}${key ?: "all"}"; isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
                chips += this; chipKeys[this] = key
                setOnFocusChangeListener { _, focused -> if (focused && DeviceLayout.tv) applySourceFilter(key) else paintChips() }
                setOnClickListener { if (!DeviceLayout.tv) applySourceFilter(if (key != null && search.sourceFilter == key) null else key) }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                        (0 until choices.childCount).map(choices::getChildAt).firstOrNull { it.visibility == View.VISIBLE }?.requestFocus(); true
                    } else false
                }
            }
        }
        fun count(service: String, value: String, description: String) {
            val filters = value != "?" && value != "0" && value != "~0"
            val holder = chip(service, description, filters)
            holder.addView(ImageView(this).apply {
                setImageResource(PlaybackDebrid.logo(service)); adjustViewBounds = true; maxWidth = dp(72)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(20)))
            holder.addView(text(value, 16, ink, true), LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
            counts.addView(holder, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
        }
        // Ready-made links from add-ons that hold the viewer's debrid key ("[TB+] Torrentio") count under that service too,
        // also when the service isn't connected in POV itself.
        fun viaAddon(source: SourceItem, service: String) = source.directUrl.isNotEmpty() && source.servedBy == service && source.addonCached != false
        val addonServices = DebridServices.IDS.filter { service -> service !in connected && ordered.any { viaAddon(it, service) } }
        // A service with nothing to show is left out: e.g. every link came ready-made from add-ons holding their own
        // debrid key, so the services connected in POV had no torrents to check.
        val torrents = ordered.any { it.directUrl.isEmpty() && it.infoHash.isNotBlank() }
        (connected + addonServices).forEach { service ->
            val name = DebridServices.name(service)
            val fromAddons = ordered.count { viaAddon(it, service) }
            // Real-Debrid-style services can't say in advance what is cached (unless a debrid add-on already did).
            if (service in checkOnPlay && fromAddons == 0) {
                // How many torrents it would try (Real-Debrid leaves out names its copyright filter refuses); "~" because
                // whether they are cached is only known when one is played.
                if (torrents) ordered.count { wouldTry(it, service) }.let { tries ->
                    tryChips += service
                    count(service, "~$tries", getString(R.string.t_x_links_x_can_try, tries, name))
                }
            }
            else ordered.count { service in it.cachedServices || viaAddon(it, service) }.takeIf { it > 0 }?.let { count(service, "$it", getString(R.string.t_x_links_cached_on_x, it, name)) }
        }
        if (Easynews.active(store)) ordered.count { Easynews.isHost(it.directUrl) }.let { count(PlaybackDebrid.EASYNEWS, "$it", getString(R.string.t_x_easynews_links, it)) }
        // Add-ons with their own logo show their count when they returned links (scrapers' logos stay on their links only).
        listOf(PlaybackDebrid.AIOSTREAMS to "AIOStreams", PlaybackDebrid.PENGUPLAY to getString(R.string.t_penguplay), PlaybackDebrid.CNCVERSE to "CNCVerse", AddonBadges.IPTV to "IPTV", PlaybackDebrid.PLAVIO to getString(R.string.t_plaviohd), AddonBadges.ALTMOUNT to getString(R.string.t_altmount), AddonBadges.STREAMNZB to getString(R.string.t_streamnzb)).forEach { (addon, name) ->
            ordered.count { PlaybackDebrid.addon(it) == addon }
                .takeIf { it > 0 }?.let { count(addon, "$it", "$it $name links") }
        }
        val totalChip = chip(null, getString(R.string.t_all_links), filters = chips.isNotEmpty())
        totalChip.addView(total)
        applySourceFilter(search?.sourceFilter)
        counts.addView(totalChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(10) })
        // Up from Sort reaches the logos, on the one that is filtering.
        sortButton.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP && chips.isNotEmpty()) {
                (chips.firstOrNull { chipKeys[it] == search?.sourceFilter && search?.sourceFilter != null } ?: chips.first()).requestFocus(); true
            } else false
        }
        clearSourceFilter = if (search == null) null else ({ if (search.sourceFilter != null && generation == id) { applySourceFilter(null); true } else false })
        var limitHeading = false
        fun addRow(source: SourceItem, fadeIn: Boolean) {
            if (!limitHeading && overLimit?.invoke(source) == true && !tooTall(source) && choices.childCount > 0) {
                limitHeading = true
                choices.addView(text(getString(R.string.t_over_your_auto_play_limit), 14, muted, true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10); bottomMargin = dp(8) })
            }
            val limitNote = problem(source)?.let { " · $it" }.orEmpty()
            // Only the badges, the release name and the source's own name: the scrapers' extra lines are left out.
            choices.addChoice(TvChoiceRow(this, TvChoiceKeys.source(source), SourceBadges.name(source), SourceBadges.origin(source),
                limitNote.removePrefix(" · "), theme.palette, SourceBadges.forRow(source, languages, minutes, checkOnPlay, logos = true),
                logos = rowLogos(source).first, fadedLogos = rowLogos(source).second, glass = flix) {
                if (!source.cached && source.directUrl.isEmpty()) {
                    if (checkOnPlay.isNotEmpty()) resolveFirstCached(ordered.dropWhile { it !== source }.filterNot(::tooTall), identity, source)
                    else offerTransfer(source, identity)
                }
                else { UsenetPlayback.forgive(source.directUrl); resolve(source, identity) }
            }.apply {
                setOnLongClickListener { debridMenu(source, identity, checkOnPlay) }
                rowSources[this] = source
                if (!matchesSource(source, search?.sourceFilter)) visibility = View.GONE
                if (fadeIn) { alpha = 0f; animate().alpha(1f).setDuration(180).start() }
            })
        }
        // The first screenful (and the row focus returns to) is built at once; the rest follow a batch per frame, so a
        // long list never freezes the TV and More links opens in place.
        val focusIndex = pendingFocus?.key?.let { key -> ordered.indexOfFirst { TvChoiceKeys.source(it) == key } } ?: -1
        val firstBatch = minOf(ordered.size, maxOf(14, focusIndex + 4))
        ordered.take(firstBatch).forEach { addRow(it, fadeIn = false) }
        var nextRow = firstBatch
        val rowsFor = id
        fun moreRows() {
            if (rowsFor != generation || isDestroyed) return
            // Paused behind the player: finish the list when it is seen again.
            if (!resumed && search != null) { search.needsRender = true; return }
            val end = minOf(nextRow + 12, ordered.size)
            for (index in nextRow until end) addRow(ordered[index], fadeIn = true)
            nextRow = end
            if (nextRow < ordered.size) body.post { moreRows() }
        }
        if (nextRow < ordered.size) body.post { moreRows() }
        if (search != null && (moreLinks > 0 || search.showAll) && sorting.bestPerQuality > 0) body.addView(button(
            if (search.showAll) getString(R.string.t_best_x_per_quality_only, sorting.bestPerQuality) else getString(R.string.t_more_links_x, moreLinks)) {
            // Opening the rest lands on the first link that was hidden, so the list grows in place below it.
            if (!search.showAll) ordered.toHashSet().let { shown -> fullOrder.firstOrNull { it !in shown } }?.let { pendingFocus = TvFocusSnapshot(TvChoiceKeys.source(it), scroller.scrollY) }
            search.showAll = !search.showAll; renderSearch(search)
        }, margin(-1, 40, top = 8))
        if (search != null && ruleHidden > 0) body.addView(button(if (search.showHidden) getString(R.string.t_hide_the_x_filtered_x_again, ruleHidden, if (ruleHidden == 1) "link" else "links")
            else getString(R.string.t_show_x_hidden_x_link_filters, ruleHidden, if (ruleHidden == 1) "link" else "links")) {
            search.showHidden = !search.showHidden; renderSearch(search)
        }, margin(-1, 40, top = 8))
        if (search != null && refused > 0) body.addView(button(if (search.showRefused) getString(R.string.t_hide_the_x_rd_refused, refused)
            else getString(R.string.t_show_x_rd_refused, refused)) {
            search.showRefused = !search.showRefused; renderSearch(search)
        }, margin(-1, 40, top = 8))
        extraBottom?.invoke()
        focusAfterRender(id)
        if (animate && flix) sourcesRiseIn(choices)
        // Only a fresh search auto-plays; returning to this list leaves the choice to the viewer.
        if (search != null) {
            // Auto-play skips links over the viewer's size limit; links of unknown size stay eligible.
            // Over the bitrate cap when the runtime is known, else over this kind of title's size cap.
            val limited = store.get(AUTOPLAY_LIMIT_ON) == "true"
            val maxBytes = autoplayLimitGb(episode = identity.type == "series") * 1_000_000_000L
            fun tooBig(source: SourceItem) = limited && AutoplayLimit.tooBig(source.sizeBytes, minutes, autoplayMaxMbps(), maxBytes)
            fun fits(source: SourceItem) = (source.cached || source.directUrl.isNotEmpty()) && source.addonCached != false && !tooTall(source) && !tooBig(source) &&
                !UsenetPlayback.failed(source.directUrl)
            // The short list (Best per quality) first; when none of it fits the Auto-play limit, every found link in the same order.
            search.good = ordered.filter(::fits).ifEmpty { fullOrder.filter(::fits) }
            search.tryOnPlay = ordered.filterNot { tooTall(it) || tooBig(it) }.ifEmpty { fullOrder.filterNot { tooTall(it) || tooBig(it) } }
            maybeAutoplay(search, checkOnPlay.isNotEmpty())
        }
    }

    /**
     * The link list's art: on TV the title's backdrop (carried over from the details page), on the phone its poster,
     * softened, filling the screen. [keep] skips the fade-in when artwork is already showing.
     */
    private fun sourcesBackdrop(identity: PlaybackIdentity, keep: Boolean) {
        if (!flix) return
        val base = MediaItemData(identity.imdbId, identity.type, identity.title)
        val item = cachedDetails(base) ?: base
        sourcesPage = true
        if (keep) heroBackdrop.visibility = View.VISIBLE
        placeBackdrop(home = false); heroBackdrop.visibility = View.VISIBLE
        sourcesLayers()
        if (DeviceLayout.phone) {
            val poster = item.poster.ifBlank { if (identity.imdbId.matches(Regex("tt\\d+"))) "https://images.metahub.space/poster/medium/${identity.imdbId}/img" else "" }
            posterImage(sourcesArt, identity.imdbId, identity.type, thumbnail(poster, wide = false), feature = true)
        // TV: the plain backdrop over the details version (which is shaded nearly black on the left, under the list).
        } else image(sourcesArt, backdropFor(item), feature = true)
    }
    private fun sourcesLayers() {
        sourcesScrim.setBackgroundColor(withAlpha(bg, if (DeviceLayout.phone) 120 else 105))
        sourcesScrim.visibility = View.VISIBLE
        sourcesArt.visibility = View.VISIBLE
        if (DeviceLayout.phone) {
            if (android.os.Build.VERSION.SDK_INT >= 31) sourcesArt.setRenderEffect(
                android.graphics.RenderEffect.createBlurEffect(dp(6).toFloat(), dp(6).toFloat(), android.graphics.Shader.TileMode.CLAMP))
        }
    }
    private fun leaveSourcesBackdrop() {
        if (!sourcesPage) return
        sourcesPage = false; sourcesArt.visibility = View.GONE; sourcesScrim.visibility = View.GONE
    }
    /** The link list opens like a details page: the header, then the first rows, rise into place one after another. */
    private fun sourcesRiseIn(list: TvChoiceList) {
        val lift = dp(22).toFloat()
        val parts = (0 until body.childCount).map(body::getChildAt).filter { it !== list } + (0 until minOf(list.childCount, 10)).map(list::getChildAt)
        parts.forEachIndexed { index, part ->
            part.animate().cancel(); part.alpha = 0f; part.translationY = lift
            part.animate().alpha(1f).translationY(0f).setStartDelay(index * 35L).setDuration(260).setInterpolator(EASE_OUT).start()
        }
    }

    /**
     * Links that play at once (cached or direct) lead, and the rest follow in the same sort order. Real-Debrid-style
     * services can't tell in advance, so with only those connected nothing moves.
     */
    private fun cachedFirst(sorted: List<SourceItem>): List<SourceItem> {
        // Your own Preferred words can keep a not-yet-cached link among the ready ones, in its sort place.
        val sorting = SourceSortPreferences(this)
        val rules = sorting.rules.takeIf { sorting.wordsBeatCached && sorting.preferredFirst && it.preferWords.isNotEmpty() }
        val ready = sorted.partition { playsAtOnce(it) || rules?.matchesOwnWord(it.title) == true }.let { (ready, other) -> ready + other }
        // Library links now rank by their own row in Link sorting (SourceSortOrder.LIBRARY).
        migrateLibraryFirst()
        return ready
    }

    /** Library first moved from its own switch into Link sorting; a viewer who had switched it off keeps it off. */
    private fun migrateLibraryFirst() {
        if (store.get(LIBRARY_FIRST) == "false") { SourceSortPreferences(this).libraryFirst = false; store.put(LIBRARY_FIRST, "moved") }
    }

    /** Cached somewhere, or a direct link: plays at once. */
    private fun playsAtOnce(source: SourceItem) = source.addonCached != false &&
        (source.cached || source.cachedServices.isNotEmpty() || source.directUrl.isNotEmpty())

    /** The links of [sources] as the source list shows them: playable ones, in the viewer's order, too-tall last. */
    private fun orderForStreams(sources: List<SourceItem>, identity: PlaybackIdentity? = null): List<SourceItem> {
        val connected = DebridServices.connected(store)
        val hideUncached = store.get(HIDE_UNCACHED) == "true" && connected.none { it in LinkDebrids.CHECK_ON_PLAY }
        val sorting = SourceSortPreferences(this)
        val fit = DeviceVideoSupport.caps()
        val rules = sorting.rules
        val playable = (if (connected.isEmpty()) sources.filter { it.directUrl.isNotEmpty() } else sources)
            .let { all -> if (hideUncached) all.filter(::playsAtOnce) else all }
            .let { all -> if (LowQualityReleases.hidden(store)) all.filterNot(LowQualityReleases::matches) else all }
            .let { all -> RealDebridFilter.visible(all, connected) }
            .let { all -> val year = movieYear(identity); all.filterNot { hiddenByRules(it, rules, fit, identity, year) } }
        fun tooTall(source: SourceItem) = DeviceVideoSupport.problem(source, fit) != null
        return playable.distinctBy(TvChoiceKeys::source).let { unique -> sorting.languages?.sorted(unique, sorting.order) ?: sorting.order.sorted(unique) }
            .let(::cachedFirst)
            .let { all -> overAutoplayLimit(identity ?: return@let all)?.let { over -> all.filterNot(over) + all.filter(over) } ?: all }
            .let { all -> all.filterNot(::tooTall) + all.filter(::tooTall) }
            .let { all -> SourceSortPreferences.bestPerQuality(all, sorting.bestPerQuality) }
            .let { all -> playable.filter { it.continuePack }.take(1).let { pack -> pack + all.filterNot { it.continuePack } } }
    }

    /**
     * Searches the playing title's links quietly for the player's Streams panel (playback from Continue Watching has
     * only its saved link). It waits a few seconds so it never competes with the video starting.
     */
    private fun searchStreamsInBackground(identity: PlaybackIdentity, delayMs: Long = 6_000) {
        if (publicPreview || StreamChoices.has(identity)) return
        StreamChoices.begin(identity)
        window.decorView.postDelayed({
            worker.execute {
                runCatching { resolver.search(identity).items }
                    .onSuccess { found -> runOnUiThread { if (!isDestroyed) StreamChoices.publish(identity, orderForStreams(found, identity)) } }
                    .onFailure { StreamChoices.fail(identity) }
            }
        }, delayMs)
    }

    /** A link picked in the player's Streams panel: prepared like a tap in the source list, continuing at [atMs]. */
    private fun switchStream(identity: PlaybackIdentity, source: SourceItem, atMs: Long) {
        switchResumeMs = atMs
        UsenetPlayback.forgive(source.directUrl)                     // picked by the viewer: an earlier failure doesn't block it
        val checkOnPlay = DebridServices.connected(store).filter { it in LinkDebrids.CHECK_ON_PLAY }
        if (!source.cached && source.directUrl.isEmpty()) {
            val ordered = StreamChoices.items.orEmpty()
            if (checkOnPlay.isNotEmpty()) resolveFirstCached(ordered.dropWhile { it != source }.ifEmpty { listOf(source) }, identity, source)
            else offerTransfer(source, identity)
        } else resolve(source, identity)
    }

    /**
     * Hold OK on a torrent link: play it on another debrid service than the preferred one. Lists the services it is
     * cached on (the preferred one first), then the connected services that can only check when played.
     */
    private fun debridMenu(source: SourceItem, identity: PlaybackIdentity, checkOnPlay: List<String>): Boolean {
        val options = PlaybackDebrid.choices(source, checkOnPlay).map { (service, label) -> label to { resolve(source, identity, service) } }
        if (options.isEmpty()) return false
        holdMenu(getString(R.string.t_play_with), options)
        return true
    }

    /**
     * TorBox Usenet: the NZB goes to the viewer's TorBox and the video plays from there once TorBox has it (at once when
     * cached). TorBox's progress shows in place of "Preparing your video"; Back (or another link) stops the wait.
     */
    private fun playTorBoxUsenet(source: SourceItem, identity: PlaybackIdentity, request: Int, progress: TextView) {
        val name = SourceBadges.name(source).ifBlank { source.title.lineSequence().first() }.take(150)
        worker.execute {
            try {
                val viaDeepbrid = TorBoxUsenetPlayback.deepbrid
                val report: (String) -> Unit = { line ->
                    if (request != generation) throw InterruptedException("cancelled")
                    runOnUiThread { if (request == generation) progress.text = line }
                }
                val url = if (viaDeepbrid) TorBoxUsenetPlayback.prepareDeepbrid(source.directUrl, name, store, cacheDir, report)
                    else TorBoxUsenetPlayback.prepare(source.directUrl, name, store, torbox, cacheDir, report)
                runOnUiThread {
                    if (request == generation && !isFinishing && !isDestroyed) {
                        resolvingGeneration = null; body.removeView(progress)
                        playingAddon = (if (viaDeepbrid) PlaybackDebrid.DEEPBRID_USENET else PlaybackDebrid.TORBOX_USENET) + "|" +
                            listOfNotNull(dev.pov.tv.data.AddonBadges.indexer(source.indexer)).joinToString(",")
                        playingOrigin = MediaFlowProxy.Origin.of(source).encode()
                        playingSubtitles = source.subtitles
                        play(url, identity.title, identity, "media:${identity.imdbId}:${identity.season}:${identity.episode}",
                            debridService = if (viaDeepbrid) "deepbrid" else "torbox")
                    }
                }
            } catch (error: Exception) { runOnUiThread {
                if (request == generation && !isFinishing && !isDestroyed) {
                    resolvingGeneration = null; body.removeView(progress)
                    if (error !is InterruptedException) { showError(error); focusAfterRender(request) }
                }
            } }
        }
    }

    /** Offcloud and TorBox can download a link that isn't cached; the other services cannot. */
    private fun offerTransfer(source: SourceItem, identity: PlaybackIdentity) {
        // A private tracker's torrent downloads only from its .torrent (with the passkey): TorBox streams it when it is
        // ready; Debrid-Link keeps it in its seedbox to play later. Both seed it back.
        if (source.infoHash.isNotBlank() && dev.pov.tv.data.TorrentFiles.isPrivate(source.infoHash)) {
            val connected = DebridServices.connected(store)
            when {
                "torbox" in connected ->
                    confirm(getString(R.string.t_add_this_source_to_your_x, DebridServices.name("torbox"))) { resolve(source.copy(downloadService = "torbox"), identity) }
                "debridlink" in connected -> confirm(getString(R.string.tz_download_on_debridlink)) {
                    load(generation, { LinkDebrids(store).debridLinkKeep(source.infoHash) }) { toast(getString(R.string.tz_added_to_debridlink)) }
                }
                else -> toast(getString(R.string.tz_private_torbox_only))
            }
            return
        }
        val service = DebridServices.connected(store).firstOrNull { it in DebridServices.TRANSFERS }
        // Deepbrid (no library here): the torrent is added and left downloading there, to play again when it's done.
        if (service == null && "deepbrid" in DebridServices.connected(store) && source.infoHash.isNotBlank()) {
            confirm(getString(R.string.t_download_this_on_deepbrid)) {
                load(generation, { LinkDebrids(store).deepbridKeep(source.infoHash) }) { toast(getString(R.string.t_added_to_deepbrid)) }
            }
            return
        }
        if (service == null) { toast(getString(R.string.t_this_link_isn_t_cached_on)); return }
        confirm(getString(R.string.t_add_this_source_to_your_x, DebridServices.name(service))) {
            resolve(source.copy(downloadService = service), identity)
        }
    }

    /**
     * Real-Debrid, AllDebrid and Debrid-Link cannot say in advance what is cached, so the first few links are tried
     * in order and the first cached one plays. [picked] is the row the viewer chose, offered for download if none play.
     */
    private fun resolveFirstCached(candidates: List<SourceItem>, identity: PlaybackIdentity, picked: SourceItem?) {
        if (resolvingGeneration == generation || launchingPlayer) { toast(getString(R.string.t_preparing_the_selected_source)); return }
        cancelAutoplayCountdown()
        playingSourceText = ""; playingMedia = null
        val request = generation; resolvingGeneration = request
        val progress = text(getString(R.string.t_checking_links), 14, accent); body.addView(progress, margin(-1, -2, top = 14))
        worker.execute {
            try {
                fun attempt() = resolver.prepareFirstCached(candidates, identity) { number, total, service ->
                    runOnUiThread { if (request == generation) progress.text = getString(R.string.t_checking_link_x_of_x_on, number, total, DebridServices.name(service)) }
                }
                // Real-Debrid pausing adds on the account: wait and try again (30 s, 90 s, 3 min), counting down on screen;
                // leaving the page (Back) ends it. Each try is one add, so waiting beats burning the other links.
                var found: PreparedSource.Links? = null
                val holds = listOf(30, 90, 180)
                var round = 0
                while (true) {
                    try { found = attempt(); break }
                    catch (paused: RealDebridPausedException) {
                        if (round >= holds.size) throw paused
                        for (left in holds[round] downTo 1) {
                            if (request != generation || isFinishing || isDestroyed) return@execute
                            runOnUiThread { if (request == generation) progress.text = getString(R.string.t_rd_paused_retrying_x, left) }
                            Thread.sleep(1_000)
                        }
                        round++
                    }
                }
                val prepared = found
                runOnUiThread {
                    if (request == generation && !isFinishing && !isDestroyed) {
                        resolvingGeneration = null; body.removeView(progress)
                        when {
                            prepared == null -> {
                                val tried = minOf(candidates.count { it.infoHash.isNotBlank() }, LinkDebrids.checkLimit(resolver.checkOnPlayServices()))
                                toast(getString(R.string.t_none_of_the_first_x_links, tried))
                                if (picked != null && DebridServices.connected(store).any { it in DebridServices.TRANSFERS || it == "deepbrid" }) offerTransfer(picked, identity)
                                focusAfterRender(request)
                            }
                            else -> { nextLinkNote(picked, prepared); if (prepared.files.size == 1) playLinkFile(prepared, prepared.files.single()) else navigate { linkFiles(prepared) } }
                        }
                    }
                }
            } catch (error: Exception) { runOnUiThread {
                if (request == generation && !isFinishing && !isDestroyed) { resolvingGeneration = null; body.removeView(progress); showError(error); focusAfterRender(request) }
            } }
        }
    }

    /**
     * The picked link was skipped (not cached, or a name Real-Debrid refuses) and a later one plays: say which, briefly.
     * A system toast, so it still shows once the player has opened over this screen.
     */
    private fun nextLinkNote(picked: SourceItem?, prepared: PreparedSource.Links) {
        val played = prepared.source ?: return
        if (picked == null || played === picked || TvChoiceKeys.source(played) == TvChoiceKeys.source(picked)) return
        Toast.makeText(applicationContext, getString(R.string.t_playing_the_next_link_x, SourceBadges.name(played).ifBlank { played.title }.take(80)), Toast.LENGTH_SHORT).show()
    }

    private fun linkFiles(prepared: PreparedSource.Links) {
        current = { linkFiles(prepared) }
        val identity = prepared.identity
        val name = DebridServices.name(prepared.service)
        val id = page(getString(R.string.t_choose_a_x_video, name), getString(R.string.t_choose_the_correct_file_for_x, identity.title))
        val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
        prepared.files.forEach { file ->
            choices.addChoice(TvChoiceRow(this, "${prepared.service}:${identity.imdbId}:${file.id}", file.name,
                if (file.size > 0) "${file.size / (1024 * 1024)} MB" else "$name video", palette = theme.palette) { playLinkFile(prepared, file) })
        }
        if (prepared.files.isEmpty()) body.addView(text(getString(R.string.t_no_eligible_video_files_are_available), 15, muted))
        if (pendingFocus == null) prepared.preferredFileId?.let { pendingFocus = TvFocusSnapshot("${prepared.service}:${identity.imdbId}:$it", 0) }
        focusAfterRender(id)
    }

    private fun playLinkFile(prepared: PreparedSource.Links, file: DebridFile) {
        mediaFile(file.name, file.size)
        // Check-on-play tried several links: the one that played brings its scraper's logo (Torrentio, Meteor) and its
        // add-on's MediaFlow choice, as a link tapped on a cached service does.
        prepared.source?.let { played ->
            if (playingAddon == null) playingAddon = played.scraper
            playingOrigin = MediaFlowProxy.Origin.of(played).encode()
            playingSubtitles = played.subtitles
        }
        val identity = prepared.identity
        val request = generation
        worker.execute {
            try {
                val url = resolver.streamUrl(prepared, file)
                runOnUiThread { if (request == generation && !isFinishing && !isDestroyed)
                    play(url, identity.title, identity, "media:${identity.imdbId}:${identity.season}:${identity.episode}", prepared.service) }
            } catch (error: Exception) { runOnUiThread { if (request == generation && !isFinishing && !isDestroyed) showError(error) } }
        }
    }

    /** [service] plays the link on that debrid service instead of the preferred one (chosen by holding OK on a link). */
    private fun resolve(source: SourceItem, identity: PlaybackIdentity, service: String? = null) {
        if (resolvingGeneration == generation || launchingPlayer) { toast(getString(R.string.t_preparing_the_selected_source)); return }
        // Add-on links (live channels, add-on titles) play as they are, with their own progress key and no trackers.
        addonLinkTargets[identityKey(identity)]?.let { target -> playAddonLink(source, target); return }
        cancelAutoplayCountdown()
        // A show's next episode auto-plays from the same release group when it can, so quality stays the same.
        if (identity.type == "series") LinkRules.releaseGroup(source.title)?.let { getSharedPreferences("pov_last_group", 0).edit().putString(identity.imdbId, it).apply() }
        // A Usenet season pack: offered first on this season's other episodes (and taken by auto-next).
        if (source.seasonPack) SeasonPackMemory(this).remember(identity, source)
        playingSourceText = "${source.title} · ${source.detail}"; playingMedia = playingSourceText to source.sizeBytes
        val request = generation; resolvingGeneration = request
        val progress = text(getString(R.string.t_preparing_your_video), 14, accent); body.addView(progress, margin(-1, -2, top = 14))
        if (service == null && dev.pov.tv.data.UsenetLinks.isNzb(source.directUrl) && (TorBoxUsenetPlayback.active || TorBoxUsenetPlayback.deepbrid)) {
            playTorBoxUsenet(source, identity, request, progress); return
        }
        worker.execute {
            try {
                val prepared = resolver.prepare(source, identity, service)
                runOnUiThread {
                    if (request == generation && !isFinishing && !isDestroyed) {
                        resolvingGeneration = null; body.removeView(progress)
                        // A scraper's torrent played by POV's own debrid: the scraper's logo goes before the service's in the player.
                        playingAddon = if (prepared is PreparedSource.Direct) PlaybackDebrid.tag(source) else source.scraper
                        playingIptv = source.providerId.startsWith("iptv-")
                        playingSourceName = if (playingIptv) source.provider else ""
                        playingOrigin = MediaFlowProxy.Origin.of(source).encode()
                        playingSubtitles = source.subtitles
                        when (prepared) {
                            is PreparedSource.Direct -> play(prepared.url, prepared.identity.title, prepared.identity,
                                "media:${prepared.identity.imdbId}:${prepared.identity.season}:${prepared.identity.episode}",
                                headers = prepared.headers)
                            is PreparedSource.OffcloudFiles -> {
                                if (prepared.files.size == 1) playOffcloudFile(prepared, prepared.files.single())
                                else navigate { offcloudFiles(prepared) }
                            }
                            is PreparedSource.Files -> {
                                val only = prepared.automaticFile
                                if (only != null) playPreparedFile(prepared, only)
                                else navigate { preparedFiles(prepared) }
                            }
                            is PreparedSource.Links -> {
                                if (prepared.files.size == 1) playLinkFile(prepared, prepared.files.single())
                                else navigate { linkFiles(prepared) }
                            }
                        }
                    }
                }
            } catch (error: Exception) { runOnUiThread {
                if (request == generation && !isFinishing && !isDestroyed) { resolvingGeneration = null; body.removeView(progress); showError(error); focusAfterRender(request) }
            } }
        }
    }

    private fun offcloudFiles(prepared: PreparedSource.OffcloudFiles) {
        current = { offcloudFiles(prepared) }
        val id = page(getString(R.string.t_choose_an_offcloud_video), getString(R.string.t_choose_the_correct_file_for_x, prepared.identity.title))
        val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
        val sourceKey = prepared.requestId ?: "cache:${prepared.identity.imdbId}:${prepared.identity.season}:${prepared.identity.episode}"
        prepared.files.forEach { file ->
            val focusKey = "offcloud:$sourceKey:${file.id}"
            choices.addChoice(TvChoiceRow(this, focusKey, file.name,
                if (file.size > 0) "${file.size / (1024 * 1024)} MB" else getString(R.string.t_offcloud_video),
                palette = theme.palette) { playOffcloudFile(prepared, file) })
        }
        if (pendingFocus == null) prepared.preferredFileId?.let {
            pendingFocus = TvFocusSnapshot("offcloud:$sourceKey:$it", 0)
        }
        focusAfterRender(id)
    }

    private fun playOffcloudFile(prepared: PreparedSource.OffcloudFiles, file: OffcloudFile) {
        if (!OffcloudApi(store).owns(prepared)) {
            toast(getString(R.string.t_connect_offcloud_and_select_the_source)); return
        }
        val identity = prepared.identity
        mediaFile(file.name, file.size)
        play(file.url, identity.title, identity, "media:${identity.imdbId}:${identity.season}:${identity.episode}", "offcloud")
    }

    private fun preparedFiles(prepared: PreparedSource.Files) {
        current = { preparedFiles(prepared) }
        val identity = prepared.identity
        val suffix = if (identity.type == "series") " · S${identity.season} E${identity.episode}" else ""
        val id = page(getString(R.string.t_choose_a_video_version), getString(R.string.t_choose_the_correct_file_for_x_2, identity.title, suffix))
        val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
        prepared.files.forEach { file ->
            choices.addChoice(TvChoiceRow(this, TvChoiceKeys.file(prepared.folder.kind, prepared.folder.id, file.id),
                file.name, fileSize(file), palette = theme.palette) { playPreparedFile(prepared, file) })
        }
        if (prepared.files.isEmpty()) body.addView(text(getString(R.string.t_no_eligible_video_files_are_available), 15, muted))
        if (pendingFocus == null) prepared.preferredFileId?.let { fileId ->
            pendingFocus = TvFocusSnapshot(TvChoiceKeys.file(prepared.folder.kind, prepared.folder.id, fileId), 0)
        }
        focusAfterRender(id)
    }

    private fun playPreparedFile(prepared: PreparedSource.Files, file: CloudFile) {
        mediaFile(file.name, file.size)
        val identity = prepared.identity
        prepared.accountTag?.let { tag ->
            if (!torbox.ownsTag(tag)) {
                toast(getString(R.string.t_connect_torbox_and_select_the_source)); return
            }
            val key = "media:${identity.imdbId}:${identity.season}:${identity.episode}"
            prepared.resolvedUrls[file.id]?.let { play(it, identity.title, identity, key, "torbox"); return }
            val hash = prepared.sourceInfoHash ?: run { toast(getString(R.string.t_select_the_source_again)); return }
            streamFile(prepared.folder, file, identity.title, identity, key) {
                check(torbox.ownsTag(tag)) { getString(R.string.t_the_torbox_account_changed_select_the) }
                val resolved = torbox.prepareCached(SourceItem(file.name, getString(R.string.t_torbox), hash, cached = true), identity, selectedFile = file)
                check(resolved.accountTag == tag && torbox.ownsTag(tag)) { getString(R.string.t_the_torbox_account_changed_select_the) }
                resolved.resolvedUrls.values.single()
            }
            return
        }
        streamFile(prepared.folder, file, identity.title, identity,
            "media:${identity.imdbId}:${identity.season}:${identity.episode}")
    }

    /**
     * The Library: each connected debrid cloud, and each AIOStreams library among the source providers (found from
     * their manifests). With only one of them, it opens straight away.
     */
    private fun selectedCloud() {
        val services = DebridServices.connected(store).filter { it in DebridServices.LIBRARIES }
        current = { selectedCloud() }; destination = "library"; refreshNavigation()
        val id = page(getString(R.string.t_library), getString(R.string.t_your_debrid_clouds_and_add_on))
        val providers = runCatching { SourceProviders(store).load() }.getOrDefault(emptyList())
        val nzbLibraries = streamNzbLibraries(providers)
        val altLibraries = altMountLibraries(providers)
        read(id, { AioLibrary().sources(providers) }) { libraries ->
            if (services.size + libraries.size + nzbLibraries.size + altLibraries.size == 1) {
                // Only one place to browse: open it in place of this page.
                when {
                    libraries.isNotEmpty() -> aioLibraryPage(libraries.first())
                    nzbLibraries.isNotEmpty() -> openStreamNzbLibrary(nzbLibraries.first(), replace = true)
                    altLibraries.isNotEmpty() -> openAltMountLibrary(altLibraries.first(), replace = true)
                    services.first() == "offcloud" -> offcloudCloud()
                    services.first() == "premiumize" -> premiumizeCloud(null, DebridServices.name("premiumize"))
                    else -> cloud("torrents")
                }
                return@read
            }
            if (services.isEmpty() && libraries.isEmpty() && nzbLibraries.isEmpty() && altLibraries.isEmpty()) body.addView(button(getString(R.string.t_connect_a_debrid_service_in_settings)) { navigate { debridServicesPage() } }, margin(-1, 44))
            services.forEach { service ->
                body.addView(button(getString(R.string.t_x_cloud, DebridServices.name(service))) {
                    navigate { when (service) { "offcloud" -> offcloudCloud(); "premiumize" -> premiumizeCloud(null, DebridServices.name(service)); else -> cloud("torrents") } }
                }, margin(-1, 44, bottom = 8))
            }
            libraries.forEach { library ->
                body.addView(button(getString(R.string.t_x_aiostreams_library, library.provider)) { navigate { aioLibraryPage(library) } }, margin(-1, 44, bottom = 8))
            }
            nzbLibraries.forEach { library ->
                val signedIn = streamNzbToken(library.origin) != null
                body.addView(button(getString(R.string.t_x_streamnzb_library_x, library.provider.name, if (signedIn) "" else L10n.tr(R.string.t_sign_in_2, " · sign in"))) { openStreamNzbLibrary(library) },
                    margin(-1, 44, bottom = 8))
            }
            altLibraries.forEach { library ->
                val signedIn = altMountLogin(library.origin) != null
                body.addView(button(getString(R.string.t_x_altmount_library_x, library.provider.name, if (signedIn) "" else L10n.tr(R.string.t_sign_in_2, " · sign in"))) { openAltMountLibrary(library) },
                    margin(-1, 44, bottom = 8))
            }
            focusAfterRender(id)
        }
    }

    /** A StreamNZB add-on among the source providers, and the server its dashboard (and library) runs on. */
    private data class StreamNzbSource(val provider: SourceProvider, val endpoint: String, val origin: String)

    private fun isStreamNzb(provider: SourceProvider) =
        AddonBadges.of(provider.address, provider.name) == AddonBadges.STREAMNZB || provider.address.contains("streamnzb", ignoreCase = true)

    private fun streamNzbLibraries(providers: List<SourceProvider>): List<StreamNzbSource> = providers.filter { it.enabled && isStreamNzb(it) }
        .mapNotNull { provider ->
            val endpoint = runCatching { SourceProviders.endpoint(provider.address) }.getOrNull() ?: return@mapNotNull null
            StreamNzbLibrary.origin(endpoint)?.let { StreamNzbSource(provider, endpoint, it) }
        }.distinctBy { it.origin }

    /** The saved library token, only for the server it was issued by. */
    private fun streamNzbToken(origin: String): String? =
        store.get(StreamNzbLibrary.TOKEN).takeIf { it.isNotBlank() && store.get(StreamNzbLibrary.ORIGIN) == origin }

    private fun openStreamNzbLibrary(library: StreamNzbSource, replace: Boolean = false) {
        val open = { if (replace) streamNzbLibraryPage(library) else navigate { streamNzbLibraryPage(library) } }
        if (streamNzbToken(library.origin) != null) open() else signInStreamNzb(library) { navigate { streamNzbLibraryPage(library) } }
    }

    /**
     * StreamNZB keeps its library behind the dashboard login (it is shared by every device on that server). The
     * viewer signs in once; only the token StreamNZB returns is saved, encrypted, never the password.
     */
    private fun signInStreamNzb(library: StreamNzbSource, then: () -> Unit = {}) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        content.addView(text(L10n.tr(R.string.t_sign_in_with_your_streamnzb_dashboard, "Sign in with your StreamNZB dashboard login (%1\$s). Only the sign-in token is kept on this device.", library.origin.removePrefix("https://")), 13, muted), margin(-1, -2, bottom = 8))
        val user = TvEditText(this).apply {
            hint = L10n.tr(R.string.t_streamnzb_username, "StreamNZB username"); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val password = TvEditText(this).apply {
            hint = L10n.tr(R.string.t_streamnzb_password, "StreamNZB password"); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val status = text("", 14, muted)
        content.addView(user, margin(-1, -2)); content.addView(password, margin(-1, -2, top = 8)); content.addView(status, margin(-1, -2, top = 8))
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = AlertDialog.Builder(this).setTitle(L10n.tr(R.string.t_streamnzb_library, "StreamNZB library")).setView(content)
            .setPositiveButton(L10n.tr(R.string.t_sign_in, "Sign in"), null).setNegativeButton(L10n.tr(R.string.t_cancel, "Cancel"), null).create()
        dialog.setOnDismissListener { cancelled.set(true); password.setText("") }
        dialog.show(); dialog.submitOnEnter(password)
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val name = user.text.toString().trim(); val secret = password.text.toString()
            if (name.isBlank()) { user.error = L10n.tr(R.string.t_enter_your_streamnzb_username, "Enter your StreamNZB username"); return@setOnClickListener }
            if (secret.isEmpty()) { password.error = L10n.tr(R.string.t_enter_your_streamnzb_password, "Enter your StreamNZB password"); return@setOnClickListener }
            val request = generation
            val connect = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            connect.isEnabled = false; status.text = L10n.tr(R.string.t_signing_in_to_streamnzb, "Signing in to StreamNZB…")
            worker.execute {
                try {
                    val token = StreamNzbLibrary().login(library.origin, name, secret)
                    if (cancelled.get()) return@execute
                    store.putAll(mapOf(StreamNzbLibrary.ORIGIN to library.origin, StreamNzbLibrary.TOKEN to token))
                    runOnUiThread {
                        if (request == generation && !isFinishing && !isDestroyed) {
                            if (dialog.isShowing) dialog.dismiss()
                            toast(L10n.tr(R.string.t_signed_in_to_the_streamnzb_library, "Signed in to the StreamNZB library")); then()
                        }
                    }
                } catch (error: Exception) {
                    runOnUiThread { if (dialog.isShowing) { connect.isEnabled = true; status.text = uiErrorMessage(error) } }
                }
            }
        }
    }

    /** The releases StreamNZB has kept, newest first; one plays through the StreamNZB add-on. */
    private fun streamNzbLibraryPage(library: StreamNzbSource, shown: Int = StreamNzbLibrary.PAGE) {
        current = { streamNzbLibraryPage(library, shown) }; destination = "library"; refreshNavigation()
        val id = page("${library.provider.name} library", getString(R.string.t_releases_streamnzb_has_kept_newest_first))
        val token = streamNzbToken(library.origin)
        if (token == null) {
            body.addView(button(getString(R.string.t_sign_in_to_the_streamnzb_library)) { signInStreamNzb(library) { streamNzbLibraryPage(library) } }, margin(-1, 44))
            focusAfterRender(id); return
        }
        val api = StreamNzbLibrary()
        // Null: StreamNZB no longer accepts the saved token (signed out there, or its password changed).
        read(id, {
            try {
                val all = mutableListOf<StreamNzbLibrary.Item>()
                var offset = 0; var total = Int.MAX_VALUE
                while (all.size < shown && offset < total) {
                    val next = api.page(library.origin, token, offset)
                    total = next.total; offset += StreamNzbLibrary.PAGE
                    all += next.items.filterNot { item -> all.any { it.id == item.id } }
                    if (next.total == 0) break
                }
                all to (offset < total)
            } catch (error: ApiException) { if (error.code == 401 || error.code == 403) null else throw error }
        }) { result ->
            if (result == null) {
                store.putAll(mapOf(StreamNzbLibrary.TOKEN to ""))
                body.addView(text(getString(R.string.t_streamnzb_signed_this_device_out_sign), 15, muted), margin(-1, -2, bottom = 10))
                body.addView(button(getString(R.string.t_sign_in_again)) { signInStreamNzb(library) { streamNzbLibraryPage(library) } }, margin(-1, 44))
                focusAfterRender(id); return@read
            }
            val (entries, more) = result
            if (entries.isEmpty()) body.addView(text(getString(R.string.t_nothing_in_this_library_yet_releases), 15, muted))
            val open: (StreamNzbLibrary.Item) -> Unit = { item ->
                val request = generation
                toast(getString(R.string.t_opening_x, item.release.take(60)))
                worker.execute {
                    val link = runCatching { api.link(library.endpoint, item) }.getOrNull()
                    runOnUiThread {
                        if (request != generation || isDestroyed) return@runOnUiThread
                        when {
                            link != null -> { playingAddon = AddonBadges.STREAMNZB; play(link.url, item.release, null, "", headers = link.headers) }
                            // Not offered on its own right now: the title's links, where StreamNZB lists it among the others.
                            item.contentId.startsWith("tt") -> {
                                toast(getString(R.string.t_pick_x_from_this_title_s, item.release.take(50)))
                                navigate { showSources(PlaybackIdentity(item.contentId, if (item.type == "movie") "movie" else "series", item.release, item.season, item.episode)) }
                            }
                            else -> toast(getString(R.string.t_streamnzb_has_no_playable_link_for))
                        }
                    }
                }
            }
            fun caption(item: StreamNzbLibrary.Item) = listOfNotNull(
                if (item.type != "movie" && item.season > 0 && item.episode > 0) "S${item.season} E${item.episode}" else null,
                SourceMetadata.sizeLabel(item.sizeBytes).takeIf { it.isNotBlank() }, getString(R.string.t_streamnzb_library)).joinToString(" · ")
            if (flix) libraryGrid(entries.map { item -> LibraryEntry("snzblib:${item.id}", item.release, caption(item)) { open(item) } })
            else {
                val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
                entries.forEach { item -> choices.addChoice(cloudRow("snzblib:${item.id}", item.release, caption(item)) { open(item) }) }
            }
            if (more) body.addView(button(getString(R.string.t_show_more)) { streamNzbLibraryPage(library, shown + StreamNzbLibrary.PAGE) }.apply { gravity = Gravity.CENTER },
                margin(200, 44, top = 12))
            focusAfterRender(id)
        }
    }

    /** An AltMount add-on among the source providers, and the server its WebDAV library runs on. */
    private data class AltMountSource(val provider: SourceProvider, val origin: String)

    private fun isAltMount(provider: SourceProvider) =
        AddonBadges.of(provider.address, provider.name) == AddonBadges.ALTMOUNT || provider.address.contains("altmount", ignoreCase = true)

    private fun altMountLibraries(providers: List<SourceProvider>): List<AltMountSource> = providers.filter { it.enabled && isAltMount(it) }
        .mapNotNull { provider ->
            val endpoint = runCatching { SourceProviders.endpoint(provider.address) }.getOrNull() ?: return@mapNotNull null
            AltMountLibrary.origin(endpoint)?.let { AltMountSource(provider, it) }
        }.distinctBy { it.origin }

    /** The saved WebDAV login, only for the server it was entered for. */
    private fun altMountLogin(origin: String): Pair<String, String>? {
        if (store.get(AltMountLibrary.ORIGIN) != origin) return null
        val user = store.get(AltMountLibrary.USER); val password = store.get(AltMountLibrary.PASSWORD)
        return if (user.isBlank() || password.isEmpty()) null else user to password
    }

    private fun openAltMountLibrary(library: AltMountSource, replace: Boolean = false) {
        if (altMountLogin(library.origin) != null) { if (replace) altMountLibraryPage(library) else navigate { altMountLibraryPage(library) } }
        else signInAltMount(library) { navigate { altMountLibraryPage(library) } }
    }

    /** AltMount's library is its WebDAV folders: the viewer enters the WebDAV login once (it is needed to play files). */
    private fun signInAltMount(library: AltMountSource, then: () -> Unit = {}) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        content.addView(text(L10n.tr(R.string.t_enter_altmount_s_webdav_login_x, "Enter AltMount's WebDAV login (%1\$s%2\$s). It is kept encrypted on this device and used to play library files.", library.origin.removePrefix("https://"), AltMountLibrary.ROOT), 13, muted), margin(-1, -2, bottom = 8))
        val user = TvEditText(this).apply {
            hint = L10n.tr(R.string.t_webdav_username, "WebDAV username"); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val password = TvEditText(this).apply {
            hint = L10n.tr(R.string.t_webdav_password, "WebDAV password"); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val status = text("", 14, muted)
        content.addView(user, margin(-1, -2)); content.addView(password, margin(-1, -2, top = 8)); content.addView(status, margin(-1, -2, top = 8))
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = AlertDialog.Builder(this).setTitle(L10n.tr(R.string.t_altmount_library, "AltMount library")).setView(content)
            .setPositiveButton(L10n.tr(R.string.t_connect, "Connect"), null).setNegativeButton(L10n.tr(R.string.t_cancel, "Cancel"), null).create()
        dialog.setOnDismissListener { cancelled.set(true); password.setText("") }
        dialog.show(); dialog.submitOnEnter(password)
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val name = user.text.toString().trim(); val secret = password.text.toString()
            if (name.isBlank()) { user.error = L10n.tr(R.string.t_enter_the_webdav_username, "Enter the WebDAV username"); return@setOnClickListener }
            if (secret.isEmpty()) { password.error = L10n.tr(R.string.t_enter_the_webdav_password, "Enter the WebDAV password"); return@setOnClickListener }
            val request = generation
            val connect = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            connect.isEnabled = false; status.text = L10n.tr(R.string.t_checking_altmount_s_webdav, "Checking AltMount's WebDAV…")
            worker.execute {
                try {
                    AltMountLibrary().verify(library.origin, name, secret)
                    if (cancelled.get()) return@execute
                    store.putAll(mapOf(AltMountLibrary.ORIGIN to library.origin, AltMountLibrary.USER to name, AltMountLibrary.PASSWORD to secret))
                    runOnUiThread {
                        if (request == generation && !isFinishing && !isDestroyed) {
                            if (dialog.isShowing) dialog.dismiss()
                            toast(L10n.tr(R.string.t_altmount_library_connected, "AltMount library connected")); then()
                        }
                    }
                } catch (error: Exception) {
                    runOnUiThread { if (dialog.isShowing) { connect.isEnabled = true; status.text = uiErrorMessage(error) } }
                }
            }
        }
    }

    /** AltMount's imported files, newest first; one plays straight from WebDAV. */
    private fun altMountLibraryPage(library: AltMountSource, shown: Int = AIO_LIBRARY_PAGE) {
        current = { altMountLibraryPage(library, shown) }; destination = "library"; refreshNavigation()
        val id = page("${library.provider.name} library", getString(R.string.t_files_altmount_has_imported_newest_first))
        val login = altMountLogin(library.origin)
        if (login == null) {
            body.addView(button(getString(R.string.t_connect_the_altmount_library)) { signInAltMount(library) { altMountLibraryPage(library) } }, margin(-1, 44))
            focusAfterRender(id); return
        }
        read(id, {
            try { AltMountLibrary().files(library.origin, login.first, login.second) }
            catch (error: ApiException) { if (error.code == 401 || error.code == 403) null else throw error }
        }) { files ->
            if (files == null) {
                store.putAll(mapOf(AltMountLibrary.PASSWORD to ""))
                body.addView(text(getString(R.string.t_altmount_no_longer_accepts_the_saved), 15, muted), margin(-1, -2, bottom = 10))
                body.addView(button(getString(R.string.t_connect_again)) { signInAltMount(library) { altMountLibraryPage(library) } }, margin(-1, 44))
                focusAfterRender(id); return@read
            }
            if (files.isEmpty()) body.addView(text(getString(R.string.t_nothing_in_this_library_yet_files), 15, muted))
            val headers = mapOf(getString(R.string.t_authorization) to AltMountLibrary.authorization(login.first, login.second))
            val open: (AltMountLibrary.File) -> Unit = { file ->
                playingAddon = AddonBadges.ALTMOUNT
                play(AltMountLibrary.url(library.origin, file), file.name, null, "", headers = headers)
            }
            fun caption(file: AltMountLibrary.File) = listOfNotNull(file.folder.takeIf { it.isNotBlank() },
                SourceMetadata.sizeLabel(file.sizeBytes).takeIf { it.isNotBlank() }, getString(R.string.t_altmount_library)).joinToString(" · ")
            val page = files.take(shown)
            if (flix) libraryGrid(page.map { file -> LibraryEntry("altlib:${file.path}", file.name, caption(file)) { open(file) } })
            else {
                val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
                page.forEach { file -> choices.addChoice(cloudRow("altlib:${file.path}", file.name, caption(file)) { open(file) }) }
            }
            if (files.size > shown) body.addView(button(getString(R.string.t_show_more)) { altMountLibraryPage(library, shown + AIO_LIBRARY_PAGE) }.apply { gravity = Gravity.CENTER },
                margin(200, 44, top = 12))
            focusAfterRender(id)
        }
    }

    /** An AIOStreams library: the files streamed through it (Usenet and others), with posters found from the names. */
    private fun aioLibraryPage(library: AioLibrary.Source, shown: Int = AIO_LIBRARY_PAGE) {
        current = { aioLibraryPage(library, shown) }; destination = "library"; refreshNavigation()
        val id = page("${library.provider} library", getString(R.string.t_files_in_your_aiostreams_library_newest))
        val api = AioLibrary()
        read(id, {
            // Pages of AIOStreams' size until [shown] files are loaded, or the library ends.
            val all = mutableListOf<AioLibrary.Entry>()
            while (all.size < shown) {
                val next = api.entries(library, all.size)
                all += next.filterNot { entry -> all.any { it.id == entry.id } }
                if (next.isEmpty() || next.size < AIO_LIBRARY_PAGE / 2) break
            }
            all
        }) { entries ->
            if (entries.isEmpty()) body.addView(text(getString(R.string.t_nothing_in_this_library_yet_files_2), 15, muted))
            val open: (AioLibrary.Entry) -> Unit = { entry ->
                val request = generation
                toast(getString(R.string.t_opening_x, entry.name.take(60)))
                worker.execute {
                    val link = runCatching { api.link(library, entry) }.getOrNull()
                    runOnUiThread {
                        if (request != generation || isDestroyed) return@runOnUiThread
                        if (link == null) toast(getString(R.string.t_aiostreams_has_no_playable_link_for))
                        else { playingAddon = AddonBadges.AIOSTREAMS; play(link.url, entry.name, null, "", headers = link.headers) }
                    }
                }
            }
            if (flix) libraryGrid(entries.map { entry -> LibraryEntry("aiolib:${entry.id}", entry.name, getString(R.string.t_aiostreams_library)) { open(entry) } })
            else {
                val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
                entries.forEach { entry -> choices.addChoice(cloudRow("aiolib:${entry.id}", entry.name, getString(R.string.t_aiostreams_library)) { open(entry) }) }
            }
            if (entries.size >= shown) body.addView(button(getString(R.string.t_show_more)) { aioLibraryPage(library, shown + AIO_LIBRARY_PAGE) }.apply { gravity = Gravity.CENTER },
                margin(200, 44, top = 12))
            focusAfterRender(id)
        }
    }

    private fun offcloudCloud() {
        current = { offcloudCloud() }; destination = "library"; refreshNavigation()
        val id = page(getString(R.string.t_my_offcloud), getString(R.string.t_your_offcloud_downloads_open_a_completed))
        val api = OffcloudApi(store)
        if (!api.connected()) {
            body.addView(button(getString(R.string.t_connect_offcloud_in_settings)) { navigate { debridServicesPage() } }, margin(260, 44)); return
        }
        body.addView(button(getString(R.string.t_refresh_downloads)) { offcloudCloud() }, margin(220, 44, bottom = 10))
        read(id, { api.cloud() }) { downloads ->
            if (downloads.isEmpty()) body.addView(text(getString(R.string.t_no_offcloud_downloads_yet_choose_a), 15, muted))
            val open: (OffcloudDownload) -> Unit = { download ->
                if (download.status == "downloaded") navigate { offcloudCloudFiles(download) }
                else toast(getString(R.string.t_this_download_is_x_refresh_after, download.status.ifBlank { L10n.tr(R.string.t_not_ready_2, "not ready") }))
            }
            if (flix) libraryGrid(downloads.map { download ->
                LibraryEntry("offcloud:${download.id}", download.name, if (download.status == "downloaded") getString(R.string.t_ready) else download.status.ifBlank { getString(R.string.t_not_ready) }) { open(download) }
            }) else {
                val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
                downloads.forEach { download -> choices.addChoice(cloudRow("offcloud:${download.id}", download.name, download.status) { open(download) }) }
            }
            focusAfterRender(id)
        }
    }

    /** A Premiumize cloud folder ([folderId] null: the top one): folders open, video files play. */
    private fun premiumizeCloud(folderId: String?, title: String) {
        current = { premiumizeCloud(folderId, title) }
        if (folderId == null) { destination = "library"; refreshNavigation() }
        val id = page(title, getString(R.string.t_choose_a_video_file))
        val api = LinkDebrids(store)
        read(id, { api.premiumizeFolder(folderId) }) { items ->
            val shown = items.filter { it.folder || Regex("\\.(mkv|mp4|m4v|avi|mov|webm|ts|m2ts|mpg|mpeg)$", RegexOption.IGNORE_CASE).containsMatchIn(it.name) }
            if (shown.isEmpty()) body.addView(text(getString(R.string.t_no_playable_video_files_are_available), 15, muted))
            val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
            shown.forEach { item ->
                choices.addChoice(cloudRow("premiumize:${item.id}", item.name,
                    if (item.folder) "📁" else if (item.size > 0) "${item.size / (1024 * 1024)} MB" else DebridServices.name("premiumize")) {
                    if (item.folder) navigate { premiumizeCloud(item.id, item.name) }
                    else play(item.link, item.name, null, "premiumize:${item.id}", "premiumize")
                })
            }
            focusAfterRender(id)
        }
    }

    private fun offcloudCloudFiles(download: OffcloudDownload) {
        current = { offcloudCloudFiles(download) }
        val id = page(download.name, getString(R.string.t_choose_a_video_file_from_offcloud))
        val api = OffcloudApi(store)
        read(id, { api.cloudFiles(download) }) { files ->
            val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
            if (files.isEmpty()) body.addView(text(getString(R.string.t_no_playable_video_files_in_this), 15, muted))
            files.forEach { file ->
                choices.addChoice(cloudRow("offcloud:${download.id}:${file.id}", file.name,
                    if (file.size > 0) "${file.size / (1024 * 1024)} MB" else getString(R.string.t_offcloud_video)) {
                    if (api.ownsTag(download.accountTag)) play(file.url, file.name, null, "offcloud:${download.id}:${file.id}", "offcloud")
                    else toast(getString(R.string.t_the_offcloud_account_changed_refresh_your))
                })
            }
            focusAfterRender(id)
        }
    }

    private fun cloud(kind: String) {
        current = { cloud(kind) }
        destination = "library"; refreshNavigation()
        val id = page(getString(R.string.t_my_torbox), getString(R.string.t_your_library_ready_for_the_big))
        if (!store.has("torbox.token")) { body.addView(button(getString(R.string.t_connect_torbox)) { startTorBox() }, margin(190, 44)); return }
        if (DeviceLayout.phone) phoneTabs(listOf("torrents" to getString(R.string.t_torrents), "usenet" to getString(R.string.t_usenet), "webdl" to getString(R.string.t_web)).map { (key, title) -> title to { cloud(key) } })
        else {
            val tabs = horizontalRow()
            listOf("torrents" to getString(R.string.t_torrents), "usenet" to getString(R.string.t_usenet), "webdl" to getString(R.string.t_web_downloads)).forEach { (key, title) -> tabs.addView(button(title) { cloud(key) }, margin(150, 39, right = 8)) }
        }
        read(id, { torbox.cloud(kind) }) { folders ->
            if (folders.isEmpty()) body.addView(text(getString(R.string.t_nothing_here_yet_your_torbox_downloads), 15, muted))
            if (flix) libraryGrid(folders.map { folder ->
                LibraryEntry(TvChoiceKeys.folder(folder.kind, folder.id), folder.name, if (folder.ready) getString(R.string.t_ready) else getString(R.string.t_not_ready_yet)) { navigate { cloudFolder(folder) } }
            }) else {
                val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
                folders.forEach { folder -> choices.addChoice(cloudRow(TvChoiceKeys.folder(folder.kind, folder.id),
                    folder.name, if (folder.ready) getString(R.string.t_ready_to_browse) else getString(R.string.t_not_ready_yet)) {
                    navigate { cloudFolder(folder) }
                }) }
            }
        }
    }

    private fun cloudFolder(folder: CloudFolder) {
        current = { cloudFolder(folder) }
        val id = page(folder.name, getString(R.string.t_choose_a_video_file))
        read(id, { torbox.folder(folder.kind, folder.id) }) { result ->
            val files = result.files.filter { Regex("\\.(mkv|mp4|m4v|avi|mov|webm|ts|m2ts|mpg|mpeg)$", RegexOption.IGNORE_CASE).containsMatchIn(it.name) }
            if (files.isEmpty()) body.addView(text(getString(R.string.t_no_playable_video_files_are_available), 15, muted))
            val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
            files.forEach { file -> choices.addChoice(cloudRow(TvChoiceKeys.file(result.kind, result.id, file.id),
                file.name, fileSize(file)) { cloudChoice(result, file) }) }
        }
    }

    /** Looks up catalog artwork for a download's filename; artwork hints never become playback or tracking identities. */
    private fun cloudArtworkFor(query: CloudMetadata.Query, done: (MediaItemData?) -> Unit) {
        val cacheKey = "${query.type}:${query.title}:${query.year}"
        val request = generation
        metadataWorker.execute {
            if (request != generation || Thread.currentThread().isInterrupted) return@execute
            val found = synchronized(cloudArtwork) {
                if (cloudArtwork.containsKey(cacheKey)) Result.success(cloudArtwork[cacheKey]) else runCatching {
                    val candidates = query.type?.let { catalog.search(query.title, it) } ?: catalog.searchAll(query.title).items
                    CloudMetadata.match(query, candidates)
                }.onSuccess { if (cloudArtwork.size > 200) cloudArtwork.clear(); cloudArtwork[cacheKey] = it }
            }
            runOnUiThread { if (request == generation && !isDestroyed) done(found.getOrNull()) }
        }
    }

    private class LibraryEntry(val key: String, val name: String, val caption: String, val action: () -> Unit)

    /** Flix library: downloads as landscape cards in the same four-column grid as "See all", with matched artwork. */
    private fun libraryGrid(entries: List<LibraryEntry>) {
        val width = DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2
        val count = if (DeviceLayout.phone) DeviceLayout.phoneColumns(width) else 4
        val cardWidth = (width - 6 - (count - 1) * theme.layout.cardGapDp) / count
        entries.chunked(count).forEach { chunk ->
            val row = LinearLayout(this).apply { tag = "media-grid-row"; clipChildren = false }
            body.addView(row, margin(-1, -2, top = 14))
            chunk.forEach { entry ->
                val query = CloudMetadata.query(entry.name)
                val title = query?.let { listOf(it.title, it.year).filter(String::isNotBlank).joinToString(" ") } ?: entry.name
                val card = tile(MediaItemData("", query?.type ?: "movie", title), caption = entry.caption, action = entry.action) as FrameLayout
                card.tag = entry.key; card.contentDescription = "$title, ${entry.caption}"
                row.addView(card, margin(cardWidth, cardWidth * 9 / 16, right = theme.layout.cardGapDp))
                if (query != null) cloudArtworkFor(query) { match ->
                    val address = match?.background?.ifBlank { match.poster }.orEmpty()
                    val art = ((card.getChildAt(0) as? ViewGroup)?.getChildAt(0) as? ImageView)
                    if (art != null && card.isAttachedToWindow && address.isNotBlank()) image(art, thumbnail(address))
                }
            }
        }
    }

    private fun cloudRow(key: String, filename: String, detail: String, action: () -> Unit): TvChoiceRow {
        val row = TvChoiceRow(this, key, filename, detail, palette = theme.palette, withPoster = true, action = action)
        val query = CloudMetadata.query(filename) ?: return row
        fun loadPoster() = cloudArtworkFor(query) { found ->
            if (row.isAttachedToWindow) found?.poster?.takeIf(String::isNotBlank)?.let { image(row.poster, it) }
        }
        row.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) { if (row.poster.drawable == null) loadPoster() }
            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        return row
    }
    private fun fileSize(file: CloudFile) = String.format(java.util.Locale.getDefault(), "%.2f GB", file.size.toDouble() / 1_000_000_000)

    /** Debug-only, offline fixture uses the same cards/navigation without loading any account or library. */
    private fun sourceChoiceAudit() {
        current = { sourceChoiceAudit() }
        val id = page(getString(R.string.t_source_navigation_check), getString(R.string.t_seven_synthetic_source_versions_no_account))
        val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
        repeat(7) { index ->
            val source = SourceItem(getString(R.string.t_version_x_example_movie_2026_extended, index + 1),
                getString(R.string.t_public_fixture), infoHash = String.format(java.util.Locale.ROOT, "%040x", index + 1), fileIndex = index, cached = true)
            choices.addChoice(TvChoiceRow(this, TvChoiceKeys.source(source), source.title,
                getString(R.string.t_1080p_synthetic_file_no_network), getString(R.string.t_ready_in_torbox_public_fixture), theme.palette) {
                navigate { sourceChoiceAuditFiles(index + 1) }
            })
        }
        focusAfterRender(id)
    }

    private fun sourceChoiceAuditFiles(sourceVersion: Int) {
        current = { sourceChoiceAuditFiles(sourceVersion) }
        val id = page(getString(R.string.t_choose_a_video_version), getString(R.string.t_selected_source_version_x_all_filenames, sourceVersion))
        val selection = text(getString(R.string.t_choose_a_file_version), 13, accent).apply { tag = "fixture:selection" }
        body.addView(selection, margin(-1, -2, bottom = 12))
        val choices = TvChoiceList(this); body.addView(choices, margin(-1, -2))
        repeat(7) { index ->
            choices.addChoice(TvChoiceRow(this, TvChoiceKeys.file("torrents", 1234, 101L + index),
                getString(R.string.t_file_version_x_example_movie_with, index + 1), getString(R.string.t_x_00_gb, index + 1), palette = theme.palette) {
                selection.text = getString(R.string.t_selected_file_version_x, index + 1)
            })
        }
        focusAfterRender(id)
    }

    private fun cloudChoice(folder: CloudFolder, file: CloudFile) {
        val choices = arrayOf(getString(R.string.t_play_file), getString(R.string.t_identify_movie_for_x, wetrakr.name), getString(R.string.t_identify_episode_for_x, wetrakr.name))
        AlertDialog.Builder(this).setTitle(file.name).setItems(choices) { _, choice ->
            if (choice == 0) playCloud(folder, file, null)
            else identifyCloud(folder, file, if (choice == 1) "movie" else "series")
        }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun identifyCloud(folder: CloudFolder, file: CloudFile, type: String) {
        val input = TvEditText(this).apply { hint = getString(R.string.t_search_title); setSingleLine() }
        AlertDialog.Builder(this).setTitle(getString(R.string.t_identify_x, if (type == "movie") "movie" else "show")).setView(input).setPositiveButton(getString(R.string.t_search)) { _, _ ->
            val query = input.text.toString().trim()
            if (query.isBlank()) return@setPositiveButton
            load(generation, { catalog.search(query, type) }) { items ->
                if (items.isEmpty()) { toast(getString(R.string.t_no_titles_found)); return@load }
                AlertDialog.Builder(this).setTitle(getString(R.string.t_choose_the_correct_title)).setItems(items.map { "${it.title} (${it.year})" }.toTypedArray()) { _, index ->
                    val item = items[index]; val identity = PlaybackIdentity(item.imdbId, type, item.title)
                    if (type == "movie") playCloud(folder, file, identity)
                    else load(generation, { catalog.details(item) }) { detail ->
                        chooseCloudEpisode(folder, file, detail)
                    }
                }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
        }.setNegativeButton(getString(R.string.t_cancel), null).show().submitOnEnter(input)
    }

    private fun chooseCloudEpisode(folder: CloudFolder, file: CloudFile, detail: MediaItemData) {
        val seasons = EpisodePresentation.seasons(detail.episodes)
        if (seasons.isEmpty()) { toast(getString(R.string.t_episode_information_unavailable)); return }
        AlertDialog.Builder(this).setTitle(getString(R.string.t_choose_a_season_for_x, detail.title))
            .setItems(seasons.map { if (it == 0) getString(R.string.t_specials_extras) else getString(R.string.t_season_x, it) }.toTypedArray()) { _, index ->
                val season = seasons[index]
                val episodes = detail.episodes.filter { it.season == season }.sortedBy { it.episode }
                AlertDialog.Builder(this).setTitle(if (season == 0) getString(R.string.t_choose_a_special) else getString(R.string.t_choose_a_season_x_episode, season))
                    .setItems(episodes.map { "${if (season == 0) "Special" else "Episode"} ${it.episode}  ${it.title}" }.toTypedArray()) { _, e ->
                        val episode = episodes[e]
                        val play = { playCloud(folder, file, PlaybackIdentity(detail.imdbId, "series", detail.title, season, episode.episode)) }
                        if (EpisodePresentation.future(episode.released)) searchUnreleased(play) else play()
                    }.setNeutralButton(getString(R.string.t_seasons)) { _, _ -> chooseCloudEpisode(folder, file, detail) }
                    .setNegativeButton(getString(R.string.t_cancel), null).show()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun playCloud(folder: CloudFolder, file: CloudFile, identity: PlaybackIdentity?) {
        playingSourceText = ""; mediaFile(file.name, file.size)
        streamFile(folder, file, file.name, identity, "cloud:${folder.kind}:${folder.id}:${file.id}")
    }

    private fun streamFile(folder: CloudFolder, file: CloudFile, title: String, identity: PlaybackIdentity?, key: String, resolveUrl: (() -> String)? = null) {
        if (resolvingGeneration == generation || launchingPlayer) { toast(getString(R.string.t_preparing_the_selected_file)); return }
        val request = generation; resolvingGeneration = request
        val progress = text(getString(R.string.t_preparing_your_video), 14, accent); body.addView(progress, margin(-1, -2, top = 14))
        worker.execute {
            try {
                val url = resolveUrl?.invoke() ?: torbox.streamUrl(folder.kind, folder.id, file.id)
                runOnUiThread {
                    if (request == generation && !isFinishing && !isDestroyed) {
                        resolvingGeneration = null; body.removeView(progress); play(url, title, identity, key, "torbox")
                    }
                }
            } catch (error: Exception) { runOnUiThread {
                if (request == generation && !isFinishing && !isDestroyed) {
                    resolvingGeneration = null; body.removeView(progress); showError(error); focusAfterRender(request)
                }
            } }
        }
    }

    /** Set while a link picked in the player's Streams panel is being prepared: the new link continues from here. */
    private var switchResumeMs: Long? = null

    /** The title (identityKey) Start over was pressed for: its next playback begins at 0:00, ignoring saved progress. */
    private var startOverFor: String? = null

    /** The hold-OK menu entry: the link list for [target], whose pick then plays from 0:00. */
    private fun startOverOption(target: PlaybackIdentity): Pair<String, () -> Unit> =
        getString(R.string.t_start_over) to { startOverFor = identityKey(target); navigate { showSources(target) } }

    /** Whether [identity] has a saved position, here or on the tracker, that Play would resume from. */
    private fun hasResumePoint(identity: PlaybackIdentity): Boolean {
        if ((remoteProgress[identityKey(identity)] ?: 0.0) > 0.5) return true
        return history.recent().any { recent ->
            recent.identity?.let { it.imdbId == identity.imdbId && it.season == identity.season && it.episode == identity.episode } == true &&
                recent.position > 30_000 && recent.duration > 0 && recent.position < recent.duration * 0.95
        }
    }

    private fun play(url: String, title: String, identity: PlaybackIdentity?, key: String, debridService: String? = null, resumeImmediately: Boolean = false,
                     headers: Map<String, String> = emptyMap(), live: Boolean = false, logo: String = "") {
        if (launchingPlayer) return
        if (Uri.parse(url).scheme !in setOf("https", "http")) { toast(getString(R.string.t_this_stream_did_not_return_a)); return }
        // Settings → Playback → Play with: another app on this device (Kodi, Dune HD Media Center, VLC…) plays it.
        val request = generation
        // Start over: this playback begins at 0:00 (the saved position is replaced as soon as it plays).
        val fromStart = identity != null && startOverFor == identityKey(identity) && switchResumeMs == null
        val resumeAt = if (fromStart) 0L else switchResumeMs ?: history.resume(key)
        // Cast: while a TV is connected (the phone's Cast button), the video plays there instead.
        if (Casting.connected()) {
            externalCancelled = false
            val overlay = ExternalOpeningOverlay(this, accent, title, Casting.deviceName() ?: getString(R.string.t_cast_button), identity?.imdbId.orEmpty())
            val poster = identity?.let { cachedDetails(MediaItemData(it.imdbId, it.type, it.title))?.poster }.orEmpty()
            if (Casting.play(this, CastRequest(url, headers, title, playingMedia?.first.orEmpty(), resumeAt, debridService, playingOrigin, key, identity, poster, playingSubtitles),
                status = { line, percent -> if (line.isEmpty()) { overlay.dismiss(); toast(getString(R.string.t_cast_casting_to_x, Casting.deviceName().orEmpty())) } else overlay.show(line, percent) },
                cancelled = { externalCancelled || request != generation },
                failed = { error -> overlay.dismiss(); if (request == generation) showError(error) })) {
                playingMedia = null; playingSourceText = ""; switchResumeMs = null; playingAddon = null; playingOrigin = ""; playingSubtitles = emptyList()
                if (fromStart) startOverFor = null
                BuiltInSeekPreviews.clear()
                externalOverlay = overlay
                return
            }
            overlay.dismiss()
        }
        if (ExternalPlayer.enabled(this)) {
            externalCancelled = false
            val overlay = ExternalOpeningOverlay(this, accent, title, ExternalPlayer.label(this), identity?.imdbId.orEmpty())
            if (ExternalPlayer.launch(this, url, headers, title, playingMedia?.first.orEmpty(),
                resumeAt, debridService, playingOrigin, playingSubtitles, key, identity,
                identity?.let { AutoplayLimit.runtimeMinutes(cachedDetails(MediaItemData(it.imdbId, it.type, it.title))?.runtime) }?.let { it * 60_000L },
                // A full-screen "opening" card from the moment the link is picked until the other app opens; Back cancels.
                status = { line, percent -> if (line.isEmpty()) overlay.dismiss() else overlay.show(line, percent) },
                cancelled = { externalCancelled || request != generation },
                failed = { error -> overlay.dismiss(); if (request == generation) showError(error) })) {
            playingMedia = null; playingSourceText = ""; switchResumeMs = null; playingAddon = null; playingOrigin = ""; playingSubtitles = emptyList()
            if (fromStart) startOverFor = null
            // Seek previews belong to the built-in player only: none are made for another app, and old ones are let go.
            BuiltInSeekPreviews.clear()
            externalOverlay = overlay
            return
            }
            overlay.dismiss()
        }
        ExternalPlayer.stop(this)                                     // the built-in player takes over from another app
        launchingPlayer = true; playerShown = true
        val remotePercent = if (fromStart) 0.0 else identity?.let { remoteProgress[identityKey(it)] } ?: 0.0
        if (fromStart) startOverFor = null
        val start = {
            val intent = Intent(this, PlayerActivity::class.java).putExtra("url", url).putExtra("title", title)
                .putExtra("identity", identity?.toJson()?.toString()).putExtra("key", key).putExtra("resume", resumeAt).putExtra("resume_percent", remotePercent)
                .putExtra("debrid_service", PlaybackDebrid.normalize(debridService)).putExtra("cached_playback", resumeImmediately)
                .putExtra("playback_account", LastPlayedLinks(store).scope(PlaybackDebrid.normalize(debridService)))
                .putExtra("media_name", playingMedia?.first.orEmpty()).putExtra("media_size", playingMedia?.second ?: 0L)
                .putExtra("headers", org.json.JSONObject(headers).toString()).putExtra("source_addon", playingAddon)
                .putExtra("source_origin", playingOrigin).putExtra("live", live).putExtra("single_connection", live || iptv.owns(url)).putExtra("channel_logo", logo)
                .putExtra("epg", playingGuide.takeIf { live }.orEmpty().also { playingGuide = "" })
                .putExtra("source_name", playingSourceName.also { playingSourceName = "" })
                .putExtra("keep_session", pendingGuideChannel.isNotEmpty())
                .putExtra("iptv", (playingIptv || Iptv.isIptvLink(url)).also { playingIptv = false })
                .putExtra("stream_subtitles", dev.pov.tv.data.StreamSubtitle.toJson(playingSubtitles))
            playingMedia = null; playingSourceText = ""; switchResumeMs = null; playingAddon = null; playingOrigin = ""; playingSubtitles = emptyList()
            guideSessionChannel = pendingGuideChannel; pendingGuideChannel = ""
            @Suppress("DEPRECATION")
            startActivityForResult(intent, PLAYBACK_REQUEST)
            identity?.let { searchStreamsInBackground(it) }
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
        // Built-in seek previews are made on the player's loading screen (it reads this extra); otherwise none are kept.
        if (!BuiltInPreviewPreferences(this).enabled || publicPreview || live) BuiltInSeekPreviews.clear()
        // Playback always continues where it left off; the timeline can still scrub back to the start.
        start()
    }

    private fun weTrakrPage() {
        current = { weTrakrPage() }
        destination = "wetrakr"; refreshNavigation()
        val tracker = weTrakrClient()
        val id = page(getString(R.string.t_my_x, tracker.name), getString(R.string.t_your_watchlist_your_progress_your_next))
        if (tracker.signedIn() && !tracker.enabled()) {
            body.addView(text(getString(R.string.t_x_is_switched_off_turn_it, tracker.name), 15, muted))
            body.addView(button(getString(R.string.t_open_settings)) { navigate { settings() } }, margin(210, 44, top = 10)); return
        }
        if (!tracker.connected()) { body.addView(button(getString(R.string.t_connect_x, tracker.name)) { startWeTrakr() }, margin(210, 44)); return }
        tracker.waitMessage()?.let { message -> showError(ApiException(429, message)); return }
        if (flix) { flixWeTrakrPage(id); return }
        // Start with the visual library shelves; progress rows must not push them off-screen.
        read(id, { tracker.watchlist("movie") to tracker.watchlist("series") }) { (movies, series) ->
            mediaRow(getString(R.string.t_movie_watchlist), movies); mediaRow(getString(R.string.t_tv_watchlist), series)
            likedLists(id, false)
            if (tracker.supportsLists) body.addView(button(getString(R.string.t_personal_lists)) { navigate { weTrakrLists() } }, margin(180, 42, top = 18))
            body.addView(button(getString(R.string.cal_open)) { navigate { calendarPage() } }, margin(180, 42, top = 10))
            weTrakrProgress(id)
        }
    }

    /**
     * Flix WeTrakr: the same shelves as Home. Each section has a fixed slot so they keep their order while they
     * load independently. Playing from here always searches fresh links (and resumes the saved position).
     */
    private fun flixWeTrakrPage(id: Int) {
        fun slot() = column().also { body.addView(it, margin(-1, -2)) }
        val progressSlot = slot(); val nextSlot = slot(); val calendarSlot = slot(); val movieSlot = slot(); val showSlot = slot(); val personalSlot = slot()
        val likedAnchor = slot()
        fun heading(host: LinearLayout, title: String) = host.addView(text(title, theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 6))
        read(id, { wetrakr.continueWatching() }) { progress ->
            if (progress.isEmpty()) return@read
            heading(progressSlot, getString(R.string.t_continue_watching))
            val row = horizontalRow(progressSlot)
            progress.forEach { (identity, percent) ->
                remoteProgress[identityKey(identity)] = percent
                val caption = listOf(if (identity.type == "series") "S${identity.season} E${identity.episode}" else "", "${percent.toInt()}%").filter { it.isNotBlank() }.joinToString(" · ")
                val item = MediaItemData(identity.imdbId, identity.type, identity.title)
                val open: () -> Unit = { navigate { showSources(identity) } }
                row.addView((if (resumeCards()) resumeCard(item, percent / 100, episodeLine(identity), getString(R.string.t_x_watched, percent.toInt()), open) else tile(item, wide = true, progress = percent / 100, caption = caption, action = open))
                    .apply { continueOptions(this, "", identity, identity.title) }, continueSlot())
            }
        }
        read(id, { wetrakr.nextEpisodes() }) { next ->
            if (next.isEmpty()) return@read
            heading(nextSlot, getString(R.string.t_up_next))
            val row = horizontalRow(nextSlot)
            next.forEach { identity ->
                row.addView(tile(MediaItemData(identity.imdbId, "series", identity.title), caption = "S${identity.season} E${identity.episode}") { navigate { showSources(identity) } },
                    margin(cardWidth(), theme.layout.cardHeightDp, right = theme.layout.cardGapDp))
            }
        }
        airingSoon(id, calendarSlot)
        read(id, { wetrakr.watchlist("movie") }) { mediaRow(getString(R.string.t_movie_watchlist), it, movieSlot) }
        read(id, { wetrakr.watchlist("series") }) { mediaRow(getString(R.string.t_tv_watchlist), it, showSlot) }
        if (wetrakr.supportsLists) read(id, { wetrakr.lists() }) { lists ->
            lists.forEach { (listId, title) ->
                val listSlot = column().also { personalSlot.addView(it, margin(-1, -2)) }
                read(id, { wetrakr.listItems(listId) }) { items ->
                    listSlot.setTag(R.id.pov_list_scope, "playlist:$listId")
                    mediaRow(title, items, listSlot) { navigate { personalListGrid(listId, title) } }
                }
            }
        }
        flixLikedLists(id, likedAnchor)
    }

    private fun weTrakrProgress(id: Int) {
        val host = column(); body.addView(host, margin(-1, -2, top = 12))
        read(id, { wetrakr.continueWatching() }) { progress ->
            if (progress.isNotEmpty()) {
                host.addView(text(getString(R.string.t_continue_watching_2), 20, ink, true), margin(-1, -2, bottom = 8))
                progress.forEach { (identity, percent) ->
                    remoteProgress[identityKey(identity)] = percent
                    host.addView(button(getString(R.string.t_x_x_x, identity.title, if (identity.type == "series") "  ·  S${identity.season} E${identity.episode}" else "", percent.toInt())) {
                        navigate { showSources(identity) }
                    }.apply { continueOptions(this, "", identity, identity.title) }, margin(-1, 44, bottom = 7))
                }
            }
        }
        val nextGroup = column(); body.addView(nextGroup, margin(-1, -2, top = 16))
        read(id, { wetrakr.nextEpisodes() }) { next ->
            if (next.isNotEmpty()) {
                nextGroup.addView(text(getString(R.string.t_up_next_2), 20, ink, true), margin(-1, -2, bottom = 12))
                next.forEach { identity -> nextGroup.addView(button("${identity.title}   ·   S${identity.season} E${identity.episode}") {
                    navigate { showSources(identity) }
                }, margin(-1, 44, bottom = 7)) }
            }
        }
    }

    /** The shows the calendar follows: Continue Watching and Up Next first, then the series watchlist, then watched shows. */
    private fun calendarShows(tracker: Tracker, seen: WatchedState): List<MediaItemData> {
        val ids = linkedSetOf<String>()
        runCatching { tracker.continueWatching() }.getOrDefault(emptyList()).filter { it.first.type == "series" }.forEach { ids += it.first.imdbId }
        runCatching { tracker.nextEpisodes() }.getOrDefault(emptyList()).forEach { ids += it.imdbId }
        runCatching { tracker.watchlist("series") }.getOrDefault(emptyList()).forEach { ids += it.imdbId }
        seen.episodes.forEach { ids += it.substringBefore(':') }
        return ids.map { MediaItemData(it, "series", "") }
    }

    private fun calendar() = EpisodeCalendar({ item -> catalog.details(item) })

    private fun calendarDay(day: java.time.LocalDate): String {
        val today = java.time.LocalDate.now()
        return when (day) {
            today -> getString(R.string.cal_today)
            today.plusDays(1) -> getString(R.string.cal_tomorrow)
            today.minusDays(1) -> getString(R.string.cal_yesterday)
            else -> day.format(java.time.format.DateTimeFormatter.ofPattern("EEE d MMM", java.util.Locale.getDefault()))
        }
    }

    private fun calendarTile(entry: EpisodeCalendar.Entry, withDay: Boolean): View {
        val day = calendarDay(EpisodeCalendar.day(entry.airs))
        val caption = listOfNotNull(if (withDay) day else null, "S${entry.episode.season} E${entry.episode.episode}").joinToString(" · ")
        return tile(entry.show, caption = caption) { navigate { detailsFor(entry.show, entry.identity) } }
    }

    /** "Airing soon" on the tracker page: the next week's episodes, with a way into the whole calendar. */
    private fun airingSoon(id: Int, host: LinearLayout) {
        val tracker = wetrakr; val seen = watched
        read(id, { calendar().upcoming(calendarShows(tracker, seen), days = 7, pastDays = 0) }) { entries ->
            host.addView(text(getString(R.string.cal_airing_soon), theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 6))
            if (entries.isEmpty()) host.addView(text(getString(R.string.cal_nothing_this_week), 13, muted), margin(-1, -2, bottom = 6))
            else {
                val row = horizontalRow(host)
                entries.take(30).forEach { row.addView(calendarTile(it, true), margin(cardWidth(), theme.layout.cardHeightDp, right = theme.layout.cardGapDp)) }
            }
            host.addView(button(getString(R.string.cal_open)) { navigate { calendarPage() } }, margin(200, 40, top = 6))
        }
    }

    /** The calendar: new episodes of the viewer's shows for the next 30 days, by day. */
    private fun calendarPage() {
        current = { calendarPage() }
        val tracker = weTrakrClient()
        val id = page(getString(R.string.cal_title), getString(R.string.cal_subtitle))
        if (!tracker.connected()) { body.addView(button(getString(R.string.t_connect_x, tracker.name)) { startWeTrakr() }, margin(210, 44)); return }
        val seen = watched
        read(id, { calendar().upcoming(calendarShows(tracker, seen), days = 30, pastDays = 1) }) { entries ->
            if (entries.isEmpty()) { body.addView(text(getString(R.string.cal_empty), 15, muted)); return@read }
            entries.groupBy { EpisodeCalendar.day(it.airs) }.forEach { (day, items) ->
                body.addView(text(calendarDay(day), theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 6))
                val row = horizontalRow(body)
                items.forEach { row.addView(calendarTile(it, false), margin(cardWidth(), theme.layout.cardHeightDp, right = theme.layout.cardGapDp)) }
            }
            body.addView(View(this), margin(-1, 24))
        }
    }

    private fun weTrakrLists() {
        current = { weTrakrLists() }
        val tracker = weTrakrClient()
        val id = page(getString(R.string.t_your_x_lists, tracker.name))
        read(id, { tracker.lists() }) { lists ->
            if (lists.isEmpty()) body.addView(text(getString(R.string.t_no_personal_lists_yet), 15, muted))
            lists.forEach { (listId, title) -> body.addView(button(title) {
                navigate { personalListGrid(listId, title) }
            }, margin(-1, 44, bottom = 8)) }
        }
    }

    /** Settings → Debrid services: order, switch on or off, and connect or remove each account. */
    /** Settings → Sources → MediaFlow Proxy: the viewer's own server, and which debrid services and add-ons stream through it. */
    private fun mediaFlowPage(focusTag: String? = null) {
        val keepScroll = scroller.scrollY
        current = { mediaFlowPage() }
        destination = "settings"; refreshNavigation()
        page(getString(R.string.t_mediaflow_proxy), getString(R.string.t_mediaflow_page_intro))
        val proxy = MediaFlowProxy(store)
        val saved = proxy.load()
        val server = settingsGroup(getString(R.string.t_mediaflow_server), "library")
        settingsRow(server, getString(R.string.t_mediaflow_server_address),
            if (saved.server.isBlank()) getString(R.string.t_not_set) else runCatching { java.net.URI(saved.server).host }.getOrNull().orEmpty()) {
            inputSetting(getString(R.string.t_mediaflow_server_address), getString(R.string.t_mediaflow_address_hint), saved.server) { value ->
                runCatching { proxy.saveServer(value, saved.password) }.onFailure { showError(it as? Exception ?: IllegalStateException(it.message)) }.onSuccess { mediaFlowPage("setting:" + getString(R.string.t_mediaflow_server_address)) }
            }
        }
        settingsRow(server, getString(R.string.t_mediaflow_api_password), if (saved.password.isBlank()) getString(R.string.t_not_set) else "••••••",
            getString(R.string.t_mediaflow_password_hint)) {
            inputSetting(getString(R.string.t_mediaflow_api_password), getString(R.string.t_mediaflow_password_hint), "", true) { value ->
                runCatching { proxy.saveServer(saved.server.ifBlank { error(getString(R.string.t_mediaflow_add_server_first)) }, value) }
                    .onFailure { showError(it as? Exception ?: IllegalStateException(it.message)) }.onSuccess { mediaFlowPage("setting:" + getString(R.string.t_mediaflow_api_password)) }
            }
        }
        if (saved.server.isNotBlank()) {
            settingsRow(server, getString(R.string.t_mediaflow_use_proxy), if (saved.on) getString(R.string.t_on) else getString(R.string.t_off), status = saved.on) {
                proxy.setOn(!saved.on); mediaFlowPage("setting:" + getString(R.string.t_mediaflow_use_proxy))
            }
            settingsRow(server, getString(R.string.t_mediaflow_test)) {
                load(generation, { proxy.test() }, readOnly = true) { ip -> toast(getString(R.string.t_mediaflow_connected_ip, ip)) }
            }
            settingsRow(server, getString(R.string.t_mediaflow_remove), danger = true) {
                confirm(getString(R.string.t_mediaflow_remove_confirm)) { proxy.forget(); mediaFlowPage() }
            }
        }
        val debrids = settingsGroup(getString(R.string.t_mediaflow_debrid_heading), "library")
        val linked = DebridServices.linked(store)
        if (linked.isEmpty()) debrids.addView(text(getString(R.string.t_mediaflow_no_debrid), 13, muted).apply { setPadding(dp(14), 0, dp(14), 0) }, margin(-1, -2, top = 10, bottom = 10))
        linked.forEach { id ->
            val on = id in saved.debrid
            settingsRow(debrids, DebridServices.name(id), if (on) getString(R.string.t_on) else getString(R.string.t_off),
                getString(R.string.t_mediaflow_debrid_desc), status = on) { proxy.setDebrid(id, !on); mediaFlowPage("setting:" + DebridServices.name(id)) }
        }
        val addons = settingsGroup(getString(R.string.t_mediaflow_addons_heading), "library")
        val providers = runCatching { SourceProviders(store).load() }.getOrDefault(emptyList())
        if (providers.isEmpty()) addons.addView(text(getString(R.string.t_mediaflow_no_addons), 13, muted).apply { setPadding(dp(14), 0, dp(14), 0) }, margin(-1, -2, top = 10, bottom = 10))
        providers.forEach { provider ->
            val on = provider.id in saved.addons
            settingsRow(addons, provider.name, if (on) getString(R.string.t_on) else getString(R.string.t_off),
                getString(R.string.t_mediaflow_addon_desc), status = on) { proxy.setAddon(provider.id, !on); mediaFlowPage("setting:" + provider.name) }
        }
        body.addView(text(getString(R.string.t_mediaflow_note), 11, muted).apply { setLineSpacing(dp(1).toFloat(), 1f) }, margin(-1, -2, top = 12))
        body.addView(View(this), margin(-1, 24))
        if (focusTag != null) keepPlace(generation, focusTag, keepScroll) else focusAfterRender(generation)
    }

    private fun debridServicesPage(focusTag: String? = null) {
        val keepScroll = scroller.scrollY
        current = { debridServicesPage() }
        destination = "settings"; refreshNavigation()
        page(getString(R.string.t_debrid_services), getString(R.string.t_cached_links_play_from_the_first))
        val order = DebridServices.priority(store)
        val list = settingsGroup(getString(R.string.t_services_1_plays_first), "library")
        order.forEachIndexed { index, id ->
            settingsDivider(list)
            val name = DebridServices.name(id)
            val linked = store.has(DebridServices.credential(id))
            val on = linked && DebridServices.enabled(store, id)
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(8), dp(8), dp(8)) }
            val copy = column()
            copy.addView(text("${index + 1}. $name", 14, if (on) ink else muted, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            copy.addView(text(if (!linked) getString(R.string.t_not_connected) else if (on) getString(R.string.t_on) else getString(R.string.t_off_account_kept), 11, if (on) 0xFF46D369.toInt() else muted), margin(-1, -2, top = 2))
            line.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
            fun control(label: String, tagName: String, description: String, width: Int, enabled: Boolean = true, action: () -> Unit) {
                line.addView(button(label) { if (enabled) action() }.apply {
                    gravity = Gravity.CENTER; tag = "$tagName:$id"; contentDescription = description
                    alpha = if (enabled) 1f else 0.3f; isFocusable = enabled
                }, margin(width, 38).apply { leftMargin = dp(6) })
            }
            control("▲", "debrid-up", getString(R.string.t_move_x_up, name), 46, index > 0) { DebridServices.move(store, index, -1); debridServicesPage("debrid-up:$id") }
            control("▼", "debrid-down", getString(R.string.t_move_x_down, name), 46, index < order.lastIndex) { DebridServices.move(store, index, 1); debridServicesPage("debrid-down:$id") }
            if (linked) control(if (on) getString(R.string.t_on) else getString(R.string.t_off), "debrid-on", "$name · ${if (on) "On" else "Off"}", 56) {
                DebridServices.setEnabled(store, id, !on); debridServicesPage("debrid-on:$id")
            } else line.addView(View(this), margin(56, 38).apply { leftMargin = dp(6) })
            control(if (linked) getString(R.string.t_manage_2) else getString(R.string.t_connect), "debrid-manage", if (linked) getString(R.string.t_manage_x, name) else getString(R.string.t_connect_x, name), 84) { debridActions(id) }
            list.addView(line, margin(-1, -2))
        }
        body.addView(text(getString(R.string.t_real_debrid_alldebrid_and_debrid_link) +
            getString(R.string.t_the_first_cached_one_of_the, LinkDebrids.checkLimit(DebridServices.connected(store))), 11, muted).apply {
            setLineSpacing(dp(1).toFloat(), 1f) }, margin(-1, -2, top = 12))
        body.addView(View(this), margin(-1, 24))
        if (focusTag != null) keepPlace(generation, focusTag, keepScroll) else focusAfterRender(generation)
    }

    /** Connect, replace the key of, or remove one debrid account. */
    private fun debridActions(id: String) {
        val name = DebridServices.name(id)
        val linked = store.has(DebridServices.credential(id))
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        when (id) {
            "offcloud" -> actions += (if (linked) getString(R.string.t_replace_api_key) else getString(R.string.t_connect_with_your_api_key)) to { connectOffcloud() }
            "torbox" -> {
                actions += getString(R.string.t_sign_in_with_a_code) to { startTorBox() }
                actions += (if (linked) getString(R.string.t_replace_with_an_api_key) else getString(R.string.t_paste_an_api_key)) to {
                    inputSetting(getString(R.string.t_torbox_api_key), getString(R.string.t_paste_your_own_torbox_api_key), "", true) { key -> load(generation, { torbox.setApiKey(key) }) { toast(getString(R.string.t_torbox_connected)); refreshSettings() } }
                }
            }
            else -> actions += (if (linked) getString(R.string.t_replace_api_key) else getString(R.string.t_connect_with_your_api_key)) to {
                val links = LinkDebrids(store)
                apiKeyDialog?.dismiss()
                apiKeyDialog = ApiKeyDialog(this, name, worker,
                    save = { key, cancelled -> links.setKey(id, key, cancelled) },
                    onConnected = {
                        toast("$name connected")
                        if (destination == "settings") refreshSettings()
                    }).also { it.show() }
            }
        }
        if (linked) actions += getString(R.string.t_disconnect) to {
            confirm(getString(R.string.t_disconnect_x_on_this_device, name)) {
                when (id) { "offcloud" -> OffcloudApi(store).disconnect(); "torbox" -> torbox.disconnect(); else -> LinkDebrids(store).disconnect(id) }
                DebridServices.setEnabled(store, id, true)
                refreshSettings()
            }
        }
        if (!linked && actions.size == 1) { actions.single().second(); return }
        AlertDialog.Builder(this).setTitle(name).setItems(actions.map { it.first }.toTypedArray()) { _, index -> actions[index].second() }
            .setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun easynewsActions() {
        if (Easynews.credentials(store) == null) { connectEasynews(); return }
        val on = Easynews.enabled(store)
        val actions = listOf<Pair<String, () -> Unit>>(
            (if (on) getString(R.string.t_turn_off_keep_the_login) else getString(R.string.t_turn_on)) to { Easynews.setEnabled(store, !on); refreshSettings() },
            getString(R.string.t_download_server_x, Easynews.serverLabel(store)) to { easynewsServer() },
            getString(R.string.t_connections_x, Easynews.connections(store)) to { easynewsConnections() },
            getString(R.string.t_easynews_nntp_streaming_x, if (EasynewsNntp.enabled(store)) L10n.tr(R.string.t_on, "On") else L10n.tr(R.string.t_off, "Off")) to {
                val now = !EasynewsNntp.enabled(store)
                if (now) store.put(EasynewsNntp.ON, "true") else store.remove(EasynewsNntp.ON)
                toast(if (now) getString(R.string.t_easynews_links_from_your_next_search) else getString(R.string.t_easynews_links_stream_from_the_web)); refreshSettings()
            },
            getString(R.string.t_nntp_connections_x, EasynewsNntp.connections(store)) to {
                NumberStepper.show(this, getString(R.string.t_nntp_connections), getString(R.string.t_easynews_allows_60_at_once_across),
                    EasynewsNntp.connections(store), 1..EasynewsNntp.MAX_CONNECTIONS, { if (it == 1) L10n.tr(R.string.t_1_connection, "1 connection") else L10n.tr(R.string.t_x_connections, "%1\$s connections", it) }) { count ->
                    store.put(EasynewsNntp.CONNECTIONS, count.toString()); refreshSettings()
                }
            },
            getString(R.string.t_nntp_speed_test) to { nntpSpeedTest() },
            getString(R.string.t_nntp_pipeline_x, EasynewsNntp.pipeline(store)) to {
                NumberStepper.show(this, getString(R.string.t_nntp_pipeline), getString(R.string.t_requests_kept_in_flight_per_connection, EasynewsNntp.DEFAULT_PIPELINE),
                    EasynewsNntp.pipeline(store), 1..EasynewsNntp.MAX_PIPELINE, { getString(R.string.t_pipeline_x, it) }) { depth ->
                    store.put(EasynewsNntp.PIPELINE, depth.toString()); refreshSettings()
                }
            },
            getString(R.string.t_change_login) to { connectEasynews() },
            getString(R.string.t_disconnect) to { confirm(getString(R.string.t_disconnect_easynews_on_this_device)) { Easynews.disconnect(store); Easynews.setEnabled(store, true); refreshSettings() } })
        AlertDialog.Builder(this).setTitle(getString(R.string.t_easynews_x, if (on) L10n.tr(R.string.t_on, "On") else L10n.tr(R.string.t_off, "Off"))).setItems(actions.map { it.first }.toTypedArray()) { _, index -> actions[index].second() }
            .setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /** Downloads from the Easynews news server at several connection counts and lists the speeds; takes about 90 seconds. */
    private fun nntpSpeedTest() {
        val lines = TextView(this).apply { setPadding(dp(18), dp(10), dp(18), dp(10)); textSize = 14f; setTextColor(Color.WHITE); text = getString(R.string.t_starting) }
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.t_nntp_speed_test)).setView(cappedScroll(0.6f).apply { addView(lines) })
            .setPositiveButton(getString(R.string.t_close), null).show()
        val shown = StringBuilder()
        Thread({
            EasynewsNntp.speedTest(store) { line -> runOnUiThread { if (dialog.isShowing) { shown.appendLine(line); lines.text = shown } } }
        }, "nntp-speedtest").start()
    }

    // ---- Settings → Sources → Usenet: news providers, indexers and the indexer headers ----

    private fun usenetPage(focusTag: String? = null) {
        val keepScroll = scroller.scrollY
        current = { usenetPage() }
        destination = "settings"; refreshNavigation()
        page(getString(R.string.t_usenet), getString(R.string.t_search_your_indexers_and_stream_straight))
        val providers = try { NewsProviders(store).load() } catch (error: Exception) { body.addView(text(uiErrorMessage(error), 15, muted)); emptyList() }
        val providerCard = settingsGroup(getString(R.string.t_news_providers), "library")
        if (providers.isNotEmpty()) holdHint(providerCard, getString(R.string.t_a_provider))
        linkColumns(providers.map { provider ->
            switchSettingsRow(providerCard, provider.name, if (provider.backup) getString(R.string.t_backup) else getString(R.string.t_main),
                getString(R.string.t_x_x_x_x_connections_pipeline, provider.host, provider.port, if (provider.tls) "SSL" else L10n.tr(R.string.t_no_ssl, "No SSL"), provider.connections, provider.pipelineDepth),
                provider.enabled, "provider-switch",
                toggle = { saveNewsProviders(providers.map { if (it.id == provider.id) it.copy(enabled = !provider.enabled) else it }, "provider-switch:${provider.name}") },
                menu = { newsProviderActions(provider) })
        })
        val warm = NewsProviders.warm { store.get(it) }
        settingsRow(providerCard, getString(R.string.t_warm_connections), if (warm == 0) getString(R.string.t_off) else "$warm",
            getString(R.string.t_signs_in_to_your_main_provider)) {
            val next = NewsProviders.WARM_CHOICES[(NewsProviders.WARM_CHOICES.indexOf(warm) + 1) % NewsProviders.WARM_CHOICES.size]
            store.put(NewsProviders.WARM_KEY, next.toString()); usenetPage("setting:" + getString(R.string.t_warm_connections))
        }
        // The top link's NZB downloaded while the link list is on screen, so pressing play skips that step (1–2 s).
        val prefetch = UsenetPlayback.prefetchEnabled(store)
        settingsRow(providerCard, getString(R.string.t_prefetch_top_nzb), if (prefetch) getString(R.string.t_on) else getString(R.string.t_off),
            getString(R.string.t_prefetch_top_nzb_hint)) {
            UsenetPlayback.setPrefetch(store, !prefetch); usenetPage("setting:" + getString(R.string.t_prefetch_top_nzb))
        }
        // Releases posted under the title in the audio language (or tagged with it) are often missing from the id search.
        val localSearch = dev.pov.tv.data.UsenetSearch.localSearchOn(store)
        settingsRow(providerCard, getString(R.string.t_search_audio_language), if (localSearch) getString(R.string.t_on) else getString(R.string.t_off),
            getString(R.string.t_search_audio_language_hint)) {
            store.put(dev.pov.tv.data.UsenetSearch.LOCAL_SEARCH, (!localSearch).toString()); usenetPage("setting:" + getString(R.string.t_search_audio_language))
        }
        // An article lost on every provider becomes a short glitch instead of the end of the film (5 at most per video).
        val fillHoles = store.get(dev.pov.tv.usenet.HoleFilling.SETTING) != "false"
        settingsRow(providerCard, getString(R.string.t_fill_missing_pieces), if (fillHoles) getString(R.string.t_on) else getString(R.string.t_off),
            getString(R.string.t_fill_missing_pieces_hint)) {
            store.put(dev.pov.tv.usenet.HoleFilling.SETTING, (!fillHoles).toString()); usenetPage("setting:" + getString(R.string.t_fill_missing_pieces))
        }
        settingsRow(providerCard, getString(R.string.t_add_news_provider), "", getString(R.string.t_pick_yours_from_the_list_or)) { chooseNewsProviderPreset() }
        // Play Usenet links with (TorBox and Deepbrid are experimental): the news providers, TorBox (Pro) or Deepbrid.
        fun routeLabel(value: String) = when (value) {
            dev.pov.tv.data.UsenetRoute.TORBOX -> getString(R.string.t_torbox_usenet)
            dev.pov.tv.data.UsenetRoute.DEEPBRID -> getString(R.string.t_deepbrid_usenet)
            else -> getString(R.string.t_your_news_providers)
        }
        settingsRow(providerCard, getString(R.string.t_play_usenet_links_with), routeLabel(dev.pov.tv.data.UsenetRoute.get(store)),
            getString(R.string.t_torbox_usenet_hint)) {
            val choices = dev.pov.tv.data.UsenetRoute.CHOICES
            AlertDialog.Builder(this).setTitle(getString(R.string.t_play_usenet_links_with))
                .setSingleChoiceItems(choices.map(::routeLabel).toTypedArray(), choices.indexOf(dev.pov.tv.data.UsenetRoute.get(store))) { dialog, index ->
                    val chosen = choices[index]
                    if (chosen != dev.pov.tv.data.UsenetRoute.NEWS && chosen !in DebridServices.connected(store))
                        toast(getString(R.string.t_connect_x_in_settings_first, DebridServices.name(chosen)))
                    dev.pov.tv.data.UsenetRoute.set(store, chosen)
                    TorBoxUsenetPlayback.refresh(store, DebridServices.connected(store))
                    dialog.dismiss(); usenetPage("setting:" + getString(R.string.t_play_usenet_links_with))
                }.setNegativeButton(getString(R.string.t_cancel), null).show()
        }

        val indexerConfig = NewznabIndexers(store)
        val indexers = try { indexerConfig.load() } catch (error: Exception) { body.addView(text(uiErrorMessage(error), 15, muted)); emptyList() }
        // One card per priority, saying when it is searched; without priorities, one card as before.
        val nextTier = dev.pov.tv.data.UsenetSearch.nextTierQuality(store)
        val prioritized = indexers.map { it.priority }.distinct().size > 1 || indexers.any { it.backupOnly }
        val levels = indexers.sortedWith(compareBy({ it.backupOnly }, { it.priority })).groupBy { if (it.backupOnly) -1 else it.priority }
        var indexerCard: LinearLayout? = null
        linkColumns(levels.entries.flatMapIndexed { index, (level, group) ->
            val title = when {
                !prioritized -> getString(R.string.t_indexers)
                level == -1 -> L10n.tr(R.string.t_indexers_backup_heading, "Backup · only if nothing was found above")
                index == 0 -> L10n.tr(R.string.t_indexers_first_heading, "Priority %1\$s · searched first, all together", level)
                else -> L10n.tr(R.string.t_indexers_next_heading, "Priority %1\$s · together, only if the ones above find %2\$s", level, nextTierShortfall(nextTier))
            }
            val card = settingsGroup(title, "library")
            if (index == 0) { holdHint(card, getString(R.string.t_an_indexer)); indexerCard = card }
            group.map { indexer ->
                val host = if (EasynewsIndexer.isEasynews(indexer)) getString(R.string.eni_row_detail) else runCatching { java.net.URI(indexer.url).host }.getOrNull().orEmpty()
                val today = indexerConfig.searchesToday(indexer.id)
                val limit = if (indexer.dailyLimit > 0) L10n.tr(R.string.t_x_of_x_searches_today, "%1\$s of %2\$s searches today", today, indexer.dailyLimit) else ""
                val grabs = if (indexer.dailyGrabLimit > 0) L10n.tr(R.string.t_x_of_x_grabs_today, "%1\$s of %2\$s grabs today", indexerConfig.grabsToday(indexer.id), indexer.dailyGrabLimit) else ""
                val usage = indexerConfig.usage(indexer.id).takeIf { it.isNotBlank() }?.let { getString(R.string.t_today_x, it) }.orEmpty()
                switchSettingsRow(card, indexer.name, host, listOf(limit, grabs, usage).filter { it.isNotBlank() }.joinToString(" · "),
                    indexer.enabled, "indexer-switch",
                    toggle = { saveIndexers(indexers.map { if (it.id == indexer.id) it.copy(enabled = !indexer.enabled) else it }, "indexer-switch:${indexer.name}") },
                    menu = { indexerActions(indexer) })
            }
        })
        val optionsCard = if (prioritized || indexerCard == null) settingsGroup(L10n.tr(R.string.t_indexer_search_order, "Indexer search order"), "library") else indexerCard!!
        settingsRow(optionsCard, L10n.tr(R.string.t_go_to_next_priority_when, "Go to the next priority when"), nextTierLabel(nextTier),
            L10n.tr(R.string.t_priority_how_it_works, "Hold an indexer to set its priority. Lower numbers are searched first; indexers with the same number are searched together. Backup indexers run only when nothing was found.")) {
            val choices = dev.pov.tv.data.UsenetSearch.NEXT_TIER_CHOICES
            store.put(dev.pov.tv.data.UsenetSearch.NEXT_TIER_QUALITY, choices[(choices.indexOf(nextTier) + 1) % choices.size].toString())
            usenetPage("setting:" + L10n.tr(R.string.t_go_to_next_priority_when, "Go to the next priority when"))
        }
        val indexerOptions = optionsCard
        // Usenet as a fallback: off, or searched only when the other links have nothing (at all, or at 4K / 1080p / 720p).
        val fallbackOnly = dev.pov.tv.data.UsenetSearch.fallbackOnly(store)
        val fallbackQuality = dev.pov.tv.data.UsenetSearch.fallbackQuality(store)
        settingsRow(indexerOptions, getString(R.string.t_usenet_fallback), if (fallbackOnly) nextTierLabel(fallbackQuality) else getString(R.string.t_off),
            getString(R.string.t_usenet_fallback_hint),
            status = fallbackOnly) {
            // Off → nothing found → no 4K → no 1080p → no 720p → off.
            val steps = listOf(-1, 0, 2160, 1080, 720)
            val next = steps[(steps.indexOf(if (fallbackOnly) fallbackQuality else -1) + 1) % steps.size]
            if (next < 0) { store.remove(dev.pov.tv.data.UsenetSearch.FALLBACK_ONLY); store.remove(dev.pov.tv.data.UsenetSearch.FALLBACK_QUALITY) }
            else { store.put(dev.pov.tv.data.UsenetSearch.FALLBACK_ONLY, "true"); store.put(dev.pov.tv.data.UsenetSearch.FALLBACK_QUALITY, next.toString()) }
            usenetPage("setting:" + getString(R.string.t_usenet_fallback))
        }
        settingsRow(indexerOptions, getString(R.string.t_add_indexer), "", if (providers.none { it.enabled }) getString(R.string.t_add_a_news_provider_first_indexer)
            else getString(R.string.t_pick_a_known_indexer_and_enter)) { chooseIndexerPreset() }

        val headerCard = settingsGroup(getString(R.string.t_indexer_headers), "library")
        val checked = store.get(UsenetHeaders.CHECKED).toLongOrNull()
        settingsRow(headerCard, getString(R.string.t_search_header), UsenetHeaders.query { store.get(it) }, getString(R.string.t_the_client_name_sent_with_indexer)) {
            editUsenetHeader(getString(R.string.t_search_header), UsenetHeaders.QUERY, UsenetHeaders.DEFAULT_QUERY) }
        settingsRow(headerCard, getString(R.string.t_download_header), UsenetHeaders.grab { store.get(it) }, getString(R.string.t_the_client_name_sent_when_a)) {
            editUsenetHeader(getString(R.string.t_download_header), UsenetHeaders.GRAB, UsenetHeaders.DEFAULT_GRAB) }
        settingsRow(headerCard, getString(R.string.t_update_now), if (checked == null) getString(R.string.t_not_checked_yet) else getString(R.string.t_checked) + android.text.format.DateUtils.getRelativeTimeSpanString(checked, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS),
            getString(R.string.t_moves_both_headers_to_their_tools)) { updateUsenetHeaders() }
        body.addView(View(this), margin(-1, 24))
        if (focusTag != null) keepPlace(generation, focusTag, keepScroll) else focusAfterRender(generation)
    }

    private fun saveNewsProviders(providers: List<NewsProvider>, focus: String? = null) {
        try { NewsProviders(store).save(providers); usenetPage(focus) } catch (error: Exception) { toast(uiErrorMessage(error)) }
    }

    private fun newsProviderActions(provider: NewsProvider) {
        val all = runCatching { NewsProviders(store).load() }.getOrDefault(emptyList())
        val index = all.indexOfFirst { it.id == provider.id }
        val focus = "setting:${provider.name}"
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            getString(R.string.t_edit) to { editNewsProvider(provider, null) },
            getString(R.string.t_test_the_login) to { testNewsProvider(provider) },
            getString(R.string.t_auto_tune_menu) to { chooseAutoTune(provider) },
            getString(R.string.t_allow_plain_x, getString(if (provider.allowPlain) R.string.t_on else R.string.t_off)) to {
                if (provider.allowPlain) saveNewsProviders(all.map { if (it.id == provider.id) it.copy(allowPlain = false) else it }, focus)
                else AlertDialog.Builder(this).setTitle(getString(R.string.t_allow_plain_x, getString(R.string.t_on)))
                    .setMessage(getString(R.string.t_allow_plain_warning, provider.name))
                    .setPositiveButton(getString(R.string.t_allow)) { _, _ -> saveNewsProviders(all.map { if (it.id == provider.id) it.copy(allowPlain = true) else it }, focus) }
                    .setNegativeButton(getString(R.string.t_cancel), null).show()
            },
            (if (provider.enabled) getString(R.string.t_turn_off) else getString(R.string.t_turn_on)) to { saveNewsProviders(all.map { if (it.id == provider.id) it.copy(enabled = !provider.enabled) else it }, focus) },
            (if (provider.backup) getString(R.string.t_use_as_a_main_provider) else getString(R.string.t_use_as_a_backup_only)) to { saveNewsProviders(all.map { if (it.id == provider.id) it.copy(backup = !provider.backup) else it }, focus) })
        if (index > 0) actions += getString(R.string.t_move_up_asked_earlier) to { saveNewsProviders(all.toMutableList().apply { add(index - 1, removeAt(index)) }, focus) }
        if (index in 0 until all.lastIndex) actions += getString(R.string.t_move_down_asked_later) to { saveNewsProviders(all.toMutableList().apply { add(index + 1, removeAt(index)) }, focus) }
        actions += getString(R.string.t_remove) to { confirm(getString(R.string.t_remove_x_from_this_device, provider.name)) { saveNewsProviders(all.filter { it.id != provider.id }) } }
        AlertDialog.Builder(this).setTitle(provider.name).setItems(actions.map { it.first }.toTypedArray()) { _, picked -> actions[picked].second() }
            .setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /**
     * Provider → Auto-tune: measures ports, then pipeline depths, then connection counts, a few seconds each, and saves
     * the best. The line under the results says what is being measured now, so the wait never looks frozen.
     */
    /** Provider → Auto-tune…: tick what to tune (port, pipeline, connections; all by default), then start. */
    private fun chooseAutoTune(provider: NewsProvider) {
        val rounds = PipelineAutoTune.Round.entries
        val labels = arrayOf(getString(R.string.t_auto_tune_round_port), getString(R.string.t_auto_tune_round_pipeline), getString(R.string.t_auto_tune_round_connections))
        val ticked = booleanArrayOf(true, true, true)
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.t_auto_tune_choose, provider.name))
            .setMultiChoiceItems(labels, ticked) { _, index, on -> ticked[index] = on }
            .setPositiveButton(getString(R.string.t_auto_tune_start)) { _, _ ->
                val chosen = rounds.filterIndexed { index, _ -> ticked[index] }.toSet()
                if (chosen.isNotEmpty()) autoTunePipeline(provider, chosen)
            }
            .setNegativeButton(getString(R.string.t_cancel), null).show()
        dialog.listView?.setOnItemClickListener { _, _, index, _ ->
            ticked[index] = !ticked[index]; dialog.listView.setItemChecked(index, ticked[index])
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = ticked.any { it }
        }
    }

    private fun autoTunePipeline(provider: NewsProvider, rounds: Set<PipelineAutoTune.Round>) {
        val shown = StringBuilder(getString(R.string.t_auto_tune_about)).appendLine().appendLine()
        var testing = ""
        val lines = TextView(this).apply { setPadding(dp(18), dp(10), dp(18), dp(10)); textSize = 14f; setTextColor(Color.WHITE); text = shown }
        // At most 60% of the screen: a long run used to grow the window past the bottom and cut off Share and Close.
        val results = cappedScroll(0.6f).apply { addView(lines) }
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        // The full record for Share (phone): every step with its first-article time and failures, why rounds ended.
        val report = StringBuilder().appendLine("Nabrio ${BuildConfig.VERSION_NAME} auto-tune · ${provider.name} (${provider.host})")
            .appendLine("Was: port ${provider.port}${if (provider.tls) " SSL" else ""} · pipeline ${provider.pipelineDepth} · ${provider.connections} connections")
        val builder = AlertDialog.Builder(this).setTitle(getString(R.string.t_auto_tune_x, provider.name)).setView(results)
            .setPositiveButton(getString(R.string.t_close), null).setOnDismissListener { stop.set(true); autoTuneDialog = null }
        // Phones share the results (a phone's own log may show none of them); a TV has nowhere to send them.
        if (DeviceLayout.phone) builder.setNeutralButton(getString(R.string.t_share), null)
        val dialog = builder.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            val text = synchronized(report) { report.toString() }
            runCatching { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), getString(R.string.t_share))) }
        }
        fun log(line: String) { synchronized(report) { report.appendLine(line) } }
        autoTuneDialog = dialog
        // The newest line stays in view as results come in.
        fun show() { lines.text = if (testing.isEmpty()) shown else "$shown$testing"; results.post { results.fullScroll(View.FOCUS_DOWN) } }
        fun add(line: String) = runOnUiThread { if (dialog.isShowing) { testing = ""; shown.appendLine(line); show() } }
        fun now(line: String) = runOnUiThread { if (dialog.isShowing) { testing = line; show() } }
        UsenetSessions.close()                                        // a paused stream's connections would share the account
        fun ssl(on: Boolean) = if (on) "SSL" else getString(R.string.t_no_ssl)
        Thread({
            // Reading the saved article lists unzips whole NZBs: off the main thread.
            val articles = PipelineAutoTune.articles(cacheDir)
            if (articles == null) { add(getString(R.string.t_auto_tune_no_articles)); return@Thread }
            val result = PipelineAutoTune.run(provider, articles, rounds, { stop.get() },
                onTesting = { setting, step ->
                    now(if (setting.round == 0) getString(R.string.t_auto_tune_testing_port, setting.port, ssl(setting.tls), step)
                        else getString(R.string.t_auto_tune_testing, setting.depth, setting.connections, step)) },
                onStep = { step ->
                    log("round ${step.setting.round}: port ${step.port}${if (step.tls) " SSL" else ""} · pipeline ${step.depth} · ${step.connections} connections: " +
                        "%.1f Mbps, first article ${step.firstMs} ms, ${step.failed} failed".format(step.mbps))
                    add((if (step.setting.round == 0) getString(R.string.t_auto_tune_port_result, step.port, ssl(step.tls), "%.0f".format(step.mbps), step.firstMs)
                        else getString(R.string.t_auto_tune_result, step.depth, step.connections, "%.0f".format(step.mbps))) +
                        if (step.failed > 0) " · " + getString(R.string.t_auto_tune_missing, step.failed) else "") },
                onLimit = { allowed -> log("limit: $allowed connections"); add(getString(R.string.t_auto_tune_limit, allowed)) },
                onFailed = { setting, failure, message ->
                    log("round ${setting.round}: port ${setting.port}${if (setting.tls) " SSL" else ""} · pipeline ${setting.depth} · ${setting.connections} connections: $failure $message")
                    val why = when (failure) {
                        PipelineAutoTune.Failure.TOO_SLOW -> getString(R.string.t_auto_tune_too_slow)
                        PipelineAutoTune.Failure.MISSING -> getString(R.string.t_auto_tune_articles_missing)
                        else -> message.take(80)
                    }
                    add(if (setting.round == 0) getString(R.string.t_auto_tune_port_failed, setting.port, ssl(setting.tls), why)
                        else getString(R.string.t_auto_tune_failed, setting.depth, setting.connections, why)) },
                onStop = { reason ->
                    log("connections round stopped: $reason")
                    add(getString(when (reason) {
                        PipelineAutoTune.Stop.LIMIT -> R.string.t_auto_tune_stop_limit
                        PipelineAutoTune.Stop.NOT_HELPING -> R.string.t_auto_tune_stop_not_helping
                        PipelineAutoTune.Stop.TOO_SLOW -> R.string.t_auto_tune_stop_too_slow
                        PipelineAutoTune.Stop.FAILED -> R.string.t_auto_tune_stop_failed
                    })) })
            if (stop.get()) return@Thread
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result == null) { log("nothing saved"); add(getString(R.string.t_auto_tune_none)); return@runOnUiThread }
                fun save() {
                    val all = runCatching { NewsProviders(store).load() }.getOrDefault(emptyList())
                    saveNewsProviders(all.map { if (it.id == provider.id) it.copy(port = result.port, tls = result.tls, pipelineDepth = result.depth, connections = result.connections) else it },
                        "setting:${provider.name}")
                    UsenetLog.i("auto-tune: ${provider.name} saved port ${result.port}${if (result.tls) " SSL" else ""} · pipeline ${result.depth} · " +
                        "${result.connections} connections (%.1f Mbps); was port ${provider.port} · pipeline ${provider.pipelineDepth} · ${provider.connections} connections".format(result.mbps))
                    log("saved: port ${result.port}${if (result.tls) " SSL" else ""} · pipeline ${result.depth} · ${result.connections} connections " +
                        "(%.1f Mbps)${if (result.unsteady) " · UNSTEADY, saved anyway" else ""}".format(result.mbps))
                }
                result.plainFaster?.let { plain -> add(getString(R.string.t_auto_tune_plain_faster, plain.port, "%.0f".format(plain.mbps))) }
                if (!result.unsteady) {
                    save()
                    add(getString(R.string.t_auto_tune_best_port, result.port, ssl(result.tls), result.depth, result.connections, "%.0f".format(result.mbps),
                        provider.port, provider.pipelineDepth, provider.connections))
                    return@runOnUiThread
                }
                // An unsteady run is mostly luck: nothing changes unless the viewer chooses to save it.
                add(getString(R.string.t_auto_tune_best_unsaved, result.port, ssl(result.tls), result.depth, result.connections, "%.0f".format(result.mbps)))
                add(getString(R.string.t_auto_tune_unsteady))
                log("UNSTEADY: best measured port ${result.port}${if (result.tls) " SSL" else ""} · pipeline ${result.depth} · ${result.connections} connections " +
                    "(%.1f Mbps), not saved unless chosen".format(result.mbps))
                AlertDialog.Builder(this).setTitle(getString(R.string.t_auto_tune_x, provider.name))
                    .setMessage(getString(R.string.t_auto_tune_unsteady_ask, result.depth, result.connections, result.port,
                        provider.pipelineDepth, provider.connections, provider.port))
                    .setPositiveButton(getString(R.string.t_auto_tune_keep_current)) { _, _ -> log("kept the current settings"); add(getString(R.string.t_auto_tune_kept)) }
                    .setNegativeButton(getString(R.string.t_auto_tune_save_anyway)) { _, _ ->
                        save()
                        add(getString(R.string.t_auto_tune_best_port, result.port, ssl(result.tls), result.depth, result.connections, "%.0f".format(result.mbps),
                            provider.port, provider.pipelineDepth, provider.connections))
                    }.show()
            }
        }, "pipeline-autotune").start()
    }

    /** A ScrollView no taller than [share] of the screen, for dialogs whose text keeps growing. */
    private fun cappedScroll(share: Float): ScrollView = object : ScrollView(this) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = (resources.displayMetrics.heightPixels * share).toInt()
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) cap else minOf(cap, size)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }

    private fun testNewsProvider(provider: NewsProvider) {
        toast(getString(R.string.t_signing_in_to_x, provider.name))
        worker.execute {
            val result = try {
                val took = dev.pov.tv.usenet.Nntp.check(dev.pov.tv.usenet.NntpServer(provider.host, provider.port, provider.tls, provider.user, provider.password))
                getString(R.string.t_x_signed_in_x_ms, provider.name, took)
            } catch (error: Exception) { "${provider.name}: ${error.message ?: "couldn't connect"}" }
            runOnUiThread { if (!isFinishing && !isDestroyed) toast(result) }
        }
    }

    private fun chooseNewsProviderPreset() {
        val presets = NewsProviders.PRESETS
        val labels = (listOf(getString(R.string.t_custom_any_server)) + presets.map { it.name }).toTypedArray()
        AlertDialog.Builder(this).setTitle(getString(R.string.t_add_news_provider)).setItems(labels) { _, picked ->
            editNewsProvider(null, presets.getOrNull(picked - 1))
        }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /**
     * A form that may scroll, with its status line (Test results, errors) pinned underneath it, just above the dialog's
     * buttons, so the answer to Test is always in view without scrolling.
     */
    private fun formWithStatus(form: View, status: TextView): View = column().apply {
        status.maxLines = 3
        // On a TV the keyboard slides over the dialog (the form keeps its size); a phone's form shrinks to stay above it.
        addView(CappedScroll(this@MainActivity, resources.displayMetrics.heightPixels * 58 / 100, reserve = dp(64), followKeyboard = DeviceLayout.phone)
            .apply { addView(form) }, margin(-1, -2))
        addView(status, margin(-1, -2).apply { setMargins(dp(18), dp(4), dp(18), dp(4)) })
    }

    /** TV: the window pans to the field being typed in instead of squeezing the form; phone: resize above the keyboard. */
    private fun formInputMode() = if (DeviceLayout.phone) android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        else android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN

    /** A form field with its name in small type above it: the hint inside disappears once the field holds text. */
    private fun captioned(field: View): View = column().apply {
        val caption = (field as? TextView)?.takeIf { it !is android.widget.CheckBox }?.hint?.toString()?.substringBefore(" (")
        // The usual dialog box keeps 24 dp clear on each side (meant for full-width fields); in a captioned form the
        // box fills its column so the text has room and every box lines up with its caption.
        if (field is android.widget.EditText) field.background = getDrawable(R.drawable.pov_dialog_field_tight)
        addView(text(caption ?: " ", 12, muted), margin(-1, -2).apply { leftMargin = dp(4) })
        addView(field, margin(-1, -2))
    }

    private fun usenetField(hint: String, value: String, type: Int) = TvEditText(this).apply {
        this.hint = hint; setSingleLine(); inputType = type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS; setText(value)
    }

    /** Add or edit a news provider: any server, port, SSL on or off, and how many connections to use. */
    private fun editNewsProvider(provider: NewsProvider?, preset: NewsProviders.Preset?) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        // Easynews members already gave this app their login: offer it for the Easynews news server.
        val easynews = if (provider == null && preset?.name == "Easynews") Easynews.credentials(store) else null
        val name = usenetField(getString(R.string.t_name), provider?.name ?: preset?.name.orEmpty(), plain)
        val host = usenetField(getString(R.string.t_server_address_news_example_com), provider?.host ?: preset?.host.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val port = usenetField(getString(R.string.t_port), (provider?.port ?: preset?.port ?: 563).toString(), InputType.TYPE_CLASS_NUMBER)
        val user = usenetField(getString(R.string.t_username), provider?.user ?: easynews?.first.orEmpty(), plain)
        val password = usenetField(getString(R.string.t_password), provider?.password ?: easynews?.second.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val suggested = minOf(NewsProviders.DEFAULT_CONNECTIONS, preset?.maxConnections ?: NewsProviders.DEFAULT_CONNECTIONS)
        val connections = usenetField(getString(R.string.t_connections), (provider?.connections ?: suggested).toString(), InputType.TYPE_CLASS_NUMBER)
        val pipeline = usenetField(getString(R.string.t_pipeline_default_x_1_x, NewsProviders.DEFAULT_PIPELINE_DEPTH, NewsProviders.MAX_PIPELINE_DEPTH), (provider?.pipelineDepth ?: NewsProviders.DEFAULT_PIPELINE_DEPTH).toString(), InputType.TYPE_CLASS_NUMBER)
        val tls = android.widget.CheckBox(this).apply { text = "SSL"; isChecked = provider?.tls ?: true; setTextColor(ink) }
        val backup = android.widget.CheckBox(this).apply { text = getString(R.string.t_backup_only_fills_in_what_the); isChecked = provider?.backup ?: false; setTextColor(ink) }
        // Switching SSL moves a standard port to its counterpart; a custom port is left alone.
        tls.setOnCheckedChangeListener { _, on -> when (port.text.toString()) { "563", "443" -> if (!on) port.setText("119"); "119", "23", "80" -> if (on) port.setText("563") } }
        val status = text((preset?.let { getString(R.string.t_x_allows_up_to_x_connections, it.name, it.maxConnections) } ?: getString(R.string.t_connections_1_x, NewsProviders.MAX_CONNECTIONS)) +
            getString(R.string.t_ssl_uses_port_563_119_without), 13, muted)
        // Two fields to a row, so the whole form and its buttons fit a TV screen.
        fun row(vararg views: Pair<View, Float>) = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            views.forEachIndexed { index, (view, share) -> addView(view, LinearLayout.LayoutParams(0, -2, share).apply { if (index > 0) leftMargin = dp(8) }) }
        }
        // Wide screens (TV): one grid of three equal columns, so every box lines up and Pipeline shows without scrolling.
        //   Name     | Server address (two columns)
        //   Port     | Username | Password
        //   Connections | Pipeline | SSL
        if (resources.configuration.screenWidthDp >= 720) {
            val grid = android.widget.GridLayout(this).apply { columnCount = 3 }
            // Each box gets a small caption above it: a field's hint disappears once it holds text ("20", "2").
            fun cell(field: View, row: Int, column: Int, span: Int = 1) = grid.addView(captioned(field), android.widget.GridLayout.LayoutParams(
                android.widget.GridLayout.spec(row), android.widget.GridLayout.spec(column, span, 1f)).apply {
                width = 0; setMargins(dp(4), dp(3), dp(4), dp(3)); setGravity(Gravity.FILL_HORIZONTAL or Gravity.CENTER_VERTICAL) })
            cell(name, 0, 0); cell(host, 0, 1, 2)
            cell(port, 1, 0); cell(user, 1, 1); cell(password, 1, 2)
            cell(connections, 2, 0); cell(pipeline, 2, 1); cell(tls, 2, 2)
            tls.gravity = Gravity.CENTER_VERTICAL
            content.addView(grid, margin(-1, -2))
        } else {
            content.addView(name, margin(-1, -2))
            content.addView(row(host to 3f, port to 1f), margin(-1, -2, top = 4))
            content.addView(row(user to 1f, password to 1f), margin(-1, -2, top = 4))
            content.addView(row(connections to 1f, pipeline to 1f), margin(-1, -2, top = 4))
            content.addView(tls, margin(-1, -2))
        }
        content.addView(backup, margin(-1, -2))
        val dialog = AlertDialog.Builder(this).setTitle(if (provider == null) getString(R.string.t_add_news_provider) else getString(R.string.t_edit_x, provider.name))
            .setView(formWithStatus(content, status))
            .setPositiveButton(getString(R.string.t_save), null).setNegativeButton(getString(R.string.t_cancel), null).setNeutralButton(getString(R.string.t_test), null).create()
            .apply { window?.setSoftInputMode(formInputMode()) }
        dialog.setOnDismissListener { password.setText("") }
        dialog.show()
        // Three columns of boxes need more room than the usual dialog width on a TV.
        if (resources.configuration.screenWidthDp >= 720)
            dialog.window?.setLayout(resources.displayMetrics.widthPixels * 62 / 100, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        fun typed(): NewsProvider {
            val made = NewsProviders.create(name.text.toString(), host.text.toString(), port.text.toString().trim().toIntOrNull() ?: 0, tls.isChecked,
                user.text.toString(), password.text.toString(), connections.text.toString().trim().toIntOrNull() ?: 0, backup.isChecked, pipeline.text.toString().trim().toIntOrNull() ?: 0)
            return if (provider == null) made else made.copy(id = provider.id, enabled = provider.enabled)
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            val candidate = try { typed() } catch (error: Exception) { status.text = uiErrorMessage(error); return@setOnClickListener }
            status.text = getString(R.string.t_signing_in)
            worker.execute {
                val result = try {
                    getString(R.string.t_signed_in_x_ms_save_to, dev.pov.tv.usenet.Nntp.check(dev.pov.tv.usenet.NntpServer(candidate.host, candidate.port, candidate.tls, candidate.user, candidate.password)))
                } catch (error: Exception) { error.message ?: getString(R.string.t_couldn_t_connect) }
                runOnUiThread { if (dialog.isShowing) status.text = result }
            }
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            try {
                val saved = typed()
                val config = NewsProviders(store)
                val existing = config.load()
                config.save(if (provider == null) existing + saved else existing.map { if (it.id == provider.id) saved else it })
                dialog.dismiss(); usenetPage("setting:${saved.name}")
            } catch (error: Exception) { status.text = uiErrorMessage(error) }
        }
    }

    private fun saveIndexers(indexers: List<NewznabIndexer>, focus: String? = null) {
        try { NewznabIndexers(store).save(indexers); usenetPage(focus) } catch (error: Exception) { toast(uiErrorMessage(error)) }
    }

    private fun indexerActions(indexer: NewznabIndexer) {
        val all = runCatching { NewznabIndexers(store).load() }.getOrDefault(emptyList())
        val focus = "setting:${indexer.name}"
        val actions = listOf<Pair<String, () -> Unit>>(
            getString(R.string.t_edit) to { if (EasynewsIndexer.isEasynews(indexer)) editEasynewsIndexer(indexer) else editIndexer(indexer, null) },
            getString(R.string.t_test) to {
                toast(getString(R.string.t_asking_x, indexer.name))
                worker.execute {
                    val result = try { "${indexer.name}: " + if (EasynewsIndexer.isEasynews(indexer)) EasynewsIndexer.test(indexer) else Newznab().test(indexer, UsenetHeaders.query { store.get(it) }) } catch (error: Exception) { "${indexer.name}: ${error.message ?: L10n.tr(R.string.t_no_answer_lower, "no answer")}" }
                    runOnUiThread { if (!isFinishing && !isDestroyed) toast(result) }
                }
            },
            (if (indexer.enabled) getString(R.string.t_turn_off) else getString(R.string.t_turn_on)) to { saveIndexers(all.map { if (it.id == indexer.id) it.copy(enabled = !indexer.enabled) else it }, focus) },
            L10n.tr(R.string.t_priority_x, "Priority %1\$s", indexer.priority) to {
                NumberStepper.show(this, L10n.tr(R.string.t_priority_of_x, "Priority of %1\$s", indexer.name),
                    L10n.tr(R.string.t_priority_stepper_detail, "Lower numbers are searched first. Indexers with the same number are searched together."),
                    indexer.priority, 1..dev.pov.tv.data.NewznabIndexers.MAX_PRIORITY, { L10n.tr(R.string.t_priority_x, "Priority %1\$s", it) }) { level ->
                    saveIndexers(all.map { if (it.id == indexer.id) it.copy(priority = level, backupOnly = false) else it }, focus)
                }
            },
            (if (indexer.dailyLimit > 0) L10n.tr(R.string.t_daily_limit_x, "Daily search limit · %1\$s", indexer.dailyLimit)
                else L10n.tr(R.string.t_daily_limit_off, "Daily search limit · Off")) to {
                NumberStepper.show(this, L10n.tr(R.string.t_daily_search_limit, "Daily search limit"),
                    L10n.tr(R.string.t_daily_limit_detail, "After this many searches today, the indexer is skipped until tomorrow, like NZBHydra2. It is also skipped when it says its own daily limit is used up."),
                    indexer.dailyLimit, 0..dev.pov.tv.data.NewznabIndexers.MAX_DAILY_LIMIT,
                    { if (it == 0) L10n.tr(R.string.t_no_limit_2, "No limit") else L10n.tr(R.string.t_x_searches_a_day, "%1\$s searches a day", it) }) { limit ->
                    saveIndexers(all.map { if (it.id == indexer.id) it.copy(dailyLimit = limit) else it }, focus)
                }
            },
            (if (indexer.dailyGrabLimit > 0) L10n.tr(R.string.t_daily_grab_limit_x, "Daily grab limit · %1\$s", indexer.dailyGrabLimit)
                else L10n.tr(R.string.t_daily_grab_limit_off, "Daily grab limit · Off")) to {
                NumberStepper.show(this, L10n.tr(R.string.t_daily_grab_limit, "Daily grab limit"),
                    L10n.tr(R.string.t_daily_grab_limit_detail, "A grab is the NZB download when you press play; resuming from this device costs none. After this many today, the indexer is left out of searches until tomorrow, as its links couldn't play. Free tiers often allow fewer grabs than searches."),
                    indexer.dailyGrabLimit, 0..dev.pov.tv.data.NewznabIndexers.MAX_DAILY_LIMIT,
                    { if (it == 0) L10n.tr(R.string.t_no_limit_2, "No limit") else L10n.tr(R.string.t_x_grabs_a_day, "%1\$s grabs a day", it) }) { limit ->
                    saveIndexers(all.map { if (it.id == indexer.id) it.copy(dailyGrabLimit = limit) else it }, focus)
                }
            },
            (if (indexer.backupOnly) L10n.tr(R.string.t_use_as_a_main_indexer, "Use as a main indexer") else L10n.tr(R.string.t_use_only_as_backup_free_tier, "Use only as backup (free tier)")) to {
                saveIndexers(all.map { if (it.id == indexer.id) it.copy(backupOnly = !indexer.backupOnly) else it }, focus) },
            getString(R.string.t_remove) to { confirm(getString(R.string.t_remove_x_from_this_device, indexer.name)) { saveIndexers(all.filter { it.id != indexer.id }) } })
        AlertDialog.Builder(this).setTitle(indexer.name).setItems(actions.map { it.first }.toTypedArray()) { _, picked -> actions[picked].second() }
            .setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun nextTierLabel(quality: Int) = when (quality) {
        2160 -> L10n.tr(R.string.t_next_tier_no_4k, "No 4K yet")
        1080 -> L10n.tr(R.string.t_next_tier_no_1080, "No 1080p or better yet")
        720 -> L10n.tr(R.string.t_next_tier_no_720, "No 720p or better yet")
        else -> L10n.tr(R.string.t_next_tier_nothing, "Nothing found yet")
    }

    /** What makes the next priority run, for its heading ("no 1080p or better"). */
    private fun nextTierShortfall(quality: Int) = when (quality) {
        2160 -> L10n.tr(R.string.t_shortfall_4k, "no 4K")
        1080 -> L10n.tr(R.string.t_shortfall_1080, "no 1080p or better")
        720 -> L10n.tr(R.string.t_shortfall_720, "no 720p or better")
        else -> L10n.tr(R.string.t_shortfall_nothing, "nothing")
    }

    private fun chooseIndexerPreset() {
        val presets = NewznabIndexers.PRESETS
        val labels = (listOf(getString(R.string.t_generic_newznab_any_address), getString(R.string.eni_preset)) + presets.map { it.name }).toTypedArray()
        AlertDialog.Builder(this).setTitle(getString(R.string.t_add_indexer)).setItems(labels) { _, picked ->
            if (picked == 1) editEasynewsIndexer(null) else editIndexer(null, presets.getOrNull(picked - 2))
        }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /**
     * Add or edit Easynews as an indexer: its own login (the Easynews section's is offered when adding), searched like
     * any indexer, with the videos downloaded by the news providers.
     */
    private fun editEasynewsIndexer(indexer: NewznabIndexer?) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val saved = indexer?.let(EasynewsIndexer::credentials) ?: Easynews.credentials(store)
        val name = usenetField(getString(R.string.t_name), indexer?.name ?: "Easynews", plain)
        val user = usenetField(getString(R.string.t_username), saved?.first.orEmpty(), plain)
        val password = usenetField(getString(R.string.t_password), saved?.second.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val status = text(getString(R.string.eni_hint), 13, muted)
        content.addView(captioned(name), margin(-1, -2)); content.addView(captioned(user), margin(-1, -2, top = 4)); content.addView(captioned(password), margin(-1, -2, top = 4))
        val dialog = AlertDialog.Builder(this).setTitle(if (indexer == null) getString(R.string.eni_preset) else getString(R.string.t_edit_x, indexer.name))
            .setView(formWithStatus(content, status))
            .setPositiveButton(getString(R.string.t_save), null).setNegativeButton(getString(R.string.t_cancel), null).setNeutralButton(getString(R.string.t_test), null).create()
            .apply { window?.setSoftInputMode(formInputMode()) }
        dialog.show()
        (if (user.text.isNullOrBlank()) user else name).requestFocus()
        fun typed(): NewznabIndexer {
            val made = EasynewsIndexer.create(name.text.toString(), user.text.toString(), password.text.toString())
            return if (indexer == null) made else indexer.copy(name = made.name, apiKey = made.apiKey)
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            val candidate = try { typed() } catch (error: Exception) { status.text = uiErrorMessage(error); return@setOnClickListener }
            status.text = getString(R.string.t_asking_x, "Easynews")
            worker.execute {
                val result = try { EasynewsIndexer.test(candidate) + getString(R.string.t_save_to_keep_it) } catch (error: Exception) { error.message ?: getString(R.string.t_no_answer) }
                runOnUiThread { if (dialog.isShowing) status.text = result }
            }
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            try {
                val made = typed()
                val config = NewznabIndexers(store)
                val existing = config.load()
                require(existing.none { EasynewsIndexer.isEasynews(it) && it.apiKey == made.apiKey && it.id != made.id }) { getString(R.string.t_this_indexer_is_already_saved) }
                config.save(if (indexer == null) existing + made else existing.map { if (it.id == indexer.id) made else it })
                dialog.dismiss(); usenetPage("setting:${made.name}")
            } catch (error: Exception) { status.text = uiErrorMessage(error) }
        }
    }

    /** Add or edit an indexer: a known one with its API key, or any Newznab address. */
    private fun editIndexer(indexer: NewznabIndexer?, preset: NewznabIndexers.Preset?) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val name = usenetField(getString(R.string.t_name), indexer?.name ?: preset?.name?.substringBefore(" (").orEmpty(), plain)
        val address = usenetField(getString(R.string.t_api_address_https_api_example_com), indexer?.url ?: preset?.url.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val key = usenetField(if (preset?.keyOptional == true) getString(R.string.t_api_key_optional_here) else getString(R.string.t_api_key), indexer?.apiKey.orEmpty(), plain)
        val status = text(when {
            preset == null -> if (indexer == null) getString(R.string.t_your_api_key_is_on_the) else ""
            preset.url.startsWith("http://") -> getString(R.string.t_change_the_address_to_your_own)
            else -> getString(R.string.t_enter_your_x_api_key_it, preset.name)
        }, 13, muted)
        content.addView(captioned(name), margin(-1, -2)); content.addView(captioned(address), margin(-1, -2, top = 4)); content.addView(captioned(key), margin(-1, -2, top = 4))
        val dialog = AlertDialog.Builder(this).setTitle(if (indexer == null) getString(R.string.t_add_indexer) else getString(R.string.t_edit_x, indexer.name))
            .setView(formWithStatus(content, status))
            .setPositiveButton(getString(R.string.t_save), null).setNegativeButton(getString(R.string.t_cancel), null).setNeutralButton(getString(R.string.t_test), null).create()
            .apply { window?.setSoftInputMode(formInputMode()) }
        dialog.show()
        // A known indexer only needs its key: start there.
        if (preset != null && !preset.url.startsWith("http://")) key.requestFocus()
        fun typed(): NewznabIndexer {
            val made = NewznabIndexers.create(name.text.toString(), address.text.toString(), key.text.toString())
            return if (indexer == null) made else made.copy(id = indexer.id, enabled = indexer.enabled)
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            val candidate = try { typed() } catch (error: Exception) { status.text = uiErrorMessage(error); return@setOnClickListener }
            status.text = getString(R.string.t_asking_the_indexer)
            worker.execute {
                val result = try { Newznab().test(candidate, UsenetHeaders.query { store.get(it) }) + getString(R.string.t_save_to_keep_it) } catch (error: Exception) { error.message ?: getString(R.string.t_no_answer) }
                runOnUiThread { if (dialog.isShowing) status.text = result }
            }
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            try {
                val saved = typed()
                val config = NewznabIndexers(store)
                val existing = config.load()
                require(existing.none { it.url == saved.url && it.apiKey == saved.apiKey && it.id != saved.id }) { getString(R.string.t_this_indexer_is_already_saved) }
                config.save(if (indexer == null) existing + saved else existing.map { if (it.id == indexer.id) saved else it })
                dialog.dismiss(); usenetPage("setting:${saved.name}")
            } catch (error: Exception) { status.text = uiErrorMessage(error) }
        }
    }

    /** Settings → Torznab: Jackett, Prowlarr's torrent indexers and any Torznab address, searched for torrent links. */
    private fun torznabPage(focusTag: String? = null) {
        val keepScroll = scroller.scrollY
        current = { torznabPage() }
        destination = "settings"; refreshNavigation()
        page(getString(R.string.tz_torznab), getString(R.string.tz_subtitle))
        if (DebridServices.connected(store).isEmpty())
            body.addView(text(getString(R.string.tz_need_debrid), 13, muted).apply { setLineSpacing(dp(1).toFloat(), 1f) }, margin(-1, -2, bottom = 12))
        val indexers = try { TorznabIndexers(store).load() } catch (error: Exception) { body.addView(text(uiErrorMessage(error), 15, muted)); emptyList() }
        val nextTier = TorznabIndexers.nextTierQuality { store.get(it) }
        val prioritized = indexers.map { it.priority }.distinct().size > 1 || indexers.any { it.backupOnly }
        val levels = indexers.sortedWith(compareBy({ it.backupOnly }, { it.priority })).groupBy { if (it.backupOnly) -1 else it.priority }
        var firstCard: LinearLayout? = null
        linkColumns(levels.entries.flatMapIndexed { index, (level, group) ->
            val title = when {
                !prioritized -> getString(R.string.t_indexers)
                level == -1 -> L10n.tr(R.string.t_indexers_backup_heading, "Backup · only if nothing was found above")
                index == 0 -> L10n.tr(R.string.t_indexers_first_heading, "Priority %1\$s · searched first, all together", level)
                else -> L10n.tr(R.string.t_indexers_next_heading, "Priority %1\$s · together, only if the ones above find %2\$s", level, nextTierShortfall(nextTier))
            }
            val card = settingsGroup(title, "library")
            if (index == 0) { holdHint(card, getString(R.string.t_an_indexer)); firstCard = card }
            group.map { indexer ->
                val host = runCatching { java.net.URI(indexer.url).host }.getOrNull().orEmpty()
                switchSettingsRow(card, indexer.name, host, torznabKindName(indexer.kind), indexer.enabled, "torznab-switch",
                    toggle = { saveTorznab(indexers.map { if (it.id == indexer.id) it.copy(enabled = !indexer.enabled) else it }, "torznab-switch:${indexer.name}") },
                    menu = { torznabActions(indexer) })
            }
        })
        val options = if (prioritized || firstCard == null) settingsGroup(L10n.tr(R.string.t_indexer_search_order, "Indexer search order"), "library") else firstCard!!
        val nextLabel = L10n.tr(R.string.t_go_to_next_priority_when, "Go to the next priority when")
        settingsRow(options, nextLabel, nextTierLabel(nextTier),
            L10n.tr(R.string.t_priority_how_it_works, "Hold an indexer to set its priority. Lower numbers are searched first; indexers with the same number are searched together. Backup indexers run only when nothing was found.")) {
            val choices = UsenetSearch.NEXT_TIER_CHOICES
            store.put(TorznabIndexers.NEXT_TIER_QUALITY, choices[(choices.indexOf(nextTier) + 1) % choices.size].toString())
            torznabPage("setting:$nextLabel")
        }
        val limit = TorznabIndexers.resultLimit { store.get(it) }
        settingsRow(options, getString(R.string.tz_results_limit), "$limit", getString(R.string.tz_results_limit_desc)) {
            val choices = TorznabIndexers.RESULT_LIMIT_CHOICES
            store.put(TorznabIndexers.RESULT_LIMIT, choices[(choices.indexOf(limit) + 1) % choices.size].toString())
            torznabPage("setting:" + getString(R.string.tz_results_limit))
        }
        val lookupOn = dev.pov.tv.data.TorrentFiles.enabled { store.get(it) }
        settingsRow(options, getString(R.string.tz_private_links), if (lookupOn) getString(R.string.t_on) else getString(R.string.t_off), getString(R.string.tz_private_links_desc)) {
            store.put(dev.pov.tv.data.TorrentFiles.SETTING, (!lookupOn).toString())
            torznabPage("setting:" + getString(R.string.tz_private_links))
        }
        if (indexers.any { dev.pov.tv.data.ProwlarrSync.serverOf(it) != null })
            settingsRow(options, getString(R.string.tz_refresh_prowlarr), "", getString(R.string.tz_refresh_prowlarr_desc)) { syncProwlarr(quiet = false) }
        settingsRow(options, getString(R.string.tz_add), "", getString(R.string.tz_add_desc)) { chooseTorznabKind() }
        body.addView(View(this), margin(-1, 24))
        if (focusTag != null) keepPlace(generation, focusTag, keepScroll) else focusAfterRender(generation)
        // Indexers added or deleted in Prowlarr since: brought in step whenever this page opens.
        if (focusTag == null && indexers.any { dev.pov.tv.data.ProwlarrSync.serverOf(it) != null }) syncProwlarr(quiet = true)
    }

    /** Matches the Torznab indexers to their Prowlarr servers; [quiet] (page opened) says something only when it changed them. */
    private fun syncProwlarr(quiet: Boolean) {
        val request = generation
        worker.execute {
            val result = runCatching { dev.pov.tv.data.ProwlarrSync.sync(store) }
            runOnUiThread {
                if (isDestroyed || generation != request) return@runOnUiThread
                val synced = result.getOrNull()
                when {
                    synced == null -> if (!quiet) toast(uiErrorMessage(result.exceptionOrNull() as? Exception ?: IllegalStateException()))
                    synced.added + synced.removed > 0 -> { toast(getString(R.string.tz_prowlarr_synced, synced.added, synced.removed)); torznabPage("setting:" + getString(R.string.tz_refresh_prowlarr)) }
                    quiet -> Unit
                    synced.failed > 0 -> toast(getString(R.string.tz_prowlarr_no_answer))
                    else -> toast(getString(R.string.tz_prowlarr_up_to_date))
                }
            }
        }
    }

    private fun torznabKindName(kind: String) = when (kind) { TorznabIndexers.JACKETT -> "Jackett"; TorznabIndexers.PROWLARR -> "Prowlarr"; else -> "Torznab" }

    private fun saveTorznab(indexers: List<TorznabIndexer>, focus: String? = null) {
        try { TorznabIndexers(store).save(indexers); torznabPage(focus) } catch (error: Exception) { toast(uiErrorMessage(error)) }
    }

    private fun torznabActions(indexer: TorznabIndexer) {
        val all = runCatching { TorznabIndexers(store).load() }.getOrDefault(emptyList())
        val focus = "torznab-switch:${indexer.name}"
        val actions = listOf<Pair<String, () -> Unit>>(
            getString(R.string.t_edit) to { editTorznab(indexer, indexer.kind) },
            getString(R.string.t_test) to {
                toast(getString(R.string.t_asking_x, indexer.name))
                worker.execute {
                    val result = try { "${indexer.name}: " + Torznab().test(indexer, UsenetHeaders.query { store.get(it) }) } catch (error: Exception) { "${indexer.name}: ${error.message ?: L10n.tr(R.string.t_no_answer_lower, "no answer")}" }
                    runOnUiThread { if (!isFinishing && !isDestroyed) toast(result) }
                }
            },
            (if (indexer.enabled) getString(R.string.t_turn_off) else getString(R.string.t_turn_on)) to { saveTorznab(all.map { if (it.id == indexer.id) it.copy(enabled = !indexer.enabled) else it }, focus) },
            L10n.tr(R.string.t_priority_x, "Priority %1\$s", indexer.priority) to {
                NumberStepper.show(this, L10n.tr(R.string.t_priority_of_x, "Priority of %1\$s", indexer.name),
                    L10n.tr(R.string.t_priority_stepper_detail, "Lower numbers are searched first. Indexers with the same number are searched together."),
                    indexer.priority, 1..TorznabIndexers.MAX_PRIORITY, { L10n.tr(R.string.t_priority_x, "Priority %1\$s", it) }) { level ->
                    saveTorznab(all.map { if (it.id == indexer.id) it.copy(priority = level, backupOnly = false) else it }, focus)
                }
            },
            (if (indexer.backupOnly) L10n.tr(R.string.t_use_as_a_main_indexer, "Use as a main indexer") else getString(R.string.tz_use_as_backup)) to {
                saveTorznab(all.map { if (it.id == indexer.id) it.copy(backupOnly = !indexer.backupOnly) else it }, focus) },
            getString(R.string.t_remove) to { confirm(getString(R.string.t_remove_x_from_this_device, indexer.name)) { saveTorznab(all.filter { it.id != indexer.id }) } })
        AlertDialog.Builder(this).setTitle(indexer.name).setItems(actions.map { it.first }.toTypedArray()) { _, picked -> actions[picked].second() }
            .setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun chooseTorznabKind() {
        val kinds = listOf(TorznabIndexers.JACKETT to getString(R.string.tz_kind_jackett), TorznabIndexers.PROWLARR to getString(R.string.tz_kind_prowlarr),
            TorznabIndexers.URL to getString(R.string.tz_kind_url))
        AlertDialog.Builder(this).setTitle(getString(R.string.tz_add)).setItems(kinds.map { it.second }.toTypedArray()) { _, picked -> editTorznab(null, kinds[picked].first) }
            .setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /**
     * Add or edit a Torznab indexer. A new Prowlarr is one address and key: its switched-on torrent indexers are read
     * from its API and each is added. [prefill] is an address pasted elsewhere (the Source add-ons box).
     */
    private fun editTorznab(indexer: TorznabIndexer?, kind: String, prefill: String? = null) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val plain = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val prowlarrServer = indexer == null && kind == TorznabIndexers.PROWLARR
        val name = usenetField(getString(R.string.t_name), indexer?.name ?: if (kind == TorznabIndexers.JACKETT) "Jackett" else "", plain)
        val addressHint = when {
            prowlarrServer -> getString(R.string.tz_prowlarr_address)
            kind == TorznabIndexers.JACKETT && indexer == null -> getString(R.string.tz_jackett_address)
            else -> getString(R.string.tz_url_address)
        }
        val pasted = prefill?.let(TorznabIndexers::splitKey)
        val address = usenetField(addressHint, indexer?.url ?: pasted?.first.orEmpty(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val key = usenetField(if (kind == TorznabIndexers.URL) getString(R.string.t_api_key_optional_here) else getString(R.string.t_api_key), indexer?.apiKey ?: pasted?.second.orEmpty(), plain)
        val status = text(when {
            prowlarrServer -> getString(R.string.tz_prowlarr_hint)
            kind == TorznabIndexers.JACKETT && indexer == null -> getString(R.string.tz_jackett_hint)
            else -> ""
        }, 13, muted)
        if (!prowlarrServer) content.addView(captioned(name), margin(-1, -2))
        content.addView(captioned(address), margin(-1, -2, top = 4)); content.addView(captioned(key), margin(-1, -2, top = 4))
        val title = if (indexer != null) getString(R.string.t_edit_x, indexer.name) else when (kind) {
            TorznabIndexers.JACKETT -> getString(R.string.tz_kind_jackett); TorznabIndexers.PROWLARR -> getString(R.string.tz_kind_prowlarr); else -> getString(R.string.tz_kind_url) }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(formWithStatus(content, status))
            .setPositiveButton(getString(R.string.t_save), null).setNegativeButton(getString(R.string.t_cancel), null).setNeutralButton(getString(R.string.t_test), null).create()
            .apply { window?.setSoftInputMode(formInputMode()) }
        dialog.show()
        if (prefill != null) key.requestFocus()
        val agent = UsenetHeaders.query { store.get(it) }
        fun typed(): TorznabIndexer {
            val (typedAddress, keyInAddress) = TorznabIndexers.splitKey(address.text.toString())
            val fallbackName = runCatching { java.net.URI(TorznabIndexers.address(typedAddress)).host }.getOrNull().orEmpty().removePrefix("www.").ifBlank { torznabKindName(kind) }
            val made = TorznabIndexers.create(name.text.toString().ifBlank { fallbackName }, typedAddress, key.text.toString().ifBlank { keyInAddress },
                if (indexer == null) kind else TorznabIndexers.URL)
            return if (indexer == null) made else made.copy(id = indexer.id, enabled = indexer.enabled, priority = indexer.priority, backupOnly = indexer.backupOnly, kind = indexer.kind)
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            status.text = getString(R.string.t_asking_the_indexer)
            val typedAddress = address.text.toString(); val typedKey = key.text.toString()
            val candidate = if (prowlarrServer) null else try { typed() } catch (error: Exception) { status.text = uiErrorMessage(error); return@setOnClickListener }
            worker.execute {
                val result = try {
                    if (candidate == null) getString(R.string.tz_prowlarr_found, Torznab().prowlarrIndexers(typedAddress, typedKey, agent).size)
                    else Torznab().test(candidate, agent) + getString(R.string.t_save_to_keep_it)
                } catch (error: Exception) { error.message ?: getString(R.string.t_no_answer) }
                runOnUiThread { if (dialog.isShowing) status.text = result }
            }
        }
        val save = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        save.setOnClickListener {
            if (prowlarrServer) {
                val typedAddress = address.text.toString(); val typedKey = key.text.toString()
                status.text = getString(R.string.t_asking_the_indexer); save.isEnabled = false
                worker.execute {
                    val outcome = try {
                        val found = Torznab().prowlarrIndexers(typedAddress, typedKey, agent)
                        if (found.isEmpty()) Result.failure(IllegalStateException(getString(R.string.tz_prowlarr_none))) else Result.success(TorznabIndexers(store).add(found))
                    } catch (error: Exception) { Result.failure(error) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                        save.isEnabled = true
                        outcome.onSuccess { added -> toast(getString(R.string.tz_prowlarr_added, added)); dialog.dismiss(); torznabPage() }
                            .onFailure { status.text = uiErrorMessage(it as? Exception ?: Exception(it)) }
                    }
                }
                return@setOnClickListener
            }
            try {
                val saved = typed()
                val config = TorznabIndexers(store)
                val existing = config.load()
                require(existing.none { it.url == saved.url && it.apiKey == saved.apiKey && it.id != saved.id }) { getString(R.string.t_this_indexer_is_already_saved) }
                config.save(if (indexer == null) existing + saved else existing.map { if (it.id == indexer.id) saved else it })
                dialog.dismiss(); torznabPage("torznab-switch:${saved.name}")
            } catch (error: Exception) { status.text = uiErrorMessage(error) }
        }
    }

    private fun editUsenetHeader(label: String, key: String, default: String) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val field = usenetField(default, store.get(key).ifBlank { default }, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        content.addView(field, margin(-1, -2))
        content.addView(text(getString(R.string.t_a_tool_name_and_version_like, default), 13, muted), margin(-1, -2, top = 8))
        val dialog = AlertDialog.Builder(this).setTitle(label).setView(content).setPositiveButton(getString(R.string.t_save), null).setNegativeButton(getString(R.string.t_cancel), null).create()
        dialog.show(); dialog.submitOnEnter(field)
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val typed = UsenetHeaders.clean(field.text.toString())
            if (typed.isBlank() || typed == default) store.remove(key) else store.put(key, typed)
            dialog.dismiss(); usenetPage("setting:$label")
        }
    }

    private fun updateUsenetHeaders() {
        toast(getString(R.string.t_checking_for_newer_versions))
        worker.execute {
            val result = try {
                val changed = UsenetHeaders.refresh({ store.get(it) }, { key, value -> store.put(key, value) })
                if (changed.isEmpty()) getString(R.string.t_both_headers_are_already_current) else getString(R.string.t_updated_to_x, changed.joinToString(" and "))
            } catch (error: Exception) { getString(R.string.t_couldn_t_check_just_now_try) }
            runOnUiThread { if (!isFinishing && !isDestroyed) { toast(result); if (destination == "settings") usenetPage("setting:" + getString(R.string.t_update_now)) } }
        }
    }

    /** Which Easynews server links stream from. Easynews ignores the download port, so the server is the speed setting. */
    private fun easynewsServer() {
        val servers = Easynews.SERVERS
        AlertDialog.Builder(this).setTitle(getString(R.string.t_easynews_download_server))
            .setSingleChoiceItems(servers.map { it.second }.toTypedArray(), servers.indexOfFirst { it.first == Easynews.server(store) }) { dialog, index ->
                store.put(Easynews.SERVER, servers[index].first); dialog.dismiss()
                toast(getString(R.string.t_easynews_links_now_stream_from_x, servers[index].second)); refreshSettings()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /** Settings → Language: the app's own language. The screen is rebuilt in the new language straight away. */
    private fun chooseLanguage() {
        val choices = AppLanguage.CHOICES
        val names = choices.map { it.name.ifBlank { getString(R.string.t_device_language) } }.toTypedArray()
        AlertDialog.Builder(this).setTitle(getString(R.string.t_language))
            .setSingleChoiceItems(names, choices.indexOfFirst { it.tag == AppLanguage.tag(this) }.coerceAtLeast(0)) { dialog, index ->
                dialog.dismiss()
                if (choices[index].tag == AppLanguage.tag(this)) return@setSingleChoiceItems
                AppLanguage.set(this, choices[index].tag)
                recreate()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /** Parallel connections per Easynews video: each connection is capped, so more connections stream faster. */
    private fun easynewsConnections() {
        NumberStepper.show(this, getString(R.string.t_easynews_connections), getString(R.string.t_more_connections_stream_faster_1_a),
            Easynews.connections(store), 1..Easynews.MAX_CONNECTIONS, { if (it == 1) L10n.tr(R.string.t_1_connection, "1 connection") else L10n.tr(R.string.t_x_connections, "%1\$s connections", it) }) { count ->
            store.put(Easynews.CONNECTIONS, count.toString()); toast(getString(R.string.t_easynews_uses_x_x_from_the, count, if (count == 1) "connection" else "connections")); refreshSettings()
        }
    }

    /** Easynews username and password, checked against the members site before they are saved. */
    private fun connectEasynews() {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val user = TvEditText(this).apply {
            hint = getString(R.string.t_easynews_username); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val password = TvEditText(this).apply {
            hint = getString(R.string.t_easynews_password); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val status = text("", 14, muted)
        content.addView(user, margin(-1, -2)); content.addView(password, margin(-1, -2, top = 8)); content.addView(status, margin(-1, -2, top = 8))
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.t_easynews_account)).setView(content)
            .setPositiveButton(getString(R.string.t_connect), null).setNegativeButton(getString(R.string.t_cancel), null).create()
        dialog.setOnDismissListener { cancelled.set(true); password.setText("") }
        dialog.show(); dialog.submitOnEnter(password)
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val name = user.text.toString().trim(); val secret = password.text.toString()
            if (name.isBlank()) { user.error = getString(R.string.t_enter_your_easynews_username); return@setOnClickListener }
            if (secret.isEmpty()) { password.error = getString(R.string.t_enter_your_easynews_password); return@setOnClickListener }
            val request = generation
            val connect = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            connect.isEnabled = false; status.text = getString(R.string.t_checking_your_easynews_account)
            worker.execute {
                try {
                    EasynewsApi(store).verify(name, secret)
                    if (cancelled.get()) return@execute
                    Easynews.save(store, name, secret)
                    runOnUiThread {
                        if (request == generation && !isFinishing && !isDestroyed) {
                            if (dialog.isShowing) dialog.dismiss()
                            toast(getString(R.string.t_easynews_connected)); refreshSettings()
                        }
                    }
                } catch (error: Exception) {
                    runOnUiThread { if (dialog.isShowing) { connect.isEnabled = true; status.text = uiErrorMessage(error) } }
                }
            }
        }
    }

    private fun subtitleLanguage(allLanguages: Boolean = false) {
        val preferences = SubtitlePreferences(this)
        val languages = if (allLanguages) SubtitlePreferences.LANGUAGES else
            SubtitlePreferences.COMMON_LANGUAGES.map { code -> SubtitlePreferences.LANGUAGES.first { it.first == code } }
        val labels = languages.map { it.second } + if (allLanguages) emptyList() else listOf(getString(R.string.t_more_languages))
        AlertDialog.Builder(this).setTitle(getString(R.string.t_preferred_subtitle_language))
            .setSingleChoiceItems(labels.toTypedArray(), languages.indexOfFirst { it.first == preferences.language }) { dialog, index ->
                dialog.dismiss()
                if (index == languages.size) subtitleLanguage(true) else {
                    preferences.language = languages[index].first
                    InAppPlaybackSession.refreshSubtitleLanguage()
                    refreshSettings()
                }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /** [second]: the second audio language, whose list starts with "None" instead of "Automatic" and leaves out the first. */
    private fun audioLanguage(allLanguages: Boolean = false, second: Boolean = false) {
        val preferences = AudioPreferences(this)
        val all = if (allLanguages) AudioPreferences.LANGUAGES else
            AudioPreferences.COMMON_LANGUAGES.map { code -> AudioPreferences.LANGUAGES.first { it.first == code } }
        val languages = if (!second) all else listOf("" to getString(R.string.t_none)) + all.filter { it.first.isNotEmpty() && it.first != preferences.language }
        val labels = languages.map { it.second } + if (allLanguages) emptyList() else listOf(getString(R.string.t_more_languages))
        val chosen = if (second) preferences.secondLanguage else preferences.language
        AlertDialog.Builder(this).setTitle(if (second) getString(R.string.t_second_audio_language) else getString(R.string.t_preferred_audio_language))
            .setSingleChoiceItems(labels.toTypedArray(), languages.indexOfFirst { it.first == chosen }) { dialog, index ->
                dialog.dismiss()
                if (index == languages.size) audioLanguage(true, second) else {
                    if (second) preferences.secondLanguage = languages[index].first else preferences.language = languages[index].first
                    InAppPlaybackSession.refreshAudioLanguage()
                    refreshSettings()
                }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun settings() {
        current = { settings() }
        destination = "settings"; refreshNavigation()
        page(getString(R.string.t_settings), getString(R.string.t_make_x_yours, BuildConfig.APP_SHORT))

        val section = settingsSection
        settingsCards(section)
        val content = column()
        body.addView(content, margin(-1, -2))
        settingsContent = content
        settingsSectionContent(section)
        body.addView(View(this), margin(-1, 24))
    }

    /** The settings of one section, built into the area under the section cards. */
    private fun settingsSectionContent(section: String) {
        val content = settingsContent ?: return
        content.removeAllViews()
        settingsTarget = content
        try {
            when (section) {
                "account" -> {
            val card = settingsGroup(getString(R.string.t_x_account_backup, BuildConfig.APP_SHORT), "account")
            if (!cloud.signedIn) {
                settingsRow(card, getString(R.string.t_create_account), "", getString(R.string.t_back_up_your_debrid_services_add) +
                    getString(R.string.t_sign_in_on_any_tv_or)) { accountDialogs.createAccount() }
                settingsRow(card, getString(R.string.t_sign_in), "", getString(R.string.t_bring_back_your_setup_from_your, BuildConfig.APP_SHORT)) { accountDialogs.signIn() }
                settingsRow(card, getString(R.string.t_backup_server), java.net.URI(cloud.server).host.orEmpty(),
                    getString(R.string.t_where_backups_are_kept_change_it)) { accountDialogs.backupServer() }
            } else {
                settingsRow(card, getString(R.string.t_signed_in), cloud.email, getString(R.string.t_debrid_keys_add_ons_and_logins), status = true) {}
                settingsToggle(card, getString(R.string.t_automatic_backup), getString(R.string.t_backs_up_when_you_leave_the), cloud.autoBackup) { on ->
                    cloud.autoBackup = on; if (on) accountDialogs.backupNow()
                }
                val last = cloud.lastBackup
                settingsRow(card, getString(R.string.t_back_up_now), if (last > 0) getString(R.string.t_last_x, android.text.format.DateUtils.getRelativeTimeSpanString(last, System.currentTimeMillis(), 60_000)) else getString(R.string.t_never)) {
                    accountDialogs.backupNow()
                }
                settingsRow(card, getString(R.string.t_change_password)) { accountDialogs.changePassword() }
                settingsRow(card, getString(R.string.t_sign_out), "", getString(R.string.t_this_device_keeps_its_settings_and)) { accountDialogs.signOut() }
                settingsRow(card, getString(R.string.t_delete_account), danger = true) { accountDialogs.deleteAccount() }
            }
                }
                "home" -> {
            val home = settingsGroup(getString(R.string.t_home_appearance), "home")
            settingsRow(home, getString(R.string.t_language), AppLanguage.label(this, getString(R.string.t_device_language)), getString(R.string.t_the_language_of_menus_and_settings)) { chooseLanguage() }
            settingsRow(home, getString(R.string.t_trailers), if (!heroTrailersEnabled()) getString(R.string.t_off) else listOf(getString(R.string.t_on), if (heroTrailerSoundEnabled()) getString(R.string.t_sound_on) else "muted", if (heroTrailerHighQuality()) getString(R.string.t_high_quality) else getString(R.string.t_standard_quality)).plus(listOfNotNull(TrailerLanguage.get(this).takeIf { it.isNotEmpty() }?.let { TrailerLanguage.label(this, it) })).joinToString(" · "),
                    getString(if (DeviceLayout.phone) R.string.t_trailers_phone_settings else R.string.t_trailers_on_details_pages_and_focused)) { navigate { playbackPage("trailers") } }
            if (DeviceLayout.tv) {
                settingsToggle(home, getString(R.string.t_tv_home_continue_watching), getString(R.string.t_show_resume_cards_on_supported_tv), TvContinueWatching.enabled(this)) { enabled ->
                    TvContinueWatching.setEnabled(this,enabled)
                }
            }
            settingsRow(home, getString(R.string.t_cast_crew_cards), if (roundCast()) getString(R.string.t_round) else getString(R.string.t_large_portraits),
                getString(R.string.t_how_the_cast_and_crew_look)) {
                val styles = listOf("large" to getString(R.string.t_large_portraits), "round" to getString(R.string.t_round))
                AlertDialog.Builder(this).setTitle(getString(R.string.t_cast_crew_cards))
                    .setSingleChoiceItems(styles.map { it.second }.toTypedArray(), if (roundCast()) 1 else 0) { dialog, index ->
                        store.put(CAST_STYLE, styles[index].first); dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            val tmdbKey = store.get(TMDB_KEY)
            settingsRow(home, "TMDB", if (tmdbKey.isBlank()) getString(R.string.t_not_set) else getString(R.string.t_connected),
                getString(R.string.t_your_own_free_tmdb_key_adds),
                status = tmdbKey.isNotBlank()) {
                inputSetting(getString(R.string.t_tmdb_api_key), getString(R.string.t_tmdb_api_key_or_api_read), "", secret = true) { key ->
                    load(generation, { TmdbCatalog(this, key, tmdbRegion()).validate() }) { store.put(TMDB_KEY, key); toast(getString(R.string.t_tmdb_connected_home_now_uses_tmdb)); refreshSettings() }
                }
            }
            val tvdbKey = store.get(TVDB_KEY)
            settingsRow(home, "TVDB", if (tvdbKey.isBlank()) getString(R.string.t_not_set) else getString(R.string.t_connected),
                getString(R.string.t_your_own_tvdb_key_gives_shows),
                status = tvdbKey.isNotBlank()) {
                inputSetting(getString(R.string.t_tvdb_api_key), getString(R.string.t_tvdb_api_key_thetvdb_com_account), "", secret = true) { key ->
                    load(generation, { TvdbApi(this, key).validate() }) { store.put(TVDB_KEY, key); forgetDetails(); toast(getString(R.string.t_tvdb_connected_show_pages_now_use)); refreshSettings() }
                }
            }
            val mdbKey = store.get(dev.pov.tv.data.MdbListRatings.KEY)
            settingsRow(home, "MDBList", if (mdbKey.isBlank()) getString(R.string.t_not_set) else getString(R.string.t_connected),
                getString(R.string.mdb_row_detail), status = mdbKey.isNotBlank()) {
                inputSetting(getString(R.string.mdb_key_title), getString(R.string.mdb_key_hint), "", secret = true) { key ->
                    load(generation, { dev.pov.tv.data.MdbListRatings().validate(key) }) {
                        store.put(dev.pov.tv.data.MdbListRatings.KEY, key.trim()); mdbRatings.evictAll(); toast(getString(R.string.mdb_connected)); refreshSettings()
                    }
                }
            }
            val ai = aiSetup()
            settingsRow(home, getString(R.string.ai_title),
                ai?.let { "${if (it.provider == dev.pov.tv.data.AiSearch.Provider.CUSTOM) getString(R.string.ai_custom) else it.provider.label} · ${it.model}" } ?: getString(R.string.t_not_set),
                getString(R.string.ai_row_detail), status = ai != null) { chooseAiSearch() }
            if (tvdbKey.isNotBlank()) settingsToggle(home, getString(R.string.t_use_tvdb_for_shows), getString(R.string.t_seasons_episode_titles_stills_and_synopses),
                store.get(TVDB_SHOWS) != "false", contentLabel = getString(R.string.t_use_tvdb_for_shows)) { on -> store.put(TVDB_SHOWS, on.toString()); forgetDetails() }
            settingsRow(home, getString(R.string.t_search_and_details), metadataSource?.name ?: MetadataSource.fromJson(store.get(MetadataSource.KEY))?.let { getString(R.string.t_cinemeta_x_off, it.name) } ?: getString(R.string.t_cinemeta),
                getString(R.string.t_use_one_of_your_catalog_add)) { chooseMetadataSource() }
            if (tmdbKey.isNotBlank()) settingsRow(home, getString(R.string.t_metadata_language),
                dev.pov.tv.data.MetadataLanguage.name(store.get(dev.pov.tv.data.MetadataLanguage.KEY)) ?: getString(R.string.t_same_as_app_language),
                getString(R.string.t_titles_and_descriptions_from_tmdb_in)) { chooseMetadataLanguage() }
            settingsRow(home, getString(R.string.ps_title), posterServiceLabel(), getString(R.string.ps_row_detail)) { choosePosterService() }
            settingsRow(home, getString(R.string.pq_title), posterQualityLabel(), getString(R.string.pq_row_detail)) { choosePosterQuality() }
            settingsRow(home, getString(R.string.cs_title), cardShapeLabel(), getString(R.string.cs_row_detail)) { chooseCardShape() }
            settingsRow(home, getString(R.string.t_cinema_country), countryName(tmdbRegion()), getString(R.string.t_used_for_now_playing_in_cinemas)) {
                val countries = java.util.Locale.getISOCountries().map { it to countryName(it) }.sortedBy { it.second }
                AlertDialog.Builder(this).setTitle(getString(R.string.t_now_playing_in_cinemas_country))
                    .setSingleChoiceItems(countries.map { it.second }.toTypedArray(), countries.indexOfFirst { it.first == tmdbRegion() }) { dialog, index ->
                        store.put(TMDB_REGION, countries[index].first); dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            settingsRow(home, getString(R.string.t_home_rows), "", getString(R.string.t_reorder_or_hide_the_rows_after)) { navigate { homeRowsPage() } }
            settingsToggle(home, getString(R.string.t_resume_cards), getString(R.string.t_continue_watching_as_wide_cards_with),
                store.get(RESUME_CARDS) != "false") { on -> store.put(RESUME_CARDS, on.toString()) }
            settingsToggle(home, getString(R.string.t_up_next_on_home), getString(R.string.t_up_next_on_home_hint),
                upNextOnHome()) { on -> store.put(UP_NEXT_HOME, on.toString()) }
            if (tmdbKey.isNotBlank()) settingsRow(home, getString(R.string.t_remove_tmdb_key), danger = true) {
                confirm(getString(R.string.t_remove_your_tmdb_key_home_will)) { store.remove(TMDB_KEY); refreshSettings() }
            }
            if (mdbKey.isNotBlank()) settingsRow(home, getString(R.string.mdb_remove), danger = true) {
                confirm(getString(R.string.mdb_remove_confirm)) { store.remove(dev.pov.tv.data.MdbListRatings.KEY); mdbRatings.evictAll(); refreshSettings() }
            }
            if (ai != null) settingsRow(home, getString(R.string.ai_remove), danger = true) {
                confirm(getString(R.string.ai_remove_confirm)) {
                    listOf(dev.pov.tv.data.AiSearch.PROVIDER_KEY, dev.pov.tv.data.AiSearch.SECRET_KEY, dev.pov.tv.data.AiSearch.MODEL_KEY,
                        dev.pov.tv.data.AiSearch.ADDRESS_KEY).forEach(store::remove)
                    searchAi = false; aiSearchCache.clear(); refreshSettings()
                }
            }
            if (tvdbKey.isNotBlank()) settingsRow(home, getString(R.string.t_remove_tvdb_key), danger = true) {
                confirm(getString(R.string.t_remove_your_tvdb_key_shows_will)) { store.remove(TVDB_KEY); forgetDetails(); refreshSettings() }
            }
                }
                "playback" -> {
            val playback = settingsGroup(getString(R.string.t_playback), "nowplaying")
            // Playback opens three short pages instead of one long list of switches.
            settingsRow(playback, getString(R.string.t_links_sorting), SourceSortPreferences(this).label,
                getString(R.string.t_sort_order_badge_style_compact_list)) { navigate { playbackPage("links") } }
            val autoplaySearch = SourceSearchPreferences(this)
            val autoplayMode = autoplaySearch.mode(store.get(AUTOPLAY_FIRST) == "true")
            val autoplayOn = autoplayMode != SourceSearchPreferences.OFF
            settingsRow(playback, getString(R.string.t_auto_play), if (!autoplayOn) getString(R.string.t_off) else if (store.get(AUTOPLAY_LIMIT_ON) == "true") getString(R.string.t_x_up_to_x_mbps, autoplaySearch.modeLabel(autoplayMode), autoplayMaxMbps()) else autoplaySearch.modeLabel(autoplayMode),
                getString(R.string.t_auto_play_the_first_link_its)) { navigate { playbackPage("autoplay") } }
            settingsRow(playback, getString(R.string.t_player), if (MiniPlayerPreferences(this).enabled) getString(R.string.t_mini_player_on) else getString(R.string.t_mini_player_off),
                getString(R.string.t_mini_player_skip_buttons_seek_previews)) { navigate { playbackPage("player") } }
            fun connectionsLabel(count: Int) = if (count == 4) getString(R.string.t_connections_x_default, count) else getString(R.string.t_connections_x, count)
            settingsRow(playback, getString(R.string.t_connections_per_video), connectionsLabel(PlaybackConnections.count(this)), getString(R.string.t_connections_per_video_hint)) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_connections_per_video))
                    .setSingleChoiceItems(PlaybackConnections.CHOICES.map(::connectionsLabel).toTypedArray(), PlaybackConnections.CHOICES.indexOf(PlaybackConnections.count(this))) { dialog, index ->
                        PlaybackConnections.set(this, PlaybackConnections.CHOICES[index]); dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
                }
                "captions" -> {
            // Two cards: audio, then subtitles, each with its own English fallback.
            val sound = settingsGroup(getString(R.string.t_audio), "nowplaying")
            settingsRow(sound, getString(R.string.t_audio_language), AudioPreferences(this).languageLabel, getString(R.string.t_chosen_automatically_when_available_and_links)) { audioLanguage() }
            if (AudioPreferences(this).language.isNotEmpty()) settingsRow(sound, getString(R.string.t_second_audio_language), AudioPreferences(this).secondLanguageLabel,
                getString(R.string.t_used_when_a_video_has_no)) { audioLanguage(second = true) }
            settingsToggle(sound, getString(R.string.t_english_audio_fallback), getString(R.string.t_if_a_video_has_no_audio),
                AudioPreferences(this).englishFallback) { on ->
                AudioPreferences(this).englishFallback = on; InAppPlaybackSession.refreshAudioLanguage()
            }
            val boost = VolumeBoostPreferences(this)
            settingsRow(sound, getString(R.string.t_volume_boost_by_default), boost.label, getString(R.string.t_every_video_starts_with_this_boost)) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_volume_boost_by_default))
                    .setSingleChoiceItems(SessionVolumeBoost.STEPS.map { if (it == 0) getString(R.string.t_off_normal_audio) else getString(R.string.t_x_db, it) }.toTypedArray(),
                        SessionVolumeBoost.STEPS.indexOf(boost.defaultDb).coerceAtLeast(0)) { dialog, index ->
                        VolumeBoostPreferences(this).defaultDb = SessionVolumeBoost.STEPS[index]; dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            fun passthroughLabel(value: String) = when (value) {
                AudioPassthrough.DECODE_LOSSLESS -> getString(R.string.t_decode_lossless_audio)
                AudioPassthrough.DECODE_ALL -> getString(R.string.t_decode_all_audio)
                else -> getString(R.string.t_automatic)
            }
            // The TV's own Surround sound set to Never blocks passthrough for every app: say so where it matters.
            val passthroughHint = if (AudioPassthrough.surroundNever(this)) getString(R.string.t_surround_sound_never_hint)
                else getString(R.string.t_audio_passthrough_hint)
            settingsRow(sound, getString(R.string.t_audio_passthrough), passthroughLabel(AudioPassthrough.mode(this)), passthroughHint) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_audio_passthrough))
                    .setSingleChoiceItems(AudioPassthrough.CHOICES.map(::passthroughLabel).toTypedArray(), AudioPassthrough.CHOICES.indexOf(AudioPassthrough.mode(this))) { dialog, index ->
                        AudioPassthrough.set(this, AudioPassthrough.CHOICES[index]); dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            val captions = settingsGroup(getString(R.string.t_subtitles), "series")
            val subtitlePreferences = SubtitlePreferences(this)
            settingsRow(captions, getString(R.string.t_subtitle_language), subtitlePreferences.languageLabel, getString(R.string.t_chosen_automatically_when_available_you_can)) { subtitleLanguage() }
            settingsToggle(captions, getString(R.string.t_english_subtitle_fallback), getString(R.string.t_if_a_video_has_no_subtitles),
                SubtitlePreferences(this).englishFallback) { on ->
                SubtitlePreferences(this).englishFallback = on; InAppPlaybackSession.refreshSubtitleLanguage()
            }
            settingsToggle(captions, getString(R.string.t_find_missing_subtitles), getString(R.string.t_when_a_video_has_no_subtitles),
                subtitlePreferences.autoFetch) { on -> SubtitlePreferences(this).autoFetch = on }
            settingsRow(captions, getString(R.string.t_subtitle_style), "${subtitlePreferences.fontLabel} · ${subtitlePreferences.sizeLabel}",
                getString(R.string.t_font_size_text_and_outline_colors)) {
                navigate { subtitleStylePage() }
            }
            val wyzie = store.get(InAppPlaybackSession.WYZIE_KEY)
            settingsRow(captions, getString(R.string.t_wyzie_subs), if (wyzie.isBlank()) getString(R.string.t_not_set) else getString(R.string.t_connected),
                getString(R.string.t_optional_your_own_free_wyzie_key), status = wyzie.isNotBlank()) {
                inputSetting(getString(R.string.t_wyzie_subs_api_key), getString(R.string.t_paste_your_free_wyzie_key), "", secret = true) { key ->
                    store.put(InAppPlaybackSession.WYZIE_KEY, key.trim()); toast(getString(R.string.t_wyzie_subs_added)); refreshSettings()
                }
            }
            if (wyzie.isNotBlank()) settingsRow(captions, getString(R.string.t_remove_wyzie_key), danger = true) {
                confirm(getString(R.string.t_remove_your_wyzie_subs_key)) { store.remove(InAppPlaybackSession.WYZIE_KEY); refreshSettings() }
            }
            val subdl = store.get(InAppPlaybackSession.SUBDL_KEY)
            settingsRow(captions, getString(R.string.t_subdl), if (subdl.isBlank()) getString(R.string.t_not_set) else getString(R.string.t_connected),
                getString(R.string.t_optional_your_own_free_subdl_key),
                status = subdl.isNotBlank()) {
                inputSetting(getString(R.string.t_subdl_api_key), getString(R.string.t_paste_your_free_subdl_key), "", secret = true) { key ->
                    store.put(InAppPlaybackSession.SUBDL_KEY, key.trim()); toast(getString(R.string.t_subdl_added)); refreshSettings()
                }
            }
            if (subdl.isNotBlank()) settingsRow(captions, getString(R.string.t_remove_subdl_key), danger = true) {
                confirm(getString(R.string.t_remove_your_subdl_key)) { store.remove(InAppPlaybackSession.SUBDL_KEY); refreshSettings() }
            }
            settingsRow(captions, getString(R.string.t_subtitle_position), subtitlePreferences.positionLabel) {
                SubtitlePositionPicker.show(this, liveVideo = false,
                    changed = { InAppPlaybackSession.refreshSubtitleStyle() }, dismissed = { refreshSettings() })
            }
                }
                "sources" -> {
            // One switch per kind of link: off hides every link of that kind and skips its searches, while the
            // services, add-ons and indexers behind it stay set up for when it is turned back on.
            val kinds = settingsGroup(getString(R.string.t_link_types), "library")
            listOf(SourceKinds.DEBRID to (R.string.t_debrid_links to R.string.t_debrid_links_hint),
                SourceKinds.USENET to (R.string.t_usenet_links to R.string.t_usenet_links_hint),
                SourceKinds.DIRECT to (R.string.t_direct_links to R.string.t_direct_links_hint)).forEach { (kind, text) ->
                settingsToggle(kinds, getString(text.first), getString(text.second), SourceKinds.enabled(store, kind)) { on ->
                    SourceKinds.setEnabled(store, kind, on)
                }
            }
            // IPTV: its Live TV sources and its movie and show links, all at once (each source also has its own switch).
            settingsToggle(kinds, getString(R.string.iptv_links), getString(R.string.iptv_links_hint), iptvOn()) { on ->
                store.put(IptvAccounts.OFF, if (on) "false" else "true")
                // The menu gains or loses Live TV; the page and its focus stay as they are.
                updateLiveNavigation()
            }
            val sources = settingsGroup(getString(R.string.t_sources), "library")
            val linkedDebrids = DebridServices.linked(store); val activeDebrids = DebridServices.connected(store)
            settingsRow(sources, getString(R.string.t_debrid_services), if (linkedDebrids.isEmpty()) getString(R.string.t_none_connected) else getString(R.string.t_x_of_x_on, activeDebrids.size, linkedDebrids.size),
                if (activeDebrids.isEmpty()) getString(R.string.t_connect_offcloud_torbox_real_debrid_and)
                else getString(R.string.t_cached_links_play_from_x, activeDebrids.joinToString(" → ") { DebridServices.name(it) }), status = activeDebrids.isNotEmpty()) { navigate { debridServicesPage() } }
            val mediaFlow = MediaFlowProxy(store).load()
            settingsRow(sources, getString(R.string.t_mediaflow_proxy),
                if (!mediaFlow.ready) getString(R.string.t_off) else getString(R.string.t_mediaflow_x_items, mediaFlow.debrid.size, mediaFlow.addons.size),
                getString(R.string.t_mediaflow_row_desc), status = mediaFlow.ready && (mediaFlow.debrid.isNotEmpty() || mediaFlow.addons.isNotEmpty())) { navigate { mediaFlowPage() } }
            val easynewsLinked = Easynews.credentials(store) != null
            settingsRow(sources, getString(R.string.t_easynews), if (!easynewsLinked) getString(R.string.t_not_connected) else if (Easynews.enabled(store)) getString(R.string.t_on) else getString(R.string.t_off),
                getString(R.string.t_search_usenet_with_your_easynews_account),
                status = Easynews.active(store)) { easynewsActions() }
            val newsOn = runCatching { NewsProviders(store).load().count { it.enabled } }.getOrDefault(0)
            val indexersOn = runCatching { NewznabIndexers(store).load().count { it.enabled } }.getOrDefault(0)
            settingsRow(sources, getString(R.string.t_usenet), if (newsOn == 0 && indexersOn == 0) getString(R.string.t_not_set_up) else "$newsOn ${if (newsOn == 1) "provider" else "providers"} · $indexersOn ${if (indexersOn == 1) "indexer" else "indexers"}",
                getString(R.string.t_stream_straight_from_your_news_providers),
                status = newsOn > 0 && indexersOn > 0) { navigate { usenetPage() } }
            val torznab = runCatching { TorznabIndexers(store).load() }.getOrDefault(emptyList())
            settingsRow(sources, getString(R.string.tz_torznab), if (torznab.isEmpty()) getString(R.string.t_not_set_up) else getString(R.string.t_x_of_x_on, torznab.count { it.enabled }, torznab.size),
                getString(R.string.tz_row_desc), status = torznab.any { it.enabled } && activeDebrids.isNotEmpty()) { navigate { torznabPage() } }
            val providerList = runCatching { SourceProviders(store).load() }.getOrDefault(emptyList())
            settingsRow(sources, getString(R.string.t_source_providers), if (providerList.isEmpty()) getString(R.string.t_none_added) else getString(R.string.t_x_of_x_on, providerList.count { it.enabled }, providerList.size),
                getString(R.string.t_your_stremio_scraper_add_ons_such),
                status = providerList.any { it.enabled }) { navigate { sourceProvidersPage() } }
                }
                "tracking" -> {
            val tracking = settingsGroup(getString(R.string.t_tracking), "wetrakr")
            settingsRow(tracking, getString(R.string.t_service), if (trackerShowsName(trackerChoice)) wetrakr.name else "", getString(R.string.t_wetrakr_trakt_or_simkl),
                valueLogo = trackerLogo(trackerChoice)) { chooseTracker() }
            settingsRow(tracking, getString(R.string.t_account), if (wetrakr.signedIn()) getString(R.string.t_connected) else getString(R.string.t_not_connected),
                if (wetrakr.signedIn()) getString(R.string.t_select_to_sign_in_again) else wetrakr.relinkMessage() ?: getString(R.string.t_sign_in_with_a_code_to), status = wetrakr.signedIn()) { startWeTrakr() }
            if (wetrakr.signedIn()) settingsToggle(tracking, getString(R.string.t_use_x, wetrakr.name), getString(R.string.t_off_keeps_you_signed_in_but),
                wetrakr.enabled(), contentLabel = getString(R.string.t_use_x, wetrakr.name)) { on ->
                wetrakr.setEnabled(on); wetrakrOutbox.clearPending(); remoteProgress.clear(); retainedHome = null; refreshWatched(force = on)
            }
            settingsToggle(tracking, getString(R.string.t_scrobbling), getString(R.string.t_automatic_playback_updates_your_library_continue),
                wetrakr.scrobblingEnabled(), contentLabel = "${wetrakr.name} scrobbling") { on -> wetrakr.setScrobblingEnabled(on); wetrakrOutbox.clearPending() }
            if (wetrakr.supportsLists) settingsToggle(tracking, getString(R.string.t_liked_lists_on_home), getString(R.string.t_shows_your_liked_x_lists_as, wetrakr.name),
                store.get("wetrakr.home_liked_opt_in") == "true", contentLabel = getString(R.string.t_x_liked_lists_on_home, wetrakr.name)) { on -> store.put("wetrakr.home_liked_opt_in", on.toString()) }
            if (wetrakr.signedIn()) settingsRow(tracking, getString(R.string.t_disconnect_x, wetrakr.name), danger = true) {
                confirm(getString(R.string.t_disconnect_x_on_this_device, wetrakr.name)) { wetrakr.disconnect(); wetrakrOutbox.clearPending(); remoteProgress.clear(); refreshWatched(); refreshSettings() }
            }
            // The other services: sign in to keep their watch history too (and show their liked lists on Home).
            Trackers.ALL.filter { it != trackerChoice }.forEach { id ->
                val other = trackerApi(id)
                if (!other.signedIn()) settingsRow(tracking, getString(R.string.t_connect_x, other.name), "", other.relinkMessage() ?: getString(R.string.t_also_keep_history_on_x, other.name, wetrakr.name)) {
                    authorize(other.name, { other.startDeviceAuth() }, { other.pollDeviceAuth(it) }, cancel = { other.cancelDeviceAuth(it) })
                } else {
                    settingsToggle(tracking, getString(R.string.t_send_watch_history_to_x, other.name), getString(R.string.t_also_keep_history_on_x, other.name, wetrakr.name),
                        Trackers.sendsHistory(store, id), contentLabel = getString(R.string.t_send_watch_history_to_x, other.name)) { on ->
                        store.put(Trackers.historyKey(id), on.toString()); if (!on) trackerOutbox(id).clearPending()
                    }
                    settingsRow(tracking, getString(R.string.t_disconnect_x, other.name), danger = true) {
                        confirm(getString(R.string.t_disconnect_x_on_this_device, other.name)) { other.disconnect(); trackerOutbox(id).clearPending(); retainedHome = null; refreshSettings() }
                    }
                }
            }
                }
                "updates" -> {
            val updates = settingsGroup(getString(R.string.t_updates), "settings")
            settingsRow(updates, getString(R.string.t_check_for_updates), "${BuildConfig.APP_NAME} ${packageManager.getPackageInfo(packageName, 0).versionName.orEmpty().removeSuffix("-rajput")}") { startActivity(Intent(this, UpdateActivity::class.java)) }
            settingsToggle(updates, getString(R.string.t_check_on_startup), getString(R.string.t_looks_for_a_newer_signed_release),
                store.get("updates.startup") != "false", contentLabel = getString(R.string.t_check_for_updates_on_startup)) { on -> store.put("updates.startup", on.toString()) }
                }
                "about" -> {
            val version = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty().removeSuffix("-rajput")
            // The app: icon, name and version, then help and feedback, then the services it uses as a grid.
            val app = settingsGroup(getString(R.string.t_app), null, heading = false)
            val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(12)) }
            header.addView(ImageView(this).apply { setImageResource(R.drawable.pov_logo); scaleType = ImageView.ScaleType.FIT_CENTER
                background = rounded(Color.TRANSPARENT, 10); clipToOutline = true }, margin(46, 46))
            val names = column()
            names.addView(text("${BuildConfig.APP_NAME}", 18, ink, true))
            names.addView(text(getString(R.string.t_version_x_x, version, if (DeviceLayout.tv) "Android TV" else L10n.tr(R.string.t_phone, "Phone")), 12, muted), margin(-1, -2, top = 3))
            header.addView(names, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(14) })
            app.addView(header, margin(-1, -2))

            val about = settingsGroup(getString(R.string.t_help_feedback), null)
            // Only the app version and device are added to the bug link, shown on the form before sending.
            val appDetails = "${BuildConfig.APP_NAME} ${packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()} · ${if (DeviceLayout.tv) "TV" else "Phone"} · " +
                getString(R.string.t_x_x_android_x, android.os.Build.MANUFACTURER, android.os.Build.MODEL, android.os.Build.VERSION.RELEASE)
            settingsRow(about, getString(R.string.t_report_a_bug), BUG_PAGE.removePrefix("https://"), getString(R.string.t_something_not_working_tell_us_what)) {
                openWebPage(getString(R.string.t_report_a_bug), android.net.Uri.parse(BUG_PAGE).buildUpon().appendQueryParameter("app", appDetails).build().toString(), BUG_PAGE)
            }
            settingsRow(about, getString(R.string.t_request_a_feature), FEATURE_PAGE.removePrefix("https://"), getString(R.string.t_have_an_idea_that_would_make, BuildConfig.APP_SHORT)) {
                openWebPage(getString(R.string.t_request_a_feature), FEATURE_PAGE, FEATURE_PAGE)
            }
            settingsRow(about, getString(R.string.t_website), WEBSITE.removePrefix("https://"), getString(R.string.t_downloads_install_guide_and_help_for, BuildConfig.APP_NAME)) {
                openWebPage("${BuildConfig.APP_NAME} website", WEBSITE, WEBSITE)
            }
            settingsRow(about, getString(R.string.t_open_source_notices), "", getString(R.string.t_licences_and_credits_for_the_code)) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_open_source_notices)).setMessage(assets.open("NOTICE.txt").bufferedReader().use { it.readText() }).setPositiveButton(getString(R.string.t_close), null).show()
            }

            // Services the app uses: logo, name and one short line each. Credits for code are in Open-source notices.
            val services = listOf(
                Triple(R.drawable.pov_about_tmdb, "TMDB", getString(R.string.t_uses_the_tmdb_api_but_is)),
                Triple(R.drawable.pov_about_tvdb, getString(R.string.t_thetvdb), getString(R.string.t_show_details_with_your_tvdb_key)),
                Triple(R.drawable.pov_about_cinemeta, getString(R.string.t_cinemeta), getString(R.string.t_catalogs_and_details)),
                Triple(0, getString(R.string.t_kitsu), getString(R.string.t_anime_catalogs_and_ids)),
                Triple(R.drawable.pov_about_queuedup, getString(R.string.t_queued_up), getString(R.string.t_catalogs)),
                Triple(R.drawable.wetrakr_logo, getString(R.string.t_wetrakr), getString(R.string.t_tracking_and_lists)),
                Triple(R.drawable.trakt_logo, getString(R.string.t_trakt), getString(R.string.t_tracking_and_lists)),
                Triple(R.drawable.pov_about_simkl, getString(R.string.t_simkl), getString(R.string.t_tracking_and_lists)),
                Triple(R.drawable.pov_about_introdb, getString(R.string.t_theintrodb), getString(R.string.t_skip_intro_recap_and_credits_times)),
                Triple(R.drawable.pov_about_skipdb, getString(R.string.t_skipdb), getString(R.string.t_skipdb_credit)),
                Triple(0, getString(R.string.t_aniskip), getString(R.string.t_anime_skip_times)),
                Triple(R.drawable.pov_about_opensubtitles, getString(R.string.t_opensubtitles), getString(R.string.t_subtitles_found_online)),
                Triple(R.drawable.pov_about_subdl, getString(R.string.t_subdl), getString(R.string.t_subtitles_found_online)),
                Triple(R.drawable.pov_about_wyzie, getString(R.string.t_wyzie_subs), getString(R.string.t_subtitles_with_your_key)),
                Triple(R.drawable.pov_about_seekr, getString(R.string.t_seekr), getString(R.string.t_seek_previews_with_your_key)),
                // Cast without a TMDB key (FreeCast): TVmaze's data is CC BY-SA; Wikidata is CC0, its photos come from Wikimedia Commons.
                Triple(R.drawable.pov_about_tvmaze, "TVmaze", getString(R.string.ab_tvmaze_line)),
                Triple(R.drawable.pov_about_wikidata, "Wikidata", getString(R.string.ab_wikidata_line)),
                // Poster services (Settings → Home → Poster service).
                Triple(R.drawable.pov_about_rpdb, "RPDB", getString(R.string.ab_posters_line)),
                Triple(R.drawable.pov_about_topposters, "TOP Posters", getString(R.string.ab_posters_line)),
                Triple(0, "AIOratings", getString(R.string.ab_posters_line)),
                Triple(R.drawable.pov_about_openposterdb, "OpenPosterDB", getString(R.string.ab_posters_line)),
                Triple(R.drawable.pov_about_betterposters, "BetterPosters", getString(R.string.ab_posters_line)),
            )
            val powered = settingsGroup(getString(R.string.t_powered_by), null)
            gridRows(powered, services.map { (logo, name, line) ->
                val wordmark = logo == R.drawable.pov_about_tmdb || logo == R.drawable.pov_about_tvdb || logo == R.drawable.wetrakr_logo
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)); minimumHeight = dp(74)
                    // Focusable only so the remote can scroll down to every tile; OK does nothing.
                    isFocusable = DeviceLayout.tv; isFocusableInTouchMode = DeviceLayout.tv; tag = "tile:about:$name"; contentDescription = name
                }
                val mark: View = if (logo == 0) text(name.take(1), 14, ink, true).apply {
                    gravity = Gravity.CENTER; background = rounded(withAlpha(Color.WHITE, 30), 7)
                } else ImageView(this).apply {
                    setImageResource(logo); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_START
                    if (!wordmark) { background = rounded(Color.TRANSPARENT, 7); clipToOutline = true }
                }
                val slot = FrameLayout(this)
                slot.addView(mark, if (wordmark) FrameLayout.LayoutParams(-2, dp(when (logo) { R.drawable.pov_about_tvdb -> 26; R.drawable.wetrakr_logo -> 18; else -> 13 }), Gravity.CENTER_VERTICAL or Gravity.START)
                    else FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER_VERTICAL or Gravity.START))
                tile.addView(slot, margin(-1, 28))
                tile.addView(text(name, 13, ink, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 8))
                tileFocus(tile)
                tile
            }, if (DeviceLayout.phone) 3 else 5)
            // TMDB's terms ask for this notice wherever its data is used.
            powered.addView(text(getString(R.string.t_this_product_uses_the_tmdb_api), 11, muted).apply {
                setTypeface(typeface, android.graphics.Typeface.ITALIC) }, margin(-1, -2, bottom = 4).apply { leftMargin = dp(14); rightMargin = dp(14) })
            // Trakt's API Use Policy asks for this notice in the app's About screen.
            powered.addView(text(getString(R.string.t_app_uses_trakt_notice, BuildConfig.APP_NAME), 11, muted).apply {
                setTypeface(typeface, android.graphics.Typeface.ITALIC) }, margin(-1, -2, bottom = 10).apply { leftMargin = dp(14); rightMargin = dp(14) })
                }
            }
        } finally { settingsTarget = null }
    }

    /**
     * After a settings sub-page redraws itself for a change made on it: the same scroll position, and focus back on
     * the control that was pressed ([tag]) on the TV. Runs once the new rows are laid out.
     */
    private fun keepPlace(id: Int, tag: String, scrollY: Int) {
        body.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (body.viewTreeObserver.isAlive) body.viewTreeObserver.removeOnPreDrawListener(this)
                if (id != generation || isDestroyed) return true
                if (DeviceLayout.tv) body.findViewWithTag<View>(tag)?.takeIf { it.isFocusable }?.requestFocus()
                scroller.scrollTo(0, scrollY)
                wantsContentFocus = false; pendingFocus = null
                return true
            }
        })
    }

    // Short names fit seven cards across the TV; each section's own headings keep the full names.
    private val settingsSections = listOf("account" to R.string.t_account, "home" to R.string.t_home, "playback" to R.string.t_playback,
        "captions" to R.string.t_audio_subtitles, "sources" to R.string.t_sources, "tracking" to R.string.t_tracking,
        "updates" to R.string.t_updates, "about" to R.string.t_about)
    /** The Settings section shown under the cards, remembered between visits. */
    private var settingsSection: String
        get() = store.get(SETTINGS_SECTION).takeIf { saved -> settingsSections.any { it.first == saved } } ?: "home"
        set(value) { store.put(SETTINGS_SECTION, value) }
    private var settingsContent: LinearLayout? = null
    /** Where settingsGroup adds its cards while a section is being built (null: the page body). */
    private var settingsTarget: LinearLayout? = null
    private var settingsCardsAt = 0L
    /** Switches the section shown under the cards (set by the current cards row). */
    private var settingsChoose: ((String) -> Unit)? = null
    private var refreshingSettings = false

    private fun settingsSummary(id: String): String = when (id) {
        "account" -> if (cloud.signedIn) cloud.email else getString(R.string.t_back_up_your_setup)
        "home" -> if (store.get(TMDB_KEY).isBlank()) getString(R.string.t_cinemeta_catalogs) else getString(R.string.t_tmdb_connected)
        "playback" -> listOfNotNull(if (store.get(AUTOPLAY_FIRST) == "true") getString(R.string.t_auto_play_on) else getString(R.string.t_auto_play_off),
            if (SkipButtonPreferences(this).enabled) getString(R.string.t_skip_buttons) else null).joinToString(" · ")
        "captions" -> "${SubtitlePreferences(this).languageLabel} subtitles"
        "sources" -> {
            val debrids = DebridServices.connected(store).size
            val addons = runCatching { SourceProviders(store).load().count { it.enabled } }.getOrDefault(0)
            listOfNotNull("$debrids debrid", "$addons add-on${if (addons == 1) "" else "s"}", if (Easynews.active(store)) getString(R.string.t_easynews) else null).joinToString(" · ")
        }
        "tracking" -> "${wetrakr.name} · ${when { !wetrakr.signedIn() -> "not connected"; !wetrakr.enabled() -> "off"; else -> "connected" }}"
        "updates" -> getString(R.string.t_version_x, packageManager.getPackageInfo(packageName, 0).versionName.orEmpty().removeSuffix("-rajput"))
        else -> getString(R.string.t_x_credits, WEBSITE.removePrefix("https://"))
    }

    private fun settingsIcon(id: String): String? = when (id) {
        "account" -> "account"; "home" -> "home"; "playback" -> "nowplaying"; "captions" -> "series"; "sources" -> "library"; "tracking" -> "wetrakr"
        "updates" -> "settings"; else -> null
    }

    /**
     * The Settings tab bar: one rounded bar of section names. On the TV a white highlight glides from tab to tab
     * (the player controls' [SlidingFocusPill]) and moving onto a tab shows that section below; on a phone it
     * scrolls sideways and a tap chooses. While focus is down in the settings, the shown section keeps a soft pill.
     */
    private fun settingsCards(selected: String) {
        // The tabs' own row carries the gliding highlight as its background; the rounded bar sits on a wrapper.
        val strip = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; clipToPadding = false; clipChildren = false }
        val bar = FrameLayout(this).apply {
            setPadding(dp(5), dp(5), dp(5), dp(5)); background = rounded(withAlpha(Color.WHITE, 20), 30)
            addView(strip, FrameLayout.LayoutParams(-2, -2))
        }
        val row: android.view.ViewGroup = if (DeviceLayout.tv) FrameLayout(this).apply {
            clipToPadding = false; clipChildren = false
            addView(bar, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL))
        } else android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipToPadding = false; clipChildren = false; overScrollMode = View.OVER_SCROLL_NEVER
            addView(bar)
        }
        body.addView(row, margin(-1, -2, top = 2, bottom = 10))
        settingsCardsAt = android.os.SystemClock.elapsedRealtime()
        val tabs = LinkedHashMap<String, TextView>()
        val glide = SlidingFocusPill(strip, fadeText = false)
        // The shown section's soft pill, only while the highlight is elsewhere (it would cover the glide).
        fun mark() {
            val inBar = strip.hasFocus()
            tabs.forEach { (id, tab) ->
                val chosen = id == settingsSection
                tab.background = if (chosen && !inBar) rounded(withAlpha(Color.WHITE, 46), 24) else null
                if (!tab.isFocused) tab.setTextColor(if (chosen) ink else muted)
            }
        }
        fun choose(id: String) {
            if (id == settingsSection) return
            settingsSection = id
            mark()
            settingsSectionContent(id)
        }
        settingsChoose = ::choose
        settingsSections.forEach { (id, labelRes) ->
            val label = getString(labelRes)
            val tab = text(label, 15, muted, true).apply {
                gravity = Gravity.CENTER; maxLines = 1; setPadding(dp(18), dp(9), dp(18), dp(9))
                isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
                tag = "settings-section:$id"; contentDescription = label
            }
            tabs[id] = tab
            tab.setOnClickListener { choose(id) }
            tab.setOnFocusChangeListener { _, focused ->
                glide.focusChanged(tab, focused)
                tab.setTextColor(if (focused) Color.BLACK else if (id == settingsSection) ink else muted)
                strip.post { if (!isDestroyed) mark() }
                // Moving along the tabs switches section; focus set by the page itself as it opens does not.
                if (focused && DeviceLayout.tv && android.os.SystemClock.elapsedRealtime() - settingsCardsAt > 500) {
                    tab.postDelayed({ if (tab.hasFocus() && !isDestroyed) choose(id) }, 180)
                }
            }
            strip.addView(tab, LinearLayout.LayoutParams(-2, -2))
        }
        mark()
        val chosenTab = tabs[selected]
        if (row is android.widget.HorizontalScrollView) row.post { chosenTab?.let { row.scrollTo((it.left - dp(24)).coerceAtLeast(0), 0) } }
        // Opening Settings puts focus on the chosen section's tab (a refresh or Back restores the row that was focused).
        if (!refreshingSettings && pendingFocus == null && DeviceLayout.tv) {
            val opened = generation
            body.postDelayed({ if (opened == generation && !isDestroyed && destination == "settings") chosenTab?.requestFocus() }, 60)
        }
    }

    /** Phone: opens [address] in the browser. TV: a QR code of it to scan, with [shown] written underneath. */
    private fun openWebPage(title: String, address: String, shown: String) {
        if (DeviceLayout.phone) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(address))) }; return }
        val code = ImageView(this).apply { setImageBitmap(qrBitmap(address, dp(200))); background = rounded(Color.WHITE, 8); setPadding(dp(8), dp(8), dp(8), dp(8)) }
        val box = column().apply { gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(20), dp(12), dp(20), dp(8)) }
        box.addView(code, LinearLayout.LayoutParams(dp(200), dp(200)))
        box.addView(text(shown.removePrefix("https://"), 16, ink, true).apply { gravity = Gravity.CENTER }, margin(-2, -2, top = 12))
        box.addView(text(getString(R.string.t_scan_with_your_phone_s_camera), 12, muted).apply { gravity = Gravity.CENTER }, margin(-2, -2, top = 4))
        AlertDialog.Builder(this).setTitle(title).setView(box).setPositiveButton(getString(R.string.t_close), null).show()
    }

    /** A titled card that holds one group of settings rows. */
    /** A settings card; [heading] off leaves out its small title (a page whose own title already names it). */
    private fun settingsGroup(title: String, icon: String?, heading: Boolean = true): LinearLayout {
        val parent = settingsTarget ?: body
        val first = if (settingsTarget != null) parent.childCount == 0 else body.childCount <= 2
        if (heading) {
            val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
            if (icon != null) header.addView(NavigationIconView(this, icon, muted), margin(16, 16, right = 8))
            header.addView(text(title.uppercase(), 11, muted, true).apply { letterSpacing = 0.12f })
            parent.addView(header, margin(-1, -2, top = if (first) 6 else 22, bottom = 8))
        } else parent.addView(View(this), margin(-1, 6))
        val card = column().apply { background = rounded(if (flix) withAlpha(Color.WHITE, 13) else panel, 12); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        parent.addView(card, margin(-1, -2))
        return card
    }

    private fun settingsDivider(card: LinearLayout) {
        if (card.childCount == 0) return
        card.addView(View(this).apply { setBackgroundColor(withAlpha(Color.WHITE, 16)) }, margin(-1, 1).apply { leftMargin = dp(12); rightMargin = dp(12) })
    }

    /** One settings row: label and help text on the left, the current value and a chevron on the right. */
    private fun settingsRow(card: LinearLayout, label: String, value: String = "", description: String = "",
                            status: Boolean? = null, danger: Boolean = false, valueLogo: Int = 0, action: () -> Unit) {
        settingsDivider(card)
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(11), dp(12), dp(11))
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; tag = "setting:$label"
            contentDescription = if (value.isBlank()) label else "$label · $value"
        }
        val copy = column()
        copy.addView(text(label, 14, if (danger) 0xFFFF6B6B.toInt() else ink, true))
        if (description.isNotBlank()) copy.addView(text(description, 11, muted).apply { setLineSpacing(dp(1).toFloat(), 1f) }, margin(-1, -2, top = 4))
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        // A connection value is tinted: green when connected, muted otherwise.
        val tint = when (status) { true -> 0xFF46D369.toInt(); else -> muted }
        if (DeviceLayout.phone && value.length > PHONE_INLINE_VALUE) copy.addView(text(value, 12, tint, true), margin(-1, -2, top = 6))
        else if (value.isNotBlank() || valueLogo != 0) {
            if (valueLogo != 0) row.addView(ImageView(this).apply { setImageResource(valueLogo); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER },
                LinearLayout.LayoutParams(-2, dp(18)).apply { leftMargin = dp(16) })
            if (value.isNotBlank()) row.addView(text(value, 12, tint, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.END },
                margin(-2, -2).apply { leftMargin = dp(if (valueLogo != 0) 8 else 16) })
        }
        if (!danger) row.addView(text("›", 18, muted, true), margin(-2, -2).apply { leftMargin = dp(10) })
        row.setOnFocusChangeListener { view, focused ->
            view.background = if (focused) rounded(withAlpha(Color.WHITE, if (flix) 34 else 24), 9) else null
            view.foreground = if (focused) FocusRingDrawable(if (flix) Color.WHITE else accent, dp(9).toFloat(), true, dp(1).toFloat()) else null
        }
        row.setOnClickListener {
            settingsReturnIndex = focusController.focusedIndex(); settingsReturnScroll = scroller.scrollY
            action()
        }
        card.addView(row.pressable(9), margin(-1, -2))
    }

    /** A Playback settings page: links and sorting, auto-play, or the player. Back returns to Playback. */
    private fun playbackPage(section: String) {
        current = { playbackPage(section) }
        destination = "settings"; refreshNavigation()
        val (title, subtitle) = when (section) {
            "links" -> getString(R.string.t_links_sorting) to getString(R.string.t_how_links_are_ordered_and_which)
            "autoplay" -> getString(R.string.t_auto_play) to getString(R.string.t_what_play_starts_on_its_own)
            "rules", "filters", "preferred", "qualities" -> getString(R.string.t_link_filters) to getString(R.string.t_which_links_show_which_are_hidden)
            "words:prefer" -> getString(R.string.t_your_words_to_prefer) to getString(R.string.t_links_with_these_words_move_up)
            "words:hide" -> getString(R.string.t_your_words_to_hide) to getString(R.string.t_links_with_any_of_these_words)
            "groups" -> getString(R.string.t_trusted_release_groups) to getString(R.string.t_lists_of_well_known_release_groups)
            "trailers" -> getString(R.string.t_trailers) to getString(if (DeviceLayout.phone) R.string.t_trailers_phone_page else R.string.t_trailers_on_details_pages_and_when)
            else -> if (section.startsWith("group:")) (LinkRules.groupSet(section.removePrefix("group:"))?.label ?: getString(R.string.t_release_groups)) to
                (if (LinkRules.GROUP_SETS.any { it.id == section.removePrefix("group:") }) getString(R.string.t_trusted_release_groups_best_first_links)
                else getString(R.string.t_links_from_groups_that_are_on))
            else getString(R.string.t_player) to getString(R.string.t_the_player_s_extras_mini_player)
        }
        page(title, subtitle)
        // The page title already names the card.
        val playback = settingsGroup(title, "nowplaying", heading = false)
        if (section.startsWith("group:")) { groupListPage(playback, section.removePrefix("group:")); return }
        when (section) {
            "trailers" -> {
            val prefs = getSharedPreferences("pov_hero_trailers", 0)
            val on = heroTrailersEnabled()
            fun save(key: String, value: Boolean, redraw: Boolean = false) { prefs.edit().putBoolean(key, value).apply(); heroTrailer?.stop(); if (redraw) refreshSettings() }
            settingsRow(playback, getString(R.string.t_trailer_language), TrailerLanguage.label(this), getString(R.string.t_trailer_language_hint)) {
                val choices = TrailerLanguage.CHOICES
                AlertDialog.Builder(this).setTitle(getString(R.string.t_trailer_language))
                    .setSingleChoiceItems(choices.map { TrailerLanguage.label(this, it.code) }.toTypedArray(), choices.indexOfFirst { it.code == TrailerLanguage.get(this) }) { dialog, index ->
                        TrailerLanguage.set(this, choices[index].code); heroTrailer?.stop(); dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            tileGrid(playback, listOf(
                Tile("trailers", getString(R.string.t_trailers), getString(R.string.t_details_pages_and_home_posters), on) { value -> save("enabled", value, redraw = true) },
                Tile("trailer_sound", getString(R.string.t_trailer_sound), getString(R.string.t_muted_when_off), heroTrailerSoundEnabled(), enabled = on) { value -> save("sound", value) },
                Tile("trailer_hq", getString(R.string.t_high_quality_2), getString(R.string.t_vp9_when_the_tv_can), heroTrailerHighQuality(), enabled = on) { value -> save("high_quality", value) },
                Tile("trailer_fill", getString(R.string.t_fill_screen), getString(R.string.t_zoom_to_remove_bars), heroTrailerFillEnabled(), enabled = on) { value -> save("fill_screen", value) },
            ), columns = if (DeviceLayout.phone) 2 else 4)
            playback.addView(text(getString(R.string.t_the_rotating_top_recommendations_show_backdrop), 11, muted),
                margin(-1, -2, bottom = 8).apply { leftMargin = dp(10); rightMargin = dp(10) })
            }
            "links" -> {
            settingsRow(playback, getString(R.string.t_link_sorting), SourceSortPreferences(this).label,
                getString(R.string.t_library_links_on_top_or_off)) {
                SourceSortPreferences.show(this, { refreshSettings() }) { navigate { playbackPage("preferred") } }
            }
            val sortPreferences = SourceSortPreferences(this)
            settingsRow(playback, getString(R.string.t_best_per_quality), if (sortPreferences.bestPerQuality == 0) getString(R.string.t_off_all_links) else getString(R.string.t_x_per_quality, sortPreferences.bestPerQuality),
                getString(R.string.t_show_only_the_best_links_of)) {
                NumberStepper.show(this, getString(R.string.t_best_per_quality), getString(R.string.t_links_kept_for_each_quality_0), sortPreferences.bestPerQuality,
                    SourceSortPreferences.BEST_PER_QUALITY_RANGE, { if (it == 0) getString(R.string.t_off) else "$it ${if (it == 1) "link" else "links"}" }) { count ->
                    sortPreferences.bestPerQuality = count; refreshSettings()
                }
            }
            val untilPrefs = SourceSearchPreferences(this)
            val until = untilPrefs.searchUntil(sortPreferences.keepSearching)
            settingsRow(playback, getString(R.string.t_search_goal), untilPrefs.untilLabel(until, sortPreferences.bestPerQuality),
                getString(R.string.t_when_the_search_is_done_when) +
                getString(R.string.t_good_links_play_at_once_suit) +
                getString(R.string.t_time_limit_ends_is_the_default) +
                getString(R.string.t_the_other_goals_stop_early_and)) {
                val modes = SourceSearchPreferences.UNTIL_MODES
                val labels = listOf(getString(R.string.t_time_limit_ends_default_wait_for),
                    getString(R.string.t_good_links_needed_stop_once_this),
                    getString(R.string.t_best_per_quality_is_full_stop, sortPreferences.bestPerQuality.takeIf { it > 0 } ?: "N"),
                    getString(R.string.t_either_one_good_links_needed_or))
                AlertDialog.Builder(this).setTitle(getString(R.string.t_search_goal)).setSingleChoiceItems(labels.toTypedArray(), modes.indexOf(until)) { dialog, index ->
                    dialog.dismiss()
                    val mode = modes[index]
                    untilPrefs.setSearchUntil(mode)
                    if (mode == SourceSearchPreferences.UNTIL_BEST || mode == SourceSearchPreferences.UNTIL_EITHER) {
                        if (sortPreferences.bestPerQuality == 0) toast(getString(R.string.t_set_best_per_quality_first_or))
                    }
                    if (mode == SourceSearchPreferences.UNTIL_LINKS || mode == SourceSearchPreferences.UNTIL_EITHER) {
                        NumberStepper.show(this, getString(R.string.t_good_links_needed), getString(R.string.t_the_search_stops_once_this_many), untilPrefs.goodLinksNeeded,
                            SourceSearchPreferences.GOOD_LINKS_RANGE, { "$it ${if (it == 1) "link" else "links"}" }) { count ->
                            untilPrefs.goodLinksNeeded = count; refreshSettings()
                        }
                    }
                    refreshSettings()
                }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            val linkRules = SourceSortPreferences(this).rules
            val preferCount = linkRules.preferWords.size + linkRules.preferPresets.size + (if (linkRules.preferPattern.isNotBlank()) 1 else 0)
            val hideCount = linkRules.hideCount(LowQualityReleases.hidden(store))
            val hiddenQualityCount = linkRules.hiddenQualities.size
            settingsRow(playback, getString(R.string.t_link_filters), getString(R.string.t_x_hide_x_prefer, hideCount, preferCount) + if (hiddenQualityCount > 0) getString(R.string.t_x_x_off, hiddenQualityCount, if (hiddenQualityCount == 1) "quality" else "qualities") else "",
                getString(R.string.t_qualities_to_show_what_to_hide)) {
                navigate { playbackPage("rules") }
            }
            val searchPreferences = SourceSearchPreferences(this)
            val ownLimits = (SourceProviders(store).load().map { it.id } + "easynews").count { searchPreferences.ownLimit(it) > 0 }
            settingsRow(playback, getString(R.string.t_max_search_time), searchPreferences.timeLimitLabel + if (ownLimits > 0) getString(R.string.t_x_add_on_x_own, ownLimits, if (ownLimits == 1) "" else "s") else "",
                getString(R.string.t_how_long_the_search_waits_for)) {
                navigate { maxSearchTimePage() }
            }
            val badgeStyle = BadgeStyle.current(this)
            settingsRow(playback, getString(R.string.t_badge_style), badgeStyle.label, getString(R.string.t_how_the_quality_hdr_audio_and, badgeStyle.description)) { chooseBadgeStyle() }
            settingsToggle(playback, getString(R.string.t_compact_link_list), getString(R.string.t_one_line_link_names_the_selected),
                LinkListPreferences.compact(this)) { on -> LinkListPreferences.setCompact(this, on) }
            settingsToggle(playback, getString(R.string.t_hide_uncached_links), getString(R.string.t_show_only_links_that_play_at),
                store.get(HIDE_UNCACHED) == "true") { on -> store.put(HIDE_UNCACHED, on.toString()) }
            }
            "rules", "filters", "preferred", "qualities" -> linkFilterTiles(playback)
            "words:prefer" -> {
                val sort = SourceSortPreferences(this)
                wordRows(playback, sort.rules.preferWords, getString(R.string.t_preferred_word), "PSA") { list -> sort.rules = sort.rules.copy(preferWords = list) }
            }
            "words:hide" -> {
                val sort = SourceSortPreferences(this)
                wordRows(playback, sort.rules.hideWords, getString(R.string.t_hide_word), "YIFY") { list -> sort.rules = sort.rules.copy(hideWords = list) }
            }
            "groups" -> {
                val sort = SourceSortPreferences(this)
                val rules = sort.rules
                LinkRules.GROUP_SETS.forEach { set ->
                    settingsToggle(playback, set.label, rules.activeGroups(set).take(8).joinToString(", ").ifEmpty { getString(R.string.t_every_group_in_this_list_is) } +
                        if (rules.activeGroups(set).size > 8) "…" else "", set.id in rules.groupSets) { on ->
                        sort.rules = sort.rules.let { it.copy(groupSets = if (on) it.groupSets + set.id else it.groupSets - set.id) }
                    }
                }
                settingsRow(playback, getString(R.string.t_edit_a_list), "", getString(R.string.t_switch_single_groups_on_or_off)) {
                    val labels = LinkRules.GROUP_SETS.map { getString(R.string.t_x_x_of_x_on, it.label, rules.activeGroups(it).size, rules.groups(it).size) }
                    AlertDialog.Builder(this).setTitle(getString(R.string.t_edit_which_list)).setItems(labels.toTypedArray()) { _, which ->
                        navigate { playbackPage("group:${LinkRules.GROUP_SETS[which].id}") }
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
                }
            }
            "autoplay" -> {
            val searchPreferences = SourceSearchPreferences(this)
            val mode = searchPreferences.mode(store.get(AUTOPLAY_FIRST) == "true")
            settingsRow(playback, getString(R.string.t_auto_play), searchPreferences.modeLabel(mode),
                getString(R.string.t_what_play_starts_on_its_own_2) +
                getString(R.string.t_the_link_shows_for_x_seconds, SourceSearchPreferences.COUNTDOWN_SECONDS)) {
                val modes = SourceSearchPreferences.MODES
                val labels = listOf(getString(R.string.t_off_show_the_link_list), getString(R.string.t_first_good_link_fastest), getString(R.string.t_best_link_after_a_few_seconds), getString(R.string.t_best_link_when_the_search_ends))
                AlertDialog.Builder(this).setTitle(getString(R.string.t_auto_play))
                    .setSingleChoiceItems(labels.toTypedArray(), modes.indexOf(mode)) { dialog, index ->
                        searchPreferences.setMode(modes[index]); store.put(AUTOPLAY_FIRST, (modes[index] != SourceSearchPreferences.OFF).toString())
                        dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            if (mode == SourceSearchPreferences.WAIT) settingsRow(playback, getString(R.string.t_wait_before_auto_play), "${searchPreferences.waitSeconds} seconds",
                getString(R.string.t_how_long_the_search_collects_links)) {
                NumberStepper.show(this, getString(R.string.t_wait_before_auto_play), "", searchPreferences.waitSeconds, SourceSearchPreferences.WAIT_RANGE, { "$it seconds" }) { seconds ->
                    searchPreferences.waitSeconds = seconds; refreshSettings()
                }
            }
            settingsToggle(playback, getString(R.string.t_auto_play_limit), getString(R.string.t_auto_play_skips_links_above_your),
                store.get(AUTOPLAY_LIMIT_ON) == "true") { on -> store.put(AUTOPLAY_LIMIT_ON, on.toString()); refreshSettings() }
            if (store.get(AUTOPLAY_LIMIT_ON) == "true") {
                settingsRow(playback, getString(R.string.t_highest_bitrate), getString(R.string.t_x_mbps, autoplayMaxMbps()), getString(R.string.t_for_movies_and_episodes_pick_it)) {
                    NumberStepper.show(this, getString(R.string.t_highest_bitrate), getString(R.string.t_auto_play_picks_links_up_to), autoplayMaxMbps(), 1..500, { getString(R.string.t_x_mbps, it) }) { mbps ->
                        store.put(AUTOPLAY_MAX_MBPS, mbps.toString()); refreshSettings()
                    }
                }
                listOf(false to getString(R.string.t_movie), true to getString(R.string.t_episode)).forEach { (episode, kind) ->
                    settingsRow(playback, getString(R.string.t_x_size_fallback, kind), "${autoplayLimitGb(episode)} GB", getString(R.string.t_used_when_the_x_s_runtime, kind.lowercase())) {
                        NumberStepper.show(this, getString(R.string.t_x_size_fallback, kind), getString(R.string.t_largest_x_file_when_its_runtime, kind.lowercase()), autoplayLimitGb(episode), 1..1000, { "$it GB" }) { gb ->
                            store.put(if (episode) AUTOPLAY_MAX_GB_EPISODE else AUTOPLAY_MAX_GB, gb.toString()); refreshSettings()
                        }
                    }
                }
            }
            settingsToggle(playback, getString(R.string.t_auto_play_next_episode), getString(R.string.t_when_an_episode_s_credits_start) +
                getString(R.string.t_in_the_last_12_seconds_when),
                SkipButtonPreferences(this).autoNext) { on -> SkipButtonPreferences(this).autoNext = on }
            }
            else -> {
            val readAhead = ReadAheadPreferences(this)
            settingsRow(playback, getString(R.string.t_read_ahead), readAhead.mode.label,
                getString(R.string.t_how_far_ahead_the_player_downloads)) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_read_ahead))
                    .setSingleChoiceItems(ReadAhead.entries.map { it.label }.toTypedArray(), readAhead.mode.ordinal) { dialog, index ->
                        readAhead.mode = ReadAhead.entries[index]; dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            settingsRow(playback, getString(R.string.t_player_engine), PlayerEngine.label(this),
                getString(R.string.t_player_engine_hint)) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_player_engine))
                    .setSingleChoiceItems(PlayerEngine.CHOICES.map { PlayerEngine.label(this, it) }.toTypedArray(), PlayerEngine.CHOICES.indexOf(PlayerEngine.get(this))) { dialog, index ->
                        PlayerEngine.set(this, PlayerEngine.CHOICES[index]); dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            settingsToggle(playback, getString(R.string.t_auto_fallback), getString(R.string.t_auto_fallback_hint),
                PlaybackFallback.enabled(this)) { on -> PlaybackFallback.setEnabled(this, on) }
            settingsRow(playback, getString(R.string.t_start_timeout), PlaybackFallback.timeoutLabel(this),
                getString(R.string.t_start_timeout_hint)) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_start_timeout))
                    .setSingleChoiceItems(PlaybackFallback.TIMEOUTS.map { PlaybackFallback.timeoutLabel(this, it) }.toTypedArray(),
                        PlaybackFallback.TIMEOUTS.indexOf(PlaybackFallback.timeoutSeconds(this))) { dialog, index ->
                        PlaybackFallback.setTimeoutSeconds(this, PlaybackFallback.TIMEOUTS[index]); dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            settingsRow(playback, getString(R.string.t_play_videos_with), ExternalPlayer.label(this),
                getString(R.string.t_play_videos_with_hint)) {
                val apps = ExternalPlayer.players(this)
                val values = listOf(ExternalPlayer.BUILT_IN, ExternalPlayer.ASK) + apps.map { it.first }
                val labels = listOf(getString(R.string.t_built_in_player), getString(R.string.t_ask_each_time)) + apps.map { it.second }
                AlertDialog.Builder(this).setTitle(getString(R.string.t_play_videos_with))
                    .setSingleChoiceItems(labels.toTypedArray(), values.indexOf(ExternalPlayer.choice(this)).coerceAtLeast(0)) { dialog, index ->
                        ExternalPlayer.set(this, values[index]); dialog.dismiss(); refreshSettings()
                        // Kodi and Dune stay open after a video: coming back to Nabrio by itself needs this permission.
                        if (values[index] != ExternalPlayer.BUILT_IN && !ExternalPlayer.canReturn(this)) {
                            AlertDialog.Builder(this).setTitle(getString(R.string.t_come_back_to_nabrio))
                                .setMessage(getString(R.string.t_come_back_to_nabrio_hint))
                                .setPositiveButton(getString(R.string.t_open_settings)) { _, _ ->
                                    if (!ExternalPlayer.openReturnSettings(this)) toast(getString(R.string.t_this_device_has_no_display_over))
                                }.setNegativeButton(getString(R.string.t_not_now), null).show()
                        }
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            val videoPreferences = VideoCompatibilityPreferences(this)
            settingsRow(playback, getString(R.string.t_dolby_vision), videoPreferences.mode.label,
                getString(R.string.t_applies_to_the_next_video_uses)) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_dolby_vision_compatibility))
                    .setSingleChoiceItems(DolbyVisionMode.entries.map { it.label }.toTypedArray(), videoPreferences.mode.ordinal) { dialog, index ->
                        videoPreferences.mode = DolbyVisionMode.entries[index]; dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            fun frameRateLabel(value: String) = when (value) {
                FrameRateMatch.OFF -> getString(R.string.t_off)
                FrameRateMatch.ALWAYS -> getString(R.string.t_always)
                else -> getString(R.string.t_only_when_seamless)
            }
            settingsRow(playback, getString(R.string.t_match_frame_rate), frameRateLabel(FrameRateMatch.mode(this)),
                getString(R.string.t_switches_the_tv_to_the_video_s)) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_match_frame_rate))
                    .setSingleChoiceItems(FrameRateMatch.CHOICES.map(::frameRateLabel).toTypedArray(), FrameRateMatch.CHOICES.indexOf(FrameRateMatch.mode(this))) { dialog, index ->
                        FrameRateMatch.set(this, FrameRateMatch.CHOICES[index]); dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }

            val skipStep = SkipStepPreferences(this)
            settingsRow(playback, getString(R.string.t_skip_step), getString(R.string.t_x_seconds_short, skipStep.seconds), getString(R.string.t_skip_step_hint)) {
                val options = SkipStepPreferences.OPTIONS
                AlertDialog.Builder(this).setTitle(getString(R.string.t_skip_step))
                    .setSingleChoiceItems(options.map { getString(R.string.t_x_seconds_short, it) }.toTypedArray(), options.indexOf(skipStep.seconds)) { dialog, index ->
                        SkipStepPreferences(this).seconds = options[index]; dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            settingsToggle(playback, getString(R.string.t_mini_player), getString(R.string.t_leaving_the_player_keeps_the_video),
                MiniPlayerPreferences(this).enabled) { on -> MiniPlayerPreferences(this).enabled = on }
            settingsToggle(playback, getString(R.string.t_skip_buttons_2), getString(R.string.t_skip_intro_skip_recap_and_skip) +
                getString(R.string.t_times_come_from_theintrodb_skipdb_and_aniskip),
                SkipButtonPreferences(this).enabled) { on -> SkipButtonPreferences(this).enabled = on }
            settingsToggle(playback, getString(R.string.t_seek_previews_seekr), getString(R.string.t_shows_a_thumbnail_of_the_scene),
                SeekrPreferences(this).enabled) { on -> SeekrPreferences(this).enabled = on }
            // Built-in previews, made on this device from the video itself (for titles Seekr doesn't have).
            val builtIn = BuiltInPreviewPreferences(this)
            settingsToggle(playback, getString(R.string.t_built_in_seek_previews), getString(R.string.t_built_in_seek_previews_hint),
                builtIn.enabled) { on -> BuiltInPreviewPreferences(this).enabled = on; refreshSettings() }
            if (builtIn.enabled) settingsRow(playback, getString(R.string.t_start_playback_when), getString(R.string.t_x_of_previews_ready, builtIn.startAt),
                getString(R.string.t_start_playback_when_hint)) {
                val steps = BuiltInPreviewPreferences.STEPS
                AlertDialog.Builder(this).setTitle(getString(R.string.t_start_playback_when))
                    .setSingleChoiceItems(steps.map { if (it == 0) getString(R.string.t_at_once) else getString(R.string.t_x_of_previews_ready, it) }.toTypedArray(),
                        steps.indexOf(builtIn.startAt)) { dialog, index ->
                        BuiltInPreviewPreferences(this).startAt = steps[index]; dialog.dismiss(); refreshSettings()
                    }.setNegativeButton(getString(R.string.t_cancel), null).show()
            }
            seekrInfo(playback)
            val seekr = store.get(SeekrPreferences.KEY)
            val seekrBuilt = BuildConfig.SEEKR_KEY.isNotBlank()
            settingsRow(playback, getString(R.string.t_seekr_api_key), if (seekr.isNotBlank()) getString(R.string.t_connected) else if (seekrBuilt) getString(R.string.t_built_in) else getString(R.string.t_not_set),
                getString(R.string.t_put_your_api_key_from_seekr),
                status = seekr.isNotBlank() || seekrBuilt) {
                inputSetting(getString(R.string.t_seekr_api_key), getString(R.string.t_paste_your_key_from_seekr_tv), "", secret = true) { key ->
                    store.put(SeekrPreferences.KEY, key.trim()); refreshSettings()
                    // Ask Seekr whether it accepts the key, so a typo is caught here rather than as missing previews later.
                    Thread {
                        val ok = runCatching { kotlinx.coroutines.runBlocking { tv.seekr.previews.android.Seekr.create(key.trim()).validateKey() } }.getOrNull()
                        runOnUiThread { toast(when (ok) { true -> getString(R.string.t_seekr_key_saved_seekr_accepts_the); false -> getString(R.string.t_seekr_key_saved_but_seekr_doesn); null -> getString(R.string.t_seekr_key_saved_couldn_t_reach) }) }
                    }.start()
                }
            }
            if (seekr.isNotBlank()) settingsRow(playback, getString(R.string.t_remove_seekr_key), danger = true) {
                confirm(getString(R.string.t_remove_your_seekr_key)) { store.remove(SeekrPreferences.KEY); refreshSettings() }
            }
            }
        }
        body.addView(View(this), margin(-1, 24))
        focusAfterRender(generation)
    }

    /** Each add-on's own time limit (0 = follow the max search time), with its average answer time to go by. */
    private fun maxSearchTimePage() {
        current = { maxSearchTimePage() }
        destination = "settings"; refreshNavigation()
        val search = SourceSearchPreferences(this)
        val global = if (search.timeLimitSeconds == 0) getString(R.string.t_no_limit) else "${search.timeLimitSeconds} s"
        page(getString(R.string.t_max_search_time), getString(R.string.t_how_long_the_search_waits_for_2))
        val overall = settingsGroup(getString(R.string.t_all_add_ons), "library", heading = false)
        settingsRow(overall, getString(R.string.t_all_add_ons), search.timeLimitLabel, getString(R.string.t_the_time_for_every_add_on)) {
            NumberStepper.show(this, getString(R.string.t_max_search_time), getString(R.string.t_0_no_limit_wait_for_every), search.timeLimitSeconds,
                SourceSearchPreferences.TIME_LIMIT_RANGE, { if (it == 0) getString(R.string.t_no_limit_2) else "$it seconds" }) { seconds -> search.timeLimitSeconds = seconds; refreshSettings() }
        }
        val card = settingsGroup(getString(R.string.t_per_add_on_shorter_or_longer, global), null)
        val providers = SourceProviders(store).load().map { it.id to it.name } + (if (Easynews.active(store)) listOf("easynews" to getString(R.string.t_easynews)) else emptyList())
        providers.forEach { (id, name) ->
            val own = search.ownLimit(id)
            settingsRow(card, name, if (own == 0) getString(R.string.t_follows_max_search_time) else "$own seconds", search.speedLabel(id).ifBlank { getString(R.string.t_no_searches_timed_yet) }) {
                NumberStepper.show(this, getString(R.string.t_x_time_limit, name), getString(R.string.t_0_follow_the_max_search_time, global), own, SourceSearchPreferences.OWN_LIMIT_RANGE,
                    { if (it == 0) getString(R.string.t_follow) else "$it seconds" }) { seconds -> search.setOwnLimit(id, seconds); refreshSettings() }
            }
        }
    }

    /** Subtitle style: a live preview line, presets, and each part of the look on its own row. */
    private fun subtitleStylePage() {
        current = { subtitleStylePage() }
        destination = "settings"; refreshNavigation()
        page(getString(R.string.t_subtitle_style), getString(R.string.t_how_subtitles_look_in_the_player))
        val preferences = SubtitlePreferences(this)
        body.addView(preferences.preview(), margin(-1, if (DeviceLayout.phone) 110 else 130, bottom = 12))
        fun changed() { InAppPlaybackSession.refreshSubtitleStyle(); refreshSettings() }
        fun choose(title: String, labels: List<String>, selected: Int, picked: (Int) -> Unit) {
            AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, index ->
                picked(index); dialog.dismiss(); changed()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
        }
        fun sample(view: TextView, font: String, bold: Boolean, color: Int, edge: Int, edgeColor: Int, box: Int) {
            view.typeface = if (font.isEmpty()) android.graphics.Typeface.DEFAULT_BOLD else SubtitlePreferences.typeface(this, font, bold)
            view.setTextColor(color)
            when (edge) {
                androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE -> view.setShadowLayer(0f, 0f, 0f, 0)
                androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW -> view.setShadowLayer(dp(2).toFloat(), dp(1).toFloat(), dp(1).toFloat(), edgeColor)
                else -> view.setShadowLayer(dp(2).toFloat(), 0f, 0f, edgeColor)
            }
            if (box != 0) { view.background = rounded(box, 3); view.setPadding(dp(5), dp(1), dp(5), dp(1)) }
        }
        val presets = settingsGroup(getString(R.string.t_presets_one_tap_sets_font_colors), null)
        data class Look(val id: String, val name: String, val font: String, val bold: Boolean, val color: Int, val edge: Int, val edgeColor: Int, val box: Int)
        val looks = listOf(
            Look("default", getString(R.string.t_app_default), "lato", true, Color.WHITE, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, Color.BLACK, 0),
            Look("netflix", getString(R.string.t_netflix_style), "inter", false, Color.WHITE, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, Color.BLACK, 0),
            Look("prime", getString(R.string.t_prime_style), "arimo", true, Color.WHITE, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, 0xFF1A1A1A.toInt(), 0),
            Look("youtube", getString(R.string.t_youtube_style), "roboto", false, Color.WHITE, androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE, Color.BLACK, 0xBF000000.toInt()),
            Look("classic", getString(R.string.t_classic_yellow), "open-sans", true, 0xFFFFE600.toInt(), androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, 0),
        )
        gridRows(presets, looks.map { look ->
            choiceTile("preset:${look.id}", look.name, false, 74, { box ->
                val stage = FrameLayout(this).apply { background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF3A5A78.toInt(), 0xFF8C7A5B.toInt())).apply { cornerRadius = dp(6).toFloat() } }
                stage.addView(text(getString(R.string.t_sample), 14, Color.WHITE).apply { sample(this, look.font, look.bold, look.color, look.edge, look.edgeColor, look.box) },
                    FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
                box.addView(stage, margin(-1, 36))
                box.addView(text(look.name, 12, ink, true).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 6))
            }) { preferences.applyPreset(look.id); changed() }
        }, if (DeviceLayout.phone) 3 else 5)

        val fontCard = settingsGroup(getString(R.string.t_font), null)
        val fonts = listOf(SubtitlePreferences.Companion.Font("", getString(R.string.t_device_default), getString(R.string.t_your_tv_s_caption_font))) + SubtitlePreferences.FONTS
        gridRows(fontCard, fonts.map { font ->
            choiceTile("font:${font.id}", font.label, font.id == preferences.font, 52, { box ->
                box.addView(text(font.label, 15, ink).apply {
                    gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    typeface = if (font.id.isEmpty()) android.graphics.Typeface.DEFAULT_BOLD else SubtitlePreferences.typeface(this@MainActivity, font.id, bold = true)
                })
            }) { preferences.font = font.id; changed() }
        }, tileColumns())

        fun swatches(title: String, colors: List<Pair<Int?, String>>, selected: Int?, pick: (Int?) -> Unit) {
            val swatchCard = settingsGroup(title, null)
            gridRows(swatchCard, colors.map { (color, name) ->
                choiceTile("color:$title:$name", "$title $name", color == selected, 44, { box ->
                    box.addView(View(this).apply {
                        background = if (color == null) rounded(withAlpha(Color.WHITE, 30), 6) else rounded(color, 6).apply { setStroke(dp(1), withAlpha(Color.WHITE, 60)) }
                    }, margin(-1, 22))
                    box.addView(text(name, 10, muted).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 4))
                }) { pick(color); changed() }
            }, if (DeviceLayout.phone) 4 else 10, gap = 6)
        }
        val palette: List<Pair<Int?, String>> = listOf<Pair<Int?, String>>(null to getString(R.string.t_device)) + SubtitlePreferences.COLORS.map { it.first to it.second }
        swatches(getString(R.string.t_text_color), palette, preferences.textColor) { preferences.textColor = it }
        val outline = settingsGroup(getString(R.string.t_outline), null)
        val edges = listOf(-1 to getString(R.string.t_device_default)) + SubtitlePreferences.EDGE_TYPES
        gridRows(outline, edges.map { (type, name) ->
            choiceTile("edge:$type", name, type == preferences.edgeType, 44, { box ->
                box.addView(text(name, 13, ink, true).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            }) { preferences.edgeType = type; changed() }
        }, tileColumns())
        if (preferences.edgeType != androidx.media3.ui.CaptionStyleCompat.EDGE_TYPE_NONE) swatches(getString(R.string.t_outline_color), palette, preferences.edgeColor) { preferences.edgeColor = it }
        val boxCard = settingsGroup(getString(R.string.t_box_behind_text), null)
        val opacities = listOf(-1) + SubtitlePreferences.OPACITIES
        gridRows(boxCard, opacities.map { value ->
            val name = when (value) { -1 -> getString(R.string.t_device_default); 0 -> getString(R.string.t_none); 100 -> getString(R.string.t_solid); else -> "$value%" }
            choiceTile("box:$value", getString(R.string.t_box_x, name), value == preferences.backgroundOpacity, 44, { box ->
                box.addView(text(name, 13, ink, true).apply { gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            }) { preferences.backgroundOpacity = value; changed() }
        }, tileColumns())
        if (preferences.backgroundOpacity > 0) swatches(getString(R.string.t_box_color), SubtitlePreferences.COLORS.map { it.first to it.second }, preferences.backgroundColor) { preferences.backgroundColor = it ?: Color.BLACK }
        val sizeCard = settingsGroup(getString(R.string.t_size), null)
        gridRows(sizeCard, SubtitlePreferences.SIZES.mapIndexed { index, size ->
            choiceTile("size:$size", SubtitlePreferences.SIZE_LABELS[index], size == preferences.sizePercent, 56, { box ->
                box.addView(text(getString(R.string.t_aa), (12 * size / 100f).toInt().coerceAtLeast(10) + 4, ink, true).apply { gravity = Gravity.CENTER })
                box.addView(text(SubtitlePreferences.SIZE_LABELS[index], 11, muted).apply { gravity = Gravity.CENTER }, margin(-1, -2, top = 2))
            }) { preferences.sizePercent = size; changed() }
        } + switchTile(Tile("subtitle_bold", getString(R.string.t_bold_text), getString(R.string.t_reads_better_from_the_sofa), preferences.boldText) { on ->
            preferences.boldText = on; InAppPlaybackSession.refreshSubtitleStyle(); refreshSettings()
        }), tileColumns())
        val looks2 = settingsGroup(getString(R.string.t_position), null)
        settingsRow(looks2, getString(R.string.t_position), preferences.positionLabel) {
            SubtitlePositionPicker.show(this, liveVideo = false, changed = { InAppPlaybackSession.refreshSubtitleStyle() }, dismissed = { refreshSettings() })
        }
        settingsRow(looks2, getString(R.string.t_reset_subtitle_style), "", getString(R.string.t_back_to_the_app_s_default), danger = true) {
            preferences.applyPreset("default"); changed()
        }
    }

    /**
     * The subtitle font list: each name written in its own font, in a list that scrolls on its own so Cancel always
     * stays in view below it.
     */
    private fun subtitleFontPicker(preferences: SubtitlePreferences, fonts: List<SubtitlePreferences.Companion.Font>, changed: () -> Unit) {
        var dialog: AlertDialog? = null
        val list = column().apply { setPadding(dp(14), dp(6), dp(14), dp(6)) }
        var selectedRow: View? = null
        fonts.forEach { font ->
            val selected = font.id == preferences.font
            val row = column().apply {
                isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; tag = "font:${font.id}"
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = if (selected) rounded(withAlpha(Color.WHITE, 30), 9) else null
            }
            row.addView(text((if (selected) "✓  " else "") + font.label, 19, Color.WHITE).apply {
                typeface = if (font.id.isEmpty()) android.graphics.Typeface.DEFAULT_BOLD else SubtitlePreferences.typeface(this@MainActivity, font.id, bold = true)
            })
            row.addView(text(font.description, 12, muted), margin(-1, -2, top = 2))
            row.setOnFocusChangeListener { view, focused ->
                view.background = if (focused) rounded(withAlpha(Color.WHITE, 60), 9) else if (selected) rounded(withAlpha(Color.WHITE, 30), 9) else null
            }
            row.setOnClickListener { preferences.font = font.id; dialog?.dismiss(); changed() }
            list.addView(row, margin(-1, -2, bottom = 4))
            if (selected) selectedRow = row
        }
        val scroll = ScrollView(this).apply { addView(list); scrollBarStyle = View.SCROLLBARS_OUTSIDE_OVERLAY }
        val shown = AlertDialog.Builder(this).setTitle(getString(R.string.t_subtitle_font)).setView(scroll).setNegativeButton(getString(R.string.t_cancel), null).show()
        dialog = shown
        // A fixed height: the list scrolls inside it, the title and Cancel never move.
        shown.window?.setLayout(minOf(dp(620), resources.displayMetrics.widthPixels - dp(32)), (resources.displayMetrics.heightPixels * 0.82).toInt())
        scroll.post { (selectedRow ?: list.getChildAt(0))?.requestFocus() }
    }

    /** Runs [loads] once [view] is within about a screen of the visible area (on scroll, or at once if it already is). */
    private fun loadWhenNear(view: View, loads: List<() -> Unit>) {
        if (loads.isEmpty()) return
        var done = false
        lateinit var listener: android.view.ViewTreeObserver.OnScrollChangedListener
        fun check() {
            if (done || !view.isAttachedToWindow) return
            val spot = IntArray(2); view.getLocationOnScreen(spot)
            if (spot[1] < resources.displayMetrics.heightPixels + dp(260)) {
                done = true; loads.forEach { it() }
                view.viewTreeObserver.takeIf { it.isAlive }?.removeOnScrollChangedListener(listener)
            }
        }
        listener = android.view.ViewTreeObserver.OnScrollChangedListener { check() }
        view.viewTreeObserver.addOnScrollChangedListener(listener)
        view.post { check() }
    }

    /** One group list (trusted or hidden): a switch per group, hold OK to move or remove, add, and reset. */
    private fun groupListPage(card: LinearLayout, id: String) {
        val set = LinkRules.groupSet(id) ?: return
        val sort = SourceSortPreferences(this)
        val rules = sort.rules
        val trusted = LinkRules.GROUP_SETS.any { it.id == id }
        fun change(edit: (LinkRules.Rules) -> LinkRules.Rules) { sort.rules = edit(sort.rules) }
        fun saveList(list: List<String>) { change { it.copy(customGroups = it.customGroups + (id to list.map(String::trim).filter(String::isNotBlank).distinctBy { name -> name.lowercase() }.take(80))) }; refreshSettings() }
        val groups = rules.groups(set)
        val hold = if (DeviceLayout.tv) getString(R.string.t_hold_ok) else getString(R.string.t_press_and_hold)
        // Hidden groups have no order, so they are tiles: a name and a switch each; hold for Remove.
        if (!trusted) {
            val tiles = groups.map { group ->
                switchTile(Tile("group:$group", group, "", rules.groupOn(set, group)) { on ->
                    change { current ->
                        val off = current.disabledGroups[id].orEmpty().let { names -> if (on) names - group.lowercase() else names + group.lowercase() }
                        current.copy(disabledGroups = current.disabledGroups + (id to off))
                    }
                }).apply {
                    setOnLongClickListener {
                        AlertDialog.Builder(this@MainActivity).setTitle(group).setItems(arrayOf(getString(R.string.t_remove))) { _, _ -> saveList(groups.filterNot { it == group }) }
                            .setNegativeButton(getString(R.string.t_cancel), null).show()
                        true
                    }
                }
            }
            card.addView(text(getString(R.string.t_x_of_x_on_links_from, rules.activeGroups(set).size, groups.size, hold), 11, muted),
                margin(-1, -2, top = 6).apply { leftMargin = dp(10); rightMargin = dp(10) })
            gridRows(card, tiles, tileColumns())
        }
        if (trusted) groups.forEachIndexed { index, group ->
            settingsDivider(card)
            val row = toggleRow(if (trusted) "${index + 1}.  $group" else group, getString(R.string.t_x_to_move_or_remove, hold), rules.groupOn(set, group)) { on ->
                change { current ->
                    val off = current.disabledGroups[id].orEmpty().let { names -> if (on) names - group.lowercase() else names + group.lowercase() }
                    current.copy(disabledGroups = current.disabledGroups + (id to off))
                }
            }
            row.setOnLongClickListener {
                val actions = listOfNotNull(
                    (getString(R.string.t_move_up) to { saveList(groups.toMutableList().apply { add(index - 1, removeAt(index)) }) }).takeIf { index > 0 },
                    (getString(R.string.t_move_down) to { saveList(groups.toMutableList().apply { add(index + 1, removeAt(index)) }) }).takeIf { index < groups.lastIndex },
                    (getString(R.string.t_remove) to { saveList(groups.filterIndexed { position, _ -> position != index }) }),
                )
                AlertDialog.Builder(this).setTitle(group).setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
                    .setNegativeButton(getString(R.string.t_cancel), null).show()
                true
            }
            card.addView(row, margin(-1, -2))
        }
        settingsRow(card, getString(R.string.t_add_a_group), "", getString(R.string.t_one_release_group_name_as_it)) {
            inputSetting(getString(R.string.t_add_a_group_to_x, set.label), getString(R.string.t_e_g_flux), "") { value -> saveList(groups + value) }
        }
        if (id in rules.customGroups || rules.disabledGroups[id].orEmpty().isNotEmpty()) settingsRow(card, getString(R.string.t_reset_to_the_built_in_list), "", "", danger = true) {
            change { it.copy(customGroups = it.customGroups - id, disabledGroups = it.disabledGroups - id) }; refreshSettings()
        }
    }

    /**
     * Link filters, one page of tiles: qualities to show, what to hide and what to prefer, then the rules that are lists
     * (words, release groups, patterns) as rows. Each tile saves at once.
     */
    private fun linkFilterTiles(card: LinearLayout) {
        val sort = SourceSortPreferences(this)
        val rules = sort.rules
        fun change(edit: (LinkRules.Rules) -> LinkRules.Rules) { sort.rules = edit(sort.rules) }
        fun hidePreset(id: String, on: Boolean) = change { it.copy(hidePresets = if (on) it.hidePresets + id else it.hidePresets - id, touched = it.touched + "hide:$id") }
        fun preferPreset(id: String, on: Boolean) = change { it.copy(preferPresets = if (on) it.preferPresets + id else it.preferPresets - id, touched = it.touched + "prefer:$id") }
        val device = if (DeviceLayout.tv) "TV" else "device"

        val qualities = settingsGroup(getString(R.string.t_qualities_to_show_off_those_links), null)
        tileGrid(qualities, LinkRules.QUALITIES.map { (key, label) ->
            val short = when (key) { "4k" -> "4K"; "sd" -> "SD"; "unknown" -> getString(R.string.t_unknown); else -> label }
            val hint = when (key) { "4k" -> "2160p"; "1080" -> getString(R.string.t_full_hd); "720" -> "HD"; "sd" -> getString(R.string.t_576p_480p_lower); else -> getString(R.string.t_no_quality_in_name) }
            Tile("quality:$key", short, hint, key !in rules.hiddenQualities) { on ->
                change { it.copy(hiddenQualities = if (on) it.hiddenQualities - key else it.hiddenQualities + key) }
            }
        })

        val hide = settingsGroup(getString(R.string.t_hide_on_links_with_these_are), null)
        val hideLabels = mapOf("sample" to getString(R.string.t_samples_trailers), "threed" to "3D", "upscale" to getString(R.string.t_upscales), "hardsub" to getString(R.string.t_hardcoded_subs),
            "dubbed" to getString(R.string.t_dubbed), "hdtv" to getString(R.string.t_tv_recordings), "remux" to getString(R.string.t_remux), "av1" to "AV1", "x264" to getString(R.string.t_x264_avc))
        val hideHints = mapOf("sample" to getString(R.string.t_sample_trailer_extras), "remux" to getString(R.string.t_very_large_files), "av1" to getString(R.string.t_older_tvs_can_t_decode), "x264" to getString(R.string.t_bigger_than_hevc))
        val hideTiles = mutableListOf(
            Tile("hide:badcopies", getString(R.string.t_bad_copies), getString(R.string.t_cam_ts_screeners), LowQualityReleases.hidden(store)) { on -> store.put(LowQualityReleases.KEY, on.toString()) })
        hideTiles += hideLabels.keys.mapNotNull { id -> LinkRules.HIDE.firstOrNull { it.id == id } }.map { preset ->
            Tile("hide:${preset.id}", hideLabels[preset.id] ?: preset.label, hideHints[preset.id] ?: preset.example, preset.id in rules.hidePresets) { on -> hidePreset(preset.id, on) }
        }
        hideTiles += Tile("hide:${LinkRules.HIDE_DV_ONLY}", getString(R.string.t_dolby_vision_only), getString(R.string.t_when_this_x_can_t_play, device), LinkRules.HIDE_DV_ONLY in rules.hidePresets) { on -> hidePreset(LinkRules.HIDE_DV_ONLY, on) }
        hideTiles += Tile("hide:years", getString(R.string.t_other_years), getString(R.string.t_movies_another_film_same_name), rules.hideOtherYears) { on -> change { it.copy(hideOtherYears = on) } }
        hideTiles += Tile("hide:${LinkRules.HIDE_GROUPS}", getString(R.string.t_release_groups), getString(R.string.t_low_quality_encoders), LinkRules.HIDE_GROUPS in rules.hidePresets) { on -> hidePreset(LinkRules.HIDE_GROUPS, on) }
        tileGrid(hide, hideTiles)

        val prefer = settingsGroup(getString(R.string.t_prefer_moves_links_up_in_link), null)
        val preferLabels = mapOf("dv" to getString(R.string.t_dolby_vision), "hdr" to "HDR", "atmos" to getString(R.string.t_atmos), "lossless" to getString(R.string.t_lossless_audio), "remux" to getString(R.string.t_remux_blu_ray),
            "webdl" to "WEB-DL", "hevc" to getString(R.string.t_hevc_x265), "tenbit" to "10-bit", "proper" to getString(R.string.t_proper_repack))
        val preferTiles = preferLabels.keys.mapNotNull { id -> LinkRules.PREFER.firstOrNull { it.id == id } }.map { preset ->
            val hint = if (preset.id in LinkRules.unsupportedPrefer) getString(R.string.t_not_on_this_x_ignored, device) else preset.example
            Tile("prefer:${preset.id}", preferLabels[preset.id] ?: preset.label, hint, preset.id in rules.preferPresets) { on -> preferPreset(preset.id, on) }
        } + Tile("prefer:${LinkRules.GROUPS}", getString(R.string.t_trusted_groups), getString(R.string.t_flux_ntb_psa), LinkRules.GROUPS in rules.preferPresets) { on -> preferPreset(LinkRules.GROUPS, on) }
        tileGrid(prefer, preferTiles)

        val more = settingsGroup(getString(R.string.t_more_rules), null)
        settingsToggle(more, getString(R.string.t_use_prefer), getString(R.string.t_switch_off_to_keep_the_prefer), sort.preferredFirst) { on -> sort.preferredFirst = on }
        settingsRow(more, getString(R.string.t_link_sorting), sort.label, getString(R.string.t_where_preferred_sits_among_library_language)) {
            SourceSortPreferences.show(this, { refreshSettings() })
        }
        // The switches that are on, best first; a link matching more of the top ones ranks higher.
        fun preferName(id: String) = preferLabels[id] ?: id
        fun onInOrder(value: LinkRules.Rules) = value.preferOrder.filter { it in value.preferPresets && (it in preferLabels) }
        val onOrder = onInOrder(rules)
        settingsRow(more, getString(R.string.t_prefer_order),
            if (onOrder.isEmpty()) getString(R.string.t_no_prefer_switches_on) else onOrder.take(3).joinToString(" → ", transform = ::preferName) + if (onOrder.size > 3) "…" else "",
            getString(R.string.t_prefer_order_row)) {
            SourceSortPreferences.showOrder(this, getString(R.string.t_prefer_order), getString(R.string.t_prefer_order_hint),
                { onInOrder(sort.rules) }, ::preferName, { moved ->
                    // Only the switches that are on move; the ones that are off keep their places.
                    change { value ->
                        val queue = ArrayDeque(moved)
                        value.copy(presetOrder = value.preferOrder.map { id -> if (id in moved) queue.removeFirst() else id })
                    }
                }) { changed -> if (changed) refreshSettings() }
        }
        settingsRow(more, getString(R.string.t_your_words_to_prefer), rules.preferWords.take(3).joinToString(", ").ifEmpty { getString(R.string.t_none) } + if (rules.preferWords.size > 3) "…" else "",
            getString(R.string.t_your_own_keywords_ranked_first_in)) { navigate { playbackPage("words:prefer") } }
        settingsToggle(more, getString(R.string.t_your_words_beat_cached_links), getString(R.string.t_a_link_with_one_of_your),
            sort.wordsBeatCached) { on -> sort.wordsBeatCached = on }
        settingsRow(more, getString(R.string.t_your_words_to_hide), rules.hideWords.take(3).joinToString(", ").ifEmpty { getString(R.string.t_none) } + if (rules.hideWords.size > 3) "…" else "",
            getString(R.string.t_links_with_any_of_these_words_2)) { navigate { playbackPage("words:hide") } }
        settingsRow(more, getString(R.string.t_trusted_release_groups), getString(R.string.t_x_of_x_lists_on, LinkRules.GROUP_SETS.count { it.id in rules.groupSets }, LinkRules.GROUP_SETS.size),
            getString(R.string.t_well_known_groups_best_first_only)) { navigate { playbackPage("groups") } }
        LinkRules.HIDE_GROUP_SETS.forEach { set ->
            settingsRow(more, getString(R.string.t_hide_release_groups), getString(R.string.t_x_of_x_on, rules.activeGroups(set).size, rules.groups(set).size), getString(R.string.t_x_switch_single_groups_on_or, set.label)) {
                navigate { playbackPage("group:${set.id}") }
            }
        }
        patternRow(more, getString(R.string.t_prefer_pattern), rules.preferPattern) { value -> change { it.copy(preferPattern = value) } }
        patternRow(more, getString(R.string.t_hide_pattern), rules.hidePattern) { value -> change { it.copy(hidePattern = value) } }
    }

    /** One row per word (OK opens Edit / Move up / Move down / Remove), then "Add a …". */
    private fun wordRows(card: LinearLayout, words: List<String>, noun: String, example: String, save: (List<String>) -> Unit) {
        fun clean(list: List<String>) = list.map(String::trim).filter(String::isNotBlank).distinctBy { it.lowercase() }.take(LinkRules.MAX_WORDS)
        words.forEachIndexed { index, word ->
            settingsRow(card, "${index + 1}.  $word", "", "") {
                val actions = listOfNotNull(
                    (getString(R.string.t_edit) to { inputSetting(getString(R.string.t_edit_x, noun), "e.g. $example", word) { value -> save(clean(words.toMutableList().apply { set(index, value) })); refreshSettings() } }),
                    (getString(R.string.t_move_up) to { save(words.toMutableList().apply { add(index - 1, removeAt(index)) }); refreshSettings() }).takeIf { index > 0 },
                    (getString(R.string.t_move_down) to { save(words.toMutableList().apply { add(index + 1, removeAt(index)) }); refreshSettings() }).takeIf { index < words.lastIndex },
                    (getString(R.string.t_remove) to { save(words.filterIndexed { position, _ -> position != index }); refreshSettings() }),
                )
                AlertDialog.Builder(this).setTitle(word).setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
                    .setNegativeButton(getString(R.string.t_cancel), null).show()
            }
        }
        if (words.size < LinkRules.MAX_WORDS) settingsRow(card, getString(R.string.t_add_a_x, noun), "", getString(R.string.t_one_word_or_phrase_per_field, example, example, example)) {
            inputSetting(getString(R.string.t_add_a_x, noun), "e.g. $example", "") { value -> save(clean(words + value)); refreshSettings() }
        }
    }

    /** A regular-expression setting: checked as it is typed, with how many of the last link list's links it matches. */
    private fun patternRow(card: LinearLayout, label: String, currentValue: String, save: (String) -> Unit) {
        settingsRow(card, label, currentValue.ifBlank { getString(R.string.t_not_set) }, getString(R.string.t_for_people_who_know_regular_expressions)) {
            val sample = StreamChoices.items.orEmpty()
            val input = TvEditText(this).apply { setText(currentValue); setSingleLine(); hint = getString(R.string.t_e_g_x265_10bit); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD }
            val result = text("", 12, muted)
            val box = column().apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input); addView(result, margin(-1, -2, top = 8)) }
            fun check(): Boolean {
                val parsed = LinkRules.pattern(input.text.toString())
                parsed.exceptionOrNull()?.let { result.text = it.message; result.setTextColor(0xFFFF8A80.toInt()); return false }
                val regex = parsed.getOrNull(); result.setTextColor(muted)
                result.text = when {
                    regex == null -> getString(R.string.t_empty_no_pattern)
                    sample.isEmpty() -> getString(R.string.t_valid_open_a_title_s_links)
                    else -> getString(R.string.t_matches_x_of_x_links_for, sample.count { regex.containsMatchIn(it.title) }, sample.size)
                }
                return true
            }
            input.addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) { check() }
            })
            check()
            val dialog = AlertDialog.Builder(this).setTitle(label).setView(box)
                .setPositiveButton(getString(R.string.t_save), null).setNeutralButton(getString(R.string.t_clear), null).setNegativeButton(getString(R.string.t_cancel), null).show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { if (check()) { save(input.text.toString().trim()); dialog.dismiss(); refreshSettings() } }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { save(""); dialog.dismiss(); refreshSettings() }
        }
    }

    private fun settingsToggle(card: LinearLayout, label: String, description: String, initial: Boolean,
                               contentLabel: String = label, changed: (Boolean) -> Unit) {
        settingsDivider(card)
        card.addView(toggleRow(label, description, initial, contentLabel, changed), margin(-1, -2))
    }

    /**
     * About Seekr, with QR codes to get a key and to support the developer who runs it. On a phone the codes also open
     * the links when tapped.
     */
    private fun seekrInfo(card: LinearLayout) {
        settingsDivider(card)
        val box = column().apply { setPadding(dp(14), dp(11), dp(12), dp(11)) }
        box.addView(text(getString(R.string.t_seekr_seekr_tv_serves_ready_made) +
            getString(R.string.t_get_your_own_free_key_at) +
            getString(R.string.t_consider_supporting_its_running_costs_at), 11, muted).apply { setLineSpacing(dp(1).toFloat(), 1f) })
        val codes = LinearLayout(this).apply { gravity = Gravity.START }
        listOf(Triple(getString(R.string.t_get_a_key), "seekr.tv/join", "https://seekr.tv/join"),
            Triple(getString(R.string.t_support_seekr), "buymeacoffee.com/seekrtvdev", "https://buymeacoffee.com/seekrtvdev")).forEach { (title, shown, link) ->
            val tile = column().apply {
                gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(10), dp(10), dp(10), dp(8))
                background = rounded(withAlpha(Color.WHITE, 14), 12)
                val qr = ImageView(this@MainActivity).apply {
                    setImageBitmap(qrBitmap(link, dp(QR_DP))); background = rounded(Color.WHITE, 8); setPadding(dp(6), dp(6), dp(6), dp(6))
                }
                addView(qr, LinearLayout.LayoutParams(dp(QR_DP), dp(QR_DP)))
                addView(text(title, 13, ink, true).apply { gravity = Gravity.CENTER }, margin(-2, -2, top = 8))
                addView(text(shown, 10, muted).apply { gravity = Gravity.CENTER }, margin(-2, -2, top = 3))
                if (DeviceLayout.phone) {
                    isClickable = true
                    setOnClickListener { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(link))) }.onFailure { toast(shown) } }
                }
            }
            codes.addView(tile, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(14) })
        }
        box.addView(codes, margin(-1, -2, top = 12))
        card.addView(box, margin(-1, -2))
    }

    private fun qrBitmap(text: String, size: Int): android.graphics.Bitmap {
        val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size,
            mapOf(com.google.zxing.EncodeHintType.MARGIN to 1))
        val width = matrix.width; val height = matrix.height
        val pixels = IntArray(width * height) { index -> if (matrix[index % width, index / width]) Color.BLACK else Color.WHITE }
        return android.graphics.Bitmap.createBitmap(pixels, width, height, android.graphics.Bitmap.Config.ARGB_8888)
    }

    /** The Settings row (and scroll) that opened a dialog, so the page comes back there afterwards. */
    private var settingsReturnIndex = 0
    private var settingsReturnScroll = 0

    /** Rebuilds Settings after a change, returning focus and scroll to the row the viewer was on. */
    private fun refreshSettings() {
        // While a dialog is open the page has no focused row, so fall back to the row that opened it.
        val focused = focusController.focusedIndex()
        val index = if (focused >= 0) focused else settingsReturnIndex
        // Touch screens (phone, tablet) have no focused row at all: the page simply stays where it was scrolled.
        val touch = scroller.isInTouchMode
        val scroll = if (focused >= 0 || touch) scroller.scrollY else settingsReturnScroll
        // Sub-pages (Debrid services, Home rows) redraw themselves; anywhere else Settings is shown.
        refreshingSettings = true
        try { if (destination == "settings") current() else settings() } finally { refreshingSettings = false }
        if (touch) {
            // The redrawn page may not be laid out yet; scroll once it is tall enough again.
            scroller.scrollTo(0, scroll)
            body.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
                    v.removeOnLayoutChangeListener(this); if (!isDestroyed && destination == "settings") scroller.scrollTo(0, scroll)
                }
            })
        } else body.post { if (!isDestroyed && destination == "settings") focusController.restoreIndex(index, scroll) }
    }

    /** A settings row with a sliding switch that changes in place; the page never reloads. */
    /** One switch in a tile grid: a short name, a hint line and a switch below; off tiles are dimmed and struck through. */
    private class Tile(val key: String, val label: String, val hint: String, val on: Boolean, val enabled: Boolean = true, val change: (Boolean) -> Unit)

    /** Tiles per row: six on a TV, three on a phone. */
    private fun tileColumns(tv: Int = 6) = if (DeviceLayout.phone) 3 else tv

    /** Lays [views] out in rows of [columns] equal cells inside a settings card. */
    private fun gridRows(card: LinearLayout, views: List<View>, columns: Int, gap: Int = 8) {
        card.clipChildren = false; card.clipToPadding = false
        views.chunked(columns).forEachIndexed { rowIndex, chunk ->
            // A row is as tall as its tallest cell, and every cell matches it. Measured without a height limit: on a short
            // page the screen-filling scroll view hands down the whole free height, and the cells stretched to it.
            val line = object : LinearLayout(this) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
                    super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            }.apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false; setPadding(dp(4), 0, dp(4), 0) }
            chunk.forEachIndexed { index, view -> line.addView(view, LinearLayout.LayoutParams(0, -1, 1f).apply { if (index > 0) leftMargin = dp(gap) }) }
            // The spacers that fill a short row match its height too: one fixed-height child made the row (and with it
            // every match-height cell) only as tall as that child, so a part-filled row of tiles collapsed to a line.
            repeat(columns - chunk.size) { line.addView(View(this), LinearLayout.LayoutParams(0, -1, 1f).apply { leftMargin = dp(gap) }) }
            card.addView(line, margin(-1, -2, top = if (rowIndex == 0) 6 else gap, bottom = 0))
        }
        card.addView(View(this), margin(-1, 6))
    }

    private fun tileGrid(card: LinearLayout, tiles: List<Tile>, columns: Int = tileColumns()) = gridRows(card, tiles.map(::switchTile), columns)

    /** A focusable grid cell: brighter and outlined with focus, slightly larger on TV. */
    private fun tileFocus(view: View, selected: () -> Boolean = { false }, filled: () -> Boolean = { true }) {
        fun paint(focused: Boolean) {
            view.background = rounded(withAlpha(Color.WHITE, when { focused -> 40; filled() -> 22; else -> 9 }), 10).apply {
                if (selected()) setStroke(dp(2), accent)
            }
            view.foreground = if (focused) FocusRingDrawable(Color.WHITE, dp(10).toFloat(), true, dp(1).toFloat()) else null
            if (DeviceLayout.tv) view.animate().scaleX(if (focused) 1.04f else 1f).scaleY(if (focused) 1.04f else 1f).setDuration(120).start()
        }
        view.setOnFocusChangeListener { _, focused -> paint(focused) }
        paint(false)

    }

    private fun switchTile(tile: Tile): View {
        var on = tile.on
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(8), dp(10), dp(9)); minimumHeight = dp(66)
            isFocusable = tile.enabled; isFocusableInTouchMode = DeviceLayout.tv && tile.enabled; isClickable = tile.enabled; tag = "tile:${tile.key}"
            if (!tile.enabled) alpha = 0.4f
        }
        val name = text(tile.label, 13, ink, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        box.addView(name)
        if (tile.hint.isNotBlank()) box.addView(text(tile.hint, 10, muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 2))
        box.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))
        val track = FrameLayout(this)
        val knob = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) } }
        track.addView(knob, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER_VERTICAL).apply { leftMargin = dp(3) })
        box.addView(track, margin(36, 20, top = 7))
        fun paint(animate: Boolean) {
            name.paintFlags = if (on) name.paintFlags and android.graphics.Paint.STRIKE_THRU_TEXT_FLAG.inv() else name.paintFlags or android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
            name.setTextColor(if (on) ink else withAlpha(muted, 200))
            track.background = rounded(if (on) accent else withAlpha(Color.WHITE, 50), 10)
            (knob.background as? GradientDrawable)?.setColor(if (on) Color.WHITE else withAlpha(Color.WHITE, 170))
            val offset = if (on) dp(16).toFloat() else 0f
            if (animate) knob.animate().translationX(offset).setDuration(140).start() else knob.translationX = offset
            box.contentDescription = "${tile.label} · ${if (on) "On" else "Off"}"
        }
        tileFocus(box, filled = { on })
        box.setOnClickListener { on = !on; tile.change(on); paint(true); box.onFocusChangeListener?.onFocusChange(box, box.isFocused) }
        paint(false)
        return box
    }

    /** A pick-one grid cell (subtitle preset, font, color, size): the chosen one has an accent outline. */
    private fun choiceTile(key: String, description: String, selected: Boolean, height: Int, fill: (LinearLayout) -> Unit, action: () -> Unit): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(8), dp(6), dp(8), dp(6)); minimumHeight = dp(height)
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; tag = "tile:$key"
            contentDescription = description + if (selected) getString(R.string.t_selected) else ""
        }
        fill(box)
        tileFocus(box, selected = { selected })
        box.setOnClickListener { action() }
        return box
    }

    private fun toggleRow(label: String, description: String, initial: Boolean, contentLabel: String = label, changed: (Boolean) -> Unit): View {
        var on = initial
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(11), dp(12), dp(11))
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; tag = "toggle:$label"
        }
        val copy = column()
        val title = text(label, 14, ink, true)
        copy.addView(title)
        copy.addView(text(description, 11, muted).apply { setLineSpacing(dp(1).toFloat(), 1f) }, margin(-1, -2, top = 4))
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        val state = text("", 12, muted, true).apply { gravity = Gravity.END }
        row.addView(state.apply { minWidth = dp(40); maxLines = 1 }, margin(-2, -2, right = 10))
        val track = FrameLayout(this)
        val knob = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) } }
        track.addView(knob, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER_VERTICAL).apply { leftMargin = dp(3) })
        row.addView(track, margin(44, 24))
        fun paint(animate: Boolean) {
            state.text = if (on) getString(R.string.t_on) else getString(R.string.t_off); state.setTextColor(if (on) ink else muted)
            track.background = rounded(if (on) accent else withAlpha(Color.WHITE, 60), 12)
            val offset = if (on) dp(20).toFloat() else 0f
            if (animate) knob.animate().translationX(offset).setDuration(140).start() else knob.translationX = offset
            row.contentDescription = "$contentLabel · ${if (on) "On" else "Off"}"
        }
        fun focus(focused: Boolean) {
            row.background = if (focused) rounded(withAlpha(Color.WHITE, if (flix) 34 else 24), 9) else null
            row.foreground = if (focused) FocusRingDrawable(if (flix) Color.WHITE else accent, dp(9).toFloat(), true, dp(1).toFloat()) else null
        }
        row.setOnFocusChangeListener { _, focused -> focus(focused) }
        row.setOnClickListener { on = !on; changed(on); paint(true) }
        paint(false); focus(false)
        return row
    }

    /** Settings → Source providers: order, switch on or off, edit and remove the scraper add-ons. */
    /**
     * Up/Down between rows stays in the same column: from one row's On/Off to the next row's On/Off (not to whatever
     * button happens to sit nearest, such as a move arrow). [rows] holds each row's controls left to right; null or
     * unfocusable entries are skipped, so the nearest row below or above that has that control is used.
     */
    private fun linkColumns(rows: List<List<View?>>) {
        rows.flatten().filterNotNull().forEach { if (it.id == View.NO_ID) it.id = View.generateViewId() }
        val columns = rows.maxOfOrNull { it.size } ?: 0
        for (column in 0 until columns) {
            val cells = rows.map { row -> row.getOrNull(column)?.takeIf { it.isFocusable } }
            cells.forEachIndexed { index, cell ->
                if (cell == null) return@forEachIndexed
                cells.drop(index + 1).firstOrNull { it != null }?.let { cell.nextFocusDownId = it.id }
                cells.take(index).lastOrNull { it != null }?.let { cell.nextFocusUpId = it.id }
            }
        }
    }

    /**
     * A settings row that is a switch: OK turns it on or off at once; holding OK opens [menu] (edit, test, remove...).
     * The On/Off value sits at the end in green or grey. The list shows one hint line about holding OK ([holdHint]).
     */
    private fun switchSettingsRow(card: LinearLayout, label: String, value: String, description: String, on: Boolean,
                                  tagName: String, toggle: () -> Unit, menu: () -> Unit): List<View> {
        settingsDivider(card)
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(11), dp(12), dp(11))
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; isLongClickable = true
            tag = "$tagName:$label"
            contentDescription = getString(R.string.t_x_x_press_to_turn_x, label, if (on) L10n.tr(R.string.t_on, "On") else L10n.tr(R.string.t_off, "Off"), if (on) "off" else "on")
        }
        val copy = column()
        copy.addView(text(label, 14, if (on) ink else muted, true))
        val detail = listOf(value, description).filter { it.isNotBlank() }.joinToString(" \u00b7 ")
        if (detail.isNotBlank()) copy.addView(text(detail, 11, muted).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 4))
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(text(if (on) getString(R.string.t_on) else getString(R.string.t_off), 13, if (on) 0xFF46D369.toInt() else muted, true), margin(-2, -2).apply { leftMargin = dp(16) })
        row.setOnFocusChangeListener { view, focused ->
            view.background = if (focused) rounded(withAlpha(Color.WHITE, if (flix) 34 else 24), 9) else null
            view.foreground = if (focused) FocusRingDrawable(if (flix) Color.WHITE else accent, dp(9).toFloat(), true, dp(1).toFloat()) else null
        }
        fun remember() { settingsReturnIndex = focusController.focusedIndex(); settingsReturnScroll = scroller.scrollY }
        row.setOnClickListener { remember(); toggle() }
        row.setOnLongClickListener { remember(); menu(); true }
        card.addView(row.pressable(9), margin(-1, -2))
        return listOf(row)
    }

    /** The one line that tells a list of [switchSettingsRow]s how they work. */
    private fun holdHint(card: LinearLayout, what: String) {
        card.addView(text(if (DeviceLayout.tv) getString(R.string.t_ok_turns_x_on_or_off, what)
            else getString(R.string.t_tap_turns_x_on_or_off, what), 11, muted),
            margin(-1, -2).apply { setMargins(dp(14), dp(2), dp(14), dp(6)) })
    }

    private fun sourceProvidersPage(focusTag: String? = null) {
        val keepScroll = scroller.scrollY
        current = { sourceProvidersPage() }
        destination = "settings"; refreshNavigation()
        page(getString(R.string.t_source_providers), getString(R.string.t_stremio_add_ons_such_as_torrentio))
        val config = SourceProviders(store)
        val providers = try { config.load() } catch (error: Exception) { body.addView(text(uiErrorMessage(error), 15, muted)); emptyList() }
        val list = settingsGroup(getString(R.string.t_providers), "library")
        if (providers.size > 1) {
            // Every add-on on or off in one press, instead of one by one.
            val all = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(8), dp(8), dp(8)) }
            val onCount = providers.count { it.enabled }
            all.addView(text(getString(R.string.t_x_of_x_on, onCount, providers.size), 13, muted, true), LinearLayout.LayoutParams(0, -2, 1f))
            fun setAll(enabled: Boolean, tagName: String) {
                try {
                    config.save(providers.map { it.copy(enabled = enabled) })
                    toast(if (enabled) getString(R.string.t_all_source_providers_on) else getString(R.string.t_all_source_providers_off))
                    sourceProvidersPage(tagName)
                } catch (error: Exception) { toast(uiErrorMessage(error)) }
            }
            all.addView(button(getString(R.string.t_turn_all_on)) { setAll(true, "providers-all-on") }.apply {
                gravity = Gravity.CENTER; tag = "providers-all-on"; alpha = if (onCount == providers.size) 0.4f else 1f
            }, margin(-2, 38).apply { leftMargin = dp(6) })
            all.addView(button(getString(R.string.t_turn_all_off)) { setAll(false, "providers-all-off") }.apply {
                gravity = Gravity.CENTER; tag = "providers-all-off"; alpha = if (onCount == 0) 0.4f else 1f
            }, margin(-2, 38).apply { leftMargin = dp(6) })
            list.addView(all, margin(-1, -2))
        }
        val columns = mutableListOf<List<View?>>()
        providers.forEachIndexed { index, provider ->
            settingsDivider(list)
            val controls = arrayOfNulls<View>(4)
            val on = provider.enabled
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(8), dp(8), dp(8)) }
            val copy = column()
            copy.addView(text(provider.name, 14, if (on) ink else muted, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            val host = runCatching { java.net.URI(provider.address).host }.getOrNull().orEmpty()
            val speed = SourceSearchPreferences(this).speedLabel(provider.id)
            copy.addView(text(listOf(if (on) getString(R.string.t_on) else getString(R.string.t_off), host, speed).filter(String::isNotBlank).joinToString(" · "), 11, if (on) 0xFF46D369.toInt() else muted).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 2))
            line.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
            var slot = 0
            fun control(label: String, tagName: String, description: String, width: Int, enabled: Boolean = true, action: () -> Unit) {
                val view = button(label) { if (enabled) action() }.apply {
                    gravity = Gravity.CENTER; tag = "$tagName:${provider.id}"; contentDescription = description
                    alpha = if (enabled) 1f else 0.3f; isFocusable = enabled
                }
                controls[slot++] = view
                line.addView(view, margin(width, 38).apply { leftMargin = dp(6) })
            }
            fun save(updated: List<SourceProvider>, tagName: String) {
                try { config.save(updated); sourceProvidersPage("$tagName:${provider.id}") } catch (error: Exception) { toast(uiErrorMessage(error)) }
            }
            control("▲", "provider-up", getString(R.string.t_move_x_up, provider.name), 46, index > 0) {
                save(providers.toMutableList().apply { add(index - 1, removeAt(index)) }, "provider-up")
            }
            control("▼", "provider-down", getString(R.string.t_move_x_down, provider.name), 46, index < providers.lastIndex) {
                save(providers.toMutableList().apply { add(index + 1, removeAt(index)) }, "provider-down")
            }
            control(if (on) getString(R.string.t_on) else getString(R.string.t_off), "provider-on", "${provider.name} · ${if (on) "On" else "Off"}", 56) {
                save(providers.map { if (it.id == provider.id) it.copy(enabled = !on) else it }, "provider-on")
            }
            control(getString(R.string.t_manage_2), "provider-manage", getString(R.string.t_manage_x, provider.name), 84) { sourceProviderActions(provider) }
            list.addView(line, margin(-1, -2))
            columns += controls.toList()
        }
        linkColumns(columns)
        settingsRow(list, getString(R.string.t_add_source_provider), "", getString(R.string.t_paste_an_https_stremio_add_on)) { editSourceProvider(null) }
        val iptvGroup = settingsGroup(getString(R.string.iptv_title), "library")
        val iptvColumns = mutableListOf<List<View?>>()
        IptvAccounts(store).load().forEach { account ->
            settingsDivider(iptvGroup)
            val on = account.enabled && iptvOn()
            val line = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(8), dp(8), dp(8)) }
            val copy = column()
            copy.addView(text(account.name, 14, if (on) ink else muted, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            val details = listOf(
                getString(if (!iptvOn()) R.string.iptv_all_off else if (account.enabled) R.string.t_on else R.string.t_off),
                getString(if (account.xtream) R.string.iptv_kind_xtream else R.string.iptv_kind_m3u),
                runCatching { java.net.URI(account.server).host }.getOrNull().orEmpty()).filter(String::isNotBlank).joinToString(" · ")
            copy.addView(text(details, 11, if (on) 0xFF46D369.toInt() else muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 2))
            line.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
            val toggle = button(getString(if (account.enabled) R.string.t_on else R.string.t_off)) { setIptvEnabled(account, !account.enabled) }.apply {
                gravity = Gravity.CENTER; tag = "iptv-on:${account.id}"; contentDescription = "${account.name} · ${if (account.enabled) "On" else "Off"}"
            }
            val edit = button(getString(R.string.iptv_edit_short)) { navigate { iptvEditPage(account) } }.apply {
                gravity = Gravity.CENTER; tag = "iptv-edit:${account.id}"; contentDescription = getString(R.string.iptv_edit) + " · " + account.name
            }
            line.addView(toggle, margin(56, 38).apply { leftMargin = dp(6) })
            line.addView(edit, margin(84, 38).apply { leftMargin = dp(6) })
            iptvGroup.addView(line, margin(-1, -2))
            iptvColumns += listOf(toggle, edit)
        }
        linkColumns(iptvColumns)
        settingsRow(iptvGroup, getString(R.string.iptv_add), "", getString(R.string.iptv_add_hint)) { navigate { iptvEditPage(null) } }
        body.addView(View(this), margin(-1, 24))
        if (focusTag != null) keepPlace(generation, focusTag, keepScroll) else focusAfterRender(generation)
    }

    /**
     * Search and details: Cinemeta, the saved add-on (on or off), the viewer's catalog add-ons as quick picks, a pasted
     * link, or removing the saved add-on. Choosing Cinemeta only switches the add-on off, so it comes back in one press.
     */
    private fun chooseMetadataSource() {
        val saved = MetadataSource.fromJson(store.get(MetadataSource.KEY))
        val on = saved != null && store.get(METADATA_ON) != "false"
        val others = catalogAddons.load().filter { it.address != saved?.address }
        data class Choice(val label: String, val action: () -> Unit)
        fun use(name: String?, address: String) = load(generation, {
            val base = SourceProviders.endpoint(address)
            val manifest = Net.json("$base/manifest.json")
            MetadataSource.inspect(name ?: manifest.optString("name").take(50).ifBlank { "Add-on" }, base, manifest)
        }) { source ->
            if (source == null) { toast(getString(R.string.t_that_add_on_offers_no_search)); return@load }
            store.put(MetadataSource.KEY, source.toJson()); store.put(METADATA_ON, "true"); metadataSource = source; forgetDetails()
            toast(getString(R.string.t_search_x_x, if (source.searches.isEmpty()) L10n.tr(R.string.t_stays_on_cinemeta, "stays on Cinemeta") else L10n.tr(R.string.t_from_x, "from %1\$s", source.name), if (source.details) L10n.tr(R.string.t_title_details_from_x, ", title details from %1\$s", source.name) else ""))
            refreshSettings()
        }
        val choices = buildList {
            add(Choice(getString(R.string.t_cinemeta_default)) {
                store.put(METADATA_ON, "false"); metadataSource = null; forgetDetails()
                toast(if (saved != null) getString(R.string.t_search_and_details_from_cinemeta_x, saved.name) else getString(R.string.t_search_and_details_from_cinemeta))
                refreshSettings()
            })
            if (saved != null) add(Choice(saved.name) {
                store.put(METADATA_ON, "true"); metadataSource = saved; forgetDetails(); toast(getString(R.string.t_search_and_details_from_x, saved.name)); refreshSettings()
            })
            others.forEach { addon -> add(Choice(addon.name) { use(addon.name, addon.address) }) }
            add(Choice(getString(R.string.t_paste_an_add_on_link)) {
                inputSetting(getString(R.string.t_search_and_details_add_on), getString(R.string.t_add_on_manifest_link), saved?.address?.let { "$it/manifest.json" }.orEmpty()) { link -> use(null, link) }
            })
            if (saved != null) add(Choice(getString(R.string.t_remove_x, saved.name)) {
                confirm(getString(R.string.t_remove_x_from_search_and_details, saved.name)) {
                    store.remove(MetadataSource.KEY); store.remove(METADATA_ON); metadataSource = null; forgetDetails(); refreshSettings()
                }
            })
        }
        AlertDialog.Builder(this).setTitle(getString(R.string.t_search_and_details))
            .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), if (on) 1 else 0) { dialog, index ->
                dialog.dismiss(); choices[index].action()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /**
     * Color by type, Aurora or Sunset badges on the links page and the player's Streams panel. A wide window with each
     * style's name, a short line and a sample of its badges (language flags included), so all fit without scrolling.
     */
    private fun chooseBadgeStyle() {
        val current = BadgeStyle.current(this)
        val list = column().apply { setPadding(dp(18), dp(6), dp(18), dp(6)) }
        val sample = SourceItem(getString(R.string.t_sample_2160p_bluray_remux_dv_hdr10), "sample",
            sizeBytes = 40_000_000_000L, qualityHeight = 2160)
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.t_badge_style)).setView(list).setNegativeButton(getString(R.string.t_cancel), null).create()
        BadgeStyle.entries.forEach { style ->
            val row = column().apply {
                setPadding(dp(14), dp(7), dp(14), dp(7)); isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
                tag = "badge-style:${style.id}"; contentDescription = "${style.label}. ${style.description}"
                background = rounded(if (style == current) withAlpha(Color.WHITE, 26) else Color.TRANSPARENT, 10)
            }
            row.addView(text(if (style == current) "${style.label}  ✓" else style.label, 16, ink, true))
            row.addView(text(style.description, 12, muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, margin(-1, -2, top = 2))
            row.addView(SourceBadgeStrip(this, SourceBadges.from(sample, runtimeMinutes = 140).filter { it.tone != SourceBadgeTone.SOURCE }, style), margin(-1, -2, top = 6))
            row.setOnFocusChangeListener { view, focused ->
                view.background = rounded(when { focused -> withAlpha(Color.WHITE, 46); style == current -> withAlpha(Color.WHITE, 26); else -> Color.TRANSPARENT }, 10)
            }
            row.setOnClickListener { BadgeStyle.save(this, style); dialog.dismiss(); refreshSettings() }
            list.addView(row, margin(-1, -2, bottom = 4))
        }
        dialog.show()
        dialog.window?.setLayout(minOf(dp(760), resources.displayMetrics.widthPixels - dp(40)), ViewGroup.LayoutParams.WRAP_CONTENT)
        list.post { list.findViewWithTag<View>("badge-style:${current.id}")?.requestFocus() }
    }

    private fun sourceProviderActions(provider: SourceProvider) {
        val library = if (isStreamNzb(provider)) streamNzbLibraries(listOf(provider.copy(enabled = true))).firstOrNull() else null
        val signedIn = library != null && streamNzbToken(library.origin) != null
        val altLibrary = if (isAltMount(provider)) altMountLibraries(listOf(provider.copy(enabled = true))).firstOrNull() else null
        val altConnected = altLibrary != null && altMountLogin(altLibrary.origin) != null
        val options = listOfNotNull(getString(R.string.t_edit_name_and_address), getString(R.string.t_usenet_news_provider),
            library?.let { if (signedIn) getString(R.string.t_sign_out_of_the_streamnzb_library) else getString(R.string.t_sign_in_to_the_streamnzb_library_2) },
            altLibrary?.let { if (altConnected) getString(R.string.t_disconnect_the_altmount_library) else getString(R.string.t_connect_the_altmount_library_2) }, getString(R.string.t_remove))
        AlertDialog.Builder(this).setTitle(provider.name)
            .setItems(options.toTypedArray()) { _, index ->
                when (options[index]) {
                    getString(R.string.t_edit_name_and_address) -> editSourceProvider(provider)
                    getString(R.string.t_usenet_news_provider) -> chooseNewsProvider(provider)
                    getString(R.string.t_sign_in_to_the_streamnzb_library_2) -> library?.let { signInStreamNzb(it) { sourceProvidersPage() } }
                    getString(R.string.t_connect_the_altmount_library_2) -> altLibrary?.let { signInAltMount(it) { sourceProvidersPage() } }
                    getString(R.string.t_disconnect_the_altmount_library) -> {
                        store.putAll(mapOf(AltMountLibrary.ORIGIN to "", AltMountLibrary.USER to "", AltMountLibrary.PASSWORD to ""))
                        toast(getString(R.string.t_altmount_library_disconnected_on_this_device)); sourceProvidersPage()
                    }
                    getString(R.string.t_sign_out_of_the_streamnzb_library) -> {
                        store.putAll(mapOf(StreamNzbLibrary.TOKEN to "", StreamNzbLibrary.ORIGIN to ""))
                        toast(getString(R.string.t_signed_out_of_the_streamnzb_library)); sourceProvidersPage()
                    }
                    getString(R.string.t_remove) -> confirm(getString(R.string.t_remove_x_from_source_providers, provider.name)) {
                        try {
                            val config = SourceProviders(store); config.save(config.load().filterNot { it.id == provider.id })
                            // Its catalogs (Home rows, Live TV) go with it: they were added with it from the same address.
                            val endpoint = runCatching { SourceProviders.endpoint(provider.address) }.getOrDefault(provider.address)
                            val gone = catalogAddons.load().filter { runCatching { SourceProviders.endpoint(it.address) }.getOrDefault(it.address) == endpoint }
                            if (gone.isNotEmpty()) {
                                val hadLive = liveSources().isNotEmpty()
                                catalogAddons.save(catalogAddons.load().filterNot { addon -> gone.any { it.id == addon.id } })
                                gone.forEach { homeRows.forget("addon:${it.id}:") }
                                if (hadLive != liveSources().isNotEmpty()) updateLiveNavigation()
                            }
                            sourceProvidersPage()
                        } catch (error: Exception) { toast(uiErrorMessage(error)) }
                    }
                }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /**
     * The Usenet news provider an AIOStreams add-on downloads through: AIOStreams doesn't say which, so the viewer
     * picks it here and its Usenet links show that provider's logo.
     */
    private fun chooseNewsProvider(provider: SourceProvider) {
        val choices = AddonBadges.NEWS_PROVIDERS
        AlertDialog.Builder(this).setTitle(getString(R.string.t_x_usenet_news_provider, provider.name))
            .setSingleChoiceItems(choices.map { it.second }.toTypedArray(), choices.indexOfFirst { it.first == provider.newsProvider }.coerceAtLeast(0)) { dialog, index ->
                try {
                    val config = SourceProviders(store)
                    config.save(config.load().map { if (it.id == provider.id) it.copy(newsProvider = choices[index].first) else it })
                    dialog.dismiss(); toast(if (index > 0) getString(R.string.t_x_usenet_links_show_the_x, provider.name, choices[index].second) else getString(R.string.t_x_no_news_provider_logo, provider.name)); sourceProvidersPage()
                } catch (error: Exception) { toast(uiErrorMessage(error)) }
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun editSourceProvider(provider: SourceProvider?, prefill: String? = null) {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val name = TvEditText(this).apply { hint = getString(R.string.t_provider_name); setSingleLine(); setText(provider?.name.orEmpty()) }
        val address = TvEditText(this).apply {
            hint = getString(R.string.t_https_stremio_compatible_add_on_url); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(provider?.address.orEmpty())
        }
        val status = text("", 14, muted)
        content.addView(name, margin(-1, -2)); content.addView(address, margin(-1, -2, top = 8)); content.addView(status, margin(-1, -2, top = 8))
        val builder = AlertDialog.Builder(this).setTitle(if (provider == null) getString(R.string.t_add_source_provider) else getString(R.string.t_edit_source_provider))
            .setView(content).setPositiveButton(getString(R.string.t_save), null).setNegativeButton(getString(R.string.t_cancel), null)
        // Long add-on links are hard to type with a remote: paste them on the phone instead.
        if (DeviceLayout.tv && !publicPreview) builder.setNeutralButton(getString(R.string.t_use_phone), null)
        val dialog = builder.create()
        dialog.show(); dialog.submitOnEnter(name, address)
        val save = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
        /** Fills in a link from the phone or from a stremio:// / shared link, and the add-on's own name when none was given. */
        fun fill(link: String, sentName: String) {
            if (!dialog.isShowing) return
            val typed = AddonLinks.https(link)
            address.setText(typed)
            if (sentName.isNotBlank()) name.setText(sentName)
            if (!name.text.isNullOrBlank()) { status.text = getString(R.string.t_check_it_then_save); save.requestFocus(); return }
            status.text = getString(R.string.t_reading_the_add_on_s_name)
            worker.execute {
                val found = runCatching { val manifestUrl = AddonLinks.manifest(typed); Net.json(manifestUrl).also { json ->
                    runCatching { dev.pov.tv.data.AddonManifests.remember(manifestUrl.removeSuffix("/manifest.json"), json) } }.optString("name").trim().take(60) }.getOrDefault("")
                runOnUiThread {
                    if (!dialog.isShowing) return@runOnUiThread
                    if (found.isNotBlank() && name.text.isNullOrBlank()) name.setText(found)
                    status.text = if (name.text.isNullOrBlank()) getString(R.string.t_give_it_a_name_then_save) else getString(R.string.t_check_it_then_save)
                    save.requestFocus()
                }
            }
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)?.setOnClickListener { accountDialogs.phoneAddon(::fill) }
        prefill?.let { fill(it, "") }
        save.setOnClickListener {
            val typedName = name.text.toString(); val typedAddress = address.text.toString()
            // A Torznab address isn't a Stremio add-on: it belongs in Settings → Torznab, so it goes there.
            if (provider == null && TorznabIndexers.looksLikeTorznab(typedAddress)) {
                dialog.dismiss(); toast(getString(R.string.tz_moved_from_addons))
                navigate { torznabPage() }; editTorznab(null, TorznabIndexers.URL, typedAddress.trim()); return@setOnClickListener
            }
            try { SourceProviders.name(typedName); SourceProviders.endpoint(typedAddress) }
            catch (error: Exception) { status.text = uiErrorMessage(error); return@setOnClickListener }
            // A bare StremThru server address becomes its Torz torrent search; this needs a quick look at the server.
            status.text = getString(R.string.t_checking_the_address); save.isEnabled = false
            worker.execute {
                val resolved = SourceProviders.resolveServer(typedAddress) { Net.json(it) }
                runOnUiThread {
                    if (isFinishing || isDestroyed || !dialog.isShowing) return@runOnUiThread
                    save.isEnabled = true
                    try {
                        val config = SourceProviders(store)
                        val updated = if (provider == null) SourceProviders.create(typedName, resolved)
                            else provider.copy(name = SourceProviders.name(typedName), address = SourceProviders.endpoint(resolved))
                        val existing = config.load()
                        config.save(if (provider == null) existing + updated else existing.map { if (it.id == provider.id) updated else it })
                        if (resolved.contains("/stremio/torz/")) toast(getString(R.string.t_stremthru_found_set_up_automatically))
                        dialog.dismiss(); sourceProvidersPage()
                        // One add-on, both jobs: a new source add-on that also has catalogs offers them straight away.
                        if (provider == null && !resolved.contains("/stremio/torz/")) offerAddonCatalogs(updated)
                    } catch (error: Exception) { status.text = uiErrorMessage(error) }
                }
            }
        }
    }

    private fun connectOffcloud() {
        val content = column().apply { setPadding(dp(18), dp(8), dp(18), dp(8)) }
        val input = TvEditText(this).apply {
            hint = getString(R.string.t_paste_your_own_offcloud_api_key); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        val status = text("", 14, muted)
        content.addView(input, margin(-1, -2)); content.addView(status, margin(-1, -2, top = 8))
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.t_offcloud_api_key)).setView(content)
            .setPositiveButton(getString(R.string.t_connect), null).setNegativeButton(getString(R.string.t_cancel), null).create()
        dialog.setOnDismissListener { cancelled.set(true); input.setText("") }
        dialog.show(); dialog.submitOnEnter(input)
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val key = input.text.toString().trim()
            if (key.isBlank()) { input.error = getString(R.string.t_enter_your_offcloud_api_key); return@setOnClickListener }
            val request = generation
            val connect = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            connect.isEnabled = false; status.text = getString(R.string.t_checking_your_offcloud_account)
            worker.execute {
                try {
                    OffcloudApi(store).setApiKey(key) { cancelled.get() }
                    runOnUiThread {
                        if (dialog.isShowing && request == generation && !isFinishing && !isDestroyed) {
                            if (store.get("playback.priority").isBlank() && !store.has("torbox.token")) store.put("playback.service", "offcloud")
                            dialog.dismiss()
                            toast(getString(R.string.t_offcloud_connected)); refreshSettings()
                        }
                    }
                } catch (error: Exception) {
                    runOnUiThread { if (dialog.isShowing) {
                        connect.isEnabled = true; status.text = uiErrorMessage(error)
                    } }
                }
            }
        }
    }

    private fun weTrakrClient() = wetrakr
    private fun trackerLogo(id: String) = when (id) { Trackers.SIMKL -> R.drawable.pov_about_simkl; Trackers.TRAKT -> R.drawable.trakt_logo; else -> R.drawable.wetrakr_logo }
    private fun trackerName(id: String) = when (id) { Trackers.SIMKL -> getString(R.string.t_simkl); Trackers.TRAKT -> getString(R.string.t_trakt); else -> getString(R.string.t_wetrakr) }
    /** WeTrakr's logo is its wordmark (it already spells the name); Trakt and Simkl show their mark with the name. */
    private fun trackerShowsName(id: String) = id != Trackers.WETRAKR
    /** Sign-in to the chosen tracker with an on-screen code and QR; both apps' public Client IDs are built in. */
    private fun startWeTrakr() {
        val tracker = wetrakr
        authorize(tracker.name, { tracker.startDeviceAuth() }, { tracker.pollDeviceAuth(it) },
            cancel = { tracker.cancelDeviceAuth(it) })
    }

    /** WeTrakr, Trakt or Simkl. The menu, Home rows and Settings follow the choice; each keeps its own sign-in. */
    private fun chooseTracker() {
        val ids = Trackers.ALL
        val selected = Trackers.selected(store)
        val adapter = object : android.widget.BaseAdapter() {
            override fun getCount() = ids.size
            override fun getItem(position: Int) = ids[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val id = ids[position]
                return LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12)); minimumHeight = dp(52)
                    contentDescription = trackerName(id)
                    addView(ImageView(this@MainActivity).apply { setImageResource(trackerLogo(id)); adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER },
                        LinearLayout.LayoutParams(-2, dp(if (id == Trackers.WETRAKR) 20 else 26)))
                    if (trackerShowsName(id)) addView(TextView(this@MainActivity).apply { text = trackerName(id); textSize = 16f; setTextColor(Color.WHITE) },
                        LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(12) })
                    addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))
                    if (id == selected) addView(TextView(this@MainActivity).apply { text = "✓"; textSize = 18f; setTextColor(Color.WHITE) })
                }
            }
        }
        AlertDialog.Builder(this).setTitle(getString(R.string.t_tracking_service))
            .setAdapter(adapter) { dialog, index ->
                dialog.dismiss()
                if (ids[index] == Trackers.selected(store)) return@setAdapter
                Trackers.select(store, ids[index]); trackerChoice = ids[index]; remoteProgress.clear(); retainedHome = null
                watched = WatchedState.EMPTY; refreshWatched()
                // The menu's tracker entry is renamed, so the shell is rebuilt around Settings,
                // returning to the same row and scroll position.
                val index = focusController.focusedIndex(); val scroll = scroller.scrollY
                destination = "settings"; backStack.clear(); current = { settings() }; shell(); settings()
                body.post { if (!isDestroyed && destination == "settings") focusController.restoreIndex(index, scroll) }
                if (!wetrakr.signedIn()) startWeTrakr()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun startTorBox() { authorize(getString(R.string.t_torbox), { torbox.startDeviceAuth() }, { torbox.pollDeviceAuth(it) }, cancel = { torbox.cancelDeviceAuth(it) }) }
    private fun authorize(name: String, start: () -> DeviceAuth, poll: (DeviceAuth) -> Boolean,
                          cancel: (DeviceAuth?) -> Unit = {}, configure: (() -> Unit)? = null) {
        if (authorization?.isShowing == true) return
        authorization = DeviceAuthorizationDialog(this, name, authWorker, start, poll, onConnected = {
            if (name == wetrakr.name) { wetrakrOutbox.clearPending(); remoteProgress.clear(); refreshWatched(force = true) } else retainedHome = null
            toast("$name connected"); if (destination == "settings") refreshSettings() else current()
        }, onCancel = cancel, configure = configure).also { it.show() }
    }

    private fun castBar(): LinearLayout {
        fun button(icon: Int, label: Int, mirrored: Boolean = false, action: () -> Unit) = ImageView(this).apply {
            setImageResource(icon); setPadding(dp(10), dp(10), dp(10), dp(10)); if (mirrored) scaleX = -1f
            contentDescription = getString(label); isClickable = true; setOnClickListener { action() }
            background = android.util.TypedValue().let { value ->
                this@MainActivity.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true); getDrawable(value.resourceId)
            }
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; elevation = dp(12).toFloat()
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xF2161616.toInt()); setStroke(dp(1), 0x1FFFFFFF) }
            visibility = View.GONE; isClickable = true; setOnClickListener { castDialog() }
        }
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(6), dp(6), dp(6)) }
        val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        castBarTitle = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 14f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        castBarDevice = TextView(this).apply { setTextColor(0xFF9AA3AF.toInt()); textSize = 12f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        words.addView(castBarTitle); words.addView(castBarDevice)
        row.addView(ImageView(this).apply { setImageResource(R.drawable.pov_ic_cast_connected) }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(12) })
        row.addView(words, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(button(R.drawable.pov_ic_cast_replay, R.string.t_cast_back_10) { Casting.seekBy(-10_000) }, LinearLayout.LayoutParams(dp(44), dp(44)))
        castBarPlay = button(R.drawable.pov_ic_cast_pause, R.string.t_cast_pause) { Casting.togglePause() }
        row.addView(castBarPlay, LinearLayout.LayoutParams(dp(48), dp(48)))
        row.addView(button(R.drawable.pov_ic_cast_replay, R.string.t_cast_forward_30, mirrored = true) { Casting.seekBy(30_000) }, LinearLayout.LayoutParams(dp(44), dp(44)))
        row.addView(button(R.drawable.pov_ic_stop, R.string.t_cast_stop_video) { Casting.stopVideo() }, LinearLayout.LayoutParams(dp(44), dp(44)))
        card.addView(row)
        val track = FrameLayout(this).apply { setBackgroundColor(0x33FFFFFF) }
        castBarProgress = View(this).apply { setBackgroundColor(accent) }
        track.addView(castBarProgress, FrameLayout.LayoutParams(0, -1))
        card.addView(track, LinearLayout.LayoutParams(-1, dp(3)).apply { leftMargin = dp(14); rightMargin = dp(14); bottomMargin = dp(8) })
        return card
    }

    private fun updateCastBar() {
        val bar = castBar ?: return
        val title = if (Casting.connected()) Casting.nowPlaying() else null
        bar.visibility = if (title == null) View.GONE else View.VISIBLE
        if (title == null) return
        castBarTitle?.text = title
        castBarDevice?.text = getString(R.string.t_cast_casting_to_x, Casting.deviceName().orEmpty())
        val paused = Casting.paused()
        castBarPlay?.setImageResource(if (paused) R.drawable.pov_ic_cast_play else R.drawable.pov_ic_cast_pause)
        castBarPlay?.contentDescription = getString(if (paused) R.string.t_cast_resume else R.string.t_cast_pause)
        val duration = Casting.durationMs()
        val position = Casting.positionMs()
        castBarProgress?.let { line ->
            val width = (line.parent as? View)?.width ?: 0
            val fraction = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
            line.layoutParams = line.layoutParams.apply { this.width = (width * fraction).toInt() }
        }
    }

    /** The Cast button: pick a TV on the Wi-Fi, or control the one connected (play/pause, stop the video, stop casting). */
    private fun castDialog() {
        if (Casting.connected()) {
            val playing = Casting.nowPlaying()
            if (playing == null) {
                AlertDialog.Builder(this).setTitle(getString(R.string.t_cast_casting_to_x, Casting.deviceName().orEmpty()))
                    .setMessage(getString(R.string.t_cast_pick_something))
                    .setNegativeButton(getString(R.string.t_cast_stop_casting)) { _, _ -> Casting.disconnect() }
                    .setPositiveButton(android.R.string.ok, null).show()
                return
            }
            castRemote()
            return
        }
        val devices = mutableListOf<Pair<String, String>>()
        val adapter = android.widget.ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, mutableListOf())
        val hint = TextView(this).apply { text = getString(R.string.t_cast_looking); textSize = 14f; setPadding(dp(24), dp(8), dp(24), dp(8)) }
        val list = android.widget.ListView(this).apply { this.adapter = adapter }
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(hint); addView(list) }
        val dialog = AlertDialog.Builder(this).setTitle(getString(R.string.t_cast_to_a_tv)).setView(content)
            .setNegativeButton(getString(R.string.t_cancel), null).create()
        list.setOnItemClickListener { _, _, position, _ ->
            devices.getOrNull(position)?.let { (id, name) -> Casting.connect(this, id); toast(getString(R.string.t_cast_connecting_x, name)); dialog.dismiss() }
        }
        val scan = Casting.scan(this) { found ->
            devices.clear(); devices += found
            adapter.clear(); adapter.addAll(found.map { it.second })
            hint.text = getString(if (found.isEmpty()) R.string.t_cast_looking else R.string.t_cast_pick_a_tv)
        }
        dialog.setOnDismissListener { scan.close() }
        dialog.show()
        hint.postDelayed({ if (devices.isEmpty() && dialog.isShowing) hint.text = getString(R.string.t_cast_none_found) }, 8_000)
    }

    /**
     * The phone as a remote for what plays on the Cast device: seek bar, back 10 s / play-pause / forward 30 s,
     * subtitles, audio, speed and volume, stop the video or stop casting. Refreshes every second while open.
     */
    private fun castRemote() {
        val dialog = android.app.Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        fun label(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            text = value; textSize = size; setTextColor(color); gravity = Gravity.CENTER; if (bold) typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        fun round(icon: Int, desc: Int, sizeDp: Int, mirrored: Boolean = false, action: () -> Unit) = ImageView(this).apply {
            setImageResource(icon); contentDescription = getString(desc); if (mirrored) scaleX = -1f
            setPadding(dp(sizeDp / 5), dp(sizeDp / 5), dp(sizeDp / 5), dp(sizeDp / 5)); isClickable = true; setOnClickListener { action() }
            background = android.util.TypedValue().let { value ->
                this@MainActivity.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, value, true); getDrawable(value.resourceId)
            }
        }
        fun chip(text: String, action: () -> Unit) = TextView(this).apply {
            this.text = text; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply { cornerRadius = dp(CHIP_RADIUS).toFloat(); setColor(0xFF1F1F1F.toInt()); setStroke(dp(1), 0x22FFFFFF) }
            isClickable = true; setOnClickListener { action() }
        }
        fun time(ms: Long): String { val s = ms / 1000; return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(28), dp(24), dp(24)); setBackgroundColor(0xFF0B0B0B.toInt()) }
        val close = round(R.drawable.pov_ic_stop, R.string.t_cancel, 40) { dialog.dismiss() }.apply { setImageResource(android.R.drawable.ic_menu_close_clear_cancel) }
        column.addView(FrameLayout(this).apply { addView(close, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.END)) }, LinearLayout.LayoutParams(-1, -2))
        column.addView(ImageView(this).apply { setImageResource(R.drawable.pov_ic_cast_connected) }, LinearLayout.LayoutParams(dp(56), dp(56)).apply { topMargin = dp(16) })
        val title = label("", 22f, Color.WHITE, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        column.addView(title, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18) })
        val device = label("", 14f, 0xFF9AA3AF.toInt())
        column.addView(device, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        val seek = android.widget.SeekBar(this).apply { max = 1000 }
        var dragging = false
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar, value: Int, fromUser: Boolean) = Unit
            override fun onStartTrackingTouch(bar: android.widget.SeekBar) { dragging = true }
            override fun onStopTrackingTouch(bar: android.widget.SeekBar) {
                dragging = false
                val duration = Casting.durationMs(); if (duration > 0) Casting.seekTo(duration * bar.progress / 1000)
            }
        })
        column.addView(seek, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(36) })
        val times = LinearLayout(this)
        val elapsed = label("0:00", 12f, 0xFF9AA3AF.toInt()); val total = label("0:00", 12f, 0xFF9AA3AF.toInt())
        times.addView(elapsed); times.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f)); times.addView(total)
        column.addView(times, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = dp(16); rightMargin = dp(16) })

        val controls = LinearLayout(this).apply { gravity = Gravity.CENTER }
        controls.addView(round(R.drawable.pov_ic_cast_replay, R.string.t_cast_back_10, 56) { Casting.seekBy(-10_000) }, LinearLayout.LayoutParams(dp(56), dp(56)))
        val playPause = round(R.drawable.pov_ic_cast_pause, R.string.t_cast_pause, 80) { Casting.togglePause() }
        controls.addView(playPause, LinearLayout.LayoutParams(dp(80), dp(80)).apply { leftMargin = dp(28); rightMargin = dp(28) })
        controls.addView(round(R.drawable.pov_ic_cast_replay, R.string.t_cast_forward_30, 56, mirrored = true) { Casting.seekBy(30_000) }, LinearLayout.LayoutParams(dp(56), dp(56)))
        column.addView(controls, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })

        val volume = android.widget.SeekBar(this).apply { max = 100 }
        volume.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: android.widget.SeekBar, value: Int, fromUser: Boolean) { if (fromUser) Casting.setVolume(value / 100.0) }
            override fun onStartTrackingTouch(bar: android.widget.SeekBar) = Unit
            override fun onStopTrackingTouch(bar: android.widget.SeekBar) = Unit
        })
        val volumeRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        volumeRow.addView(label(getString(R.string.t_cast_volume), 13f, 0xFF9AA3AF.toInt()))
        volumeRow.addView(volume, LinearLayout.LayoutParams(0, -2, 1f))
        column.addView(volumeRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(28) })

        val chips = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val subtitlesChip = chip("") { castTrackPicker("text") }
        val audioChip = chip("") { if (Casting.tracks("audio").size > 1) castTrackPicker("audio") else toast(getString(R.string.t_cast_audio_file_default)) }
        val speedChip = chip("") {
            val speeds = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0)
            val now = Casting.speed()
            AlertDialog.Builder(this).setTitle(getString(R.string.t_cast_speed))
                .setSingleChoiceItems(speeds.map { "${it}×".replace(".0×", "×") }.toTypedArray(), speeds.indexOfFirst { kotlin.math.abs(it - now) < 0.01 }) { picker, which ->
                    Casting.setSpeed(speeds[which]); picker.dismiss()
                }.setNegativeButton(getString(R.string.t_cancel), null).show()
        }
        val rowOne = LinearLayout(this); val rowTwo = LinearLayout(this)
        rowOne.addView(subtitlesChip, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        rowOne.addView(audioChip, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) })
        rowTwo.addView(speedChip, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(6) })
        rowTwo.addView(chip(getString(R.string.t_cast_stop_video)) { Casting.stopVideo(); dialog.dismiss() }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(6) })
        chips.addView(rowOne); chips.addView(rowTwo, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        column.addView(chips, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(28) })
        column.addView(chip(getString(R.string.t_cast_stop_casting)) { Casting.disconnect(); dialog.dismiss() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        fun refresh() {
            val playing = if (Casting.connected()) Casting.nowPlaying() else null
            if (playing == null) { dialog.dismiss(); return }
            title.text = playing
            device.text = getString(R.string.t_cast_casting_to_x, Casting.deviceName().orEmpty())
            val duration = Casting.durationMs(); val position = Casting.positionMs()
            if (!dragging && duration > 0) seek.progress = (position * 1000 / duration).toInt()
            elapsed.text = time(position); total.text = time(duration.coerceAtLeast(0))
            val paused = Casting.paused()
            playPause.setImageResource(if (paused) R.drawable.pov_ic_cast_play else R.drawable.pov_ic_cast_pause)
            playPause.contentDescription = getString(if (paused) R.string.t_cast_resume else R.string.t_cast_pause)
            val text = Casting.tracks("text"); val audio = Casting.tracks("audio")
            subtitlesChip.text = getString(R.string.t_cast_subtitles_x, text.firstOrNull { it.active }?.label ?: getString(R.string.t_cast_off))
            subtitlesChip.alpha = if (text.isEmpty()) 0.5f else 1f
            audioChip.text = if (audio.size > 1) getString(R.string.t_cast_audio_x, audio.firstOrNull { it.active }?.label ?: "–") else getString(R.string.t_cast_audio_x, getString(R.string.t_cast_file_default))
            speedChip.text = getString(R.string.t_cast_speed_x, "${Casting.speed()}×".replace(".0×", "×"))
            // Only what this TV's Cast player takes: speed and volume are ignored by many Google TV devices.
            speedChip.visibility = if (Casting.supportsSpeed()) View.VISIBLE else View.GONE
            volumeRow.visibility = if (Casting.supportsVolume()) View.VISIBLE else View.GONE
            if (!volume.isPressed) volume.progress = (Casting.volume() * 100).toInt()
        }
        val ticker = object : Runnable { override fun run() { if (dialog.isShowing) { refresh(); column.postDelayed(this, 1_000) } } }
        dialog.setContentView(android.widget.ScrollView(this).apply { isFillViewport = true; setBackgroundColor(0xFF0B0B0B.toInt()); addView(column) })
        dialog.setOnDismissListener { column.removeCallbacks(ticker) }
        dialog.show(); refresh(); column.postDelayed(ticker, 1_000)
    }

    /** Audio or subtitle tracks of what plays on the Cast device; subtitles also offer Off. */
    private fun castTrackPicker(kind: String) {
        val tracks = Casting.tracks(kind)
        val labels = (if (kind == "text") listOf(getString(R.string.t_cast_off)) else emptyList()) + tracks.map { it.label }
        val checked = if (kind == "text") tracks.indexOfFirst { it.active }.let { if (it < 0) 0 else it + 1 } else tracks.indexOfFirst { it.active }
        AlertDialog.Builder(this).setTitle(getString(if (kind == "audio") R.string.t_cast_audio else R.string.t_cast_subtitles))
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                if (kind == "text" && which == 0) Casting.selectTrack(kind, null) else Casting.selectTrack(kind, tracks[if (kind == "text") which - 1 else which].id)
                dialog.dismiss()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    /** A tracker whose saved sign-in stopped working sends nothing until it is linked again: say so at launch, not only in Settings. */
    private fun remindRelink() {
        worker.execute {
            val notes = try {
                Trackers.historyTargets(store).mapNotNull { id -> runCatching { trackerApi(id).relinkMessage() }.getOrNull() }
            } catch (_: Exception) { emptyList() }
            if (notes.isNotEmpty()) body.postDelayed({ if (!isDestroyed) toast(notes.joinToString(" ")) }, 2_500)
        }
    }

    private fun retrySync() {
        worker.execute {
            try {
                for (id in Trackers.historyTargets(store)) {
                    val tracker = trackerApi(id); val outbox = trackerOutbox(id)
                    val revision = tracker.accountRevision()
                    val scrobbleRevision = tracker.scrobbleRevision()
                    if (!tracker.connected() || !tracker.scrobblingEnabled()) continue
                    var sent = 0
                    for (event in outbox.pending()) {
                        if (event.accountRevision != revision || event.timestamp.isBlank() || event.scrobbleRevision != scrobbleRevision || history.isHidden(identity = event.identity)) {
                            outbox.acknowledge(event.identity, event.revision); continue
                        }
                        // Up to 10 network sends per launch; dropped entries don't count, so they can't block newer ones.
                        if (sent++ >= 10) break
                        try {
                            // false: this update no longer applies (removed from Continue Watching, scrobbling switched off).
                            tracker.restoreProgress(event.identity, event.percent, event.action, event.timestamp, revision, scrobbleRevision)
                            outbox.acknowledge(event.identity, event.revision)
                        } catch (error: Exception) {
                            Trackers.logFailure("${tracker.name} queued ${event.action}", error)
                            if (Trackers.permanentFailure(error)) outbox.acknowledge(event.identity, event.revision)
                            // Offline, signed out, rate-limited or not permitted: the rest would fail the same way.
                            else break
                        }
                    }
                }
            } catch (_: Exception) { /* Keep playback usable when tracking is unavailable. */ }
        }
    }

    private fun identityKey(identity: PlaybackIdentity) = "${identity.imdbId}:${identity.season}:${identity.episode}"

    private fun inputSetting(title: String, hintText: String, initial: String, secret: Boolean = false, done: (String) -> Unit) {
        val input = TvEditText(this).apply { hint = hintText; setText(initial); setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD }
        AlertDialog.Builder(this).setTitle(title).setView(input).setPositiveButton(getString(R.string.t_save)) { _, _ -> val value = input.text.toString().trim(); if (value.isNotBlank()) done(value) }.setNegativeButton(getString(R.string.t_cancel), null).show().submitOnEnter(input)
    }

    private fun hideKeyboard(field: View) =
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(field.windowToken, 0)

    private fun <T> read(id: Int, work: () -> T, done: (T) -> Unit) = load(id, work, readOnly = true, done = done)

    private fun <T> load(id: Int, work: () -> T, readOnly: Boolean = false, quiet: Boolean = false, done: (T) -> Unit) {
        pendingLoads[id] = pendingLoads[id].orZero() + 1
        val progress = text(getString(R.string.t_loading_2), 13, muted); body.addView(progress, margin(-1, -2, top = 12, bottom = 12))
        // Flix Home loads behind its splash and backdrop; a text label there only flashes in a corner.
        if (quiet || (flix && isHome)) progress.visibility = View.INVISIBLE
        worker.execute {
            if (readOnly && id != generation) { runOnUiThread { pendingLoads[id] = (pendingLoads[id].orZero() - 1).coerceAtLeast(0) }; return@execute }
            try { val result = work(); runOnUiThread { pendingLoads[id] = (pendingLoads[id].orZero() - 1).coerceAtLeast(0); if (id == generation && !isFinishing && !isDestroyed) { body.removeView(progress); done(result); focusAfterRender(id) } } }
            catch (error: Exception) { runOnUiThread { pendingLoads[id] = (pendingLoads[id].orZero() - 1).coerceAtLeast(0); if (id == generation && !isFinishing && !isDestroyed) { body.removeView(progress); showError(error); focusAfterRender(id); dismissSplash() } } }
        }
    }

    private fun showError(error: Exception) {
        val message = uiErrorMessage(error)
        body.addView(text(message, 14, Color.rgb(255, 185, 170)), margin(-1, -2, top = 12, bottom = 10))
        body.addView(button(getString(R.string.t_try_again_2)) { current() }, margin(150, 40, bottom = 12))
    }
    /** Flix option: Continue Watching as wide resume cards (artwork plus an info panel) instead of regular cards. */
    /** Size fallback in GB when the runtime is unknown: 20 for movies (the older single limit), 5 for episodes. */
    private fun autoplayLimitGb(episode: Boolean) = store.get(if (episode) AUTOPLAY_MAX_GB_EPISODE else AUTOPLAY_MAX_GB)
        .toIntOrNull()?.takeIf { it in 1..1000 } ?: if (episode) 5 else 20
    /** Highest estimated bitrate Auto-play may pick, for movies and episodes alike. */
    private fun autoplayMaxMbps() = store.get(AUTOPLAY_MAX_MBPS).toIntOrNull()?.takeIf { it in 1..500 } ?: 25
    /**
     * Prefer switches that can't help on this device are ignored when ranking: Dolby Vision without a DV decoder, HDR
     * without 10-bit HEVC, Atmos when the audio can't be passed through (decoded here, Atmos is lost anyway).
     */
    private fun markUnsupportedPrefer() {
        val app = applicationContext
        Thread {
            val caps = DeviceVideoSupport.caps()
            @Suppress("DEPRECATION")
            val audio = runCatching { androidx.media3.exoplayer.audio.AudioCapabilities.getCapabilities(app) }.getOrNull()
            val atmos = audio != null && (audio.supportsEncoding(androidx.media3.common.C.ENCODING_E_AC3_JOC) || audio.supportsEncoding(androidx.media3.common.C.ENCODING_DOLBY_TRUEHD))
            LinkRules.unsupportedPrefer = setOfNotNull("dv".takeUnless { caps.dolbyVision }, "hdr".takeUnless { caps.hevc10 }, "atmos".takeUnless { atmos })
        }.start()
    }


    private fun resumeCards() = flix && store.get(RESUME_CARDS) != "false"  // on unless the viewer turns it off
    /** Continue Watching stays on wide cards (resume cards or wide tiles) even when other rows show posters. */
    private fun continueSlot() = margin(if (resumeCards()) (if (DeviceLayout.phone) 260 else RESUME_CARD_WIDTH) else theme.wideLayout.cardWidthDp, theme.wideLayout.cardHeightDp, right = theme.layout.cardGapDp)
    private fun episodeLine(identity: PlaybackIdentity) = if (identity.type == "series") "S${identity.season} E${identity.episode}" else getString(R.string.t_movie)

    /** Same height as every shelf, wider: artwork on the left, then title, episode, time left with a play mark, and progress. */
    private fun resumeCard(item: MediaItemData, progress: Double, detail: String, timeLeft: String, action: () -> Unit): View {
        val radius = dp(6).toFloat()
        val idle = rounded(panel, 6); val lifted = rounded(0xFF3A3A40.toInt(), 6)
        val frame = FrameLayout(this).apply {
            background = idle; clipToOutline = true; isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
            tag = "media:${item.type}:${item.imdbId.ifBlank { item.title }}"
            contentDescription = listOf(item.title, detail, timeLeft).filter(String::isNotBlank).joinToString(", ")
        }
        val artWidth = dp(if (DeviceLayout.phone) 120 else 170)
        val art = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        frame.addView(art, FrameLayout.LayoutParams(artWidth, -1))
        image(art, thumbnail(backdropFor(item)))
        val fade = View(this)
        frame.addView(fade, FrameLayout.LayoutParams(dp(60), -1).apply { leftMargin = artWidth - dp(60) })
        fun paintFade(color: Int) { fade.background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(withAlpha(color, 0), color)) }
        paintFade(panel)
        val info = column().apply { setPadding(dp(8), dp(12), dp(12), dp(10)) }
        info.addView(text(item.title, 13, Color.WHITE, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        info.addView(text(detail, 10, muted), margin(-1, -2, top = 3))
        info.addView(View(this), LinearLayout.LayoutParams(-1, 0, 1f))
        val left = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        left.addView(text("▶", 7, Color.BLACK, true).apply {
            gravity = Gravity.CENTER; background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        }, margin(16, 16, right = 6))
        left.addView(text(timeLeft, 10, 0xFFDDDDDD.toInt()))
        info.addView(left)
        val track = FrameLayout(this).apply { background = rounded(0xFF4A4A4A.toInt(), 2) }
        track.addView(View(this).apply { background = rounded(theme.palette.progress, 2) }, FrameLayout.LayoutParams(0, -1))
        track.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val fill = track.getChildAt(0); val width = (track.width * progress.coerceIn(0.0, 1.0)).roundToInt()
            if (fill.layoutParams.width != width) fill.layoutParams = fill.layoutParams.apply { this.width = width }
        }
        info.addView(track, margin(-1, 3, top = 6))
        frame.addView(info, FrameLayout.LayoutParams(-1, -1).apply { leftMargin = artWidth })
        frame.setOnFocusChangeListener { view, focused ->
            view.background = if (focused) lifted else idle
            paintFade(if (focused) 0xFF3A3A40.toInt() else panel)
            view.foreground = if (focused) FocusRingDrawable(Color.WHITE, radius, true, dp(1).toFloat()) else null
            view.animate().scaleX(if (focused) theme.layout.focusScale else 1f).scaleY(if (focused) theme.layout.focusScale else 1f).setDuration(130).start()
            if (focused) scheduleFeature(item)
        }
        frame.setOnClickListener { action() }
        return frame.pressable(6)
    }

    /**
     * Badges come from the saved history at once; the service is asked for its cheap change stamp, and the full
     * history is downloaded only when that moved (both services ask apps not to refetch whole libraries).
     */
    private fun refreshWatched(force: Boolean = false) {
        watchedCheckedAt = android.os.SystemClock.elapsedRealtime()
        val tracker = wetrakr; val service = trackerId()
        if (!tracker.connected()) { localWatched.clear(); if (watched != WatchedState.EMPTY) { watched = WatchedState.EMPTY; refreshBadges() }; return }
        val revision = tracker.accountRevision()
        val saved = watchedCache.load(service, revision)
        // Marks made here (a finish, Mark watched) stay shown until the service's own history includes them.
        fun withLocal(state: WatchedState) = localWatched.fold(state) { all, identity -> all.with(identity) }
        if (saved != null && withLocal(saved.state) != watched) { watched = withLocal(saved.state); refreshBadges() }
        if (watchedLoading) return
        watchedLoading = true
        worker.execute {
            try {
                val stamp = tracker.watchedStamp()
                if (!force && saved != null && saved.stamp == stamp) return@execute
                val state = tracker.watched()
                watchedCache.save(WatchedCache.Entry(service, revision, stamp, state))
                runOnUiThread { if (!isDestroyed && trackerId() == service && wetrakr.accountRevision() == revision) {
                    localWatched.removeAll { state.with(it) == state }
                    watched = withLocal(state); refreshBadges()
                } }
            } catch (_: Exception) { /* Badges are a convenience; the next check retries. */ } finally { watchedLoading = false }
        }
    }

    /**
     * After the player closes, Continue Watching is read again: once the pause or stop has had a moment to reach
     * the tracker, and once more in case the service is slow to record it. The row updates in place.
     */
    private fun scheduleContinueRefresh() {
        if (publicPreview || !::body.isInitialized) return
        if (!wetrakr.connected()) { body.post { refreshLocalContinue() }; return }
        listOf(2_500L, 9_000L).forEach { delay -> body.postDelayed({ if (!isDestroyed && isHome) refreshContinue?.invoke(true) }, delay) }
    }

    /**
     * Local progress (no tracker): the row on screen is refilled in place; otherwise Home is rebuilt, so a first
     * Continue Watching row appears, or an emptied one goes, without restarting the app.
     */
    private fun refreshLocalContinue() {
        if (isDestroyed || !isHome || publicPreview || wetrakr.connected() || homeRevision == pageRevision()) return
        val row = localContinueRow
        if (row != null && row.isAttachedToWindow && history.continueWatching().isNotEmpty()) {
            refreshContinue?.invoke(true); homeRevision = pageRevision()
        } else home()
    }

    /** A manual mark shows its badge straight away; the next service check confirms it. */
    private fun markedWatched(identity: PlaybackIdentity) { localWatched += identity; watched = watched.with(identity); refreshBadges() }

    private fun watchedKey(key: String): Boolean {
        val parts = key.split(':')
        return when (parts.firstOrNull()) {
            "movie" -> watched.movie(parts.getOrElse(1) { "" })
            "series" -> watched.show(parts.getOrElse(1) { "" })
            "episode" -> parts.size == 4 && watched.episode(parts[1], parts[2].toIntOrNull() ?: -1, parts[3].toIntOrNull() ?: -1)
            else -> false
        }
    }

    /** A small ✓ on artwork, shown when the linked tracker says it was watched. Untrackable titles get none. */
    private fun watchedBadge(kind: String, imdb: String, season: Int = 0, episode: Int = 0): View? {
        if (!imdb.matches(Regex("tt\\d+")) || publicPreview) return null
        val key = if (kind == "episode") "episode:$imdb:$season:$episode" else "$kind:$imdb"
        return text("✓", 12, Color.BLACK, true).apply {
            gravity = Gravity.CENTER; tag = "watched-badge:$key"; contentDescription = getString(R.string.t_watched); importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(1), 0x33000000) }
            elevation = dp(2).toFloat(); visibility = if (watchedKey(key)) View.VISIBLE else View.GONE
        }
    }

    /** Updates every badge on screen and in the back stack after the history changes. */
    private fun refreshBadges() {
        if (!::body.isInitialized) return
        fun visit(view: View) {
            (view.tag as? String)?.takeIf { it.startsWith("watched-badge:") }?.let { tag ->
                view.visibility = if (watchedKey(tag.removePrefix("watched-badge:"))) View.VISIBLE else View.GONE
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        retainedRoots().forEach(::visit)
    }

    /** Poster grids: as many columns as fit at about the row poster width (three on a phone, six or seven on a TV). */
    private fun posterColumns(width: Int): Int = ((width + theme.layout.cardGapDp) / (theme.layout.cardWidthDp + theme.layout.cardGapDp)).coerceIn(3, 8)

    private fun cardWidth(): Int {
        if (flix) return theme.layout.cardWidthDp
        val visible = 5
        val available = DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2 - 13
        return minOf(theme.layout.cardWidthDp, (available - (visible - 1) * theme.layout.cardGapDp) / visible)
    }

    private fun section(title: String) {
        body.addView(text(title, theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = if (isHome && body.childCount == 1) 3 else 11, bottom = 7))
    }
    private fun mediaRow(title: String, items: List<MediaItemData>, host: LinearLayout = body, seeAll: (() -> Unit)? = null) {
        if (items.isEmpty()) return
        if (flix) {
            // One press per shelf: the title is a label and "See all" closes the row.
            host.addView(text(title, theme.layout.sectionTitleSizeSp, ink, true), margin(-1, -2, top = 14, bottom = 6))
            val row = horizontalRow(host)
            if (title.contains("watchlist", ignoreCase = true)) row.setTag(R.id.pov_list_scope, "watchlist:${items.first().type}")
            items.take(20).forEach { row.addView(card(it).apply { tag = "row:$title:${it.type}:${it.imdbId}" }, margin(cardWidth(), theme.layout.cardHeightDp, right = theme.layout.cardGapDp)) }
            row.addView(text(getString(R.string.t_see_all), 13, ink, true).apply {
                gravity = Gravity.CENTER; tag = "shelf:$title"; contentDescription = getString(R.string.t_see_all_x, title)
                isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; background = rounded(withAlpha(Color.WHITE, 22), theme.layout.cornerRadiusDp)
                setOnFocusChangeListener { view, focused ->
                    // On the TV the row's one gliding outline moves onto See all too (its own white fill left the
                    // outline behind, half over the next poster); elsewhere it lights up on its own.
                    val glide = if (DeviceLayout.tv) posterGlide(view) else null
                    if (glide != null) {
                        glide.focusChanged(view, focused)
                        view.background = rounded(withAlpha(Color.WHITE, if (focused) 40 else 22), theme.layout.cornerRadiusDp)
                    } else {
                        view.background = rounded(if (focused) Color.WHITE else withAlpha(Color.WHITE, 22), theme.layout.cornerRadiusDp)
                        setTextColor(if (focused) Color.BLACK else ink)
                    }
                }
                setOnClickListener { seeAll?.invoke() ?: navigate { shelfGrid(title, items) } }
            }, margin(110, theme.layout.cardHeightDp))
            return
        }
        host.addView(button("$title  ›") {
            navigate { shelfGrid(title, items) }
        }.apply { tag = "shelf:$title" }, margin(-1, 40, top = 10, bottom = 7))
        val row = horizontalRow(host)
        if (title.contains("watchlist", ignoreCase = true)) row.setTag(R.id.pov_list_scope, "watchlist:${items.first().type}")
        items.take(20).forEach { row.addView(card(it).apply { tag = "row:$title:${it.type}:${it.imdbId}" }, margin(cardWidth(), theme.layout.cardHeightDp, right = theme.layout.cardGapDp)) }
    }
    private fun removeFromListViews(scope: String, identity: PlaybackIdentity) {
        fun visit(root: View, inside: Boolean = false) {
            val selected = inside || root.getTag(R.id.pov_list_scope) == scope
            val tag = root.tag as? String
            if (selected && (tag == "media:${identity.type}:${identity.imdbId}" || tag?.endsWith(":${identity.type}:${identity.imdbId}") == true)) root.visibility = View.GONE
            if (root is ViewGroup) (0 until root.childCount).map(root::getChildAt).forEach { visit(it, selected) }
        }
        retainedRoots().forEach { visit(it) }
    }
    private fun personalListGrid(listId: String, title: String) {
        current = { personalListGrid(listId, title) }; val id = page(title, getString(R.string.t_your_x_playlist, wetrakr.name))
        val host = column().apply { setTag(R.id.pov_list_scope, "playlist:$listId") }; body.addView(host)
        read(id, { wetrakr.listItems(listId) }) { mediaGrid(it, host = host) }
    }
    private fun shelfGrid(title: String, items: List<MediaItemData>) {
        current = { shelfGrid(title, items) }; val id = page(title)
        val host = column().apply { if (title.contains("watchlist", ignoreCase = true) && items.isNotEmpty()) setTag(R.id.pov_list_scope, "watchlist:${items.first().type}") }
        body.addView(host); mediaGrid(items, host = host); focusAfterRender(id)
    }
    private fun mediaGrid(items: List<MediaItemData>, showType: Boolean = false, host: LinearLayout = body) {
        if (items.isEmpty()) { host.addView(text(getString(R.string.t_no_titles_found_try_a_different), 14, muted)); return }
        val width = DeviceLayout.canvasWidth - theme.layout.railWidthDp - theme.layout.contentInsetDp * 2
        val posters = theme.layout.cards == CardFormat.POSTER
        val count = if (flix) (if (posters) posterColumns(width) else if (DeviceLayout.phone) DeviceLayout.phoneColumns(width) else 4) else (width / (cardWidth() + theme.layout.cardGapDp)).coerceAtLeast(1)
        // Streaming grids stretch their columns to the full content width.
        val gridWidth = if (flix) (width - 6 - (count - 1) * theme.layout.cardGapDp) / count else cardWidth()
        val gridHeight = if (flix) (if (posters) gridWidth * 3 / 2 else gridWidth * 9 / 16) else theme.layout.cardHeightDp
        items.chunked(count).forEach { chunk ->
            val row = LinearLayout(this).apply { tag = "media-grid-row" }; host.addView(row, margin(-1, -2, top = 14))
            chunk.forEach { item ->
                val view = if (showType) tile(item, caption = listOf(if (item.type == "movie") getString(R.string.t_movie) else getString(R.string.t_tv_show), item.year).filter { it.isNotBlank() }.joinToString(" · ")) { navigate { details(item) } } else card(item)
                row.addView(view, margin(gridWidth, gridHeight, right = theme.layout.cardGapDp))
            }
        }
    }
    private fun card(item: MediaItemData): View = tile(item) { navigate { details(item) } }.also { view ->
        if (DeviceLayout.phone) view.setOnClickListener { phoneTrailerPick(view, item) { navigate { details(item) } } }
    }

    /** Phone, a page with a feature banner: the poster whose trailer plays there (a second tap opens it). */
    private var pickedTile: java.lang.ref.WeakReference<View>? = null
    private var pickedForeground: android.graphics.drawable.Drawable? = null

    /**
     * Phone: the first tap on a poster picks it (outlined) and plays its trailer in the banner at the top; a second
     * tap opens it. Without a banner or with trailers off, a tap opens it straight away.
     */
    private fun phoneTrailerPick(view: View, item: MediaItemData, open: () -> Unit) {
        if (!PHONE_HOME_TRAILERS || !DeviceLayout.phone || !flix || !featurePage || !heroTrailersEnabled() || featureHero() == null) { open(); return }
        if (pickedTile?.get() === view) { clearPickedTile(); open(); return }
        clearPickedTile()
        pickedForeground = view.foreground
        val ring = FocusRingDrawable(accent, dp(theme.layout.cornerRadiusDp).toFloat(), true, dp(1).toFloat())
        view.foreground = view.foreground?.let { android.graphics.drawable.LayerDrawable(arrayOf(it, ring)) } ?: ring
        pickedTile = java.lang.ref.WeakReference(view)
        scheduleFeature(item)
    }

    private fun clearPickedTile() {
        pickedTile?.get()?.foreground = pickedForeground
        pickedTile = null; pickedForeground = null
    }

    /** Phones have no focus highlight, so tappable surfaces show a ripple instead. */
    private fun <T : View> T.pressable(radius: Int): T = apply {
        if (DeviceLayout.phone) foreground = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x40FFFFFF), null, rounded(Color.WHITE, radius))
    }

    private fun tile(item: MediaItemData, progress: Double? = null, caption: String = "", wide: Boolean = false, action: () -> Unit): View {
        val shape = if (wide) CardFormat.LANDSCAPE else theme.layout.cards
        val frame = FrameLayout(this).apply {
            background = rounded(panel, theme.layout.cornerRadiusDp); isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
            contentDescription = listOf(item.title, item.year, caption).filter(String::isNotBlank).joinToString(", ")
            tag = "media:${item.type}:${item.imdbId.ifBlank { item.title }}"
        }
        val artFrame = FrameLayout(this).apply { background = rounded(panel, theme.layout.cornerRadiusDp); clipToOutline = true }
        val art = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        artFrame.addView(art, FrameLayout.LayoutParams(-1, -1))
        val fallback = if (item.imdbId.matches(Regex("tt\\d+"))) "https://images.metahub.space/${if (shape == CardFormat.POSTER) "poster" else "background"}/medium/${item.imdbId}/img" else ""
        val wideArt = shape != CardFormat.POSTER && item.background.isNotBlank()
        val usualArt = thumbnail((if (shape == CardFormat.POSTER) item.poster else item.background).ifBlank { fallback.ifBlank { item.poster } }, wide = wideArt || (shape != CardFormat.POSTER && fallback.isNotBlank()))
        if (shape == CardFormat.POSTER) posterImage(art, item.imdbId, item.type, usualArt) else image(art, usualArt)
        // With a poster service, its posters carry the title and a ratings bar along the bottom, so only a caption or
        // progress is drawn over them, on a short shade. Without one (or with no service poster for this title) poster
        // cards keep the title and shade like wide cards: some posters (e.g. in another metadata language) have no text.
        val bare = flix && shape == CardFormat.POSTER && !publicPreview && PosterServices.url(item.imdbId, item.type) != null
        if (!bare || caption.isNotBlank() || progress != null) artFrame.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(0xE8000000.toInt(), 0x08000000, Color.TRANSPARENT)) }, if (bare) FrameLayout.LayoutParams(-1, dp(46), Gravity.BOTTOM) else FrameLayout.LayoutParams(-1, -1))
        val labels = column().apply { setPadding(dp(10), dp(5), dp(9), dp(if (progress != null) 17 else 9)) }
        val name = text(item.title, 12, Color.WHITE, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        if (bare) Unit
        else if (flix && logoFor(item).isNotBlank()) {
            // Title artwork replaces the plain caption once it loads; both share one slot so the swap never re-lays out the row.
            val slot = FrameLayout(this).apply { minimumHeight = dp(30) }
            val logo = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.FIT_START; visibility = View.INVISIBLE }
            slot.addView(logo, FrameLayout.LayoutParams(-1, dp(30), Gravity.BOTTOM))
            slot.addView(name, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            labels.addView(slot, margin(-1, -2))
            // A card's logo is drawn about 60 px tall, so Metahub's 300 px logo is plenty at a quarter of the bytes.
            image(logo, logoFor(item).replace("/logo/medium/", "/logo/small/")) { loaded -> if (loaded) { logo.visibility = View.VISIBLE; name.visibility = View.INVISIBLE } }
        } else labels.addView(name)
        val secondary = caption.ifBlank { item.year }
        if (bare) { if (caption.isNotBlank()) labels.addView(text(caption, 11, Color.WHITE, true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }) }
        else if (secondary.isNotBlank() && (caption.isNotBlank() || shape == CardFormat.LANDSCAPE)) labels.addView(text(secondary, 10, 0xFFCFD8E4.toInt()), margin(-1, -2, top = 2))
        artFrame.addView(labels, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        frame.addView(artFrame, FrameLayout.LayoutParams(-1, -1))
        watchedBadge(if (item.type == "movie") "movie" else "series", item.imdbId)?.let {
            frame.addView(it, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.TOP or Gravity.END).apply { topMargin = dp(6); rightMargin = dp(6) })
        }
        if (progress != null) {
            val track = FrameLayout(this).apply { background = rounded(0xFF34424D.toInt(), 3) }
            track.addView(View(this).apply { background = rounded(theme.palette.progress, 3) }, FrameLayout.LayoutParams(0, -1))
            frame.addView(track, FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM).apply { leftMargin = dp(9); rightMargin = dp(9); bottomMargin = dp(6) })
            track.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val targetWidth = (track.width * progress.coerceIn(0.0, 1.0)).roundToInt()
                val fill = track.getChildAt(0)
                if (fill.layoutParams.width != targetWidth) fill.layoutParams = fill.layoutParams.apply { width = targetWidth }
            }
        }
        frame.foreground = if (flix) null else FocusRingDrawable(theme.palette.border, dp(theme.layout.cornerRadiusDp).toFloat(), false, dp(1).toFloat())
        // Expanded focus: in a sideways row the focused poster widens into a backdrop card (no zoom, no trailer).
        val expands = flix && ThemeSpec.expandedFocus && shape == CardFormat.POSTER && !wide
        frame.setOnFocusChangeListener { view, focused ->
            if (expands && view.parent?.parent is HorizontalScrollView) {
                expandTile(view as FrameLayout, item, focused)
                FadeDrawable.foreground(view, if (focused) FocusRingDrawable(Color.WHITE, dp(theme.layout.cornerRadiusDp).toFloat(), true, dp(1).toFloat()) else null)
                if (focused) scheduleFeature(item)
                return@setOnFocusChangeListener
            }
            // In a sideways row one white outline glides from poster to poster; elsewhere the outline cross-fades.
            val glide = if (flix) posterGlide(view) else null
            if (glide != null) glide.focusChanged(view, focused)
            else if (flix) FadeDrawable.foreground(view, if (focused) FocusRingDrawable(Color.WHITE, dp(theme.layout.cornerRadiusDp).toFloat(), true, dp(1).toFloat()) else null)
            else view.foreground = FocusRingDrawable(if (focused) accent else theme.palette.border, dp(theme.layout.cornerRadiusDp).toFloat(), focused, dp(1).toFloat())
            view.animate().scaleX(if (focused) theme.layout.focusScale else 1f).scaleY(if (focused) theme.layout.focusScale else 1f).setDuration(130).start()
            if (focused) scheduleFeature(item)
        }
        if (expands) { frame.setTag(R.id.pov_expands, true); frame.setTag(R.id.pov_tile_item, item) }
        frame.setOnClickListener { action() }
        // Phone, poster cards: the details page's backdrop is not the picture on the card, so it starts downloading
        // the moment a finger lands (a beat before the tap completes) and is ready as the page opens. Wide cards
        // already show that picture; the TV fetches it when a card is focused.
        if (DeviceLayout.phone && shape == CardFormat.POSTER && !publicPreview) frame.setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) prefetch(backdropFor(item), backdrop = true)
            false
        }
        // Holding OK gives the same choices everywhere: play, pick a stream by hand, details, mark watched.
        frame.setOnLongClickListener { titleMenu(item, action); true }
        return frame.pressable(theme.layout.cornerRadiusDp)
    }

    /** Expanded focus: the wide card's width (16:9 of the poster's height). */
    private fun expandedWidth() = dp(theme.layout.cardHeightDp) * 16 / 9

    /**
     * Expanded focus: [tile] widens from its poster to a 16:9 card while a backdrop with the title's logo fades in over
     * it, and narrows back when it loses focus. The backdrop layer is built on first focus and keeps its full width, so
     * the widening reveals it from the left. No trailer: the hero above already plays one.
     */
    private fun expandTile(tile: FrameLayout, item: MediaItemData, open: Boolean, host: FrameLayout = tile,
                           base: Int = dp(theme.layout.cardWidthDp)) {
        val poster = dp(theme.layout.cardWidthDp); val wide = expandedWidth()
        var layer = host.findViewWithTag<FrameLayout>("expand-layer")
        if (layer == null) {
            if (!open) return
            layer = FrameLayout(this).apply {
                tag = "expand-layer"; alpha = 0f; background = rounded(panel, theme.layout.cornerRadiusDp); clipToOutline = true
            }
            val art = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            layer.addView(art, FrameLayout.LayoutParams(wide, -1))
            layer.addView(View(this).apply { background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(0xD8000000.toInt(), 0x30000000, Color.TRANSPARENT)) }, FrameLayout.LayoutParams(wide, -1))
            val name = text(item.title, 15, Color.WHITE, true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
            val logo = FixedSizeImageView(this).apply { scaleType = ImageView.ScaleType.FIT_START; visibility = View.INVISIBLE }
            val labels = FrameLayout(this).apply { setPadding(dp(12), 0, dp(12), dp(12)) }
            labels.addView(logo, FrameLayout.LayoutParams(-1, dp(46), Gravity.BOTTOM))
            labels.addView(name, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            layer.addView(labels, FrameLayout.LayoutParams(wide * 3 / 5, -2, Gravity.BOTTOM or Gravity.START))
            // Above the poster art, below the watched badge and progress bar.
            host.addView(layer, 1, FrameLayout.LayoutParams(-1, -1))
            image(art, thumbnail(backdropFor(item), wide = true))
            if (logoFor(item).isNotBlank()) image(logo, logoFor(item)) { loaded -> if (loaded) { logo.visibility = View.VISIBLE; name.visibility = View.INVISIBLE } }
        }
        (tile.getTag(R.id.pov_expand_anim) as? ValueAnimator)?.cancel()
        val params = tile.layoutParams ?: return
        val from = params.width.takeIf { it > 0 } ?: poster
        val to = if (open) wide else poster
        val shown: View = layer
        if (!EXPAND_ANIMATED || sideHeld) {
            // The wide card stays put on the left: the focused title takes it at once and its picture fades in, while
            // the posters slide along beside it ([slideShelf]). No widening, so no row re-layout every frame.
            params.width = base + (if (open) wide - poster else 0); tile.layoutParams = params
            if (host !== tile) {
                host.layoutParams = host.layoutParams.apply { width = if (open) wide else poster }
                // Top 10: the rank number is drawn up to the poster's left edge, so it moves out with the wide card.
                (0 until tile.childCount).map(tile::getChildAt).filterIsInstance<RankNumberView>().forEach {
                    it.posterInset = (if (open) wide else poster) - dp(16).toFloat(); it.invalidate()
                }
            }
            shown.animate().cancel()
            if (open && !sideHeld) shown.animate().alpha(1f).setDuration(140).start() else shown.alpha = if (open) 1f else 0f
            return
        }
        // The part that widens: the whole card, or (Top 10) its poster, whose rank number moves out with it.
        val widthFrom = if (host === tile) from else host.layoutParams.width.takeIf { it > 0 } ?: poster
        val numbers = if (host === tile) emptyList() else (0 until tile.childCount).map(tile::getChildAt).filterIsInstance<RankNumberView>()
        tile.setTag(R.id.pov_expand_anim, ValueAnimator.ofInt(widthFrom, to).apply {
            duration = ROW_GLIDE_MS; interpolator = android.view.animation.DecelerateInterpolator(1.6f)
            addUpdateListener {
                val width = it.animatedValue as Int
                params.width = if (host === tile) width else base + (width - poster); tile.layoutParams = params
                if (host !== tile) {
                    host.layoutParams = host.layoutParams.apply { this.width = width }
                    numbers.forEach { number -> number.posterInset = width - dp(16).toFloat(); number.invalidate() }
                }
                shown.alpha = ((width - poster).toFloat() / (wide - poster)).coerceIn(0f, 1f)
            }
            start()
        })
    }

    /** MDBList answers per title (kept 6 h like the IMDb scores): the free key allows about 1,000 requests a day. */
    private val mdbRatings = LruCache<String, TimedDetails<List<dev.pov.tv.data.MdbListRatings.Rating>>>(150)

    /**
     * The Home feature's rating badges. With an MDBList key: IMDb, TMDB, Trakt, Letterboxd, Rotten Tomatoes (critics
     * and audience) and Metacritic; without one, IMDb alone (the live IMDb score, the catalog's until it arrives).
     * Nothing is asked until the feature has rested on the title for a moment, so scrolling past sends no requests.
     */
    private fun heroRatings(container: LinearLayout, item: MediaItemData) {
        container.setTag(R.id.pov_tile_item, item.imdbId)
        animeFeatures[item.imdbId]?.let { title ->
            clearBadges(container)
            title.score.toDoubleOrNull()?.let { container.addView(ratingBadge(dev.pov.tv.data.MdbListRatings.Rating("kitsu", it)), 0, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) }) }
            container.visibility = if (container.childCount > 0) View.VISIBLE else View.INVISIBLE
            return
        }
        // On a details page the chips already show IMDb (with votes): only MDBList's other scores, and no empty line.
        val details = container.getTag(R.id.pov_details_ratings) == true
        // With a key the line keeps its room while loading (nothing below jumps); without one, details have no line.
        val hasKey = !publicPreview && ::store.isInitialized && store.get(dev.pov.tv.data.MdbListRatings.KEY).isNotBlank()
        fun render(all: List<dev.pov.tv.data.MdbListRatings.Rating>) {
            val ratings = if (details) all.filter { it.source != "imdb" } else all
            clearBadges(container)
            ratings.forEachIndexed { index, rating -> container.addView(ratingBadge(rating), index, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(10) }) }
            val other = container.childCount > ratings.size
            container.visibility = if (ratings.isNotEmpty() || other) View.VISIBLE else if (details && !hasKey) View.GONE else View.INVISIBLE
            if (details) (container.parent as? View)?.visibility = container.visibility
        }
        fun imdbOnly() = ((imdbTitleScores.get(item.imdbId).fresh()?.rating) ?: item.rating.trim().toDoubleOrNull())
            ?.takeIf { it > 0 }?.let { listOf(dev.pov.tv.data.MdbListRatings.Rating("imdb", it)) }.orEmpty()
        fun still() = !isDestroyed && container.getTag(R.id.pov_tile_item) == item.imdbId && container.isAttachedToWindow
        val known = item.imdbId.matches(imdbIdPattern) && !publicPreview
        val key = if (publicPreview || !::store.isInitialized) "" else store.get(dev.pov.tv.data.MdbListRatings.KEY)
        if (known && key.isNotBlank()) {
            mdbRatings.get(item.imdbId).fresh()?.let { render(it.ifEmpty { imdbOnly() }); return }
            render(imdbOnly())
            container.postDelayed({
                if (!still()) return@postDelayed
                imdbWorker.execute {
                    val found = runCatching { dev.pov.tv.data.MdbListRatings().title(key, item.type, item.imdbId) }.getOrNull()
                    runOnUiThread {
                        if (found == null || isDestroyed) return@runOnUiThread
                        mdbRatings.put(item.imdbId, TimedDetails(found))
                        if (still()) render(found.ifEmpty { imdbOnly() })
                    }
                }
            }, 400)
            return
        }
        render(imdbOnly())
        if (details) return
        if (known && imdbTitleScores.get(item.imdbId).fresh() == null) container.postDelayed({
            if (!still()) return@postDelayed
            imdbWorker.execute {
                val score = ImdbRatings().title(item.imdbId)
                runOnUiThread {
                    if (score == null || isDestroyed) return@runOnUiThread
                    imdbTitleScores.put(item.imdbId, TimedDetails(score))
                    if (still()) render(imdbOnly())
                }
            }
        }, 400)
    }

    /** Removes the rating badges from [line], keeping anything else on it (the short feature's year · genres). */
    private fun clearBadges(line: LinearLayout) {
        (0 until line.childCount).map(line::getChildAt).filter { it.tag == RATING_BADGE }.forEach(line::removeView)
    }

    /** One rating as its source's badge and the score: IMDb 8.1 · TMDB 78% · trakt 82% · ●●● 3.9 · 🍅 91% · 🍿 85% · MC 74. */
    private fun ratingBadge(rating: dev.pov.tv.data.MdbListRatings.Rating): View {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; tag = RATING_BADGE }
        val value = rating.value
        val one = String.format(java.util.Locale.ENGLISH, "%.1f", value)
        val percent = "${value.roundToInt()}%"
        fun label(text: String, fill: Int, ink: Int) = text(text, 10, ink, true).apply {
            background = rounded(fill, 3); setPadding(dp(5), dp(2), dp(5), dp(2)); includeFontPadding = false
        }
        fun score(text: String) = row.addView(text(text, 12, Color.WHITE, true).apply { includeFontPadding = false }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(5) })
        // The services' own logos, sized so none looks bigger or smaller than the others (user's pick on the TV 2026-11-28):
        // the IMDb box and TMDB's stacked logo 18 dp, the rest the ratings line's full 20 dp, wide ones no more than 26 dp
        // across (IMDb up to 40). Centred on the line.
        fun logo(drawable: Int, heightDp: Int = 20, maxWidthDp: Int = 26) = row.addView(ImageView(this).apply {
            setImageResource(drawable); adjustViewBounds = true; maxWidth = dp(maxWidthDp); scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(-2, dp(heightDp)).apply { gravity = Gravity.CENTER_VERTICAL })
        val name: String
        when (rating.source) {
            "imdb" -> { name = "IMDb"; logo(R.drawable.pov_rating_imdb, 18, maxWidthDp = 40); score(one) }
            "tmdb" -> { name = "TMDB"; logo(R.drawable.pov_rating_tmdb, 18); score(percent) }
            "trakt" -> { name = "Trakt"; logo(R.drawable.pov_rating_trakt); score(percent) }
            "letterboxd" -> { name = "Letterboxd"; logo(R.drawable.pov_rating_letterboxd); score(one) }
            // Rotten Tomatoes' own rules: Fresh from 60%, Certified Fresh when it says so (and at least 70%), else Rotten.
            "tomatoes" -> {
                name = if (rating.certified && value >= 70) "Rotten Tomatoes, Certified Fresh" else "Rotten Tomatoes"
                logo(when { rating.certified && value >= 70 -> R.drawable.pov_rating_rt_certified; value >= 60 -> R.drawable.pov_rating_rt_fresh
                    else -> R.drawable.pov_rating_rt_rotten })
                score(percent)
            }
            "kitsu" -> { name = "Kitsu"; row.addView(label("Kitsu", 0xFFF75239.toInt(), Color.WHITE)); score(percent) }
            // Audience: Hot from 60%, Verified Hot when Rotten Tomatoes says so (and at least 80%), else the spilled bucket.
            "popcorn" -> {
                name = "Rotten Tomatoes audience"
                logo(when { rating.certified && value >= 80 -> R.drawable.pov_rating_popcorn_hot; value >= 60 -> R.drawable.pov_rating_popcorn
                    else -> R.drawable.pov_rating_popcorn_stale })
                score(percent)
            }
            else -> {
                name = "Metacritic"
                val color = when { value >= 61 -> 0xFF66CC33.toInt(); value >= 40 -> 0xFFFFCC33.toInt(); else -> 0xFFFF3333.toInt() }
                row.addView(label("MC", 0xFF2B2B2B.toInt(), Color.WHITE))
                row.addView(label("${value.roundToInt()}", color, if (value >= 40 && value < 61) Color.BLACK else Color.WHITE), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(3) })
            }
        }
        row.contentDescription = "$name ${if (rating.source == "imdb" || rating.source == "letterboxd") one else percent}"
        return row
    }

    private val listGlides = java.util.WeakHashMap<ViewGroup, SlidingFocusPill>()
    /** The gliding outline of the sideways poster row holding [tile] (Home and catalog rows), or null outside one. */
    private fun posterGlide(tile: View, radius: Int = theme.layout.cornerRadiusDp, scale: Float = theme.layout.focusScale,
                            part: ((View) -> View?)? = null): SlidingFocusPill? {
        val row = tile.parent as? ViewGroup ?: return null
        if (row.parent !is HorizontalScrollView) return null
        return listGlides.getOrPut(row) {
            row.clipChildren = false; row.clipToPadding = false
            SlidingFocusPill(row, fill = Color.WHITE, radius = dp(radius).toFloat(), fadeText = false,
                ring = maxOf(2f, dp(1) * 1.5f), scale = scale, part = part)
        }
    }
    /** The gliding highlight of the list holding [row] (episodes), created the first time one of its rows takes focus. */
    private fun listGlide(row: View): SlidingFocusPill? {
        val list = row.parent as? ViewGroup ?: return null
        return listGlides.getOrPut(list) { SlidingFocusPill(list, fill = withAlpha(Color.WHITE, 40), radius = dp(6).toFloat(), fadeText = false) }
    }

    /** One hold-OK menu for a title anywhere (rows, search, anime): [open] is what a normal press does. */
    private fun titleMenu(item: MediaItemData, open: () -> Unit) {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        val saved = savedFor(item)?.identity
        val playable = item.imdbId.matches(Regex("tt\\d+"))
        when {
            playable && item.type == "movie" -> {
                val target = saved ?: PlaybackIdentity(item.imdbId, item.type, item.title)
                options += getString(R.string.t_play) to { startOverFor = null; navigate { showSources(target) } }
                options += getString(R.string.t_streams) to { startOverFor = null; navigate { showSources(target, manual = true) } }
                if (hasResumePoint(target)) options += startOverOption(target)
            }
            playable && saved != null && saved.type == "series" -> {
                val number = "S${saved.season} E${saved.episode}"
                options += getString(R.string.t_play_x, number) to { startOverFor = null; navigate { showSources(saved) } }
                options += getString(R.string.t_streams_x, number) to { startOverFor = null; navigate { showSources(saved, manual = true) } }
                if (hasResumePoint(saved)) options += startOverOption(saved)
            }
        }
        options += getString(R.string.t_more_info) to open
        val tracker = weTrakrClient()
        if (playable && item.type == "movie" && tracker.connected()) {
            val identity = PlaybackIdentity(item.imdbId, item.type, item.title)
            options += getString(R.string.t_mark_as_watched) to { load(generation, { tracker.markWatched(identity); mirrorHistory { it.markWatched(identity) } }) { markedWatched(identity); toast(getString(R.string.t_x_marked_watched, item.title)) } }
        }
        holdMenu(item.title, options)
    }

    /** One hold-OK menu for an episode: play, pick a stream by hand, mark watched. */
    private fun episodeMenu(identity: PlaybackIdentity, number: String) {
        val tracker = weTrakrClient()
        val options = mutableListOf<Pair<String, () -> Unit>>(
            getString(R.string.t_play) to { startOverFor = null; navigate { showSources(identity) } },
            getString(R.string.t_streams) to { startOverFor = null; navigate { showSources(identity, manual = true) } })
        if (hasResumePoint(identity)) options += startOverOption(identity)
        if (tracker.connected()) options += getString(R.string.t_mark_as_watched) to {
            load(generation, { tracker.markWatched(identity); mirrorHistory { it.markWatched(identity) } }) { markedWatched(identity); toast(getString(R.string.t_episode_marked_watched)) }
        }
        holdMenu("${identity.title} · $number", options)
    }

    private fun holdMenu(title: String, options: List<Pair<String, () -> Unit>>) { HoldMenu.show(this, title, options) }

    /** A poster from the chosen poster service (Settings → Home → Poster service), else (or when it has none) [usual]. */
    private fun posterImage(view: ImageView, imdbId: String, type: String, usual: String, feature: Boolean = false) {
        val service = if (publicPreview) null else PosterServices.url(imdbId, type)
        if (service == null) { image(view, usual, feature = feature); return }
        image(view, service, feature = feature) { ok -> if (!ok && view.tag == service && usual.startsWith("https://")) image(view, usual, feature = feature) }
    }

    /** [cleanLogo]: a channel logo, whose flat white or black square is made see-through ([LogoCleanup]). */
    private fun image(view: ImageView, address: String, keep: Boolean = false, feature: Boolean = false, cleanLogo: Boolean = false, loaded: ((Boolean) -> Unit)? = null) {
        if (!address.startsWith("https://") && !address.startsWith("http://")) { loaded?.invoke(false); return }
        val backdrop = flix && view === backdropArt
        // The backdrop is never blanked: the current picture stays until the next one is ready.
        if (view.tag != address && !keep && !backdrop) view.setImageDrawable(null)
        view.tag = address
        // Home's corner backdrop only needs soft edges; full-screen (details) art needs heavier shading under its text.
        val corner = backdrop && heroBackdrop.layoutParams.width > 0
        val key = if (corner) "backdrop-corner:$address" else if (backdrop) "backdrop:$address" else if (cleanLogo) "logo:$address" else address
        fun show(bitmap: Bitmap) {
            val previous = (view.drawable as? android.graphics.drawable.TransitionDrawable)?.let { it.getDrawable(it.numberOfLayers - 1) } ?: view.drawable
            if (backdrop && feature && previous != null) {
                // Home's backdrop: the old picture fades out while the new one fades in, quickly.
                val fade = android.graphics.drawable.TransitionDrawable(arrayOf(previous, android.graphics.drawable.BitmapDrawable(resources, bitmap)))
                    .apply { isCrossFadeEnabled = true }
                view.setImageDrawable(fade)
                fade.startTransition(BACKDROP_FADE_MS)
            } else view.setImageBitmap(bitmap)
            if (backdrop) {
                view.setTag(R.id.pov_backdrop_key, key)
                // The details art fades up from the dimmed Home version instead of switching at once.
                if (view.alpha < 1f) view.animate().alpha(1f).setDuration(300).setInterpolator(EASE_OUT).start() else view.alpha = 1f
            }
        }
        // Cards (not the backdrop or feature art) load only near the screen and are dropped far from it ([ArtworkTrimmer]).
        val managed = !backdrop && !feature
        fun start() {
            // A card decodes at its own size (a large poster card is ~300 px, not the 500-800 px file), keyed by that size.
            val slotWidth = view.width.takeIf { it > 0 } ?: view.layoutParams?.width?.takeIf { it > 0 }
            val slotHeight = view.height.takeIf { it > 0 } ?: view.layoutParams?.height?.takeIf { it > 0 } ?: 0
            val exact = managed && slotWidth != null && slotWidth < dp(350)
            val cacheKey = if (exact) "$key|${slotWidth}x$slotHeight" else key
            fun wanted() = !isDestroyed && view.tag == address && (!managed || artworkTrimmer.wanted(view))
            bitmapCache.get(cacheKey)?.let { show(it); loaded?.invoke(true); return }
            // Home's corner art has lighter shading than a details page needs; dim it until the right version is ready.
            if (backdrop && !corner && (view.getTag(R.id.pov_backdrop_key) as? String)?.startsWith("backdrop-corner:") == true) view.alpha = 0.4f
            // Decode only as large as the slot: cards at their size, feature art ~360dp, the backdrop at 1280px.
            val target = when { backdrop -> BACKDROP_WIDTH; exact -> slotWidth!!; feature || view.width >= dp(350) -> dp(360); else -> dp(200) }
            val load = Runnable {
                try {
                    if (view.tag != address) return@Runnable
                    bitmapCache.get(cacheKey)?.let { cached -> runOnUiThread { if (wanted()) { show(cached); loaded?.invoke(true) } }; return@Runnable }
                    // A logo keeps its whole shape (no cover crop), then loses its flat background.
                    val bitmap = fetchBitmap(address, target, if (exact && !cleanLogo) slotHeight else 0)
                        ?.takeUnless { cleanLogo && LogoCleanup.blank(it) }
                        ?.let { if (backdrop) shadedBackdrop(it, corner) else if (cleanLogo) LogoCleanup.clean(it) else it }
                    if (bitmap != null) { bitmapCache.put(cacheKey, bitmap); runOnUiThread { if (wanted()) { show(bitmap); loaded?.invoke(true) } } }
                    else if (loaded != null) runOnUiThread { if (wanted()) loaded(false) }
                } catch (_: Exception) {
                    /* The title remains usable when artwork is unavailable. */
                    if (loaded != null) runOnUiThread { if (wanted()) loaded(false) }
                }
            }
            if (feature || backdrop) featureImages.execute(load) else images.execute(ImageTask(generation, imageOrder++, load))
        }
        if (managed) artworkTrimmer.track(view, Runnable { start() }) else start()
    }

    /** [coverHeight] > 0: scale to exactly cover a [targetWidth] × [coverHeight] card (center-crop) instead of halving steps. */
    private fun fetchBitmap(address: String, targetWidth: Int, coverHeight: Int = 0): Bitmap? {
        val bytes = ArtworkClient.bytes(address)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetWidth && (coverHeight <= 0 || bounds.outHeight / (sample * 2) >= coverHeight)) sample *= 2
        // Opaque photos decode at 16 bits per pixel: half the memory and half the texture upload of a card.
        // (Hardware bitmaps would avoid the upload, but this TV's GPU cannot draw them inside rounded clips.)
        var bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample; if (bounds.outMimeType == "image/jpeg") inPreferredConfig = Bitmap.Config.RGB_565
        })
        if (bitmap != null && coverHeight > 0) {
            // Halving steps leave a 500-800 px poster whole for a ~300 px card: scale to the card (3-6x less memory).
            val scale = maxOf(targetWidth.toFloat() / bitmap.width, coverHeight.toFloat() / bitmap.height)
            if (scale < 0.87f) {
                val scaled = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1), (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
                if (scaled !== bitmap) { bitmap.recycle(); bitmap = scaled }
            }
        }
        // PNG/WebP posters (poster services) without transparency: 16 bits per pixel too, half their memory.
        if (bitmap != null && bitmap.config == Bitmap.Config.ARGB_8888 && !bitmap.hasAlpha()) {
            bitmap.copy(Bitmap.Config.RGB_565, false)?.let { bitmap.recycle(); bitmap = it }
        }
        // Starts the texture upload on a render worker so the first draw does not stall a scroll frame.
        bitmap?.prepareToDraw()
        return bitmap
    }

    /** Bakes the flix backdrop's left and bottom shading into the artwork: one full-screen layer instead of three. */
    private fun shadedBackdrop(source: Bitmap, corner: Boolean = false): Bitmap {
        val width = BACKDROP_WIDTH; val height = BACKDROP_WIDTH * 9 / 16
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        canvas.drawColor(bg)
        val scale = maxOf(width.toFloat() / source.width, height.toFloat() / source.height)
        val drawnWidth = source.width * scale; val drawnHeight = source.height * scale
        canvas.drawBitmap(source, null, android.graphics.RectF((width - drawnWidth) / 2, (height - drawnHeight) / 2,
            (width + drawnWidth) / 2, (height + drawnHeight) / 2), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        val shade = android.graphics.Paint()
        // The phone banner has its copy below it, so only its foot fades into the page.
        if (DeviceLayout.tv) shade.shader = android.graphics.LinearGradient(0f, 0f, width.toFloat(), 0f,
            if (corner) intArrayOf(bg, withAlpha(bg, 120), withAlpha(bg, 0), withAlpha(bg, 0), withAlpha(bg, 0))
            else intArrayOf(withAlpha(bg, 250), withAlpha(bg, 170), withAlpha(bg, 0), withAlpha(bg, 0)), null, android.graphics.Shader.TileMode.CLAMP)
        if (DeviceLayout.tv) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shade)
        shade.shader = android.graphics.LinearGradient(0f, height.toFloat(), 0f, 0f,
            if (corner) intArrayOf(bg, withAlpha(bg, 70), withAlpha(bg, 0), withAlpha(bg, 0))
            else if (DeviceLayout.phone) intArrayOf(bg, withAlpha(bg, 150), withAlpha(bg, 0), withAlpha(bg, 0))
            else intArrayOf(bg, withAlpha(bg, 215), withAlpha(bg, 0)), null, android.graphics.Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shade)
        source.recycle()
        return out.copy(Bitmap.Config.HARDWARE, false)?.also { out.recycle() } ?: out
    }

    /** Thumbnails come from the image service's small renditions (480 px) instead of 1920 px originals. */
    /**
     * Card artwork at the size a card needs. Catalog add-ons (AIOMetadata and others) often link full-size images, so
     * hosts with smaller versions are asked for those: TMDB (780 px wide cards, 500 px posters; never upsized),
     * Metahub's small size. Images from other hosts, e.g. rating posters, stay as they are.
     */
    /** Settings → Home → Poster quality: "fast" (smaller pictures, quicker), "" standard, "sharp" (bigger). */
    @Volatile private var posterQuality = ""
    private fun loadPosterQuality() { posterQuality = store.get(POSTER_QUALITY).takeIf { it in setOf("fast", "sharp") }.orEmpty() }
    private fun posterQualityLabel() = when (posterQuality) {
        "fast" -> getString(R.string.pq_fast); "sharp" -> getString(R.string.pq_sharp); else -> getString(R.string.pq_standard)
    }
    private fun choosePosterQuality() {
        val choices = listOf("fast" to getString(R.string.pq_fast_detail), "" to getString(R.string.pq_standard_detail), "sharp" to getString(R.string.pq_sharp_detail))
        AlertDialog.Builder(this).setTitle(getString(R.string.pq_title))
            .setSingleChoiceItems(choices.map { it.second }.toTypedArray(), choices.indexOfFirst { it.first == posterQuality }.coerceAtLeast(0)) { dialog, index ->
                dialog.dismiss()
                if (choices[index].first.isEmpty()) store.remove(POSTER_QUALITY) else store.put(POSTER_QUALITY, choices[index].first)
                loadPosterQuality(); retainedHome = null; refreshSettings()
            }.setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun thumbnail(address: String, wide: Boolean = true): String = when {
        address.startsWith("https://images.metahub.space/") ->
            address.replace(Regex("/(background|poster|logo)/(small|medium|large)/"), "/$1/${if (posterQuality == "sharp") "medium" else "small"}/")
        address.startsWith("https://image.tmdb.org/t/p/") -> {
            val size = address.removePrefix("https://image.tmdb.org/t/p/").substringBefore('/')
            val width = if (size == "original") Int.MAX_VALUE else size.removePrefix("w").toIntOrNull()
            val target = when (posterQuality) {
                "fast" -> if (wide) 300 else 185
                "sharp" -> if (wide) 1280 else 780
                else -> if (wide) 780 else 500
            }
            if (width != null && (width > target || (posterQuality == "sharp" && width < target))) address.replaceFirst("/t/p/$size/", "/t/p/w$target/") else address
        }
        else -> address
    }

    /** Warms the cache so the next rotating feature appears without a wait. */
    private fun prefetch(address: String, backdrop: Boolean = false) {
        val corner = backdrop && flix && heroBackdrop.layoutParams.width > 0
        val key = if (corner) "backdrop-corner:$address" else if (backdrop && flix) "backdrop:$address" else address
        if (!address.startsWith("https://") || bitmapCache.get(key) != null) return
        featureImages.execute {
            try {
                val shaded = backdrop && flix
                fetchBitmap(address, if (backdrop) BACKDROP_WIDTH else dp(360))?.let { bitmapCache.put(key, if (shaded) shadedBackdrop(it, corner) else it) }
            }
            catch (_: Exception) { }
        }
    }

    /** True when [view] is one of the settings under the Settings section cards. */
    private fun inSettingsContent(view: View?): Boolean {
        val content = settingsContent ?: return false
        var current: android.view.ViewParent? = view?.parent
        while (current != null) { if (current === content) return true; current = current.parent }
        return false
    }

    /** The sideways shelf (row of cards) holding [view], or null outside one. */
    private fun shelfOf(view: View?): ViewGroup? {
        var parent = view?.parent
        while (parent is View && parent !== body) {
            if (parent is CullingLinearLayout && parent.orientation == LinearLayout.HORIZONTAL) return parent
            parent = parent.parent
        }
        return null
    }

    /** True when [view] is (inside) the last focusable item of a sideways row such as a Home shelf. */
    private fun atRowEnd(view: View?): Boolean {
        // Only within the page, and only a sideways shelf: walking past the page found the app's outer layout and
        // swallowed Right on pages such as Debrid services.
        var child = view ?: return false
        var parent = child.parent
        while (parent is View && parent !== body && !(parent is CullingLinearLayout && parent.orientation == LinearLayout.HORIZONTAL)) {
            child = parent; parent = parent.parent
        }
        // The page itself is a vertical CullingLinearLayout: only a horizontal one is a shelf.
        val row = (parent as? CullingLinearLayout)?.takeIf { it.orientation == LinearLayout.HORIZONTAL } ?: return false
        val last = (row.childCount - 1 downTo 0).firstOrNull { index -> row.getChildAt(index).let { it.isShown && (it.isFocusable || it.hasFocusable()) } }
        return last != null && row.indexOfChild(child) == last
    }

    private fun horizontalRow(host: LinearLayout = body): LinearLayout {
        val scroller = TvHorizontalScrollView(this) { !(flix && isHome) }.apply { isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; isFocusable = false; isFocusableInTouchMode = false; descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS }
        val row = CullingLinearLayout(this, resources.displayMetrics.widthPixels / 2).apply { setPadding(dp(3), dp(4), dp(10), dp(4)); clipChildren = false; clipToPadding = false }
        scroller.setOnScrollChangeListener { _, _, _, _, _ -> row.invalidate() }
        // Titles scrolled past slide out at the content edge instead of beneath the menu.
        // The focused card zooms by focusScale and its outline is drawn around that: the row leaves room for both on
        // every side (a large poster grows ~10 dp each way), else the scroller's clip cut the outline's top and left.
        // Negative margins give the room back, so rows sit exactly where they did.
        val zoom = (theme.layout.focusScale - 1f).coerceAtLeast(0f) / 2f
        val padX = if (flix) maxOf(dp(9), (dp(maxOf(theme.layout.cardWidthDp, RESUME_CARD_WIDTH)) * zoom).toInt() + dp(3)) else 0
        val padY = if (flix) maxOf(dp(7), (dp(theme.layout.cardHeightDp) * zoom).toInt() + dp(3)) else 0
        // Home shelves end in room as wide as the screen, so even the last title (and See all) scrolls to the left
        // like every other instead of the focus drifting to the right edge.
        val padEnd = if (flix && isHome && DeviceLayout.tv && ThemeSpec.posterSize.isNotEmpty()) resources.displayMetrics.widthPixels else dp(10)
        if (flix) { scroller.clipChildren = true; scroller.clipToPadding = true; row.setPadding(padX, padY, padEnd, padY) }
        scroller.addView(row); host.addView(scroller, margin(-1, -2).apply { if (flix) { leftMargin = -padX; topMargin = -(padY - dp(7)); bottomMargin = -(padY - dp(7)) } }); return row
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    /** Phone tab strip: equal-width buttons across the full width. */
    private fun phoneTabs(tabs: List<Pair<String, () -> Unit>>) {
        val row = LinearLayout(this)
        tabs.forEachIndexed { index, (label, action) ->
            row.addView(button(label) { action() }.apply { gravity = Gravity.CENTER; maxLines = 1 },
                LinearLayout.LayoutParams(0, dp(40), 1f).apply { if (index < tabs.lastIndex) rightMargin = dp(8) })
        }
        body.addView(row, margin(-1, -2, bottom = 4))
    }
    private fun text(value: String, size: Int, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value; setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(size).toFloat()); setTextColor(color)
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL); includeFontPadding = false
    }
    private fun button(label: String, action: () -> Unit): TextView = text(label, 13, ink, true).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(5), dp(14), dp(5)); background = rounded(panel, CHIP_RADIUS)
        isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; contentDescription = label; tag = "action:$label"
        if (flix) {
            // Translucent until focused, then solid white with dark text.
            background = rounded(withAlpha(0xFF6D6D6E.toInt(), 150), CHIP_RADIUS)
            setOnFocusChangeListener { view, focus ->
                view.background = rounded(if (focus) Color.WHITE else withAlpha(0xFF6D6D6E.toInt(), 150), CHIP_RADIUS)
                setTextColor(if (focus) Color.BLACK else ink)
                view.animate().scaleX(if (focus) 1.05f else 1f).scaleY(if (focus) 1.05f else 1f).setDuration(120).start()
            }
            setOnClickListener { action() }
            pressable(CHIP_RADIUS)
            return@apply
        }
        setOnFocusChangeListener { view, focus ->
            view.background = rounded(if (focus) accent else panel, CHIP_RADIUS)
            view.foreground = if (focus) FocusRingDrawable(accent, dp(CHIP_RADIUS).toFloat(), true, dp(1).toFloat()) else null
            setTextColor(if (focus) Color.rgb(4, 15, 24) else ink)
        }
        setOnClickListener { action() }
    }
    private fun primaryButton(label: String, action: () -> Unit): TextView = text(label, 15, theme.palette.buttonText, true).apply {
        tag = "primary:$label"
        gravity = Gravity.CENTER; isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
        if (flix) {
            background = rounded(withAlpha(Color.WHITE, 225), CHIP_RADIUS)
            setOnFocusChangeListener { view, focused ->
                view.background = rounded(if (focused) Color.WHITE else withAlpha(Color.WHITE, 225), CHIP_RADIUS)
                view.foreground = if (focused) FocusRingDrawable(Color.WHITE, dp(CHIP_RADIUS).toFloat(), true, dp(1).toFloat()) else null
                view.animate().scaleX(if (focused) 1.06f else 1f).scaleY(if (focused) 1.06f else 1f).setDuration(120).start()
            }
            setOnClickListener { action() }
            pressable(CHIP_RADIUS)
            return@apply
        }
        background = rounded(theme.palette.primaryButton, CHIP_RADIUS)
        setOnFocusChangeListener { view, focused ->
            view.foreground = if (focused) FocusRingDrawable(accent,
                dp(CHIP_RADIUS).toFloat(), true, dp(1).toFloat()) else null
        }
        setOnClickListener { action() }
    }
    /** A sharp 2dp white outline: Flix's focus mark where a soft glow or zoom would blur text and video. */
    private fun crispOutline(radius: Int) = GradientDrawable().apply { setColor(Color.TRANSPARENT); cornerRadius = dp(radius).toFloat(); setStroke(dp(2), Color.WHITE) }
    private fun rounded(color: Int, radius: Int, stroke: Int = Color.TRANSPARENT) = GradientDrawable().apply { shape = GradientDrawable.RECTANGLE; setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke != Color.TRANSPARENT) setStroke(dp(2), stroke) }
    private fun withAlpha(color: Int, alpha: Int) = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
    private fun margin(width: Int, height: Int, top: Int = 0, bottom: Int = 0, right: Int = 0) = LinearLayout.LayoutParams(if (width < 0) width else dp(width), if (height < 0) height else dp(height)).apply { setMargins(0, dp(top), dp(right), dp(bottom)) }
    private fun dp(value: Int) = (value * resources.displayMetrics.widthPixels / DeviceLayout.canvasWidth.toFloat()).roundToInt()
    private var notice: TextView? = null
    private val hideNotice = Runnable { notice?.animate()?.alpha(0f)?.translationY(dp(12).toFloat())?.setDuration(220)?.withEndAction { notice?.visibility = View.GONE }?.start() }
    /** A short in-app notice styled like the app's dialogs, instead of the system toast. */
    private fun toast(message: String) {
        if (!::shellRoot.isInitialized || isDestroyed) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); return }
        val view = notice?.takeIf { it.parent === shellRoot } ?: text("", 14, Color.WHITE, true).apply {
            gravity = Gravity.CENTER; setPadding(dp(18), dp(11), dp(18), dp(11)); maxLines = 3; elevation = dp(6).toFloat()
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xF22A2A30.toInt(), 0xF217171A.toInt())).apply {
                cornerRadius = dp(12).toFloat(); setStroke(dp(1), 0x2EFFFFFF)
            }
            shellRoot.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(if (DeviceLayout.phone) BOTTOM_BAR_HEIGHT + 16 else 28) })
            notice = this
        }
        view.text = message; view.bringToFront(); view.visibility = View.VISIBLE
        view.alpha = 0f; view.translationY = dp(12).toFloat()
        view.animate().alpha(1f).translationY(0f).setDuration(200).start()
        view.removeCallbacks(hideNotice); view.postDelayed(hideNotice, 3_500)
    }
    /**
     * A long synopsis in its own capped, scrollable area: a plain dialog message would grow past the screen
     * and squeeze the Close button into a second scrolling strip.
     */
    private fun synopsisDialog(title: String, synopsis: String) {
        val density = resources.displayMetrics.density
        val body = TextView(this).apply {
            text = synopsis; textSize = 16f; setTextColor(0xFFE6E6E6.toInt()); setLineSpacing(0f, 1.15f)
            setPadding((24 * density).toInt(), (4 * density).toInt(), (24 * density).toInt(), (8 * density).toInt())
        }
        val cap = (resources.displayMetrics.heightPixels * 0.6f).roundToInt()
        // Never taller than 60% of the screen. Focusable so the remote's Up/Down scrolls the text.
        val scroll = object : ScrollView(this) {
            override fun onMeasure(widthSpec: Int, heightSpec: Int) =
                super.onMeasure(widthSpec, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST))
        }.apply { isFocusable = true; addView(body) }
        AlertDialog.Builder(this).setTitle(title).setView(scroll).setPositiveButton(getString(R.string.t_close), null).show()
    }

    /**
     * An episode whose listed air date is still ahead: whole seasons often come out at once while the listing keeps
     * weekly dates, so the viewer may look for links anyway.
     */
    private fun searchUnreleased(search: () -> Unit) {
        AlertDialog.Builder(this).setTitle(getString(R.string.t_not_released_yet))
            .setMessage(getString(R.string.t_search_unreleased_message))
            .setPositiveButton(getString(R.string.t_search_anyway)) { _, _ -> search() }
            .setNegativeButton(getString(R.string.t_cancel), null).show()
    }

    private fun confirm(message: String, action: () -> Unit)
 { AlertDialog.Builder(this).setMessage(message).setPositiveButton(getString(R.string.t_continue)) { _, _ -> action() }.setNegativeButton(getString(R.string.t_cancel), null).show() }
}

/**
 * A scroll area that never grows past [maxHeight], nor past what the on-screen keyboard leaves free, so a dialog's
 * title and buttons stay in view above a long form and above the keyboard.
 */
private class CappedScroll(context: android.content.Context, private val maxHeight: Int, private val reserve: Int = 0,
                           /** Shrink to what the on-screen keyboard leaves free (phones); off, only [maxHeight] applies. */
                           private val followKeyboard: Boolean = true) : android.widget.ScrollView(context) {
    private val frame = android.graphics.Rect()
    private var lastVisible = 0
    /** Room the dialog's title and button row need besides this form. */
    private val chrome = (190 * resources.displayMetrics.density).toInt()
    private val minimum = (90 * resources.displayMetrics.density).toInt()
    // The keyboard opening or closing changes the free space: measure again.
    private val watcher = android.view.ViewTreeObserver.OnGlobalLayoutListener {
        getWindowVisibleDisplayFrame(frame)
        if (frame.height() != lastVisible) { lastVisible = frame.height(); requestLayout() }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); viewTreeObserver.addOnGlobalLayoutListener(watcher) }
    override fun onDetachedFromWindow() { viewTreeObserver.removeOnGlobalLayoutListener(watcher); super.onDetachedFromWindow() }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        getWindowVisibleDisplayFrame(frame)
        val free = if (followKeyboard && frame.height() > 0) frame.height() - chrome - reserve else maxHeight
        super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(minOf(maxHeight, free).coerceAtLeast(minimum), View.MeasureSpec.AT_MOST))
    }
}
