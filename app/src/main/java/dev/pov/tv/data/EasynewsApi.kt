package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.net.URI
import java.util.Base64
import java.util.Locale
import org.json.JSONObject

/**
 * Easynews search, adapted from the upstream POV Android TV fork. Easynews has no official streaming API, so this uses
 * the members web search; it may stop working if Easynews changes that site.
 *
 * The username and password stay in [SecureStore]. Results carry only the easynews.com file address: the player adds
 * the login itself, and only for Easynews hosts (see [Easynews.isHost]).
 */
class EasynewsApi internal constructor(
    private val credentials: () -> Pair<String, String>?,
    private val get: (String, Map<String, String>) -> String = { url, headers -> Net.raw(url, "GET", headers) },
    /** The chosen download server, or "auto" to use the one Easynews names in each search. */
    private val server: () -> String = { Easynews.AUTO },
    /** A movie's release year, from Cinemeta; null when unknown. */
    private val year: (PlaybackIdentity) -> Int? = { identity -> cinemetaYear(identity) }
) {
    constructor(store: SecureStore) : this({ Easynews.credentials(store) }, server = { Easynews.server(store) })

    fun connected() = credentials() != null

    /** Signs in to the members area; a missing account form means the login or web-access plan was refused. */
    fun verify(username: String, password: String) {
        val html = try { get("https://account.easynews.com/editinfo.php", Easynews.auth(username, password)) }
        catch (error: ApiException) {
            if (error.code == 401 || error.code == 403) throw ApiException(error.code, L10n.tr(R.string.t_easynews_didn_t_accept_this_username, "Easynews didn't accept this username and password."))
            throw error
        }
        if (!Regex("(?is)<form\\b[^>]*\\bid\\s*=\\s*['\"]accountForm['\"]").containsMatchIn(html)) {
            throw ApiException(401, L10n.tr(R.string.t_easynews_didn_t_verify_this_account, "Easynews didn't verify this account. Check your username, password and web-access plan."))
        }
    }

    fun search(identity: PlaybackIdentity): List<SourceItem> {
        val (username, password) = credentials() ?: return emptyList()
        if (identity.title.isBlank()) return emptyList()
        if (identity.type == "series") {
            require(identity.season >= 0 && identity.episode > 0) { "Choose an episode before searching Easynews." }
            val episode = "S${identity.season.toString().padStart(2, '0')}E${identity.episode.toString().padStart(2, '0')}"
            return query("${words(identity.title)} $episode", username, password).filter { matches(it.title, identity, null) }
        }
        // Easynews matches words anywhere in a file name, so "Verity" alone finds unrelated files: search with the
        // release year, and keep only names that start with the title followed by that year.
        val year = year(identity)
        if (year != null) {
            val dated = query("${words(identity.title)} $year", username, password).filter { matches(it.title, identity, year) }
            if (dated.isNotEmpty()) return dated
        }
        return query(words(identity.title), username, password).filter { matches(it.title, identity, year) }
    }

    /**
     * The title as plain words for Easynews' search: a word after "-" is left out there, so "Spider-Man" searched
     * "Spider" without "Man" and found no Spider-Man film. Punctuation goes (file names drop it too).
     */
    internal fun words(title: String): String = java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFD)
        .replace(Patterns.of("\\p{M}+"), "").replace("&", " and ").replace(Patterns.of("['’]"), "")
        .replace(Patterns.of("[^\\p{L}\\p{N}]+"), " ").trim()

    /**
     * Typed search words: a hyphen inside a word ("Spider-Man", "X-Men") is a space, as it would otherwise leave out the
     * word after it; one at the start of a word ("spider man -cam") still leaves that word out, as Easynews means it.
     */
    internal fun typed(text: String): String = text.trim().replace(Regex("(?<=[\\p{L}\\p{N}])-+(?=[\\p{L}\\p{N}])"), " ")

    private val PAGE = 100

    /** Videos whose names match [text], unfiltered: the free-text Usenet search. */
    fun searchText(text: String): List<SourceItem> = searchTextPage(text, 1).first

    /** Page [page] (from 1) of [searchText], and whether that page was full (so there may be another). */
    fun searchTextPage(text: String, page: Int): Pair<List<SourceItem>, Boolean> {
        val query = typed(text).take(200).takeIf { it.isNotEmpty() } ?: return emptyList<SourceItem>() to false
        val (username, password) = credentials() ?: return emptyList<SourceItem>() to false
        val json = queryJson(query, username, password, page.coerceAtLeast(1))
        return parse(json) to ((json.optJSONArray("data")?.length() ?: 0) >= PAGE)
    }

    /** Any videos matching [text], unfiltered: test material for the NNTP speed test. */
    internal fun sample(text: String): List<SourceItem> = credentials()?.let { (username, password) -> query(text, username, password) }.orEmpty()

    private fun query(text: String, username: String, password: String): List<SourceItem> = parse(queryJson(text, username, password, 1))

    /**
     * Searches with Easynews' 3.0 API (not limited to two searches at once per account, unlike 2.0, which other apps
     * on the same account, such as AIOStreams, may also be using). An empty or unreadable answer is asked once more
     * after half a second; if 3.0 still fails, the 2.0 search is used.
     */
    private fun queryJson(text: String, username: String, password: String, page: Int): JSONObject {
        val auth = Easynews.auth(username, password)
        val v3 = listOf("gps" to text.take(300), "pno" to "$page", "u" to "1", "safeO" to "1", "s1" to "relevance", "s1d" to "-", "fty[]" to "VIDEO")
        val first = runCatching { attempt("3.0", "$BASE/3.0/api/search?" + encode(v3), auth) }
        first.getOrNull()?.let { return it }
        // Wrong login: the same on 2.0, so say so now.
        (first.exceptionOrNull() as? ApiException)?.takeIf { it.code == 401 || it.code == 403 }?.let { throw it }
        Newznab.log("Easynews: 3.0 search failed (${first.exceptionOrNull()?.message.orEmpty().take(120)}), using 2.0")
        val v2 = listOf("gps" to text.take(300), "pby" to "$PAGE", "pno" to "$page", "spamf" to "1", "u" to "1", "sb" to "1",
            "gx" to "1", "st" to "adv", "sS" to "3", "s1" to "relevance", "s1d" to "-", "s2" to "dsize", "s2d" to "-",
            "fty[]" to "VIDEO", "safeO" to "1")
        return attempt("2.0", "$BASE/2.0/search/solr-search/advanced?" + encode(v2), auth)
    }

    private fun encode(params: List<Pair<String, String>>) = params.joinToString("&") { Net.encode(it.first) + "=" + Net.encode(it.second) }

    /** One search, asked again once after 500 ms when the answer is empty or not JSON with a "data" list. */
    private fun attempt(version: String, url: String, auth: Map<String, String>): JSONObject {
        repeat(2) { round ->
            val body = get(url, auth)
            val json = runCatching { JSONObject(body) }.getOrNull()?.takeIf { it.has("data") }
            if (json != null) return json
            // Logcat (PovUsenetSearch): the start of what came back instead (tags stripped), to tell a block page from an outage.
            Newznab.log("Easynews $version: unreadable answer (${body.length} chars)${if (round == 0) ", asking again" else ""}: " +
                body.replace(Regex("<[^>]*>"), " ").replace(Regex("\\s+"), " ").trim().take(160))
            if (round == 0) Thread.sleep(500)
        }
        throw ApiException(0, L10n.tr(R.string.t_easynews_returned_an_unreadable_search_response, "Easynews returned an unreadable search response."))
    }

    /**
     * The file name must start with the title (a leading "The" optional). After it, a movie needs a year within one of
     * the release year (or, when the name carries no year, straight to the quality); an episode needs its SxxEyy,
     * optionally after the show's year.
     */
    internal fun matches(file: String, identity: PlaybackIdentity, year: Int?): Boolean {
        val name = normalize(file.substringBeforeLast('.'))
        val title = normalize(identity.title).removePrefix("the ")
        if (title.isBlank()) return false
        // A leading "The" may be dropped only when the show or film itself has one: "The Office" finds "Office.S01E01",
        // but "Dark" must not take "The.Dark.S01E02", a different show.
        val candidates = if (normalize(identity.title).startsWith("the ")) listOf(name, name.removePrefix("the ")) else listOf(name)
        val rest = candidates.firstNotNullOfOrNull { candidate ->
            when { candidate == title -> ""; candidate.startsWith("$title ") -> candidate.substring(title.length + 1); else -> null }
        } ?: return false
        if (identity.type == "series") {
            val episode = Patterns.of("^(?:(?:19|20)\\d\\d )?s(\\d{1,2}) ?e(\\d{1,3})(?!\\d)").find(rest) ?: return false
            return episode.groupValues[1].toInt() == identity.season && episode.groupValues[2].toInt() == identity.episode
        }
        val named = Patterns.of("^((?:19|20)\\d\\d)(?!\\d)").find(rest)?.groupValues?.get(1)?.toInt()
        return when {
            named != null -> year == null || kotlin.math.abs(named - year) <= 1
            // No year right after the title: accept only when the name has no year at all and goes straight to the quality.
            Patterns.of("(?<!\\d)(?:19|20)\\d\\d(?!\\d)").containsMatchIn(rest) -> false
            else -> rest.isEmpty() || Patterns.of("^(?:\\d{3,4}p|4k|uhd)\\b").containsMatchIn(rest)
        }
    }

    private fun normalize(text: String): String = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        .replace(Patterns.of("\\p{M}+"), "").lowercase(Locale.ROOT).replace("&", " and ").replace(Patterns.of("['’]"), "")
        .replace(Patterns.of("[^a-z0-9]+"), " ").trim()

    internal fun parse(json: JSONObject): List<SourceItem> {
        val data = json.optJSONArray("data") ?: throw ApiException(0, L10n.tr(R.string.t_easynews_returned_an_unsupported_search_response, "Easynews returned an unsupported search response. Its website may have changed."))
        if (data.length() == 0) return emptyList()
        // 3.0 may leave out the download address and server: Easynews' defaults then (as AIOStreams does).
        val down = json.optString("downURL").trimEnd('/').takeIf { it.isNotBlank() } ?: "$BASE/dl"
        // Easynews ignores the port in the address (every port redirects to HTTPS 443), but the farm picks the server.
        val farm = server().takeIf { chosen -> chosen != Easynews.AUTO && Easynews.SERVERS.any { it.first == chosen } } ?: json.optString("dlFarm").takeIf { it.isNotBlank() } ?: Easynews.AUTO
        val port = json.optString("dlPort").takeIf { it.isNotBlank() } ?: Easynews.AUTO
        if (!Easynews.isHost(down) || '/' in farm || '/' in port) return emptyList()
        return (0 until minOf(data.length(), 100)).mapNotNull { index ->
            val item = data.optJSONObject(index) ?: data.optJSONArray(index)?.let(::fromArray) ?: return@mapNotNull null
            val virus = when (val value = item.opt("virus")) {
                is Boolean -> value
                is Number -> value.toInt() != 0
                is String -> value.lowercase(Locale.ROOT) !in setOf("", "0", "false", "null")
                else -> false
            }
            if (virus) return@mapNotNull null
            if (item.has("type") && item.optString("type").uppercase(Locale.ROOT) != "VIDEO") return@mapNotNull null
            // Skip samples and clips: anything under six minutes.
            val runtime = runtime(item)
            if (Patterns.of("^\\d+s|^[0-5]m").containsMatchIn(runtime)) return@mapNotNull null
            // 2.0 numbers its fields; 3.0 may name them (hash, fn, extension, rawSize, runtime…).
            val hash = text(item, "hash", "0"); val name = text(item, "fn", "10")
            val ext = text(item, "extension", "ext", "11").let { if (it.isEmpty() || it.startsWith(".")) it else ".$it" }
            // 3.0 may add a short id after the hash in the download address.
            val id = item.optString("id").takeIf { it.isNotBlank() && it != "null" && it.length <= 8 && it.all(Char::isLetterOrDigit) }.orEmpty()
            if (hash.isBlank() || name.isBlank() || ext.isBlank()) return@mapNotNull null
            val file = name + ext
            EasynewsNzb.remember(hash, name, ext, item.optString("sig"))
            val link = "$down/" + listOf(farm, port, hash + id + ext, file).joinToString("/") { Net.encode(it) }
            if (!Easynews.isHost(link)) return@mapNotNull null
            // Easynews reports each file's audio and subtitle languages; written as 🌐 / 💬 lines (as add-ons such as
            // Meteor do) they rank in the link list like any tagged link instead of falling behind as untagged.
            val audio = languages(item.optJSONArray("alangs") ?: item.optJSONArray("audio_tracks"))
            val subtitles = languages(item.optJSONArray("slangs") ?: item.optJSONArray("subtitle_tracks"))
            SourceItem(title = file.take(500), provider = "Easynews", directUrl = link,
                sizeBytes = item.optLong("rawSize", 0).takeIf { it > 0 } ?: (item.opt("size") as? Number)?.toLong()?.takeIf { it > 0 },
                qualityHeight = SourceMetadata.qualityHeight(file) ?: videoHeight(item),
                detail = listOf("Easynews", runtime, audio.takeIf { it.isNotEmpty() }?.let { "🌐 " + it.joinToString(", ") },
                    subtitles.takeIf { it.isNotEmpty() }?.let { "💬 " + it.joinToString(", ") })
                    .filterNot { it.isNullOrBlank() }.joinToString(" · ").take(400))
        }
    }

    /** The first of [keys] the item has as non-blank text. */
    private fun text(item: JSONObject, vararg keys: String): String =
        keys.firstNotNullOfOrNull { key -> item.optString(key).takeIf { it.isNotBlank() && it != "null" } }.orEmpty()

    /** The run time as Easynews writes it ("1h:42m:10s"); 3.0 may give seconds instead. */
    private fun runtime(item: JSONObject): String {
        text(item, "14").takeIf { it.isNotEmpty() }?.let { return it }
        val seconds = (item.opt("runtime") as? Number)?.toLong() ?: item.optString("runtime").toLongOrNull()
            ?: return text(item, "runtime")
        val h = seconds / 3600; val m = seconds % 3600 / 60; val sec = seconds % 60
        return if (h > 0) "${h}h:${"%02d".format(m)}m:${"%02d".format(sec)}s" else if (m > 0) "${m}m:${"%02d".format(sec)}s" else "${sec}s"
    }

    /** A result given as a list (by position, as in 2.0's numbered fields): an object with those numbers as keys. */
    private fun fromArray(values: org.json.JSONArray): JSONObject? {
        if (values.length() < 12) return null
        return JSONObject().apply { for (index in 0 until values.length()) put(index.toString(), values.opt(index)) }
    }

    /** "eng", "ita" (ISO 639-2) as English names, which the link-list language ranking recognises. */
    private fun languages(codes: org.json.JSONArray?): List<String> {
        if (codes == null) return emptyList()
        return (0 until minOf(codes.length(), 12)).mapNotNull { index ->
            val code = codes.optString(index).trim().lowercase(Locale.ROOT).takeIf { it.matches(Patterns.of("[a-z]{2,3}")) } ?: return@mapNotNull null
            val name = Locale.forLanguageTag(ISO3_ALIASES[code] ?: code).getDisplayLanguage(Locale.ENGLISH)
            name.takeIf { it.isNotBlank() && !it.equals(code, true) } ?: code
        }.distinct()
    }

    /** Quality from the real picture size when the file name has none: width first, so 3840 × 1600 scope films count as 4K. */
    private fun videoHeight(item: JSONObject): Int? {
        val width = item.optString("width").toIntOrNull() ?: 0
        val height = item.optString("height").toIntOrNull() ?: 0
        return when {
            width >= 7000 || height >= 4000 -> 4320
            width >= 3200 || height >= 2000 -> 2160
            width >= 1800 || height >= 1000 -> 1080
            width >= 1200 || height >= 700 -> 720
            width >= 900 || height >= 560 -> 576
            height > 0 -> 480
            else -> null
        }
    }

    companion object {
        private const val BASE = "https://members.easynews.com"
        private val years = java.util.concurrent.ConcurrentHashMap<String, Int>()
        /** "2025" or "2019–2022" from Cinemeta's public metadata; remembered per title for this app session. */
        internal fun cinemetaYear(identity: PlaybackIdentity): Int? {
            if (identity.type != "movie" || !identity.imdbId.matches(Regex("tt\\d{5,10}"))) return null
            years[identity.imdbId]?.let { return it }
            val meta = try { Net.publicJson("https://v3-cinemeta.strem.io/meta/movie/${identity.imdbId}.json").optJSONObject("meta") } catch (_: Exception) { null }
            val year = listOf(meta?.optString("year").orEmpty(), meta?.optString("releaseInfo").orEmpty())
                .firstNotNullOfOrNull { Regex("(?:19|20)\\d\\d").find(it)?.value?.toInt() } ?: return null
            years[identity.imdbId] = year
            return year
        }
        /** Bibliographic ISO 639-2 codes that Java's Locale doesn't know by that spelling. */
        private val ISO3_ALIASES = mapOf("ger" to "de", "fre" to "fr", "dut" to "nl", "chi" to "zh", "cze" to "cs", "gre" to "el",
            "per" to "fa", "rum" to "ro", "slo" to "sk", "ice" to "is", "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my",
            "geo" to "ka", "mac" to "mk", "mao" to "mi", "may" to "ms", "tib" to "bo", "wel" to "cy")
    }
}

