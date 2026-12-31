package dev.pov.tv

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.pov.tv.data.AddonBadges
import dev.pov.tv.data.DebridServices
import dev.pov.tv.data.Easynews
import dev.pov.tv.data.SourceItem
import dev.pov.tv.data.UsenetLinks
import dev.pov.tv.data.SourceLanguageOrder
import dev.pov.tv.data.SourceLanguages
import dev.pov.tv.data.SourceMetadata
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Badge kinds. Quality, size, HDR, audio, languages and source each have their own gradient ("Aurora" set);
 * the cached / not cached status keeps its flat green and grey.
 */
internal enum class SourceBadgeTone { UHD, FULL_HD, HD, OTHER, NEUTRAL, CACHED, UNCACHED, SIZE, HDR, AUDIO, LANGUAGE, SOURCE, /** A link streamed from Usenet: turquoise. */ USENET,
    /** The streaming service a WEB release came from (NETFLIX, prime video…): its brand colour. */ SERVICE,
    /** IMAX, Extended, REPACK…: a different cut or a fixed release. */ EDITION,
    /** Something to know before playing (hard-coded subtitles). */ WARN,
    /** The release group (FLUX, NTb…). */ GROUP,
    /** The file format (MKV, MP4…). */ FORMAT,
    /** Seeders of a torrent that streams from peers. */ SEEDERS,
    /** The link last played: teal in every style. */ LAST }
/** [mbps] (size badges only) picks the heat step of the size badge's gradient; [parts] are the grouped tags. */
internal data class SourceBadge(val label: String, val tone: SourceBadgeTone = SourceBadgeTone.NEUTRAL, val quality: Boolean = false,
                                val mbps: Double? = null, val parts: List<String> = listOf(label))

/** How link badges look, chosen in Settings → Sources (Color by type by default). Kept in plain preferences: it's a look, not a secret. */
internal enum class BadgeStyle(val id: String, private val labelId: Int, private val labelText: String, private val descriptionId: Int, private val descriptionText: String) {
    COLOR_BY_TYPE("color", R.string.t_color_by_type, "Color by type", R.string.t_bs_color_desc, "One flat colour per kind of tag, as a thin outline: quality, size, HDR, audio, languages, source."),
    AURORA("aurora", R.string.t_aurora, "Aurora", R.string.t_bs_aurora_desc, "Gradient chips in cool aurora colours; the size badge heats up with the bitrate."),
    SUNSET("sunset", R.string.t_sunset, "Sunset", R.string.t_bs_sunset_desc, "Gradient chips in warm sunset colours; the size badge heats up with the bitrate."),
    CALM("calm", R.string.t_calm, "Calm", R.string.t_bs_calm_desc, "Only the quality is coloured (gold, white, blue, lavender from 4K down); every other tag is plain grey.");
    val label: String get() = L10n.tr(labelId, labelText)
    val description: String get() = L10n.tr(descriptionId, descriptionText)
    companion object {
        const val KEY = "badge_style"
        private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("pov_ui", Context.MODE_PRIVATE)
        // Color by type until the viewer picks another style (the removed Elite style falls back to it too).
        fun current(context: Context): BadgeStyle = preferences(context).getString(KEY, null).let { id -> entries.firstOrNull { it.id == id } } ?: COLOR_BY_TYPE
        fun save(context: Context, style: BadgeStyle) = preferences(context).edit().putString(KEY, style.id).apply()
    }
}

/**
 * Compact link list (on by default): one-line names (the focused link shows two), the source at the end of the
 * badge row, smaller badges and tighter spacing, so about twice as many links fit on the TV.
 */
internal object LinkListPreferences {
    const val KEY = "compact_links"
    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("pov_ui", Context.MODE_PRIVATE)
    fun compact(context: Context) = preferences(context).getBoolean(KEY, true)
    fun setCompact(context: Context, on: Boolean) = preferences(context).edit().putBoolean(KEY, on).apply()
}

/** Release-name tags are provider claims, not a probe of the selected video's capabilities. */
internal object SourceBadges {
    /** A grab count for its badge: 212, 1.2K, 15K. */
    fun grabsLabel(grabs: Int): String = when {
        grabs < 1_000 -> grabs.toString()
        grabs < 10_000 -> String.format(java.util.Locale.ROOT, "%.1fK", grabs / 1_000.0).replace(".0K", "K")
        else -> "${grabs / 1_000}K"
    }

    /** The release name of a link: providers often add lines of seeders, sizes and emoji around it; the longest line is the name. */
    fun name(source: SourceItem): String {
        val name = source.title.lines().map(String::trim).filter(String::isNotBlank).maxByOrNull { it.length } ?: source.title
        return when (PlaybackDebrid.addon(source)) {
            // CNCVerse file names carry the server in front and the size behind: "V-Cloud[FSL Server] Movie.2026.mkv[8.8 GB]".
            PlaybackDebrid.CNCVERSE -> name.replace(CNC_SERVER, "").replace(CNC_SIZE, "").trim().ifBlank { name }
            // PenguPlay adds machine text after "|^|", and some of its file names are only that text
            // ("4KWEB-DLMKV~24.3Mbps….pad-MoviesDrives"): then its description names the title and the format.
            PlaybackDebrid.PENGUPLAY -> name.substringBefore("|^|").trim().takeUnless { it.isBlank() || ".pad-" in it }
                ?: penguName(source) ?: name
            else -> name
        }
    }
    private val CNC_SERVER = Regex("^[^\\s\\[\\]]+\\[[^\\]]*]\\s+")
    private val CNC_SIZE = Regex("\\s*\\[[\\d.,]+\\s*[KMGT]i?B]\\s*$", RegexOption.IGNORE_CASE)
    // "Source: 4KHDHub · R2" runs until the next line, which in the joined detail starts with an emoji (" · 💾 …").
    private val SOURCE_LINE = Regex("Source:\\s*(.+?)(?=\\s·\\s[^\\p{L}\\p{N}\\s]|\\n|$)")
    private val TITLE_LINE = Regex("🍿\\s*([^·\\n]+)")
    private val FORMAT_LINE = Regex("🎞️?\\s*(.+?)(?=\\s·\\s[^\\p{L}\\p{N}\\s]|\\n|$)")
    private fun penguName(source: SourceItem): String? {
        val title = TITLE_LINE.find(source.detail)?.groupValues?.get(1)?.trim() ?: return null
        // The format line without the bitrate (the size badge already shows it).
        val format = FORMAT_LINE.find(source.detail)?.groupValues?.get(1).orEmpty().split('•').map(String::trim)
            .filter { it.isNotBlank() && !it.startsWith("~") }.joinToString(" · ")
        return if (format.isBlank()) title else "$title · $format"
    }

