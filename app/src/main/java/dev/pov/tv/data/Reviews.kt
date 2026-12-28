package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject

/** What viewers wrote about a title, on TMDB and on Trakt (public there: no account is needed). */
internal object Reviews {
    data class Review(val author: String, val avatar: String, val rating: Double, val date: String, val text: String, val source: String)

    private const val MAX = 15
    /** Shorter ones without a score say little ("Absolute banger!!"). */
    private const val WORTH_READING = 160
    private const val ENOUGH = 3
    private const val MIN_LENGTH = 40
    private const val MAX_LENGTH = 12_000

    fun fromTmdb(data: JSONObject): List<Review> = objects(data.optJSONArray("results")).mapNotNull { entry ->
        val details = entry.optJSONObject("author_details")
        val photo = word(details, "avatar_path")
        review(word(details, "name").ifBlank { word(entry, "author") }, when {
            // Gravatar pictures come as a whole address behind a slash.
            photo.startsWith("/https://") -> photo.drop(1)
            photo.startsWith('/') -> "https://image.tmdb.org/t/p/w185$photo"
            else -> ""
        }, details?.optDouble("rating") ?: 0.0, word(entry, "created_at"), word(entry, "content"), "TMDB")
    }

    /** [languages]: Trakt has comments in every language together; only these are shown. */
    fun fromTrakt(list: JSONArray, languages: Set<String>): List<Review> = objects(list)
        .filter { word(it, "language").let { language -> language.isBlank() || language in languages } }
        .mapNotNull { entry ->
            val user = entry.optJSONObject("user")
            val photo = word(user?.optJSONObject("images")?.optJSONObject("avatar"), "full")
            review(word(user, "name").ifBlank { word(user, "username") }, photo.takeIf { it.startsWith("https://") }.orEmpty(),
                entry.optJSONObject("user_stats")?.optDouble("rating")?.takeIf { it > 0 } ?: entry.optDouble("user_rating"),
                word(entry, "created_at"), word(entry, "comment"), "Trakt")
        }

    fun trakt(imdbId: String, type: String, languages: Set<String>): List<Review> {
        val path = "/${if (type == "movie") "movies" else "shows"}/$imdbId/comments/likes?limit=30&extended=full"
        // Asked on its own, not through the linked account: a limit here must never hold up scrobbling.
        return fromTrakt(JSONArray(Net.raw(TraktApi.urlFor(path), "GET", mapOf("trakt-api-version" to "2", "trakt-api-key" to TraktApi.CLIENT_ID,
            "User-Agent" to "Nabrio/${dev.pov.tv.BuildConfig.VERSION_NAME}"), null)), languages)
    }

    /**
     * Both, taking turns; many people post the same review on both sites, and it is shown once. Those with a score and
     * something to say come first; short ones without a score are left out when there are enough others.
     */
    fun merged(first: List<Review>, second: List<Review>): List<Review> =
        (0 until maxOf(first.size, second.size)).flatMap { listOfNotNull(first.getOrNull(it), second.getOrNull(it)) }
            .distinctBy(::same)
            .let { all -> all.filter { it.rating > 0 || it.text.length >= WORTH_READING }.takeIf { it.size >= ENOUGH } ?: all }
            .sortedBy { review -> (if (review.rating > 0) 0 else 1) + (if (review.text.length >= WORTH_READING) 0 else 1) }.take(MAX)

    /** [shown] as they stand, then those of [all] not among them: what is being read keeps its place. */
    fun added(shown: List<Review>, all: List<Review>): List<Review> {
        val there = shown.mapTo(HashSet(), ::same)
        return shown + all.filter { same(it) !in there }.take((MAX + 5 - shown.size).coerceAtLeast(0))
    }

    private fun same(review: Review) = review.text.lowercase().filter(Char::isLetterOrDigit).take(60)

    private fun review(author: String, avatar: String, rating: Double, date: String, raw: String, source: String): Review? {
        val text = plain(raw.take(MAX_LENGTH))
        if (author.isBlank() || text.length < MIN_LENGTH) return null
        return Review(author, avatar, if (rating.isNaN() || rating !in 0.5..10.0) 0.0 else rating, date.take(10), text, source)
    }

    /** The sites' Markdown, HTML and spoiler tags taken out: the words as they read on the page. */
    internal fun plain(raw: String): String = raw.replace("\r\n", "\n").replace('\r', '\n')
        .replace(Regex("\\[/?spoiler]", RegexOption.IGNORE_CASE), "")
        .replace(Regex("!\\[[^\\]\\n]*]\\([^)\\s]*\\)"), "").replace(Regex("\\[([^\\]\\n]+)]\\([^)\\s]*\\)"), "$1")
        .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n").replace(Regex("</?[a-zA-Z][^<>\\n]{0,200}>"), "")
        .replace(Regex("(?m)^[ \\t]*(#{1,6}|>+)[ \\t]+"), "")
        .replace(Regex("(?<![\\w*])(\\*{1,3})(?=\\S)([^*\\n]+?)(?<=\\S)\\1(?![\\w*])"), "$2")
        .replace(Regex("(?<!\\w)(_{1,3})(?=\\S)([^_\\n]+?)(?<=\\S)\\1(?!\\w)"), "$2")
        // "Check out my full review @ https://…": the invitation goes with its address; any other address goes alone.
        .replace(Regex("(?i)[^.!?\\n]{0,120}\\b(?:reviews?|blog|website|channel|letterboxd)\\b[^.!?\\n]{0,60}(?:https?://|www\\.)\\S+"), "")
        .replace(Regex("(?i)(?:https?://|www\\.)\\S+"), "")
        .replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
        .replace(Regex("[ \\t]+\\n"), "\n").replace(Regex("\\n{3,}"), "\n\n").trim()

    private fun objects(list: JSONArray?) = (0 until (list?.length() ?: 0)).mapNotNull { list?.optJSONObject(it) }
    private fun word(data: JSONObject?, key: String) = if (data == null || data.isNull(key)) "" else data.optString(key).trim()
}
