package dev.pov.tv

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import java.util.Locale

/**
 * What the player's Info panel shows: how the video reaches the screen (source → player → decoders, each decoder
 * hardware or software) and four tiles (video, audio, subtitles, file). The title, synopsis and cast are on the pause
 * screen, so Info doesn't repeat them.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal data class PlayerStreamInfo(
    val source: String = "",
    val engine: String = "",
    val fileName: String = "",
    val sizeBytes: Long? = null,
    val video: Format? = null,
    val audio: Format? = null,
    val subtitle: Format? = null,
    /** Subtitles Nabrio added (from a subtitle service), not ones inside the file. */
    val subtitleAdded: Boolean = false,
    val durationMs: Long = C.TIME_UNSET,
    val videoDecoder: String = "",
    val audioDecoder: String = "",
) {
    /** A tile: a small heading, one big value, and a line of details. */
    data class Tile(val big: String, val details: String)

    /**
     * The file's own name, picked out of the link's description (add-ons put it first, last or not at all, between
     * " · " and line breaks): a part ending in a video extension, else one shaped like a release name. Blank if none.
     */
    val cleanName: String get() {
        val parts = fileName.split(" · ", "\n").map { it.trim().removePrefix("📄").removePrefix("🎞").trim() }.filter(String::isNotBlank)
        return parts.firstOrNull { FILE_EXTENSION.containsMatchIn(it) }
            ?: parts.firstOrNull { ' ' !in it && it.count { c -> c == '.' } >= 3 }
            ?: ""
    }

    fun videoTile(): Tile? = video?.let { f ->
        Tile(PlayerMediaBadges.quality(f.width, f.height) ?: resolution(f.width, f.height) ?: videoCodec(f.sampleMimeType, f.codecs) ?: return null,
            listOfNotNull(videoCodec(f.sampleMimeType, f.codecs), dolbyVision(f)?.let { "DV $it" }, resolution(f.width, f.height),
                frameRate(f.frameRate), bitrate(f.bitrate, sizeBytes, durationMs)).joinToString(" · "))
    }

    fun audioTile(): Tile? = audio?.let { f ->
        Tile(channels(f.channelCount) ?: audioCodec(f.sampleMimeType, f.codecs) ?: return null,
            listOfNotNull(audioCodec(f.sampleMimeType, f.codecs), sampleRate(f.sampleRate), language(f.language)).joinToString(" · "))
    }

    fun subtitleTile(off: String, added: String, inFile: String): Tile = subtitle?.let { f ->
        Tile(language(f.language) ?: f.label ?: subtitleCodec(f.sampleMimeType, f.codecs) ?: "—",
            listOfNotNull(f.label?.takeIf { language(f.language) != null }, subtitleCodec(f.sampleMimeType, f.codecs), if (subtitleAdded) added else inFile).joinToString(" · "))
    } ?: Tile(off, "")

    fun fileTile(): Tile? {
        val name = cleanName
        val size = sizeBytes?.takeIf { it > 0 }?.let { dev.pov.tv.data.SourceMetadata.sizeLabel(it) }
        if (name.isBlank() && size == null) return null
        return Tile(size ?: "—", name)
    }

    /** Audio sent straight to the TV or receiver (no decoder in the app) for these formats. */
    val audioPassedThrough: Boolean get() = audioDecoder.isBlank() && audio?.sampleMimeType in PASSTHROUGH

    companion object {
        private val PASSTHROUGH = setOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_TRUEHD,
            MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_X, MimeTypes.AUDIO_AC4)

        private val FILE_EXTENSION = Regex("""\.(mkv|mp4|m4v|avi|ts|m2ts|webm|mov|wmv|iso)$""", RegexOption.IGNORE_CASE)

        private val KNOWN_NAMES = mapOf("usenet" to "Usenet", "althub" to "AltHUB", "nzbgeek" to "NZBgeek", "nzbfinder" to "NZBFinder",
            "drunkenslug" to "DrunkenSlug", "nzbplanet" to "NZBPlanet", "dognzb" to "DOGnzb", "torbox" to "TorBox", "easynews" to "Easynews",
            "newshosting" to "Newshosting", "eweka" to "Eweka", "frugal" to "Frugal", "usenetexpress" to "UsenetExpress", "nzbrage" to "NZBRage", "p2p" to "P2P")

        /**
         * The source line from the names behind the link ("usenet", "newshosting,althub", "Torrentio"): commas split into
         * names, lowercase ones get their proper spelling or a capital, repeats go. → "Usenet · Newshosting · AltHUB".
         */
        fun sourceLabel(names: List<String>): String = names.flatMap { it.split(',') }.map(String::trim).filter(String::isNotBlank)
            .map { name -> KNOWN_NAMES[name.lowercase(Locale.ROOT)] ?: if (name == name.lowercase(Locale.ROOT)) name.replaceFirstChar { it.titlecase(Locale.ROOT) } else name }
            .distinctBy { it.lowercase(Locale.ROOT) }.joinToString(" · ")

        /** A decoder's name as people read it: "c2.amlogic.hevc.decoder" → "Amlogic · HEVC". Unknown shapes stay as they are. */
        fun decoderLabel(decoder: String): String {
            if ("ffmpeg" in decoder.lowercase(Locale.ROOT)) return "FFmpeg"
            val parts = decoder.split('.')
            if (parts.size < 3 || parts[0].lowercase(Locale.ROOT) !in setOf("c2", "omx")) return decoder
            val vendor = parts[1].replaceFirstChar { it.titlecase(Locale.ROOT) }
            val codec = when (val raw = parts[2].lowercase(Locale.ROOT)) {
                "avc", "h264" -> "H.264"; "hevc", "h265" -> "HEVC"; "vp9" -> "VP9"; "av1" -> "AV1"; "vc1" -> "VC-1"
                "mpeg2", "mpeg2video" -> "MPEG-2"; "eac3" -> "E-AC-3"; "ac3" -> "AC-3"; "dolby" -> "Dolby"
                else -> raw.uppercase(Locale.ROOT)
            }
            return "$vendor · $codec"
        }

        /** Whether a decoder works in software: Android's own (c2.android, OMX.google) or FFmpeg's. */
        fun software(decoder: String): Boolean {
            val name = decoder.lowercase(Locale.ROOT)
            return name.startsWith("c2.android.") || name.startsWith("omx.google.") || "ffmpeg" in name || name.endsWith(".sw") || ".sw." in name
        }

        fun size(bytes: Long): String = when {
            bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
            bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / (1L shl 20).toDouble())
            else -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        }

        fun videoCodec(mime: String?, codecs: String?): String? {
            val c = codecs.orEmpty().lowercase(Locale.ROOT)
            return when {
                mime == MimeTypes.VIDEO_DOLBY_VISION -> if (c.startsWith("dvav") || c.startsWith("dva1")) "H.264" else if (c.startsWith("dav1")) "AV1" else "HEVC"
                mime == MimeTypes.VIDEO_H265 -> "HEVC"
                mime == MimeTypes.VIDEO_H264 -> "H.264"
                mime == MimeTypes.VIDEO_AV1 -> "AV1"
                mime == MimeTypes.VIDEO_VP9 -> "VP9"
                mime == MimeTypes.VIDEO_VC1 -> "VC-1"
                mime == MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
                mime == MimeTypes.VIDEO_MPEG -> "MPEG-1"
                mime.isNullOrBlank() -> null
                else -> mime.substringAfter('/').uppercase(Locale.ROOT)
            }
        }

        /** "Profile 8 · HDR10 base" from the track's codec string (dvhe.08.06) and its colour transfer. */
        fun dolbyVision(format: Format): String? {
            val codecs = format.codecs.orEmpty().lowercase(Locale.ROOT)
            val dv = Regex("(?:dvhe|dvh1|dvav|dva1|dav1)\\.(\\d{2})").find(codecs)?.groupValues?.get(1)?.toIntOrNull()
                ?: return if (format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION) "Yes" else null
            val base = when (format.colorInfo?.colorTransfer) {
                C.COLOR_TRANSFER_ST2084 -> "HDR10 base"
                C.COLOR_TRANSFER_HLG -> "HLG base"
                C.COLOR_TRANSFER_SDR -> "SDR base"
                else -> null
            }
            return listOfNotNull("Profile $dv", base.takeIf { dv != 5 }).joinToString(" · ")
        }

        fun resolution(width: Int, height: Int): String? {
            if (width <= 0 || height <= 0) return null
            val name = PlayerMediaBadges.quality(width, height)
            return "$width × $height" + (name?.let { " ($it)" } ?: "")
        }

        fun frameRate(fps: Float): String? = fps.takeIf { it > 0 && it != Format.NO_VALUE.toFloat() }
            ?.let { String.format(Locale.US, "%.3f fps", it) }

        /** The track's own bitrate, else the whole file's average from its size and length ("(file)"). */
        fun bitrate(trackBps: Int, sizeBytes: Long?, durationMs: Long): String? {
            if (trackBps > 0) return mbps(trackBps.toLong())
            if (sizeBytes == null || sizeBytes <= 0 || durationMs == C.TIME_UNSET || durationMs <= 0) return null
            return mbps(sizeBytes * 8_000 / durationMs) + " (file)"
        }

        private fun mbps(bps: Long) = if (bps >= 1_000_000) String.format(Locale.US, "%.1f Mbps", bps / 1_000_000.0) else String.format(Locale.US, "%d kbps", bps / 1000)

        fun audioCodec(mime: String?, codecs: String?): String? = when (mime) {
            MimeTypes.AUDIO_E_AC3_JOC -> "E-AC-3 Atmos"
            MimeTypes.AUDIO_E_AC3 -> "E-AC-3"
            MimeTypes.AUDIO_AC3 -> "AC-3"
            MimeTypes.AUDIO_AC4 -> "AC-4"
            MimeTypes.AUDIO_TRUEHD -> "TrueHD"
            MimeTypes.AUDIO_DTS -> "DTS"
            MimeTypes.AUDIO_DTS_HD -> "DTS-HD MA"
            MimeTypes.AUDIO_DTS_EXPRESS -> "DTS Express"
            MimeTypes.AUDIO_DTS_X -> "DTS:X"
            MimeTypes.AUDIO_AAC -> "AAC"
            MimeTypes.AUDIO_OPUS -> "Opus"
            MimeTypes.AUDIO_FLAC -> "FLAC"
            MimeTypes.AUDIO_VORBIS -> "Vorbis"
            MimeTypes.AUDIO_MPEG -> "MP3"
            MimeTypes.AUDIO_RAW -> "PCM"
            null, "" -> null
            else -> mime.substringAfter('/').uppercase(Locale.ROOT)
        }

        fun channels(count: Int): String? = when {
            count <= 0 -> null
            count == 1 -> "Mono"
            count == 2 -> "Stereo"
            count == 6 -> "5.1"
            count == 8 -> "7.1"
            else -> "$count"
        }

        fun sampleRate(hz: Int): String? = hz.takeIf { it > 0 }?.let {
            if (it % 1000 == 0) "${it / 1000} kHz" else String.format(Locale.US, "%.1f kHz", it / 1000.0)
        }

        fun language(code: String?): String? {
            val tag = code?.takeIf { it.isNotBlank() && it != "und" } ?: return null
            val name = Locale.forLanguageTag(tag).getDisplayLanguage(Locale.getDefault())
            return name.takeIf { it.isNotBlank() && !it.equals(tag, ignoreCase = true) }?.replaceFirstChar { it.titlecase(Locale.getDefault()) } ?: tag
        }

        fun subtitleCodec(mime: String?, codecs: String?): String? = when (codecs ?: mime) {
            MimeTypes.APPLICATION_PGS -> "PGS"
            MimeTypes.TEXT_SSA -> "ASS"
            MimeTypes.APPLICATION_SUBRIP -> "SRT"
            MimeTypes.TEXT_VTT -> "WebVTT"
            MimeTypes.APPLICATION_TTML -> "TTML"
            MimeTypes.APPLICATION_VOBSUB -> "VobSub"
            MimeTypes.APPLICATION_DVBSUBS -> "DVB"
            MimeTypes.APPLICATION_TX3G -> "TX3G"
            MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_CEA708 -> "Closed captions"
            else -> when (mime) {
                MimeTypes.APPLICATION_PGS -> "PGS"
                MimeTypes.TEXT_SSA -> "ASS"
                MimeTypes.APPLICATION_SUBRIP -> "SRT"
                MimeTypes.TEXT_VTT -> "WebVTT"
                null, "", MimeTypes.APPLICATION_MEDIA3_CUES -> null
                else -> mime.substringAfter('/').uppercase(Locale.ROOT)
            }
        }
    }
}