    /**
     * The line under the release name: the add-on's name, or for PenguPlay and CNCVerse the site and server they
     * found the link on ("4KHDHub · R2", "VegaMovies · V-Cloud FSL Server"), since their logo already names the add-on.
     */
    fun origin(source: SourceItem): String {
        // A Jackett result: the tracker it came from, with the indexer manager ("BwTorrents · Jackett").
        if (source.tracker.isNotBlank()) return listOfNotNull(source.tracker, source.provider, AddonBadges.INDEXER_NAMES[source.aggregator])
            .filter(String::isNotBlank).distinctBy { it.lowercase() }.joinToString(" · ")
        val addon = PlaybackDebrid.addon(source) ?: return source.provider
        // AIOStreams: the indexer the NZB came from, with the add-on's name.
        if (AddonBadges.usenet(addon)) return listOf(source.indexer, source.provider).filter(String::isNotBlank).joinToString(" · ")
        val found = SOURCE_LINE.find(source.detail)?.groupValues?.get(1) ?: return source.provider
        return found.split('•', '·').map { part ->
            part.trim().removeSuffix("Provider").replace('[', ' ').replace("]", "").replace(dev.pov.tv.data.Patterns.of("\\s+"), " ").trim()
        }.filter(String::isNotBlank).joinToString(" · ").ifBlank { source.provider }
    }

    /** Whether a link plays at once: cached (and where), a direct link, checked when played, or not cached. */
    fun status(source: SourceItem, checkOnPlay: List<String>): SourceBadge {
        val cachedOn = source.cachedServices.map(DebridServices::name)
        return when {
            // A debrid add-on's link: the service it comes from, and whether it is cached there.
            source.directUrl.isNotEmpty() && source.addonCached == false && source.servedBy in DebridServices.IDS ->
                SourceBadge(L10n.tr(R.string.t_not_cached_x, "NOT CACHED · %1\$s", DebridServices.name(source.servedBy!!).uppercase()), SourceBadgeTone.UNCACHED)
            source.directUrl.isNotEmpty() && source.servedBy in DebridServices.IDS ->
                SourceBadge(L10n.tr(R.string.t_cached_x, "CACHED · %1\$s", DebridServices.name(source.servedBy!!).uppercase()), SourceBadgeTone.CACHED)
            // An indexer's link, streamed from the viewer's own news providers.
            // A Usenet link that already failed this session (taken down, an archive): greyed, so it isn't picked again.
            UsenetPlayback.failed(source.directUrl) -> SourceBadge("UNAVAILABLE", SourceBadgeTone.UNCACHED)
            // TorBox Usenet: TorBox already has this release (known without spending a grab), or it is checked on play.
            UsenetLinks.isNzb(source.directUrl) && TorBoxUsenetPlayback.isCached(source.directUrl) ->
                SourceBadge("CACHED · TORBOX USENET", SourceBadgeTone.CACHED)
            UsenetLinks.isNzb(source.directUrl) && TorBoxUsenetPlayback.active ->
                SourceBadge("TORBOX USENET · CHECK ON PLAY", SourceBadgeTone.USENET)
            UsenetLinks.isNzb(source.directUrl) && TorBoxUsenetPlayback.deepbrid -> SourceBadge("DEEPBRID USENET", SourceBadgeTone.USENET)
            UsenetLinks.isNzb(source.directUrl) && TorBoxUsenetPlayback.offcloud && TorBoxUsenetPlayback.inOffcloud(source.directUrl) ->
                SourceBadge("CACHED · OFFCLOUD USENET", SourceBadgeTone.CACHED)
            UsenetLinks.isNzb(source.directUrl) && TorBoxUsenetPlayback.premiumize && TorBoxUsenetPlayback.inPremiumize(source.directUrl) ->
                SourceBadge("CACHED · PREMIUMIZE USENET", SourceBadgeTone.CACHED)
            UsenetLinks.isNzb(source.directUrl) -> SourceBadge("USENET", SourceBadgeTone.USENET)
            // A link from one of the viewer's IPTV sources (a channel, or an IPTV film or episode).
            source.directUrl.isNotEmpty() && (source.providerId.startsWith("iptv-") || dev.pov.tv.data.Iptv.isIptvLink(source.directUrl)) ->
                SourceBadge("IPTV", SourceBadgeTone.HDR)
            source.directUrl.isNotEmpty() -> SourceBadge("DIRECT", SourceBadgeTone.CACHED)
            cachedOn.isNotEmpty() -> SourceBadge(L10n.tr(R.string.t_cached_x, "CACHED · %1\$s", cachedOn.joinToString(" + ").uppercase()), SourceBadgeTone.CACHED)
            // Torrentio's word for it: listed and tried first, still checked when played.
            source.likelyCached.any { it in checkOnPlay } -> SourceBadge(L10n.tr(R.string.dl_likely_cached_x, "LIKELY CACHED · %1\$s",
                source.likelyCached.filter { it in checkOnPlay }.joinToString(" + ", transform = DebridServices::name).uppercase()), SourceBadgeTone.CACHED)
            checkOnPlay.isNotEmpty() -> SourceBadge(L10n.tr(R.string.t_check_on_play, "CHECK ON PLAY"), SourceBadgeTone.UNCACHED)
            else -> SourceBadge(L10n.tr(R.string.t_not_cached, "NOT CACHED"), SourceBadgeTone.UNCACHED)
        }
    }

