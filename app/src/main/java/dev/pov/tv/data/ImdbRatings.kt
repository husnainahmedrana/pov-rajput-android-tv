package dev.pov.tv.data

import org.json.JSONObject
import java.time.LocalDate
import java.util.Locale

/**
 * Live IMDb scores (rating and vote count) for a title, and for every episode of one season (paging when one page is not enough).
 * Cinemeta's own episode "rating" is not IMDb's, and its title score can lag behind, so the details page asks here.
 * Any failure returns null: the page then keeps Cinemeta's title score and shows no episode scores.
 */
class ImdbRatings internal constructor(private val post: (JSONObject) -> String) {
    constructor() : this({ body -> Net.raw(ENDPOINT, "POST", HEADERS, body) })

    data class Score(val rating: Double, val votes: Int) {
        val label: String get() = String.format(Locale.ENGLISH, "%.1f", rating)
        val votesLabel: String get() = compactVotes(votes)
    }
    /** [airDates] are IMDb's original air dates, also for episodes not yet aired (they have no score yet). */
    data class SeasonScores(val title: Score?, val episodes: Map<Int, Score>, val airDates: Map<Int, LocalDate> = emptyMap())

    fun title(imdbId: String, onUnrated: (() -> Unit)? = null): Score? {
        require(imdbId.matches(ID))
        return runCatching {
            val json = JSONObject(post(query(TITLE_QUERY, JSONObject().put("id", imdbId))))
            val summary = json.optJSONObject("data")?.optJSONObject("title")?.optJSONObject("ratingsSummary")
            if (unrated(json, summary)) onUnrated?.invoke()
            parseTitle(json)
        }.getOrNull()
    }

    /** Read a bounded window of upcoming remote destinations with one public request. */
    fun nearby(ids: List<String>, onUnrated: (String) -> Unit): Map<String, Score> {
        require(ids.size in 1..8 && ids.all(ID::matches))
        val variables = JSONObject()
        ids.forEachIndexed { i, id -> variables.put("id$i", id) }
        val params = ids.indices.joinToString(", ") { "\$id$it: ID!" }
        val fields = ids.indices.joinToString(" ") { "t$it: title(id: \$id$it) { $SCORE }" }
        val json = JSONObject(post(query("query($params) { $fields }", variables)))
        val data = json.optJSONObject("data") ?: return emptyMap()
        return buildMap {
            ids.forEachIndexed { index, id ->
                val summary = data.optJSONObject("t$index")?.optJSONObject("ratingsSummary")
                if (unrated(json, summary)) onUnrated(id)
                score(summary)?.let { put(id, it) }
            }
        }
    }

    /** What stands beside a title: its age rating (PG-13, TV-MA), release day, length in minutes and genres. */
    data class Facts(val certificate: String, val released: LocalDate?, val minutes: Int, val genres: List<String>)

    /** [Facts] of up to eight titles in one request; a title IMDb doesn't answer for is left out. */
    fun facts(ids: List<String>): Map<String, Facts> {
        require(ids.size in 1..8 && ids.all(ID::matches))
        val variables = JSONObject()
        ids.forEachIndexed { i, id -> variables.put("id$i", id) }
        val params = ids.indices.joinToString(", ") { "\$id$it: ID!" }
        val fields = ids.indices.joinToString(" ") { "t$it: title(id: \$id$it) { $FACTS }" }
        val data = JSONObject(post(query("query($params) { $fields }", variables))).optJSONObject("data") ?: return emptyMap()
        return buildMap { ids.forEachIndexed { index, id -> data.optJSONObject("t$index")?.let { put(id, parseFacts(it)) } } }
    }

    fun season(imdbId: String, season: Int): SeasonScores? {
        require(imdbId.matches(ID) && season > 0)
        return runCatching {
            // One page holds PAGE_SIZE episodes: long seasons run past it, so follow the cursor.
            // A later page failing keeps the pages already read.
            var cursor: String? = null
            var merged: SeasonScores? = null
            val seen = mutableSetOf<String>()
            var pages = 0
            while (pages < MAX_PAGES) {
                pages++
                val variables = JSONObject().put("id", imdbId).put("season", season.toString())
                    .put("after", cursor ?: JSONObject.NULL)
                val json = runCatching { JSONObject(post(query(SEASON_QUERY, variables))) }.getOrNull() ?: break
                val page = parseSeason(json, season) ?: break
                merged = if (merged == null) page else SeasonScores(
                    merged!!.title ?: page.title, merged!!.episodes + page.episodes,
                    merged!!.airDates + page.airDates)
                cursor = nextCursor(json)?.takeIf { seen.add(it) } ?: break
            }
            merged
        }.getOrNull()
    }

