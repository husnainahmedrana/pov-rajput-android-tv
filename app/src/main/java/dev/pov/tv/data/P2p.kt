package dev.pov.tv.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.Writer
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

/**
 * P2P streaming (preview): torrents play straight from other peers through the app's own engine, with no debrid
 * service. Off by default; turning it on takes a warning and a typed phrase (peers see the device's IP address).
 */
/** A torrent info hash, lower case. */
private val HASH = Regex("[a-f0-9]{40}")

object P2p {
    /** The "service" id P2P plays under (hold-OK menu, player badge, logo). */
    const val ID = "p2p"
    /** What the viewer types to turn P2P on. */
    const val PHRASE = "I UNDERSTAND"
    private const val ON = "p2p.enabled"
    private const val CACHE = "p2p.cache_mb"
    private const val LIVE = "p2p.live_seeders"
    /** Disk the engine may use for pieces; played pieces are dropped first once it's full. */
    val CACHE_CHOICES = listOf(256, 512, 1024, 2048)
    const val DEFAULT_CACHE_MB = 512

    fun enabled(store: SecureStore) = store.get(ON) == "true"
    fun setEnabled(store: SecureStore, on: Boolean) = store.put(ON, if (on) "true" else "false")
    fun cacheMb(store: SecureStore) = store.get(CACHE).toIntOrNull()?.takeIf { it in CACHE_CHOICES } ?: DEFAULT_CACHE_MB
    fun setCacheMb(store: SecureStore, mb: Int) { require(mb in CACHE_CHOICES); store.put(CACHE, mb.toString()) }
    /** Ask trackers for current seeder counts while the link list is open (on unless turned off). */
    fun liveSeeders(store: SecureStore) = store.get(LIVE) != "false"
    fun setLiveSeeders(store: SecureStore, on: Boolean) = store.put(LIVE, if (on) "true" else "false")

    /** A link's seeders: the trackers' live count when known, else the add-on's or indexer's number. */
    fun seeders(source: SourceItem): Int? = LiveSeeders.count(source.infoHash) ?: source.seeders

    /** A torrent link P2P can play: a public torrent (private trackers need their .torrent and passkey). */
    fun playable(source: SourceItem) = source.directUrl.isEmpty() && HASH.matches(source.infoHash.lowercase(Locale.ROOT)) &&
        !TorrentFiles.isPrivate(source.infoHash)

    /**
     * P2P order for the link list: links that play at once (cached, direct) keep their order and come first; then the
     * torrents that would stream over P2P, most seeders first (unknown counts last). Used only while P2P is on.
     */
    fun bySeeders(items: List<SourceItem>, playsAtOnce: (SourceItem) -> Boolean, inLanguage: ((SourceItem) -> Boolean)? = null): List<SourceItem> {
        val (ready, torrents) = items.partition { playsAtOnce(it) || !playable(it) }
        return ready + seederOrder(torrents, ::seeders, inLanguage)
    }

    /** Enough seeders for a torrent to start streaming in seconds rather than minutes. */
    const val ENOUGH_SEEDERS = 5

    /**
     * Most seeders first. With language sorting on ([inLanguage] given): links in the viewer's audio language with
     * [ENOUGH_SEEDERS] or more lead, then other languages with enough, then those with too few or an unknown count
     * (the viewer's language first) — a link in the right language that would barely start never tops a healthy one.
     */
    internal fun seederOrder(items: List<SourceItem>, seedersOf: (SourceItem) -> Int?, inLanguage: ((SourceItem) -> Boolean)?): List<SourceItem> {
        // Each link's count and language looked up once, not at every comparison of the sort.
        val counts = items.map { seedersOf(it) ?: -1 }
        if (inLanguage == null) return items.indices.sortedByDescending { counts[it] }.map(items::get)
        val groups = items.mapIndexed { index, source ->
            val enough = counts[index] >= ENOUGH_SEEDERS
            val own = inLanguage(source)
            when { enough && own -> 0; enough -> 1; own -> 2; else -> 3 }
        }
        return items.indices.sortedWith(compareBy<Int> { groups[it] }.thenByDescending { counts[it] }).map(items::get)
    }

