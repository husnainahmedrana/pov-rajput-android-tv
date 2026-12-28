package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/**
 * A Torznab indexer: a Jackett instance (all its indexers through one address), one of a Prowlarr's torrent indexers,
 * or any Torznab address (StremThru, Comet and the like). Its results are torrent links that play through the
 * viewer's debrid services, like Torrentio's.
 */
data class TorznabIndexer(val id: String, val name: String, /** The Torznab API address, such as https://example.com/api. */ val url: String,
                          val apiKey: String, val enabled: Boolean = true,
                          /** 1 is searched first; a higher number only when the ones before found too little. */
                          val priority: Int = 1,
                          /** Searched only when every other Torznab indexer found nothing. */
                          val backupOnly: Boolean = false,
                          /** Where it came from: [TorznabIndexers.JACKETT], [TorznabIndexers.PROWLARR] or [TorznabIndexers.URL]. */
                          val kind: String = TorznabIndexers.URL)

/** The viewer's Torznab indexers. API keys stay in [SecureStore]. */
class TorznabIndexers(private val get: (String) -> String, private val put: (String, String) -> Unit) {
    constructor(store: SecureStore) : this({ store.get(it) }, store::put)

    fun load(): List<TorznabIndexer> {
        val saved = get(KEY)
        if (saved.isBlank()) return emptyList()
        return try {
            val array = JSONArray(saved)
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                TorznabIndexer(item.getString("id"), item.getString("name"), item.getString("url"), item.optString("apiKey"), item.optBoolean("enabled", true),
                    item.optInt("priority", 1).coerceIn(1, MAX_PRIORITY), item.optBoolean("backupOnly", false),
                    item.optString("kind", URL).takeIf { it in KINDS } ?: URL)
            }
        } catch (_: Exception) { throw IllegalStateException(L10n.tr(R.string.tz_saved_unreadable, "Saved Torznab indexers could not be read. Check Settings → Torznab.")) }
    }

    fun save(indexers: List<TorznabIndexer>) {
        indexers.forEach(::validate)
        require(indexers.map { it.id }.distinct().size == indexers.size) { "Invalid indexer identifiers." }
        val array = JSONArray()
        indexers.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name).put("url", it.url).put("apiKey", it.apiKey).put("enabled", it.enabled)
            .put("priority", it.priority.coerceIn(1, MAX_PRIORITY)).put("backupOnly", it.backupOnly).put("kind", it.kind)) }
        put(KEY, array.toString())
    }

    /** Adds [added], skipping any already saved with the same address and key. Returns how many were new. */
    fun add(added: List<TorznabIndexer>): Int {
        val existing = load()
        val fresh = added.filter { new -> existing.none { it.url == new.url && it.apiKey == new.apiKey } }.distinctBy { it.url to it.apiKey }
        if (fresh.isNotEmpty()) {
            // An explicit add is the viewer asking again: forget any earlier local removal of these first, so a
            // sync merging between the save and the forget cannot see them as remembered and drop the re-add.
            ProwlarrSync.clearRemoved(get, put, fresh)
            save(existing + fresh)
        }
        return fresh.size
    }

    companion object {
        const val KEY = "torznab.indexers"
        /** Same choices as Usenet's: 2160, 1080 (default), 720, or 0 = only when nothing was found. */
        const val NEXT_TIER_QUALITY = "torznab.nextTierQuality"
        /** Links kept from each indexer, best-seeded first; public aggregators can send over a thousand. */
        const val RESULT_LIMIT = "torznab.resultLimit"
        val RESULT_LIMIT_CHOICES = listOf(50, 100, 200, 300)
        const val MAX_PRIORITY = 20
        const val JACKETT = "jackett"
        const val PROWLARR = "prowlarr"
        const val URL = "torznab"
        val KINDS = setOf(JACKETT, PROWLARR, URL)
        private const val JACKETT_ALL = "/api/v2.0/indexers/all/results/torznab/api"

        fun nextTierQuality(get: (String) -> String) = get(NEXT_TIER_QUALITY).toIntOrNull()?.takeIf { it in UsenetSearch.NEXT_TIER_CHOICES } ?: 1080
        fun resultLimit(get: (String) -> String) = get(RESULT_LIMIT).toIntOrNull()?.takeIf { it in RESULT_LIMIT_CHOICES } ?: 100

        fun create(name: String, url: String, apiKey: String, kind: String = URL) =
            TorznabIndexer(UUID.randomUUID().toString(), name.trim().take(60), if (kind == JACKETT) jackettAddress(url) else address(url), apiKey.trim(), kind = kind).also(::validate)

        /** An http(s) address without query, fragment or login parts; a bare site gets the usual /api path. */
        fun address(value: String): String {
            val uri = parse(value)
            val path = uri.rawPath.orEmpty().trimEnd('/')
            return "${uri.scheme.lowercase(Locale.ROOT)}://${uri.rawAuthority}${path.ifEmpty { "/api" }}"
        }

        /** A Jackett server's address searches all its indexers; a pasted Torznab feed address is kept as it is. */
        fun jackettAddress(value: String): String {
            val uri = parse(value)
            val path = uri.rawPath.orEmpty().trimEnd('/')
            val base = "${uri.scheme.lowercase(Locale.ROOT)}://${uri.rawAuthority}"
            if (path.contains("/torznab", ignoreCase = true)) return base + path
            // "http://host:9117/UI/Dashboard" copied from the browser: the server is what counts.
            val root = path.substringBefore("/UI", path).substringBefore("/ui").trimEnd('/')
            return base + root + JACKETT_ALL
        }

        /** A Prowlarr server's base address (with its URL base, if it has one), for its API. */
        fun serverAddress(value: String): String {
            val uri = parse(value)
            val path = uri.rawPath.orEmpty().trimEnd('/').let { p -> listOf("/indexers", "/system", "/settings", "/search", "/history").fold(p) { acc, page -> acc.substringBefore(page) } }
            return "${uri.scheme.lowercase(Locale.ROOT)}://${uri.rawAuthority}${path.trimEnd('/')}"
        }

        private fun parse(value: String): URI {
            val typed = value.trim().trimEnd('/')
            val invalid = L10n.tr(R.string.tz_address_invalid, "Enter the address, such as https://example.com/api.")
            val uri = try { URI(if ("://" in typed) typed else "https://$typed") } catch (_: Exception) { throw IllegalArgumentException(invalid) }
            require((uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null) { invalid }
            return uri
        }

        fun validate(indexer: TorznabIndexer) {
            require(indexer.name.isNotBlank() && indexer.name.length <= 60 && indexer.name.none { it.isISOControl() }) { "Give the indexer a name." }
            require(address(indexer.url) == indexer.url) { L10n.tr(R.string.tz_address_invalid, "Enter the address, such as https://example.com/api.") }
            require(indexer.apiKey.length <= 200 && indexer.apiKey.none { it <= ' ' }) { "The API key can't contain spaces." }
            require(indexer.kind in KINDS) { "Unknown indexer kind." }
        }

        /**
         * A copied feed address often carries its key ("…/api?apikey=abc&t=search"): the address without its query, and
         * the key from it (empty when there is none).
         */
        fun splitKey(value: String): Pair<String, String> {
            val typed = value.trim()
            val query = typed.substringAfter('?', "").substringBefore('#')
            val key = query.split('&').firstOrNull { it.startsWith("apikey=", ignoreCase = true) }?.substringAfter('=')
                ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }.orEmpty()
            return typed.substringBefore('?').substringBefore('#') to key
        }

        /** A Torznab address pasted where a Stremio add-on was expected. */
        fun looksLikeTorznab(value: String): Boolean {
            val typed = value.trim().lowercase(Locale.ROOT)
            return typed.startsWith("http") && "manifest.json" !in typed && (Regex("/torznab(/|$|\\?)").containsMatchIn(typed) || typed.contains("/results/torznab"))
        }
    }
}