    /**
     * The services a link plays from at once, in their own order: debrid caches, or for direct links Easynews or an
     * add-on with its own logo (PenguPlay, CNCVerse).
     */
    fun cachedOn(source: SourceItem): List<String> =
        // The viewer's own indexer links: the news provider they stream from, then the indexer.
        if (UsenetLinks.isNzb(source.directUrl)) listOfNotNull("offcloud".takeIf { TorBoxUsenetPlayback.offcloud && TorBoxUsenetPlayback.inOffcloud(source.directUrl) },
            "premiumize".takeIf { TorBoxUsenetPlayback.premiumize && TorBoxUsenetPlayback.inPremiumize(source.directUrl) },
            "torbox".takeIf { TorBoxUsenetPlayback.isCached(source.directUrl) }, source.newsProvider.ifBlank { null },
            source.aggregator.ifBlank { null } ?: AddonBadges.indexer(source.indexer), AddonBadges.indexer(source.tracker)).distinct()
        else if (source.directUrl.isNotEmpty()) {
            val addon = PlaybackDebrid.addon(source)
            // AIOStreams: its logo, then where it streams from (AltMount and the viewer's news provider, or the debrid), then the indexer.
            // The AltMount and StreamNZB add-ons: their logo, the news provider, then the indexer.
            if (AddonBadges.standaloneUsenet(addon)) listOfNotNull(addon, source.newsProvider.ifBlank { null }, AddonBadges.indexer(source.indexer)).distinct()
            else if (addon == PlaybackDebrid.AIOSTREAMS) listOfNotNull(addon,
                source.servedBy?.takeIf { it == AddonBadges.ALTMOUNT },
                if (source.usenet || source.servedBy == AddonBadges.ALTMOUNT) source.newsProvider.ifBlank { null } else source.servedBy,
                AddonBadges.indexer(source.indexer)).distinct()
            // Plunder: its logo, then the scraper whose torrent it streams (Torrentio, Meteor…).
            else if (addon == AddonBadges.PLUNDER) listOfNotNull(addon, source.scraper).distinct()
            // Other add-ons: their logo (or Easynews), then the debrid service a debrid add-on named for the link.
            else listOfNotNull(PlaybackDebrid.EASYNEWS.takeIf { Easynews.isHost(source.directUrl) } ?: addon,
                source.servedBy?.takeIf { it in DebridServices.IDS }).distinct()
        }
        // Torrents: the scraper that found it (Torrentio, Comet…), then where it is cached.
        else (listOfNotNull(source.scraper) + source.cachedServices).distinct()

    /**
     * The clean badge set for a link row: quality and size, then whether it plays at once, then the rest. With [logos]
     * the row shows the logos of [cachedOn] instead, so the cached (or Easynews) badge is left out.
     */
    fun forRow(source: SourceItem, languages: SourceLanguageOrder?, runtimeMinutes: Int?, checkOnPlay: List<String>, logos: Boolean = false): List<SourceBadge> =
        from(source, languages, runtimeMinutes).toMutableList().apply {
            // Logos say where a link plays from, but not that a debrid add-on still has to download it.
            // A scraper's logo on a torrent says where it came from, not that it is cached.
            // The viewer's own indexer links keep their USENET badge beside the provider and indexer logos.
            if (!logos || cachedOn(source).isEmpty() || source.addonCached == false || UsenetLinks.isNzb(source.directUrl) ||
                source.directUrl.isEmpty() && source.cachedServices.isEmpty()) add(minOf(2, size), status(source, checkOnPlay))
            if (source.inLibrary) add(minOf(1, size), SourceBadge(L10n.tr(R.string.t_in_library, "IN LIBRARY"), SourceBadgeTone.CACHED))
        }

    /** A torrent (debrid) link whose torrent is a whole-season pack, judged by the torrent's own name. */
    internal fun isTorrentPack(source: SourceItem): Boolean {
        if (source.usenet || UsenetLinks.isNzb(source.directUrl)) return false
        if (source.infoHash.isBlank() && source.torrentName.isBlank() && source.scraper == null) return false
        val name = source.torrentName.ifBlank { source.title.lineSequence().firstOrNull().orEmpty() }
        return dev.pov.tv.data.SeasonPacks.seasons(name).isNotEmpty()
    }

