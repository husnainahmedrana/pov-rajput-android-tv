package dev.pov.tv.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One MDBList list the viewer can put on Home. */
internal data class MdbList(val id: Long, val name: String, val owner: String = "", val items: Int = 0) {
    fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("owner", owner).put("items", items)

    companion object {
        fun fromJson(json: JSONObject): MdbList? {
            val id = json.optLong("id", 0L).takeIf { it > 0 } ?: return null
            val name = json.optString("name").trim().take(100).ifBlank { return null }
            val owner = json.optString("owner").ifBlank { json.optString("user_name") }.trim().take(60)
            return MdbList(id, name, owner, json.optInt("items", 0))
        }
    }
}

/**
 * MDBList (mdblist.com) lists as Home rows, with the same free API key as the ratings. The free key allows about
 * 1,000 requests a day for the whole account, so a row's first page stays on the device for six hours and a stale
 * copy (up to three days) covers a failure. Items come with IMDb ids, so they open, play and get artwork like any
 * other title. Network calls run on a worker.
 */
internal class MdbListLists(
    private val key: () -> String,
    private val get: (String) -> String = { Net.raw(it) },
    private val cache: QueuedUpCatalog.Cache? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context, store: SecureStore) : this({ store.get(MdbListRatings.KEY) }, cache = PreferenceCache(context))

    /** The viewer's own lists. */
    fun mine(): List<MdbList> = parseLists(JSONArray(call("/lists/user", "sort=name")))

    /** Lists the viewer liked on mdblist.com, most recent first. */
    fun liked(): List<MdbList> = parseLists(JSONObject(call("/lists/liked", "limit=100")).optJSONArray("lists") ?: JSONArray())

    /** MDBList's most popular public lists. */
    fun top(): List<MdbList> = parseLists(JSONArray(call("/lists/top", "limit=50")))

    /** A pasted list link (mdblist.com/lists/<user>/<list>), "<user>/<list>", or a numeric list id. */
    fun resolve(input: String): MdbList {
        val path = linkPath(input) ?: throw IllegalArgumentException("Paste a list link like mdblist.com/lists/user/list-name.")
        val text = call("/lists/$path", "")
        // The info answer is an object; older answers wrap it in an array.
        val json = text.trim().let { if (it.startsWith("[")) JSONArray(it).optJSONObject(0) else JSONObject(it) }
            ?: throw IllegalStateException("MDBList has no such list.")
        return MdbList.fromJson(json) ?: throw IllegalStateException("MDBList has no such list.")
    }

    /**
     * Titles of a list in its own order or in [sort]'s, movies and shows together. The first page (Home's row) is cached; "See all"
     * pages ([offset] > 0) are fetched as they are asked for.
     */
    fun items(list: Long, offset: Int = 0, limit: Int = PAGE, sort: ListSort = ListSort.DEFAULT): List<MediaItemData> {
        require(list > 0 && offset >= 0 && limit in 1..1000)
        val path = "/lists/$list/items"
        val query = "limit=$limit&offset=$offset&append_to_response=poster${sort.mdbQuery}"
        val byRank = sort == ListSort.DEFAULT
        if (offset > 0 || cache == null) return parseItems(call(path, query), byRank)
        val cacheKey = "$list:$limit" + if (byRank) "" else ":${sort.id}"
        val saved = cache.get(cacheKey)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val age = saved?.let { now() - it.optLong("at") } ?: Long.MAX_VALUE
        fun savedItems() = saved?.optString("answer")?.let { runCatching { parseItems(it, byRank) }.getOrNull() }
        if (age in 0..FRESH_MS) savedItems()?.let { return it }
        return try {
            val answer = call(path, query)
            val items = parseItems(answer, byRank)
            cache.put(cacheKey, JSONObject().put("at", now()).put("answer", answer).toString())
            items
        } catch (failure: Exception) {
            if (age in 0..STALE_MS) savedItems() ?: throw failure else throw failure
        }
    }

    private fun call(path: String, query: String): String {
        val apiKey = key().trim()
        require(apiKey.isNotBlank()) { "Add your MDBList key first (Settings → Home)." }
        return get("$BASE$path?apikey=${Net.encode(apiKey)}" + if (query.isEmpty()) "" else "&$query")
    }

    private class PreferenceCache(context: Context) : QueuedUpCatalog.Cache {
        private val preferences = context.applicationContext.getSharedPreferences("pov_mdblist_lists", Context.MODE_PRIVATE)
        override fun get(key: String): String? = preferences.getString(key, null)
        override fun put(key: String, value: String) { preferences.edit().putString(key, value).apply() }
    }

    companion object {
        /** The lists picked for Home (JSON array of [MdbList]). */
        const val LISTS_KEY = "mdblist.lists"
        const val ROW = "mdblist:"
        const val PAGE = 100
        const val MAX = 20
        private const val BASE = "https://api.mdblist.com"
        private const val FRESH_MS = 6 * 60 * 60 * 1000L
        private const val STALE_MS = 3 * 24 * 60 * 60 * 1000L
        private val IMDB = Regex("tt\\d{5,10}")
        private val SLUG = Regex("[A-Za-z0-9._-]{1,100}")

        fun rowId(list: MdbList) = "$ROW${list.id}"
        fun listId(rowId: String): Long? = rowId.removePrefix(ROW).takeIf { rowId.startsWith(ROW) }?.toLongOrNull()

        fun load(saved: String): List<MdbList> = runCatching {
            JSONArray(saved).let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(MdbList::fromJson) } }
        }.getOrDefault(emptyList()).distinctBy { it.id }

        fun save(lists: List<MdbList>): String {
            require(lists.size <= MAX) { "You can add up to $MAX MDBList lists." }
            return JSONArray().apply { lists.distinctBy { it.id }.forEach { put(it.toJson()) } }.toString()
        }

        /** "https://mdblist.com/lists/user/list-name" → "user/list-name"; a bare id stays itself. Null when it is neither. */
        fun linkPath(input: String): String? {
            val text = input.trim().substringBefore('?').substringBefore('#').trimEnd('/')
            if (text.matches(Regex("\\d{1,12}"))) return text
            val path = text.substringAfter("mdblist.com/", text).removePrefix("lists/").removeSuffix("/items")
            val parts = path.split('/').filter { it.isNotBlank() }
            if (parts.size != 2 || parts.any { !it.matches(SLUG) }) return null
            return "${Net.encode(parts[0])}/${Net.encode(parts[1])}"
        }

        internal fun parseLists(array: JSONArray): List<MdbList> =
            (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(MdbList::fromJson) }.distinctBy { it.id }

        /** Movies and shows merged back into the list's own order (by rank), or as answered for a sorted list; titles without an IMDb id are left out. */
        internal fun parseItems(text: String, byRank: Boolean = true): List<MediaItemData> {
            val trimmed = text.trim()
            // unified answers are one flat array; the default splits movies and shows.
            val entries = if (trimmed.startsWith("[")) JSONArray(trimmed).let { a -> (0 until a.length()).mapNotNull(a::optJSONObject) }
            else JSONObject(trimmed).let { answer -> listOf("movies", "shows").flatMap { kind ->
                answer.optJSONArray(kind)?.let { a -> (0 until a.length()).mapNotNull(a::optJSONObject) }.orEmpty() } }
            return entries.mapIndexedNotNull { index, entry ->
                val imdb = entry.optString("imdb_id").ifBlank { entry.optJSONObject("ids")?.optString("imdb").orEmpty() }
                if (!imdb.matches(IMDB)) return@mapIndexedNotNull null
                val type = if (entry.optString("mediatype") == "show") "series" else "movie"
                val poster = entry.optString("poster").takeIf { it.startsWith("https://") }.orEmpty()
                val year = entry.optInt("release_year", 0).takeIf { it in 1800..2200 }?.toString().orEmpty()
                val rank = if (byRank) entry.optInt("rank", Int.MAX_VALUE) else 0
                Triple(rank, index, MediaItemData(imdb, type, entry.optString("title").trim().ifBlank { imdb }, year, poster))
            }.sortedWith(compareBy({ it.first }, { it.second })).map { it.third }.distinctBy { it.type + it.imdbId }
        }
    }
}
