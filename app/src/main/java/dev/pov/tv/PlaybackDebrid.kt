package dev.pov.tv

import android.view.View
import android.widget.ImageView
import android.widget.TextView
import dev.pov.tv.data.AddonBadges
import dev.pov.tv.data.DebridServices
import dev.pov.tv.data.SourceItem
import dev.pov.tv.data.Easynews

/** Explicit resolution provenance, never guessed from the account priority or filename. */
internal object PlaybackDebrid {
    const val EASYNEWS = "easynews"
    /** The player tag of the viewer's own indexer links. */
    const val USENET = "usenet"
    /** An indexer's Usenet link played from TorBox's servers (TorBox Usenet): TorBox's logo and a TORBOX USENET badge. */
    const val TORBOX_USENET = "torboxusenet"
    /** An indexer's Usenet link played from Deepbrid (NZB uploaded): Deepbrid's logo and a DEEPBRID USENET badge. */
    const val DEEPBRID_USENET = "deepbridusenet"
    /** An indexer's Usenet link played from Offcloud (NZB uploaded): Offcloud's logo and an OFFCLOUD USENET badge. */
    const val OFFCLOUD_USENET = "offcloudusenet"
    /** An indexer's Usenet link played from Premiumize (NZB uploaded): Premiumize's logo and a PREMIUMIZE USENET badge. */
    const val PREMIUMIZE_USENET = "premiumizeusenet"
    const val PENGUPLAY = AddonBadges.PENGUPLAY
    const val CNCVERSE = AddonBadges.CNCVERSE
    const val PLAVIO = AddonBadges.PLAVIO
    const val AIOSTREAMS = AddonBadges.AIOSTREAMS
    /** A torrent streamed by the app's own P2P engine (no debrid). */
    const val P2P = dev.pov.tv.data.P2p.ID
    private val ADDONS = AddonBadges.IDS
    /** The add-on badge of a direct link: from the add-on's address (see AddonBadges), else its name. */
    fun addon(source: SourceItem): String? = source.addon ?: if (source.directUrl.isNotEmpty()) AddonBadges.of("", source.provider) else null
    /** A logo id's name; unknown ids give the id itself. */
    fun describe(id: String) = label(id)
    private fun label(id: String) = when (id) { EASYNEWS -> "Easynews"; P2P -> "P2P"; dev.pov.tv.data.MediaFlowProxy.LOGO -> "MediaFlow Proxy"; PENGUPLAY -> "PenguPlay"; CNCVERSE -> "CNCVerse"; AddonBadges.IPTV -> "IPTV"; PLAVIO -> "PlavioHD"; AddonBadges.MOVIEZZ -> "Moviezz"; AIOSTREAMS -> "AIOStreams"; AddonBadges.ALTMOUNT -> "AltMount"; AddonBadges.STREAMNZB -> "StreamNZB"; AddonBadges.ZILEAN -> "Zilean"; AddonBadges.BITMAGNET -> "bitmagnet"; AddonBadges.DEBRIDIO -> "Debridio"; AddonBadges.TORRENTIO -> "Torrentio"; AddonBadges.COMET -> "Comet"; AddonBadges.METEOR -> "Meteor"; AddonBadges.STREMTHRU -> "StremThru"; AddonBadges.PLUNDER -> "Plunder"; AddonBadges.JACKETT -> "Jackett"; AddonBadges.PROWLARR_TORZNAB -> "Prowlarr";in AddonBadges.NEWS_PROVIDER_IDS -> AddonBadges.NEWS_PROVIDERS.first { it.first == id }.second
        in AddonBadges.INDEXER_NAMES -> AddonBadges.INDEXER_NAMES.getValue(id)
        // Never crash on a logo id without a name (it only feeds the spoken description).
        else -> if (id in DebridServices.IDS) DebridServices.name(id) else id }
    fun normalize(service: String?): String? = service?.takeIf { it in DebridServices.IDS }
    /** The service's logo (Easynews included), as the player badge and the source list show it. */
    fun logo(id: String) = when (id) {
        "offcloud" -> R.drawable.pov_offcloud_logo
        "torbox" -> R.drawable.pov_torbox_logo
        "deepbrid" -> R.drawable.pov_deepbrid_logo
        "realdebrid" -> R.drawable.pov_realdebrid_logo
        "alldebrid" -> R.drawable.pov_alldebrid_logo
        "premiumize" -> R.drawable.pov_premiumize_logo
        "torrin" -> R.drawable.pov_torrin_logo
        P2P -> R.drawable.pov_p2p_logo
        EASYNEWS -> R.drawable.pov_easynews_logo
        PENGUPLAY -> R.drawable.pov_penguplay_logo
        dev.pov.tv.data.MediaFlowProxy.LOGO -> R.drawable.pov_mediaflow_logo
        CNCVERSE -> R.drawable.pov_cncverse_logo
        AddonBadges.IPTV -> R.drawable.pov_iptv_logo
        PLAVIO -> R.drawable.pov_plavio_logo
        AddonBadges.MOVIEZZ -> R.drawable.pov_moviezz_logo
        AIOSTREAMS -> R.drawable.pov_aiostreams_logo
        AddonBadges.ALTMOUNT -> R.drawable.pov_altmount_logo
        AddonBadges.STREAMNZB -> R.drawable.pov_streamnzb_logo
        AddonBadges.DEBRIDIO -> R.drawable.pov_debridio_logo
        AddonBadges.TORRENTIO -> R.drawable.pov_torrentio_logo
        AddonBadges.COMET -> R.drawable.pov_comet_logo
        AddonBadges.METEOR -> R.drawable.pov_meteor_logo
        AddonBadges.STREMTHRU -> R.drawable.pov_stremthru_logo
        AddonBadges.PLUNDER -> R.drawable.pov_plunder_logo
        AddonBadges.JACKETT -> R.drawable.pov_jackett_logo
        AddonBadges.ZILEAN -> R.drawable.pov_zilean_logo
        AddonBadges.BITMAGNET -> R.drawable.pov_bitmagnet_logo
        AddonBadges.PROWLARR_TORZNAB -> R.drawable.pov_prowlarr_logo
        AddonBadges.NEWSHOSTING -> R.drawable.pov_newshosting_logo
        "eweka" -> R.drawable.pov_eweka_logo
        "giganews" -> R.drawable.pov_giganews_logo
        "usenetserver" -> R.drawable.pov_usenetserver_logo
        "frugalusenet" -> R.drawable.pov_frugalusenet_logo
        "tweaknews" -> R.drawable.pov_tweaknews_logo
        "usenetfarm" -> R.drawable.pov_usenetfarm_logo
        "newsdemon" -> R.drawable.pov_newsdemon_logo
        "pureusenet" -> R.drawable.pov_pureusenet_logo
        "vipernews" -> R.drawable.pov_vipernews_logo
        "cheapnews" -> R.drawable.pov_cheapnews_logo
        "usenetexpress" -> R.drawable.pov_usenetexpress_logo
        "newsgroupdirect" -> R.drawable.pov_newsgroupdirect_logo
        "newsgroupninja" -> R.drawable.pov_newsgroupninja_logo
        "supernews" -> R.drawable.pov_supernews_logo
        "sunnyusenet" -> R.drawable.pov_sunnyusenet_logo
        "xsnews" -> R.drawable.pov_xsnews_logo
        "thundernews" -> R.drawable.pov_thundernews_logo
        "astraweb" -> R.drawable.pov_astraweb_logo
        "fastusenet" -> R.drawable.pov_fastusenet_logo
        "usenetnow" -> R.drawable.pov_usenetnow_logo
        "usenetprime" -> R.drawable.pov_usenetprime_logo
        "easyusenet" -> R.drawable.pov_easyusenet_logo
        "bulknews" -> R.drawable.pov_bulknews_logo
        "xlned" -> R.drawable.pov_xlned_logo
        "123usenet" -> R.drawable.pov_123usenet_logo
        "hitnews" -> R.drawable.pov_hitnews_logo
        "nzbrage" -> R.drawable.pov_nzbrage_logo
        "treasuremaps" -> R.drawable.pov_treasuremaps_logo
        "nzbstars" -> R.drawable.pov_nzbstars_logo
        "nzbnoob" -> R.drawable.pov_nzbnoob_logo
        "nzblife" -> R.drawable.pov_nzblife_logo
        "gingadaddy" -> R.drawable.pov_gingadaddy_logo
        "animetosho" -> R.drawable.pov_animetosho_logo
        "prowlarr" -> R.drawable.pov_prowlarr_logo
        "nzbhydra2" -> R.drawable.pov_nzbhydra2_logo
        "nzbgeek" -> R.drawable.pov_nzbgeek_logo
        "ninjacentral" -> R.drawable.pov_ninjacentral_logo
        "miatrix" -> R.drawable.pov_miatrix_logo
        "usenetcrawler" -> R.drawable.pov_usenetcrawler_logo
        "nzbnest" -> R.drawable.pov_nzbnest_logo
        "drunkenslug" -> R.drawable.pov_drunkenslug_logo
        "nzbfinder" -> R.drawable.pov_nzbfinder_logo
        "nzbplanet" -> R.drawable.pov_nzbplanet_logo
        "dognzb" -> R.drawable.pov_dognzb_logo
        "althub" -> R.drawable.pov_althub_logo
        "abnzb" -> R.drawable.pov_abnzb_logo
        "tabularasa" -> R.drawable.pov_tabularasa_logo
        "omgwtfnzbs" -> R.drawable.pov_omgwtfnzbs_logo
        "digitalcarnage" -> R.drawable.pov_digitalcarnage_logo
        else -> R.drawable.pov_debridlink_logo
    }
    /** AllDebrid's mark is a wordmark that already spells the name. */
    private fun wordmark(id: String?) = id == "alldebrid" || id == "deepbrid"

