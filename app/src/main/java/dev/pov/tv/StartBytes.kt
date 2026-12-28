package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.TreeMap

/**
 * The bytes the player read while opening a video, kept in memory so a re-open reads them from here.
 *
 * Adding an online subtitle rebuilds the player's source (Media3 has no way to add one in place), and the rebuilt source
 * reads the file's header and seek index again, then the opening seconds: on a far CDN that cost ~4.6 s before the
 * picture (TCL, Offcloud, 2026-12-17). Each read the player makes is kept as a run of bytes from where it started (up to
 * [LIMIT] in all); a later open at a kept position gets those bytes at once and goes back to the network after them.
 */
@UnstableApi
internal object StartBytes {
    /** Memory for one video's kept bytes. */
    const val LIMIT = 12 * 1024 * 1024
    /** The most kept from one read (the header and index reads are far smaller; playback reads stop here). */
    private const val RUN_LIMIT = 4 * 1024 * 1024
    /** A run shorter than this isn't kept (tiny probes cost nothing to read again). */
    private const val MIN_RUN = 16 * 1024

    private val lock = Any()
    private var key = ""
    private var total = C.LENGTH_UNSET.toLong()
    private val runs = TreeMap<Long, ByteArray>()
    private var used = 0

    /** A new video: forget the last one's bytes. [parking]: its server takes a second connection while the film's own waits ([Parked]). */
    fun reset(address: String, parking: Boolean = false) {
        synchronized(lock) { key = address; total = C.LENGTH_UNSET.toLong(); runs.clear(); used = 0; mayPark = parking; tailSize = TAIL }
        letGo()
    }

    /** The last bytes a long read handed over, so a small step back is served from memory. */
    internal class Tail(private val size: Int = tailSize) {
        private val ring = ByteArray(size)
        /** The position after the last byte kept, and how many are kept before it. */
        var end = 0L; private set
        var count = 0; private set
        fun startAt(position: Long) { end = position; count = 0 }
        fun add(bytes: ByteArray, offset: Int, length: Int) {
            var from = offset; var left = length
            while (left > 0) {
                val at = (end % size).toInt(); val n = minOf(left, size - at)
                System.arraycopy(bytes, from, ring, at, n)
                from += n; left -= n; end += n; count = minOf(size, count + n)
            }
        }
        /** Copies up to [length] bytes from [position], which must be kept. */
        fun copy(position: Long, into: ByteArray, offset: Int, length: Int): Int {
            val at = (position % size).toInt()
            val n = minOf(length.toLong(), end - position, (size - at).toLong()).toInt()
            System.arraycopy(ring, at, into, offset, n)
            return n
        }
    }

    /**
     * The film's own download, kept open while the player looks elsewhere in the file. An MP4 can hold its subtitles
     * tens of MB from their video: every few minutes of film the player jumps there and back, and each time the
     * download over several connections was thrown away and begun again (5 to 7 s, 2026-12-28). It loads on by a few
     * pieces while it waits. Closed when the player reads on at the other place (a seek) or after [PARK_MS].
     */
    private class Parked(val source: DataSource, val tail: Tail)
    @Volatile private var mayPark = false
    /** Grows for a film whose sound and picture lie farther apart than [TAIL]: the same MBs were downloaded twice (an 11 s stop). */
    @Volatile private var tailSize = TAIL

