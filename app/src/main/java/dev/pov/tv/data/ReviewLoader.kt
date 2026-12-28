package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture

/**
 * A title's reviews, asked for the moment its page opens and kept on the device for a day. Trakt and TMDB are asked at the
 * same time; whichever has some first is shown first. Only their text is fetched here, on quiet threads of their own, so
 * the page's pictures never wait for it.
 */
internal class ReviewLoader(private val folder: File, private val now: () -> Long = System::currentTimeMillis) {
    class Ask internal constructor(internal val at: Long) {
        /** The first site's, or everything when neither had any alone. */
        val first = CompletableFuture<List<Reviews.Review>>()
        /** [first], then what the other site adds. */
        val all = CompletableFuture<List<Reviews.Review>>()
    }

    private val asks = object : LinkedHashMap<String, Ask>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Ask>?) = size > 30
    }

    /** Either site may throw: the other's still show, and the next visit asks again. */
    fun ask(key: String, tmdb: () -> List<Reviews.Review>, trakt: () -> List<Reviews.Review>): Ask {
        val ask = synchronized(asks) {
            asks[key]?.takeIf { now() - it.at in 0 until KEEP_MS }?.let { return it }
            Ask(now()).also { asks[key] = it }
        }
        quietly {
            val saved = read(key)
            if (saved != null) { ask.first.complete(saved); ask.all.complete(saved); return@quietly }
            val lock = Any(); val answers = arrayOfNulls<List<Reviews.Review>>(2); var failed = false
            fun answer(site: Int, load: () -> List<Reviews.Review>) {
                val found = runCatching(load)
                synchronized(lock) {
                    if (found.isFailure) failed = true
                    answers[site] = found.getOrDefault(emptyList())
                    val merged = Reviews.merged(answers[0].orEmpty(), answers[1].orEmpty())
                    if (answers.any { it == null }) { if (merged.isNotEmpty()) ask.first.complete(merged); return }
                    val whole = Reviews.added(ask.first.getNow(null).orEmpty(), merged)
                    ask.first.complete(whole); ask.all.complete(whole)
                    if (failed) synchronized(asks) { if (asks[key] === ask) asks.remove(key) } else save(key, whole)
                }
            }
            quietly { answer(1, trakt) }
            answer(0, tmdb)
        }
        return ask
    }

    private fun quietly(work: () -> Unit) = Thread({
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
        work()
    }, "reviews").apply { isDaemon = true }.start()

    private fun file(key: String) = File(folder, key.replace(Regex("[^A-Za-z0-9-]"), "_") + ".json")

    private fun read(key: String): List<Reviews.Review>? = runCatching {
        val saved = JSONObject(file(key).readText()); val list = saved.getJSONArray("reviews")
        // None yet: a new film may have some soon.
        if (now() - saved.getLong("at") !in 0 until if (list.length() == 0) KEEP_NONE_MS else KEEP_MS) return null
        (0 until list.length()).map { list.getJSONObject(it) }.map {
            Reviews.Review(it.getString("author"), it.getString("avatar"), it.getDouble("rating"), it.getString("date"), it.getString("text"), it.getString("source"))
        }
    }.getOrNull()

    private fun save(key: String, reviews: List<Reviews.Review>) {
        runCatching {
            folder.mkdirs()
            val list = JSONArray()
            reviews.forEach { list.put(JSONObject().put("author", it.author).put("avatar", it.avatar).put("rating", it.rating).put("date", it.date).put("text", it.text).put("source", it.source)) }
            val target = file(key); val partial = File(folder, target.name + ".part")
            partial.writeText(JSONObject().put("at", now()).put("reviews", list).toString()); partial.renameTo(target)
            folder.listFiles().orEmpty().sortedByDescending { it.lastModified() }.drop(MAX_FILES).forEach { it.delete() }
        }
    }

    private companion object {
        const val KEEP_MS = 24 * 60 * 60_000L
        const val KEEP_NONE_MS = 3 * 60 * 60_000L
        const val MAX_FILES = 100
    }
}