    /**
     * Plunder's links (torrents its server streams from the swarm) go by seeders, most first (unknown counts last),
     * within the places they already hold: the viewer's other links stay where their sorting put them.
     */
    fun plunderBySeeders(items: List<SourceItem>, inLanguage: ((SourceItem) -> Boolean)? = null): List<SourceItem> {
        val plunder = items.filter { it.addon == AddonBadges.PLUNDER }
        if (plunder.size < 2) return items
        val bySeeders = seederOrder(plunder, { it.seeders }, inLanguage).iterator()
        return items.map { if (it.addon == AddonBadges.PLUNDER) bySeeders.next() else it }
    }
}

/**
 * Live seeder counts from trackers, asked by the P2P engine in the background while the link list is open. A count
 * is kept for an hour; a torrent no tracker reported (or reported 0, which trackers say for torrents they don't know)
 * keeps the add-on's number and is asked again after ten minutes.
 */
object LiveSeeders {
    private const val COUNTED_MS = 60 * 60_000L
    private const val UNANSWERED_MS = 10 * 60_000L
    private class Entry(val count: Int?, val at: Long)
    private val counts = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    private val asking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun count(hash: String): Int? {
        val entry = counts[hash.lowercase(Locale.ROOT)] ?: return null
        return entry.count?.takeIf { System.currentTimeMillis() - entry.at < COUNTED_MS }
    }

    private fun fresh(hash: String): Boolean {
        val entry = counts[hash] ?: return false
        return System.currentTimeMillis() - entry.at < (if (entry.count != null) COUNTED_MS else UNANSWERED_MS)
    }

    /**
     * Asks the trackers about the torrents in [sources] that have no fresh count yet, on a background thread; [done]
     * runs there with whether any count changed.
     */
    fun lookUp(sources: List<SourceItem>, cacheMb: Int, done: (Boolean) -> Unit) {
        val wanted = sources.map { it.infoHash.lowercase(Locale.ROOT) }.distinct()
            .filter { HASH.matches(it) && !fresh(it) && asking.add(it) }
        if (wanted.isEmpty()) return
        val trackers = sources.flatMap { it.trackers }.distinct().take(30)
        Thread({
            var changed = false
            try {
                val answer = P2pEngine.scrape(wanted, trackers, cacheMb)
                val now = System.currentTimeMillis()
                for (hash in wanted) {
                    val count = answer[hash]?.takeIf { it > 0 }
                    if (count != null && count != counts[hash]?.count) changed = true
                    counts[hash] = Entry(count, now)
                }
            } catch (error: Exception) {
                android.util.Log.w("NabrioP2P", "seeder counts: ${error.message}")
            } finally { asking.removeAll(wanted.toSet()) }
            done(changed)
        }, "p2p-seeders").apply { isDaemon = true }.start()
    }
}

/** Seeder counts and trackers from add-on links. */
internal object Seeders {
    // Torrentio, MediaFusion, Comet and others: "👤 123"; some write "Seeders: 123" or "Seeds 123".
    private val PERSON = Regex("👤\\s*([0-9][0-9,.]*)")
    private val WORD = Regex("(?i)(?<![a-z])seed(?:er)?s?\\s*[:=]?\\s*([0-9][0-9,.]*)")

    fun parse(text: String): Int? {
        val raw = (PERSON.find(text) ?: WORD.find(text))?.groupValues?.get(1) ?: return null
        return raw.replace(",", "").replace(".", "").toIntOrNull()?.takeIf { it in 0..10_000_000 }
    }

    /** Stremio `sources`: "tracker:udp://…" entries (the "dht:" ones are implied). */
    fun trackers(stream: JSONObject): List<String> {
        val list = stream.optJSONArray("sources") ?: return emptyList()
        return (0 until minOf(list.length(), 60)).mapNotNull { list.optString(it).takeIf { s -> s.startsWith("tracker:") }?.removePrefix("tracker:") }
            .filter { it.startsWith("udp://") || it.startsWith("http://") || it.startsWith("https://") }
    }
}

/**
 * The P2P engine: a Go program shipped as `libnabriop2p.so` in the app's native libraries, started on first use. It
 * serves the playing file over HTTP on 127.0.0.1 with a random token, keeps at most the chosen cache on disk, drops
 * torrents a few minutes after the last read (no seeding after watching), and exits when the app's process ends
 * (its stdin closes).
 */
