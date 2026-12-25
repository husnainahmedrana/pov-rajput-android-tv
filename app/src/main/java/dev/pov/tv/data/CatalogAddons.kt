package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A filter the add-on insists on (usually a genre), with the values it accepts. */
internal data class AddonFilter(val name: String, val options: List<String>)

/**
 * One catalog an add-on offers, e.g. AIOMetadata's "Trending Netflix". [extra] is the filter value a row always sends
 * ("genre=Action") for catalogs that require one; [filter] is only set while the viewer picks rows. Movie and series
 * catalogs are Home rows of IMDb titles; `tv` catalogs are live channels for the Live TV tab ([genres] are their
 * categories); any other type ("other", "anime"…) is a row of add-on titles that only that add-on can open and play.
 */
internal data class AddonCatalog(val type: String, val id: String, val name: String, val extra: String = "", val filter: AddonFilter? = null,
                                 val genres: List<String> = emptyList(), val needsGenre: Boolean = false) {
    /** The same catalog with one of its filter's values chosen, as its own row ("Top · Movies · Action"). */
    fun withValue(value: String): AddonCatalog = copy(extra = "${filter?.name ?: "genre"}=$value", name = "$name · $value".take(100), filter = null)
    /** Live channels, shown in the Live TV tab instead of on Home. */
    /** Live channels or live events (sports add-ons list their matches as "sport"): Live TV, not Home rows. */
    val live: Boolean get() = type == CatalogAddons.LIVE || type.lowercase() in CatalogAddons.LIVE_EVENT_TYPES
    /** IMDb movies and shows, which use the app's own details, links and trackers. */
    val native: Boolean get() = type == "movie" || type == "series"
}

/** A Stremio catalog add-on the viewer added, with the catalogs they picked for Home. */
internal data class CatalogAddon(val id: String, val name: String, val address: String, val catalogs: List<AddonCatalog>)

/**
 * User catalog add-ons (AIOMetadata and other Stremio catalog add-ons). Their addresses often hold private
 * configuration, so they are kept in SecureStore like source providers. Network calls run on a worker.
 */
