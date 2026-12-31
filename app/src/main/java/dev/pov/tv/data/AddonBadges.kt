package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.util.Locale

/**
 * Add-ons with their own logo (PenguPlay, CNCVerse, PlavioHD, Debridio…). They are known by the add-on's address, which stays the same
 * however the viewer names the add-on; the name is only a fallback, e.g. for a self-hosted copy.
 */
object AddonBadges {
    const val PENGUPLAY = "penguplay"
    const val CNCVERSE = "cncverse"
    const val PLAVIO = "plavio"
    /** Moviezz: movies, anime and live TV as web links (moviezz.pxxl.pro). */
    const val MOVIEZZ = "moviezz"
    /**
     * Links from the viewer's own IPTV sources (the in-app add-on at iptv.nabrio.invalid): a generic IPTV logo on the
     * link list, in its count bar and in the player's logo corner (beside its IPTV badge, as Usenet links do).
     */
    const val IPTV = "iptv"
    const val AIOSTREAMS = "aiostreams"
    /** AltMount: the self-hosted Usenet streamer, as its own Stremio add-on ("AltMount Usenet") or behind AIOStreams. */
    const val ALTMOUNT = "altmount"
    /** StreamNZB: the self-hosted Usenet streaming add-on ("StreamNZB · …", manifest id community.streamnzb). */
    const val STREAMNZB = "streamnzb"
    /** Debridio: the paid scraper add-on (debridio.com), set up there with the viewer's debrid service and key. */
    const val DEBRIDIO = "debridio"
    /** Debrid scrapers whose links come ready-made when the viewer set them up with a debrid key. */
    const val TORRENTIO = "torrentio"
    const val COMET = "comet"
    const val METEOR = "meteor"
    const val STREMTHRU = "stremthru"
    /**
     * Plunder: the viewer's own server that streams the torrents of their scraper add-ons (Torrentio, Meteor…) as plain
     * web links. Its links show its logo, then the scraper's.
     */
    const val PLUNDER = "plunder"
    /** Torznab results from the viewer's Jackett, and from one of their Prowlarr's torrent indexers. */
    const val JACKETT = "jackett"
    const val PROWLARR_TORZNAB = "prowlarrtz"
    /** Torrent indexes people run themselves (Zilean, bitmagnet), added as Torznab indexers. */
    const val ZILEAN = "zilean"
    const val BITMAGNET = "bitmagnet"
    /** Indexer logo ids of the Usenet aggregators, beside the logo of the indexer a result came from. */
    const val NZBHYDRA2 = "nzbhydra2"
    const val PROWLARR_INDEXER = "prowlarr"
    val IDS = setOf(PENGUPLAY, CNCVERSE, PLAVIO, MOVIEZZ, IPTV, AIOSTREAMS, ALTMOUNT, STREAMNZB, DEBRIDIO, TORRENTIO, COMET, METEOR, STREMTHRU, PLUNDER)
    /**
     * Torrent scrapers: their logo goes on their own links only (never in the link list's header), on ready-made debrid
     * links and on plain torrents the viewer's own debrid plays alike, and in the player before the debrid service's logo.
     */
    val SCRAPERS = setOf(DEBRIDIO, TORRENTIO, COMET, METEOR, STREMTHRU, JACKETT, PROWLARR_TORZNAB, ZILEAN, BITMAGNET)
    /** Usenet add-ons on their own (not behind AIOStreams): their logo, the news provider, then the indexer. */
    fun standaloneUsenet(addon: String?) = addon == ALTMOUNT || addon == STREAMNZB
    /** Usenet add-ons whose links show their logo, the news provider and the indexer. */
    fun usenet(addon: String?) = addon == AIOSTREAMS || standaloneUsenet(addon)

