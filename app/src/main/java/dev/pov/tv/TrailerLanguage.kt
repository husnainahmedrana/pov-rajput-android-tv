package dev.pov.tv

import android.content.Context
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.Net
import dev.pov.tv.data.TmdbCatalog
import java.util.concurrent.ConcurrentHashMap

/**
 * The language of the trailers that play by themselves on title pages and Home (Settings → Trailers → Trailer
 * language). Automatic keeps Cinemeta's (English) trailers. Another language asks TMDB for that language's trailers
 * when the viewer has a TMDB key, then searches YouTube for "‹title› ‹year› ‹trailer in that language›"; the English
 * trailer follows in case the chosen one can't play, and plays alone when no other is found.
 */
internal object TrailerLanguage {
    /**
     * [code] as TMDB writes it (language-COUNTRY); [search] is how a trailer in that language is called on YouTube.
     * A search result is kept when its title (without accents, lower case) has none of [avoid] and either it comes from a
     * channel whose name has one of [channels] (a studio's own channel for that country, as "Universal Spain" or "Sony
     * Pictures España", which titles its dub only "Tráiler oficial"), first, or its title has one of [want]. Channels
     * with one of [otherChannels] (the same language elsewhere, as "Sony Pictures México" for Castilian) never count.
     */
    data class Choice(val code: String, val label: String, val search: String, val want: List<String> = emptyList(), val avoid: List<String> = emptyList(),
        val channels: List<String> = emptyList(), val otherChannels: List<String> = emptyList())

    private val LATIN_AMERICA = listOf("mexico", "latam", "latino", "latinoamerica", "argentina", "colombia", "chile", "peru")
    private val SUBTITLED = listOf("subtitul", " sub ", " sub-", "(sub", "[sub", " subs ", "vose", "vostfr", "legendad", "untertitel", "sottotitol", "ondertitel")
    val CHOICES = listOf(
        Choice("", "", ""),
        Choice("es-ES", "Español (España)", "tráiler castellano", listOf("castellano", "espanol", "espana"), listOf("latino", "latinoamerica", "mexico") + SUBTITLED,
            listOf("spain", "espana"), LATIN_AMERICA),
        Choice("es-MX", "Español (Latinoamérica)", "tráiler español latino", listOf("latino", "espanol"), listOf("castellano", "espana") + SUBTITLED,
            LATIN_AMERICA, listOf("spain", "espana")),
        Choice("fr-FR", "Français", "bande annonce VF", listOf(" vf", "vf ", "francais", "french"), listOf("quebec") + SUBTITLED, listOf("france"), listOf("quebec", "canada")),
        Choice("de-DE", "Deutsch", "trailer deutsch", listOf("deutsch", "german"), SUBTITLED, listOf("deutschland", "germany")),
        Choice("it-IT", "Italiano", "trailer italiano", listOf("italiano", " ita ", " ita)", "(ita"), SUBTITLED, listOf("italia", "italy")),
        Choice("nl-NL", "Nederlands", "trailer nederlands", listOf("nederlands", "dutch", "vlaams"), emptyList()),
        Choice("pt-BR", "Português (Brasil)", "trailer dublado", listOf("dublado", "portugues", "brasil"), listOf("portugal") + SUBTITLED, listOf("brasil", "brazil"), listOf("portugal")),
        Choice("pt-PT", "Português (Portugal)", "trailer português", listOf("portugal", "portugues", "pt-pt"), listOf("dublado", "brasil") + SUBTITLED, listOf("portugal"), listOf("brasil", "brazil")),
        Choice("hi-IN", "हिन्दी", "trailer hindi", listOf("hindi", "हिन्दी", "हिंदी"), emptyList()),
        Choice("ur-PK", "اردو", "trailer urdu", listOf("urdu", "اردو"), emptyList()),
    )
    /** Videos about a trailer rather than the trailer. */
    private val NOT_A_TRAILER = listOf("reaction", "reaccion", "review", "resena", "explained", "explicado", "breakdown", "analisis", "easter egg", "parodia", "parody", "fan made", "fanmade", "#shorts")