    /** [runtimeMinutes] (the title's runtime, when known) adds the estimated bitrate beside the size. */
    fun from(source: SourceItem, languages: SourceLanguageOrder? = null, runtimeMinutes: Int? = null): List<SourceBadge> = buildList {
        add(SourceBadge(SourceMetadata.qualityLabel(source.qualityHeight), when (source.qualityHeight) {
            2160, 4320 -> SourceBadgeTone.UHD
            1080 -> SourceBadgeTone.FULL_HD
            720 -> SourceBadgeTone.HD
            else -> SourceBadgeTone.OTHER
        }, quality = true))
        // Related tags share one badge ("DV · HDR10+", "BLU-RAY · REMUX · HEVC"), so a row stays short.
        fun group(parts: List<String>, tone: SourceBadgeTone, mbps: Double? = null) {
            if (parts.isNotEmpty()) add(SourceBadge(parts.joinToString(" · "), tone, mbps = mbps, parts = parts))
        }
        val mbps = AutoplayLimit.mbps(source.sizeBytes, runtimeMinutes)
        if (source.seasonPack) {
            // A whole season: its size, the share per episode (what plays), then the bitrate of that share.
            add(SourceBadge(if (source.continuePack) L10n.tr(R.string.t_continue_pack_badge, "CONTINUE PACK")
                else L10n.tr(R.string.t_season_pack_badge, "SEASON PACK"), SourceBadgeTone.CACHED))
            val whole = source.packBytes?.let(SourceMetadata::sizeLabel)
            val each = if (source.packBytes != null && source.sizeBytes != null && source.sizeBytes < source.packBytes)
                L10n.tr(R.string.t_size_per_episode, "~%1\$s per episode", SourceMetadata.sizeLabel(source.sizeBytes)) else null
            group(listOfNotNull(whole, each, mbps?.let { "≈${Math.round(it)} Mbps" }), SourceBadgeTone.SIZE, mbps)
        } else {
            // A debrid torrent that holds a whole season (its own name says S01 / Season 1, not an episode): the add-on
            // already picks this episode's file in it, and the size it sends is usually that file's, so it stays as is.
            // A torrent of several episodes (S01E01-07) whose add-on sent the whole torrent's size: that size, then this
            // episode's share and its bitrate, as for a Usenet pack.
            val share = source.packBytes != null && source.sizeBytes != null && source.sizeBytes < source.packBytes
            if (share || isTorrentPack(source)) add(SourceBadge(L10n.tr(R.string.t_season_pack_badge, "SEASON PACK"), SourceBadgeTone.CACHED))
            if (share) group(listOfNotNull(SourceMetadata.sizeLabel(source.packBytes),
                L10n.tr(R.string.t_size_per_episode, "~%1\$s per episode", SourceMetadata.sizeLabel(source.sizeBytes)),
                mbps?.let { "≈${Math.round(it)} Mbps" }), SourceBadgeTone.SIZE, mbps)
            else group(listOfNotNull(SourceMetadata.sizeLabel(source.sizeBytes), mbps?.let { "≈${Math.round(it)} Mbps" }), SourceBadgeTone.SIZE, mbps)
        }
        // NZB age (Usenet links from your indexers): how long ago it was posted, as "Today", "12d", "5mo" or "2y".
        source.ageDays?.let { add(SourceBadge(SourceMetadata.ageLabel(it), SourceBadgeTone.SIZE)) }
        // Grabs (Usenet links from your indexers): how often others downloaded it, "212 GRABS" or "1.2K GRABS".
        source.grabs?.takeIf { it > 0 }?.let { add(SourceBadge(L10n.tr(R.string.t_x_grabs_badge, "%1\$s GRABS", grabsLabel(it)), SourceBadgeTone.SIZE)) }
        val metadata = "${source.title} ${source.detail}".take(4000)
        fun has(pattern: String) = dev.pov.tv.data.Patterns.of("(?i)(?<![a-z0-9])(?:$pattern)(?![a-z0-9])").containsMatchIn(metadata)
        group(buildList {
            if (has("DV|DOVI|DOLBY[ ._-]*VISION")) add("DV")
            when {
                has("HDR10\\+|HDR10PLUS") -> add("HDR10+")
                has("HDR10") -> add("HDR10")
                has("HDR") -> add("HDR")
            }
            if (has("HLG")) add("HLG")
            if (has("SDR") && isEmpty()) add("SDR")
        }, SourceBadgeTone.HDR)
        group(audio(metadata), SourceBadgeTone.AUDIO)
        // Languages: a flag and short code for each audio language the link names (your language first), then
        // "ENG SUBS" (no flag: flags are for audio only) when it has subtitles in yours. Hindi, Tamil and Telugu share a
        // flag, so the code tells them apart.
        val found = languages?.detect(source) ?: SourceLanguages.detect("${source.title} · ${source.detail}")
        val spoken = spoken(found)
            .sortedBy { if (languages != null && it == languages.audio) 0 else 1 }
        spoken.take(MAX_LANGUAGES).forEach { add(SourceBadge(languageTag(it), SourceBadgeTone.LANGUAGE)) }
        if (spoken.size > MAX_LANGUAGES) add(SourceBadge("+${spoken.size - MAX_LANGUAGES}", SourceBadgeTone.LANGUAGE))
        if (spoken.isEmpty() && found.multiAudio) add(SourceBadge(L10n.tr(R.string.t_multi_audio, "MULTI AUDIO"), SourceBadgeTone.LANGUAGE))
        if (languages != null && languages.subtitleMatch(source)) add(SourceBadge("${languageCode(languages.subtitle)} SUBS", SourceBadgeTone.LANGUAGE))
        group(buildList {
            when {
                has("WEB[ ._-]?DL") -> add("WEB-DL")
                has("WEB[ ._-]?RIP") -> add("WEBRip")
                has("BLU[ ._-]?RAY|BDRIP|BDREMUX") -> add("BLU-RAY")
            }
            if (has("(?:BD[ ._-]?)?REMUX")) add("REMUX")
            when {
                has("AV1") -> add("AV1")
                has("HEVC|[HX][ ._-]?265") -> add("HEVC")
                has("AVC|[HX][ ._-]?264") -> add("H.264")
            }
            if (has("10[ ._-]?BITS?")) add("10bit")
        }, SourceBadgeTone.SOURCE)
        releaseGroup(source)?.let { add(SourceBadge(it, SourceBadgeTone.GROUP)) }
    }

