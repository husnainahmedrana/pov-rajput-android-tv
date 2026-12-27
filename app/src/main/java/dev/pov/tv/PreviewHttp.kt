package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InterruptedIOException
import java.util.TreeMap
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Reads one link in small pieces for seek previews. A picture needs a few hundred kilobytes from a new place each time;
 * asked for the open-ended way, every one cost a new connection (and the link's redirect again), 2-4 s on a far server.
 * Here each piece is a range of its own, read to its end, so the connection stays open for the next one; the server a
 * link leads to is remembered; and what the first reader fetched to open the file (its header and index) is shared.
 */
@UnstableApi
internal class PreviewHttp(private val headers: Map<String, String>, private val client: OkHttpClient = shared) : DataSource.Factory {
    private val lock = Any()
    private var led: HttpUrl? = null
    @Volatile private var total = C.LENGTH_UNSET.toLong()
    private val opening = TreeMap<Long, ByteArray>()
    private var kept = 0
    @Volatile private var opened = false
    /** About how much one picture takes, learned as they are read. */
    @Volatile private var usual = 256 * 1024

    /** The first reader has the file open: from now on every place asked for is a picture. */
    fun fileIsOpen() { opened = true }

    override fun createDataSource(): DataSource = Source()

    private fun known(position: Long): Pair<Long, ByteArray>? = synchronized(lock) {
        opening.floorEntry(position)?.takeIf { position < it.key + it.value.size }?.toPair()
    }

    private fun request(url: HttpUrl, from: Long, size: Int, first: HttpUrl): Request = Request.Builder().url(url).apply {
        header("User-Agent", System.getProperty("http.agent") ?: "Android")
        // A login meant for the link's own server isn't handed to the one it leads to.
        headers.forEach { (name, value) -> if (url.host == first.host || !name.equals("Authorization", true) && !name.equals("Cookie", true)) header(name, value) }
        header("Accept-Encoding", "identity"); header("Range", "bytes=$from-${from + size - 1}")
    }.build()

    /** The bytes from [from], at most [size]; empty at the end of the file. */
    private fun fetch(address: String, from: Long, size: Int, running: (Call) -> Unit): ByteArray {
        val first = address.toHttpUrl()
        val direct = synchronized(lock) { led }
        try { return ask(first, direct ?: first, from, size, running) }
        catch (error: IOException) {
            // The server it led to may have let the link go: asked once more from the start.
            if (direct == null || error is InterruptedIOException && Thread.currentThread().isInterrupted) throw error
            synchronized(lock) { led = null }
            return ask(first, first, from, size, running)
        }
    }

    private fun ask(first: HttpUrl, url: HttpUrl, from: Long, size: Int, running: (Call) -> Unit): ByteArray {
        val call = client.newCall(request(url, from, size, first)); running(call)
        call.execute().use { response ->
            if (response.code == 416) return ByteArray(0)
            // The whole file instead of the piece: no seeking on this server.
            if (response.code != 206) throw IOException("HTTP ${response.code} for a range")
            response.header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()?.let { total = it }
            if (response.request.url != first) synchronized(lock) { led = response.request.url }
            val body = response.body ?: throw IOException("empty answer")
            if (body.contentLength() > size) throw IOException("more than was asked for")
            return body.bytes()
        }
    }

    private inner class Source : BaseDataSource(true) {
        private var spec: DataSpec? = null
        private var at = 0L
        private var left = 0L
        private var piece = ByteArray(0)
        private var pieceFrom = 0L
        private var size = 0
        private var used = 0L
        @Volatile private var call: Call? = null
        @Volatile private var closed = true

        override fun open(dataSpec: DataSpec): Long {
            transferInitializing(dataSpec)
            spec = dataSpec; at = dataSpec.position; closed = false; used = 0; piece = ByteArray(0)
            size = if (opened) usual else OPENING_PIECE
            load()
            if (total < 0) throw IOException("length unknown")
            if (at > total) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            left = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(dataSpec.length, total - at) else total - at
            transferStarted(dataSpec)
            return left
        }

        private fun load() {
            val have = known(at)
            if (have != null) { pieceFrom = have.first; piece = have.second; return }
            val address = spec!!.uri.toString()
            val asked = spec!!.length.takeIf { it != C.LENGTH_UNSET.toLong() }?.let { it - used }?.takeIf { it > 0 }
            val bytes = fetch(address, at, minOf(size.toLong(), asked ?: Long.MAX_VALUE).toInt()) { call = it; if (closed) it.cancel() }
            pieceFrom = at; piece = bytes
            size = minOf(size * 2, MAX_PIECE)
            if (!opened) synchronized(lock) { if (kept + bytes.size <= OPENING_LIMIT && bytes.isNotEmpty()) { opening[at] = bytes; kept += bytes.size } }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (left <= 0) return C.RESULT_END_OF_INPUT
            if (at >= pieceFrom + piece.size) { load(); if (at >= pieceFrom + piece.size) throw IOException("the file ended early") }
            val from = (at - pieceFrom).toInt()
            val n = minOf(length.toLong(), left, (piece.size - from).toLong()).toInt()
            System.arraycopy(piece, from, buffer, offset, n)
            at += n; left -= n; used += n
            bytesTransferred(n)
            return n
        }

        override fun getUri(): Uri? = spec?.uri

        override fun close() {
            if (closed) return
            closed = true
            call?.cancel()                                                  // nothing left to cancel once a piece is in
            if (opened && used > 0) usual = maxOf(used + used / 4, usual * 3L / 4).coerceIn(MIN_PIECE.toLong(), MAX_PIECE.toLong()).toInt()
            transferEnded()
        }
    }

    companion object {
        private const val OPENING_PIECE = 512 * 1024
        private const val MIN_PIECE = 128 * 1024
        private const val MAX_PIECE = 2 * 1024 * 1024
        /** Memory for the file's header and index. */
        private const val OPENING_LIMIT = 8 * 1024 * 1024
        private val shared by lazy {
            OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
        }
    }
}
