package dev.pov.tv.data

import java.util.Locale

/**
 * The magnet for a real cloud download. With the bare hash alone a service has to find peers by itself: Premiumize found
 * none in 26 minutes for a torrent whose name it had 45 seconds after getting it with trackers (2026-12-31). Cache checks
 * keep the bare hash, as they download nothing.
 */
internal object Magnets {
    /** The same public trackers the P2P engine adds (p2p-engine/main.go). */
    val PUBLIC = listOf("udp://tracker.opentrackr.org:1337/announce", "udp://open.stealth.si:80/announce", "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce", "udp://open.demonii.com:1337/announce", "udp://tracker.dler.org:6969/announce",
        "udp://explodie.org:6969/announce", "udp://opentracker.io:6969/announce", "http://tracker.opentrackr.org:1337/announce")
    /** Only a plain announce address: one with anything more in it may carry a private tracker's passkey. */
    private val PLAIN = Regex("(?i)(udp|https?)://[a-z0-9.-]+(:\\d{1,5})?/announce/?")
    private const val MAX = 20

    fun bare(hash: String) = "magnet:?xt=urn:btih:$hash"

    /** [named]: the trackers the add-on gave with the link. A private tracker's torrent is never told to public ones. */
    fun download(hash: String, named: List<String> = emptyList()): String =
        if (TorrentFiles.isPrivate(hash)) bare(hash)
        else bare(hash) + (named.map { it.trim() }.filter(PLAIN::matches).take(MAX - PUBLIC.size) + PUBLIC).distinctBy { it.lowercase(Locale.ROOT) }.joinToString("") { "&tr=" + Net.encode(it) }
}