object P2pEngine {
    private const val TAG = "NabrioP2P"
    @Volatile private var app: Context? = null
    private var process: Process? = null
    private var stdin: Writer? = null
    private var base: String? = null
    private var token: String = ""
    private var runningCacheMb = 0
    private var runningVpn = ""
    /** Whether the running engine goes through the viewer's VPN (the player's "VPN" badge). */
    @Volatile var throughVpn = false; private set
    /** What playing says when the VPN for P2P doesn't connect (the engine refuses to go without it). */
    const val VPN_DOWN = "Your VPN for P2P isn't connecting, so P2P stays off. Check it in Settings → Sources → P2P streaming."

    fun init(context: Context) { if (app == null) app = context.applicationContext }

    /** Whether this build carries the engine (its native library is installed). */
    fun available(): Boolean = app?.let { File(it.applicationInfo.nativeLibraryDir, "libnabriop2p.so").exists() } == true

    @Synchronized private fun ensure(cacheMb: Int): String {
        val running = process
        val context = checkNotNull(app) { "P2P engine not ready." }
        val vpn = P2pVpn.engineLine(SecureStore(context))
        if (running != null && running.isAlive && base != null && runningCacheMb == cacheMb && runningVpn == vpn) return base!!
        stop()
        val exe = File(context.applicationInfo.nativeLibraryDir, "libnabriop2p.so")
        check(exe.exists()) { "This build has no P2P engine." }
        token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val builder = ProcessBuilder(exe.absolutePath)
        builder.environment().apply {
            put("P2P_DIR", File(context.cacheDir, "p2p").absolutePath)
            put("P2P_CACHE_MB", cacheMb.toString())
            put("P2P_DNS", dnsServers(context).joinToString(","))
            put("HOME", context.filesDir.absolutePath)
        }
        val started = builder.start()
        val writer = started.outputStream.bufferedWriter()
        writer.write(token + "\n" + vpn + "\n"); writer.flush()
        // Its log goes to logcat; an undrained pipe would stall it.
        Thread({ runCatching { started.errorStream.bufferedReader().forEachLine { dev.pov.tv.DiagLog.d(TAG, it) } } }, "p2p-log").apply { isDaemon = true }.start()
        val first = java.util.concurrent.FutureTask { started.inputStream.bufferedReader().readLine() }
        Thread(first, "p2p-start").apply { isDaemon = true }.start()
        // A WireGuard config whose server name must be looked up first can take a few seconds more.
        val line = try { first.get(20, TimeUnit.SECONDS) } catch (error: Exception) { started.destroy(); throw IllegalStateException("The P2P engine didn't start.", error) }
        line.orEmpty().trim().removePrefix("vpn error: ").takeIf { it != line.orEmpty().trim() }?.let { problem ->
            started.destroy(); throw IllegalStateException("VPN for P2P: $problem")
        }
        val address = Regex("^listening (127\\.0\\.0\\.1:\\d+)$").find(line.orEmpty().trim())?.groupValues?.get(1)
        if (address == null) { started.destroy(); throw IllegalStateException("The P2P engine didn't start: ${line.orEmpty().take(120)}") }
        process = started; stdin = writer; base = "http://$address"; runningCacheMb = cacheMb; runningVpn = vpn
        throughVpn = !vpn.startsWith("vpn none")
        dev.pov.tv.DiagLog.i(TAG, "engine started on $address, cache $cacheMb MB${if (throughVpn) ", through the VPN" else ""}")
        return base!!
    }

    @Synchronized fun stop() {
        runCatching { stdin?.close() }
        process?.let { p -> if (!p.waitFor(1, TimeUnit.SECONDS)) p.destroy() }
        process = null; stdin = null; base = null; runningVpn = ""; throughVpn = false
    }