    /**
     * [url] marks Easynews: an easynews.com address is the same test the player uses to add the Easynews login, so the
     * badge shows exactly when the video streams from Easynews.
     */
    /**
     * The add-on tag the player gets for a direct link: the add-on's id, and for AIOStreams the logos of what it streams
     * from ("aiostreams|easynews,nzbgeek": news provider or debrid, then indexer), the same logos as on its link card.
     */
    fun tag(source: SourceItem): String? {
        // The viewer's own indexer links: "usenet|newshosting,usenetcrawler" (provider, then indexer).
        if (dev.pov.tv.data.UsenetLinks.isNzb(source.directUrl)) return "$USENET|" + SourceBadges.cachedOn(source).joinToString(",")
        // A debrid add-on's link without an add-on logo: the service's logo.
        val addon = addon(source) ?: return source.servedBy?.takeIf { it in DebridServices.IDS }
        // Plunder: its logo, then the scraper's (Plunder · Torrentio).
        if (addon == AddonBadges.PLUNDER) return source.scraper?.let { "$addon|$it" } ?: addon
        // Other add-ons: their logo, then the debrid service a debrid add-on named for the link (Debridio · TorBox).
        if (!AddonBadges.usenet(addon)) return source.servedBy?.takeIf { it in DebridServices.IDS && it != addon }?.let { "$addon|$it" } ?: addon
        val more = SourceBadges.cachedOn(source).drop(1)
        return if (more.isEmpty()) addon else "$addon|${more.joinToString(",")}"
    }

