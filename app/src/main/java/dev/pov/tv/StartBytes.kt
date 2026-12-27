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

    /** A new video: forget the last one's bytes. */
    fun reset(address: String) = synchronized(lock) { key = address; total = C.LENGTH_UNSET.toLong(); runs.clear(); used = 0 }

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

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = Source(upstream.createDataSource())
    }

    /** Reads kept bytes first, then the network from where they end; records what it reads from the network. */
    private class Source(private val upstream: DataSource) : DataSource {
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

        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            spec = dataSpec; kept = null; upstreamOpen = false; record = null; recording = false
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
            val length = upstream.open(dataSpec)
            upstreamOpen = true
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
                upstreamOpen = true
            }
            val n = upstream.read(buffer, offset, length)
            if (n > 0) {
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
            if (upstreamOpen) { upstreamOpen = false; upstream.close() }
        }
    }
}
