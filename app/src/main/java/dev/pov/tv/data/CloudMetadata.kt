package dev.pov.tv.data

import java.util.Locale

/** Artwork hints only: a guessed filename never becomes a tracking identity. */
internal object CloudMetadata {
    data class Query(val title: String, val year: String, val type: String?)
    fun query(filename: String): Query? {
        val name = filename.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("\\.(mkv|mp4|m4v|avi|mov|webm|ts|m2ts)$", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\[[^]]*]"), " ").replace('.', ' ').replace('_', ' ')
            // The site it was shared on, before the name ("www.Site.com - Film 2024").
            .replace(Regex("(?i)^\\s*www\\s+(?:\\S+\\s+){1,3}-+\\s*"), "")
        // A torrent known only by its hash has no name to look up.
        if (HASH.matches(name.trim())) return null
        val marked = Regex("(?i)\\b(?:s\\d{1,2}(?:e\\d{1,3})?|\\d{1,2}x\\d{1,3})\\b").find(name)
        val year = Regex("\\b(?:19|20)\\d{2}\\b").findAll(name).firstOrNull { it.range.first > 0 && name.take(it.range.first).isNotBlank() }
        // "Show Season 1" is a show too; with a year it may be a film ("Open Season 2 2008").
        val episode = marked ?: Regex("(?i)\\bseason\\s?\\d{1,2}\\b").find(name)?.takeIf { year == null }
        val quality = Regex("(?i)\\b(?:2160p|1080p|720p|480p|4k|web[ -]?dl|webrip|bluray|brrip|hdtv|remux)\\b").find(name)
        val end = listOfNotNull(episode?.range?.first, year?.range?.first, quality?.range?.first).minOrNull() ?: name.length
        val title = name.take(end).trim(' ', '-', '(', ')')
        if (title.length < 2) return null
        return Query(title, year?.value.orEmpty(), if (episode != null) "series" else null)
    }
    private val HASH = Regex("[0-9a-fA-F]{32,64}")
    private val VIDEO = Regex("(?i).*\\.(mkv|mp4|m4v|avi|mov|webm|ts|m2ts|mpg|mpeg)$")

    /** A download's title from its own name, or from its biggest video when that says more (a bare hash, "Torrentio"). */
    fun query(name: String, files: List<CloudFile>): Query? {
        val own = query(name)
        if (own != null && (own.type != null || own.year.isNotEmpty())) return own
        val inside = files.filter { VIDEO.matches(it.name) }.maxByOrNull { it.size }?.let { query(it.name) }
        return if (own == null || inside != null && (inside.type != null || inside.year.isNotEmpty())) inside else own
    }

    fun match(query: Query, candidates: List<MediaItemData>): MediaItemData? {
        fun normalize(value: String) = value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }
        val exact = candidates.filter { normalize(it.title) == normalize(query.title) && (query.type == null || it.type == query.type) }
            .distinctBy { it.type to it.imdbId }
        val dated = if (query.year.isNotBlank()) exact.filter { it.year.take(4) == query.year } else exact
        return dated.singleOrNull()
    }
}