    private val SERVICES = listOf(
        "NETFLIX" to Regex("(?<![A-Za-z0-9])NF(?![A-Za-z0-9])|NETFLIX"),
        "prime video" to Regex("(?<![A-Za-z0-9])AMZN(?![A-Za-z0-9])|AMAZON"),
        "tv+" to Regex("(?<![A-Za-z0-9])ATVP(?![A-Za-z0-9])|APPLE ?TV"),
        "Disney+" to Regex("(?<![A-Za-z0-9])DSNP(?![A-Za-z0-9])|DISNEY ?PLUS"),
        "max" to Regex("(?<![A-Za-z0-9])HMAX(?![A-Za-z0-9])"),
        "hulu" to Regex("(?<![A-Za-z0-9])HULU(?![A-Za-z0-9])"),
        "Peacock" to Regex("(?<![A-Za-z0-9])PCOK(?![A-Za-z0-9])"),
        "Paramount+" to Regex("(?<![A-Za-z0-9])(?:PMTP|PARAMOUNT\\+?)(?![A-Za-z0-9])"))
    /** The streaming service a WEB release names (AMZN, NF, ATVP…), as its badge text. */
    fun streamingService(metadata: String): String? = SERVICES.firstOrNull { (_, pattern) -> pattern.containsMatchIn(metadata) }?.first
    private val FORMAT_END = Regex("(?i)\\.(mkv|mp4|avi|iso|m2ts|ts|webm|mov|wmv)$")
    /** The file format from the name's extension (MKV, MP4…), or null when the name has none. */
    fun format(source: SourceItem): String? = (listOf(source.title.lineSequence().firstOrNull().orEmpty().trim()) + source.title.lines().map(String::trim))
        .firstNotNullOfOrNull { FORMAT_END.find(it)?.groupValues?.get(1)?.uppercase() }
    private val NOT_GROUP = Regex("(?i)^(?:\\d{3,4}p|4k|uhd|hdr|x26[45]|h\\.?26[45]|hevc|web(?:-?dl)?|bluray|\\d+)$")
    /** The release group of a link's name (FLUX, NTb…), or null when it names none. */
    fun releaseGroup(source: SourceItem): String? = dev.pov.tv.data.LinkRules.releaseGroup(name(source))
        ?.trim()?.takeIf { it.length in 2..24 && !NOT_GROUP.matches(it) }

    /** Calm: the quality badge in its colour (fill, text); every other tag the same quiet grey. */
    fun calm(badge: SourceBadge): Pair<String, String>? = when (badge.tone) {
        SourceBadgeTone.UHD -> "#E8C46A" to "#1A1205"
        SourceBadgeTone.FULL_HD -> "#F2F3F5" to "#111318"
        SourceBadgeTone.HD -> "#476FA8DC" to "#A9D1F7"
        SourceBadgeTone.OTHER -> "#3DAA8CDC" to "#D2C2F0"
        SourceBadgeTone.LAST -> "#0E6B63" to "#FFFFFF"
        SourceBadgeTone.NEUTRAL, SourceBadgeTone.CACHED, SourceBadgeTone.UNCACHED -> null
        else -> "#3A3F48" to "#D5D9E0"
    }

    /** One solid colour per kind (fill, text): Last played uses its teal in every style. */
    fun solid(badge: SourceBadge): Pair<String, String>? = when (badge.tone) {
        SourceBadgeTone.UHD -> "#E8C46A" to "#1A1205"
        SourceBadgeTone.FULL_HD -> "#F2F3F5" to "#111318"
        SourceBadgeTone.HD -> "#3F78B0" to "#FFFFFF"
        SourceBadgeTone.OTHER -> "#7E68B8" to "#FFFFFF"
        SourceBadgeTone.HDR -> "#7C4DDB" to "#FFFFFF"
        SourceBadgeTone.AUDIO -> "#2E9E6A" to "#FFFFFF"
        SourceBadgeTone.SOURCE -> "#5C6577" to "#FFFFFF"
        SourceBadgeTone.SIZE -> "#4A505B" to "#E6E8EC"
        SourceBadgeTone.LANGUAGE -> "#C7772A" to "#FFFFFF"
        SourceBadgeTone.USENET -> "#138A7E" to "#FFFFFF"
        SourceBadgeTone.SERVICE -> serviceColor(badge.label) to "#FFFFFF"
        SourceBadgeTone.EDITION -> "#C2477A" to "#FFFFFF"
        SourceBadgeTone.WARN -> "#D9534F" to "#FFFFFF"
        SourceBadgeTone.GROUP -> "#3D5A80" to "#FFFFFF"
        SourceBadgeTone.FORMAT -> "#4A505B" to "#E6E8EC"
        SourceBadgeTone.SEEDERS -> "#E39B22" to "#1A1205"
        SourceBadgeTone.LAST -> "#0E6B63" to "#FFFFFF"
        SourceBadgeTone.NEUTRAL, SourceBadgeTone.CACHED, SourceBadgeTone.UNCACHED -> null
    }
    /** A streaming service's brand colour for its badge. */
    fun serviceColor(label: String) = when (label) {
        "NETFLIX" -> "#E50914"; "prime video" -> "#00A8E1"; "tv+" -> "#000000"; "Disney+" -> "#113CCF"
        "max" -> "#002BE7"; "hulu" -> "#1CA75A"; "Peacock" -> "#000000"; else -> "#0064FF"
    }

    // Audio tags may run straight into the channel count ("DDP5.1", "DD+7.1"), so only a letter ends them.
    private fun audioTag(pattern: String) = Regex("(?i)(?<![a-z0-9])(?:$pattern)(?![a-z])")
    private val AUDIO_CODECS = listOf(
        "TrueHD" to audioTag("TRUE[ ._-]?HD"),
        "DTS-HD MA" to audioTag("DTS[ ._-]?HD[ ._-]?MA"),
        "DTS:X" to audioTag("DTS[ ._:-]?X"),
        "DTS-HD" to audioTag("DTS[ ._-]?HD"),
        "DTS" to audioTag("DTS"),
        "DDP" to audioTag("DDP|DD\\+|E[ ._-]?AC[ ._-]?3|DOLBY[ ._-]?DIGITAL[ ._-]?PLUS"),
        "DD" to audioTag("DD|AC[ ._-]?3|DOLBY[ ._-]?DIGITAL"),
        "FLAC" to audioTag("FLAC"),
        "Opus" to audioTag("OPUS"),
        "AAC" to audioTag("AAC"),
    )
    // "5.1", "7.1", "2.0" (also "DDP5.1", "5 1"), never part of a longer number such as "H.265" or "1080.1".
    private val CHANNELS = Regex("(?<!\\d)(?<!\\d\\.)([257])[ .]([01])(?![\\d])")
    private val ATMOS = audioTag("ATMOS")