    /**
     * [logos] with P2P's last when P2P is on ([p2pOn]) and the torrent would play over it: no debrid service has it
     * cached and it isn't a direct link. The link list and the player's Streams panel both use this.
     */
    fun withP2p(source: SourceItem, logos: List<Int>, p2pOn: Boolean): List<Int> =
        if (p2pOn && overP2p(source)) logos + R.drawable.pov_p2p_logo else logos

    /** A link that would stream over P2P (no cache or direct link plays it at once): it carries the P2P logo and its header filter. */
    fun overP2p(source: SourceItem): Boolean {
        val atOnce = source.addonCached != false && (source.cached || source.cachedServices.isNotEmpty() || source.directUrl.isNotEmpty())
        return !atOnce && dev.pov.tv.data.P2p.playable(source)
    }

    /**
     * A link row's logos: where it plays from (add-on, cache), then, faded, the check-on-play services that would try
     * it (Real-Debrid only for names its copyright filter takes; in full colour where it is likely cached), then
     * MediaFlow when it will stream through the proxy.
     * Returns the logos and the ones drawn faded.
     */
    fun rowLogos(source: SourceItem, checkOnPlay: List<String>, proxy: dev.pov.tv.data.MediaFlowProxy.Settings?): Pair<List<Int>, Set<Int>> =
        rowLogoKeys(source, checkOnPlay, proxy).let { (keys, faded) -> keys.map(::logo) to faded.map(::logo).toSet() }