    /** Usenet logos for AIOStreams links: news providers and indexers. */
    const val NEWSHOSTING = "newshosting"
    /** News providers the viewer can pick per add-on (id to name); blank shows no news-provider logo. */
    val NEWS_PROVIDERS get() = listOf("" to L10n.tr(R.string.t_not_set, "Not set"), "easynews" to "Easynews", "newshosting" to "Newshosting", "eweka" to "Eweka", "giganews" to "Giganews", "usenetserver" to "UsenetServer", "frugalusenet" to "Frugal Usenet", "tweaknews" to "Tweaknews", "usenetfarm" to "Usenet.Farm", "newsdemon" to "NewsDemon", "pureusenet" to "Pure Usenet", "vipernews" to "ViperNews", "cheapnews" to "Cheapnews",
        "usenetexpress" to "UsenetExpress", "newsgroupdirect" to "NewsgroupDirect", "newsgroupninja" to "Newsgroup Ninja", "supernews" to "Supernews", "sunnyusenet" to "Sunny Usenet", "xsnews" to "XS News", "thundernews" to "ThunderNews", "astraweb" to "Astraweb", "fastusenet" to "Fast Usenet", "usenetnow" to "UsenetNow", "usenetprime" to "UsenetPrime", "easyusenet" to "Easy Usenet", "bulknews" to "Bulknews", "xlned" to "XLned", "123usenet" to "123 Usenet", "hitnews" to "Hitnews", "premiumize" to "Premiumize")
    val NEWS_PROVIDER_IDS = NEWS_PROVIDERS.map { it.first }.filter(String::isNotEmpty).toSet()
    private val INDEXERS = listOf("prowlarr" to "prowlarr", "hydra" to "nzbhydra2", "geek" to "nzbgeek", "ninja" to "ninjacentral", "miatrix" to "miatrix",
        "crawler" to "usenetcrawler", "nest" to "nzbnest", "easynews" to "easynews", "slug" to "drunkenslug", "finder" to "nzbfinder",
        "planet" to "nzbplanet", "dog" to "dognzb", "althub" to "althub", "abnzb" to "abnzb", "tabula" to "tabularasa",
        "omgwtf" to "omgwtfnzbs", "carnage" to "digitalcarnage", "nzbrage" to "nzbrage",
        "treasure" to "treasuremaps", "scenenzb" to "treasuremaps", "nzbstars" to "nzbstars", "noob" to "nzbnoob", "nzb.life" to "nzblife", "nzblife" to "nzblife",
        "nzb.su" to "nzblife", "gingadaddy" to "gingadaddy", "tosho" to "animetosho")
    val INDEXER_LOGOS = INDEXERS.map { it.second }.toSet()
    /** Indexer logo ids to their names, for the player badge's spoken description. */
    val INDEXER_NAMES = mapOf("prowlarr" to "Prowlarr", "nzbhydra2" to "NZBHydra2", "nzbgeek" to "NZBgeek", "ninjacentral" to "NinjaCentral", "miatrix" to "Miatrix", "usenetcrawler" to "Usenet-Crawler",
        "nzbnest" to "NzbNest", "drunkenslug" to "DrunkenSlug", "nzbfinder" to "NZBFinder", "nzbplanet" to "NZBPlanet", "dognzb" to "DOGnzb",
        "althub" to "altHUB", "abnzb" to "abNZB", "tabularasa" to "Tabula Rasa", "omgwtfnzbs" to "omgwtfnzbs", "digitalcarnage" to "Digital Carnage", "nzbrage" to "NZBRage",
        "treasuremaps" to "Treasure Maps", "nzbstars" to "NZBStars", "nzbnoob" to "NzbNoob", "nzblife" to "Nzb.life", "gingadaddy" to "GingaDADDY", "animetosho" to "AnimeTosho")
    /** An indexer's logo id from its name ("NZBgeek", "NzbNest", "Usenet-Crawler"…), when we have one. */
    /** The news provider (for its logo) that a provider's name or server address belongs to: "My Newshosting", "news.tweaknews.eu". */
    /** The one mentioned first wins: "Tweaknews (Newshosting deal)" is Tweaknews. */
    fun newsProvider(text: String): String? = text.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }.let { plain ->
        NEWS_PROVIDER_IDS.mapNotNull { id -> plain.indexOf(id).takeIf { it >= 0 }?.let { id to it } }.minByOrNull { it.second }?.first }
    /** A provider's logo: its name decides first (Tweaknews on a newshosting.com server is Tweaknews), then its server. */
    fun newsProvider(name: String, host: String): String? =
        if (host.endsWith("torbox.app", ignoreCase = true)) "torbox" else newsProvider(name) ?: newsProvider(host)

    fun indexer(name: String): String? = name.lowercase(Locale.ROOT).let { lower -> INDEXERS.firstOrNull { it.first in lower }?.second }

    private val HOSTS = mapOf("pengu.uk" to PENGUPLAY, "cncverse.dpdns.org" to CNCVERSE, "plavio.site" to PLAVIO, "moviezz.pxxl.pro" to MOVIEZZ, "debridio.com" to DEBRIDIO, "torrentio.strem.fun" to TORRENTIO,
        "meteorfortheweebs.midnightignite.me" to METEOR, "stremthrufortheweebs.midnightignite.me" to STREMTHRU, "cometfortheweebs.midnightignite.me" to COMET)
    /** Self-hosted and public copies named after the add-on: comet.elfhosted.com, stremthru.example.org… */
    private val HOST_LABELS = listOf("stremthru" to STREMTHRU, "comet" to COMET, "torrentio" to TORRENTIO, "meteor" to METEOR, "plunder" to PLUNDER, "zilean" to ZILEAN, "bitmagnet" to BITMAGNET)

    private val HOST = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://(?:[^/?#@]*@)?([^/?#:|]+)")

    fun of(address: String, name: String = ""): String? {
        // Not java.net.URI: add-on addresses often hold characters it rejects (Torrentio's "torbox=…|qualityfilter=…").
        val host = HOST.find(address.trim())?.groupValues?.get(1)?.lowercase(Locale.ROOT).orEmpty()
        HOSTS.entries.firstOrNull { (domain, _) -> host == domain || host.endsWith(".$domain") }?.let { return it.value }
        host.split('.').dropLast(1).firstNotNullOfOrNull { label -> HOST_LABELS.firstOrNull { label == it.first || label.startsWith(it.first + "-") }?.second }?.let { return it }
        if (host == IptvAccounts.HOST) return IPTV
        return when {
            name.startsWith("IPTV · ") -> IPTV
            name.contains("pengu", ignoreCase = true) -> PENGUPLAY
            name.contains("cncverse", ignoreCase = true) -> CNCVERSE
            name.contains("plavio", ignoreCase = true) -> PLAVIO
            name.contains("moviezz", ignoreCase = true) -> MOVIEZZ
            name.contains("aiostreams", ignoreCase = true) -> AIOSTREAMS
            name.contains("altmount", ignoreCase = true) -> ALTMOUNT
            name.contains("streamnzb", ignoreCase = true) -> STREAMNZB
            name.contains("debridio", ignoreCase = true) -> DEBRIDIO
            Patterns.of("(?i)(?<![a-z])plunder(?![a-z])").containsMatchIn(name) -> PLUNDER
            name.contains("torrentio", ignoreCase = true) -> TORRENTIO
            name.contains("stremthru", ignoreCase = true) -> STREMTHRU
            Patterns.of("(?i)(?<![a-z])comet(?![a-z])").containsMatchIn(name) -> COMET
            Patterns.of("(?i)(?<![a-z])meteor(?![a-z])").containsMatchIn(name) -> METEOR
            name.contains("zilean", ignoreCase = true) -> ZILEAN
            name.contains("bitmagnet", ignoreCase = true) -> BITMAGNET
            else -> null
        }
    }
}
