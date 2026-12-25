package dev.pov.tv

import android.net.Uri
import android.util.Base64
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * A stored video inside a RAR, or spread over a RAR's parts, as if it were one plain file. The address carries
 * where it sits: "#nabriorar=<offset>-<length>-<part address in base64>", one entry per part, joined by dots. Reads are
 * moved to the right part and offset, and go on into the next part where one ends.
 */
@UnstableApi
internal object RarSlice {
    class Piece(val url: String, val offset: Long, val length: Long)

    private const val MARK = "#nabriorar="
    private const val FLAGS = Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING

    fun mark(pieces: List<Piece>) = pieces.first().url.substringBefore('#') + MARK + pieces.joinToString(".") {
        "${it.offset}-${it.length}-${Base64.encodeToString(it.url.substringBefore('#').toByteArray(), FLAGS)}" }
    fun marked(url: String) = MARK in url
    private fun pieces(url: String): List<Piece>? = if (!marked(url)) null else runCatching {
        url.substringAfter(MARK).split('.').map { entry ->
            val (offset, length, address) = entry.split('-', limit = 3)
            Piece(String(Base64.decode(address, FLAGS)), offset.toLong(), length.toLong())
        }.takeIf { list -> list.isNotEmpty() && list.all { it.offset >= 0 && it.length > 0 && (it.url.startsWith("https://") || it.url.startsWith("http://")) } }
    }.getOrNull()
    /** The file that holds the video's end (its seek index): the last part, or the address itself when it isn't a RAR's. */
    fun last(url: String): String = pieces(url)?.last()?.url ?: url

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = Source(upstream.createDataSource())
    }

    private class Source(private val upstream: DataSource) : DataSource {
        private var spec: DataSpec? = null
        private var pieces: List<Piece>? = null
        private var parsed: Uri? = null
        private var index = 0
        /** Bytes left in this read, and in the part being read. */
        private var left = 0L
        private var pieceLeft = 0L
        private var openEnded = false
        private var upstreamOpen = false

        override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            spec = null
            if (dataSpec.uri != parsed) { pieces = pieces(dataSpec.uri.toString()); parsed = dataSpec.uri }
            val parts = pieces ?: return upstream.open(dataSpec).also { upstreamOpen = true }
            val size = parts.sumOf { it.length }
            if (dataSpec.position > size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            spec = dataSpec
            openEnded = dataSpec.length == C.LENGTH_UNSET.toLong()
            left = if (openEnded) size - dataSpec.position else minOf(size - dataSpec.position, dataSpec.length)
            if (left == 0L) return 0
            var within = dataSpec.position; index = 0
            while (within >= parts[index].length) { within -= parts[index].length; index++ }
            openPiece(parts[index], within)
            return left
        }

        private fun openPiece(piece: Piece, within: Long) {
            pieceLeft = minOf(piece.length - within, left)
            // An open-ended read stays open-ended below, so several connections can still share it.
            upstreamOpen = true
            upstream.open(checkNotNull(spec).buildUpon().setUri(Uri.parse(piece.url)).setPosition(piece.offset + within)
                .setLength(if (openEnded) C.LENGTH_UNSET.toLong() else pieceLeft).build())
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (spec == null) return upstream.read(buffer, offset, length)
            if (length == 0) return 0
            if (left == 0L) return C.RESULT_END_OF_INPUT
            if (pieceLeft == 0L) {
                upstreamOpen = false; upstream.close()
                index++; openPiece(checkNotNull(pieces)[index], 0)
            }
            val count = upstream.read(buffer, offset, minOf(length.toLong(), pieceLeft).toInt())
            // A part that stops early is an error to retry, never the end of the video.
            if (count == C.RESULT_END_OF_INPUT) throw java.io.IOException("A RAR part ended early.")
            left -= count; pieceLeft -= count
            return count
        }

        override fun getUri(): Uri? = spec?.uri ?: upstream.uri
        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
        override fun close() { spec = null; if (upstreamOpen) { upstreamOpen = false; upstream.close() } }
    }
}