object Easynews {
    const val USER = "easynews.username"
    const val PASSWORD = "easynews.password"
    const val SERVER = "easynews.server"
    const val AUTO = "auto"
    /** Download servers found on 2026-11-02; any other farm name falls back to Amsterdam. */
    val SERVERS = listOf(AUTO to "Auto (Easynews picks)", "ams" to "Amsterdam · Europe", "iad" to "Virginia · US East", "lax" to "Los Angeles · US West")
    fun server(store: SecureStore) = store.get(SERVER).takeIf { saved -> SERVERS.any { it.first == saved } } ?: AUTO
    fun serverLabel(store: SecureStore) = SERVERS.first { it.first == server(store) }.second
    /** Parallel download connections per video. Easynews caps each connection, so more connections stream faster. */
    const val CONNECTIONS = "easynews.connections"
    const val MAX_CONNECTIONS = 16
    const val DEFAULT_CONNECTIONS = 8
    fun connections(store: SecureStore) = store.get(CONNECTIONS).toIntOrNull()?.coerceIn(1, MAX_CONNECTIONS) ?: DEFAULT_CONNECTIONS

    fun credentials(store: SecureStore): Pair<String, String>? {
        val user = store.get(USER); val password = store.get(PASSWORD)
        return if (user.isBlank() || password.isBlank()) null else user to password
    }

