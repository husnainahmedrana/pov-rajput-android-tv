package dev.pov.tv.data

/**
 * The three kinds of links, each with one master switch (Settings → Sources): debrid (torrents played through a
 * debrid service, add-on links served by one, Torznab), Usenet (NZBs, news indexers, Easynews, add-on Usenet links)
 * and direct (add-ons that stream plain web links themselves: PenguPlay, CNCVerse…). Switching a kind off hides all
 * of its links and skips its searches, without touching the services, add-ons or indexers behind it.
 */
object SourceKinds {
    const val DEBRID = "debrid"
    const val USENET = "usenet"
    const val DIRECT = "direct"
    /**
     * The viewer's own IPTV sources' movie and show links: plain web links too, but not "direct" add-ons. They follow
     * the IPTV switch (and each IPTV source's own), so switching direct add-ons off doesn't hide a paid IPTV service.
     */
    const val IPTV = "iptv"
    /** The kinds with a switch here; IPTV's switch is its own ([IptvAccounts.OFF]). */
    val ALL = listOf(DEBRID, USENET, DIRECT)

    private fun key(kind: String) = "sources.kind_off.$kind"
    fun enabled(store: SecureStore, kind: String) = store.get(key(kind)) != "true"
    /** "On" is written out too, so a backup restored elsewhere turns the kind back on there as well. */
    fun setEnabled(store: SecureStore, kind: String, on: Boolean) {
        require(kind in ALL)
        store.put(key(kind), if (on) "false" else "true")
    }

    /**
     * The kinds of link an add-on gave for one title/episode in its last answer with links are remembered per
     * add-on and title, never per add-on alone, so one title's answer must not skip the add-on on a new title:
     * an add-on's kinds vary by title — Usenet-only for one, debrid or direct for the next. That memory lives in
     * [SourceKindsStore] (its own capped plain file), not in the encrypted account store. Lets a search skip an
     * add-on on the same title whose kinds are all switched off without asking it; it is asked again (and learnt
     * anew) once a kind is back on.
     */
    /** Legacy encrypted-store prefix of the old per-add-on memory; its orphaned keys are dropped as each add-on answers. Never backed up. */
    const val SEEN = "sources.kinds_seen."

    /** Which kind [item] is. Usenet is checked first: an AIOStreams Usenet link can also name the debrid serving it. */
    fun of(item: SourceItem): String = when {
        item.usenet || UsenetLinks.isNzb(item.directUrl) || item.newsProvider.isNotBlank() || item.indexer.isNotBlank() ||
            Easynews.isHost(item.directUrl) -> USENET
        item.infoHash.isNotBlank() || item.servedBy != null || item.addonCached != null || item.downloadService != null ||
            item.cachedServices.isNotEmpty() -> DEBRID
        item.providerId.startsWith("iptv-") || Iptv.isIptvLink(item.directUrl) -> IPTV
        else -> DIRECT
    }
}
