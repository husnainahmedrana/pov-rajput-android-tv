package dev.pov.tv.data

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * OpenSubtitles.com's own API (api.opensubtitles.com), beside the free Stremio copy of OpenSubtitles that lags days
 * behind new uploads. Searching is free; every subtitle *download* counts against a daily quota (reset at midnight UTC): 5 per
 * IP address without an account, or the viewer's own allowance (20 signed up, 1000 VIP) when they sign in. So only the best match
 * is downloaded. VIP accounts get their own faster server ([Session.base]). Call on a worker.
 */
internal class OpenSubtitlesApi(
    private val apiKey: String,
    private val userAgent: String,
    private val http: (method: String, url: String, headers: Map<String, String>, body: String?) -> Pair<Int, String> = ::request,
) {
    data class Session(val token: String, val base: String, val allowedDownloads: Int, val vip: Boolean)
    data class Found(val fileId: Long, val release: String, val fileName: String, val hearingImpaired: Boolean)
    class LoginFailed(message: String) : Exception(message)

    val usable: Boolean get() = apiKey.isNotBlank()

    /**
     * Signs in; the token (valid 24 hours) is reused for 23. Signing in is rate limited (30 an hour) and OpenSubtitles asks
     * apps to stop after a 401, so credentials it refused are not tried again until they change or the app restarts.
     */
    fun login(username: String, password: String): Session {
        val cacheKey = "$username\n${password.hashCode()}"
        sessions[cacheKey]?.takeIf { System.currentTimeMillis() - it.second < SESSION_MS }?.let { return it.first }
        if (cacheKey in refused) throw LoginFailed("OpenSubtitles didn't accept that username and password.")
        val body = JSONObject().put("username", username).put("password", password).toString()
        val (code, text) = http("POST", "$API/login", headers(null), body)
        if (code == 401 || code == 400) { refused += cacheKey; throw LoginFailed("OpenSubtitles didn't accept that username and password.") }
        check(code in 200..299) { "OpenSubtitles sign-in failed ($code)." }
        val json = JSONObject(text)
        val user = json.optJSONObject("user") ?: JSONObject()
        val base = json.optString("base_url").trim().trimEnd('/').takeIf { it.isNotBlank() }?.let { if (it.startsWith("http")) it else "https://$it" }
        val session = Session(json.getString("token"), (base ?: "https://api.opensubtitles.com") + "/api/v1",
            user.optInt("allowed_downloads", 0), user.optBoolean("vip", false))
        sessions[cacheKey] = session to System.currentTimeMillis()
        return session
    }

    /** English (or [language]) subtitles for the title, best match for [fileName] first. [hash]: OpenSubtitles' file hash, when known. */
    fun search(identity: PlaybackIdentity, language: String, fileName: String, session: Session? = null, hash: String? = null): List<Found> {
        val imdb = identity.imdbId.removePrefix("tt").trimStart('0')
        if (imdb.isEmpty() || imdb.any { !it.isDigit() }) return emptyList()
        val query = linkedMapOf<String, String>()
        if (identity.type == "series" && identity.season > 0 && identity.episode > 0) {
            query["episode_number"] = identity.episode.toString(); query["parent_imdb_id"] = imdb; query["season_number"] = identity.season.toString()
        } else query["imdb_id"] = imdb
        query["languages"] = apiLanguage(language)
        hash?.takeIf { it.length == 16 }?.let { query["moviehash"] = it }
        // The API wants its parameters sorted and lowercase, or it answers with a redirect.
        val url = (session?.base ?: API) + "/subtitles?" + query.toSortedMap().entries.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v, "UTF-8") }
        val (code, text) = http("GET", url, headers(session), null)
        check(code in 200..299) { "OpenSubtitles search failed ($code)." }
        val data = JSONObject(text).optJSONArray("data") ?: return emptyList()
        return (0 until data.length()).mapNotNull { index ->
            val attributes = data.optJSONObject(index)?.optJSONObject("attributes") ?: return@mapNotNull null
            val file = attributes.optJSONArray("files")?.optJSONObject(0) ?: return@mapNotNull null
            val id = file.optLong("file_id", 0L).takeIf { it > 0 } ?: return@mapNotNull null
            Triple(Found(id, attributes.optString("release"), file.optString("file_name"), attributes.optBoolean("hearing_impaired")),
                attributes.optBoolean("moviehash_match"), attributes.optInt("download_count"))
        }.sortedWith(compareByDescending<Triple<Found, Boolean, Int>> { it.second }
            .thenByDescending { ExternalSubtitles.score(fileName, it.first.release + " " + it.first.fileName) }
            .thenBy { it.first.hearingImpaired }.thenByDescending { it.third })
            .map { it.first }
    }

    /** Whether today's downloads (for this account, or without one) are known to be used up; nothing is asked until they reset. */
    fun usedUp(session: Session?): Boolean = (usedUpUntil[quotaKey(session)] ?: 0L) > System.currentTimeMillis()

    /** A short-lived address of the subtitle file (SubRip). Uses one download from the quota. */
    fun download(fileId: Long, session: Session? = null): String {
        if (usedUp(session)) throw IllegalStateException("Today's OpenSubtitles downloads are used up.")
        val (code, text) = http("POST", (session?.base ?: API) + "/download", headers(session), JSONObject().put("file_id", fileId).toString())
        // 406: the day's downloads are used up (they reset at midnight UTC). Not asked again until then; the viewer is
        // told once, and without an account asked to sign in (OpenSubtitles' terms: the 5 free ones aren't a quota to rely on).
        if (code == 406) {
            usedUpUntil[quotaKey(session)] = nextMidnightUtc(System.currentTimeMillis())
            runCatching { onUsedUp?.invoke(session != null) }
            throw IllegalStateException("Today's OpenSubtitles downloads are used up.")
        }
        check(code in 200..299) { "OpenSubtitles download failed ($code)." }
        return JSONObject(text).getString("link")
    }

    private fun headers(session: Session?) = buildMap {
        put("Api-Key", apiKey); put("User-Agent", userAgent); put("Accept", "application/json"); put("Content-Type", "application/json")
        session?.let { put("Authorization", "Bearer ${it.token}") }
    }

    companion object {
        private const val API = "https://api.opensubtitles.com/api/v1"
        private const val SESSION_MS = 23 * 60 * 60 * 1000L
        private val sessions = java.util.concurrent.ConcurrentHashMap<String, Pair<Session, Long>>()
        private val refused: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        /** Until when downloads are used up, by quota (signed in, or this IP without an account). */
        private val usedUpUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private fun quotaKey(session: Session?) = if (session == null) "anonymous" else "account:${session.base}"
        /** Told once when a day's downloads run out ([signedIn]: the viewer's own account's); set by the app. */
        @Volatile var onUsedUp: ((signedIn: Boolean) -> Unit)? = null
        /** The source name its subtitles carry in the player's list, which the credit line looks for. */
        const val SOURCE = "OpenSubtitles.com"

        internal fun nextMidnightUtc(now: Long): Long = (now / DAY_MS + 1) * DAY_MS
        private const val DAY_MS = 24 * 60 * 60 * 1000L
        internal fun resetUsage() = usedUpUntil.clear()

        /** Nabrio's own API key (from the build, -PpovOpenSubtitlesKey); without one OpenSubtitles.com is skipped. */
        fun forApp() = OpenSubtitlesApi(dev.pov.tv.BuildConfig.OPENSUBTITLES_KEY,
            "${dev.pov.tv.BuildConfig.APP_NAME} v${dev.pov.tv.BuildConfig.VERSION_NAME.substringBefore('-')}")

        /** OpenSubtitles writes Brazilian Portuguese as pt-BR and plain Portuguese as pt-PT; the rest are two-letter codes. */
        fun apiLanguage(language: String): String = when (language.lowercase()) {
            "pt" -> "pt-pt"
            "pb" -> "pt-br"
            else -> language.lowercase()
        }

        private fun request(method: String, url: String, headers: Map<String, String>, body: String?): Pair<Int, String> {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method; connectTimeout = 12_000; readTimeout = 20_000; instanceFollowRedirects = true
                headers.forEach(::setRequestProperty)
                if (body != null) { doOutput = true; outputStream.use { it.write(body.toByteArray()) } }
            }
            try {
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                return code to (stream?.bufferedReader()?.use { it.readText().take(2_000_000) } ?: "")
            } finally { connection.disconnect() }
        }
    }
}
