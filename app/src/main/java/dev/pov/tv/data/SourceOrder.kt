package dev.pov.tv.data

/**
 * Search order (Settings → Sources): the kinds of link searched one after another, in the viewer's order (Usenet, then
 * debrid, then direct…). The next kind is searched only when the ones before it have nothing, or nothing at the
 * chosen quality. Off, every kind is searched at the same time.
 */
object SourceOrder {
    const val ON = "sources.order_on"
    const val ORDER = "sources.order"
    const val QUALITY = "sources.order_quality"
    /**
     * Easynews' own search, a step of its own while Easynews is connected: it needs no NZB and spends no indexer
     * searches (its links play from the web or over NNTP, as set on the Easynews page). Its links are still Usenet links everywhere else (Links to show, the header's counts).
     */
    const val EASYNEWS = "easynews"
    val DEFAULT = listOf(SourceKinds.USENET, EASYNEWS, SourceKinds.DEBRID, SourceKinds.DIRECT)

    /**
     * Until the viewer sets anything here, an older version's Usenet Fallback ("search my indexers only when the other
     * links fall short") is followed as this order, with Usenet last and its quality: the values it stands for, or none.
     */
    internal fun carriedOver(get: (String) -> String): Map<String, String> {
        if (listOf(ON, ORDER, QUALITY).any { get(it).isNotBlank() } || get(UsenetSearch.FALLBACK_ONLY) != "true") return emptyMap()
        return mapOf(ON to "true", ORDER to listOf(SourceKinds.DEBRID, SourceKinds.DIRECT, EASYNEWS, SourceKinds.USENET).joinToString(","),
            QUALITY to get(UsenetSearch.FALLBACK_QUALITY).ifBlank { "0" })
    }
    private fun value(store: SecureStore, key: String) = store.get(key).ifBlank { carriedOver { store.get(it) }[key].orEmpty() }
    /** A first change here also writes down what was carried over, so changing one part keeps the others. */
    private fun save(store: SecureStore, key: String, value: String) = store.putAll(carriedOver { store.get(it) } + (key to value))

    fun on(store: SecureStore) = value(store, ON) == "true"
    fun setOn(store: SecureStore, on: Boolean) = save(store, ON, on.toString())

    /** Every kind once, whatever was saved: unknown names are dropped, missing kinds go last (Easynews: after Usenet). */
    fun parse(saved: String): List<String> {
        if (saved.isBlank()) return DEFAULT
        val named = saved.split(',').filter { it in DEFAULT }.distinct()
        val all = (named + DEFAULT.filter { it != EASYNEWS }).distinct()
        return if (EASYNEWS in all) all else all.flatMap { if (it == SourceKinds.USENET) listOf(it, EASYNEWS) else listOf(it) }
    }
    /** The order as Settings shows it: Easynews only while it is connected. */
    fun shown(store: SecureStore) = order(store).filter { it != EASYNEWS || Easynews.active(store) }
    /** Whether [kind] is searched at all: its switch in Links to show (Easynews follows Usenet's). */
    fun searched(store: SecureStore, kind: String) = SourceKinds.enabled(store, if (kind == EASYNEWS) SourceKinds.USENET else kind)
    fun order(store: SecureStore) = parse(value(store, ORDER))
    fun setOrder(store: SecureStore, order: List<String>) = save(store, ORDER, parse(order.joinToString(",")).joinToString(","))

    /** The next kind is searched when the links so far have nothing at this height; 0 (the default): nothing at all. */
    fun quality(store: SecureStore) = value(store, QUALITY).toIntOrNull()?.takeIf { it in UsenetSearch.NEXT_TIER_CHOICES } ?: 0
    fun setQuality(store: SecureStore, quality: Int) = save(store, QUALITY, quality.toString())

    /** What a search follows: the kinds in turn, and the quality that makes the next one unnecessary. */
    class Plan(val order: List<String>, val quality: Int) {
        /** IPTV films and shows are plain web links, so they take direct links' turn (the last one when Direct is off). */
        fun turn(kind: String): Int = order.indexOf(if (kind == SourceKinds.IPTV) SourceKinds.DIRECT else kind).takeIf { it >= 0 } ?: order.lastIndex
        /**
         * When an add-on giving [kinds] is asked: with the first of them. One whose kinds aren't known yet is asked at the
         * start; its links still wait for their own kind's turn.
         */
        fun turn(kinds: Set<String>): Int = kinds.minOfOrNull(::turn) ?: 0
    }

    /** The order to follow (kinds switched off are left out), or null when every kind is searched at once. */
    fun plan(store: SecureStore): Plan? {
        if (!on(store)) return null
        val order = shown(store).filter { searched(store, it) }
        // One kind left: nothing to put in turns.
        return if (order.size < 2) null else Plan(order, quality(store))
    }

    /** The kind a well-known add-on gives, until its own answers say (see [SourceKindsStore.given]); empty when unknown. */
    fun known(address: String, name: String): Set<String> = when (AddonBadges.of(address, name)) {
        AddonBadges.PENGUPLAY, AddonBadges.CNCVERSE, AddonBadges.PLAVIO, AddonBadges.MOVIEZZ, AddonBadges.IPTV, AddonBadges.PLUNDER -> setOf(SourceKinds.DIRECT)
        AddonBadges.ALTMOUNT, AddonBadges.STREAMNZB -> setOf(SourceKinds.USENET)
        AddonBadges.TORRENTIO, AddonBadges.COMET, AddonBadges.METEOR, AddonBadges.DEBRIDIO -> setOf(SourceKinds.DEBRID)
        else -> emptySet()
    }
}