    fun save(store: SecureStore, username: String, password: String) = store.putAll(mapOf(USER to username, PASSWORD to password))
    fun disconnect(store: SecureStore) { store.remove(USER); store.remove(PASSWORD) }
    /** Off keeps the login saved but leaves Easynews out of link searches. */
    fun enabled(store: SecureStore) = store.get(OFF) != "true"
    /** Written both ways, so a restored backup carries "on" as well as "off". */
    fun setEnabled(store: SecureStore, on: Boolean) { store.put(OFF, if (on) "false" else "true") }
    /** Connected and switched on. */
    fun active(store: SecureStore) = credentials(store) != null && enabled(store)
    private const val OFF = "easynews.off"

    fun auth(username: String, password: String): Map<String, String> {
        require(username.isNotBlank() && ':' !in username && username.length <= 256 && username.none { it.isISOControl() }) { "Enter your Easynews username." }
        require(password.isNotEmpty() && password.length <= 1024 && password.none { it == '\r' || it == '\n' }) { "Enter your Easynews password." }
        return mapOf("Authorization" to "Basic " + Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8)))
    }

    /** HTTPS on easynews.com or a subdomain, default port, no embedded login: the only places the login is ever sent. */
    fun isHost(address: String): Boolean = try {
        val uri = URI(address)
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        uri.scheme.equals("https", true) && uri.rawUserInfo == null && (uri.port == -1 || uri.port == 443) &&
            (host == "easynews.com" || host.endsWith(".easynews.com"))
    } catch (_: Exception) { false }
}
