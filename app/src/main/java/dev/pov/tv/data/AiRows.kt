package dev.pov.tv.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Home rows made from an AI search ("90s heist films"): the titles it found, kept on this device and in backups. Home
 * never asks the AI; only Find more and Refresh do. Read and change it on the main thread; reading is fine anywhere.
 */
internal class AiRows(private val get: (file: String) -> String?, private val put: (file: String, json: String) -> Unit) {
    constructor(context: Context) : this(
        { context.getSharedPreferences(it, Context.MODE_PRIVATE).getString(KEY, null) },
        { file, json -> context.getSharedPreferences(file, Context.MODE_PRIVATE).edit().putString(KEY, json).apply() })

    /** [round]: 0 for the first titles, one more for each Find more that added some. */
    data class Entry(val item: MediaItemData, val round: Int)
    /** [filter]: "all", "movie" or "series", as chosen on the results page. [entries]: in the AI's order, best match first. */
    data class Row(val id: String, val name: String, val query: String, val filter: String, val sort: ListSort, val entries: List<Entry>) {
        /** The titles in the chosen order; equal ones keep the AI's order. */
        val items: List<MediaItemData> get() {
            val all = entries.map { it.item }
            return when (sort) {
                ListSort.NEWEST, ListSort.OLDEST -> sort.byYear(all)
                ListSort.ADDED -> entries.sortedByDescending { it.round }.map { it.item }
                ListSort.TITLE -> all.sortedBy { it.title.lowercase().removePrefix("the ") }
                ListSort.RATING -> all.sortedByDescending { it.rating.toDoubleOrNull() ?: -1.0 }
                else -> all
            }
        }
    }

    @Volatile private var read: Pair<String, List<Row>>? = null

    fun rows(): List<Row> {
        val saved = get(FILE).orEmpty()
        read?.let { if (it.first == saved) return it.second }
        return decode(saved).also { read = saved to it }
    }
    fun row(id: String): Row? = rows().firstOrNull { it.id == id }

    @Volatile private var readHome: Pair<String, List<Row>>? = null
    /**
     * What Home shows, from a small file of its own: each row's first titles, already in the row's order ([Row.entries]).
     * Opening the app must not read every title of every row.
     */
    fun home(): List<Row> {
        val saved = get(HOME_FILE).orEmpty()
        readHome?.let { if (it.first == saved) return it.second }
        return decode(saved).also { readHome = saved to it }
    }
    /** Changes when Home would show a row differently, so a kept Home is drawn again. */
    val revision: String get() = get(HOME_FILE).orEmpty().let { "${it.length}:${it.hashCode()}" }

    /** How many more titles [row] (null: a new one) can take. */
    fun room(row: Row? = null): Int = minOf(MAX_IN_ROW - (row?.entries?.size ?: 0), MAX_IN_ALL - rows().sumOf { it.entries.size }).coerceAtLeast(0)

    /** A new row with [items], newest first; null when there is no room for any. */
    fun add(name: String, query: String, filter: String, items: List<MediaItemData>, now: Long = System.currentTimeMillis()): Row? {
        val kept = items.distinctBy(::key).take(room())
        if (kept.isEmpty()) return null
        var id = ROW + now.toString(36)
        while (row(id) != null) id += "x"
        val row = Row(id, name.trim().take(MAX_NAME), query, filter, ListSort.NEWEST, kept.map { Entry(it, 0) })
        save(rows() + row)
        return row
    }

    /** Adds the titles that aren't there yet; returns how many. */
    fun extend(id: String, items: List<MediaItemData>): Int {
        val row = row(id) ?: return 0
        val there = row.entries.map { key(it.item) }.toSet()
        val fresh = items.distinctBy(::key).filter { key(it) !in there }.take(room(row))
        if (fresh.isEmpty()) return 0
        val round = row.entries.maxOfOrNull { it.round }?.plus(1) ?: 0
        change(id) { it.copy(entries = it.entries + fresh.map { item -> Entry(item, round) }) }
        return fresh.size
    }

    /** Refresh: other titles in place of the old ones. Nothing found leaves the row as it was. */
    fun replace(id: String, items: List<MediaItemData>): Boolean {
        val row = row(id) ?: return false
        val kept = items.distinctBy(::key).take(minOf(MAX_IN_ROW, room() + row.entries.size))
        if (kept.isEmpty()) return false
        change(id) { it.copy(entries = kept.map { item -> Entry(item, 0) }) }
        return true
    }

