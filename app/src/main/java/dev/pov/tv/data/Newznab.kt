package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Searches Newznab indexers (and aggregators that speak the same API) for a title's releases. A result is only a
 * pointer: its NZB is fetched when the viewer plays it, so browsing the list costs no grabs.
 */
class Newznab(
    /** One GET: address and User-Agent in, the body out. Injected so tests need no network. */
    private val get: (String, String) -> String = { address, agent -> fetch(address, agent, 4 * 1024 * 1024) },
    /** Episodes in a show's season (for a pack's share per episode); injected so tests need no network. */
    private val episodesIn: (String, Int, Int) -> Int? = SeasonPacks::episodeCount,
    private val now: () -> Long = System::currentTimeMillis,
) {
    /**
     * The viewer's audio language for Usenet searches: [title] in that language (from TMDB, when known) and the word
     * releases in it are tagged with ("castellano", "latino"), if any.
     */
    data class LocalSearch(val title: String?, val words: List<String> = emptyList())

    /** [languages]: the audio languages the indexer tags the release with ("Spanish"), when it does (NZBGeek and others). */
    class Release(val title: String, val link: String, val size: Long?, val postedAt: Long?, val grabs: Int?,
                  val languages: List<String> = emptyList(),
                  /** The indexer behind an aggregator (NZBHydra2's hydraIndexerName, Prowlarr's tag: "NZBgeek"), when it says. */
                  val source: String = "",
                  /** The aggregator's logo id when the result came through one: "nzbhydra2" or "prowlarr". */
                  val via: String = "",
                  /** Usenet Catalog: the film's ids and whether the post is in an adult category. */
                  val imdb: String = "", val tmdb: String = "", val tvdb: String = "", val adult: Boolean = false)
    class Answer(val releases: List<Release>, /** "API 12/100 · grabs 1/50", when the indexer says. */ val usage: String)
    private class Caps(val movie: Set<String>, val tv: Set<String>)

    /** The indexer's releases for [identity] as playable links. [year] is a movie's release year, when known. */
    fun search(indexer: NewznabIndexer, identity: PlaybackIdentity, year: Int?, agent: String, newsProvider: String = "",
               local: LocalSearch? = null, noteUsage: (String) -> Unit = {}): List<SourceItem> {
        val caps = caps(indexer, agent)
        val imdb = identity.imdbId.removePrefix("tt")
        val series = identity.type == "series"
        fun ask(parameters: String) = try {
            parse(get(address(indexer, parameters), agent)).also { noteUsage(it.usage) }.releases
                .also { found -> log("${indexer.name}: $parameters → ${found.size}" +
                    found.count { it.languages.isNotEmpty() }.let { tagged -> if (tagged > 0) " ($tagged language-tagged)" else "" }) }
        } catch (error: Exception) { log("${indexer.name}: $parameters failed: ${error.message}"); throw error }
        // Viewers who want another audio language get the id search's later pages too (a film can have 300 posts, its
        // other-language ones often past the first 100). Each page is one more API hit; a failing page keeps what came.
        fun askAll(parameters: String): List<Release> {
            val first = ask(parameters)
            if (local == null || first.size < PAGE) return first
            val more = ArrayList(first)
            for (offset in PAGE until MAX_ID_RESULTS step PAGE) {
                val page = try { ask("$parameters&offset=$offset") } catch (error: Exception) {
                    if (error is ApiException && error.code == 429) throw error; break }
                more += page
                if (page.size < PAGE) break
            }
            return more.distinctBy { it.link }
        }
        var releases = emptyList<Release>()
        if (series) {
            val episode = "&season=${identity.season}&ep=${identity.episode}"
            if ("imdbid" in caps.tv) releases = askAll("t=tvsearch&imdbid=$imdb$episode&cat=5000")
            if (releases.isEmpty() && identity.title.isNotBlank())
                releases = ask("t=tvsearch&q=${Net.encode(searchWords(identity.title))}$episode&cat=5000").filter { named(it.title, identity, null) }
        } else {
            if ("imdbid" in caps.movie) releases = askAll("t=movie&imdbid=$imdb&cat=2000")
            if (releases.isEmpty() && identity.title.isNotBlank())
                releases = ask("t=search&q=${Net.encode(listOfNotNull(searchWords(identity.title), year?.toString()).joinToString(" "))}&cat=2000").filter { named(it.title, identity, year) }
        }
        // The viewer's audio language (Settings → Usenet): releases posted under the title in that language, or tagged
        // with it, are often not linked to the IMDb id, so the id search never returns them. One or two more searches.
        if (local != null) releases = (releases + localSearch(identity, year, local, ::ask)).distinctBy { it.link }
        if (!series) return links(indexer, releases, newsProvider)
        // Season packs switched off: only this episode's own releases, and no season search (one API hit saved).
        if (!SeasonPacks.enabled()) return links(indexer, releases.filter { episodeOf(it.title)?.let { (season, episode) ->
            season == identity.season && episode == identity.episode } == true }, newsProvider)
        // Whole-season packs: those this answer already has, and one season search per indexer (kept 2 hours, so the
        // season's other episodes cost no more searches). An indexer that refuses a season-only search just gives
        // none this time; that failure is not kept, so the next search asks again.
        val packs = (releases + seasonSearch(indexer, identity, caps, agent, noteUsage)).filter { SeasonPacks.isPackFor(it.title, identity.season) }
            .distinctBy { it.link }
        // An id search can still return a whole season: keep only this episode.
        releases = releases.filter { episodeOf(it.title)?.let { (season, episode) -> season == identity.season && episode == identity.episode } == true }
        val episodes = if (packs.isEmpty()) null else episodesIn(identity.imdbId, identity.season, identity.episode)
        return links(indexer, releases, newsProvider) + links(indexer, packs, newsProvider, identity.season to identity.episode, episodes)
    }

    /**
     * The searches for [local]: its title (when it isn't the English one), then the English or local title with the
     * language's own word ("castellano"). Results must start with either title, as the title search's do.
     */
    private fun localSearch(identity: PlaybackIdentity, year: Int?, local: LocalSearch, ask: (String) -> List<Release>): List<Release> {
        val series = identity.type == "series"
        val titles = listOfNotNull(identity.title.takeIf { it.isNotBlank() }, local.title?.takeIf { it.isNotBlank() }).distinctBy { normalize(it) }
        fun matches(release: Release) = titles.any { named(release.title, identity.copy(title = it), if (series) null else year) }
        // Punctuation out: "Spider-Man: Brand New Day" as "Spider Man Brand New Day", which indexers match more surely.
        fun clean(text: String) = text.replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
        fun query(raw: String) = clean(raw).let { text -> if (series) "t=tvsearch&q=${Net.encode(text)}&season=${identity.season}&ep=${identity.episode}&cat=5000"
            else "t=search&q=${Net.encode(listOfNotNull(text, year?.toString()).joinToString(" "))}&cat=2000" }
        val asks = buildList {
            local.title?.takeIf { title -> titles.size > 1 && normalize(title) != normalize(identity.title) }?.let { add(query(it)) }
            // Each word with both titles: Spanish posts are named "La.Odisea.Castellano" as often as "The.Odyssey.SPANiSH".
            titles.reversed().forEach { title -> local.words.forEach { word -> add(query("$title $word")) } }
        }.take(MAX_LOCAL_SEARCHES)
        if (asks.isEmpty()) log("audio language: nothing to ask (title ${local.title} · words ${local.words})")
        return asks.flatMap { parameters -> try { ask(parameters).let { all -> all.filter(::matches).also { log("audio language: ${it.size} of ${all.size} match ${titles.joinToString(" / ")}") } } } catch (error: Exception) {
            // An indexer refusing the extra search (a bad request, a hiccup) keeps what the id search found.
            if (error is ApiException && error.code == 429) throw error; emptyList() } }
    }

    /** The indexer's latest movie or TV posts, without any search words. */
    fun latest(indexer: NewznabIndexer, type: String, agent: String, offset: Int): Answer =
        parse(get(address(indexer, (if (type == "movie") "t=movie&cat=2000" else "t=tvsearch&cat=5000") + if (offset > 0) "&offset=$offset" else ""), agent))

    private fun seasonSearch(indexer: NewznabIndexer, identity: PlaybackIdentity, caps: Caps, agent: String, noteUsage: (String) -> Unit): List<Release> {
        val imdb = identity.imdbId.removePrefix("tt")
        val key = "${connectionKey(indexer)}|${identity.imdbId}|${identity.title.lowercase(Locale.ROOT)}|${identity.season}"
        seasonCache[key]?.takeIf { now() - it.first < SEASON_CACHE_MS }?.let { return it.second }
        readSeason(key)?.let { (at, releases) -> seasonCache[key] = at to releases; return releases }
        // Null means no answer was had: the indexer refused or couldn't be reached, or no search was possible. The
        // caller gets no packs this time, but nothing is kept, so the next search asks again. Only an answer the
        // indexer actually gave, empty or not, is kept below.
        val found = try {
            when {
                "imdbid" in caps.tv -> parse(get(address(indexer, "t=tvsearch&imdbid=$imdb&season=${identity.season}&cat=5000"), agent)).also { noteUsage(it.usage) }.releases
                identity.title.isNotBlank() -> parse(get(address(indexer, "t=tvsearch&q=${Net.encode(searchWords(identity.title))}&season=${identity.season}&cat=5000"), agent))
                    .also { noteUsage(it.usage) }.releases.filter { packNamed(it.title, identity) }
                else -> null
            }
        } catch (error: Exception) { log("${indexer.name}: season search failed: ${error.message}"); null }
        if (found == null) return emptyList()
        if (seasonCache.size > 50) seasonCache.clear()
        seasonCache[key] = now() to found
        writeSeason(key, found)
        return found
    }

    private fun seasonFile(key: String): java.io.File? = diskDir?.let { dir ->
        val name = java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        java.io.File(dir, "$name.json")
    }

    /** A season search kept on disk within [SEASON_CACHE_MS]: (when, releases). */
    private fun readSeason(key: String): Pair<Long, List<Release>>? = runCatching {
        val file = seasonFile(key)?.takeIf { it.isFile } ?: return null
        val json = org.json.JSONObject(file.readText())
        val at = json.getLong("at")
        if (now() - at >= SEASON_CACHE_MS) { file.delete(); return null }
        val array = json.getJSONArray("releases")
        val releases = (0 until array.length()).map { index -> array.getJSONObject(index).let { item ->
            Release(item.getString("title"), item.getString("link"), item.optLong("size", -1L).takeIf { it > 0 },
                item.optLong("posted", -1L).takeIf { it > 0 }, item.optInt("grabs", -1).takeIf { it >= 0 },
                item.optString("languages").split(',').filter { it.isNotBlank() }, item.optString("source"), item.optString("via"))
        } }
        // Files written before failures stopped being kept hold a bare empty array with no "answered" mark: that
        // empty may be a failure, so it is asked again rather than trusted. A kept empty answer carries the mark.
        if (releases.isEmpty() && !json.optBoolean("answered", false)) { file.delete(); return null }
        at to releases
    }.getOrNull()

    private fun writeSeason(key: String, releases: List<Release>) {
        val file = seasonFile(key) ?: return
        runCatching {
            file.parentFile?.mkdirs()
            val array = org.json.JSONArray()
            releases.take(100).forEach { array.put(org.json.JSONObject().put("title", it.title).put("link", it.link).put("size", it.size ?: -1L)
                .put("posted", it.postedAt ?: -1L).put("grabs", it.grabs ?: -1).put("languages", it.languages.joinToString(",")).put("source", it.source).put("via", it.via)) }
            // "answered" marks a real answer (empty or not); a failed search never reaches this write.
            file.writeText(org.json.JSONObject().put("at", now()).put("releases", array).put("answered", true).toString())
            // Old seasons go; the folder never holds more than the last 200.
            file.parentFile?.listFiles()?.sortedByDescending { it.lastModified() }?.drop(200)?.forEach { it.delete() }
        }
    }

    /**
     * A free-text search by release name, for titles no catalog has (sports events, concerts, specials). [category] is a
     * Newznab category ("2000" movies, "5000" TV, "5060" sports) or null for every category the indexer allows,
     * adult ones included when the viewer's indexer account shows them.
     */
    fun searchText(indexer: NewznabIndexer, query: String, category: String?, agent: String, newsProvider: String = "",
                   noteUsage: (String) -> Unit = {}): List<SourceItem> = searchTextPage(indexer, query, category, 0, agent, newsProvider, noteUsage).first

    /** [searchText] from result [offset] (0, 100, 200…), and whether the indexer's page was full (so there may be more). */
    fun searchTextPage(indexer: NewznabIndexer, query: String, category: String?, offset: Int, agent: String, newsProvider: String = "",
                       noteUsage: (String) -> Unit = {}): Pair<List<SourceItem>, Boolean> {
        // A hyphen inside a word ("Spider-Man") is a space; one starting a word ("-cam") still leaves it out.
        val text = query.trim().replace(Regex("(?<=[\\p{L}\\p{N}])-+(?=[\\p{L}\\p{N}])"), " ").take(200)
        if (text.isEmpty()) return emptyList<SourceItem>() to false
        val answer = parse(get(address(indexer, "t=search&q=${Net.encode(text)}" + (category?.let { "&cat=$it" } ?: "") +
            (if (offset > 0) "&offset=$offset" else "")), agent))
        noteUsage(answer.usage)
        return links(indexer, answer.releases, newsProvider) to (answer.releases.size >= PAGE)
    }

    /**
     * [pack]: these are season packs, played at that episode; their size badge shows the pack and its share per episode
     * ([episodes] in the season, when known), and sorting and the autoplay size limit use that share.
     */
    private fun links(indexer: NewznabIndexer, releases: List<Release>, newsProvider: String, pack: Pair<Int, Int>? = null,
                      episodes: Int? = null): List<SourceItem> {
        return releases.take(MAX_LINKS).map { release ->
            val age = release.postedAt?.let { ((now() - it) / 86_400_000L).coerceAtLeast(0) }
            val share = if (pack != null && episodes != null && release.size != null) release.size / episodes else release.size
            SourceItem(title = release.title.take(500), provider = indexer.name, directUrl = UsenetLinks.mark(release.link, pack),
                sizeBytes = share, qualityHeight = SourceMetadata.qualityHeight(release.title), grabs = release.grabs?.takeIf { it > 0 }, usenet = true, indexer = indexer.name, newsProvider = newsProvider, ageDays = age,
                // Through NZBHydra2 or Prowlarr: the indexer behind it, named and with its logo beside the aggregator's.
                tracker = release.source, aggregator = release.via,
                seasonPack = pack != null, packBytes = release.size.takeIf { pack != null },
                detail = listOfNotNull("Usenet", indexer.name, age?.let { if (it == 0L) L10n.tr(R.string.t_today_lower, "today") else if (it == 1L) L10n.tr(R.string.t_1_day_old, "1 day old") else L10n.tr(R.string.t_x_days_old, "%1\$s days old", it) },
                    release.grabs?.takeIf { it > 0 }?.let { "$it grabs" },
                    // The indexer's language tag goes in the detail, where the language sort and badges read it: a
                    // "MULTi" release the indexer knows is Spanish then counts as Spanish.
                    release.languages.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "🌐 ")).joinToString(" · "))
        }
    }

    /** Checks the address and key with a capabilities request; returns a line for the viewer. */
    fun test(indexer: NewznabIndexer, agent: String): String {
        val text = get(address(indexer, "t=caps"), agent)
        error(text)?.let { throw ApiException(0, it) }
        if ("<caps" !in text) throw ApiException(0, L10n.tr(R.string.t_this_address_didn_t_answer_like, "This address didn't answer like a Newznab indexer."))
        capsCache.remove(connectionKey(indexer))
        val movie = supported(text, "movie-search"); val tv = supported(text, "tv-search")
        fun by(id: Boolean) = if (id) L10n.tr(R.string.t_by_imdb_id, "IMDb id") else L10n.tr(R.string.t_by_name, "name")
        return L10n.tr(R.string.t_connected_movies_by_x_shows_by_x, "Connected · movies by %1\$s · shows by %2\$s", by("imdbid" in movie), by("imdbid" in tv))
    }

    private fun caps(indexer: NewznabIndexer, agent: String): Caps {
        capsCache[connectionKey(indexer)]?.let { return it }
        val text = try { get(address(indexer, "t=caps"), agent) } catch (_: Exception) { "" }
        // An indexer that won't describe itself is asked by name only this time. A failed answer is not kept,
        // so the next search asks again instead of losing IMDb-id search until the app restarts.
        val caps = Caps(supported(text, "movie-search"), supported(text, "tv-search"))
        if ("<caps" in text) capsCache[connectionKey(indexer)] = caps
        return caps
    }

    private fun supported(caps: String, tag: String): Set<String> {
        val element = Regex("<$tag\\b[^>]*>").find(caps)?.value ?: return emptySet()
        if (Regex("available=\"no\"", RegexOption.IGNORE_CASE).containsMatchIn(element)) return emptySet()
        return Regex("supportedParams=\"([^\"]*)\"").find(element)?.groupValues?.get(1)?.split(',')?.map { it.trim().lowercase(Locale.ROOT) }?.toSet().orEmpty()
    }

    internal fun parse(text: String): Answer {
        error(text)?.let { throw ApiException(0, it) }
        val releases = ArrayList<Release>()
        var at = 0
        while (releases.size < 300) {
            val open = text.indexOf("<item", at); if (open < 0) break
            val close = text.indexOf("</item>", open); if (close < 0) break
            val item = text.substring(open, close)
            at = close + 7
            // XML attribute order, quote style and namespace prefixes are not fixed by XML.
            val attributes = Regex("""<(?:[\w.-]+:)?attr\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(item).mapNotNull { tag ->
                fun field(key: String) = Regex("""\b$key\s*=\s*(["'])(.*?)\1""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                    .find(tag.value)?.groupValues?.get(2)?.let(::unescape)?.trim()
                val key = field("name")?.lowercase(Locale.ROOT) ?: return@mapNotNull null
                key to field("value").orEmpty()
            }.toList()
            fun attribute(name: String) = attributes.firstOrNull { it.first == name }?.second
            // A password flag is not a failure: the downloaded NZB may supply its password.
            val title = Regex("(?s)<title>(.*?)</title>").find(item)?.groupValues?.get(1)?.let(::unescape)?.trim().orEmpty()
            val enclosure = Regex("<enclosure\\b[^>]*>").find(item)?.value
            val link = (enclosure?.let { Regex("\\burl=\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
                ?: Regex("(?s)<link>(.*?)</link>").find(item)?.groupValues?.get(1))?.let(::unescape)?.trim().orEmpty()
            if (title.isEmpty() || !(link.startsWith("https://") || link.startsWith("http://"))) continue
            val size = attribute("size")?.toLongOrNull() ?: enclosure?.let { Regex("\\blength=\"(\\d+)\"").find(it)?.groupValues?.get(1)?.toLongOrNull() }
            val posted = (attribute("usenetdate") ?: Regex("<pubDate>(.*?)</pubDate>").find(item)?.groupValues?.get(1))?.let(::date)
            val languages = attributes.filter { it.first == "language" || it.first == "audio_language" }
                .flatMap { it.second.split(Regex("\\s*(?:[,/|]|\\s-\\s)\\s*")) }.map { it.trim() }
                .filter { it.length in 2..30 && !it.equals("unknown", true) }.distinct()
            // Through an aggregator: NZBHydra2 adds the indexer as an attribute, Prowlarr as its own tag.
            val hydra = attribute("hydraindexername")?.trim()
            val prowlarr = Regex("(?s)<prowlarrindexer\\b[^>]*>(.*?)</prowlarrindexer>").find(item)?.groupValues?.get(1)?.let(::unescape)?.trim()
            val via = when { hydra != null -> AddonBadges.NZBHYDRA2; prowlarr != null -> AddonBadges.PROWLARR_INDEXER; else -> "" }
            releases += Release(title, link, size?.takeIf { it > 0 }, posted, attribute("grabs")?.toIntOrNull(), languages,
                (hydra ?: prowlarr).orEmpty().take(40), via,
                imdb = (attribute("imdb") ?: attribute("imdbid"))?.removePrefix("tt")?.takeIf { it.length in 1..10 && it.all(Char::isDigit) && it.trimStart('0').isNotEmpty() }
                    ?.let { "tt" + it.trimStart('0').padStart(7, '0') }.orEmpty(),
                tmdb = (attribute("tmdb") ?: attribute("tmdbid"))?.takeIf { it.length in 1..9 && it.all(Char::isDigit) && it.trimStart('0').isNotEmpty() }.orEmpty(),
                tvdb = (attribute("tvdbid") ?: attribute("tvdb"))?.takeIf { it.length in 1..9 && it.all(Char::isDigit) && it.trimStart('0').isNotEmpty() }.orEmpty(),
                adult = attributes.any { it.first == "category" && it.second.length == 4 && it.second.startsWith("6") })
        }
        val limits = Regex("<(?:newznab:)?apilimits\\b[^>]*>").find(text)?.value
        fun limit(name: String) = limits?.let { Regex("\\b$name=\"(\\d+)\"").find(it)?.groupValues?.get(1) }
        val usage = listOfNotNull(limit("apicurrent")?.let { used -> "API $used" + (limit("apimax")?.let { "/$it" } ?: "") },
            limit("grabcurrent")?.let { used -> "grabs $used" + (limit("grabmax")?.let { "/$it" } ?: "") }).joinToString(" · ")
        return Answer(releases, usage)
    }

    /** `<error code="100" description="Incorrect user credentials"/>`, in words for the viewer. */
    private fun error(text: String): String? {
        val element = Regex("<error\\b[^>]*>").find(text.take(2000))?.value ?: return null
        val code = Regex("code=\"(\\d+)\"").find(element)?.groupValues?.get(1)?.toIntOrNull()
        val described = Regex("description=\"([^\"]*)\"").find(element)?.groupValues?.get(1)?.let(::unescape)?.take(120).orEmpty()
        return when (code) {
            100, 101, 102 -> L10n.tr(R.string.t_the_indexer_didn_t_accept_this, "The indexer didn't accept this API key.")
            429, 500 -> L10n.tr(R.string.t_the_indexer_s_daily_limit_is, "The indexer's daily limit is used up.")
            else -> L10n.tr(R.string.t_the_indexer_answered_x, "The indexer answered: %1\$s", described.ifBlank { "error $code" })
        }
    }

    private fun date(value: String): Long? = try { SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss Z", Locale.US).parse(value.trim())?.time } catch (_: Exception) { null }

    private fun unescape(value: String): String {
        val plain = value.trim().let { if (it.startsWith("<![CDATA[") && it.endsWith("]]>")) return it.substring(9, it.length - 3) else it }
        return if ('&' !in plain) plain else plain.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&#039;", "'").replace("&amp;", "&")
    }

    companion object {
        /** Extra searches for the audio language, per indexer and title: each costs one of the indexer's API hits. */
        const val MAX_LOCAL_SEARCHES = 5
        /** The id search reads this many results at most (three pages) when the viewer wants another audio language. */
        const val MAX_ID_RESULTS = 300
        /** Links one indexer answer may give. */
        const val MAX_LINKS = 400
        /** Logcat (tag PovUsenetSearch): each query an indexer was asked (never the API key) and how many results came back. */
        internal fun log(message: String) { runCatching { dev.pov.tv.DiagLog.i("PovUsenetSearch", message) } }
        /** An indexer's caches key on its connection, not its id alone: editing its address or key keeps the id. */
        internal fun connectionKey(indexer: NewznabIndexer) = "${indexer.id}|${indexer.url}|${indexer.apiKey}"
        private val capsCache = ConcurrentHashMap<String, Caps>()
        /** Season searches per indexer, show and season: (when, releases). */
        private val seasonCache = ConcurrentHashMap<String, Pair<Long, List<Release>>>()
        /** Kept 3 days: a season's packs change little, but an airing season gets new ones when it ends. */
        private const val SEASON_CACHE_MS = 3 * 24 * 60 * 60 * 1000L
        /** Where season searches are kept between app runs (set by the app; null keeps them in memory only, as in tests). */
        @Volatile var diskDir: java.io.File? = null
        private val EPISODE = Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]?e(\\d{1,3})(?!\\d)")

        /** Results asked for per request (the most most indexers give). */
        const val PAGE = 100

        internal fun address(indexer: NewznabIndexer, parameters: String) =
            "${indexer.url}?$parameters&extended=1&limit=$PAGE" + if (indexer.apiKey.isBlank()) "" else "&apikey=${Net.encode(indexer.apiKey)}"

        internal fun episodeOf(title: String): Pair<Int, Int>? = EPISODE.find(title)?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

        private fun normalize(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT).replace("&", " and ").replace(Regex("['’]"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

        /** A name search matches loosely: the release must start with the title, then the year (a movie) or go on to its episode. */
        internal fun named(release: String, identity: PlaybackIdentity, year: Int?): Boolean {
            val name = normalize(release); val title = normalize(identity.title).removePrefix("the ")
            if (title.isBlank()) return false
            // A leading "The" may be dropped only when the title has one ("Dark" must not take "The.Dark.S01E02").
            val candidates = if (normalize(identity.title).startsWith("the ")) listOf(name, name.removePrefix("the ")) else listOf(name)
            val rest = candidates.firstNotNullOfOrNull { candidate ->
                when { candidate == title -> ""; candidate.startsWith("$title ") -> candidate.substring(title.length + 1); else -> null }
            } ?: return false
            if (identity.type == "series") return Regex("^(?:(?:19|20)\\d\\d )?s\\d{1,2} ?e\\d{1,3}").containsMatchIn(rest)
            val stated = Regex("^((?:19|20)\\d\\d)(?!\\d)").find(rest)?.groupValues?.get(1)?.toInt()
            return if (stated != null) year == null || kotlin.math.abs(stated - year) <= 1 else year == null
        }

        /** A name-searched season pack: the release starts with the title, then (maybe a year and) the season. */
        internal fun packNamed(release: String, identity: PlaybackIdentity): Boolean {
            val name = normalize(release); val title = normalize(identity.title).removePrefix("the ")
            if (title.isBlank()) return false
            val candidates = if (normalize(identity.title).startsWith("the ")) listOf(name, name.removePrefix("the ")) else listOf(name)
            val rest = candidates.firstNotNullOfOrNull { candidate -> if (candidate.startsWith("$title ")) candidate.substring(title.length + 1) else null } ?: return false
            return Regex("^(?:(?:19|20)\\d\\d )?(?:s\\d{1,2}|seasons? ?\\d{1,2}|complete)").containsMatchIn(rest)
        }

        /** [ApiException.errorKey] of a request that got no answer at all (refused, timed out, no route). */
        const val UNREACHABLE = "unreachable"

        /** A plain GET over HTTP or HTTPS (a home NZBHydra2 is usually plain HTTP), capped at [limit] bytes. */
        fun fetch(address: String, agent: String, limit: Int): String {
            val url = try { URL(address) } catch (_: Exception) { throw ApiException(0, L10n.tr(R.string.t_the_indexer_address_is_invalid, "The indexer address is invalid.")) }
            if (url.protocol != "https" && url.protocol != "http") throw ApiException(0, L10n.tr(R.string.t_the_indexer_address_is_invalid, "The indexer address is invalid."))
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 12_000; connection.readTimeout = 25_000; connection.useCaches = false
                connection.setRequestProperty("User-Agent", agent)
                connection.setRequestProperty("Accept", "*/*")
                val status = connection.responseCode
                if (status !in 200..299) throw ApiException(status, when (status) {
                    401, 403 -> L10n.tr(R.string.t_the_indexer_refused_the_request_check, "The indexer refused the request. Check the API key.")
                    429 -> L10n.tr(R.string.t_the_indexer_s_limit_is_used, "The indexer's limit is used up for now.")
                    else -> L10n.tr(R.string.t_the_indexer_answered_with_error_x, "The indexer answered with error %1\$s.", status)
                })
                val out = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (out.size() + count > limit) throw ApiException(0, L10n.tr(R.string.t_the_indexer_s_answer_is_too, "The indexer's answer is too large."))
                        out.write(buffer, 0, count)
                    }
                }
                return out.toString("UTF-8")
            } catch (error: ApiException) { throw error
            } catch (error: IOException) { throw ApiException(0, L10n.tr(R.string.t_the_indexer_couldn_t_be_reached, "The indexer couldn't be reached."), UNREACHABLE)
            } finally { connection.disconnect() }
        }
    }
}

/** Marks a link as an NZB to stream from the viewer's news providers, so the player doesn't open it as a video file. */
object UsenetLinks {
    private const val MARK = "#pov-nzb"
    /** [episode]: a season pack's link says which episode of it to play ("#pov-nzb;s=1;e=5"). */
    fun mark(link: String, episode: Pair<Int, Int>? = null) =
        link.substringBefore('#') + MARK + (episode?.let { (season, number) -> ";s=$season;e=$number" } ?: "")
    fun isNzb(address: String) = address.substringAfterLast('#', "").let { it == MARK.drop(1) || it.startsWith(MARK.drop(1) + ";") }
    fun nzbAddress(address: String) = address.substringBefore(MARK)
    /** The NZB itself, the same for every episode of a pack: what its download is cached and counted under. */
    fun nzbKey(address: String) = nzbAddress(address) + MARK
    /** The episode a season pack's link plays, or null for an ordinary link. */
    fun episode(address: String): Pair<Int, Int>? {
        if (!isNzb(address)) return null
        val tail = address.substringAfterLast('#')
        val season = Regex(";s=(\\d{1,3})").find(tail)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val number = Regex(";e=(\\d{1,4})").find(tail)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return season to number
    }
}

/**
 * A title as plain words for an indexer's text search: many read "-word" as "leave this word out" (so "Spider-Man"
 * searched "Spider" without "Man"), and file names drop the punctuation anyway ("Ocean's" is "Oceans" there).
 */
internal fun searchWords(title: String): String = title.replace(Regex("['’]"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