    private const val PREFS = "pov_hero_trailers"
    private const val KEY = "language"
    fun get(context: Context): String = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "").orEmpty()
        .takeIf { code -> CHOICES.any { it.code == code } }.orEmpty()
    fun set(context: Context, code: String) {
        require(CHOICES.any { it.code == code })
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, code).apply()
    }
    fun label(context: Context, code: String = get(context)): String =
        if (code.isEmpty()) context.getString(R.string.t_trailer_language_auto) else CHOICES.first { it.code == code }.label

    private val found = ConcurrentHashMap<String, Pair<Long, List<String>>>()
    private const val KEEP_MS = 6L * 60 * 60 * 1000

    /** Trailers of [item] in [code]'s language, best first (network: off the main thread); empty when none is found. */
    fun videos(item: MediaItemData, code: String, tmdb: TmdbCatalog?): List<String> {
        val choice = CHOICES.firstOrNull { it.code == code && code.isNotEmpty() } ?: return emptyList()
        val cacheKey = "$code:${item.type}:${item.imdbId}"
        found[cacheKey]?.takeIf { System.currentTimeMillis() - it.first < KEEP_MS }?.let { return it.second }
        // TMDB labels its videos by language and country, but anyone can add one: its names go through the same checks
        // as the search's (no Latin American dub for Castilian, no subtitled copy, no reaction). A studio's own trailer
        // there plays at once, and the search (a second or more) runs in the background: when one can't play,
        // [searched] hands the player the search's picks before English. With only fan uploads on TMDB the search is
        // waited for, its studio channels first, TMDB's uploads after them.
        val fromTmdb = if (tmdb != null) runCatching { tmdb.trailers(item.imdbId, item.type, code) }.getOrDefault(emptyList())
            .filter { fits(it.name, choice) } else emptyList()
        val official = fromTmdb.filter { it.official }.map { it.key }
        val uploads = fromTmdb.filterNot { it.official }.map { it.key }
        if (fromTmdb.isNotEmpty()) dev.pov.tv.DiagLog.i("TrailerLanguage", "TMDB $code ${item.imdbId}: official $official, uploads $uploads")
        val ids = if (official.isNotEmpty()) {
            if (searchedAt(cacheKey) == null) BACKGROUND.execute { search(cacheKey, item, choice) }
            official + uploads
        } else ((searchedAt(cacheKey) ?: search(cacheKey, item, choice)) + uploads).distinct()
        remember(found, cacheKey, ids)
        return ids
    }

    /** What the background search found for [item] so far (no network): empty until it has finished. */
    fun searched(item: MediaItemData, code: String): List<String> = searchedAt("$code:${item.type}:${item.imdbId}").orEmpty()

    private val searches = ConcurrentHashMap<String, Pair<Long, List<String>>>()
    private val BACKGROUND = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "trailer-search").apply { isDaemon = true } }
    private fun searchedAt(key: String) = searches[key]?.takeIf { System.currentTimeMillis() - it.first < KEEP_MS }?.second
    private fun search(key: String, item: MediaItemData, choice: Choice): List<String> =
        runCatching { youtube(item, choice) }.getOrDefault(emptyList()).also { remember(searches, key, it) }
    private fun remember(cache: ConcurrentHashMap<String, Pair<Long, List<String>>>, key: String, ids: List<String>) {
        cache[key] = System.currentTimeMillis() to ids
        while (cache.size > 128) cache.keys.firstOrNull()?.let(cache::remove)
    }

    /** YouTube's own search, for viewers without a TMDB key: the first results for the title and the trailer's local name. */
    private fun youtube(item: MediaItemData, choice: Choice): List<String> {
        val query = listOf(item.title, item.year.take(4), choice.search).filter { it.isNotBlank() }.joinToString(" ")
        val language = choice.code.substringBefore('-')
        val address = "https://www.youtube.com/results?search_query=${Net.encode(query)}&hl=$language&gl=${choice.code.substringAfter('-')}"
        // YouTube sends anything that isn't a browser to its mobile site (a redirect, no results), and visitors in
        // Europe to its cookie question first: a desktop browser's name, and the cookie that says it was answered.
        val headers = mapOf("Accept-Language" to "${choice.code},$language;q=0.9", "User-Agent" to BROWSER, "Accept" to "text/html", "Cookie" to "SOCS=CAI")
        val html = Net.raw(address, headers = headers)
        // Now and then YouTube answers with a page that holds no result list: ask once more.
        val found = results(html).ifEmpty { results(Net.raw(address, headers = headers)) }
        return pick(found, choice, item.title).also { dev.pov.tv.DiagLog.i("TrailerLanguage", "\"$query\": ${found.size} results, picked $it") }
    }

    /**
     * For a title no catalog or add-on has a trailer for (many older films): YouTube's search for its official trailer
     * (network). Only videos that are plainly this title's trailer are taken, see [pickNamed].
     */
    fun searchAny(item: MediaItemData): List<String> {
        if (item.title.isBlank() || item.year.take(4).length < 4) return emptyList()
        val key = "any:${item.type}:${item.imdbId}"
        searchedAt(key)?.let { return it }
        val query = "${item.title} ${item.year.take(4)} official trailer"
        val html = Net.raw("https://www.youtube.com/results?search_query=${Net.encode(query)}&hl=en&gl=US",
            headers = mapOf("Accept-Language" to "en-US,en;q=0.9", "User-Agent" to BROWSER, "Accept" to "text/html", "Cookie" to "SOCS=CAI"))
        val found = results(html)
        val picked = pickNamed(found, item.title, item.year)
        dev.pov.tv.DiagLog.i("TrailerLanguage", "\"$query\": ${found.size} results, picked $picked")
        // A page without any results is YouTube not answering, not a title without a trailer.
        if (found.isNotEmpty()) remember(searches, key, picked)
        return picked
    }

    /**
     * The results that are the trailer of the title [name] of [year]: the video's title opens with the name, followed by
     * a separator or a word trailers are described with (not "2", "Boy" or another film's subtitle), says "trailer",
     * names no other year, and is as long as a trailer. Those that say "official" or the year come first; up to three.
     */
    internal fun pickNamed(results: List<Result>, name: String, year: String): List<String> {
        val wanted = words(name)
        val released = year.take(4).toIntOrNull()
        if (wanted.isEmpty() || released == null) return emptyList()
        val usable = results.take(15).filter { result ->
            val text = " ${words(result.title)} "
            val end = (1..result.title.length).firstOrNull { words(result.title.take(it)) == wanted } ?: return@filter false
            // The name must end there, not go on in the same word ("Honeymoon" for "Honey").
            val rest = result.title.substring(end)
            if (rest.firstOrNull()?.isLetterOrDigit() == true) return@filter false
            val next = words(rest).substringBefore(' ')
            val years = Regex("\\b(?:19|20)\\d{2}\\b").findAll(rest).map { it.value.toInt() }.toList()
            (rest.trimStart().firstOrNull() in SEPARATORS || next in AFTER_NAME || next == released.toString()) &&
                next.toIntOrNull()?.let { it == released } != false && " trailer " in text &&
                years.all { it in released - 1..released + 1 } && result.seconds in 40..300 &&
                NOT_A_TRAILER.none { it in plain(result.title) } && NOT_THIS_ONE.none { it in text }
        }
        return usable.sortedByDescending { result ->
            val text = " ${words(result.title)} "
            (if (" official " in text) 1 else 0) + (if (" $released " in text) 1 else 0)
        }.map { it.id }.distinct().take(3)
    }
    private val SEPARATORS = setOf('|', '(', '[')
    private val AFTER_NAME = setOf("official", "trailer", "movie", "film", "theatrical", "original", "hd", "4k", "full", "hindi", "final", "first", "teaser", "series", "season")
    private val NOT_THIS_ONE = listOf(" concept ", " tv spot ", " remake ", " spoof ", " recreated ", " tribute ", " game ", " gameplay ", " full movie ", " ai ", " fan ")

    private const val BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** A search result: its video id, title and length in seconds (0 when YouTube gave none, as for a live stream). */
    data class Result(val id: String, val title: String, val seconds: Int, val channel: String = "")

    /** The videos of a YouTube results page, in order (its ytInitialData; ads, shorts shelves and channels skipped). */
    internal fun results(html: String): List<Result> {
        val start = html.indexOf("var ytInitialData = ").takeIf { it >= 0 } ?: return emptyList()
        val end = html.indexOf(";</script>", start).takeIf { it > 0 } ?: return emptyList()
        val data = runCatching { org.json.JSONObject(html.substring(start + "var ytInitialData = ".length, end)) }.getOrNull() ?: return emptyList()
        val found = mutableListOf<Result>()
        fun walk(value: Any?) {
            when (value) {
                is org.json.JSONObject -> {
                    value.optJSONObject("videoRenderer")?.let { video ->
                        val runs = video.optJSONObject("title")?.optJSONArray("runs")
                        val title = (0 until (runs?.length() ?: 0)).joinToString("") { runs!!.optJSONObject(it)?.optString("text").orEmpty() }
                        val length = video.optJSONObject("lengthText")?.optString("simpleText").orEmpty()
                        val seconds = length.split(':').fold(0) { total, part -> total * 60 + (part.trim().toIntOrNull() ?: return@let) }
                        val owner = video.optJSONObject("ownerText")?.optJSONArray("runs")
                        val channel = (0 until (owner?.length() ?: 0)).joinToString("") { owner!!.optJSONObject(it)?.optString("text").orEmpty() }
                        val id = video.optString("videoId")
                        if (id.matches(Regex("[A-Za-z0-9_-]{11}"))) found += Result(id, title, seconds, channel)
                        return
                    }
                    if (value.has("reelShelfRenderer") || value.has("adSlotRenderer")) return
                    value.keys().forEach { walk(value.opt(it)) }
                }
                is org.json.JSONArray -> for (i in 0 until value.length()) walk(value.opt(i))
            }
        }
        walk(data)
        return found
    }

    /**
     * The results that are a trailer in [choice]'s language: the country's own studio channels first, then uploads whose
     * titles name the language; up to three, otherwise in YouTube's order.
     */
    internal fun pick(results: List<Result>, choice: Choice, name: String = ""): List<String> {
        // About this title: it names it (as the catalog does, usually in English), or YouTube ranks it among the first
        // few for the search (where the local title, as "Cómo conocí a vuestra madre", ranks it). A studio channel of
        // the right country further down is usually another title's trailer.
        // By the title's own words: a video with all of them is this title; with some of them, another one of a
        // similar name ("Hansel y Gretel: Misión Bella Durmiente" for "Hansel & Gretel's Halloween"); with none, maybe
        // a fully translated title, taken only among YouTube's first places and never for a one-word title ("Dig",
        // "Honey": YouTube fills its first places with similar names).
        val key = significant(name)
        val usable = results.filterIndexed { rank, result ->
            val channel = " " + plain(result.channel) + " "
            val shared = key.count { it in significant(result.title) }
            // A one-word title must open the video's title ("Honey | Tráiler"): a common word turns up inside
            // other titles ("Chirp, el investigador de Honey Hills").
            val named = if (key.size == 1) " ${words(result.title)} ".startsWith(" ${words(name)} ") else shared == key.size
            (key.isEmpty() || named || (shared == 0 && words(name).split(' ').size >= 2 && rank < RELEVANT_RANK)) &&
                result.seconds in 30..300 && fits(result.title, choice) && choice.otherChannels.none { plain(it) in channel }
        }
        val official = usable.filter { result -> choice.channels.any { plain(it) in " " + plain(result.channel) + " " } }
        val inLanguage = usable.filter { result -> choice.want.any { plain(it) in " " + plain(result.title) + " " } }
        return (official + inLanguage).map { it.id }.distinct().take(3)
    }

    /** Search results up to this place are taken to be about the title even when they name it differently. */
    private const val RELEVANT_RANK = 5

    /** Words too common to tell titles apart, in the catalog's English and the trailers' languages. */
    private val COMMON = setOf("the", "a", "an", "and", "of", "to", "in", "on", "for", "with", "s", "y", "e", "el", "la", "los", "las",
        "de", "del", "en", "un", "una", "le", "les", "des", "du", "et", "der", "die", "das", "und", "il", "lo", "gli", "di", "o", "os", "as", "do", "da")

    /** A title's telling words: letters and digits, without the common ones. */
    private fun significant(text: String): Set<String> = words(text).split(' ').filter { it.isNotEmpty() && it !in COMMON }.toSet()

    /** Letters and digits only, single-spaced ("Spider-Man: Brand New Day" → "spider man brand new day"). */
    private fun words(text: String): String = plain(text).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /** A video [title] that isn't another country's dub, a subtitled copy or a video about the trailer. */
    internal fun fits(title: String, choice: Choice): Boolean {
        val text = " " + plain(title) + " "
        return choice.avoid.none { plain(it) in text } && NOT_A_TRAILER.none { it in text }
    }

    /** Lower case without accents (tráiler → trailer, español → espanol); other scripts stay as they are. */
    private fun plain(text: String): String = java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "").replace('\u00a0', ' ')
}