    /** [rowLogos] as logo keys (service and add-on ids), and the keys drawn faded. */
    fun rowLogoKeys(source: SourceItem, checkOnPlay: List<String>, proxy: dev.pov.tv.data.MediaFlowProxy.Settings?): Pair<List<String>, Set<String>> {
        val base = SourceBadges.cachedOn(source)
        val torrent = source.directUrl.isEmpty() && source.infoHash.isNotBlank()
        val tryOn = if (!torrent) emptyList() else checkOnPlay.filter { it !in source.cachedServices && it !in base &&
            !(it == dev.pov.tv.data.RealDebridFilter.SERVICE && dev.pov.tv.data.RealDebridFilter.refused(source)) }
        val playOn = if (torrent) source.cachedServices.firstOrNull() ?: tryOn.firstOrNull() else null
        // A torrent no connected service would play (a name Real-Debrid refuses, nothing cached) streams nowhere: no MediaFlow logo.
        val proxied = proxy != null && !(torrent && playOn == null) && dev.pov.tv.data.MediaFlowProxy.routes(source, playOn, proxy)
        return (base + tryOn + listOfNotNull(dev.pov.tv.data.MediaFlowProxy.LOGO.takeIf { proxied })) to tryOn.filter { it !in source.likelyCached }.toSet()
    }

    /**
     * A logo where a link plays (a debrid, Easynews, P2P, MediaFlow, a news provider or AltMount), not one that found
     * it (a scraper, an add-on, an indexer): the link card puts these in its group on the right.
     */
    fun isService(key: String, source: SourceItem) = key in DebridServices.IDS || key == P2P || key == EASYNEWS ||
        key == dev.pov.tv.data.MediaFlowProxy.LOGO || key == AddonBadges.ALTMOUNT || key.isNotBlank() && key == source.newsProvider

    /** The small square mark for a service whose logo is a wide wordmark (AllDebrid, Deepbrid); others use their logo. */
    fun icon(id: String) = when (id) {
        "alldebrid" -> R.drawable.pov_alldebrid_icon
        "deepbrid" -> R.drawable.pov_deepbrid_icon
        else -> logo(id)
    }

