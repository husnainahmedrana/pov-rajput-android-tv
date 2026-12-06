package dev.pov.tv.data

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * An IPTV source the viewer added: an M3U playlist link, or an Xtream login (server, username, password). Kept in
 * SecureStore, since playlist links and logins are credentials.
 */
internal data class IptvAccount(val id: String, val name: String, val kind: String, val server: String, val username: String = "", val password: String = "",
                                val enabled: Boolean = true,
                                /** A TV guide (XMLTV) link typed for a playlist; blank: the one the playlist names, if any. */
                                val guide: String = "") {
    val xtream get() = kind == XTREAM
    /** The in-app add-on address this source answers on (see [Iptv.handle]); it carries no credentials. */
    val address get() = IptvAccounts.address(id)

    companion object {
        const val M3U = "m3u"
        const val XTREAM = "xtream"
    }
}

internal class IptvAccounts(private val get: (String) -> String, private val put: (String, String) -> Unit) {
    constructor(store: SecureStore) : this({ store.get(it) }, { key, value -> store.put(key, value) })

    fun load(): List<IptvAccount> = try {
        val array = JSONArray(get(KEY).ifBlank { "[]" })
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }.map {
            IptvAccount(it.getString("id"), it.getString("name"), it.getString("kind"), it.getString("server"), it.optString("username"), it.optString("password"),
                it.optBoolean("enabled", true), it.optString("guide"))
        }
    } catch (_: Exception) { emptyList() }

    fun save(accounts: List<IptvAccount>) {
        put(KEY, JSONArray().apply {
            accounts.forEach { put(JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind).put("server", it.server)
                .put("username", it.username).put("password", it.password).put("enabled", it.enabled).put("guide", it.guide)) }
        }.toString())
    }

    companion object {
        const val KEY = "iptv.accounts.v1"
        /** The master switch (Settings → Sources → Link types): "true" when every IPTV source is off. */
        const val OFF = "iptv.off"
        /** A name that never resolves (.invalid), so these addresses can only ever be answered inside the app. */
        const val HOST = "iptv.nabrio.invalid"
        private val ADDRESS = Regex("^https://iptv\\.nabrio\\.invalid/([A-Za-z0-9-]{1,64})(?:/|$)")

        fun address(id: String) = "https://$HOST/$id"
        fun idOf(address: String): String? = ADDRESS.find(address.trim())?.groupValues?.get(1)

        fun create(name: String, kind: String, server: String, username: String = "", password: String = "") =
            IptvAccount(UUID.randomUUID().toString(), name.trim().take(40).ifBlank { "IPTV" }, kind, server.trim(), username.trim(), password.trim())

        /** An Xtream server address as typed ("host:8080", "http://host/", ".../player_api.php"), as "http(s)://host[:port]". */
        fun server(value: String): String {
            var clean = value.trim().substringBefore('?').trimEnd('/')
            listOf("/player_api.php", "/get.php").forEach { clean = clean.removeSuffix(it) }
            if (!clean.contains("://")) clean = "http://$clean"
            val uri = URI(clean)
            require(uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) { "Enter the server address (http://…)." }
            require(!uri.host.isNullOrBlank() && uri.userInfo == null) { "Enter the server address (http://…)." }
            return clean.trimEnd('/')
        }

        /** A pasted Xtream playlist link ("…/get.php?username=…&password=…") as (server, username, password). */
        fun xtreamFromLink(link: String): Triple<String, String, String>? = try {
            val uri = URI(link.trim())
            val path = uri.path.orEmpty()
            if (!(uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) || uri.host.isNullOrBlank()) null
            else if (!path.endsWith("/get.php") && !path.endsWith("/player_api.php")) null
            else {
                val query = Iptv.query(uri.rawQuery.orEmpty())
                val user = query["username"].orEmpty(); val pass = query["password"].orEmpty()
                if (user.isBlank() || pass.isBlank()) null else Triple(server(link), user, pass)
            }
        } catch (_: Exception) { null }
    }
}

internal data class IptvLink(val url: String, val headers: Map<String, String> = emptyMap())
internal data class IptvChannel(val id: String, val name: String, val logo: String, val group: String, val links: List<IptvLink>,
                                /** The channel's id in the playlist's TV guide (M3U "tvg-id"); Xtream asks its guide by stream id. */
                                val epg: String = "")
/** One programme of a channel's TV guide; times in epoch milliseconds. */
internal data class IptvProgramme(val title: String, val start: Long, val stop: Long, val description: String = "")
/** A film or show in an Xtream account's library. [tmdb] when the provider lists it. */
internal data class IptvTitle(val id: String, val name: String, val year: Int?, val tmdb: String, val ext: String)
/** What a movie or show page knows about its title, to find it in an IPTV library. */
/** [runtimeSecs]: the film's or a typical episode's length, for a size when the provider's info has a bitrate but no length. */
internal data class IptvLookup(val name: String, val year: Int?, val tmdb: String, val runtimeSecs: Long? = null)
/** How far a check has got: the list being read ("login", "channels", "movie", "series") and the titles read in each so far. */
internal data class IptvProgress(val step: String, val channels: Int = 0, val movies: Int = 0, val shows: Int = 0, val done: Set<String> = emptySet())

/** What adding a source found, for the confirmation. */
internal data class IptvSummary(val channels: Int, val groups: List<String>, val movies: Int, val shows: Int, val expires: Long?)

/**
 * IPTV sources as add-ons inside the app: [handle] answers the add-on calls (catalog, stream) for addresses on
 * [IptvAccounts.HOST], so the Live TV tab, channel search, the links page and movie/show links work for IPTV exactly as
 * for any add-on. Lists are downloaded once and kept on disk for [KEEP_MS]; channels play straight from the provider.
 */