    private fun dnsServers(context: Context): List<String> = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty().mapNotNull { it.hostAddress?.substringBefore('%') }
    }.getOrDefault(emptyList())

    private fun call(method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 15_000): Pair<Int, JSONObject> {
        val address = checkNotNull(base) { "P2P engine not running." }
        val connection = URL(address + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 5_000; connection.readTimeout = timeoutMs
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = connection.responseCode
            val text = (if (code < 400) connection.inputStream else connection.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            return code to runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        } finally { connection.disconnect() }
    }

    /**
     * Adds [source]'s torrent, waits for its file list from the swarm (up to 45 s), picks the file for [identity] and
     * returns the engine's local address for it.
     */
    fun prepare(source: SourceItem, identity: PlaybackIdentity, cacheMb: Int): PreparedSource.Direct {
        val hash = source.infoHash.lowercase(Locale.ROOT)
        require(Regex("[a-f0-9]{40}").matches(hash)) { "The selected source has no valid torrent hash." }
        check(!TorrentFiles.isPrivate(hash)) { "Private tracker torrents can't stream over P2P." }
        ensure(cacheMb)
        val (code, answer) = call("POST", "/add", JSONObject().put("hash", hash).put("wait_ms", 45_000)
            .put("trackers", JSONArray(source.trackers)), timeoutMs = 60_000)
        if (Thread.currentThread().isInterrupted) throw InterruptedException("Source preparation cancelled.")
        check(code == 200) {
            if (code == 504) "No peers sent this torrent's details in time. Try a link with more seeders."
            else if (code == 503) VPN_DOWN
            else answer.optString("error").ifBlank { "The P2P engine couldn't add this torrent ($code)." }
        }
        val files = answer.optJSONArray("files") ?: JSONArray()
        val candidates = (0 until files.length()).mapNotNull { files.optJSONObject(it) }
            .map { VideoCandidate(it.optLong("index"), it.optString("path"), it.optLong("size")) }
        val chosen = source.fileIndex?.let { index -> EpisodeFilename.videos(candidates).firstOrNull { it.id == index.toLong() } }
            ?: runCatching { EpisodeFilename.select(candidates, source.title, identity) }.getOrElse { error ->
                // A film with extras: the largest video is the film.
                if (identity.type == "series") throw error
                EpisodeFilename.videos(candidates).maxByOrNull { it.size } ?: throw error
            }
        val name = Uri.encode(chosen.name.substringAfterLast('/').ifBlank { "video" })
        return PreparedSource.Direct("${base}/s/$token/$hash/${chosen.id}/$name", identity, p2p = true)
    }

    /** An engine stream address: http://127.0.0.1:port/s/token/HASH/INDEX/NAME (port and token change every start). */
    val ADDRESS = Regex("^http://127\\.0\\.0\\.1:\\d+/s/[^/]+/([a-f0-9]{40})/(\\d+)/([^/?#]+)$")

    /**
     * A saved P2P address (Continue Watching) made playable again: the engine adds the same torrent and serves the same
     * file at a fresh address. Null when [url] isn't a P2P address.
     */
    fun reopen(url: String, cacheMb: Int): String? {
        val (hash, index, name) = ADDRESS.find(url)?.destructured ?: return null
        check(!TorrentFiles.isPrivate(hash)) { "Private tracker torrents can't stream over P2P." }
        ensure(cacheMb)
        val (code, answer) = call("POST", "/add", JSONObject().put("hash", hash).put("wait_ms", 45_000), timeoutMs = 60_000)
        check(code == 200) {
            if (code == 504) "No peers sent this torrent's details in time." else if (code == 503) VPN_DOWN else answer.optString("error").ifBlank { "The P2P engine couldn't add this torrent ($code)." }
        }
        val files = answer.optJSONArray("files") ?: JSONArray()
        check((0 until files.length()).any { files.optJSONObject(it)?.optLong("index") == index.toLong() }) { "The torrent no longer has that file." }
        return "${base}/s/$token/$hash/$index/$name"
    }

    /** Current seeder counts from trackers for [hashes] (about a second), by lowercase hash. */
    fun scrape(hashes: List<String>, trackers: List<String>, cacheMb: Int): Map<String, Int> {
        ensure(cacheMb)
        val (code, answer) = call("POST", "/scrape", JSONObject().put("hashes", JSONArray(hashes)).put("trackers", JSONArray(trackers))
            .put("wait_ms", 1_200), timeoutMs = 8_000)
        check(code == 200) { "seeder counts failed ($code)" }
        val counts = answer.optJSONObject("counts") ?: return emptyMap()
        return counts.keys().asSequence().associateWith { counts.optJSONObject(it)?.optInt("seeders") ?: 0 }
    }

    /** The VPN for P2P as the engine sees it: up, and the address peers see. [recheck] asks again now (up to ~20 s). */
    class VpnStatus(val kind: String, val up: Boolean, val exitIp: String, val error: String)

    fun vpnStatus(cacheMb: Int, recheck: Boolean): VpnStatus {
        ensure(cacheMb)
        val (code, answer) = call("GET", "/vpn" + if (recheck) "?check=1" else "", timeoutMs = 35_000)
        check(code == 200) { "The P2P engine didn't answer ($code)." }
        return VpnStatus(answer.optString("kind"), answer.optBoolean("up"), answer.optString("exit_ip"), answer.optString("error"))
    }

    /** Peers and speed for the status line; null when the engine isn't running or doesn't know the torrent. */
    fun stats(hash: String): Stats? = runCatching {
        if (base == null) return null
        val (code, answer) = call("GET", "/stats/${hash.lowercase(Locale.ROOT)}", timeoutMs = 3_000)
        if (code != 200) null else Stats(answer.optInt("peers"), answer.optInt("seeds"), answer.optLong("bytes_per_second"),
            answer.optInt("known"), answer.optBoolean("has_info"), answer.optLong("start_ready"), answer.optLong("start_target"))
    }.getOrNull()

    /**
     * [startReady] of [startTarget] bytes: how much of the stretch the player is waiting for (from where it last asked
     * to read, a few seconds of video) is already here; 0 of 0 until the player asks.
     */
    /**
     * The loading card while a P2P video starts: "Starting in about 8 s" over a bar of the start's share that is here,
     * from a smoothed speed (it would jump every second otherwise). Feed it the engine's stats once a second.
     */
    class StartEstimate(private val now: () -> Long = System::currentTimeMillis) {
        private var smoothed = 0.0
        private var since = now()
        private var lastFlowing = since
        var percent = 0; private set
        var headline = "Connecting to the swarm…"; private set
        var hint: String? = null; private set

        fun update(stats: Stats) {
            val time = now()
            smoothed = if (smoothed == 0.0) stats.bytesPerSecond.toDouble() else smoothed * 0.6 + stats.bytesPerSecond * 0.4
            if (stats.bytesPerSecond >= SLOW_BYTES) lastFlowing = time
            val target = stats.startTarget
            val ready = stats.startReady.coerceIn(0, maxOf(target, 0))
            // Never back: the player moves where it reads while it opens the file (start, index, resume point).
            if (target > 0) percent = maxOf(percent, (ready * 100 / target).toInt().coerceIn(0, 99))
            headline = when {
                target > 0 && ready >= target -> "Starting…"
                target <= 0 || smoothed < SLOW_BYTES -> if (stats.peers == 0) "Connecting to the swarm…" else "Waiting for peers to send data…"
                else -> "Starting in about ${maxOf(1, ((target - ready) / smoothed).roundToLong())} s"
            }
            // Almost nothing for 20 s: say so, so the viewer can pick a better link instead of waiting.
            hint = if (time - maxOf(lastFlowing, since) >= 20_000) "Few peers are sending. A link with more seeders may start faster." else null
        }

        private companion object { const val SLOW_BYTES = 50_000L }
    }

    data class Stats(val peers: Int, val seeds: Int, val bytesPerSecond: Long, val known: Int = 0, val hasInfo: Boolean = true,
                     val startReady: Long = 0, val startTarget: Long = 0) {
        /** Megabits, the unit internet plans use (a 100 Mbps line is about 12 MB/s). */
        val speed: String get() {
            val mbps = bytesPerSecond * 8 / 1_000_000.0
            return when {
                mbps >= 10 -> "${mbps.toInt()} Mbps"
                mbps >= 1 -> String.format(Locale.US, "%.1f Mbps", mbps)
                else -> "${(mbps * 1000).toInt()} kbps"
            }
        }
        private fun count(n: Int, one: String, many: String) = "$n ${if (n == 1) one else many}"
        /** Who the video comes from and how fast: the loading card's second line and the player's stats. */
        val swarm: String get() = if (peers == 0) "Connecting to the swarm · ${count(known, "peer", "peers")} found"
            else "${count(peers, "peer", "peers")} · ${count(seeds, "seeder", "seeders")} · $speed"
    }
}