    companion object {
        private const val ENDPOINT = "https://caching.graphql.imdb.com/"
        private val HEADERS = mapOf("x-imdb-client-name" to "imdb-web-next-localized")
        private val ID = Regex("tt\\d{5,12}")
        private const val SCORE = "ratingsSummary { aggregateRating voteCount }"
        private const val TITLE_QUERY = "query(\$id: ID!) { title(id: \$id) { $SCORE } }"
        private const val FACTS = "certificate { rating } releaseDate { day month year } runtime { seconds } genres { genres { text } }"
        private const val PAGE_SIZE = 250
        private const val MAX_PAGES = 20
        private const val SEASON_QUERY = "query(\$id: ID!, \$season: String!, \$after: String) { title(id: \$id) { $SCORE " +
            "episodes { episodes(first: $PAGE_SIZE, after: \$after, filter: {includeSeasons: [\$season]}) { edges { node { " +
            "series { episodeNumber { episodeNumber seasonNumber } } releaseDate { day month year } $SCORE } } " +
            "pageInfo { endCursor hasNextPage } } } } }"

        private fun query(text: String, variables: JSONObject) = JSONObject().put("query", text).put("variables", variables)

        /** A title with no votes yet has a null rating: no score, rather than a misleading 0.0. */
        internal fun score(summary: JSONObject?): Score? {
            if (summary == null || summary.isNull("aggregateRating")) return null
            val rating = summary.optDouble("aggregateRating", Double.NaN).takeIf { it in 0.1..10.0 } ?: return null
            return Score(rating, summary.optInt("voteCount").coerceAtLeast(0))
        }

        /** Only a real answer declaring no rating settles a missing score. Network and GraphQL errors retry. */
        private fun unrated(json: JSONObject, summary: JSONObject?) =
            !json.has("errors") && summary?.has("aggregateRating") == true && summary.isNull("aggregateRating")

        internal fun parseFacts(title: JSONObject): Facts {
            val certificate = title.optJSONObject("certificate")?.let { if (it.isNull("rating")) "" else it.optString("rating").trim() }.orEmpty()
            val genres = title.optJSONObject("genres")?.optJSONArray("genres")
            return Facts(certificate.takeIf { it.length <= 12 && !it.equals("Not Rated", true) && !it.equals("Unrated", true) }.orEmpty(), date(title.optJSONObject("releaseDate")),
                (title.optJSONObject("runtime")?.optInt("seconds") ?: 0) / 60,
                (0 until (genres?.length() ?: 0)).mapNotNull { genres?.optJSONObject(it)?.optString("text")?.takeIf(String::isNotBlank) })
        }

        internal fun parseTitle(json: JSONObject): Score? =
            score(json.optJSONObject("data")?.optJSONObject("title")?.optJSONObject("ratingsSummary"))

        internal fun parseSeason(json: JSONObject, season: Int): SeasonScores? {
            val title = json.optJSONObject("data")?.optJSONObject("title") ?: return null
            val edges = title.optJSONObject("episodes")?.optJSONObject("episodes")?.optJSONArray("edges")
            val episodes = mutableMapOf<Int, Score>()
            val airDates = mutableMapOf<Int, LocalDate>()
            for (index in 0 until (edges?.length() ?: 0)) {
                val node = edges?.optJSONObject(index)?.optJSONObject("node") ?: continue
                val number = node.optJSONObject("series")?.optJSONObject("episodeNumber") ?: continue
                // IMDb occasionally files an episode under another season; trust only this season's numbers.
                if (number.optInt("seasonNumber", -1) != season) continue
                val episode = number.optInt("episodeNumber", -1).takeIf { it > 0 } ?: continue
                score(node.optJSONObject("ratingsSummary"))?.let { episodes[episode] = it }
                date(node.optJSONObject("releaseDate"))?.let { airDates[episode] = it }
            }
            return SeasonScores(score(title.optJSONObject("ratingsSummary")), episodes, airDates)
        }

        /** Cursor for the next page, or null on the last page or when the answer has no page info. */
        internal fun nextCursor(json: JSONObject): String? {
            val pageInfo = json.optJSONObject("data")?.optJSONObject("title")?.optJSONObject("episodes")
                ?.optJSONObject("episodes")?.optJSONObject("pageInfo") ?: return null
            if (!pageInfo.optBoolean("hasNextPage", false)) return null
            return pageInfo.optString("endCursor").takeIf { it.isNotEmpty() }
        }

        /** Only a full day, month and year counts: "2026" alone is a plan, not an air date. */
        internal fun date(json: JSONObject?): LocalDate? {
            if (json == null || json.isNull("day") || json.isNull("month") || json.isNull("year")) return null
            return runCatching { LocalDate.of(json.getInt("year"), json.getInt("month"), json.getInt("day")) }.getOrNull()
        }

        internal fun compactVotes(votes: Int): String = when {
            votes >= 1_000_000 -> String.format(Locale.ENGLISH, "%.1fM", votes / 1_000_000.0).replace(".0M", "M")
            votes >= 1_000 -> if (votes >= 10_000) "${votes / 1_000}K"
                else String.format(Locale.ENGLISH, "%.1fK", votes / 1_000.0).replace(".0K", "K")
            else -> votes.toString()
        }
    }
}
