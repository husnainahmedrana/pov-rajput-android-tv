package dev.pov.tv.data

/**
 * A watch-tracking service: WeTrakr or Simkl. One is chosen in Settings and supplies Home's Continue Watching,
 * watchlists and Up Next, receives scrobbles, and is the target of watchlist and watched actions.
 */
interface Tracker {
    val name: String
    /** Personal and liked lists. Simkl has no list API yet, so its screens hide them. */
    val supportsLists: Boolean get() = true

    /** Signed in, whether tracking is switched on or off. */
    fun signedIn(): Boolean
    /** Signed in and switched on: only then are rows, badges, scrobbles and list actions used. */
    fun connected(): Boolean = signedIn() && enabled()
    /** Off keeps the sign-in but stops everything the service does in the app. */
    fun enabled(): Boolean
    fun setEnabled(on: Boolean)
    /** Changes whenever the linked account changes, so cached rows and queued scrobbles never cross accounts. */
    fun accountRevision(): String
    fun disconnect()
    fun startDeviceAuth(): DeviceAuth
    fun pollDeviceAuth(auth: DeviceAuth): Boolean
    fun cancelDeviceAuth(auth: DeviceAuth? = null)

    fun scrobblingEnabled(): Boolean
    fun scrobbleRevision(): String
    fun setScrobblingEnabled(enabled: Boolean)
    /** A deliberate new play lifts the block set by [removeContinueWatching]. */
    fun allowPlayback(identity: PlaybackIdentity)
    fun progressForAccount(identity: PlaybackIdentity, percent: Double, action: String, revision: String,
                           expectedScrobbleRevision: String = scrobbleRevision()): Boolean
    /** Replays a queued pause/stop saved while offline; [timestamp] is when it happened. */
    fun restoreProgress(identity: PlaybackIdentity, percent: Double, action: String, timestamp: String, revision: String,
                        expectedScrobbleRevision: String = scrobbleRevision()): Boolean

    fun continueWatching(): List<Pair<PlaybackIdentity, Double>>
    /** Forgets cached library reads, so the next one asks the service again (e.g. after the player closes). */
    fun refreshCaches()
    /** Forgets only the progress reads (Continue Watching, Up Next), e.g. after the player closes. */
    fun refreshContinueWatching() = refreshCaches()
    /** A message while the service has asked the app to wait (rate limit or daily quota); no request is sent then. */
    fun waitMessage(): String? = null
    /** Was signed in, but the service no longer takes the saved sign-in (nothing is sent until it is linked again); null otherwise. */
    fun relinkMessage(): String? = null
    fun removeContinueWatching(identity: PlaybackIdentity, revision: String = accountRevision())
    fun nextEpisodes(): List<PlaybackIdentity>
    fun watchlist(type: String): List<MediaItemData>
    fun setWatchlist(identity: PlaybackIdentity, add: Boolean)
    fun markWatched(identity: PlaybackIdentity)
    fun markSeasonWatched(show: PlaybackIdentity, season: Int, episodes: List<Int>) {
        episodes.distinct().forEach { markWatched(show.copy(type = "series", season = season, episode = it)) }
    }

    /** A cheap stamp that moves whenever watched history changes, so the full history is only fetched when needed. */
    fun watchedStamp(): String
    /** Watched movies, fully watched shows and watched episodes, for the ✓ badges. */
    fun watched(): WatchedState

    fun lists(): List<Pair<String, String>>
    fun listItems(id: String): List<MediaItemData>
    fun removeListItem(listId: String, identity: PlaybackIdentity)
    fun likedLists(): List<Pair<String, String>>
    /** Forgets the liked lists read before, so one liked a moment ago on the website is in the next answer. */
    fun refreshLikedLists() = refreshCaches()
    fun likedListItems(id: String, sort: ListSort = ListSort.DEFAULT): List<MediaItemData>
    fun likedListPreview(id: String, sort: ListSort = ListSort.DEFAULT): List<MediaItemData>
    /** The id and name of the public list a pasted link names ([ListLink.path]). */
    fun findList(path: String): Pair<String, String> = throw UnsupportedOperationException()
}

/** The tracker chosen in Settings. WeTrakr stays the default for existing installs. */
object Trackers {
    const val KEY = "tracker.service"
    const val SIMKL = "simkl"
    const val WETRAKR = "wetrakr"
    const val TRAKT = "trakt"
    val ALL = listOf(WETRAKR, TRAKT, SIMKL)
    fun selected(store: SecureStore) = store.get(KEY).takeIf { it in ALL } ?: WETRAKR
    fun select(store: SecureStore, id: String) = store.put(KEY, id.takeIf { it in ALL } ?: WETRAKR)
    /** Each service keeps its own offline scrobble queue. */
    fun outboxKey(id: String) = when (id) { SIMKL -> "simkl.pending"; TRAKT -> "trakt.pending"; else -> "wetrakr.pending" }
    fun create(store: SecureStore, id: String): Tracker = when (id) { SIMKL -> SimklApi(store); TRAKT -> TraktApi(store); else -> WeTrakrApi(store) }
    /**
     * The main service supplies Continue Watching, Up Next, watchlists and lists. Every other service the viewer
     * signed in to also gets watch history (scrobbles and marked-watched titles) unless switched off here.
     */
    fun historyKey(id: String) = "tracker.history.$id"
    fun sendsHistory(store: SecureStore, id: String) = id == selected(store) || store.get(historyKey(id)) != "false"
    /** Main first, then the others that send history; callers still check [Tracker.connected]. */
    fun historyTargets(store: SecureStore): List<String> = selected(store).let { main -> listOf(main) + ALL.filter { it != main && sendsHistory(store, it) } }
    /**
     * A queued update the service will never take (bad item, rejected, invalid saved data): drop it so it can't hold
     * up the queue. Sign-in, permission, rate-limit and network failures stay queued for a later try.
     */
    fun permanentFailure(error: Throwable): Boolean = when (error) {
        is ApiException -> error.code in 400..499 && error.code !in setOf(401, 403, 408, 410, 420, 423, 426, 429)
        is IllegalArgumentException, is java.time.format.DateTimeParseException -> true
        else -> false
    }
    /** For preview logcat: the HTTP status (0 = no answer) and the app's own message, never tokens or bodies. */
    fun describe(error: Throwable): String =
        if (error is ApiException) "HTTP ${error.code}${error.errorKey.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()}: ${error.message}"
        else "${error.javaClass.simpleName}: ${error.message}"
    /** Preview builds only (BuildConfig.TRACKER_LOGS): why a scrobble or queued update failed, to logcat tag PovTracker. */
    fun logFailure(what: String, error: Throwable) {
        if (dev.pov.tv.BuildConfig.TRACKER_LOGS) android.util.Log.w("PovTracker", "$what failed: ${describe(error)}")
    }
}
