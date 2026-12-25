package dev.pov.tv

import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.StreamSubtitle

/** One video to play on the connected Cast device: the same details the built-in and external players get. */
internal data class CastRequest(
    val url: String,
    val headers: Map<String, String>,
    val title: String,
    /** The release name from the link list (its first line names the file). */
    val mediaName: String,
    val resumeMs: Long,
    val debridService: String?,
    val origin: String,
    val key: String,
    val identity: PlaybackIdentity?,
    val posterUrl: String = "",
    /** Subtitles the link's add-on sent with it (more are looked up in the viewer's language). */
    val subtitles: List<StreamSubtitle> = emptyList(),
    /** TorBox's converted video: a playlist the TV opens straight from TorBox, whatever the file's name says. */
    val converted: Boolean = false,
) {
    companion object {
        /** The type the Cast receiver needs to open the file, from its name or address. */
        fun contentType(name: String, url: String): String {
            val ext = (name.substringAfterLast('.', "").takeIf { it.length in 2..5 } ?: url.substringBefore('?').substringAfterLast('.', "")).lowercase()
            return when (ext) {
                "m3u8" -> "application/x-mpegurl"
                "mpd" -> "application/dash+xml"
                "webm" -> "video/webm"
                // Matroska and others: receivers open them as video/mp4 and play what their decoders support.
                else -> "video/mp4"
            }
        }
    }
}
