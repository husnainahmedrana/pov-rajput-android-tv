package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What a title's page shows under its buttons (cast, crew and facts, film series), kept on the device for the titles opened
 * last, so the next visit has it at once, also after a restart. Public catalogue text only. Read off the main thread.
 */
internal class TitleStore(private val folder: File, private val now: () -> Long = System::currentTimeMillis) {
    /** [fresh] false: good to show, but a new copy should be fetched for the next visit. */
    class Saved(val json: JSONObject, val fresh: Boolean)

    fun load(kind: String, key: String): Saved? = runCatching {
        val file = file(kind, key); val root = JSONObject(file.readText())
        val age = now() - root.getLong("at")
        if (age !in 0 until KEEP_MS) return null
        file.setLastModified(now())
        Saved(root.getJSONObject("value"), age < FRESH_MS)
    }.getOrNull()

    fun save(kind: String, key: String, value: JSONObject) {
        runCatching {
            folder.mkdirs()
            val target = file(kind, key); val partial = File(folder, "${target.name}.${Thread.currentThread().id}.part")
            partial.writeText(JSONObject().put("at", now()).put("value", value).toString())
            if (!partial.renameTo(target)) partial.delete()
            val files = folder.listFiles().orEmpty()
            if (files.size > MAX_FILES) files.map { it to it.lastModified() }.sortedByDescending { it.second }.drop(MAX_FILES).forEach { it.first.delete() }
        }
    }

    private fun file(kind: String, key: String) = File(folder, "$kind-$key".replace(Regex("[^A-Za-z0-9-]"), "_") + ".json")

    companion object {
        const val FRESH_MS = 24 * 60 * 60_000L
        const val KEEP_MS = 7 * FRESH_MS
        /** Three files a title at most: 200 titles. */
        const val MAX_FILES = 600

        private fun people(list: List<TmdbCatalog.CastMember>) = JSONArray().apply {
            list.forEach { put(JSONObject().put("id", it.personId).put("name", it.name).put("character", it.character).put("photo", it.photo).put("crew", it.crew)) } }
        private fun people(json: JSONArray) = (0 until json.length()).map(json::getJSONObject).map {
            TmdbCatalog.CastMember(it.getLong("id"), it.getString("name"), it.getString("character"), it.getString("photo"), it.getBoolean("crew")) }
        private fun pairs(list: List<Pair<String, String>>) = JSONArray().apply { list.forEach { put(JSONArray().put(it.first).put(it.second)) } }
        private fun pairs(json: JSONArray) = (0 until json.length()).map(json::getJSONArray).map { it.getString(0) to it.getString(1) }

        fun cast(cast: List<TmdbCatalog.CastMember>): JSONObject = JSONObject().put("cast", people(cast))
        fun cast(json: JSONObject): List<TmdbCatalog.CastMember> = people(json.getJSONArray("cast"))

        /** The page's own part: similar titles and keywords are not in it. */
        fun extras(extra: TmdbCatalog.DetailExtras): JSONObject = JSONObject().put("tmdb", extra.relatedTmdbId).put("more", extra.hasMoreRelated)
            .put("facts", pairs(extra.facts)).put("crew", people(extra.crew)).put("streaming", pairs(extra.streaming))
            .put("collection", extra.collectionId).put("collectionName", extra.collectionName)
        fun extras(json: JSONObject) = TmdbCatalog.DetailExtras(emptyList(), emptyList(), json.getLong("tmdb"), json.getBoolean("more"),
            pairs(json.getJSONArray("facts")), people(json.getJSONArray("crew")), pairs(json.getJSONArray("streaming")),
            json.getLong("collection"), json.getString("collectionName"))

        fun collection(found: TmdbCatalog.MovieCollection): JSONObject = JSONObject().put("name", found.name)
            .put("items", JSONArray().apply { found.items.forEach { put(HomeShelfCache.json(it)) } })
            .put("dates", JSONObject().apply { found.dates.forEach { (id, date) -> put(id, date) } })
        fun collection(json: JSONObject): TmdbCatalog.MovieCollection {
            val items = json.getJSONArray("items"); val dates = json.getJSONObject("dates")
            return TmdbCatalog.MovieCollection(json.getString("name"), (0 until items.length()).map { HomeShelfCache.item(items.getJSONObject(it)) },
                dates.keys().asSequence().associateWith(dates::getString))
        }
    }
}