internal class CatalogAddons(
    private val get: (String) -> String,
    private val put: (String, String) -> Unit,
    private val fetch: (String) -> JSONObject = { Net.json(it) },
    /** The viewer's TMDB key, when set: the quickest way to find the IMDb id of a title an add-on names by TMDB id. */
    private val tmdbKey: () -> String = { "" },
    private val tmdbGet: (String, Map<String, String>) -> String = { url, headers -> Net.raw(url, "GET", headers) },
) {
    constructor(store: SecureStore) : this({ store.get(it) }, { key, value -> store.put(key, value) }, tmdbKey = { store.get(TMDB_KEY) })

    fun load(): List<CatalogAddon> = try {
        val saved = get(KEY)
        if (saved.isBlank()) emptyList() else JSONArray(saved).let { array ->
            // One unreadable entry must not hide the rest: a later save writes back only what load returned,
            // so dropping everything here would delete the saved add-ons for good.
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::addon) }
        }
    } catch (_: Exception) { emptyList() }

    private fun addon(item: JSONObject): CatalogAddon? = runCatching {
        CatalogAddon(item.getString("id"), item.getString("name"), item.getString("address"),
            item.optJSONArray("catalogs")?.let { catalogs ->
                (0 until catalogs.length()).mapNotNull { catalogs.optJSONObject(it)?.let(::catalog) }
            }.orEmpty())
    }.getOrNull()

    private fun catalog(c: JSONObject): AddonCatalog? = runCatching {
        AddonCatalog(c.getString("type"), c.getString("id"), c.getString("name"), c.optString("extra"),
            genres = c.optJSONArray("genres")?.let { list -> (0 until list.length()).map(list::optString).filter(String::isNotBlank) }.orEmpty(),
            needsGenre = c.optBoolean("needsGenre"))
    }.getOrNull()

    /**
     * The live catalog [catalogId] of add-on [addonId] with fresh [genres], saved only when they changed.
     * A source's categories are read again whenever its channel list is downloaded (playlists rename groups
     * in place), so the saved list must follow or the picker names groups no channel is in any more.
     * Runs on download threads too: the load-compare-save is one step under a shared lock.
     */
    fun refreshLiveGenres(addonId: String, catalogId: String, genres: List<String>): Boolean = synchronized(GENRE_LOCK) {
        val saved = load()
        val updated = saved.map { addon ->
            if (addon.id != addonId) addon else addon.copy(catalogs = addon.catalogs.map { catalog ->
                if (catalog.id == catalogId && catalog.live) catalog.copy(genres = genres) else catalog
            })
        }
        if (updated == saved) false else { save(updated); true }
    }

    fun save(addons: List<CatalogAddon>) {
        require(addons.size <= MAX) { "You can add up to $MAX catalog add-ons." }
        put(KEY, JSONArray().apply {
            addons.forEach { addon -> put(JSONObject().put("id", addon.id).put("name", addon.name).put("address", addon.address)
                .put("catalogs", JSONArray().apply { addon.catalogs.forEach { put(JSONObject().put("type", it.type).put("id", it.id).put("name", it.name).put("extra", it.extra)
                    .apply { if (it.genres.isNotEmpty()) put("genres", JSONArray(it.genres)); if (it.needsGenre) put("needsGenre", true) }) } })) }
        }.toString())
    }

    /** Reads an add-on's manifest: its name and the catalogs that can be Home rows or Live TV sources. */
    fun inspect(address: String): Pair<String, List<AddonCatalog>> {
        val base = SourceProviders.endpoint(address)
        val manifest = fetch("$base/manifest.json")
        val name = manifest.optString("name").trim().take(50).ifBlank { "Catalog add-on" }
        return name to parseCatalogs(manifest)
    }

    fun create(address: String, name: String, catalogs: List<AddonCatalog>) =
        CatalogAddon(UUID.randomUUID().toString(), name, SourceProviders.endpoint(address), catalogs)

    /** One page of a catalog; [skip] counts titles, as Stremio add-ons expect. Titles with no IMDb id to be found are left out. */
    fun items(addon: CatalogAddon, catalog: AddonCatalog, skip: Int = 0): List<MediaItemData> {
        // Add-on titles keep the add-on's own ids: only that add-on can open them.
        if (!catalog.native) return AddonContent(fetch).titles(addon, catalog, skip)
        val url = "${addon.address}/catalog/${catalog.type}/${Net.encode(catalog.id)}${extraPath(catalog.extra, skip)}.json"
        val answer = fetch(url)
        answer.optJSONArray("metas")?.let { metas -> withImdbIds(addon, catalog.type, metas) }
        return parser.parseCatalog(answer, catalog.type)
    }

    /**
     * Many add-ons name titles by TMDB or Kitsu id ("tmdb:550", "kitsu:1"), which the app can't play or look up. Each
     * such title gets its IMDb id written in, from TMDB (with the viewer's key), the add-on's own details for it, or
     * the Kitsu mapping; answers are remembered for the session, and titles none of them knows stay out as before.
     */
    private fun withImdbIds(addon: CatalogAddon, type: String, metas: JSONArray) {
        val missing = (0 until metas.length()).mapNotNull { metas.optJSONObject(it) }
            .filter { !IMDB.matches(it.optString("imdb_id")) && !IMDB.matches(it.optString("id")) && it.optString("id").isNotBlank() }
            .take(MAX_LOOKUPS)
        if (missing.isEmpty()) return
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(8, missing.size))
        try {
            val tasks = missing.map { meta -> meta to pool.submit(java.util.concurrent.Callable { imdbFor(addon, type, meta.optString("id")) }) }
            val until = System.nanoTime() + LOOKUP_BUDGET_NS
            tasks.forEach { (meta, task) ->
                val found = try { task.get(maxOf(1L, until - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS) } catch (_: Exception) { null }
                if (found != null) meta.put("imdb_id", found)
            }
        } finally { pool.shutdownNow() }
    }

    private fun imdbFor(addon: CatalogAddon, type: String, id: String): String? {
        val key = "${addon.address}|$type|$id"
        IDS[key]?.let { return it.takeIf(IMDB::matches) }
        val number = id.substringAfter(':', "").takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        val tmdb = tmdbKey().trim()
        val steps = listOf<() -> String?>(
            { if (id.startsWith("tmdb:") && number != null && tmdb.isNotBlank()) tmdbImdb(if (type == "movie") "movie" else "tv", number, tmdb) else null },
            { fetch("${addon.address}/meta/$type/${Net.encode(id)}.json").optJSONObject("meta")?.let { meta ->
                meta.optString("imdb_id").takeIf(IMDB::matches) ?: meta.optString("id").takeIf(IMDB::matches) } },
            { if (id.startsWith("kitsu:") && number != null) fetch("${AnimeCatalogApi.MAPPING_BASE}/meta/${if (type == "movie") "movie" else "series"}/kitsu:$number.json")
                .optJSONObject("meta")?.optString("imdb_id")?.takeIf(IMDB::matches) else null },
        )
        val found = steps.firstNotNullOfOrNull { step -> try { step() } catch (_: Exception) { null } }
        if (IDS.size > 5000) IDS.clear()
        IDS[key] = found ?: "-"
        return found
    }

    /** The IMDb id of the film or show TMDB knows as [tmdb], with the viewer's TMDB key (null without one). Kept once found. */
    fun imdbFromTmdb(type: String, tmdb: String): String? {
        val key = tmdbKey().trim()
        if (key.isBlank() || tmdb.isBlank() || !tmdb.all(Char::isDigit)) return null
        val remembered = "tmdb|$type|$tmdb"
        IDS[remembered]?.let { return it.takeIf(IMDB::matches) }
        val found = runCatching { tmdbImdb(if (type == "movie") "movie" else "tv", tmdb, key) }.getOrNull() ?: return null
        if (IDS.size > 5000) IDS.clear()
        IDS[remembered] = found
        return found
    }

    /** The IMDb id behind a show's TVDB number (indexers often give only that); needs the viewer's TMDB key. */
    fun imdbFromTvdb(tvdb: String): String? {
        val key = tmdbKey().trim()
        if (key.isBlank() || tvdb.isBlank() || !tvdb.all(Char::isDigit)) return null
        val remembered = "tvdb|$tvdb"
        IDS[remembered]?.let { return it.takeIf(IMDB::matches) }
        val bearer = key.startsWith("eyJ")
        val url = "https://api.themoviedb.org/3/find/$tvdb?external_source=tvdb_id" + if (bearer) "" else "&api_key=${Net.encode(key)}"
        val show = runCatching { JSONObject(tmdbGet(url, if (bearer) mapOf("Authorization" to "Bearer $key") else emptyMap()))
            .optJSONArray("tv_results")?.optJSONObject(0)?.optLong("id") }.getOrNull()?.takeIf { it > 0 } ?: return null
        return imdbFromTmdb("series", show.toString())?.also { IDS[remembered] = it }
    }

    private fun tmdbImdb(kind: String, number: String, key: String): String? {
        val bearer = key.startsWith("eyJ")
        val url = "https://api.themoviedb.org/3/$kind/$number/external_ids" + if (bearer) "" else "?api_key=${Net.encode(key)}"
        return JSONObject(tmdbGet(url, if (bearer) mapOf("Authorization" to "Bearer $key") else emptyMap())).optString("imdb_id").takeIf(IMDB::matches)
    }

    companion object {
        const val KEY = "catalogs.addons.v1"
        const val LIVE = "tv"
        val LIVE_EVENT_TYPES = setOf("sport", "sports", "events")
        const val MAX = 12
        private const val TMDB_KEY = "tmdb.key"
        private val IMDB = Regex("tt[0-9]{5,12}")
        private val IDS = java.util.concurrent.ConcurrentHashMap<String, String>()
        private const val MAX_LOOKUPS = 60
        /** Serializes [refreshLiveGenres] across instances: add-ons are loaded and saved through fresh ones. */
        private val GENRE_LOCK = Any()
        private const val LOOKUP_BUDGET_NS = 6_000_000_000L

        /** Row ids for Home: one per picked catalog (and filter value). */
        fun rowId(addon: CatalogAddon, catalog: AddonCatalog) = "addon:${addon.id}:${catalog.type}:${catalog.id}" + if (catalog.extra.isBlank()) "" else ":${catalog.extra}"

        /** "/genre=Action&skip=20": Stremio's way of sending a catalog's extras in the address. */
        internal fun extraPath(extra: String, skip: Int): String {
            val parts = buildList {
                if (extra.isNotBlank()) {
                    val name = extra.substringBefore('='); val value = extra.substringAfter('=', "")
                    add("${Net.encode(name)}=${Net.encode(value).replace("+", "%20")}")
                }
                if (skip > 0) add("skip=$skip")
            }
            return if (parts.isEmpty()) "" else "/" + parts.joinToString("&")
        }

        internal fun parseCatalogs(manifest: JSONObject): List<AddonCatalog> {
            val catalogs = manifest.optJSONArray("catalogs") ?: return emptyList()
            return (0 until catalogs.length()).mapNotNull { index ->
                val catalog = catalogs.optJSONObject(index) ?: return@mapNotNull null
                val type = catalog.optString("type").trim()
                val id = catalog.optString("id")
                if (type.isBlank() || id.isBlank() || type.length > 40) return@mapNotNull null
                val extras = catalog.optJSONArray("extra")?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it) } }.orEmpty()
                val required = buildSet {
                    catalog.optJSONArray("extraRequired")?.let { array -> (0 until array.length()).forEach { add(array.optString(it)) } }
                    extras.filter { it.optBoolean("isRequired") }.forEach { add(it.optString("name")) }
                }.filter { it.isNotBlank() }
                fun options(name: String) = extras.firstOrNull { it.optString("name") == name }?.optJSONArray("options")
                    ?.let { array -> (0 until array.length()).map { array.optString(it).trim() }.filter { it.isNotBlank() }.distinct() }.orEmpty()
                // Add-ons often tag their own catalog names with the type ("Netflix (other)"): the section says that already.
                val name = catalog.optString("name").trim().replace(Regex("\\s*\\(\\s*${Regex.escape(type)}\\s*\\)\\s*$", RegexOption.IGNORE_CASE), "")
                    .let(AddonContent::cleanName).ifBlank { id }
                val plain = when (type) {
                    "movie" -> AddonCatalog(type, id, "$name · Movies".take(80))
                    "series" -> AddonCatalog(type, id, "$name · Shows".take(80))
                    // Live channels: the categories (country, sport, News…) become the Live TV tab's chips.
                    LIVE -> AddonCatalog(type, id, name.take(80), genres = options("genre").take(200))
                    else -> AddonCatalog(type, id, name.take(80))
                }
                if (required.isEmpty()) return@mapNotNull plain
                // A required filter with a list of values (genre, year…) works: the viewer picks values, each its own
                // row. One that needs typed text (search) or several filters at once can't be a Home row.
                if (required.size > 1 || required.single() == "search") return@mapNotNull null
                val wanted = required.single()
                // A live catalog that insists on a category still works: its categories are the chips, one always chosen.
                if (type == LIVE) return@mapNotNull plain.copy(needsGenre = true).takeIf { wanted == "genre" && it.genres.isNotEmpty() }
                val values = options(wanted)
                if (values.isEmpty()) return@mapNotNull null
                plain.copy(filter = AddonFilter(wanted, values.take(200)))
            }.distinctBy { it.type to it.id }
        }

        private val parser = CatalogApi { throw UnsupportedOperationException() }
    }
}