    fun bind(root: View, service: String?, url: String = "", addon: String? = null, proxied: Boolean = false) {
        val tagged = addon?.substringBefore('|')
        val badge0 = root.findViewById<android.view.ViewGroup>(R.id.pov_debrid_badge)
        val name0 = root.findViewById<TextView>(R.id.pov_debrid_name)
        val logo0 = root.findViewById<ImageView>(R.id.pov_debrid_logo)
        val density0 = root.resources.displayMetrics.density
        // Undo the Usenet look a previous video left behind.
        logo0.visibility = View.VISIBLE; badge0.contentDescription = null
        name0.background = null; name0.setTextColor(0xFFECEFF3.toInt()); name0.setPadding(0, 0, 0, 0); name0.letterSpacing = 0f
        (name0.layoutParams as? android.view.ViewGroup.MarginLayoutParams)?.let { it.marginStart = (6 * density0).toInt(); name0.layoutParams = it }
        if (tagged == USENET) {
            // The news provider's and the indexer's logos (the USENET badge is in the media badge row).
            val logos = addon.substringAfter('|', "").split(',').filter { it.matches(Regex("[a-z]+")) }
            badge0.visibility = if (logos.isEmpty()) View.GONE else View.VISIBLE
            logo0.visibility = View.GONE; logo0.setImageResource(0)
            name0.visibility = View.GONE
            logo0.contentDescription = null
            badge0.contentDescription = "Streaming from Usenet" + if (logos.isEmpty()) "" else " with " + logos.joinToString(", ", transform = ::label)
            (badge0.childCount - 1 downTo 0).map(badge0::getChildAt).filter { it.tag == EXTRA_LOGO }.forEach(badge0::removeView)
            logos.forEach { extra ->
                badge0.addView(ImageView(root.context).apply {
                    tag = EXTRA_LOGO; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true; maxWidth = (120 * density0).toInt()
                    setImageResource(logo(extra))
                }, android.widget.LinearLayout.LayoutParams(-2, (20 * density0).toInt()).apply { leftMargin = if (badge0.childCount <= 2) 0 else (8 * density0).toInt() })
            }
            return
        }
        // Logo ids only; a tag saved by an older preview held words ("Usenet · Newshosting"), which are skipped.
        val more = addon?.substringAfter('|', "").orEmpty().split(',').filter { it.matches(Regex("[a-z]+")) }
        // A scraper's torrent played on the viewer's debrid: the scraper's logo first, then the service's (Torrentio · TorBox).
        val scraperLead = tagged?.takeIf { it in AddonBadges.SCRAPERS && normalize(service) != null }
        val id = (if (tagged == P2P) P2P else null) ?: scraperLead ?: normalize(service) ?: EASYNEWS.takeIf { Easynews.isHost(url) } ?: tagged?.takeIf { it in ADDONS || it in DebridServices.IDS }
        val badge = root.findViewById<android.view.ViewGroup>(R.id.pov_debrid_badge)
        badge.visibility = if (id == null) View.GONE else View.VISIBLE
        // AIOStreams shows only logos (its own, the news provider or debrid, the indexer), no words.
        val logosOnly = AddonBadges.usenet(id) && id == tagged
        // The tag's extra logos (news provider, indexer, or the debrid service behind an add-on's link) follow its own.
        val extras = if (id == P2P) more.filter { it != P2P }
            else if (scraperLead != null) (listOfNotNull(normalize(service)) + more).distinct().filter { it != id }
            else if (id == tagged) more.filter { it != id } else emptyList()
        val label = if (id == null) "" else label(id)
        root.findViewById<TextView>(R.id.pov_debrid_name).apply {
            // Scrapers (Debridio, Torrentio, Comet…), Plunder and IPTV: their logo alone, no name (the viewer asked for that).
            text = label; visibility = if (wordmark(id) || logosOnly || id in AddonBadges.SCRAPERS || id == AddonBadges.PLUNDER || id == AddonBadges.IPTV || id == AddonBadges.MOVIEZZ) View.GONE else View.VISIBLE
        }
        val density = root.resources.displayMetrics.density
        root.findViewById<ImageView>(R.id.pov_debrid_logo).apply {
            // Torrentio's thin ring reads small beside solid logos, so it gets a slightly larger box.
            val box = if (id == AddonBadges.TORRENTIO) 22 else 20
            layoutParams = layoutParams.apply { width = ((if (wordmark(id)) 72 else box) * density).toInt(); height = (box * density).toInt() }
            setImageResource(if (id == null) 0 else logo(id))
            contentDescription = if (id == null) null else "Streaming with " + (listOf(label) + extras.map(::label)).joinToString(", ")
        }
        // The extra logos from a previous video are replaced.
        (badge.childCount - 1 downTo 0).map(badge::getChildAt).filter { it.tag == EXTRA_LOGO }.forEach(badge::removeView)
        // Streaming through the viewer's MediaFlow Proxy: its logo after the service's.
        if (proxied) badge.visibility = View.VISIBLE
        (extras + listOfNotNull(dev.pov.tv.data.MediaFlowProxy.LOGO.takeIf { proxied })).forEach { extra ->
            badge.addView(ImageView(root.context).apply {
                tag = EXTRA_LOGO; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true; maxWidth = (120 * density).toInt()
                setImageResource(logo(extra))
            }, android.widget.LinearLayout.LayoutParams(-2, (20 * density).toInt()).apply { leftMargin = (8 * density).toInt() })
        }
    }
    private const val EXTRA_LOGO = "pov-extra-logo"

    /**
     * The debrid services a torrent link can be played on when the viewer holds OK on it (link list and the player's
     * Streams panel), as (service id, label): the services it is cached on (the preferred one first), then the connected
     * services that can only check when played. Empty for direct links.
     */
    fun choices(source: SourceItem, checkOnPlay: List<String>, p2p: Boolean = false): List<Pair<String, String>> {
        if (source.directUrl.isNotEmpty() || source.infoHash.isBlank()) return emptyList()
        val cached = source.cachedServices.distinct()
        val seeds = dev.pov.tv.data.P2p.seeders(source)?.let { " · $it seeders" }.orEmpty()
        return cached.mapIndexed { index, service -> service to "Play with ${DebridServices.name(service)}${if (index == 0) " · preferred" else ""}" } +
            checkOnPlay.filterNot { it in cached }.map { service -> service to "Try ${DebridServices.name(service)} · checks when played" } +
            listOfNotNull((P2P to "Play with P2P · from peers$seeds").takeIf { p2p && dev.pov.tv.data.P2p.playable(source) })
    }
}
