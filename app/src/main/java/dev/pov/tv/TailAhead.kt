package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URI

/**
 * The last [SIZE] bytes of a debrid file, fetched while the player is still opening its start.
 *
 * Most films keep their seek index at the end, so the player opened the start, then the end, one after the other: on a
 * far CDN each took 1.5 to 2 s (TCL, Offcloud, 2026-12-22). A read that begins inside these bytes is served from here,
 * waiting for them if they are still arriving; anything else, and any trouble here, goes to the network as before.
 */
@UnstableApi
internal class TailAhead private constructor(private val address: String, private val headers: Map<String, String>) {
    private val lock = Object()
    private var start = -1L
    private var total = -1L
    private var data = ByteArray(0)
    private var filled = 0
    private var done = false
    @Volatile private var closed = false
    @Volatile private var connection: HttpURLConnection? = null

    private fun run() {
        try {
            var next = address
            for (redirect in 0..5) {
                val current = URI(next).toURL().openConnection() as HttpURLConnection
                connection = current
                if (closed) return
                current.instanceFollowRedirects = false
                current.connectTimeout = 10_000; current.readTimeout = 10_000
                current.setRequestProperty("Accept-Encoding", "identity")
                headers.forEach { (key, value) -> current.setRequestProperty(key, value) }
                current.setRequestProperty("Range", "bytes=-$SIZE")
                val status = current.responseCode
                if (status in listOf(301, 302, 303, 307, 308)) {
                    next = URI(next).resolve(current.getHeaderField("Location") ?: return).toString()
                    current.disconnect(); continue
                }
                if (status != 206) return
                val range = RANGE.find(current.getHeaderField("Content-Range").orEmpty()) ?: return
                val (from, to, all) = range.destructured.toList().map { it.toLongOrNull() ?: return }
                // Only a range that is really the end of the file, and no longer than asked for.
                if (to != all - 1 || to - from + 1 !in 1..SIZE) return
                synchronized(lock) { start = from; total = all; data = ByteArray((to - from + 1).toInt()); lock.notifyAll() }
                current.inputStream.use { input ->
                    while (!closed && filled < data.size) {
                        val count = input.read(data, filled, data.size - filled)
                        if (count < 0) break
                        synchronized(lock) { filled += count; lock.notifyAll() }
                    }
                }
                DiagLog.i("PovStart") { "end of the file ready: $filled bytes" }
                return
            }
        } catch (_: IOException) {
        } catch (_: RuntimeException) {
        } finally {
            synchronized(lock) { done = true; lock.notifyAll() }
            connection?.disconnect()
        }
    }

    private fun close() { closed = true; Thread { connection?.disconnect() }.apply { isDaemon = true }.start() }

    /** Bytes from [position] to the end of the file when they are (or are about to be) here; -1 when they aren't. */
    private fun covers(uri: Uri, position: Long): Long = synchronized(lock) {
        if (position <= 0 || closed || uri.toString() != address) return -1
        await { start >= 0 }
        if (start < 0 || position < start || position >= total || (done && start + filled <= position)) -1 else total - position
    }

    /** Copies what is here from [position]; 0 when the fetch ended before reaching it. */
    private fun copy(position: Long, buffer: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
        val at = (position - start).toInt()
        await { filled > at }
        val count = minOf(length, filled - at).coerceAtLeast(0)
        if (count > 0) System.arraycopy(data, at, buffer, offset, count)
        count
    }

    private fun await(ready: () -> Boolean) {
        val until = System.nanoTime() + WAIT_MS * 1_000_000
        while (!ready() && !done && !closed) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) return
            try { lock.wait(left) } catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw InterruptedIOException("Load cancelled.") }
        }
    }

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = Source(upstream.createDataSource())
    }

    private class Source(private val upstream: DataSource) : DataSource {
        private var tail: TailAhead? = null
        private var spec: DataSpec? = null
        private var served = 0L
        private var left = 0L
        private var upstreamOpen = false

        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            spec = dataSpec; served = 0; tail = null
            val ahead = current
            if (ahead != null && dataSpec.httpMethod == DataSpec.HTTP_METHOD_GET) {
                val available = ahead.covers(dataSpec.uri, dataSpec.position)
                if (available > 0) {
                    tail = ahead
                    left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(available, dataSpec.length)
                    DiagLog.i("PovStart") { "read at ${dataSpec.position}: from the end fetched ahead" }
                    return left
                }
            }
            upstreamOpen = true
            return upstream.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val ahead = tail ?: return upstream.read(buffer, offset, length)
            if (length == 0) return 0
            if (left == 0L) return C.RESULT_END_OF_INPUT
            val from = checkNotNull(spec)
            val count = ahead.copy(from.position + served, buffer, offset, minOf(length.toLong(), left).toInt())
            if (count > 0) { served += count; left -= count; return count }
            // The fetch stopped short: the network carries on from the same byte.
            tail = null; upstreamOpen = true
            upstream.open(from.subrange(served))
            return upstream.read(buffer, offset, length)
        }

        override fun getUri(): Uri? = if (upstreamOpen) upstream.uri else spec?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = if (upstreamOpen) upstream.responseHeaders else emptyMap()
        override fun close() { tail = null; spec = null; if (upstreamOpen) { upstreamOpen = false; upstream.close() } }
    }

    companion object {
        /** Enough for a film's index; a larger one starts before these bytes and is read as before. */
        const val SIZE = 1024 * 1024
        private const val WAIT_MS = 6_000L
        private val RANGE = Regex("^bytes (\\d+)-(\\d+)/(\\d+)$")
        @Volatile private var current: TailAhead? = null

        /** A new video is opening: fetches the end of [address], or with null only drops the last video's. */
        @Synchronized fun begin(address: String?, headers: Map<String, String> = emptyMap()) {
            current?.close(); current = null
            if (address == null || !(address.startsWith("https://") || address.startsWith("http://"))) return
            val path = address.substringBefore('?').lowercase()
            if (path.endsWith(".m3u8") || path.endsWith(".mpd") || path.endsWith(".ts")) return
            val ahead = TailAhead(address, headers)
            current = ahead
            Thread({ ahead.run() }, "tail-ahead").apply { isDaemon = true }.start()
        }
    }
}
