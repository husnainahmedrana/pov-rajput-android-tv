package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Trailers the viewer's own add-ons send as direct video links (`meta.trailerStreams` with a `url`): a trailer add-on,
 * or a metadata add-on such as AIOMetadata that passes one's trailers on. The app names no such add-on itself.
 * Network calls run on a worker.
 */
internal class AddonTrailers(
    private val fetch: (String) -> JSONObject = { Net.json(it) },
    private val now: () -> Long = System::currentTimeMillis,
    private val budgetMs: Long = 8_000,
) {
    /** [language] is the two-letter tag in the trailer's name ("Trailer 1 · EN"), or empty when it has none. */
    data class Trailer(val url: String, val language: String, /** The studio's own file, as large as it was delivered. */ val original: Boolean = false)
    /** Settings → Trailers → Add-on trailer quality. A trailer in several sizes plays the best one up to [height]. */
    enum class Quality(val id: String, val height: Int) { SMOOTH("720", 720), FULL_HD("1080", 1080), ORIGINAL("original", 0) }
    private data class Entry(val at: Long, val trailers: List<Trailer>)
    private val cache = linkedMapOf<String, Entry>()
    private val serving = ConcurrentHashMap<String, Boolean>()

    /** The trailers of the first of [addresses] (in the viewer's order) that has any for [item]. All are asked at once. */
    fun videos(item: MediaItemData, addresses: List<String>): List<Trailer> {
        val asked = addresses.distinct().filter { serving["$it|${item.type}"] != false }
        if (asked.isEmpty() || item.type !in TYPES || !IMDB.matches(item.imdbId)) return emptyList()
        val key = "${item.type}:${item.imdbId}:${asked.hashCode()}"
        synchronized(cache) { cache[key]?.takeIf { now() - it.at in 0..if (it.trailers.isEmpty()) 60_000L else 3_600_000L }?.let { return it.trailers } }
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs)
        val tasks = asked.map { address -> POOL.submit(Callable { ask(address, item) }) }
        var failed = false
        val found = tasks.firstNotNullOfOrNull { task ->
            try { task.get(maxOf(1L, until - System.nanoTime()), TimeUnit.NANOSECONDS).takeIf { it.isNotEmpty() } }
            catch (_: Exception) { failed = true; null }
        }.orEmpty()
        tasks.forEach { it.cancel(true) }
        // An add-on that didn't answer in time is asked again the next time, instead of counting as "no trailers".
        if (found.isNotEmpty() || !failed) synchronized(cache) {
            cache[key] = Entry(now(), found); while (cache.size > 64) cache.remove(cache.keys.first())
        }
        return found
    }

    private fun ask(address: String, item: MediaItemData): List<Trailer> {
        val name = "$address|${item.type}"
        // Asked once a session, so an add-on that only has catalogs or links isn't asked about every title.
        val serves = serving[name] ?: servesDetails(fetch("$address/manifest.json"), item.type).also { serving[name] = it }
        return if (serves) parse(fetch("$address/meta/${item.type}/${item.imdbId}.json")) else emptyList()
    }

    companion object {
        /** Settings → Trailers → Trailer add-on: its address (it can hold private settings, so it is in SecureStore). */
        const val KEY = "trailers.addon.v1"
        private val TYPES = setOf("movie", "series")
        private val IMDB = Regex("tt[0-9]{5,12}")
        private val TAG = Regex("""·\s*([A-Za-z]{2})(?:-[A-Za-z]{2})?\s*$""")
        private val ORIGINAL = Regex("""\boriginal\b""", RegexOption.IGNORE_CASE)
        private val POOL = Executors.newCachedThreadPool { Thread(it, "addon-trailers").apply { isDaemon = true } }

        /** Does this add-on answer details requests for IMDb titles of [type]? */
        fun servesDetails(manifest: JSONObject, type: String): Boolean {
            val resources = manifest.optJSONArray("resources") ?: return false
            return (0 until resources.length()).any { index ->
                val entry = resources.optJSONObject(index)
                if ((entry?.optString("name") ?: resources.optString(index)) != "meta") return@any false
                val types = entry?.optJSONArray("types") ?: manifest.optJSONArray("types")
                val prefixes = entry?.optJSONArray("idPrefixes") ?: manifest.optJSONArray("idPrefixes")
                (types == null || type in types.strings()) &&
                    (prefixes == null || prefixes.length() == 0 || prefixes.strings().any { it.isNotEmpty() && ("tt".startsWith(it) || it.startsWith("tt")) })
            }
        }

        /** Direct links only: YouTube trailers in the same list come from the app's own lookup. */
        fun parse(payload: JSONObject): List<Trailer> {
            val meta = payload.optJSONObject("meta") ?: return emptyList()
            return listOf("trailerStreams", "trailers").flatMap { name ->
                val list = meta.optJSONArray(name)
                (0 until minOf(list?.length() ?: 0, 30)).mapNotNull { index ->
                    val row = list?.optJSONObject(index) ?: return@mapNotNull null
                    val url = row.optString("url").trim()
                    if (!playable(url)) return@mapNotNull null
                    val title = row.optString("title").ifBlank { row.optString("name") }
                    Trailer(url, TAG.find(title)?.groupValues?.get(1)?.lowercase().orEmpty(), ORIGINAL.containsMatchIn(title))
                }
            }.distinctBy { it.url }
        }

        /** Is this trailer a direct link (and not a YouTube video id)? */
        fun isDirect(video: String) = video.startsWith("https://") || video.startsWith("http://")

        /**
         * The order to try: with a trailer [language] chosen, add-on trailers known to be in another language wait until
         * after the [others] (that language's YouTube trailers).
         */
        fun order(all: List<Trailer>, others: List<String>, language: String, quality: Quality = Quality.SMOOTH): List<String> {
            // Original files lead only when asked for; else they are the add-on's last resort.
            val direct = all.sortedBy { it.original != (quality == Quality.ORIGINAL) }.take(4)
            val wanted = language.substringBefore('-').lowercase()
            val (first, last) = direct.partition { wanted.isEmpty() || it.language.isEmpty() || it.language == wanted }
            return (first.map { it.url } + others + last.map { it.url }).distinct()
        }

        // Plain http only on the viewer's own network, like the add-ons themselves.
        private fun playable(url: String): Boolean = runCatching {
            val uri = URI(url)
            !uri.host.isNullOrBlank() && uri.userInfo == null &&
                (uri.scheme.equals("https", true) || (uri.scheme.equals("http", true) && LocalAddress.isLocal(uri.host)))
        }.getOrDefault(false)

        private fun JSONArray.strings() = (0 until length()).map { optString(it) }
    }
}
