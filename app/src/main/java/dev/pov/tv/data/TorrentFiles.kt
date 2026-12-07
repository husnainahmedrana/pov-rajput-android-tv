package dev.pov.tv.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Torznab results that came without a hash, only a .torrent link (most private trackers): the .torrent is fetched to
 * learn the hash, so the debrid services can say whether it is cached, and kept so TorBox can be given the file itself
 * (it carries the passkey; a hash alone finds no peers on a private tracker). A cached one plays by hash, so the
 * passkey never leaves the device. Each result's hash is remembered: its file is fetched once, not on every search.
 */
object TorrentFiles {
    class Meta(val hash: String, val private: Boolean)

    /** Settings → Torznab: "false" leaves results without a hash out, as before. */
    const val SETTING = "torznab.torrentLookup"
    /**
     * At most this many unknown .torrent files fetched per indexer per search (best-seeded first). Prowlarr fetches a
     * tracker's files one at a time (TorrentLeech every 4 s), so 15 held that tracker's next search up for a minute.
     */
    const val PER_SEARCH = 6
    /**
     * How long a search waits for them (each indexer answers on its own, so only its links wait); slower ones finish in
     * the background, for the next search. Some trackers take several seconds per .torrent through Prowlarr.
     */
    const val WAIT_MS = 10_000L
    private const val MAX_BYTES = 4 * 1024 * 1024
    private const val RETRY_FAILED_MS = 60 * 60 * 1000L
    private const val KEEP_KEYS = 5_000
    private const val KEEP_FILES = 400

    fun enabled(get: (String) -> String) = get(SETTING) != "false"

    /** App storage for the hashes and files; null (tests, before the app starts) keeps them in memory only. */
    @Volatile var dir: File? = null

    private val known = ConcurrentHashMap<String, Meta>()
    private val privateHashes = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap<String, Long>()
    private val running = ConcurrentHashMap<String, Future<Meta?>>()
    private val pool = Executors.newFixedThreadPool(6) { work -> Thread(work, "torrent-files").apply { isDaemon = true } }
    @Volatile private var loadedFrom: File? = null