internal class Iptv(
    private val accounts: () -> List<IptvAccount>,
    private val dir: File,
    private val open: (String, Map<String, String>) -> InputStream = ::httpOpen,
    private val switchedOn: () -> Boolean = { true },
    private val titleOf: (String, String) -> IptvLookup? = ::cinemetaTitle,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Kept<T>(val at: Long, val value: T)
    private val channelCache = ConcurrentHashMap<String, Kept<List<IptvChannel>>>()
    private val episodeCache = ConcurrentHashMap<String, Kept<JSONObject>>()
    private val vodCache = ConcurrentHashMap<String, JSONObject>()
    private val formats = ConcurrentHashMap<String, String>()
    private val lookups = ConcurrentHashMap<String, java.util.Optional<IptvLookup>>()
    private val guides = ConcurrentHashMap<String, Kept<List<IptvProgramme>>>()
    private val playlistGuides = ConcurrentHashMap<String, Kept<Map<String, List<IptvProgramme>>>>()
    @Volatile private var hosts: Set<String> = emptySet()
    /** The running check's counter (only on the thread doing the check): each list reports how many titles it has read. */
    private val counting = ThreadLocal<((String, Int) -> Unit)?>()
    private fun counted(step: String, read: Int) { counting.get()?.invoke(step, read) }

    /** True when [url] is on one of the viewer's IPTV servers: such links get one connection only (no preview decoder). */
    fun owns(url: String): Boolean {
        if (hosts.isEmpty()) refreshHosts()
        val host = runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull() ?: return false
        return host in hosts
    }

    fun refreshHosts() {
        hosts = accounts().filter { it.enabled }.mapNotNull { account ->
            runCatching { URI(account.server).host?.lowercase(Locale.ROOT) }.getOrNull()
        }.toSet()
        knownHosts = hosts
    }

    /** Drops what was kept for [account], so its lists are downloaded afresh. */
    fun forget(account: IptvAccount) {
        channelCache.remove(account.id)
        playlistGuides.keys.removeIf { it.startsWith(account.id + "|") }
        guides.keys.removeIf { it.startsWith("${account.id}:") }
        episodeCache.keys.removeIf { it.startsWith("${account.id}:") }
        dir.listFiles()?.filter { it.name.startsWith(account.id) }?.forEach { it.delete() }
        refreshHosts()
    }

    /** Checks a new source and reads its lists (so they are ready): channels, categories and, for Xtream, films and shows. */
    fun check(account: IptvAccount, progress: (IptvProgress) -> Unit = {}): IptvSummary {
        forget(account)
        var state = IptvProgress("login")
        var last = 0L
        progress(state)
        // Counts are passed on about four times a second, and every time a list finishes.
        counting.set { step, read ->
            state = when (step) {
                "channels" -> state.copy(step = step, channels = read)
                "movie" -> state.copy(step = step, movies = read)
                else -> state.copy(step = step, shows = read)
            }
            val time = now()
            if (time - last >= 100) { last = time; progress(state) }
        }
        fun finished(step: String) { state = state.copy(done = state.done + step); progress(state) }
        try {
        var expires: Long? = null
        if (account.xtream) {
            val info = readJson(xtream(account, null)).optJSONObject("user_info")
                ?: throw IllegalStateException("The server did not answer as an Xtream server. Check the address.")
            if (info.optString("auth") == "0" || info.optInt("auth", 1) == 0) throw IllegalStateException("The server refused this username or password.")
            val status = info.optString("status")
            if (status.isNotBlank() && !status.equals("Active", true)) throw IllegalStateException("This account is $status.")
            expires = info.optString("exp_date").toLongOrNull()?.takeIf { it > 0 }?.times(1000)
            rememberFormat(account, info)
        }
        finished("login")
        val channels = channels(account)
        state = state.copy(channels = channels.size); finished("channels")
        val movies = if (account.xtream) runCatching { count(titles(account, "movie")) }.getOrDefault(0) else 0
        if (account.xtream) { state = state.copy(movies = movies); finished("movie") }
        val shows = if (account.xtream) runCatching { count(titles(account, "series")) }.getOrDefault(0) else 0
        if (account.xtream) { state = state.copy(shows = shows); finished("series") }
        refreshHosts()
        if (channels.isEmpty() && movies == 0 && shows == 0) throw IllegalStateException("This source has no channels.")
        return IptvSummary(channels.size, groups(channels), movies, shows, expires)
        } finally { counting.remove() }
    }

    fun groups(account: IptvAccount): List<String> = groups(channels(account))
    private fun groups(channels: List<IptvChannel>) = channels.map { it.group }.filter(String::isNotBlank).distinct().take(MAX_GROUPS)

    /** Every channel of a source, from the disk copy while it is fresh. */
    fun channels(account: IptvAccount): List<IptvChannel> {
        channelCache[account.id]?.takeIf { now() - it.at < CHANNELS_KEEP_MS }?.let { return it.value }
        val array = kept("${account.id}-channels.json", CHANNELS_KEEP_MS) {
            JSONArray().apply { downloadChannels(account).forEach { put(channelJson(it)) } }
        }
        val list = (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(::channelOf) }
        channelCache[account.id] = Kept(now(), list)
        return list
    }

    private fun downloadChannels(account: IptvAccount): List<IptvChannel> = if (!account.xtream) {
        var guide = ""
        open(account.server, emptyMap()).use { M3u.parse(it.bufferedReader().lineSequence(), guide = { address -> guide = address }) { read -> counted("channels", read) } }
            .also { runCatching { dir.mkdirs(); File(dir, "${account.id}-guide-link.txt").writeText(guide) } }
    } else {
        val categories = open(xtream(account, "get_live_categories"), emptyMap()).use { readObjects(it, setOf("category_id", "category_name")) }
            .associate { it["category_id"].orEmpty() to it["category_name"].orEmpty().trim() }
        open(xtream(account, "get_live_streams"), emptyMap()).use { input ->
            var read = 0
            ArrayList<Map<String, String>>().also { rows -> forEachObject(input, setOf("stream_id", "name", "stream_icon", "category_id")) { rows += it; counted("channels", ++read) } }
        }.mapNotNull { row ->
                val id = row["stream_id"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val name = AddonContent.cleanName(row["name"].orEmpty()).ifBlank { return@mapNotNull null }
                // The link is built when played (it holds the login), so the cached list holds no credentials.
                IptvChannel("x:$id", name.take(200), web(row["stream_icon"].orEmpty()), categories[row["category_id"]].orEmpty(), emptyList())
            }.take(M3u.MAX_CHANNELS)
    }

    /**
     * A library (films or shows) as a file of lines "key<TAB>id<TAB>name<TAB>year<TAB>tmdb<TAB>ext", one per name key,
     * written while the provider's list streams in: lists of 200,000 films (70 MB) never sit in memory. The first line
     * is "#<TAB>count".
     */
    private fun titles(account: IptvAccount, type: String): File = keptFile("${account.id}-$type.tsv") { out ->
        val action = if (type == "movie") "get_vod_streams" else "get_series"
        val idField = if (type == "movie") "stream_id" else "series_id"
        val body = StringBuilder()
        var count = 0
        open(xtream(account, action), emptyMap()).use { input ->
            forEachObject(input, setOf(idField, "name", "year", "releaseDate", "release_date", "tmdb", "tmdb_id", "container_extension")) { row ->
                val id = row[idField]?.let(::field)?.takeIf { it.isNotBlank() } ?: return@forEachObject
                val name = AddonContent.cleanName(field(row["name"].orEmpty())).ifBlank { return@forEachObject }
                val year = listOf(row["year"], row["releaseDate"], row["release_date"]).firstNotNullOfOrNull { IptvNames.year(it.orEmpty()) } ?: IptvNames.year(name)
                val tmdb = row["tmdb"].orEmpty().ifBlank { row["tmdb_id"].orEmpty() }.takeIf { it.isNotBlank() && it.all(Char::isDigit) && it != "0" }.orEmpty()
                val line = "$id\t${name.take(300)}\t${year ?: 0}\t$tmdb\t${row["container_extension"].orEmpty().filter(Char::isLetterOrDigit).take(5)}"
                // A TMDB id (when the provider lists one) is a key too: it finds the title under any name.
                (IptvNames.keys(name) + listOfNotNull(tmdb.takeIf { it.isNotBlank() }?.let { "tmdb:$it" }))
                    .forEach { key -> body.append(key).append('\t').append(line).append('\n') }
                count++
                counted(type, count)
                // Written out in pieces so the text never grows large either.
                if (body.length > 256 * 1024) { out.write(body.toString()); body.setLength(0) }
            }
        }
        out.write(body.toString())
        out.write("#\t$count\n")
    }

    /** How many titles a library file holds (its last line). */
    private fun count(file: File): Int = runCatching {
        java.io.RandomAccessFile(file, "r").use { raf ->
            val tail = ByteArray(minOf(64L, raf.length()).toInt())
            raf.seek(raf.length() - tail.size); raf.readFully(tail)
            String(tail).trimEnd().substringAfterLast('\n').removePrefix("#\t").toInt()
        }
    }.getOrDefault(0)

    /**
     * A list file kept on disk. Fresh (under [KEEP_MS]) it is used as it is; older, it is still used at once while a fresh
     * copy downloads in the background, so a link search never waits for a large list. Only a first download waits.
     */
    private fun keptFile(name: String, keepMs: Long = KEEP_MS, write: (java.io.Writer) -> Unit): File {
        val file = File(dir, name)
        fun fetch() {
            dir.mkdirs()
            val temp = File(dir, "$name.${UUID.randomUUID()}.tmp")
            try {
                temp.bufferedWriter().use(write)
                if (!temp.renameTo(file)) { file.delete(); if (!temp.renameTo(file)) throw IllegalStateException("The IPTV list could not be saved.") }
            } finally { temp.delete() }
        }
        if (file.isFile && file.length() > 0) {
            if (now() - file.lastModified() >= keepMs && refreshing.add(name)) Thread({
                try { runCatching { fetch() } } finally { refreshing.remove(name) }
            }, "iptv-refresh").apply { isDaemon = true }.start()
            return file
        }
        fetch()
        return file
    }

    private fun kept(name: String, keepMs: Long = KEEP_MS, download: () -> JSONArray): JSONArray {
        val file = keptFile(name, keepMs) { out -> out.write(download().toString()) }
        return JSONArray(file.readText())
    }

    private val refreshing = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    // ---- The add-on calls ----

    /** The answer to an add-on call on [IptvAccounts.HOST], or null for any other address. */
    fun handle(url: String): JSONObject? {
        val id = IptvAccounts.idOf(url) ?: return null
        val account = accounts().firstOrNull { it.id == id } ?: throw IllegalStateException("This IPTV source was removed.")
        val parts = url.substringBefore('?').removePrefix(account.address).trim('/').split('/')
        if (!account.enabled || !switchedOn()) return when (parts.firstOrNull()) {
            "catalog" -> JSONObject().put("metas", JSONArray())
            "stream" -> JSONObject().put("streams", JSONArray())
            else -> manifest(account)
        }
        return when {
            parts == listOf("manifest.json") -> manifest(account)
            parts.size >= 3 && parts[0] == "catalog" -> catalog(account, query(if (parts.size >= 4) parts[3].removeSuffix(".json") else ""))
            parts.size == 3 && parts[0] == "stream" -> JSONObject().put("streams", streams(account, parts[1], decode(parts[2].removeSuffix(".json"))))
            parts.size == 3 && parts[0] == "meta" -> throw IllegalStateException("No details for this channel.")
            else -> throw IllegalStateException("Not found.")
        }
    }

    private fun manifest(account: IptvAccount) = JSONObject()
        .put("id", "nabrio.iptv.${account.id}").put("name", account.name).put("version", "1.0.0")
        .put("types", JSONArray(listOf("tv", "movie", "series")))
        .put("resources", JSONArray().put("catalog").put(JSONObject().put("name", "stream").put("types", JSONArray(listOf("tv", "movie", "series")))
            .put("idPrefixes", JSONArray(listOf("tt", "x:", "m:")))))
        .put("catalogs", JSONArray().put(JSONObject().put("type", CatalogAddons.LIVE).put("id", LIVE_CATALOG).put("name", account.name)
            .put("extra", JSONArray().put(JSONObject().put("name", "genre").put("options", JSONArray(runCatching { groups(account) }.getOrDefault(emptyList()))))
                .put(JSONObject().put("name", "search")).put(JSONObject().put("name", "skip")))))

    private fun catalog(account: IptvAccount, extra: Map<String, String>): JSONObject {
        val genre = extra["genre"].orEmpty(); val search = extra["search"].orEmpty()
        val skip = extra["skip"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val list = channels(account).asSequence()
            .filter { genre.isBlank() || it.group == genre }
            .filter { search.isBlank() || LiveSearch.matches(it.name, search) }
            .drop(skip).take(PAGE).toList()
        return JSONObject().put("metas", JSONArray().apply {
            list.forEach { put(JSONObject().put("id", it.id).put("type", CatalogAddons.LIVE).put("name", it.name).put("poster", it.logo).put("logo", it.logo)) }
        })
    }

    private fun streams(account: IptvAccount, type: String, id: String): JSONArray = when {
        type == CatalogAddons.LIVE || id.startsWith("x:") || id.startsWith("m:") -> liveStreams(account, id)
        !account.xtream || !id.startsWith("tt") -> JSONArray()
        type == "movie" -> movieStreams(account, id)
        type == "series" -> episodeStreams(account, id)
        else -> JSONArray()
    }

    private fun liveStreams(account: IptvAccount, id: String): JSONArray {
        val channel = channels(account).firstOrNull { it.id == id } ?: return JSONArray()
        val links = if (account.xtream) listOf(IptvLink(play(account, "live", id.removePrefix("x:"), format(account)))) else channel.links
        return JSONArray().apply {
            links.forEachIndexed { index, link ->
                put(stream(account, if (links.size > 1) "${channel.name} · ${index + 1}" else channel.name, link, "live"))
            }
        }
    }

    private fun movieStreams(account: IptvAccount, imdb: String): JSONArray {
        val want = lookup("movie", imdb) ?: return JSONArray()
        val found = find(titles(account, "movie"), want).take(MAX_LINKS)
        val details = vodInfo(account, found.map { it.id })
        return JSONArray().apply {
            found.forEach { title ->
                val ext = title.ext.ifBlank { "mp4" }
                // The provider's own name, language label and all ("EN: Inception (2010) 4K"), so the copies can be told apart.
                put(stream(account, "${title.name}.$ext", IptvLink(play(account, "movie", title.id, ext)), "vod", details[title.id], want.runtimeSecs))
            }
        }
    }

    private fun episodeStreams(account: IptvAccount, id: String): JSONArray {
        val parts = id.split(':')
        val season = parts.getOrNull(1)?.toIntOrNull() ?: return JSONArray()
        val episode = parts.getOrNull(2)?.toIntOrNull() ?: return JSONArray()
        val want = lookup("series", parts[0]) ?: return JSONArray()
        return JSONArray().apply {
            find(titles(account, "series"), want).take(3).forEach { show ->
                val info = seriesInfo(account, show.id) ?: return@forEach
                IptvEpisodes.find(info, season, episode)?.let { (episodeId, ext) ->
                    val name = "${show.name} S${season.toString().padStart(2, '0')}E${episode.toString().padStart(2, '0')}.${ext.ifBlank { "mp4" }}"
                    put(stream(account, name, IptvLink(play(account, "series", episodeId, ext.ifBlank { "mp4" })), "vod",
                        IptvEpisodes.item(info, season, episode)?.optJSONObject("info"), want.runtimeSecs))
                }
            }
        }
    }

    private fun stream(account: IptvAccount, title: String, link: IptvLink, group: String, details: JSONObject? = null, runtimeSecs: Long? = null) = JSONObject()
        .put("name", account.name).put("title", title).put("url", link.url)
        .apply { IptvDetails.height(details)?.let { put("resolution", "${it}p") } }
        .put("behaviorHints", JSONObject().put("notWebReady", true).put("bingeGroup", "nabrio-iptv-$group-${account.id}").put("filename", title)
            .apply { IptvDetails.bytes(details, runtimeSecs)?.let { put("videoSize", it) } }
            .apply { if (link.headers.isNotEmpty()) put("proxyHeaders", JSONObject().put("request", JSONObject(link.headers))) })

    private fun lookup(type: String, imdb: String): IptvLookup? {
        lookups["$type:$imdb"]?.let { return it.orElse(null) }
        val found = runCatching { titleOf(type, imdb) }.getOrNull()
        lookups["$type:$imdb"] = java.util.Optional.ofNullable(found)
        return found
    }

    /**
     * The library's titles that are [want]: same plain name and year (a year either way), not pointing at another TMDB
     * title; English and unlabelled copies first. The file is read line by line; only matching lines are kept.
     */
    private fun find(file: File, want: IptvLookup): List<IptvTitle> {
        val key = AddonMatch.key(want.name)
        val byId = want.tmdb.takeIf { it.isNotBlank() }?.let { "tmdb:$it\t" }
        if (key.isBlank() && byId == null) return emptyList()
        val prefix = "$key\t"
        val hits = LinkedHashMap<String, IptvTitle>()
        val sameId = LinkedHashMap<String, IptvTitle>()
        file.bufferedReader().useLines { lines ->
            lines.forEach { line ->
                if (byId != null && line.startsWith(byId)) {
                    val parts = line.split('\t')
                    if (parts.size >= 6) sameId.putIfAbsent(parts[1], IptvTitle(parts[1], parts[2], parts[3].toIntOrNull()?.takeIf { it > 0 }, parts[4], parts[5]))
                    return@forEach
                }
                if (key.isBlank() || !line.startsWith(prefix)) return@forEach
                val parts = line.split('\t')
                if (parts.size < 6) return@forEach
                val title = IptvTitle(parts[1], parts[2], parts[3].toIntOrNull()?.takeIf { it > 0 }, parts[4], parts[5])
                val sameYear = want.year == null || title.year == null || kotlin.math.abs(title.year - want.year) <= 1
                val sameTmdb = title.tmdb.isBlank() || want.tmdb.isBlank() || title.tmdb == want.tmdb
                if (sameYear && sameTmdb) hits.putIfAbsent(title.id, title)
            }
        }
        // Titles with the same TMDB id first (whatever the provider called them), then same name and year.
        return sameId.values.sortedBy { IptvNames.rank(it.name) } + hits.values.filter { it.id !in sameId }.sortedBy { IptvNames.rank(it.name) }
    }

    /**
     * Each film's info (resolution, bitrate, length) for its quality and size on the link list: asked for side by side,
     * a few seconds at most, kept for the session. A film whose info doesn't come back in time is listed without them.
     */
    private fun vodInfo(account: IptvAccount, ids: List<String>): Map<String, JSONObject> {
        val result = HashMap<String, JSONObject>()
        val missing = ids.filter { id -> vodCache["${account.id}:$id"]?.let { result[id] = it; false } ?: true }
        if (missing.isEmpty()) return result
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(missing.size, 4))
        try {
            val asks = missing.associateWith { id ->
                pool.submit<JSONObject?> { runCatching { readJson(xtream(account, "get_vod_info", "&vod_id=${enc(id)}")).optJSONObject("info") }.getOrNull() }
            }
            val until = System.currentTimeMillis() + VOD_INFO_WAIT_MS
            asks.forEach { (id, ask) ->
                val info = runCatching { ask.get((until - System.currentTimeMillis()).coerceAtLeast(1), java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
                if (info != null) { vodCache["${account.id}:$id"] = info; result[id] = info }
            }
        } finally { pool.shutdownNow() }
        return result
    }

    private fun seriesInfo(account: IptvAccount, seriesId: String): JSONObject? {
        val key = "${account.id}:$seriesId"
        episodeCache[key]?.takeIf { now() - it.at < KEEP_MS }?.let { return it.value }
        return runCatching { readJson(xtream(account, "get_series_info", "&series_id=${enc(seriesId)}")) }.getOrNull()
            ?.also { episodeCache[key] = Kept(now(), it) }
    }

    // ---- TV guide ----

    /** What is on [channelId] now and next, as already fetched (no network): for the player, which opens at once. */
    fun guideKept(accountId: String, channelId: String): List<IptvProgramme> =
        guides["$accountId:$channelId"]?.value.orEmpty().filter { it.stop > now() }

    /**
     * The current and next few programmes of a channel (empty when the source has no guide for it). Xtream asks the
     * provider for that one channel; a playlist reads the guide file it names (XMLTV), kept on disk like the lists.
     */
    fun guide(accountId: String, channelId: String): List<IptvProgramme> {
        val key = "$accountId:$channelId"
        guides[key]?.let { kept -> if (IptvGuide.fresh(kept.value, kept.at, now())) return kept.value.filter { it.stop > now() } }
        val account = accounts().firstOrNull { it.id == accountId && it.enabled }?.takeIf { switchedOn() } ?: return emptyList()
        val list = runCatching {
            if (account.xtream) IptvGuide.shortEpg(readJson(xtream(account, "get_short_epg", "&stream_id=${enc(channelId.removePrefix("x:"))}&limit=$GUIDE_ITEMS")))
            else channels(account).firstOrNull { it.id == channelId }?.epg?.takeIf { it.isNotBlank() }?.let { playlistGuide(account)[it] }.orEmpty()
        }.getOrDefault(emptyList()).filter { it.stop > now() }.sortedBy { it.start }.take(GUIDE_ITEMS)
        guides[key] = Kept(now(), list)
        return list
    }

    private fun playlistGuide(account: IptvAccount): Map<String, List<IptvProgramme>> {
        playlistGuides[account.id + "|" + account.guide]?.takeIf { now() - it.at < GUIDE_FILE_MS }?.let { return it.value }
        val link = account.guide.trim().ifBlank { runCatching { File(dir, "${account.id}-guide-link.txt").readText().trim() }.getOrDefault("") }
        if (!link.startsWith("http://", true) && !link.startsWith("https://", true)) return emptyMap()
        val wanted = channels(account).mapNotNull { it.epg.takeIf(String::isNotBlank) }.toSet()
        if (wanted.isEmpty()) return emptyMap()
        // Named after the link too, so a changed guide link is read afresh.
        val file = keptFile("${account.id}-guide-${Integer.toHexString(link.hashCode())}.tsv") { out ->
            val from = now(); val until = from + KEEP_MS * 3
            open(link, emptyMap()).use { input ->
                IptvGuide.readXmltv(input, wanted) { channel, programme ->
                    if (programme.stop > from && programme.start < until)
                        out.write("${field(channel)}\t${programme.start}\t${programme.stop}\t${field(programme.title)}\t${field(programme.description)}\n")
                }
            }
        }
        val map = HashMap<String, MutableList<IptvProgramme>>()
        file.forEachLine { line ->
            val parts = line.split('\t')
            if (parts.size >= 4) map.getOrPut(parts[0]) { ArrayList() } += IptvProgramme(parts[3], parts[1].toLongOrNull() ?: return@forEachLine, parts[2].toLongOrNull() ?: return@forEachLine, parts.getOrNull(4).orEmpty())
        }
        map.values.forEach { it.sortBy(IptvProgramme::start) }
        playlistGuides[account.id + "|" + account.guide] = Kept(now(), map)
        return map
    }

    // ---- Xtream ----

    private fun xtream(account: IptvAccount, action: String?, extra: String = "") =
        "${account.server}/player_api.php?username=${enc(account.username)}&password=${enc(account.password)}" + (action?.let { "&action=$it" } ?: "") + extra

    private fun play(account: IptvAccount, kind: String, id: String, ext: String) =
        "${account.server}/$kind/${enc(account.username)}/${enc(account.password)}/${enc(id)}.$ext"

    /** Live channels as HLS (.m3u8) when the account allows it, which players handle best; else MPEG-TS. */
    private fun format(account: IptvAccount): String = formats[account.id] ?: runCatching {
        readJson(xtream(account, null)).optJSONObject("user_info")?.let { rememberFormat(account, it) }
        formats[account.id]
    }.getOrNull() ?: "m3u8"

    private fun rememberFormat(account: IptvAccount, info: JSONObject) {
        val allowed = info.optJSONArray("allowed_output_formats")?.let { array -> (0 until array.length()).map { array.optString(it).lowercase(Locale.ROOT) } }.orEmpty()
        formats[account.id] = if (allowed.isEmpty() || "m3u8" in allowed) "m3u8" else if ("ts" in allowed) "ts" else allowed.first().filter(Char::isLetterOrDigit).ifBlank { "m3u8" }
    }

    private fun readJson(url: String): JSONObject {
        val text = open(url, emptyMap()).use { it.bufferedReader().readText() }.trim()
        return if (text.startsWith("{")) JSONObject(text) else JSONObject()
    }

    companion object {
        /** The viewer's IPTV servers, for the IPTV badge on their links (kept up to date by refreshHosts). */
        @Volatile private var knownHosts: Set<String> = emptySet()
        fun isIptvLink(url: String): Boolean = knownHosts.isNotEmpty() &&
            runCatching { URI(url).host?.lowercase(Locale.ROOT) }.getOrNull()?.let { it in knownHosts } == true

        const val LIVE_CATALOG = "live"
        private const val GUIDE_ITEMS = 16
        private const val GUIDE_FILE_MS = 60 * 60 * 1000L
        const val KEEP_MS = 12 * 60 * 60 * 1000L
        /** Channel lists are read again sooner: sports providers name channels after today's events. */
        const val CHANNELS_KEEP_MS = 3 * 60 * 60 * 1000L
        private const val PAGE = 100
        private const val MAX_LINKS = 6
        private const val VOD_INFO_WAIT_MS = 4_000L
        private const val MAX_GROUPS = 400
        private const val MAX_BYTES = 120L * 1024 * 1024
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 12) Nabrio IPTV"

        private fun enc(value: String) = Net.encode(value)
        /** A list value as one line of a list file: no tabs or line breaks. */
        private fun field(value: String) = value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
        internal fun decode(value: String): String = runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

        internal fun query(value: String): Map<String, String> = value.split('&').filter { it.contains('=') }
            .associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=')) }

        private fun web(value: String): String = try {
            val uri = URI(value.trim())
            if ((uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && !uri.host.isNullOrBlank() && uri.userInfo == null) value.trim() else ""
        } catch (_: Exception) { "" }

        private fun channelJson(channel: IptvChannel) = JSONObject().put("i", channel.id).put("n", channel.name).put("l", channel.logo).put("g", channel.group).put("e", channel.epg)
            .put("u", JSONArray().apply { channel.links.forEach { put(JSONObject().put("u", it.url).put("h", JSONObject(it.headers))) } })

        private fun channelOf(json: JSONObject): IptvChannel {
            val links = json.optJSONArray("u") ?: JSONArray()
            return IptvChannel(json.optString("i"), json.optString("n"), json.optString("l"), json.optString("g"),
                (0 until links.length()).mapNotNull { links.optJSONObject(it) }.map { link ->
                    val headers = link.optJSONObject("h")
                    IptvLink(link.optString("u"), headers?.keys()?.asSequence()?.associateWith { headers.optString(it) }.orEmpty())
                }, json.optString("e"))
        }

        internal fun readObjects(input: InputStream, fields: Set<String>): List<Map<String, String>> =
            ArrayList<Map<String, String>>().also { rows -> forEachObject(input, fields) { rows += it } }

        /** Reads a JSON list of objects one at a time, keeping only [fields] as text: provider lists can be tens of MB. */
        internal fun forEachObject(input: InputStream, fields: Set<String>, each: (Map<String, String>) -> Unit) {
            val reader = JsonReader(input.bufferedReader())
            reader.isLenient = true
            if (reader.peek() != JsonToken.BEGIN_ARRAY) return
            reader.beginArray()
            while (reader.hasNext()) {
                if (reader.peek() != JsonToken.BEGIN_OBJECT) { reader.skipValue(); continue }
                val row = HashMap<String, String>()
                reader.beginObject()
                while (reader.hasNext()) {
                    val name = reader.nextName()
                    if (name !in fields) { reader.skipValue(); continue }
                    when (reader.peek()) {
                        JsonToken.STRING, JsonToken.NUMBER -> row[name] = reader.nextString()
                        JsonToken.BOOLEAN -> row[name] = reader.nextBoolean().toString()
                        JsonToken.NULL -> reader.nextNull()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                each(row)
            }
        }

        /** Opens a provider address (http or https: many IPTV servers have no certificate), following redirects. */
        internal fun httpOpen(address: String, headers: Map<String, String>): InputStream {
            var target = address
            repeat(6) {
                val url = URL(target)
                require((url.protocol == "http" || url.protocol == "https") && !url.host.isNullOrBlank()) { "The IPTV address is not valid." }
                val connection = url.openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 20_000; connection.readTimeout = 60_000
                connection.setRequestProperty("User-Agent", headers["User-Agent"] ?: USER_AGENT)
                headers.filterKeys { it != "User-Agent" }.forEach { (key, value) -> connection.setRequestProperty(key, value) }
                val code = try { connection.responseCode } catch (error: Exception) {
                    connection.disconnect()
                    // Never the address in the message: it can hold the login.
                    throw IllegalStateException("The IPTV server could not be reached.", error)
                }
                if (code in 300..399) {
                    val next = connection.getHeaderField("Location"); connection.disconnect()
                    target = URL(url, next ?: throw IllegalStateException("The IPTV server sent a broken redirect.")).toString()
                    return@repeat
                }
                if (code !in 200..299) {
                    connection.disconnect()
                    throw IllegalStateException(when (code) {
                        401, 403 -> "The IPTV server refused access (check the login, or the account may have expired)."
                        404 -> "The IPTV server has no such playlist."
                        else -> "The IPTV server answered with error $code."
                    })
                }
                return object : FilterInputStream(connection.inputStream) {
                    private var read = 0L
                    private fun count(n: Int): Int { if (n > 0) { read += n; if (read > MAX_BYTES) throw IllegalStateException("This IPTV list is too large.") }; return n }
                    override fun read(): Int = super.read().also { if (it >= 0) count(1) }
                    override fun read(b: ByteArray, off: Int, len: Int): Int = count(super.read(b, off, len))
                    override fun close() { try { super.close() } finally { connection.disconnect() } }
                }
            }
            throw IllegalStateException("The IPTV server redirected too many times.")
        }

        /** A title's name, year and TMDB id from Cinemeta, by its IMDb id. */
        internal fun cinemetaTitle(type: String, imdb: String): IptvLookup? {
            val meta = Net.publicJson("https://v3-cinemeta.strem.io/meta/${if (type == "series") "series" else "movie"}/${Net.encode(imdb)}.json").optJSONObject("meta") ?: return null
            val name = meta.optString("name").trim().ifBlank { return null }
            return IptvLookup(name, IptvNames.year(meta.optString("year").ifBlank { meta.optString("releaseInfo") }),
                meta.opt("moviedb_id")?.toString()?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }.orEmpty(),
                IptvDetails.runtimeSecs(meta.optString("runtime")))
        }
    }
}

/** M3U / M3U8 playlists: #EXTINF entries with their tvg attributes, group and player options. */
internal object M3u {
    const val MAX_CHANNELS = 60_000
    private val ATTRIBUTE = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")

    fun parse(lines: Sequence<String>, guide: (String) -> Unit = {}, read: (Int) -> Unit = {}): List<IptvChannel> {
        val channels = LinkedHashMap<String, IptvChannel>()
        var attributes = emptyMap<String, String>(); var name = ""; var group = ""; var started = false
        val headers = HashMap<String, String>()
        for (raw in lines) {
            val line = raw.trim()
            when {
                line.isEmpty() -> Unit
                // The header may name the playlist's TV guide (XMLTV): url-tvg="…" or x-tvg-url="…" (first of a list).
                line.startsWith("#EXTM3U", ignoreCase = true) -> ATTRIBUTE.findAll(line).map { it.groupValues[1].lowercase(Locale.ROOT) to it.groupValues[2] }
                    .firstOrNull { it.first == "url-tvg" || it.first == "x-tvg-url" }?.second?.split(',')?.map(String::trim)
                    ?.firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }?.let(guide)
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    attributes = ATTRIBUTE.findAll(line).associate { it.groupValues[1].lowercase(Locale.ROOT) to it.groupValues[2].trim() }
                    name = AddonContent.cleanName(afterAttributes(line)); group = attributes["group-title"].orEmpty(); started = true
                    headers.clear()
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> group = line.substringAfter(':').trim()
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val option = line.substringAfter(':')
                    val value = option.substringAfter('=', "").trim()
                    when (option.substringBefore('=').trim().lowercase(Locale.ROOT)) {
                        "http-user-agent" -> headers["User-Agent"] = value
                        "http-referrer", "http-referer" -> headers["Referer"] = value
                        "http-origin" -> headers["Origin"] = value
                    }
                }
                line.startsWith("#") -> Unit
                started -> {
                    started = false
                    // Kodi-style "url|User-Agent=…&Referer=…" carries headers after a bar.
                    val url = line.substringBefore('|').trim()
                    if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue
                    line.substringAfter('|', "").split('&').filter { it.contains('=') }.forEach {
                        val key = Iptv.decode(it.substringBefore('=')).trim(); val value = Iptv.decode(it.substringAfter('=')).trim()
                        when (key.lowercase(Locale.ROOT)) { "user-agent" -> headers["User-Agent"] = value; "referer", "referrer" -> headers["Referer"] = value; "origin" -> headers["Origin"] = value }
                    }
                    val title = name.ifBlank { attributes["tvg-name"].orEmpty() }.ifBlank { continue }.take(200)
                    val clean = headers.filter { (key, value) -> value.none { it == '\r' || it == '\n' } && key.isNotBlank() }
                    // The same channel listed twice (a backup link) becomes one channel with two links.
                    val id = "m:" + (attributes["tvg-id"].orEmpty().ifBlank { title.lowercase(Locale.ROOT) } + "|" + group.lowercase(Locale.ROOT)).take(300)
                    val existing = channels[id]
                    if (existing != null) { if (existing.links.size < 6) channels[id] = existing.copy(links = existing.links + IptvLink(url, clean)) }
                    else if (channels.size < MAX_CHANNELS) channels[id] = IptvChannel(id, title, logo(attributes["tvg-logo"].orEmpty()), group.take(100), listOf(IptvLink(url, clean)),
                        attributes["tvg-id"].orEmpty().take(200))
                    read(channels.size)
                }
            }
        }
        return channels.values.toList()
    }

    /** The channel name: after the first comma that is not inside a quoted attribute. */
    private fun afterAttributes(line: String): String {
        var quoted = false
        line.forEachIndexed { index, char ->
            if (char == '"') quoted = !quoted
            else if (char == ',' && !quoted) return line.substring(index + 1).trim()
        }
        return ""
    }

    private fun logo(value: String) = value.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }.orEmpty()
}

/** IPTV library names: "EN - Dune: Part Two (2024) [4K]" → keys to look "Dune: Part Two" up by. */
internal object IptvNames {
    // "|EN| ", "[EN] ", "EN: ", "IN-Tel: ", "4K-EN - ", "NF | ".
    private val PREFIX = Regex("^\\s*(?:\\|[^|]{1,15}\\|\\s*|\\[[^\\]]{1,15}\\]\\s*|[A-Z0-9]{2,4}(?:-[A-Za-z0-9]{2,5})?\\s*:\\s*|[A-Z0-9+]{2,8}(?:[- ][A-Z0-9+]{2,8})?\\s+[-|]\\s+)")
    private val ENGLISH = Regex("^\\s*(?:\\|EN\\||\\[EN\\]|EN\\s*[:|-])", RegexOption.IGNORE_CASE)
    private val INDIAN_ENGLISH = Regex("^\\s*IN-EN\\s*:", RegexOption.IGNORE_CASE)

    /** Link order among copies of one title: English first, then unlabelled, then Indian English, then other languages. */
    fun rank(name: String): Int = when {
        ENGLISH.containsMatchIn(name) -> 0
        !mayHaveLabel(name) || !PREFIX.containsMatchIn(name) -> 1
        INDIAN_ENGLISH.containsMatchIn(name) -> 2
        else -> 3
    }
    private val TRAILING_YEAR = Regex("\\s*[-(]?\\s*(19|20)\\d{2}\\s*\\)?\\s*$")
    private val TAGS = Regex("(?i)\\s+(?:4k|uhd|fhd|hd|sd|hevc|h265|x265|multi|multi-sub|vostfr|dual audio)\\s*$")

    /** The first 19xx/20xx year standing on its own in [value]. A plain scan: it runs over huge IPTV lists. */
    fun year(value: String): Int? {
        var index = 0
        while (index + 4 <= value.length) {
            val a = value[index]; val b = value[index + 1]
            if ((a == '1' && b == '9' || a == '2' && b == '0') && value[index + 2].isAsciiDigit() && value[index + 3].isAsciiDigit() &&
                (index == 0 || !value[index - 1].isAsciiDigit()) && (index + 4 == value.length || !value[index + 4].isAsciiDigit()))
                return value.substring(index, index + 4).toInt()
            index++
        }
        return null
    }
    private fun Char.isAsciiDigit() = this in '0'..'9'

    /** Only names whose first few characters hold a label mark can have a language label: the pattern is skipped for the rest. */
    private fun mayHaveLabel(name: String): Boolean {
        val head = name.take(20)
        return head.contains(':') || head.contains('|') || head.contains('[') || head.contains(" - ")
    }
    private val TAG_WORDS = setOf("4k", "uhd", "fhd", "hd", "sd", "hevc", "h265", "x265", "multi", "multi-sub", "vostfr", "audio")

    fun keys(name: String): Set<String> {
        val plain = AddonMatch.cleanTitle(name)
        val stripped = if (mayHaveLabel(plain)) plain.replace(PREFIX, "").trim() else plain
        val keys = LinkedHashSet<String>(4)
        for (value in if (stripped == plain) listOf(plain) else listOf(plain, stripped)) {
            keys += AddonMatch.key(value)
            // Quality tags and a bare year at the end ("Inception 2010 4K") are only looked for when the name ends in one.
            if (value.isNotEmpty() && (value.last().isDigit() || value.substringAfterLast(' ').lowercase() in TAG_WORDS)) {
                var clean = value
                repeat(2) { clean = clean.replace(TAGS, "").replace(TRAILING_YEAR, "").trim() }
                if (clean != value) keys += AddonMatch.key(clean)
            }
        }
        keys.remove("")
        return keys
    }
}

/** Xtream series details: the episode id and file type for a season and episode, whichever shape the panel sends. */
internal object IptvEpisodes {
    fun find(info: JSONObject, season: Int, episode: Int): Pair<String, String>? {
        val hit = item(info, season, episode) ?: return null
        val id = hit.optString("id").takeIf { it.isNotBlank() } ?: return null
        return id to hit.optString("container_extension").filter(Char::isLetterOrDigit).take(5)
    }

    /** The episode's own entry in a get_series_info answer (its "info" holds resolution, bitrate and length). */
    fun item(info: JSONObject, season: Int, episode: Int): JSONObject? {
        val episodes = info.opt("episodes")
        val lists: List<JSONArray> = when (episodes) {
            is JSONObject -> episodes.keys().asSequence().mapNotNull { episodes.optJSONArray(it) }.toList()
            is JSONArray -> (0 until episodes.length()).mapNotNull { episodes.optJSONArray(it) }
            else -> emptyList()
        }
        val seasonKeyed = (episodes as? JSONObject)?.optJSONArray(season.toString())
        val all = (listOfNotNull(seasonKeyed) + lists).flatMap { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) } }
        val hit = all.firstOrNull { item ->
            val s = item.optString("season").toIntOrNull() ?: if (seasonKeyed != null && (0 until seasonKeyed.length()).any { seasonKeyed.optJSONObject(it) === item }) season else null
            val e = item.optString("episode_num").toIntOrNull() ?: item.optInt("episode_num", -1)
            s == season && e == episode
        }
        return hit
    }
}