    /** The bytes to remember once a film went [back] this far: a little more than that, or [now] when it is a seek or too much for this device. */
    internal fun tailFor(back: Long, now: Int, spare: Long): Int {
        // The next time is often a little farther (9.7 MB, then 10.8 MB in one film): half as much again.
        val wanted = minOf(back + back / 2, MOST_TAIL).coerceAtLeast(back + 1024 * 1024)
        return if (wanted <= now || wanted > MOST_TAIL || wanted * 4 > spare) now else wanted.toInt()
    }
    private const val MOST_TAIL = 16 * 1024 * 1024L
    private val waiting = java.util.Collections.synchronizedSet(HashSet<Parked>())
    private val closer by lazy { java.util.concurrent.Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "parked-closer").apply { isDaemon = true } } }

    /** Closes every waiting download (the player closed, or another video). */
    fun letGo() { synchronized(waiting) { waiting.toList() }.forEach { one -> if (waiting.remove(one)) closer.execute { runCatching { one.source.close() } } } }

    /** A long read ended at [end]: the player coming to [position] carries on with it. */
    internal fun resumes(end: Long, kept: Int, position: Long) = position >= end - kept && position <= end + SKIP
    /** The player left this read (a seek); the HTTP source wraps that in an error of its own. A slow server is not that. */
    internal fun left(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8)
        .any { it is java.io.InterruptedIOException && it !is java.net.SocketTimeoutException }
    /** The bytes a small step back can be served from: more than [SKIP], as the player comes back after a look ahead. */
    internal const val TAIL = 3 * 1024 * 1024
    /** This far ahead is read past (it is mostly loaded already) instead of asked for anew. */
    internal const val SKIP = 2 * 1024 * 1024L
    /** Read this much in a row and it is the film playing, not a look at an index. */
    internal const val PLAYING = 2 * 1024 * 1024L
    /** Subtitles sit nearer than this; anything farther is a seek. */
    private const val NEAR = 128 * 1024 * 1024L
    /** More than this read elsewhere: the player stays there. */
    private const val ELSEWHERE = 256 * 1024L
    private const val PARK_MS = 8_000L

    private fun keyOf(uri: Uri) = uri.toString()

    /** A kept run covering [position] of [uri]: its bytes and where [position] is in them; null when none. */
    internal fun find(uri: Uri, position: Long): Pair<ByteArray, Int>? = synchronized(lock) {
        if (keyOf(uri) != key) return null
        val entry = runs.floorEntry(position) ?: return null
        val offset = position - entry.key
        if (offset < 0 || offset >= entry.value.size) return null
        entry.value to offset.toInt()
    }

    /** Room left for kept bytes of [uri]'s video (0 for another video). */
    internal fun room(uri: Uri): Int = synchronized(lock) { if (keyOf(uri) == key) LIMIT - used else 0 }

    internal fun total(uri: Uri): Long = synchronized(lock) { if (keyOf(uri) == key) total else C.LENGTH_UNSET.toLong() }

    internal fun noteTotal(uri: Uri, value: Long) = synchronized(lock) { if (keyOf(uri) == key && value > 0) total = value }

    /** Keeps a run read from [start]; overlapping or too-small runs, or past the limit, are left out. */
    internal fun keep(uri: Uri, start: Long, bytes: ByteArray, count: Int) = synchronized(lock) {
        if (keyOf(uri) != key || count < MIN_RUN || used + count > LIMIT) return
        val before = runs.floorEntry(start)
        if (before != null && before.key + before.value.size > start) return
        val after = runs.ceilingEntry(start)
        val length = if (after != null) minOf(count.toLong(), after.key - start).toInt() else count
        if (length < MIN_RUN) return
        // The recorded array is kept as it is when it is exactly the run (no second copy of up to 4 MB).
        runs[start] = if (bytes.size == length) bytes else bytes.copyOf(length); used += length
    }

    /**
     * Where to read a whole block from when the player steps back a little from its last read ([before]) to [position];
     * null for any other jump. An MP4 with many subtitle tracks has their entries side by side, 2 bytes each when empty,
     * and the player asks for them last to first: 30 tracks were 30 requests of ~0.8 s, a 28 s stop every few minutes of
     * film (a 17.5 GB film, the same from Offcloud and TorBox, 2026-12-28). One block answers them all.
     */
    internal fun blockStart(before: Long, position: Long): Long? =
        if (before >= 0 && before - position in 1..STEP_BACK) (position - STEP_BACK).coerceAtLeast(0) else null
    internal const val STEP_BACK = 64 * 1024L

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = Source(upstream)
    }

    /** Reads kept bytes first, then the network from where they end; records what it reads from the network. */
    private class Source(private val factory: DataSource.Factory) : DataSource {
        private var upstream = factory.createDataSource()
        private val listeners = ArrayList<TransferListener>()
        private var parked: Parked? = null
        // The read in progress: where the next byte handed over is, how much it has read in a row, and its last bytes.
        private var at = 0L
        private var ran = 0L
        private var tail: Tail? = null
        private var wholeFile = false
        private var broken = false
        private var spec: DataSpec? = null
        private var kept: ByteArray? = null
        private var keptEnd = 0
        private var keptAt = 0
        private var keptFrom = 0
        private var upstreamOpen = false
        private var remaining = C.LENGTH_UNSET.toLong()
        // Recording this read: where it started, and the bytes so far (until the run limit).
        private var recordStart = 0L
        private var record: java.io.ByteArrayOutputStream? = null
        private var recording = false
        // The block around the last small step back ([blockStart]), and where the last read began.
        private var block: ByteArray? = null
        private var blockAt = 0L
        private var openedAt = -1L

        /** [dataSpec]'s position is in the block, fetched here first when this is a small step back. */
        private fun inBlock(dataSpec: DataSpec, before: Long, total: Long): Boolean {
            val position = dataSpec.position
            block?.let { if (position >= blockAt && position < blockAt + it.size) return true }
            val from = blockStart(before, position) ?: return false
            val size = minOf(2 * STEP_BACK, total - from).toInt()
            if (size <= 0) return false
            val bytes = ByteArray(size)
            var filled = 0
            try {
                upstream.open(dataSpec.buildUpon().setPosition(from).setLength(size.toLong()).build())
                while (filled < size) { val n = upstream.read(bytes, filled, size - filled); if (n < 0) break; filled += n }
            } catch (error: java.io.IOException) {
                // Anything but the player leaving is tried the usual way below, which reports it if it is really gone.
                if (left(error)) throw error
            }
            finally { runCatching { upstream.close() } }
            if (from + filled <= position) return false
            block = if (filled == size) bytes else bytes.copyOf(filled); blockAt = from
            dev.pov.tv.DiagLog.i("PovStart") { "small step back to $position: ${filled / 1024} KB read at once" }
            return true
        }

        override fun addTransferListener(transferListener: TransferListener) { listeners += transferListener; upstream.addTransferListener(transferListener) }

        /** The film's download waits, and the next reads use another source. */
        private fun park(source: DataSource, last: Tail) {
            val one = Parked(source, last)
            parked = one; waiting += one
            upstream = factory.createDataSource().also { fresh -> listeners.forEach(fresh::addTransferListener) }
            closer.schedule({ if (waiting.remove(one)) runCatching { one.source.close() } }, PARK_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        }

        private fun drop(now: Boolean) {
            val one = parked ?: return
            parked = null
            if (waiting.remove(one)) { if (now) runCatching { one.source.close() } else closer.execute { runCatching { one.source.close() } } }
        }

        /** Carries on with the waiting download when [dataSpec] starts where it stopped, or close by. */
        private fun resume(dataSpec: DataSpec, total: Long): Boolean {
            val one = parked ?: return false
            if (!resumes(one.tail.end, one.tail.count, dataSpec.position)) {
                val back = one.tail.end - dataSpec.position
                if (back > 0) {
                    val memory = Runtime.getRuntime()
                    tailSize = tailFor(back, tailSize, memory.maxMemory() - memory.totalMemory() + memory.freeMemory())
                    dev.pov.tv.DiagLog.i("PovStart") { "went back ${back / 1024} KB, ${one.tail.count / 1024} KB remembered; from now on ${tailSize / 1024} KB" }
                }
                if (kotlin.math.abs(back) > NEAR) drop(now = true)
                return false
            }
            parked = null
            if (!waiting.remove(one)) return false                          // closed meanwhile
            val from = one.tail.end
            try {
                val passed = ByteArray(64 * 1024)
                while (one.tail.end < dataSpec.position) {
                    val n = one.source.read(passed, 0, minOf(passed.size.toLong(), dataSpec.position - one.tail.end).toInt())
                    if (n < 0) throw java.io.EOFException()
                    one.tail.add(passed, 0, n)
                }
            } catch (error: java.io.IOException) {
                runCatching { one.source.close() }
                if (left(error)) throw error
                return false
            }
            upstream = one.source; tail = one.tail
            upstreamOpen = true; wholeFile = true; ran = PLAYING; at = dataSpec.position
            remaining = total - dataSpec.position
            dev.pov.tv.DiagLog.i("PovStart") { "back at ${dataSpec.position}: the film's download carries on (from $from)" }
            return true
        }

        override fun open(dataSpec: DataSpec): Long {
            spec = dataSpec; kept = null; upstreamOpen = false; record = null; recording = false
            at = dataSpec.position; ran = 0; tail = null; wholeFile = false; broken = false
            // The start of what follows a skipped intro, fetched while the intro played.
            val ahead = if (dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET) SkipAhead.find(dataSpec.uri, dataSpec.position) else null
            if (ahead != null) {
                kept = ahead.bytes; keptEnd = ahead.count; keptAt = (dataSpec.position - ahead.start).toInt(); keptFrom = keptAt
                remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else ahead.total - dataSpec.position
                dev.pov.tv.DiagLog.i("PovSkip") { "after the skip: ${(keptEnd - keptAt) / 1024} KB from memory" }
                return remaining
            }
            val hit = if (dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET) find(dataSpec.uri, dataSpec.position) else null
            val total = total(dataSpec.uri)
            if (hit != null && (dataSpec.length != C.LENGTH_UNSET.toLong() || total > 0)) {
                kept = hit.first; keptEnd = hit.first.size; keptAt = hit.second; keptFrom = hit.second
                remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else total - dataSpec.position
                dev.pov.tv.DiagLog.i("PovStart") { "re-open at ${dataSpec.position}: ${hit.first.size - hit.second} bytes from memory" }
                return remaining
            }
            val before = openedAt; openedAt = dataSpec.position
            if (total > 0 && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET && dataSpec.length == C.LENGTH_UNSET.toLong()) {
                if (resume(dataSpec, total)) return remaining
            } else drop(now = true)
            // Only this video's own file ([reset]): not live channels or Usenet, which never set a key.
            if (total > 0 && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET && inBlock(dataSpec, before, total)) {
                val bytes = checkNotNull(block)
                kept = bytes; keptEnd = bytes.size; keptAt = (dataSpec.position - blockAt).toInt(); keptFrom = keptAt
                remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else total - dataSpec.position
                return remaining
            }
            val length = try { upstream.open(dataSpec) } catch (error: java.io.IOException) {
                if (parked == null || left(error)) throw error
                // Perhaps one connection too many for this server: once more without the waiting download, and when the
                // server itself said no, without one from now on.
                val status = (error as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                if (status != null) mayPark = false
                drop(now = true)
                dev.pov.tv.DiagLog.i("PovStart") { "no second connection here: ${status ?: "$error · ${error.cause}"}" }
                runCatching { upstream.close() }
                upstream.open(dataSpec)
            }
            upstreamOpen = true
            wholeFile = dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET && dataSpec.length == C.LENGTH_UNSET.toLong() && length != C.LENGTH_UNSET.toLong()
            if (length != C.LENGTH_UNSET.toLong() && dataSpec.length == C.LENGTH_UNSET.toLong()) noteTotal(dataSpec.uri, dataSpec.position + length)
            remaining = length
            recordStart = dataSpec.position
            recording = dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET
            if (recording) record = java.io.ByteArrayOutputStream(256 * 1024)
            return length
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            kept?.let { bytes ->
                if (keptAt < keptEnd) {
                    val n = minOf(length, keptEnd - keptAt).let { if (remaining != C.LENGTH_UNSET.toLong()) minOf(it.toLong(), remaining).toInt() else it }
                    if (n <= 0) return C.RESULT_END_OF_INPUT
                    System.arraycopy(bytes, keptAt, buffer, offset, n)
                    keptAt += n
                    if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
                    return n
                }
                // Past the kept bytes: on to the network from here.
                kept = null
                val current = spec ?: return C.RESULT_END_OF_INPUT
                if (remaining == 0L) return C.RESULT_END_OF_INPUT
                upstream.open(current.subrange((keptAt - keptFrom).toLong()))
                upstreamOpen = true; at = current.position + (keptAt - keptFrom)
            }
            // A small step back into what the resumed download handed over before.
            tail?.let { last -> if (at < last.end) {
                val n = last.copy(at, buffer, offset, length)
                at += n; if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
                return n
            } }
            val n = try { upstream.read(buffer, offset, length) } catch (error: java.io.IOException) { broken = true; throw error }
            if (n > 0) {
                at += n; ran += n
                if (parked != null && ran > ELSEWHERE) drop(now = false)
                if (wholeFile && mayPark && ran >= PLAYING) (tail ?: Tail().also { it.startAt(at - n); tail = it }).add(buffer, offset, n)
                if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
                val out = record
                if (recording && out != null) {
                    val cap = minOf(RUN_LIMIT, room(spec?.uri ?: Uri.EMPTY))
                    if (out.size() + n <= cap) out.write(buffer, offset, n) else stopRecording()
                }
            }
            return n
        }

        private fun stopRecording() {
            val out = record ?: return
            val current = spec
            if (current != null) keep(current.uri, recordStart, out.toByteArray(), out.size())
            record = null; recording = false
        }

        // The address the server answered from (after redirects): HLS playlists resolve their segment links against it,
        // so reporting the asked-for address sent every segment of a redirected live channel to the wrong server (404).
        override fun getUri(): Uri? = if (upstreamOpen) upstream.uri ?: spec?.uri else spec?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = if (upstreamOpen) upstream.responseHeaders else emptyMap()

        override fun close() {
            stopRecording()
            kept = null
            if (!upstreamOpen) return
            upstreamOpen = false
            val last = tail; tail = null
            // Not at the end of the file, and only this video's own ([reset] forbids it for a closed one).
            if (last != null && !broken && mayPark && remaining > 0 && keyOf(spec?.uri ?: Uri.EMPTY) == key) { drop(now = true); park(upstream, last) }
            else upstream.close()
        }
    }
}
