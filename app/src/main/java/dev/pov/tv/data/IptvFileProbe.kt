package dev.pov.tv.data

import java.net.HttpURLConnection
import java.net.URL

/** What a film's file says about itself: its picture height (rounded to 480/720/1080/2160) and its size in bytes. */
internal data class IptvProbe(val height: Int?, val bytes: Long?)

/**
 * Whether file reads may run: never while Nabrio plays something (a film, a channel, or a link handed to another app),
 * so the player always has the account's connection to itself. Starting playback also ends the reads under way.
 */
internal object IptvReads {
    private val open: MutableSet<HttpURLConnection> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @Volatile var playing = false
        set(value) { field = value; if (value) open.toList().forEach { runCatching { it.disconnect() } } }

    fun opened(connection: HttpURLConnection) { open += connection; if (playing) connection.disconnect() }
    fun closed(connection: HttpURLConnection) { open -= connection }
}

/** Reads a film's size and quality from its file. Two calls: the size comes quickly, the quality can take a while. */
internal interface IptvProber {
    fun size(link: IptvLink): Long?
    fun height(link: IptvLink): Int?
}

/**
 * Size and quality of an IPTV film read from the file itself, for providers whose details leave them out.
 * The size: one request for the file's first byte, whose answer names the whole file's size (measured on a real
 * provider: 0.4-3 s). The quality: a Matroska (.mkv) file, or an MP4 saved for streaming, describes its picture at the
 * start; an MP4 that keeps that description at its end gets one more request there. Providers send the bytes slowly
 * (several seconds for the first few kilobytes), so only what is needed is read, stopping as soon as the answer is in.
 */
internal object IptvFileProbe : IptvProber {
    private const val HEAD_BYTES = 64 * 1024
    private const val MOOV_BYTES = 32 * 1024
    private const val CONNECT_MS = 8_000
    private const val READ_MS = 12_000

    /** One answer: the bytes read and, when the server says, the whole file's size. */
    class Part(val bytes: ByteArray, val total: Long?)

    override fun size(link: IptvLink): Long? = fetch(link, 0, 0) { true }?.total

    override fun height(link: IptvLink): Int? = probe(link) { from, to, done -> fetch(link, from, to, done) }?.height

    /** [read]: bytes from..to of the file; it may stop early once `done` says the bytes so far are enough. */
    internal fun probe(link: IptvLink, read: (Long, Long, (ByteArray) -> Boolean) -> Part?): IptvProbe? {
        val head = read(0, HEAD_BYTES - 1L) { bytes -> mkvSize(bytes) != null || mp4(bytes) !is Mp4.None } ?: return null
        var size = mkvSize(head.bytes)
        if (size == null) when (val found = mp4(head.bytes)) {
            is Mp4.Found -> size = found.size
            // The description sits after the video data: read it from there, when the file is long enough to hold it.
            is Mp4.After -> if (head.total == null || found.offset < head.total)
                read(found.offset, found.offset + MOOV_BYTES - 1) { bytes -> mp4(bytes, moovOnly = true) is Mp4.Found }
                    ?.let { tail -> (mp4(tail.bytes, moovOnly = true) as? Mp4.Found)?.let { size = it.size } }
            Mp4.None -> Unit
        }
        val height = size?.let { (width, height) -> IptvDetails.heightOf(width, height) }
        if (height == null && head.total == null) return null
        return IptvProbe(height, head.total)
    }