    /** The audio of a release: its two best codecs, the most channels named, and Atmos ("DTS-HD MA · DDP · 5.1 · Atmos"). */
    fun audio(metadata: String): List<String> {
        val codecs = AUDIO_CODECS.filter { (_, pattern) -> pattern.containsMatchIn(metadata) }.map { it.first }
            // "DTS-HD MA" also matches "DTS-HD" and "DTS"; "DDP" written "DD+" also matches "DD".
            .let { found -> found.filterNot { codec -> found.any { it != codec && it.startsWith(codec) } } }
            .let { found -> if ("DDP" in found) found - "DD" else found }
            .take(2)
        val channels = CHANNELS.findAll(metadata).map { "${it.groupValues[1]}.${it.groupValues[2]}" }.maxOrNull()
        return buildList {
            addAll(codecs)
            if (channels != null && (codecs.isNotEmpty() || channels != "2.0")) add(channels)
            if (ATMOS.containsMatchIn(metadata)) add("Atmos")
        }
    }

    private const val MAX_LANGUAGES = 3
    private val FLAGS = mapOf("en" to "GB", "pt" to "PT", "es" to "ES", "fr" to "FR", "de" to "DE", "it" to "IT", "hi" to "IN", "ur" to "PK",
        "ar" to "SA", "ru" to "RU", "ja" to "JP", "ko" to "KR", "zh" to "CN", "tr" to "TR", "pl" to "PL", "nl" to "NL", "ta" to "IN",
        "te" to "IN", "ml" to "IN", "bn" to "BD", "kn" to "IN", "mr" to "IN", "gu" to "IN", "pa" to "IN", "sv" to "SE", "da" to "DK",
        "no" to "NO", "nb" to "NO", "fi" to "FI", "el" to "GR", "he" to "IL", "th" to "TH", "vi" to "VN", "id" to "ID", "ms" to "MY",
        "uk" to "UA", "cs" to "CZ", "hu" to "HU", "ro" to "RO", "fa" to "IR", "fil" to "PH", "tl" to "PH")

    /** A language's flag, from its usual country ("en" -> GB flag), or nothing when there's no clear one. */
    fun flag(code: String): String = FLAGS[code.lowercase()]?.let { country ->
        country.map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")
    }.orEmpty()

    /** The three-letter code ("hi" -> HIN). */
    private fun languageCode(code: String): String =
        (runCatching { java.util.Locale.forLanguageTag(code).isO3Language }.getOrNull()?.takeIf { it.isNotBlank() } ?: code).uppercase()

    /** The audio languages a link's badges show. A Latino release also counts as plain Spanish for matching; here it is LAT alone, not LAT plus a Spain SPA. */
    private fun spoken(found: SourceLanguages.Detected): Set<String> =
        found.audio.let { if (SourceLanguages.LATIN_SPANISH in it) it - "es" else it }

    /** What [source] says about its audio languages ([LinkLanguage]). Slow on a TV: whole lists never on the main thread. */
    fun facts(source: SourceItem, languages: SourceLanguageOrder?): LinkLanguage.Facts =
        (languages?.detect(source) ?: SourceLanguages.detect("${source.title} · ${source.detail}")).let { LinkLanguage.Facts(spoken(it), it.multiAudio) }

    /** An audio language: its flag and code ("ENG" after the GB flag). */
    fun languageTag(code: String): String =
        // Spanish as spoken in Latin America (es-419): Mexico's flag and LAT, as release names write it, so it never
        // reads the same as Spain's SPA.
        if (code.equals(SourceLanguages.LATIN_SPANISH, true)) "${String(Character.toChars(0x1F1F2))}${String(Character.toChars(0x1F1FD))} LAT"
        else "${flag(code)} ${languageCode(code)}".trim()

    /** The flag alone, which Hindi, Tamil and Telugu share; the code for a language with no clear one. */
    fun languageFlag(code: String): String = languageTag(code).substringBefore(' ')

