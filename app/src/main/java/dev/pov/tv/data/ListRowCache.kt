package dev.pov.tv.data

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * The titles each Trakt or WeTrakr list row showed last, one small file per row, so Home draws the row at once and asks
 * the service again only every few hours. Reads and writes files: call on a worker.
 */
internal class ListRowCache(private val folder: File, private val now: () -> Long = System::currentTimeMillis) {
    class Saved(val items: List<MediaItemData>, val fresh: Boolean)

    /** Null when nothing is saved for this row in this order. */
    fun load(rowId: String, sort: ListSort): Saved? = try {
        val root = JSONObject(file(rowId).readText())
        val age = now() - root.getLong("savedAt")
        val items = root.getJSONArray("items")
        if (root.getString("sort") != sort.id || age !in 0 until MAX_AGE_MS || items.length() == 0) null
        else Saved((0 until items.length()).map { HomeShelfCache.item(items.getJSONObject(it)) }, age < FRESH_MS)
    } catch (_: Exception) { null }

    fun save(rowId: String, sort: ListSort, items: List<MediaItemData>) {
        runCatching {
            folder.mkdirs()
            val temp = File(folder, file(rowId).name + ".tmp")
            temp.writeText(JSONObject().put("sort", sort.id).put("savedAt", now())
                .put("items", JSONArray().apply { items.take(20).forEach { put(HomeShelfCache.json(it)) } }).toString())
            temp.renameTo(file(rowId))
        }
    }

    fun delete(rowId: String) { file(rowId).delete() }
    private fun file(rowId: String) = File(folder, rowId.replace(Regex("[^A-Za-z0-9]"), "_") + ".json")

    companion object {
        const val FRESH_MS = 3 * 60 * 60 * 1000L
        const val MAX_AGE_MS = 14 * 24 * 60 * 60 * 1000L
        fun same(a: List<MediaItemData>, b: List<MediaItemData>) = a.map { it.type + it.imdbId } == b.map { it.type + it.imdbId }
    }
}
