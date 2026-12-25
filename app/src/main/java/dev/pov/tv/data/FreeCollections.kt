package dev.pov.tv.data

import org.json.JSONObject
import java.net.URLEncoder

/**
 * A film's series without a TMDB key, from Wikidata (free, no account; only the film's public IMDb id is sent): the
 * smallest series it belongs to (Spider-Man rather than the whole Marvel universe), else the films linked to it as
 * "followed by" (Child's Play, Gladiator). Films without a release date (only announced) are left out.
 */
class FreeCollections(private val get: (String, Map<String, String>) -> String = { url, headers -> FreeCast.publicGet(url, headers) }) {
    /** Null when the film is in no series. [fallbackName] titles a chain of films, which has no name of its own. */
    fun of(imdbId: String, fallbackName: String): TmdbCatalog.MovieCollection? {
        require(imdbId.matches(Regex("tt[0-9]{5,12}")))
        return pick(ask(query(imdbId, "wdt:P179 ?series. ?film wdt:P179 ?series.")), imdbId, fallbackName)
            ?: pick(ask(query(imdbId, "(wdt:P155|wdt:P156|^wdt:P155|^wdt:P156)* ?film. BIND(\"\" AS ?series)")), imdbId, fallbackName)
    }

    private fun query(imdbId: String, link: String) = """SELECT ?series ?seriesLabel ?imdb ?filmLabel (MIN(?d) AS ?date) WHERE { ?own wdt:P345 "$imdbId"; $link
        ?film wdt:P345 ?imdb. FILTER(STRSTARTS(?imdb,"tt")) ?film wdt:P31/wdt:P279* wd:Q11424; wdt:P577 ?d.
        SERVICE wikibase:label { bd:serviceParam wikibase:language "en,mul". } } GROUP BY ?series ?seriesLabel ?imdb ?filmLabel LIMIT 400"""

    private fun ask(query: String): JSONObject {
        val address = "https://query.wikidata.org/sparql?format=json&query=" + URLEncoder.encode(query, "UTF-8")
        val headers = mapOf("Accept" to "application/sparql-results+json", "User-Agent" to FreeCast.USER_AGENT)
        // Its gateway answers 502 now and then; the same question a moment later works.
        return JSONObject(try { get(address, headers) } catch (_: Exception) { Thread.sleep(1_500); get(address, headers) })
    }

    companion object {
        /** More films than this is a list (100 greatest films), not a series. */
        private const val MOST = 30
        private val UNNAMED = Regex("Q\\d+")

        internal fun pick(answer: JSONObject, imdbId: String, fallbackName: String): TmdbCatalog.MovieCollection? {
            val rows = answer.optJSONObject("results")?.optJSONArray("bindings") ?: return null
            fun value(row: JSONObject, name: String) = row.optJSONObject(name)?.optString("value").orEmpty().trim()
            val series = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
                .filter { value(it, "imdb").matches(Regex("tt[0-9]{5,12}")) && value(it, "filmLabel").let { name -> name.isNotBlank() && !UNNAMED.matches(name) } }
                .groupBy { value(it, "series") }.values
                .map { films -> films.sortedBy { value(it, "date") }.distinctBy { value(it, "imdb") } }
                .filter { films -> films.size in 2..MOST && films.any { value(it, "imdb") == imdbId } }
                .minByOrNull { it.size } ?: return null
            val name = value(series.first(), "seriesLabel").takeUnless { it.isBlank() || UNNAMED.matches(it) } ?: fallbackName
            return TmdbCatalog.MovieCollection(name, series.map { MediaItemData(value(it, "imdb"), "movie", value(it, "filmLabel"), year = value(it, "date").take(4)) },
                series.associate { value(it, "imdb") to value(it, "date").take(10) })
        }
    }
}
