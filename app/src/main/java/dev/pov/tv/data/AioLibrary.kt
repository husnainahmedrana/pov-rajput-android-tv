package dev.pov.tv.data

import org.json.JSONObject

/**
 * AIOStreams' own library (the files the viewer has streamed through it, such as Usenet downloads), which it offers as
 * a catalog of type "library". Shown in the app's Library next to the debrid clouds. Call on a worker.
 */
internal class AioLibrary(private val fetch: (String) -> String = { url -> Net.raw(url) }) {
    /** One AIOStreams library: the source provider it belongs to and its catalog. */
    data class Source(val provider: String, val address: String, val catalog: String)
    data class Entry(val id: String, val name: String)
    data class Link(val url: String, val headers: Map<String, String>)

    /** The libraries among the enabled source providers (each manifest read once per session; a failed read is not cached, so the next open tries again). */
    fun sources(providers: List<SourceProvider>): List<Source> = providers.filter { it.enabled }.flatMap { provider ->
        val base = runCatching { SourceProviders.endpoint(provider.address) }.getOrNull() ?: return@flatMap emptyList()
        val catalogs = synchronized(manifests) { manifests[base] } ?: runCatching {
            libraryCatalogs(JSONObject(fetch("$base/manifest.json")))
        }.getOrNull()?.also { synchronized(manifests) { manifests[base] = it } } ?: emptyList()
        catalogs.map { Source(provider.name, base, it) }
    }

    /** A page of library files, newest first as AIOStreams lists them; [skip] pages on. */
    fun entries(source: Source, skip: Int = 0): List<Entry> {
        val path = "${source.address}/catalog/library/${Net.encode(source.catalog)}" + if (skip > 0) "/skip=$skip.json" else ".json"
        val metas = JSONObject(fetch(path)).optJSONArray("metas") ?: return emptyList()
        return (0 until metas.length()).mapNotNull { metas.optJSONObject(it) }.mapNotNull { meta ->
            val id = meta.optString("id").ifBlank { return@mapNotNull null }
            Entry(id, meta.optString("name").ifBlank { return@mapNotNull null }.take(300))
        }
    }

    /**
     * Up to [shown] library files, paging on by the count already collected and dropping repeats the server
     * sends again. Stops at a short or empty page, at a page with nothing new (a server that ignores the skip
     * would otherwise be asked for the same page forever), or when [active] goes false (the viewer left).
     */
    fun firstEntries(source: Source, shown: Int, pageSize: Int, active: () -> Boolean = { true }): List<Entry> {
        return AioLibraryPager({ skip -> entries(source, skip) }, shown, pageSize / 2, active).next()
    }

    /**
     * The file's playable link. A library entry holds its video(s) in its meta; the stream is asked for by the video's
     * id (AIOStreams answers the entry's own id with an error).
     */
    fun link(source: Source, entry: Entry): Link? {
        val meta = JSONObject(fetch("${source.address}/meta/library/${Net.encode(entry.id)}.json")).optJSONObject("meta")
        val video = meta?.optJSONArray("videos")?.optJSONObject(0)?.optString("id")?.takeIf { it.isNotBlank() }
            ?: meta?.optJSONObject("behaviorHints")?.optString("defaultVideoId")?.takeIf { it.isNotBlank() } ?: entry.id
        val streams = JSONObject(fetch("${source.address}/stream/library/${Net.encode(video)}.json")).optJSONArray("streams") ?: return null
        return (0 until streams.length()).mapNotNull { streams.optJSONObject(it) }.firstNotNullOfOrNull { stream ->
            val url = stream.optString("url").takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return@firstNotNullOfOrNull null
            val request = stream.optJSONObject("behaviorHints")?.optJSONObject("proxyHeaders")?.optJSONObject("request")
            Link(url, request?.keys()?.asSequence()?.mapNotNull { name ->
                val value = request.optString(name)
                if (name.isBlank() || name.any { it <= ' ' || it == ':' } || value.any { it == '\r' || it == '\n' }) null else name to value
            }?.take(20)?.toMap().orEmpty())
        }
    }

    companion object {
        private val manifests = mutableMapOf<String, List<String>>()

        fun libraryCatalogs(manifest: JSONObject): List<String> {
            val catalogs = manifest.optJSONArray("catalogs") ?: return emptyList()
            return (0 until catalogs.length()).mapNotNull { catalogs.optJSONObject(it) }
                .filter { it.optString("type") == "library" && it.optString("id").isNotBlank() }.map { it.optString("id") }
        }
    }
}

/**
 * One "Show more" batch at a time from AIOStreams' paged library catalog. Pages are fetched once, in order,
 * starting where the last batch stopped ([fetchPage] gets the raw skip offset), and ids already handed out are
 * dropped, so a later batch never asks for a page again. [exhausted] once an empty or short page says the library
 * is over; [shortPage] is the smallest page that still means more may follow (the server pages at 50, so a page
 * under that is the last one). Call [next] on a worker.
 */
internal class AioLibraryPager(
    private val fetchPage: (skip: Int) -> List<AioLibrary.Entry>,
    private val batchSize: Int,
    private val shortPage: Int = batchSize / 2,
    private val active: () -> Boolean = { true },
) {
    private var skip = 0
    private val seen = mutableSetOf<String>()
    /** Fresh entries fetched past a full batch's end, handed out by the next batch. */
    private val buffered = mutableListOf<AioLibrary.Entry>()

    var exhausted = false
        private set

    /** The next fresh entries, fetching pages until the batch fills or the library ends. */
    fun next(): List<AioLibrary.Entry> {
        val fresh = buffered.toMutableList()
        buffered.clear()
        while (fresh.size < batchSize && !exhausted && active()) {
            val page = fetchPage(skip)
            if (page.isEmpty()) { exhausted = true; break }
            val before = seen.size
            skip += page.size
            page.forEach { entry ->
                if (seen.add(entry.id)) {
                    if (fresh.size < batchSize) fresh += entry else buffered += entry
                }
            }
            if (seen.size == before || page.size < shortPage) exhausted = true
        }
        return fresh
    }
}
