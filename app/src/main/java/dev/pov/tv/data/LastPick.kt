package dev.pov.tv.data

/**
 * The link the viewer last played for a title, so its link list can put it first ("Last played") and a show's next
 * episode can play the same release: same group, same quality, from the same source when it has it.
 */
object LastPick {
    data class Pick(val season: Int, val episode: Int, val name: String, val group: String?, val origin: String, val height: Int?, val at: Long = 0L)

    /** What a link has to say for itself: its release name, group, source (add-on or tracker) and quality. */
    data class Link(val name: String, val group: String?, val origin: String, val height: Int?)

    enum class Match { LAST_PLAYED, SAME_RELEASE }

    /**
     * The link in [links] (in list order) that is [pick]: the very same release for this episode or movie, else for a
     * show the same release group at the same quality (one from the same source first). Null when none is.
     */
    fun <T> find(pick: Pick, season: Int, episode: Int, series: Boolean, links: List<T>, describe: (T) -> Link): Pair<T, Match>? {
        val wanted = normalize(pick.name)
        val described = links.map { it to describe(it) }
        if (wanted.isNotEmpty() && pick.season == season && pick.episode == episode)
            described.firstOrNull { normalize(it.second.name) == wanted }?.let { return it.first to Match.LAST_PLAYED }
        if (!series || pick.group.isNullOrBlank()) return null
        val sameRelease = described.filter { (_, link) -> link.group.equals(pick.group, ignoreCase = true) && (pick.height == null || link.height == pick.height) }
        val chosen = sameRelease.firstOrNull { it.second.origin.isNotBlank() && it.second.origin.equals(pick.origin, ignoreCase = true) } ?: sameRelease.firstOrNull()
        return chosen?.let { it.first to Match.SAME_RELEASE }
    }

    /** One line for storage; the name is last, as it is the only part that might hold a tab. */
    fun encode(pick: Pick): String = listOf(pick.season, pick.episode, pick.group.orEmpty(), pick.origin, pick.height ?: 0, pick.at, pick.name)
        .joinToString("\t") { it.toString().replace('\t', ' ').replace('\n', ' ') }

    fun decode(text: String): Pick? = runCatching {
        val parts = text.split('\t', limit = 7)
        if (parts.size < 7) return null
        Pick(parts[0].toInt(), parts[1].toInt(), parts[6], parts[2].ifBlank { null }, parts[3], parts[4].toInt().takeIf { it > 0 }, parts[5].toLong())
    }.getOrNull()

    private fun normalize(name: String) = name.lineSequence().firstOrNull().orEmpty().lowercase().replace(Regex("[^a-z0-9]+"), "")
}