/** Searches Torznab indexers for a title's torrents. */
class Torznab(
    /** One GET: address and User-Agent in, the body out. Injected so tests need no network. */
    private val get: (String, String) -> String = { address, agent -> Newznab.fetch(address, agent, 8 * 1024 * 1024) },
    /**
     * Hashes for results that came with only a .torrent link (key and link in, hash by key out, see [TorrentFiles]);
     * null leaves such results out.
     */
    private val lookup: ((List<Pair<String, String>>, String) -> Map<String, TorrentFiles.Meta>)? = null,
    /** Episodes in a show's season (a season pack's share per episode); injected so tests need no network. */
    private val episodesIn: (String, Int, Int) -> Int? = SeasonPacks::episodeCount,
    /** The title's other names (original, local); injected so tests need no network. */
    private val otherTitles: (PlaybackIdentity) -> List<String> = ::titlesFor,
    /** Answers kept for a while by address ([results] in the app); null asks every time. */
    private val cache: ResultCache? = null,
) {
    /** [hash] is empty for a result with only a .torrent [link] (most private trackers); [key] names it across searches. */
    data class Release(val title: String, val hash: String, val size: Long?, val seeders: Int?, val tracker: String,
                       val link: String? = null, val key: String = "", val private: Boolean = false)
    private class Caps(val movie: Set<String>, val tv: Set<String>)

    /** The indexer's torrents for [identity], best-seeded first, at most [limit]: its main search and its extra ones together. */
    fun search(indexer: TorznabIndexer, identity: PlaybackIdentity, year: Int?, agent: String, limit: Int = 100): List<SourceItem> {
        val others = otherNamesAsync(identity)
        val extra = submit { runCatching { extraReleases(indexer, identity, year, agent, others) }.getOrDefault(emptyList()) }
        val main = mainReleases(indexer, identity, year, agent)
        val more = runCatching { extra.get(EXTRA_WAIT_S, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList())
        return finish(indexer, identity, year, agent, limit, main + more, names(others))
    }

    /**
     * The main search alone (by IMDb id and by name at the same time), so its links show without waiting for the
     * season packs and other names, which [searchExtra] brings.
     */
    fun searchMain(indexer: TorznabIndexer, identity: PlaybackIdentity, year: Int?, agent: String, limit: Int = 100): List<SourceItem> {
        val others = otherNamesAsync(identity)
        val main = mainReleases(indexer, identity, year, agent)
        return finish(indexer, identity, year, agent, limit, main, names(others))
    }

    /** A show's season packs and the title's other names (a Pakistani show is filed under its Urdu name). */
    fun searchExtra(indexer: TorznabIndexer, identity: PlaybackIdentity, year: Int?, agent: String, limit: Int = 100): List<SourceItem> {
        val others = otherNamesAsync(identity)
        val releases = extraReleases(indexer, identity, year, agent, others)
        return if (releases.isEmpty()) emptyList() else finish(indexer, identity, year, agent, limit, releases, names(others))
    }

    private fun ask(indexer: TorznabIndexer, parameters: String, agent: String): List<Release> {
        val address = address(indexer, parameters)
        cache?.get(address)?.let { return it }
        return parse(get(address, agent)).also { cache?.put(address, it) }
    }

    /** The title's other names, looked up beside the searches instead of before them. */
    private val pendingNames = ConcurrentHashMap<String, java.util.concurrent.Future<List<String>>>()
    /** One lookup per title for all indexers and both their searches. */
    private fun otherNamesAsync(identity: PlaybackIdentity): java.util.concurrent.Future<List<String>> {
        if (pendingNames.size > 50) pendingNames.clear()
        return pendingNames.computeIfAbsent("${identity.imdbId}|${identity.type}|${identity.title}") {
            submit { runCatching { otherTitles(identity) }.getOrDefault(emptyList()) }
        }
    }
    private fun names(others: java.util.concurrent.Future<List<String>>) =
        runCatching { others.get(OTHER_NAMES_WAIT_S, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList())

    private fun mainReleases(indexer: TorznabIndexer, identity: PlaybackIdentity, year: Int?, agent: String): List<Release> {
        val caps = caps(indexer, agent)
        val series = identity.type == "series"
        // No TV category for shows: trackers file them under their own ones (BwTorrents puts web series under Movies ›
        // WEB-DL), and every result's name is checked against the show anyway.
        val episode = "&season=${identity.season}&ep=${identity.episode}"
        val byId = if (series) "t=tvsearch&imdbid=${identity.imdbId}$episode".takeIf { "imdbid" in caps.tv }
            else "t=movie&imdbid=${identity.imdbId}&cat=2000".takeIf { "imdbid" in caps.movie }
        val byName = if (identity.title.isBlank()) null
            else if (series) "t=tvsearch&q=${Net.encode(searchWords(identity.title))}$episode"
            else "t=search&q=${Net.encode(listOfNotNull(searchWords(identity.title), year?.toString()).joinToString(" "))}&cat=2000"
        // Both at once: most trackers answer an id search with nothing, and asking by name only after that cost a
        // whole extra round trip. The name's answer is used only when the id found nothing, as before.
        val nameSearch = if (byId != null && byName != null) submit { runCatching { ask(indexer, byName, agent) } } else null
        if (byId != null) {
            val found = ask(indexer, byId, agent)
            if (found.isNotEmpty() || nameSearch == null) { nameSearch?.cancel(true); return found }
            return nameSearch.get(NAME_WAIT_S, java.util.concurrent.TimeUnit.SECONDS).getOrThrow()
        }
        return if (byName != null) ask(indexer, byName, agent) else emptyList()
    }

    private fun extraReleases(indexer: TorznabIndexer, identity: PlaybackIdentity, year: Int?, agent: String,
                              others: java.util.concurrent.Future<List<String>>): List<Release> {
        val series = identity.type == "series"
        // Season packs: private trackers often keep only those, and an aggregate's other trackers answering the
        // episode would otherwise hide them. Kept a while, so the next episode of the season finds them at once.
        val packs: java.util.concurrent.Future<List<Release>>? = if (series && identity.title.isNotBlank() && SeasonPacks.enabled())
            submit { runCatching { ask(indexer, "t=tvsearch&q=${Net.encode(searchWords(identity.title))}&season=${identity.season}", agent) }.getOrDefault(emptyList()) } else null
        val otherSearches = names(others).map { other -> submit {
            runCatching { if (series) ask(indexer, "t=tvsearch&q=${Net.encode(searchWords(other))}&season=${identity.season}", agent)
                else ask(indexer, "t=search&q=${Net.encode(listOfNotNull(searchWords(other), year?.toString()).joinToString(" "))}&cat=2000", agent) }.getOrDefault(emptyList())
        } }
        return (listOfNotNull(packs) + otherSearches).flatMap { runCatching { it.get(EXTRA_WAIT_S, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(emptyList()) }
    }

    private fun finish(indexer: TorznabIndexer, identity: PlaybackIdentity, year: Int?, agent: String, limit: Int,
                       releases: List<Release>, others: List<String>): List<SourceItem> {
        val logo = logoOf(indexer)
        val series = identity.type == "series"
        // Aggregators match loosely even by id ("Home Before Dark S01E02" for Dark): the name must be this title's (any of its names).
        val matching = releases.filter { release -> fits(release.title, identity, year) || others.any { fits(release.title, identity.copy(title = it), year) } }
            .distinctBy { it.hash.ifEmpty { it.key } }
        // Only a .torrent link: its hash from the file (remembered after the first time), best-seeded first.
        val missing = matching.filter { it.hash.isEmpty() && it.link != null }.sortedByDescending { it.seeders ?: -1 }
        val found = if (missing.isEmpty() || lookup == null) emptyMap() else lookup.invoke(missing.map { it.key to it.link!! }, agent)
        return matching.mapNotNull { release -> if (release.hash.isNotEmpty()) release else found[release.key]?.let { meta ->
                // The indexer calling it private counts too, even when the file doesn't say so.
                if (release.private && !meta.private) TorrentFiles.markPrivate(meta.hash)
                release.copy(hash = meta.hash, private = release.private || meta.private)
            } }
            .distinctBy { it.hash }
            .sortedByDescending { it.seeders ?: -1 }.take(limit).let { kept ->
                // A whole season: its size is the season's, so the limit and sorting use the share per episode.
                val packs = if (series) kept.filter { SeasonPacks.isPackFor(it.title, identity.season) } else emptyList()
                // Season packs switched off: left out.
                if (packs.isNotEmpty() && !SeasonPacks.enabled()) return@let kept.filter { it !in packs }.map { it to null }
                val episodes = if (packs.isEmpty()) null else episodesIn(identity.imdbId, identity.season, identity.episode)
                kept.map { release -> release to episodes?.takeIf { release in packs && release.size != null } }
            }.map { (release, episodes) ->
                val pack = episodes != null
                SourceItem(title = release.title.take(500), provider = indexer.name, providerId = "torznab:${indexer.id}", infoHash = release.hash, scraper = logo,
                    tracker = release.tracker.takeIf { it.isNotBlank() && !it.equals(indexer.name, true) }.orEmpty(),
                    torrentName = release.title.take(500),
                    sizeBytes = if (episodes != null) release.size?.div(episodes) else release.size,
                    seasonPack = pack, packBytes = release.size.takeIf { pack }, qualityHeight = SourceMetadata.qualityHeight(release.title),
                    seeders = release.seeders,
                    detail = listOfNotNull("Torznab", release.tracker.takeIf { it.isNotBlank() && !it.equals(indexer.name, true) },
                        release.seeders?.let { L10n.tr(R.string.tz_seeders, "%1\$s seeders", it) }).joinToString(" · "))
            }
    }

    /** Checks the address and key with a capabilities request; returns a line for the viewer. */
    fun test(indexer: TorznabIndexer, agent: String): String {
        val text = get(address(indexer, "t=caps"), agent)
        error(text)?.let { throw ApiException(0, it) }
        if ("<caps" !in text) throw ApiException(0, L10n.tr(R.string.tz_not_torznab, "This address didn't answer like a Torznab indexer."))
        capsCache.remove(indexer.id); saveCaps(indexer.id, null)
        val movie = supported(text, "movie-search"); val tv = supported(text, "tv-search")
        fun by(id: Boolean) = if (id) L10n.tr(R.string.t_by_imdb_id, "IMDb id") else L10n.tr(R.string.t_by_name, "name")
        return L10n.tr(R.string.t_connected_movies_by_x_shows_by_x, "Connected · movies by %1\$s · shows by %2\$s", by("imdbid" in movie), by("imdbid" in tv))
    }

    /** A Prowlarr server's switched-on torrent indexers as Torznab indexers (its Usenet ones belong in Settings → Usenet). */
    fun prowlarrIndexers(server: String, apiKey: String, agent: String): List<TorznabIndexer> {
        val base = TorznabIndexers.serverAddress(server)
        val text = get("$base/api/v1/indexer?apikey=${Net.encode(apiKey.trim())}", agent)
        return prowlarrList(text).map { (id, name) ->
            TorznabIndexer(UUID.randomUUID().toString(), name.take(60).ifBlank { "Prowlarr $id" }, "$base/$id/api", apiKey.trim(), kind = TorznabIndexers.PROWLARR)
                .also(TorznabIndexers::validate)
        }
    }

    private fun caps(indexer: TorznabIndexer, agent: String): Caps = capsCache[indexer.id] ?: savedCaps(indexer.id) ?: run {
        val text = try { get(address(indexer, "t=caps"), agent) } catch (_: Exception) { "" }
        // An indexer that won't describe itself is asked by name only (this run; it is asked again next time).
        Caps(supported(text, "movie-search"), supported(text, "tv-search")).also { caps ->
            if ("<caps" in text) { capsCache[indexer.id] = caps; saveCaps(indexer.id, caps) }
        }
    }

    companion object {
        /**
         * A title's other names (imdb id, type in; original and alternative titles out), from TMDB when the viewer has a
         * key; set by the app. Only names in Latin letters are searched: trackers file releases that way.
         */
        @Volatile var alternativeTitles: ((String, String) -> List<String>)? = null
        private val otherNames = ConcurrentHashMap<String, List<String>>()
        // Latin letters spelled out as ranges (basic, Latin-1, Extended A/B, Extended Additional): Android 9's regex
        // engine rejects the Unicode script class, and this class loading crashed the app at start there.
        private val LATIN = Regex("""^[A-Za-z\u00C0-\u00D6\u00D8-\u00F6\u00F8-\u024F\u1E00-\u1EFF0-9 .,:;'’&!?()-]+$""")

        /**
         * The title's original name, when it is another one in Latin letters (kept per title). Only that one: Prowlarr
         * asks each indexer one request at a time (TorrentLeech every 4 s), and the translated names (French, Turkish,
         * Portuguese…) filled that queue while finding almost nothing. A show filed under its Urdu name is filed under
         * its original name.
         */
        internal fun titlesFor(identity: PlaybackIdentity): List<String> {
            if (identity.imdbId.isBlank() || identity.title.isBlank()) return emptyList()
            val key = "${identity.imdbId}|${identity.type}"
            otherNames[key]?.let { return it }
            val found = runCatching { alternativeTitles?.invoke(identity.imdbId, identity.type) }.getOrNull() ?: return emptyList()
            val own = normalize(identity.title)
            // TMDB's list starts with the original name; the alternative titles after it aren't searched.
            return found.take(1).map { it.trim() }.filter { it.isNotBlank() && LATIN.matches(it) && normalize(it) != own && normalize(it).length >= 3 }
                .also { if (otherNames.size > 300) otherNames.clear(); otherNames[key] = it }
        }
        /** A short tag in brackets ("(ATLOHC)", "[NF]") between a name and its year: not part of the name. */
        private val BRACKET_TAG = Regex("""[(\[][A-Za-z]{2,10}[)\]]""")
        private val capsCache = ConcurrentHashMap<String, Caps>()
        private const val NAME_WAIT_S = 30L
        private const val EXTRA_WAIT_S = 30L
        private const val OTHER_NAMES_WAIT_S = 8L
        private const val CAPS_KEEP_MS = 7L * 24 * 60 * 60 * 1000

        /**
         * Torznab requests run here, not on the shared pool: that one has only a thread or two on a TV box, so the
         * searches "at the same time" (every indexer, each with several) waited in line for it.
         */
        private val pool = java.util.concurrent.Executors.newCachedThreadPool { task -> Thread(task, "torznab").apply { isDaemon = true } }
        private fun <T> submit(task: () -> T): java.util.concurrent.Future<T> = pool.submit<T> { task() }

        /** Answers by address, kept [ResultCache.KEEP_MS]: reopening a title, or the next episode's season packs, show at once. */
        val results = ResultCache()

        /** Where what each indexer can search by is kept between app starts (set by the app); null keeps it in memory only. */
        @Volatile var capsFile: java.io.File? = null

        private fun savedCaps(id: String): Caps? = synchronized(capsCache) {
            val file = capsFile ?: return null
            val item = runCatching { JSONObject(file.readText()).optJSONObject(id) }.getOrNull() ?: return null
            if (System.currentTimeMillis() - item.optLong("at") > CAPS_KEEP_MS) return null
            fun set(name: String) = item.optJSONArray(name)?.let { array -> (0 until array.length()).map { array.getString(it) }.toSet() }.orEmpty()
            Caps(set("movie"), set("tv")).also { capsCache[id] = it }
        }

        private fun saveCaps(id: String, caps: Caps?) = synchronized(capsCache) {
            val file = capsFile ?: return@synchronized
            runCatching {
                val all = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())
                if (caps == null) all.remove(id)
                else all.put(id, JSONObject().put("at", System.currentTimeMillis()).put("movie", JSONArray(caps.movie.toList())).put("tv", JSONArray(caps.tv.toList())))
                file.parentFile?.mkdirs(); file.writeText(all.toString())
            }
        }
        private val HEX = Regex("[0-9a-f]{40}")
        private val BASE32 = Regex("[a-z2-7]{32}")
        private val SEASON_ONLY = Regex("(?i)(?<![a-z0-9])(?:s|season[ ._-]?)(\\d{1,2})(?![0-9]|[ ._-]*e\\d)")
        private val SEASON_RANGE = Regex("(?i)(?<![a-z0-9])(?:s|seasons?[ ._-]?)(\\d{1,2})[ ._]*(?:-|to)[ ._]*(?:s|season[ ._-]?)?(\\d{1,2})(?![0-9])")
        private val EPISODE_MARK = Regex("(?i)(?<![a-z0-9])s\\d{1,2}[ ._-]*e\\d{1,3}|(?<![0-9])\\d{1,2}x\\d{1,3}(?![0-9])")

        /**
         * The logo on an indexer's links and in the player, as for Torrentio's: Jackett's or Prowlarr's, or for a plain
         * Torznab address the add-on it belongs to (a Comet or StremThru instance), else none.
         */
        internal fun logoOf(indexer: TorznabIndexer): String? = ownIndex(indexer.name) ?: when (indexer.kind) {
            TorznabIndexers.JACKETT -> AddonBadges.JACKETT
            TorznabIndexers.PROWLARR -> AddonBadges.PROWLARR_TORZNAB
            else -> AddonBadges.of(indexer.url)?.takeIf { it in AddonBadges.SCRAPERS }
        }

        /** Zilean and bitmagnet show their own logo however they are reached (their address, Prowlarr or Jackett). */
        private fun ownIndex(name: String) = AddonBadges.of("", name)?.takeIf { it == AddonBadges.ZILEAN || it == AddonBadges.BITMAGNET }

        internal fun address(indexer: TorznabIndexer, parameters: String) =
            "${indexer.url}?$parameters&limit=100" + if (indexer.apiKey.isBlank()) "" else "&apikey=${Net.encode(indexer.apiKey)}"

        internal fun prowlarrList(text: String): List<Pair<Int, String>> {
            val array = try { JSONArray(text) } catch (_: Exception) { throw ApiException(0, L10n.tr(R.string.tz_not_prowlarr, "This address didn't answer like Prowlarr. Check the address and API key.")) }
            return (0 until array.length()).mapNotNull { array.optJSONObject(it) }
                .filter { it.optString("protocol").equals("torrent", true) && it.optBoolean("enable", true) && it.optInt("id", 0) > 0 }
                .map { it.getInt("id") to it.optString("name").trim() }
        }

        private fun digest(text: String) = java.security.MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

        /** The 40-character hex info hash of a magnet link (hex or base32 btih), or null. */
        internal fun hashOf(magnet: String): String? {
            val value = Regex("(?i)xt=urn:btih:([a-z0-9]+)").find(magnet)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return null
            if (HEX.matches(value)) return value
            if (!BASE32.matches(value)) return null
            val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
            val bits = StringBuilder()
            value.forEach { bits.append(Integer.toBinaryString(alphabet.indexOf(it)).padStart(5, '0')) }
            return bits.chunked(4).joinToString("") { Integer.toHexString(it.toInt(2)) }
        }

        internal fun parse(text: String): List<Release> {
            error(text)?.let { throw ApiException(0, it) }
            val releases = ArrayList<Release>()
            var at = 0
            while (releases.size < 1000) {
                val open = text.indexOf("<item", at); if (open < 0) break
                val close = text.indexOf("</item>", open); if (close < 0) break
                val item = text.substring(open, close)
                at = close + 7
                val attributes = Regex("""<(?:[\w.-]+:)?attr\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(item).mapNotNull { tag ->
                    fun field(key: String) = Regex("""\b$key\s*=\s*(["'])(.*?)\1""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                        .find(tag.value)?.groupValues?.get(2)?.let(::unescape)?.trim()
                    val key = field("name")?.lowercase(Locale.ROOT) ?: return@mapNotNull null
                    key to field("value").orEmpty()
                }.toList()
                fun attribute(name: String) = attributes.firstOrNull { it.first == name }?.second
                fun element(name: String) = Regex("(?s)<$name\\b[^>]*>(.*?)</$name>").find(item)?.groupValues?.get(1)?.let(::unescape)?.trim()
                val title = element("title").orEmpty()
                val enclosure = Regex("<enclosure\\b[^>]*>").find(item)?.value
                val enclosureUrl = enclosure?.let { Regex("\\burl=\"([^\"]*)\"").find(it)?.groupValues?.get(1) }?.let(::unescape)
                // The hash: its own attribute, else a magnet link wherever the indexer put it. A .torrent-only result
                // keeps its link (its hash is found from the file, see TorrentFiles).
                val hash = attribute("infohash")?.lowercase(Locale.ROOT)?.takeIf(HEX::matches)
                    ?: listOfNotNull(attribute("magneturl"), element("link"), enclosureUrl, element("guid")).firstNotNullOfOrNull(::hashOf)
                val link = if (hash != null) null else listOfNotNull(enclosureUrl, element("link"))
                    .firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }
                if (title.isEmpty() || (hash == null && link == null)) continue
                // The same result in every search: the tracker's own address (guid) when it has one, else its link; kept
                // only as a digest, since some trackers put the passkey in it.
                val key = (element("guid")?.takeIf { it.isNotBlank() } ?: link)?.let(::digest).orEmpty()
                val size = attribute("size")?.toLongOrNull() ?: element("size")?.toLongOrNull()
                    ?: enclosure?.let { Regex("\\blength=\"(\\d+)\"").find(it)?.groupValues?.get(1)?.toLongOrNull() }
                val tracker = (attribute("indexername") ?: element("jackettindexer") ?: element("prowlarrindexer")).orEmpty().take(40)
                releases += Release(title, hash.orEmpty(), size?.takeIf { it > 0 }, attribute("seeders")?.toIntOrNull(), tracker,
                    link, key, element("type").equals("private", true) ||
                        Regex("<prowlarrindexer\\b[^>]*\\btype=\"private\"", RegexOption.IGNORE_CASE).containsMatchIn(item))
            }
            return releases
        }

        /**
         * Whether [release] is this title's: it starts with the title (a leading "The" dropped only when the title has
         * one); a movie then has its year (±1) when the release names one; an episode names this episode or is a pack of
         * this season.
         */
        internal fun fits(release: String, identity: PlaybackIdentity, year: Int?): Boolean {
            if (identity.type != "series") return Newznab.named(release, identity, year)
            if (EpisodeFilename.isExplicitMismatch(release, identity.season, identity.episode)) return false
            val name = normalize(release.replace(BRACKET_TAG, " ")); val full = normalize(identity.title); val title = full.removePrefix("the ")
            if (title.isBlank()) return false
            val candidates = if (full.startsWith("the ")) listOf(name, name.removePrefix("the ")) else listOf(name)
            val rest = candidates.firstNotNullOfOrNull { candidate ->
                when { candidate == title -> ""; candidate.startsWith("$title ") -> candidate.substring(title.length + 1); else -> null }
            } ?: return false
            // Right after the title (and a year or country): the episode, a season, or a complete pack.
            val marker = Regex("^(?:(?:19|20)\\d\\d |us |uk )?(s\\d{1,2}|season|complete|\\d{1,2}x\\d|saison|staffel|temporada)").containsMatchIn(rest)
            if (!marker) return false
            // It names episodes, and (not a mismatch) this one is among them.
            if (EPISODE_MARK.containsMatchIn(release)) return true
            // A pack: of this season, of a range that holds it, or of the whole show (no season named).
            val seasons = seasonsOf(release)
            return seasons.isEmpty() || identity.season in seasons
        }

        /** The seasons a pack names: "S01", "Season 2", "S01-S03" (1, 2 and 3). */
        internal fun seasonsOf(release: String): Set<Int> {
            val found = SEASON_ONLY.findAll(release).map { it.groupValues[1].toInt() }.toMutableSet()
            SEASON_RANGE.findAll(release).forEach { range ->
                val (from, to) = range.groupValues[1].toInt() to range.groupValues[2].toInt()
                if (to in from..from + 40) found += from..to
            }
            return found
        }

        private fun normalize(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT).replace("&", " and ").replace(Regex("['’]"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

        private fun supported(caps: String, tag: String): Set<String> {
            val element = Regex("<$tag\\b[^>]*>").find(caps)?.value ?: return emptySet()
            if (Regex("available=\"no\"", RegexOption.IGNORE_CASE).containsMatchIn(element)) return emptySet()
            return Regex("supportedParams=\"([^\"]*)\"").find(element)?.groupValues?.get(1)?.split(',')?.map { it.trim().lowercase(Locale.ROOT) }?.toSet().orEmpty()
        }

        /** `<error code="100" description="Invalid API key"/>`, in words for the viewer. */
        private fun error(text: String): String? {
            val element = Regex("<error\\b[^>]*>").find(text.take(2000))?.value ?: return null
            val code = Regex("code=\"(\\d+)\"").find(element)?.groupValues?.get(1)?.toIntOrNull()
            val described = Regex("description=\"([^\"]*)\"").find(element)?.groupValues?.get(1)?.let(::unescape)?.take(120).orEmpty()
            return when (code) {
                100, 101, 102 -> L10n.tr(R.string.t_the_indexer_didn_t_accept_this, "The indexer didn't accept this API key.")
                else -> L10n.tr(R.string.t_the_indexer_answered_x, "The indexer answered: %1\$s", described.ifBlank { "error $code" })
            }
        }

        private fun unescape(value: String): String {
            val plain = value.trim().let { if (it.startsWith("<![CDATA[") && it.endsWith("]]>")) return it.substring(9, it.length - 3) else it }
            return if ('&' !in plain) plain else plain.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#039;", "'").replace("&amp;", "&")
        }
    }
}

/** Torznab answers by address, kept a while; a found nothing is kept a shorter time. */
class ResultCache(private val now: () -> Long = System::currentTimeMillis) {
    private class Entry(val at: Long, val releases: List<Torznab.Release>)
    private val entries = ConcurrentHashMap<String, Entry>()

    fun get(address: String): List<Torznab.Release>? {
        val entry = entries[address] ?: return null
        val keep = if (entry.releases.isEmpty()) EMPTY_KEEP_MS else KEEP_MS
        if (now() - entry.at > keep) { entries.remove(address); return null }
        return entry.releases
    }

    fun put(address: String, releases: List<Torznab.Release>) {
        if (entries.size >= MAX) entries.clear()
        entries[address] = Entry(now(), releases)
    }

    fun clear() = entries.clear()

    companion object {
        const val KEEP_MS = 30 * 60 * 1000L
        const val EMPTY_KEEP_MS = 5 * 60 * 1000L
        private const val MAX = 400
    }
}

/** The viewer's Torznab indexers as searches for the link list. Without a debrid service their torrents couldn't play, so none are offered. */
object TorznabSearch {
    fun tiers(indexers: List<TorznabIndexer>): List<List<TorznabIndexer>> =
        indexers.groupBy { if (it.backupOnly) Int.MAX_VALUE else it.priority }.toSortedMap().values.toList()

    fun sources(store: SecureStore): List<SourceResolver.IndexerSearch> {
        // Without a debrid service only P2P (when on) can play their torrents.
        if (DebridServices.connected(store).isEmpty() && !P2p.enabled(store)) return emptyList()
        val indexers = try { TorznabIndexers(store).load().filter { it.enabled } } catch (_: Exception) { emptyList() }
        if (indexers.isEmpty()) return emptyList()
        val agent = UsenetHeaders.query { store.get(it) }
        val limit = TorznabIndexers.resultLimit { store.get(it) }
        ProwlarrSync.syncIfDue(store)
        val client = Torznab(lookup = if (TorrentFiles.enabled { store.get(it) }) { wanted, agent -> TorrentFiles.find(wanted, agent) } else null,
            cache = Torznab.results)
        fun search(indexer: TorznabIndexer, identity: PlaybackIdentity) = client.search(indexer, identity, EasynewsApi.cinemetaYear(identity), agent, limit)
        val tiers = tiers(indexers)
        // One priority and no backups: every indexer is two searches, each answering as soon as it can: the main one,
        // and its season packs and other names, so a slow pack search doesn't hold back the links already found.
        if (tiers.size <= 1) return indexers.flatMap { indexer -> listOf(
            SourceResolver.IndexerSearch("torznab:${indexer.id}", indexer.name, kind = SourceKinds.DEBRID) { identity ->
                client.searchMain(indexer, identity, EasynewsApi.cinemetaYear(identity), agent, limit) },
            SourceResolver.IndexerSearch("torznab:${indexer.id}:more", indexer.name, kind = SourceKinds.DEBRID) { identity ->
                client.searchExtra(indexer, identity, EasynewsApi.cinemetaYear(identity), agent, limit) })
        }
        val quality = TorznabIndexers.nextTierQuality { store.get(it) }
        val backupTier = indexers.any { it.backupOnly }
        return listOf(SourceResolver.IndexerSearch("torznab", "Torznab", kind = SourceKinds.DEBRID) { identity ->
            UsenetSearch.searchTiers(tiers, backupTier, quality) { indexer -> search(indexer, identity) }
        })
    }
}

/**
 * Keeps the Torznab indexers taken from a Prowlarr server in step with it: indexers switched on there since are added
 * (switched on, priority 1), ones deleted or switched off there are removed. The viewer's own switches, priorities and
 * names on the others stay as they are. Runs on the Torznab page, before searches every few hours, and on Refresh.
 * An indexer the viewer removes here is remembered and not brought back by a later sync (Prowlarr still lists it);
 * adding it again through Add forgets the removal. A remembered removal is dropped once Prowlarr itself no longer
 * lists that indexer, so one deleted and recreated there can return on a later sync.
 */
object ProwlarrSync {
    class Result(val added: Int, val removed: Int, val failed: Int)

    private const val LAST = "torznab.prowlarrSyncedAt"
    private const val REMOVED = "torznab.prowlarrRemoved"
    private const val EVERY_MS = 6 * 60 * 60 * 1000L
    @Volatile private var running = false

    /** The Prowlarr server a saved indexer came from ("…/12/api" → "…"), or null when its address isn't one of those. */
    internal fun serverOf(indexer: TorznabIndexer): String? {
        if (indexer.kind != TorznabIndexers.PROWLARR) return null
        return serverOfUrl(indexer.url)
    }

    private fun serverOfUrl(url: String): String? {
        val path = url.removeSuffix("/api")
        val id = path.substringAfterLast('/')
        return path.substringBeforeLast('/').takeIf { id.isNotEmpty() && id.all(Char::isDigit) && it.contains("://") }
    }

    // Locally removed Prowlarr indexers, one digest entry per line: server, then SHA-256 of the address and of
    // the API key (tab-separated; hex digests and validated addresses contain neither tabs nor newlines). No raw
    // address or key is kept for matching; the digests are one-way. Malformed lines are ignored.
    internal fun removedKeys(get: (String) -> String): Set<String> =
        get(REMOVED).lines().filter { it.count { ch -> ch == '\t' } == 2 }.toSet()

    private fun saveRemoved(put: (String, String) -> Unit, keys: Set<String>) =
        put(REMOVED, keys.sorted().joinToString("\n"))

    private fun digest(text: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /** The remembered-removal entry matching this address and key on this server (digests only, never raw values). */
    internal fun removedId(server: String, url: String, apiKey: String): String =
        "$server\t${digest(url)}\t${digest(apiKey)}"

    /** Remembers that the viewer removed [indexer] here, so a later sync does not add it straight back. */
    fun rememberRemoved(store: SecureStore, indexer: TorznabIndexer) =
        rememberRemoved({ store.get(it) }, store::put, indexer)

    internal fun rememberRemoved(get: (String) -> String, put: (String, String) -> Unit, indexer: TorznabIndexer) =
        rememberRemoved(get, put, listOf(indexer))

    /** The same for several at once, written in one go. */
    fun rememberRemoved(store: SecureStore, indexers: List<TorznabIndexer>) = rememberRemoved({ store.get(it) }, store::put, indexers)

    internal fun rememberRemoved(get: (String) -> String, put: (String, String) -> Unit, indexers: List<TorznabIndexer>) {
        val gone = indexers.mapNotNull { indexer -> serverOf(indexer)?.let { removedId(it, indexer.url, indexer.apiKey) } }
        if (gone.isEmpty()) return
        synchronized(this) { saveRemoved(put, removedKeys(get) + gone) }
    }

    /** Forgets earlier local removals of [indexers] (the viewer added them again). */
    internal fun clearRemoved(get: (String) -> String, put: (String, String) -> Unit, indexers: List<TorznabIndexer>) {
        if (indexers.isEmpty()) return
        synchronized(this) {
            val gone = indexers.mapNotNull { indexer ->
                serverOfUrl(indexer.url)?.let { removedId(it, indexer.url, indexer.apiKey) }
            }.toSet()
            val keys = removedKeys(get)
            if (keys.any { it in gone }) saveRemoved(put, keys - gone)
        }
    }

    /**
     * [keys] without this key's removals on this server that Prowlarr no longer lists ([live] was this key's
     * non-empty answer). Removals remembered under another key on the same server are untouched: the same
     * server saved under two keys syncs as two groups, and one group's answer says nothing about the other's.
     */
    internal fun pruneRemoved(keys: Set<String>, server: String, apiKey: String, live: List<TorznabIndexer>): Set<String> {
        val liveIds = live.map { removedId(server, it.url, apiKey) }.toSet()
        val suffix = "\t${digest(apiKey)}"
        return keys.filterNot { it.startsWith("$server\t") && it.endsWith(suffix) && it !in liveIds }.toSet()
    }

    /**
     * [saved] with [server]'s (and [apiKey]'s) indexers matched to [live], Prowlarr's current list. [removed] holds
     * digest entries (see [removedId]) for indexers the viewer removed here: never added back, and dropped from
     * [saved] if a racing sync put one back.
     */
    internal fun merge(saved: List<TorznabIndexer>, server: String, apiKey: String, live: List<TorznabIndexer>,
                       removed: Set<String> = emptySet()): Triple<List<TorznabIndexer>, Int, Int> {
        val ours = saved.filter { serverOf(it) == server && it.apiKey == apiKey }
        val liveUrls = live.map { it.url }.toSet()
        // An empty answer is more likely a hiccup than every indexer deleted: nothing is removed on it.
        val gone = if (live.isEmpty()) emptySet()
            else ours.filter { it.url !in liveUrls || removedId(server, it.url, it.apiKey) in removed }.map { it.id }.toSet()
        val added = live.filter { new -> ours.none { it.url == new.url } && removedId(server, new.url, new.apiKey) !in removed }
            .distinctBy { it.url }
        return Triple(saved.filter { it.id !in gone } + added, added.size, gone.size)
    }

    /** Asks every Prowlarr server behind the saved indexers for its list and saves the changes. A server that doesn't answer is left alone. */
    fun sync(store: SecureStore): Result {
        val indexers = TorznabIndexers(store)
        val servers = indexers.load().mapNotNull { indexer -> serverOf(indexer)?.let { it to indexer.apiKey } }.distinct()
        if (servers.isEmpty()) return Result(0, 0, 0)
        val agent = UsenetHeaders.query { store.get(it) }
        var failed = 0
        val answers = servers.mapNotNull { (server, key) ->
            try { Triple(server, key, Torznab().prowlarrIndexers(server, key, agent)) } catch (_: Exception) { failed++; null }
        }
        if (failed < servers.size) store.put(LAST, System.currentTimeMillis().toString())
        // Merged into the list as saved now, not as it was before asking: a switch flipped, or an indexer removed,
        // meanwhile is kept (remembered removals are likewise read now, not before asking).
        synchronized(this) {
            var saved = indexers.load()
            var remembered = removedKeys { store.get(it) }
            var added = 0; var removed = 0
            for ((server, key, live) in answers) {
                val (merged, plus, minus) = merge(saved, server, key, live, remembered)
                saved = merged; added += plus; removed += minus
                if (live.isNotEmpty()) {
                    // Prowlarr no longer lists it: forget the local removal, so one recreated there returns later.
                    val kept = pruneRemoved(remembered, server, key, live)
                    if (kept != remembered) { remembered = kept; saveRemoved(store::put, kept) }
                }
            }
            if (added + removed > 0) indexers.save(saved)
            return Result(added, removed, failed)
        }
    }

    /** Starts a sync in the background when the last one is a while ago; the search that asked doesn't wait for it. */
    fun syncIfDue(store: SecureStore) {
        if (running || System.currentTimeMillis() - (store.get(LAST).toLongOrNull() ?: 0L) < EVERY_MS) return
        running = true
        Thread({ try { runCatching { sync(store) } } finally { running = false } }, "prowlarr-sync").apply { isDaemon = true }.start()
    }
}
