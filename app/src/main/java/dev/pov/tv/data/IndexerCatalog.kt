package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Usenet Catalog: "New movies / New shows on your indexers". Asks each chosen Newznab indexer for its latest posts
 * (no search words), turns them into titles and keeps the answer for an hour, so opening Home costs at most [PAGES]
 * searches per indexer, catalog and hour. The daily limits count these searches too.
 */
internal class IndexerCatalog private constructor(val type: String) {
    private val movies = type == "movie"
    /** The Home row's id; never rename, saved orders refer to it. */
    val row = "$ROWS$type"

    private class Kept(val setup: String, val at: Long, val items: List<MediaItemData>)
    private class Post(val imdb: String, val tmdb: String, val tvdb: String, val name: String, val year: Int, val at: Long)
    @Volatile private var kept: Kept? = null
    private var running: Pair<String, Future<List<MediaItemData>>>? = null
    private var failedAt = 0L
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "indexer-$type").apply { isDaemon = true } }

    private fun setup(store: SecureStore) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(indexers(store).joinToString("\n") { Newznab.connectionKey(it) }.toByteArray()).take(12).joinToString("") { "%02x".format(it) }

    /** Refresh in the menu: the next look asks the indexers again. */
    fun forget() { synchronized(this) { kept = null; failedAt = 0L }; runCatching { file()?.delete() } }

    /**
     * The titles, newest post first. Waits up to [waitMs] for a new round; past that an older list is given, or null
     * when there is none yet (the round goes on behind the scenes). Call on a worker.
     */
    fun items(store: SecureStore, catalog: CatalogApi, ids: CatalogAddons, waitMs: Long): List<MediaItemData>? {
        if (indexers(store).isEmpty()) return emptyList()
        val setup = setup(store)
        val have = (kept ?: read()?.also { kept = it })?.takeIf { it.setup == setup }
        if (have != null && System.currentTimeMillis() - have.at in 0 until KEEP_MS) return shown(store, have.items)
        val task = synchronized(this) {
            running?.takeIf { it.first == setup && !it.second.isDone }?.second ?: run {
                if (have != null && System.currentTimeMillis() - failedAt < RETRY_MS) return shown(store, have.items)
                worker.submit(Callable { load(store, setup, catalog, ids) }).also { running = setup to it }
            }
        }
        // An hour-old list shows at once; the new one is there the next time.
        if (have != null) return shown(store, have.items)
        return try { shown(store, task.get(waitMs, TimeUnit.MILLISECONDS)) }
            catch (_: TimeoutException) {
                // The worker takes one job at a time: this runs right after the round.
                worker.execute { if (kept?.setup == setup) onLate?.invoke() }
                null
            }
            catch (error: java.util.concurrent.ExecutionException) { throw error.cause as? Exception ?: error }
    }

    private fun shown(store: SecureStore, items: List<MediaItemData>): List<MediaItemData> {
        if (!recentOnly(store)) return items
        val from = LocalDate.now().year - 1
        return items.filter { item ->
            val years = Regex("\\d{4}").findAll(item.year).map { it.value.toInt() }.toList()
            // An older show still counts while it is running ("2019–").
            val running = !movies && years.size == 1 && item.year.trim().lastOrNull() in setOf('-', '–', '—')
            running || (years.lastOrNull() ?: 0) >= from
        }
    }

    private fun load(store: SecureStore, setup: String, catalog: CatalogApi, ids: CatalogAddons): List<MediaItemData> {
        val config = NewznabIndexers(store)
        val agent = UsenetHeaders.query({ store.get(it) })
        val client = Newznab()
        val pool = Executors.newFixedThreadPool(6) { Thread(it, "indexer-$type-ask").apply { isDaemon = true } }
        try {
            val problems = java.util.Collections.synchronizedList(ArrayList<String>())
            val posts = indexers(store).map { indexer -> pool.submit(Callable {
                val found = ArrayList<Newznab.Release>()
                for (page in 0 until PAGES) {
                    if (config.exhausted(indexer)) { if (page == 0) problems += "${indexer.name}: today's searches are used"; break }
                    config.noteSearch(indexer.id)
                    val answer = try { client.latest(indexer, type, agent, page * Newznab.PAGE) }
                        catch (error: Exception) { if (page == 0) problems += "${indexer.name}: ${error.message}"; break }
                    runCatching { config.noteUsage(indexer.id, answer.usage) }
                    found += answer.releases
                    if (answer.releases.size < Newznab.PAGE) break
                }
                Newznab.log("${indexer.name}: latest $type → ${found.size} posts, ${found.count { it.imdb.isNotEmpty() }} with IMDb, ${found.count { it.tmdb.isNotEmpty() }} with TMDB")
                found
            }) }.flatMap { runCatching { it.get() }.getOrDefault(ArrayList()) }.filterNot { it.adult || movies && Newznab.episodeOf(it.title) != null }
            if (posts.isEmpty() && problems.isNotEmpty()) throw IllegalStateException(problems.joinToString("\n"))
            // One entry per film, at its newest post.
            val titles = posts.sortedByDescending { it.postedAt ?: 0L }.mapNotNull(::post)
                .distinctBy { post ->
                    // A show's posts carry different kinds of id, but all start with its name.
                    if (!movies && post.name.isNotEmpty()) "${plain(post.name)}|${post.year}"
                    else post.imdb.ifEmpty { post.tmdb.ifEmpty { post.tvdb.ifEmpty { "${plain(post.name)}|${post.year}" } } }
                }
            var names = 0
            val wanted = titles.filter { it.imdb.isNotEmpty() || it.tmdb.isNotEmpty() || names++ < (if (movies) MAX_NAMES else MAX_SHOW_NAMES) }.take(MAX_TITLES)
            val items = wanted.map { post -> pool.submit(Callable { runCatching { title(post, catalog, ids) }.getOrNull() }) }
                .mapNotNull { runCatching { it.get() }.getOrNull() }.filter { it.poster.isNotBlank() }.distinctBy { it.imdbId }
            Newznab.log("latest $type: ${posts.size} posts → ${titles.size} titles → ${items.size} shown")
            // Nothing recognised is not kept: a metadata hiccup must not empty the row for an hour.
            if (items.isNotEmpty()) Kept(setup, System.currentTimeMillis(), items).let { kept = it; write(it); round++ } else failedAt = System.currentTimeMillis()
            return items
        } catch (error: Exception) { failedAt = System.currentTimeMillis(); throw error
        } finally { pool.shutdownNow() }
    }

    private fun post(release: Newznab.Release): Post? {
        if (!movies) {
            // What stands before S01E02, S01 or an air date is the show, maybe with its first year ("The.Office.2005.S01").
            val before = EPISODE.find(release.title)?.let { release.title.substring(0, it.range.first) }.orEmpty().replace(Regex("[._(\\[\\])]+"), " ").trim()
            val year = Regex(" ((?:19|20)\\d\\d)$").find(before)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val name = if (year == 0) before else before.dropLast(5).trim()
            if (release.imdb.isEmpty() && release.tmdb.isEmpty() && release.tvdb.isEmpty() && name.length < 2) return null
            return Post(release.imdb, release.tmdb, release.tvdb, name, year, release.postedAt ?: 0L)
        }
        // The last year in the name is the film's ("2012.2009.1080p"); what stands before it is the title.
        val match = YEAR.findAll(release.title).lastOrNull { it.range.first > 1 }
        val name = match?.let { release.title.substring(0, it.range.first) }.orEmpty().replace(Regex("[._(\\[]+"), " ").trim()
        val year = match?.value?.toIntOrNull() ?: 0
        if (release.imdb.isEmpty() && release.tmdb.isEmpty() && (name.length < 2 || year == 0)) return null
        return Post(release.imdb, release.tmdb, "", name, year, release.postedAt ?: 0L)
    }

    private fun title(post: Post, catalog: CatalogApi, ids: CatalogAddons): MediaItemData? {
        fun details(imdb: String) = catalog.details(MediaItemData(imdb, type, "")).copy(episodes = emptyList())
        val imdb = post.imdb.ifEmpty { post.tmdb.takeIf { it.isNotEmpty() }?.let { ids.imdbFromTmdb(type, it) }
            ?: post.tvdb.takeIf { it.isNotEmpty() }?.let(ids::imdbFromTvdb).orEmpty() }
        // An indexer's id can be an episode's or a wrong one: the name is tried then.
        if (IMDB.matches(imdb)) runCatching { details(imdb) }.getOrNull()?.let { return it }
        if (post.name.isEmpty() || movies && post.year == 0) return null
        // Without an id only the very same name (and year) will do; anything less certain is left out.
        val same = catalog.search(post.name, type).filter { plain(it.title) == plain(post.name) && (post.year == 0 || it.year.take(4).toIntOrNull() == post.year) }
        if (movies) return same.firstOrNull()
        // Two shows of one name can't be told apart. The search gives only the first year; the details say if it is running.
        return same.distinctBy { it.imdbId }.singleOrNull()?.let { runCatching { details(it.imdbId) }.getOrDefault(it) }
    }

    private fun plain(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        .lowercase(Locale.ROOT).replace("&", " and ").replace(Regex("['’]"), "").replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    // Public catalog data only: no indexer addresses, release names or keys.
    private fun file() = dir?.let { File(it, "indexer_$type.json") }
    private fun write(value: Kept) { runCatching {
        val items = JSONArray()
        value.items.forEach { items.put(JSONObject().put("id", it.imdbId).put("title", it.title).put("year", it.year).put("poster", it.poster)
            .put("background", it.background).put("description", it.description).put("genres", JSONArray(it.genres)).put("runtime", it.runtime).put("rating", it.rating)) }
        file()?.writeText(JSONObject().put("setup", value.setup).put("at", value.at).put("items", items).toString())
    } }
    private fun read(): Kept? = runCatching {
        val root = JSONObject(file()!!.readText()); val items = root.getJSONArray("items")
        Kept(root.getString("setup"), root.getLong("at"), (0 until items.length()).map { index -> items.getJSONObject(index).let { item ->
            val genres = item.optJSONArray("genres") ?: JSONArray()
            MediaItemData(item.getString("id"), type, item.getString("title"), item.optString("year"), item.optString("poster"), item.optString("background"),
                item.optString("description"), (0 until genres.length()).map { genres.optString(it) }, item.optString("runtime"), item.optString("rating")) } })
    }.getOrNull()

    companion object {
        const val ROWS = "indexers:"
        val MOVIES = IndexerCatalog("movie")
        val SHOWS = IndexerCatalog("series")
        val ALL = listOf(MOVIES, SHOWS)
        fun of(row: String) = ALL.firstOrNull { it.row == row }
        /** "false" shows old films and ended shows posted again too. */
        const val RECENT_ONLY = "indexer_movies.recent_only"
        /** Per indexer id: "true" or "false" once the viewer chose; else every indexer but the backup-only ones. */
        private const val USE = "indexer_catalog.use."
        private const val PAGES = 2
        private const val KEEP_MS = 60 * 60_000L
        /** After a failed round, this long before the indexers are asked again. */
        private const val RETRY_MS = 5 * 60_000L
        private const val MAX_TITLES = 80
        /** Releases without an id, looked up by name: each is one more catalog search. */
        private const val MAX_NAMES = 20
        private const val MAX_SHOW_NAMES = 50
        private val IMDB = Regex("tt\\d{7,10}")
        private val YEAR = Regex("(?<=[ ._(\\[])((?:19|20)\\d\\d)(?=[ ._)\\]]|$)")
        private val EPISODE = Regex("(?i)[ ._\\-(\\[]+(?:s\\d{1,2}(?:[ ._-]?e\\d{1,4}|(?![a-z0-9]))|(?:19|20)\\d\\d[ ._-]\\d\\d[ ._-]\\d\\d(?!\\d))")

        @Volatile var dir: File? = null
        /** Counts finished rounds, so a Home kept from before one is drawn again. */
        @Volatile var round = 0
            private set
        /** Told when a round ends that Home could not wait for. */
        @Volatile var onLate: (() -> Unit)? = null

        /** The indexers that can be chosen: switched on, and able to list posts without search words. */
        fun available(store: SecureStore): List<NewznabIndexer> = runCatching { NewznabIndexers(store).load() }.getOrDefault(emptyList())
            .filter { it.enabled && !EasynewsIndexer.isEasynews(it) }
        fun uses(store: SecureStore, indexer: NewznabIndexer) = when (store.get(USE + indexer.id)) { "true" -> true; "false" -> false; else -> !indexer.backupOnly }
        fun setUses(store: SecureStore, indexer: NewznabIndexer, on: Boolean) = store.put(USE + indexer.id, if (on) "true" else "false")
        fun indexers(store: SecureStore) = available(store).filter { uses(store, it) }
        fun recentOnly(store: SecureStore) = store.get(RECENT_ONLY) != "false"
        /** Changes with the chosen indexers and options, so saved Home rows refresh. */
        fun revision(store: SecureStore) = indexers(store).joinToString(",") { it.id } + "|" + recentOnly(store)
    }
}