    /** [from]..[to] of the file (following redirects), stopping early once [enough]; null when the server won't answer. */
    private fun fetch(link: IptvLink, from: Long, to: Long, enough: (ByteArray) -> Boolean): Part? {
        var target = link.url
        repeat(5) {
            if (IptvReads.playing) return null
            val url = URL(target)
            val connection = url.openConnection() as HttpURLConnection
            IptvReads.opened(connection)
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = CONNECT_MS; connection.readTimeout = READ_MS
                // The provider's own servers turn away anything that doesn't look like a player.
                connection.setRequestProperty("User-Agent", link.headers["User-Agent"] ?: Iptv.USER_AGENT)
                link.headers.filterKeys { it != "User-Agent" }.forEach { (key, value) -> connection.setRequestProperty(key, value) }
                connection.setRequestProperty("Range", "bytes=$from-$to")
                val code = connection.responseCode
                if (code in 300..399) { target = URL(url, connection.getHeaderField("Location") ?: return null).toString(); return@repeat }
                // A server that ignores the range sends the whole file: only its start is any use.
                if (code == 200 && from > 0) return null
                if (code != 200 && code != 206) return null
                val total = connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()
                    ?: connection.contentLengthLong.takeIf { code == 200 && it > 0 }
                val wanted = (to - from + 1).toInt()
                val buffer = ByteArray(wanted)
                var filled = 0
                connection.inputStream.use { input ->
                    while (filled < wanted) {
                        val n = input.read(buffer, filled, wanted - filled); if (n < 0) break
                        filled += n
                        if (enough(buffer.copyOf(filled))) break
                    }
                }
                return Part(if (filled == wanted) buffer else buffer.copyOf(filled), total)
            } catch (_: Exception) {
                return null
            } finally { connection.disconnect(); IptvReads.closed(connection) }
        }
        return null
    }

    // ---- Matroska: Segment → Tracks → TrackEntry → Video → PixelWidth / PixelHeight ----

    private const val EBML = 0x1A45DFA3L; private const val SEGMENT = 0x18538067L; private const val TRACKS = 0x1654AE6BL
    private const val CLUSTER = 0x1F43B675L; private const val TRACK_ENTRY = 0xAEL; private const val VIDEO = 0xE0L
    private const val PIXEL_WIDTH = 0xB0L; private const val PIXEL_HEIGHT = 0xBAL

    /** Width and height of a Matroska file's first video track, when its track list is in [bytes]. */
    internal fun mkvSize(bytes: ByteArray): Pair<Int, Int>? {
        var at = 0
        val header = element(bytes, at) ?: return null
        if (header.id != EBML) return null
        at = header.dataAt + (header.size.takeIf { it >= 0 } ?: return null).toInt()
        val segment = element(bytes, at) ?: return null
        if (segment.id != SEGMENT) return null
        at = segment.dataAt
        while (at < bytes.size) {
            val child = element(bytes, at) ?: return null
            if (child.id == CLUSTER) return null
            if (child.id == TRACKS) return tracks(bytes, child.dataAt, child.end(bytes.size))
            if (child.size < 0) return null
            at = child.dataAt + child.size.toInt()
        }
        return null
    }

    private fun tracks(bytes: ByteArray, from: Int, end: Int): Pair<Int, Int>? {
        var at = from
        while (at < end) {
            val entry = element(bytes, at) ?: return null
            if (entry.id == TRACK_ENTRY) {
                var inner = entry.dataAt
                while (inner < entry.end(end)) {
                    val field = element(bytes, inner) ?: break
                    if (field.id == VIDEO) {
                        var width = 0; var height = 0
                        var v = field.dataAt
                        while (v < field.end(end)) {
                            val pixel = element(bytes, v) ?: break
                            if (pixel.id == PIXEL_WIDTH) width = uint(bytes, pixel).toInt()
                            if (pixel.id == PIXEL_HEIGHT) height = uint(bytes, pixel).toInt()
                            if (pixel.size < 0) break
                            v = pixel.dataAt + pixel.size.toInt()
                        }
                        if (width > 0 && height > 0) return width to height
                    }
                    if (field.size < 0) break
                    inner = field.dataAt + field.size.toInt()
                }
            }
            if (entry.size < 0) return null
            at = entry.dataAt + entry.size.toInt()
        }
        return null
    }

    private class Element(val id: Long, val size: Long, val dataAt: Int) {
        fun end(limit: Int) = if (size < 0) limit else minOf(limit.toLong(), dataAt + size).toInt()
    }

    /** An element's id, size (-1 when unknown) and where its data starts, or null when it runs past [bytes]. */
    private fun element(bytes: ByteArray, at: Int): Element? {
        if (at >= bytes.size) return null
        val idLength = vintLength(bytes[at].toInt() and 0xFF).takeIf { it in 1..4 } ?: return null
        if (at + idLength >= bytes.size) return null
        var id = 0L
        for (i in 0 until idLength) id = (id shl 8) or (bytes[at + i].toLong() and 0xFF)
        val sizeAt = at + idLength
        val first = bytes[sizeAt].toInt() and 0xFF
        val sizeLength = vintLength(first).takeIf { it in 1..8 } ?: return null
        if (sizeAt + sizeLength > bytes.size) return null
        var size = (first and (0xFF shr sizeLength)).toLong()
        var allOnes = size == (0xFF shr sizeLength).toLong()
        for (i in 1 until sizeLength) {
            val b = bytes[sizeAt + i].toLong() and 0xFF
            size = (size shl 8) or b; if (b != 0xFFL) allOnes = false
        }
        return Element(id, if (allOnes) -1 else size, sizeAt + sizeLength)
    }

    private fun vintLength(first: Int): Int = (1..8).firstOrNull { first and (0x80 shr (it - 1)) != 0 } ?: 0

    private fun uint(bytes: ByteArray, element: Element): Long {
        var value = 0L
        for (i in 0 until element.size.toInt().coerceAtMost(8)) {
            if (element.dataAt + i >= bytes.size) break
            value = (value shl 8) or (bytes[element.dataAt + i].toLong() and 0xFF)
        }
        return value
    }

    // ---- MP4: moov → trak → tkhd (width and height, 16.16) ----

    internal sealed class Mp4 {
        class Found(val size: Pair<Int, Int>) : Mp4()
        /** The description (moov) comes after the video data, at [offset]. */
        class After(val offset: Long) : Mp4()
        object None : Mp4()
    }

    /** [moovOnly]: [bytes] start at the moov box itself (the second read). */
    internal fun mp4(bytes: ByteArray, moovOnly: Boolean = false): Mp4 {
        var at = 0L
        var sawFileType = moovOnly
        while (at + 8 <= bytes.size) {
            val (size, header) = box(bytes, at.toInt()) ?: return Mp4.None
            val type = String(bytes, at.toInt() + 4, 4, Charsets.ISO_8859_1)
            if (type == "ftyp") sawFileType = true
            if (!sawFileType) return Mp4.None
            when (type) {
                "moov" -> return mp4Size(bytes, (at + header).toInt(), minOf(bytes.size.toLong(), at + size).toInt())?.let { Mp4.Found(it) } ?: Mp4.None
                "mdat" -> return if (size > 0) Mp4.After(at + size) else Mp4.None
            }
            if (size <= 0) return Mp4.None
            at += size
        }
        return Mp4.None
    }

    /** A box's whole size (0 = to the end of the file) and its header's length, or null when it doesn't fit. */
    private fun box(bytes: ByteArray, at: Int): Pair<Long, Int>? {
        if (at + 8 > bytes.size) return null
        val small = int32(bytes, at)
        if (small == 1L) {
            if (at + 16 > bytes.size) return null
            return (int32(bytes, at + 8) shl 32 or int32(bytes, at + 12)) to 16
        }
        return small to 8
    }

    private fun mp4Size(bytes: ByteArray, from: Int, end: Int): Pair<Int, Int>? {
        var best: Pair<Int, Int>? = null
        var at = from
        while (at + 8 <= end) {
            val (size, header) = box(bytes, at) ?: break
            val type = String(bytes, at + 4, 4, Charsets.ISO_8859_1)
            if (type == "trak") {
                var inner = at + header
                val trakEnd = if (size <= 0) end else minOf(end.toLong(), at + size).toInt()
                while (inner + 8 <= trakEnd) {
                    val (innerSize, innerHeader) = box(bytes, inner) ?: break
                    if (String(bytes, inner + 4, 4, Charsets.ISO_8859_1) == "tkhd") {
                        val data = inner + innerHeader
                        val version = bytes.getOrNull(data)?.toInt() ?: break
                        val widthAt = data + if (version == 1) 88 else 76
                        if (widthAt + 8 <= bytes.size) {
                            val width = (int32(bytes, widthAt) shr 16).toInt(); val height = (int32(bytes, widthAt + 4) shr 16).toInt()
                            if (width > 0 && height > 0 && height > (best?.second ?: 0)) best = width to height
                        }
                    }
                    if (innerSize <= 0) break
                    inner += innerSize.toInt()
                }
            }
            if (size <= 0) break
            at += size.toInt()
        }
        return best
    }

    private fun int32(bytes: ByteArray, at: Int): Long =
        ((bytes[at].toLong() and 0xFF) shl 24) or ((bytes[at + 1].toLong() and 0xFF) shl 16) or
            ((bytes[at + 2].toLong() and 0xFF) shl 8) or (bytes[at + 3].toLong() and 0xFF)
}
