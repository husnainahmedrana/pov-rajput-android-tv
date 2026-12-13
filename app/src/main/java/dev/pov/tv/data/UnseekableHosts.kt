package dev.pov.tv.data

import java.io.File
import java.net.URI
import java.util.Locale

/**
 * Video hosts that can't seek: asked for a part of the file, they send the whole file from the start, so skipping
 * ahead means downloading everything before that point. Their links are hidden when "Hide links that can't seek" is on.
 *
 * Some are known up front (Google's download links, which free add-ons hand out); the rest are learned when the
 * player asks one for a range and gets the whole file back. Nothing is asked at search time: opening an add-on's
 * link can do more than fetch it (some add a torrent to a debrid account when opened).
 */
object UnseekableHosts {
    /** Hosts seen not to seek (PlavioHD's MoviesHunt links, 2026-12-13: 200 with the whole file for every range). */
    val KNOWN = setOf("video-downloads.googleusercontent.com")

    /** How long a learned host stays hidden: a server can change, and a wrong guess shouldn't hide links for good. */
    const val KEEP_MS = 30L * 24 * 60 * 60 * 1000

    /** Where learned hosts are kept (one "host<TAB>time" per line); set at startup. */
    @Volatile var file: File? = null

    private val lock = Any()
    private var learned: MutableMap<String, Long>? = null

    /** Whether [url]'s host (or a host it belongs under) is known not to seek. */
    fun matches(url: String, now: Long = System.currentTimeMillis()): Boolean {
        val host = hostOf(url) ?: return false
        if (KNOWN.any { host == it || host.endsWith(".$it") }) return true
        return synchronized(lock) { load(now)[host]?.let { now - it < KEEP_MS } == true }
    }

    /** The player asked [url]'s server for a range and got the whole file: hide its host's links from now on. */
    fun learn(url: String, now: Long = System.currentTimeMillis()) {
        val host = hostOf(url) ?: return
        if (KNOWN.contains(host)) return
        synchronized(lock) {
            val hosts = load(now)
            hosts[host] = now
            runCatching { file?.writeText(hosts.entries.joinToString("") { "${it.key}\t${it.value}\n" }) }
        }
    }

    private fun load(now: Long): MutableMap<String, Long> {
        learned?.let { return it }
        val read = runCatching { file?.takeIf(File::exists)?.readLines() }.getOrNull().orEmpty()
            .mapNotNull { line -> line.split('\t').takeIf { it.size == 2 }?.let { (host, time) -> time.toLongOrNull()?.let { host to it } } }
            .filter { now - it.second < KEEP_MS }
            .toMap(LinkedHashMap())
        learned = read
        return read
    }

    private fun hostOf(url: String): String? {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) return null
        return runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() }
    }

    /** Tests only: forget what was read from [file]. */
    internal fun reset() = synchronized(lock) { learned = null }
}
