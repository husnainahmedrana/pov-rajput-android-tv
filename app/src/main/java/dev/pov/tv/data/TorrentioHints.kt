package dev.pov.tv.data

import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import org.json.JSONObject

/**
 * "Likely cached links first" (asked when Torrentio is added, and under Manage on it; off by default): Real-Debrid, AllDebrid and Debrid-Link
 * can't say in advance what they have cached, but Torrentio marks it from its own records ("[RD+]", "[DL+]") when it is
 * asked with the viewer's key. Only those marks are used, to list and try the likely cached torrents first; the torrent
 * is still checked and played through the app's own connection. It sends the key to Torrentio, hence the switch. Asked
 * at the address of the viewer's own Torrentio add-on, with its settings: without that add-on nothing is asked.
 */
internal object TorrentioHints {
    const val ON = "sources.torrentio_hints"
    /** The services without a cache check that Torrentio knows, under the same names there (not Deepbrid). */
    val SERVICES = setOf("realdebrid", "alldebrid", "debridlink")
    /** The last answers of a search wait this long after its start for the marks, never longer. */
    const val WAIT_MS = 4_000L
    /** Debrid settings in a Torrentio address ("…|realdebrid=KEY|debridoptions=…"): left out, ours takes their place. */
    private val DEBRID_SETTINGS = setOf("realdebrid", "premiumize", "alldebrid", "debridlink", "easydebrid", "offcloud", "torbox", "putio", "debridoptions")
    private const val KEPT_MS = 10 * 60_000L
    /** ".../resolve/debridlink/<key>/<info hash>/<file>...": the hash right after the key. */
    private val HASH = Regex("/resolve/[a-z]+/[^/]+/([0-9a-fA-F]{40})/")
    private val kept = ConcurrentHashMap<String, Pair<Long, Set<String>>>()

    fun enabled(store: SecureStore) = store.get(ON) == "true"
    fun setEnabled(store: SecureStore, on: Boolean) = store.put(ON, on.toString())
    /** The connected services the marks would help with. */
    fun services(store: SecureStore) = DebridServices.connected(store).filter { it in SERVICES }

    /** Judged by the web address alone, never by the name the viewer gave it: the key is sent there. */
    fun isTorrentio(provider: SourceProvider) = AddonBadges.of(provider.address) == AddonBadges.TORRENTIO
    /** The debrid services a Torrentio holds a key for itself: its links already come marked for those. */
    fun held(address: String): Set<String> = settings(address).map { it.substringBefore('=') }.filter { it in DEBRID_SETTINGS - "debridoptions" }.toSet()
    /** Whether to ask as this add-on is added: Torrentio, with a connected service it holds no key for. */
    fun worthAsking(store: SecureStore, provider: SourceProvider) = isTorrentio(provider) && (services(store) - held(provider.address)).isNotEmpty()

    private fun settings(address: String): List<String> = address.trimEnd('/').substringAfterLast('/').takeIf { '=' in it }
        ?.split(Regex("\\||%7C", RegexOption.IGNORE_CASE)).orEmpty().filter { '=' in it }

    /** The viewer's Torrentio with the same settings (providers, filters, sorting), holding only [service]'s key. */
    internal fun address(torrentio: String, service: String, key: String): String {
        val clean = torrentio.trimEnd('/')
        val base = if ('=' in clean.substringAfterLast('/')) clean.substringBeforeLast('/')
            else Regex("^https?://[^/]+", RegexOption.IGNORE_CASE).find(clean)?.value ?: clean
        val kept = settings(clean).filterNot { it.substringBefore('=') in DEBRID_SETTINGS }
        return "$base/" + (kept + "$service=${URLEncoder.encode(key, "UTF-8")}").joinToString("%7C")
    }

    /** Asks for each of [services] it can help with, side by side; an answer that fails is just empty. */
    fun ask(store: SecureStore, identity: PlaybackIdentity, services: List<String>): Map<String, Future<Set<String>>> {
        if (!enabled(store) || !identity.imdbId.matches(Regex("tt[0-9]+"))) return emptyMap()
        val torrentio = runCatching { SourceProviders(store).load() }.getOrDefault(emptyList()).firstOrNull { it.enabled && isTorrentio(it) }?.address ?: return emptyMap()
        return services.filter { it in SERVICES }.associateWith { service ->
            val key = store.get(DebridServices.credential(service))
            FutureTask { runCatching { marked(torrentio, service, key, identity) { Net.json(it) } }.getOrDefault(emptySet()) }
                .also { task -> Thread(task, "torrentio-hints").apply { isDaemon = true }.start() }
        }
    }

    internal fun marked(torrentio: String, service: String, key: String, identity: PlaybackIdentity, now: Long = System.currentTimeMillis(), json: (String) -> JSONObject): Set<String> {
        if (key.isBlank()) return emptySet()
        val id = if (identity.type == "series") "${identity.imdbId}:${identity.season}:${identity.episode}" else identity.imdbId
        val memory = "$service|${key.hashCode()}|${torrentio.hashCode()}|$id"
        kept[memory]?.let { (at, hashes) -> if (now - at < KEPT_MS) return hashes }
        val hashes = parse(service, json("${address(torrentio, service, key)}/stream/${identity.type}/$id.json"))
        if (kept.size > 60) kept.clear()
        kept[memory] = now to hashes
        return hashes
    }

    /** The torrents marked cached on [service]; "[DL download]" says nothing is known, so those are left out. */
    internal fun parse(service: String, payload: JSONObject): Set<String> {
        val streams = payload.optJSONArray("streams") ?: return emptySet()
        return (0 until streams.length()).mapNotNull { streams.optJSONObject(it) }
            .filter { AddonDebridTag.of(it.optString("name")) == AddonDebridTag.Tag(service, true) }
            .mapNotNull { HASH.find(it.optString("url"))?.groupValues?.get(1)?.lowercase(Locale.ROOT) }.toSet()
    }
}
