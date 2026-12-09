package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * MDBList answers kept on the device for [TTL_MS] (ratings move slowly), so a title seen before shows its scores at
 * once, also after the app restarts, and the free key's ~1,000 requests a day go further. Reading happens once, on
 * first use; [flush] writes the changes and belongs on a worker thread.
 */
internal class MdbRatingsCache(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    private var entries: LinkedHashMap<String, Pair<Long, List<MdbListRatings.Rating>>>? = null
    private var dirty = false

    @Synchronized fun get(imdbId: String): List<MdbListRatings.Rating>? {
        val (at, ratings) = load()[imdbId] ?: return null
        return ratings.takeIf { now() - at in 0..TTL_MS }
    }

    @Synchronized fun put(imdbId: String, ratings: List<MdbListRatings.Rating>) {
        val map = load()
        map.remove(imdbId); map[imdbId] = now() to ratings
        while (map.size > MAX) map.remove(map.keys.first())
        dirty = true
    }

    @Synchronized fun flush() {
        if (!dirty) return
        val array = JSONArray()
        load().forEach { (id, entry) ->
            array.put(JSONObject().put("id", id).put("at", entry.first).put("r", JSONArray(entry.second.map {
                JSONObject().put("s", it.source).put("v", it.value).put("c", it.certified)
            })))
        }
        runCatching {
            val temp = File(file.path + ".tmp")
            temp.writeText(array.toString())
            if (!temp.renameTo(file)) { file.delete(); temp.renameTo(file) }
            dirty = false
        }
    }

    private fun load(): LinkedHashMap<String, Pair<Long, List<MdbListRatings.Rating>>> = entries ?: LinkedHashMap<String, Pair<Long, List<MdbListRatings.Rating>>>().also { map ->
        runCatching {
            if (!file.exists()) return@runCatching
            val array = JSONArray(file.readText())
            val cutoff = now() - TTL_MS
            for (index in 0 until array.length()) {
                val entry = array.optJSONObject(index) ?: continue
                val at = entry.optLong("at"); if (at < cutoff) continue
                val list = entry.optJSONArray("r") ?: continue
                map[entry.optString("id")] = at to (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                    .map { MdbListRatings.Rating(it.optString("s"), it.optDouble("v"), it.optBoolean("c")) }
            }
        }
        entries = map
    }

    companion object {
        const val TTL_MS = 3L * 24 * 60 * 60 * 1000
        const val MAX = 2000
    }
}
