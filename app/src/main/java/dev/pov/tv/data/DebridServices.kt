package dev.pov.tv.data

/** Connected accounts all participate in cache searches; order chooses the preferred resolver. */
object DebridServices {
    val IDS = listOf("offcloud", "torbox") + LinkDebrids.IDS
    fun name(id: String): String = when (id) {
        "offcloud" -> "Offcloud"
        "torbox" -> "TorBox"
        "realdebrid" -> "Real-Debrid"
        "alldebrid" -> "AllDebrid"
        "premiumize" -> "Premiumize"
        "debridlink" -> "Debrid-Link"
        "deepbrid" -> "Deepbrid"
        "torrin" -> "Torrin"
        else -> error("Unknown debrid service.")
    }
    fun credential(id: String) = when (id) { "offcloud" -> "offcloud.key"; "torbox" -> "torbox.token"; else -> "$id.key" }
    /** Only these keep a browsable cloud library and can start a download for an uncached link. */
    val TRANSFERS = setOf("offcloud", "torbox")
    /** Services whose cloud files the Library page can browse (Premiumize: browse and play only, no downloads started). */
    val LIBRARIES = TRANSFERS + "premiumize"

    internal fun parsePriority(value: String, legacy: String, available: List<String> = IDS): List<String> {
        val saved = value.split(',').map { it.trim() }.filter { it in available }.distinct()
        val first = saved.ifEmpty { listOf(if (legacy in available) legacy else if ("torbox" in available) "torbox" else available.first()) }
        return first + available.filter { it !in first }
    }
    fun priority(store: SecureStore) = parsePriority(store.get("playback.priority"), store.get("playback.service"))
    /** Accounts with a saved key, whether switched on or off. */
    fun linked(store: SecureStore) = priority(store).filter { store.has(credential(it)) }
    /** Linked accounts that are switched on: only these are checked for cached copies and used to play. */
    fun connected(store: SecureStore) = linked(store).filter { enabled(store, it) }
    fun enabled(store: SecureStore, id: String) = store.get(offKey(id)) != "true"
    /**
     * Switching a service off keeps its key, so turning it back on needs no new sign-in. "On" is written out too (not
     * just the off flag removed): a backup restored on another device then turns the service back on there as well.
     */
    fun setEnabled(store: SecureStore, id: String, on: Boolean) {
        require(id in IDS)
        store.put(offKey(id), if (on) "false" else "true")
    }
    private fun offKey(id: String) = "debrid.off.$id"
    /** Saves a complete permutation, retaining ranks when accounts disconnect. */
    fun setPriority(store: SecureStore, order: List<String>) {
        require(order.size == IDS.size && order.toSet() == IDS.toSet())
        store.putAll(mapOf("playback.priority" to order.joinToString(","), "playback.service" to order.first()))
    }
    internal fun moved(order: List<String>, index: Int, offset: Int): List<String> {
        require(index in order.indices && offset in listOf(-1, 1))
        val destination = index + offset
        if (destination !in order.indices) return order.toList()
        return order.toMutableList().apply { add(destination, removeAt(index)) }
    }
    /**
     * Where a link reported cached on [cachedOn] is tried, in [services] order: the check-on-play services (Real-Debrid
     * and the like, which can't say in advance) ranked above the first service that has it get one try first, so the
     * priority list holds for them too; the cached services follow. [skip] leaves out a check-on-play service (a name
     * Real-Debrid refuses). Nothing cached: empty, as those links go through the check-on-play search instead.
     */
    internal fun playOrder(services: List<String>, cachedOn: Collection<String>, skip: (String) -> Boolean = { false }): List<String> {
        val firstCached = services.indexOfFirst { it in cachedOn }
        if (firstCached < 0) return emptyList()
        return services.filterIndexed { index, id -> id in cachedOn || (index < firstCached && id in LinkDebrids.CHECK_ON_PLAY && !skip(id)) }
    }
    fun move(store: SecureStore, index: Int, offset: Int) = setPriority(store, moved(priority(store), index, offset))
    fun prefer(store: SecureStore, first: String) {
        require(first in IDS)
        setPriority(store, listOf(first) + priority(store).filter { it != first })
    }
}
