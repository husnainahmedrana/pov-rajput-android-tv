package dev.pov.tv.data

import java.util.concurrent.ConcurrentHashMap

/**
 * Usenet season packs: release names that hold a whole season (or several), and file names inside a release that are
 * one particular episode. Shared by the indexer search (which packs to list), the built-in player (which file of the
 * pack to play) and TorBox / Deepbrid Usenet (which of the served files to stream).
 */
object SeasonPacks {
    /** Settings → Sources: "false" leaves whole-season packs out (no season searches, no pack links). On by default. */
    const val ENABLED = "sources.season_packs"
    /** Whether season packs are wanted; the app wires this to [ENABLED] (tests and early searches: on). */
    @Volatile var enabled: () -> Boolean = { true }
    /** An episode named in a release or file: S01E02, s1.e2, 1x02. */
    private val EPISODE = Regex("(?i)(?<![a-z0-9])s\\d{1,2}[ ._-]?e\\d{1,3}(?!\\d)|(?<![a-z0-9])\\d{1,2}x\\d{2,3}(?![0-9a-z])")
    /** S01, S01-S03, S01-03, S01.S03 (never followed by an episode). */
    private val SEASON_CODE = Regex("(?i)(?<![a-z0-9])s(\\d{1,2})(?:[ ._]?-[ ._]?s?(\\d{1,2})|[ ._]s(\\d{1,2}))?(?![0-9]|[ ._-]?e\\d)")
    /** Season 1, Season.2, Season 1-3, Seasons 1 to 3. */
    private val SEASON_WORD = Regex("(?i)(?<![a-z0-9])seasons?[ ._-]?(\\d{1,2})(?:[ ._]?(?:-|to)[ ._]?(\\d{1,2}))?(?![0-9])")

    /** The seasons a release covers as a whole: empty when it names an episode, or no season at all. */
    fun seasons(name: String): Set<Int> {
        if (EPISODE.containsMatchIn(name)) return emptySet()
        val found = HashSet<Int>()
        fun range(from: Int, to: Int?) { if (to != null && to in from..(from + 30)) (from..to).forEach(found::add) else found += from }
        SEASON_CODE.findAll(name).forEach { match ->
            val from = match.groupValues[1].toInt()
            val to = match.groupValues[2].ifEmpty { match.groupValues[3] }.toIntOrNull()
            range(from, to)
        }
        SEASON_WORD.findAll(name).forEach { match -> range(match.groupValues[1].toInt(), match.groupValues[2].toIntOrNull()) }
        return found
    }

    fun isPackFor(name: String, season: Int) = season in seasons(name)

    /** An episode range: S01E01-07, S01E01-E07, S01E01 - E07. */
    private val RANGE = Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]?e(\\d{1,3})[ ._]?-[ ._]?e?(\\d{1,3})(?![0-9])")

    /**
     * The episodes of [season] a multi-episode release holds (S01E01-07 is 1..7), when they are three or more: a
     * double episode (S01E04-05) is one file, not a pack. Null when the name holds no such range for that season.
     */
    fun episodeSpan(name: String, season: Int): IntRange? = RANGE.findAll(name).firstNotNullOfOrNull { match ->
        val first = match.groupValues[2].toInt(); val last = match.groupValues[3].toInt()
        (first..last).takeIf { match.groupValues[1].toInt() == season && last - first >= 2 && last - first < 60 }
    }

    private val SXE = Regex("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]?e(\\d{1,3})((?:[ ._-]?-?[ ._-]?e\\d{1,3}|-\\d{1,3}(?![0-9]))*)")
    private val NXN = Regex("(?i)(?<![a-z0-9])(\\d{1,2})x(\\d{2,3})(?![0-9a-z])")
    private val MORE = Regex("(?i)(-)?[ ._-]?e?(\\d{1,3})")

    /** Whether a file name is [episode] of [season]: S01E05, S01E04E05, S01E04-E06, S01E04-06 (a double episode), 1x05. */
    fun isEpisode(name: String, season: Int, episode: Int): Boolean {
        SXE.findAll(name).forEach { match ->
            if (match.groupValues[1].toInt() != season) return@forEach
            val first = match.groupValues[2].toInt()
            if (first == episode) return true
            var previous = first
            for (more in MORE.findAll(match.groupValues[3])) {
                val number = more.groupValues[2].toIntOrNull() ?: continue
                if (number == episode || (more.groupValues[1] == "-" && episode in previous..number && number - previous <= 10)) return true
                previous = number
            }
        }
        return NXN.findAll(name).any { it.groupValues[1].toInt() == season && it.groupValues[2].toInt() == episode }
    }

    private val counts = ConcurrentHashMap<String, Map<Int, Int>>()
    private val tmdbCounts = ConcurrentHashMap<String, Int>()

    /**
     * TMDB's episode count for a season (set by the app when the viewer has a TMDB key; null otherwise). Cinemeta often
     * lists only the first episode or two of a new season, which made a whole pack count as one episode.
     */
    @Volatile var tmdbEpisodes: ((String, Int) -> Int?)? = null

    /**
     * How many episodes [season] of the show has: the larger of Cinemeta's and TMDB's counts (kept per show), at least
     * [atLeast] (the episode being played is in it). Null when unknown or under 2: a pack's share can't be worked out.
     */
    fun episodeCount(imdbId: String, season: Int, atLeast: Int = 0): Int? {
        if (!imdbId.matches(Regex("tt\\d{5,10}"))) return null
        val cinemeta = cinemetaCount(imdbId, season) ?: 0
        val key = "$imdbId:$season"
        val tmdb = tmdbCounts[key] ?: runCatching { tmdbEpisodes?.invoke(imdbId, season) }.getOrNull()?.also {
            if (tmdbCounts.size > 400) tmdbCounts.clear(); tmdbCounts[key] = it } ?: 0
        return maxOf(cinemeta, tmdb, atLeast).takeIf { it >= 2 }
    }

    private fun cinemetaCount(imdbId: String, season: Int): Int? {
        val bySeason = counts[imdbId] ?: run {
            val videos = try { Net.publicJson("https://v3-cinemeta.strem.io/meta/series/$imdbId.json").optJSONObject("meta")?.optJSONArray("videos") } catch (_: Exception) { null }
                ?: return null
            val map = HashMap<Int, MutableSet<Int>>()
            for (index in 0 until videos.length()) {
                val video = videos.optJSONObject(index) ?: continue
                val s = video.optInt("season", -1); val e = video.optInt("episode", video.optInt("number", -1))
                if (s > 0 && e > 0) map.getOrPut(s) { HashSet() } += e
            }
            map.mapValues { it.value.size }.also { if (counts.size > 200) counts.clear(); counts[imdbId] = it }
        }
        return bySeason[season]?.takeIf { it > 0 }
    }
}
