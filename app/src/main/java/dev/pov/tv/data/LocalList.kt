package dev.pov.tv.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * My List without a tracker: movies and shows saved on this device (newest first). Used only while no tracker
 * is connected; connecting one offers to copy these titles to its watchlist. Part of the app backup ("pov_mylist").
 */
internal class LocalList(context: Context) {
    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun items(): List<MediaItemData> = decode(prefs.getString(KEY, null))
    fun items(type: String): List<MediaItemData> = items().filter { it.type == type }
    fun contains(imdbId: String): Boolean = items().any { it.imdbId == imdbId }
    /** Changes with every add or remove, so a cached Home refreshes its My List row. */
    val revision: String get() = prefs.getString(KEY, null).orEmpty().hashCode().toString()

    /** Adds [item] at the front; false when it was already saved. */
    fun add(item: MediaItemData): Boolean {
        val current = items()
        if (current.any { it.imdbId == item.imdbId }) return false
        save(listOf(item) + current)
        return true
    }

    fun remove(imdbId: String) = save(items().filterNot { it.imdbId == imdbId })
    fun clear() = prefs.edit().remove(KEY).apply()

    private fun save(list: List<MediaItemData>) = prefs.edit().putString(KEY, encode(list)).apply()

    companion object {
        const val FILE = "pov_mylist"
        private const val KEY = "items"

        internal fun encode(list: List<MediaItemData>): String = JSONArray().apply {
            list.forEach { item ->
                put(JSONObject().put("id", item.imdbId).put("type", item.type).put("title", item.title)
                    .put("year", item.year).put("poster", item.poster).put("background", item.background))
            }
        }.toString()

        internal fun decode(json: String?): List<MediaItemData> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val array = JSONArray(json)
                (0 until array.length()).mapNotNull { index ->
                    val o = array.optJSONObject(index) ?: return@mapNotNull null
                    val id = o.optString("id"); val type = o.optString("type")
                    if (id.isBlank() || (type != "movie" && type != "series")) null
                    else MediaItemData(id, type, o.optString("title"), o.optString("year"), o.optString("poster"), o.optString("background"))
                }
            } catch (_: Exception) { emptyList() }
        }
    }
}