    /**
     * The hashes of [wanted] (a stable key per result, and its .torrent link), by key: remembered ones at once, and up
     * to [PER_SEARCH] unknown ones fetched in parallel, waiting at most [WAIT_MS]. The rest are left out this time.
     */
    fun find(wanted: List<Pair<String, String>>, agent: String, fetch: (String, String) -> ByteArray = ::download): Map<String, Meta> {
        load()
        val result = HashMap<String, Meta>()
        val now = System.currentTimeMillis()
        val asked = ArrayList<Pair<String, Future<Meta?>>>()
        for ((key, link) in wanted.distinctBy { it.first }) {
            val remembered = known[key]
            if (remembered != null) { result[key] = remembered; continue }
            if ((failed[key] ?: 0L) > now - RETRY_FAILED_MS || asked.size >= PER_SEARCH) continue
            asked += key to running.computeIfAbsent(key) { pool.submit<Meta?> { lookUp(key, link, agent, fetch) } }
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        for ((key, future) in asked) {
            val left = deadline - System.nanoTime()
            val meta = try { future.get(maxOf(0L, left), TimeUnit.NANOSECONDS) } catch (_: Exception) { null }
            if (meta != null) result[key] = meta
        }
        return result
    }

    /** The .torrent kept for [hash] (a private tracker's, with its passkey), for adding to TorBox; null when there is none. */
    fun file(hash: String): ByteArray? {
        val folder = dir ?: return null
        val name = hash.lowercase()
        if (!name.matches(Regex("[0-9a-f]{40}"))) return null
        return File(folder, "$name.torrent").takeIf { it.isFile }?.let { runCatching { it.readBytes() }.getOrNull() }
    }

    /** The indexer called [hash]'s result private (its file didn't say): treated as private from now on, this session. */
    fun markPrivate(hash: String) { privateHashes += hash.lowercase() }

    /** [hash] came from a private tracker's .torrent: only TorBox is given the file to download it. */
    fun isPrivate(hash: String): Boolean { load(); return hash.lowercase() in privateHashes }

    private fun lookUp(key: String, link: String, agent: String, fetch: (String, String) -> ByteArray): Meta? = try {
        val bytes = fetch(link, agent)
        val meta = if (bytes.firstOrNull() == 'm'.code.toByte()) Torznab.hashOf(String(bytes, Charsets.UTF_8))?.let { Meta(it, false) } else infoOf(bytes)
        if (meta == null) { failedNow(key); null }
        else { remember(key, meta, bytes.takeIf { it.firstOrNull() == 'd'.code.toByte() }); meta }
    } catch (_: Exception) {
        failedNow(key); null
    } finally { running.remove(key) }

    private fun failedNow(key: String) {
        if (failed.size > 2_000) failed.clear()
        failed[key] = System.currentTimeMillis()
    }

    @Synchronized private fun remember(key: String, meta: Meta, file: ByteArray?) {
        known[key] = meta
        if (meta.private) privateHashes += meta.hash
        val folder = dir ?: return
        runCatching {
            folder.mkdirs()
            if (file != null) File(folder, "${meta.hash}.torrent").writeBytes(file)
            File(folder, INDEX).appendText("${clean(key)}\t${meta.hash}\t${if (meta.private) 1 else 0}\n")
        }
    }

    /** Reads the remembered hashes once; trims the index and the kept files when they have grown large. */
    @Synchronized private fun load() {
        val folder = dir ?: return
        if (loadedFrom == folder) return
        loadedFrom = folder
        val index = File(folder, INDEX)
        val lines = runCatching { if (index.isFile) index.readLines() else emptyList() }.getOrDefault(emptyList())
        lines.forEach { line ->
            val parts = line.split('\t')
            if (parts.size == 3 && parts[1].matches(Regex("[0-9a-f]{40}"))) {
                known[parts[0]] = Meta(parts[1], parts[2] == "1")
                if (parts[2] == "1") privateHashes += parts[1]
            }
        }
        runCatching {
            if (lines.size > KEEP_KEYS) index.writeText(lines.takeLast(KEEP_KEYS * 3 / 5).joinToString("\n", postfix = "\n"))
            folder.listFiles { file -> file.name.endsWith(".torrent") }?.sortedByDescending { it.lastModified() }?.drop(KEEP_FILES)?.forEach { it.delete() }
        }
    }

    private fun clean(key: String) = key.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
    private const val INDEX = "hashes.tsv"

    /**
     * A .torrent's info hash (SHA-1 of its bencoded "info" dictionary, exactly as stored) and whether it is marked
     * private (BEP 27); null when the bytes aren't a .torrent.
     */
    internal fun infoOf(data: ByteArray): Meta? = try {
        var meta: Meta? = null
        if (data.isNotEmpty() && data[0] == 'd'.code.toByte()) {
            var at = 1
            while (at < data.size && data[at] != 'e'.code.toByte()) {
                val (key, valueAt) = readString(data, at)
                val end = skip(data, valueAt)
                if (key == "info" && data[valueAt] == 'd'.code.toByte()) {
                    val digest = MessageDigest.getInstance("SHA-1").apply { update(data, valueAt, end - valueAt) }.digest()
                    meta = Meta(digest.joinToString("") { "%02x".format(it) }, privateFlag(data, valueAt))
                    break
                }
                at = end
            }
        }
        meta
    } catch (_: Exception) { null }

    private fun privateFlag(data: ByteArray, dictAt: Int): Boolean {
        var at = dictAt + 1
        while (data[at] != 'e'.code.toByte()) {
            val (key, valueAt) = readString(data, at)
            val end = skip(data, valueAt)
            if (key == "private") return String(data, valueAt, end - valueAt, Charsets.US_ASCII) == "i1e"
            at = end
        }
        return false
    }

    /** A bencoded byte string at [at]: its text and where the next value starts. */
    private fun readString(data: ByteArray, at: Int): Pair<String, Int> {
        val colon = (at until data.size).first { data[it] == ':'.code.toByte() }
        val length = String(data, at, colon - at, Charsets.US_ASCII).toInt()
        require(length >= 0 && colon + 1 + length <= data.size)
        return String(data, colon + 1, length, Charsets.ISO_8859_1) to colon + 1 + length
    }

    /** Where the bencoded value starting at [at] ends. */
    private fun skip(data: ByteArray, at: Int): Int = when (data[at].toInt().toChar()) {
        'i' -> (at until data.size).first { data[it] == 'e'.code.toByte() } + 1
        'l', 'd' -> {
            var next = at + 1
            while (data[next] != 'e'.code.toByte()) next = skip(data, next)
            next + 1
        }
        in '0'..'9' -> readString(data, at).second
        else -> throw IllegalArgumentException("not bencode")
    }

    /** GETs a .torrent through the indexer manager, following redirects; a redirect to a magnet gives its text instead. */
    internal fun download(address: String, agent: String): ByteArray {
        var url = URL(address)
        repeat(4) {
            require(url.protocol == "https" || url.protocol == "http")
            val connection = url.openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000; connection.readTimeout = 12_000; connection.useCaches = false
                connection.setRequestProperty("User-Agent", agent)
                connection.setRequestProperty("Accept", "application/x-bittorrent, */*")
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location") ?: throw ApiException(status, "redirect without a target")
                    if (location.startsWith("magnet:", ignoreCase = true)) return location.toByteArray(Charsets.UTF_8)
                    url = URL(url, location)
                    return@repeat
                }
                if (status !in 200..299) throw ApiException(status, "the .torrent link answered $status")
                val out = ByteArrayOutputStream()
                connection.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (out.size() + count > MAX_BYTES) throw ApiException(0, "the .torrent is too large")
                        out.write(buffer, 0, count)
                    }
                }
                return out.toByteArray()
            } finally { connection.disconnect() }
        }
        throw ApiException(0, "too many redirects")
    }
}
