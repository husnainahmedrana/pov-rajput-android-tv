package dev.pov.tv.usenet

/** Rank marked clips behind features. Keep a lone match playable since a marker can also be a title. */
internal object ArchiveVideo {
    private val folders = setOf("sample", "samples", "trailer", "trailers", "extras", "featurettes")
    private val separator = Regex("""[._ ()\[\]-]+""")
    private val marker = Regex("""(?:trailer|sample|teaser)\d*""")
    private val quality = Regex("""(?:\d{3,4}p|4k|\d{1,2})""")

    fun isExtra(name: String): Boolean {
        val path = name.lowercase().replace('\\', '/').split('/')
        if (path.dropLast(1).any { it in folders }) return true
        val words = path.last().substringBeforeLast('.').split(separator)
        val last = words.lastOrNull { it.isNotEmpty() && !quality.matches(it) }
        return last != null && marker.matches(last)
    }

    fun <T> best(files: List<T>, name: (T) -> String, size: (T) -> Long): T? =
        files.maxWithOrNull(compareBy<T> { !isExtra(name(it)) }.thenBy(size))
}