/**
 * Quality and size for an IPTV film or episode, from the provider's own info ("video": width/height, "bitrate",
 * "duration_secs"): the size is worked out from bitrate × length, so it is close but not exact.
 */
internal object IptvDetails {
    fun height(info: JSONObject?): Int? {
        val video = info?.optJSONObject("video") ?: return null
        val width = video.optInt("width"); val height = video.optInt("height")
        return when {
            width >= 3200 || height >= 1800 -> 2160
            width >= 1800 || height >= 1000 -> 1080
            width >= 1200 || height >= 700 -> 720
            height >= 400 || width >= 640 -> 480
            else -> null
        }
    }

    /** [fallbackSecs]: used when the info has no length of its own (some providers leave it out for episodes). */
    fun bytes(info: JSONObject?, fallbackSecs: Long? = null): Long? {
        info ?: return null
        val raw = info.optString("bitrate").toLongOrNull() ?: info.optLong("bitrate")
        val seconds = (info.optString("duration_secs").toLongOrNull() ?: info.optLong("duration_secs")).takeIf { it > 0 } ?: fallbackSecs ?: 0L
        if (raw <= 0 || seconds <= 0) return null
        // Some panels give kbit/s, most bit/s.
        val bitsPerSecond = if (raw < 100_000) raw * 1000 else raw
        return (bitsPerSecond * seconds / 8).takeIf { it > 0 }
    }

    /** "45 min", "1h 30min", "2 h" (Cinemeta's runtime) in seconds; null when it says nothing usable. */
    fun runtimeSecs(text: String): Long? {
        var minutes = 0L; var number = 0L; var digits = false
        for (char in text.lowercase()) {
            when {
                char in '0'..'9' -> { number = number * 10 + (char - '0'); digits = true }
                char.isWhitespace() -> Unit   // "45 min": the unit may follow a space
                else -> {
                    if (digits && char == 'h') minutes += number * 60
                    if (digits && char == 'm') minutes += number
                    number = 0; digits = false
                }
            }
        }
        return (minutes * 60).takeIf { minutes in 1..600 }
    }
}