    /** A badge's gradient, left to right, in the Aurora (default) or Sunset set. */
    fun gradient(badge: SourceBadge, style: BadgeStyle = BadgeStyle.AURORA): Pair<String, String>? = if (style == BadgeStyle.SUNSET) sunset(badge) else when (badge.tone) {
        SourceBadgeTone.UHD -> "#FFE34D" to "#FF9F1C"
        SourceBadgeTone.FULL_HD -> "#6CF5B8" to "#18B67C"
        SourceBadgeTone.HD -> "#D7ACFF" to "#8C7BFF"
        SourceBadgeTone.OTHER -> "#BDE6FF" to "#6FA8FF"
        SourceBadgeTone.SIZE -> heat(badge.mbps) ?: ("#22E1FF" to "#9B6BFF")
        SourceBadgeTone.HDR -> "#FF4FD8" to "#B45CFF"
        SourceBadgeTone.AUDIO -> "#34E89E" to "#19C3D6"
        SourceBadgeTone.USENET -> "#5FF2E0" to "#19C3D6"
        SourceBadgeTone.LANGUAGE -> "#FFB347" to "#FF5E5E"
        SourceBadgeTone.SOURCE -> "#EEF2F8" to "#8496B3"
        SourceBadgeTone.SERVICE, SourceBadgeTone.EDITION, SourceBadgeTone.WARN, SourceBadgeTone.GROUP, SourceBadgeTone.FORMAT,
        SourceBadgeTone.SEEDERS, SourceBadgeTone.LAST -> extraGradient(badge)
        SourceBadgeTone.NEUTRAL, SourceBadgeTone.CACHED, SourceBadgeTone.UNCACHED -> null
    }
    /** The new kinds in the gradient styles: their solid colour, a touch lighter at the start. */
    private fun extraGradient(badge: SourceBadge): Pair<String, String>? = when (badge.tone) {
        SourceBadgeTone.SERVICE -> "#EEF2F8" to "#8496B3"
        SourceBadgeTone.EDITION -> "#FF9CC3" to "#C2477A"
        SourceBadgeTone.WARN -> "#FF9C99" to "#D9534F"
        SourceBadgeTone.GROUP -> "#A9C8EE" to "#3D5A80"
        SourceBadgeTone.FORMAT -> "#C9CDD6" to "#5C6577"
        SourceBadgeTone.SEEDERS -> "#FFD36B" to "#E39B22"
        SourceBadgeTone.LAST -> "#5FE3CF" to "#19B3A3"
        else -> null
    }

    private fun sunset(badge: SourceBadge): Pair<String, String>? = when (badge.tone) {
        SourceBadgeTone.UHD -> "#FFE34D" to "#FF8A3D"
        SourceBadgeTone.FULL_HD -> "#9CF2C4" to "#22A87A"
        SourceBadgeTone.HD -> "#F08BFF" to "#9B6BFF"
        SourceBadgeTone.OTHER -> "#FFD36B" to "#FF8A3D"
        SourceBadgeTone.SIZE -> heat(badge.mbps) ?: ("#FF8A3D" to "#FF3D9A")
        SourceBadgeTone.HDR -> "#FF5F9E" to "#FF9A5C"
        SourceBadgeTone.AUDIO -> "#8F6BFF" to "#FF6FB5"
        SourceBadgeTone.USENET -> "#5FF2E0" to "#3EC6FF"
        SourceBadgeTone.LANGUAGE -> "#FFD36B" to "#FF8A3D"
        SourceBadgeTone.SOURCE -> "#6C7CFF" to "#3EC6FF"
        SourceBadgeTone.SERVICE, SourceBadgeTone.EDITION, SourceBadgeTone.WARN, SourceBadgeTone.GROUP, SourceBadgeTone.FORMAT,
        SourceBadgeTone.SEEDERS, SourceBadgeTone.LAST -> extraGradient(badge)
        SourceBadgeTone.NEUTRAL, SourceBadgeTone.CACHED, SourceBadgeTone.UNCACHED -> null
    }

    /** Color by type: one flat colour per kind of badge (palette A). */
    fun flatColor(badge: SourceBadge): String? = when (badge.tone) {
        SourceBadgeTone.UHD -> "#FFE34D"
        SourceBadgeTone.FULL_HD -> "#FF8891"
        SourceBadgeTone.HD -> "#D7ACFF"
        SourceBadgeTone.OTHER -> "#BDE6FF"
        SourceBadgeTone.SIZE -> "#7FD6FF"
        SourceBadgeTone.HDR -> "#F59BFF"
        SourceBadgeTone.AUDIO -> "#5FE3CF"
        SourceBadgeTone.USENET -> "#40E0D0"
        SourceBadgeTone.LANGUAGE -> "#FFB66E"
        SourceBadgeTone.SOURCE -> "#8DB6FF"
        // Streaming services: a plain light tag like the others (brand reds and blues read loud in a row of outlines).
        SourceBadgeTone.SERVICE -> "#E6E8EC"
        SourceBadgeTone.EDITION -> "#FF9CC3"
        SourceBadgeTone.WARN -> "#FF8891"
        SourceBadgeTone.GROUP -> "#A9C8EE"
        SourceBadgeTone.FORMAT -> "#C9CDD6"
        SourceBadgeTone.SEEDERS -> "#FFB66E"
        SourceBadgeTone.LAST -> "#5FE3CF"
        SourceBadgeTone.NEUTRAL, SourceBadgeTone.CACHED, SourceBadgeTone.UNCACHED -> null
    }

    /** Size heats up with the bitrate: cool for light links, red for heavy ones; null when the bitrate is unknown. */
    fun heat(mbps: Double?): Pair<String, String>? = when (mbps) {
            null -> null
            else -> when {
                mbps <= 5 -> "#5CF0FF" to "#2E9BFF"
                mbps <= 12 -> "#22E1FF" to "#9B6BFF"
                mbps <= 22 -> "#9B6BFF" to "#FF4FD8"
                mbps <= 40 -> "#FF4FD8" to "#FF7A45"
                else -> "#FF7A45" to "#FF2E4D"
            }
    }
}

