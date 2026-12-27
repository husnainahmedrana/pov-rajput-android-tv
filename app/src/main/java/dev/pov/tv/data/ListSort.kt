package dev.pov.tv.data

import org.json.JSONObject

/**
 * The order the viewer picked for one list on Home (Settings → Home rows → Sort). The service sorts, so a sorted row
 * costs the same single request as before. Each service names the same order differently, and MDBList's "asc" is a
 * field's natural order: newest or highest first.
 */
enum class ListSort(val id: String, private val mdb: Pair<String, String>?, private val trakt: Pair<String, String>?, private val weTrakr: Pair<String, String>?) {
    /** The list's own order. */
    DEFAULT("", null, null, null),
    NEWEST("newest", "released" to "asc", "released" to "desc", "release_date" to "desc"),
    OLDEST("oldest", "released" to "desc", "released" to "asc", "release_date" to "asc"),
    ADDED("added", "added" to "asc", "added" to "desc", "added" to "desc"),
    TITLE("title", "title" to "asc", "title" to "asc", "title" to "asc"),
    RATING("rating", "imdbrating" to "asc", "percentage" to "desc", "avg_rating" to "desc"),
    POPULAR("popular", "tmdbpopular" to "asc", "popularity" to "desc", "popularity" to "desc");

    /** Query parts for each service's list items, starting with "&"; empty for the list's own order. */
    val mdbQuery: String get() = mdb?.let { "&sort=${it.first}&order=${it.second}&unified=true" }.orEmpty()
    val traktQuery: String get() = trakt?.let { "&sort_by=${it.first}&sort_how=${it.second}" }.orEmpty()
    val weTrakrQuery: String get() = weTrakr?.let { "&sort_by=${it.first}&sort_dir=${it.second}" }.orEmpty()

    /**
     * Trakt sorts by a date that can be a re-release: a 1997 film dated 2025 came first in "Newest first". The titles'
     * own years decide, and Trakt's order stays within a year. A title without a year goes last.
     */
    fun byYear(items: List<MediaItemData>): List<MediaItemData> = when (this) {
        NEWEST -> items.sortedByDescending { it.year.take(4).toIntOrNull() ?: 0 }
        OLDEST -> items.sortedBy { it.year.take(4).toIntOrNull() ?: Int.MAX_VALUE }
        else -> items
    }

    companion object {
        /** Row id → order, kept with the other Home row choices (and in backups). */
        const val KEY = "home_rows.list_sorts"
        fun of(id: String?): ListSort = entries.firstOrNull { it.id == id } ?: DEFAULT

        fun load(saved: String): Map<String, ListSort> = runCatching {
            JSONObject(saved).let { json -> json.keys().asSequence().associateWith { of(json.optString(it)) } }
        }.getOrDefault(emptyMap()).filterValues { it != DEFAULT }

        fun save(sorts: Map<String, ListSort>): String =
            JSONObject().apply { sorts.toSortedMap().forEach { (row, sort) -> if (sort != DEFAULT) put(row, sort.id) } }.toString()

        /** mdblist.com/lists/user/list?sort=released&sortorder=asc. Null when the link names no order Nabrio has. */
        fun fromMdbLink(link: String): ListSort? {
            val query = query(link)
            val by = when (val name = query["sort"]) {
                "released", "releasedigital" -> "released"
                "title", "sort_title" -> "title"
                "imdbrating", "score", "score_average" -> "imdbrating"
                "tmdbpopular", "imdbpopular" -> "tmdbpopular"
                else -> name
            }
            return find(by, query["sortorder"] ?: query["order"] ?: "asc") { it.mdb }
        }

        /** "?sort=released,desc" or "?sort_by=released&sort_how=desc". */
        fun fromTraktLink(link: String): ListSort? {
            val query = query(link)
            val short = query["sort"].orEmpty().split(',')
            return find(query["sort_by"] ?: short[0], query["sort_how"] ?: short.getOrNull(1) ?: "") { it.trakt }
        }

        /** "?sort_by=release_date&sort_dir=desc". */
        fun fromWeTrakrLink(link: String): ListSort? = query(link).let { query -> find(query["sort_by"], query["sort_dir"] ?: "desc") { it.weTrakr } }

        private fun find(by: String?, how: String, of: (ListSort) -> Pair<String, String>?): ListSort? {
            if (by.isNullOrBlank()) return null
            // Without a direction, the first order for that field (newest, highest) is meant.
            return entries.firstOrNull { sort -> of(sort)?.let { it.first == by && (how.isBlank() || it.second == how) } == true }
        }

        private fun query(link: String): Map<String, String> = link.trim().substringBefore('#').substringAfter('?', "").split('&')
            .filter { '=' in it }.associate { part ->
                part.substringBefore('=').lowercase() to runCatching { java.net.URLDecoder.decode(part.substringAfter('='), "UTF-8") }.getOrDefault("").trim().lowercase()
            }
    }
}

/** A pasted trakt.tv or wetrakr.com list link: the service, what it calls the list, and the order the link names. */
data class ListLink(val service: String, val path: String, val sort: ListSort?) {
    companion object {
        private val PART = Regex("[A-Za-z0-9._-]{1,120}")
        private val NUMBER = Regex("[1-9][0-9]{0,18}")

        fun parse(input: String): ListLink? {
            val text = input.trim()
            val address = text.substringBefore('?').substringBefore('#').substringAfter("://").trimEnd('/')
            val host = address.substringBefore('/').lowercase().removePrefix("www.").removePrefix("app.")
            val parts = address.split('/').drop(1).filter { it.isNotBlank() }
            if (parts.any { !it.matches(PART) || it.all { letter -> letter == '.' } }) return null
            return when (host) {
                "trakt.tv" -> {
                    val path = when {
                        parts.size >= 4 && parts[0] == "users" && parts[2] == "lists" -> "/users/${parts[1]}/lists/${parts[3]}"
                        parts.size >= 3 && parts[0] == "lists" && parts[1] == "official" -> "/lists/${parts[2]}"
                        parts.size >= 2 && parts[0] == "lists" -> "/lists/${parts[1]}"
                        else -> return null
                    }
                    ListLink(Trackers.TRAKT, path, ListSort.fromTraktLink(text))
                }
                "wetrakr.com" -> if (parts.size >= 2 && parts[0] == "lists" && parts[1].matches(NUMBER))
                    ListLink(Trackers.WETRAKR, "/lists/${parts[1]}", ListSort.fromWeTrakrLink(text)) else null
                else -> null
            }
        }
    }
}