    fun rename(id: String, name: String) { if (name.isNotBlank()) change(id) { it.copy(name = name.trim().take(MAX_NAME)) } }
    fun sort(id: String, sort: ListSort) = change(id) { it.copy(sort = sort) }
    fun remove(id: String, item: MediaItemData) = change(id) { row -> row.copy(entries = row.entries.filterNot { key(it.item) == key(item) }) }
    fun rated(id: String, ratings: Map<String, String>) = change(id) { row ->
        row.copy(entries = row.entries.map { entry -> ratings[key(entry.item)]?.let { entry.copy(item = entry.item.copy(rating = it)) } ?: entry }) }
    fun delete(id: String) = save(rows().filterNot { it.id == id })

    private fun change(id: String, edit: (Row) -> Row) = save(rows().map { if (it.id == id) edit(it) else it })
    private fun save(rows: List<Row>) {
        put(FILE, encode(rows))
        put(HOME_FILE, encode(rows.map { row -> row.copy(entries = row.items.take(ON_HOME).map { Entry(it, 0) }) }))
    }

    companion object {
        const val FILE = "pov_ai_rows"
        const val HOME_FILE = "pov_ai_rows_home"
        private const val KEY = "rows"
        /** Titles of a row on Home; See all has the rest. */
        const val ON_HOME = 20

        /**
         * The rows Home saved on its last visit with the AI rows as they are now ([ai]): these are on the device, so adding
         * or changing one never makes Home wait for its catalogs. A new row goes to the end, before the tracker lists.
         */
        fun placed(saved: List<CatalogApi.HomeShelf>, ai: List<CatalogApi.HomeShelf>, before: (CatalogApi.HomeShelf) -> Boolean): List<CatalogApi.HomeShelf> {
            val now = ai.associateBy { it.id }
            val kept = saved.mapNotNull { if (it.id.startsWith(ROW)) now[it.id] else it }
            val fresh = ai.filter { row -> kept.none { it.id == row.id } }
            val at = kept.indexOfFirst(before).let { if (it < 0) kept.size else it }
            return kept.take(at) + fresh + kept.drop(at)
        }
        /** Row ids: "ai:…". */
        const val ROW = "ai:"
        const val MAX_IN_ROW = 200
        /** All rows together: they travel in the backup, whose settings part may be 256 KB. */
        const val MAX_IN_ALL = 1000
        private const val MAX_NAME = 60
        /** The orders a row offers; the AI's titles come without a popularity. */
        val SORTS = ListSort.entries - ListSort.POPULAR

        fun key(item: MediaItemData) = item.type + ":" + item.imdbId

        internal fun encode(rows: List<Row>): String = JSONArray().apply {
            rows.forEach { row -> put(JSONObject().put("id", row.id).put("name", row.name).put("query", row.query).put("filter", row.filter).put("sort", row.sort.id)
                .put("items", JSONArray().apply { row.entries.forEach { (item, round) -> put(JSONObject().put("id", item.imdbId).put("type", item.type).put("title", item.title).apply {
                    // Empty fields are left out: the backup has little room.
                    for ((name, value) in listOf("year" to item.year, "poster" to item.poster, "background" to item.background, "rating" to item.rating)) if (value.isNotBlank()) put(name, value)
                    if (round > 0) put("round", round)
                }) } })) }
        }.toString()

        internal fun decode(json: String): List<Row> = if (json.isBlank()) emptyList() else runCatching {
            val array = JSONArray(json)
            (0 until array.length()).mapNotNull { index ->
                val row = array.optJSONObject(index) ?: return@mapNotNull null
                val id = row.optString("id").takeIf { it.startsWith(ROW) } ?: return@mapNotNull null
                val items = row.optJSONArray("items") ?: JSONArray()
                Row(id, row.optString("name"), row.optString("query"), row.optString("filter").ifBlank { "all" }, ListSort.of(row.optString("sort")),
                    (0 until items.length()).mapNotNull { at ->
                        val one = items.optJSONObject(at) ?: return@mapNotNull null
                        val type = one.optString("type")
                        if (one.optString("id").isBlank() || (type != "movie" && type != "series")) null
                        else Entry(MediaItemData(one.optString("id"), type, one.optString("title"), one.optString("year"), one.optString("poster"), one.optString("background"),
                            rating = one.optString("rating")), one.optInt("round"))
                    })
            }.distinctBy { it.id }
        }.getOrDefault(emptyList())
    }
}
