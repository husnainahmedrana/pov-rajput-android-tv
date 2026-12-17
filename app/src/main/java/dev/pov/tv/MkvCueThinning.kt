package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * Thins a bloated MKV seek index (Cues) before the player reads it.
 *
 * Some remuxes list a seek point for nearly every frame: a 23.7 GB Offcloud remux had a 16.5 MB index, and the TCL spent
 * ~11 s on it before the first picture (2026-12-17). When the player opens the file where its index starts, the whole
 * index is read here; if it holds far more than [MAX_PER_SECOND] points a second, every point less than
 * [MIN_GAP_MS] after the last kept one is left out, and the freed bytes become a Void element, so the index keeps its size
 * and no byte after it moves. A seek then starts at most a second before the chosen moment and the player decodes up to it.
 * Anything unexpected (an unknown layout, a short read, a huge index) leaves the index exactly as it was.
 *
 * Cue times are taken as milliseconds: Matroska's default timecode scale, which mkvmerge and ffmpeg write.
 */
@UnstableApi
internal class MkvCueThinning(private val upstream: DataSource) : DataSource {
    private var prefix = ByteArray(0)
    private var prefixLength = 0
    private var served = 0

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val length = upstream.open(dataSpec)
        prefix = ByteArray(0); prefixLength = 0; served = 0
        // The index is read where the seek head points: a fresh open past the start, to the end of the file.
        if (dataSpec.position <= 0L || dataSpec.length != C.LENGTH_UNSET.toLong() || dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) return length
        val head = ByteArray(HEADER_MAX)
        val got = fill(head, 0, HEADER_MAX)
        prefix = head; prefixLength = got
        val header = cuesHeader(head, got) ?: return length
        val total = header.first + header.second
        if (header.second < MIN_BYTES || total > MAX_BYTES) return length
        // The whole index, then a thinned copy in its place (or the original when thinning doesn't apply).
        val started = android.os.SystemClock.elapsedRealtime()
        val whole = head.copyOf(total.toInt())
        val read = got + fill(whole, got, total.toInt() - got)
        prefix = whole; prefixLength = read
        if (read < total) return length
        val readMs = android.os.SystemClock.elapsedRealtime() - started
        val thinned = runCatching { thin(whole) }.getOrNull()
        DiagLog.i(TAG) { "MKV index ${whole.size / 1024} KB read in $readMs ms" +
            (thinned?.let { ", thinned ${it.second} → ${it.third} seek points" } ?: ", left as it is") }
        if (thinned != null) prefix = thinned.first
        return length
    }

    private fun fill(target: ByteArray, from: Int, count: Int): Int {
        var filled = 0
        while (filled < count) {
            val n = upstream.read(target, from + filled, count - filled)
            if (n == C.RESULT_END_OF_INPUT) break
            filled += n
        }
        return filled
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (served < prefixLength) {
            val count = minOf(length, prefixLength - served)
            System.arraycopy(prefix, served, buffer, offset, count)
            served += count
            return count
        }
        return upstream.read(buffer, offset, length)
    }

    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun close() { prefix = ByteArray(0); prefixLength = 0; served = 0; upstream.close() }

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = MkvCueThinning(upstream.createDataSource())
    }

    internal companion object {
        const val TAG = "PovStart"
        private const val CUES_ID = 0x1C53BB6BL
        private const val CUE_POINT_ID = 0xBBL
        private const val CUE_TIME_ID = 0xB3L
        private const val VOID_ID = 0xEC
        /** Cues ID (4 bytes) and the longest size field (8). */
        private const val HEADER_MAX = 12
        /** Smaller indexes are normal and left alone. */
        const val MIN_BYTES = 1L * 1024 * 1024
        /** Larger ones aren't held in memory; the player reads them as they are. */
        const val MAX_BYTES = 64L * 1024 * 1024
        /** A normal index has about one point a second or two; more than this is bloated. */
        const val MAX_PER_SECOND = 3.0
        /** Kept points are at least this far apart (ms). */
        const val MIN_GAP_MS = 1_000L

        /** The Cues element starting [bytes]: its header length and content size, or null when it isn't one. */
        fun cuesHeader(bytes: ByteArray, count: Int): Pair<Int, Long>? {
            if (count < 5 || readId(bytes, 0, count)?.let { it.first == CUES_ID && it.second == 4 } != true) return null
            val size = readSize(bytes, 4, count) ?: return null
            if (size.first < 0) return null
            return (4 + size.second) to size.first
        }

        /**
         * [cues]: a whole Cues element. Returns the thinned element (same length, written into [cues] itself) with the
         * counts before and after, or null (with [cues] unchanged) when it isn't bloated or isn't laid out as expected.
         */
        fun thin(cues: ByteArray): Triple<ByteArray, Int, Int>? {
            val (headerLength, size) = cuesHeader(cues, cues.size) ?: return null
            val end = headerLength + size
            if (end != cues.size.toLong()) return null
            // Every child must be a CuePoint with a time: anything else and the index is left alone.
            val points = ArrayList<Triple<Int, Int, Long>>()
            var at = headerLength
            while (at < end) {
                val id = readId(cues, at, cues.size) ?: return null
                val length = readSize(cues, at + id.second, cues.size) ?: return null
                if (id.first != CUE_POINT_ID || length.first < 0) return null
                val dataStart = at + id.second + length.second
                val next = dataStart + length.first
                if (next > end) return null
                val time = cueTime(cues, dataStart, next.toInt()) ?: return null
                points += Triple(at, next.toInt(), time)
                at = next.toInt()
            }
            if (points.size < 2) return null
            val span = points.last().third - points.first().third
            if (span <= 0 || points.size <= span / 1000.0 * MAX_PER_SECOND) return null
            // Which points stay, and whether the rest leaves room for the Void element, before anything is changed.
            var last = Long.MIN_VALUE
            val keep = BooleanArray(points.size) { index ->
                val time = points[index].third
                (index == 0 || index == points.lastIndex || time - last >= MIN_GAP_MS).also { if (it) last = time }
            }
            val keptBytes = points.indices.filter { keep[it] }.sumOf { points[it].second - points[it].first }
            val gap = end.toInt() - headerLength - keptBytes
            if (gap < 9) return null
            // In place: kept points only move towards the start, so one array is enough (a 24 MB index needs no second copy).
            val result = cues
            var written = headerLength
            var kept = 0
            points.forEachIndexed { index, (from, to, _) ->
                if (keep[index]) { System.arraycopy(cues, from, result, written, to - from); written += to - from; kept++ }
            }
            result[written] = VOID_ID.toByte()
            result[written + 1] = 0x01
            val voidSize = (gap - 9).toLong()
            for (n in 0 until 7) result[written + 2 + n] = (voidSize ushr (8 * (6 - n))).toByte()
            java.util.Arrays.fill(result, written + 9, end.toInt(), 0)
            return Triple(result, points.size, kept)
        }

        private fun cueTime(b: ByteArray, from: Int, end: Int): Long? {
            var at = from
            while (at < end) {
                val id = readId(b, at, end) ?: return null
                val length = readSize(b, at + id.second, end) ?: return null
                val dataStart = at + id.second + length.second
                if (length.first < 0 || dataStart + length.first > end) return null
                if (id.first == CUE_TIME_ID) {
                    if (length.first !in 1..8) return null
                    var value = 0L
                    for (i in 0 until length.first.toInt()) value = (value shl 8) or (b[dataStart + i].toLong() and 0xFF)
                    return value
                }
                at = (dataStart + length.first).toInt()
            }
            return null
        }

        /** An element ID (kept with its marker bits) and its length in bytes. */
        private fun readId(b: ByteArray, at: Int, end: Int): Pair<Long, Int>? {
            if (at >= end) return null
            val length = vintLength(b[at]) ?: return null
            if (length > 4 || at + length > end) return null
            var value = 0L
            for (i in 0 until length) value = (value shl 8) or (b[at + i].toLong() and 0xFF)
            return value to length
        }

        /** An element size (-1 for unknown) and the length of its field. */
        private fun readSize(b: ByteArray, at: Int, end: Int): Pair<Long, Int>? {
            if (at >= end) return null
            val length = vintLength(b[at]) ?: return null
            if (at + length > end) return null
            var value = (b[at].toLong() and 0xFF) and (0xFF shr length).toLong()
            var allOnes = value == (0xFF shr length).toLong()
            for (i in 1 until length) {
                val byte = b[at + i].toLong() and 0xFF
                value = (value shl 8) or byte
                if (byte != 0xFFL) allOnes = false
            }
            return (if (allOnes) -1L else value) to length
        }

        private fun vintLength(first: Byte): Int? {
            val v = first.toInt() and 0xFF
            if (v == 0) return null
            var length = 1
            var mask = 0x80
            while (v and mask == 0) { mask = mask shr 1; length++ }
            return length
        }
    }
}