/** Wrap chips instead of clipping metadata or introducing a second remote focus target. */
internal class SourceBadgeStrip(context: Context, badges: List<SourceBadge>, style: BadgeStyle = BadgeStyle.current(context),
                                private val compact: Boolean = false, trailing: String = "",
                                /** Small logos after the badges (the add-ons that found the link). */ logos: List<Int> = emptyList()) : ViewGroup(context) {
    private fun px(value: Int) = (value * DeviceLayout.unit(resources)).roundToInt().coerceAtLeast(1)
    private val gap = px(6)
    init {
        isFocusable = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        badges.forEach { badge ->
            // Color by type: one flat colour per kind, as a thin outline on a dark tint of it, with matching text.
            val flat = if (style == BadgeStyle.COLOR_BY_TYPE) SourceBadges.flatColor(badge)?.let(Color::parseColor) else null
            val gradient = if (style == BadgeStyle.COLOR_BY_TYPE) null else SourceBadges.gradient(badge, style)
            val (ink, fill, border) = when {
                badge.tone == SourceBadgeTone.CACHED -> Triple("#8CF5B0", "#10301C", "#3E9A5E")
                badge.tone == SourceBadgeTone.UNCACHED -> Triple("#C8C8CC", "#26262A", "#5A5A60")
                flat != null -> Triple(hex(flat), hex(mix(flat, 0.13f)), hex(mix(flat, 0.55f)))
                else -> Triple("#FFFFFF", "#273442", "#66788A")
            }
            // Calm: a solid colour with its own text colour (Last played follows each style like any other badge).
            val solid = if (style == BadgeStyle.CALM) SourceBadges.calm(badge) else null
            addView(TextView(context).apply {
                text = badge.label
                setTextSize(TypedValue.COMPLEX_UNIT_PX, px(if (badge.quality) (if (compact) 14 else 16) else (if (compact) 12 else 13)).toFloat())
                typeface = Typeface.create("sans-serif", Typeface.BOLD)
                // Quality is a filled gradient with dark text; the others a gradient outline with white text.
                setTextColor(Color.parseColor(solid?.second ?: if (gradient != null && badge.quality) "#10131A" else ink))
                gravity = Gravity.CENTER
                includeFontPadding = false
                setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
                if (compact) { setPadding(px(7), px(3), px(7), px(3)); minHeight = px(24) } else { setPadding(px(8), px(4), px(8), px(4)); minHeight = px(28) }
                isFocusable = false; isClickable = false
                tag = "source-badge:${badge.label}"
                background = if (solid != null) GradientDrawable().apply {
                    setColor(Color.parseColor(solid.first)); cornerRadius = px(6).toFloat()
                    if (solid.first == "#000000") setStroke(px(1), Color.parseColor("#80FFFFFF"))
                } else if (gradient == null) GradientDrawable().apply {
                    setColor(Color.parseColor(fill)); setStroke(px(1), Color.parseColor(border)); cornerRadius = px(6).toFloat()
                } else badgeBackground(Color.parseColor(gradient.first), Color.parseColor(gradient.second), filled = badge.quality)
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        // Compact cards put the link's source ("4KHDHub · R2", the add-on) at the end of the row, in grey.
        if (trailing.isNotBlank()) addView(TextView(context).apply {
            text = trailing; setTextColor(Color.parseColor("#9AA3B2")); includeFontPadding = false
            setTextSize(TypedValue.COMPLEX_UNIT_PX, px(12).toFloat()); setSingleLine(true); ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL; minHeight = px(if (compact) 24 else 28); isFocusable = false
            tag = "source-origin"
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        logos.forEach { logo ->
            addView(android.widget.ImageView(context).apply {
                setImageResource(logo); adjustViewBounds = true; maxWidth = px(48); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                alpha = 0.85f; isFocusable = false
            }, LayoutParams(LayoutParams.WRAP_CONTENT, px(if (compact) 22 else 24)))
        }
    }
    /** [color] blended over the dark card colour: a small [share] for a tint, a larger one for the outline. */
    private fun mix(color: Int, share: Float) = Color.rgb(
        (Color.red(color) * share + 0x11 * (1 - share)).roundToInt(),
        (Color.green(color) * share + 0x14 * (1 - share)).roundToInt(),
        (Color.blue(color) * share + 0x1A * (1 - share)).roundToInt())
    private fun hex(color: Int) = String.format("#%06X", color and 0xFFFFFF)

    /** A gradient chip: filled, or a gradient outline around a dark tint of the same gradient. */
    private fun badgeBackground(start: Int, end: Int, filled: Boolean): android.graphics.drawable.Drawable {
        val radius = px(6).toFloat()
        val edge = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(start, end)).apply { cornerRadius = radius }
        if (filled) return edge
        fun tint(color: Int) = Color.rgb(
            (Color.red(color) * 0.26f + 0x11 * 0.74f).roundToInt(),
            (Color.green(color) * 0.26f + 0x14 * 0.74f).roundToInt(),
            (Color.blue(color) * 0.26f + 0x1A * 0.74f).roundToInt())
        val inside = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(tint(start), tint(end))).apply { cornerRadius = radius - 1 }
        val stroke = max(1, (1.5f * DeviceLayout.unit(resources)).roundToInt())
        return android.graphics.drawable.LayerDrawable(arrayOf(edge, inside)).apply { setLayerInset(1, stroke, stroke, stroke, stroke) }
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE / 4 else MeasureSpec.getSize(widthMeasureSpec)
        var x = 0; var y = 0; var rowHeight = 0; var widest = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            // Logos keep the height they were given (a square add-on icon would otherwise draw at its full size).
            val fixed = child.layoutParams?.height?.takeIf { it > 0 }
            child.measure(MeasureSpec.makeMeasureSpec(if (fixed != null) minOf(available, fixed * 3) else available, MeasureSpec.AT_MOST),
                if (fixed != null) MeasureSpec.makeMeasureSpec(fixed, MeasureSpec.EXACTLY) else MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && x + child.measuredWidth > available) { y += rowHeight + gap; x = 0; rowHeight = 0 }
            widest = max(widest, x + child.measuredWidth)
            x += child.measuredWidth + gap; rowHeight = max(rowHeight, child.measuredHeight)
        }
        setMeasuredDimension(resolveSize(widest, widthMeasureSpec), resolveSize(y + rowHeight, heightMeasureSpec))
    }
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        var x = 0; var y = 0; var rowHeight = 0
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (x > 0 && x + child.measuredWidth > width) { y += rowHeight + gap; x = 0; rowHeight = 0 }
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
            x += child.measuredWidth + gap; rowHeight = max(rowHeight, child.measuredHeight)
        }
    }
}
