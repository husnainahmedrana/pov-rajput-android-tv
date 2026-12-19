package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.Collections

/**
 * MKVs whose opening seek head only points at a second seek head (at the end of the file) that lists the seek index
 * (Cues). Matroska allows the chain and mpv/VLC follow it; Media3 reads Cues only from the first seek head, finds none
 * and marks the video unseekable, so the seek bar can't even be reached (PlavioHD's Pixeldrain episodes, 2026-12-13).
 *
 * At the start of such a file this reads the second seek head (a few KB, one request) and rewrites the opening's one
 * entry to point at Cues instead: same element IDs' length and the same position width, so no byte after it moves.
 * Other files pass through untouched and cost nothing extra.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class MkvChainedIndex(private val upstream: DataSource, private val sideReads: DataSource.Factory) : DataSource {
    private var prefix = ByteArray(0)
    private var served = 0
    private var prefixLength = 0

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val length = upstream.open(dataSpec)
        prefix = ByteArray(0); prefixLength = 0; served = 0
        if (dataSpec.position != 0L) return length
        val want = if (length == C.LENGTH_UNSET.toLong()) HEAD_BYTES else minOf(HEAD_BYTES.toLong(), length).toInt()
        val head = ByteArray(want)
        var filled = 0
        while (filled < want) {
            val count = upstream.read(head, filled, want - filled)
            if (count == C.RESULT_END_OF_INPUT) break
            filled += count
        }
        prefix = head; prefixLength = filled
        // A patch worked out before is reused only for the same opening (a link could serve another file later).
        val chain = plan(head, filled)
        val patch = chain?.let { found ->
            patches[dataSpec.uri.toString()]?.takeIf { it.copy(cues = -1) == found }
                ?: runCatching { cuesFromSecondHead(dataSpec, found) }.getOrNull()?.let { found.copy(cues = it) }
        }
        if (patch != null && patch.fits()) {
            patch.applyTo(head, filled)
            patches[dataSpec.uri.toString()] = patch
            dev.pov.tv.DiagLog.i(TAG, "MKV seek index is listed only at the end; pointing the player at it (byte ${patch.segmentStart + patch.cues})")
        }
        return length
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

    /** The second seek head, read where the first one points; the Cues position it lists, or null. */
    private fun cuesFromSecondHead(spec: DataSpec, chain: Patch): Long? {
        val side = sideReads.createDataSource()
        try {
            val at = chain.segmentStart + chain.secondHead
            side.open(spec.buildUpon().setPosition(at).setLength(SECOND_HEAD_BYTES.toLong()).build())
            val bytes = ByteArray(SECOND_HEAD_BYTES)
            var filled = 0
            while (filled < bytes.size) {
                val count = side.read(bytes, filled, bytes.size - filled)
                if (count == C.RESULT_END_OF_INPUT) break
                filled += count
            }
            return seekEntries(bytes, 0, filled)?.firstOrNull { it.target == CUES }?.position
        } finally { runCatching { side.close() } }
    }

    /** Where in the opening the one entry pointing at another seek head sits, and where that head is. */
    internal data class Patch(val segmentStart: Long, val idValueAt: Int, val positionAt: Int, val positionWidth: Int,
                              val secondHead: Long, val cues: Long = -1) {
        fun fits() = cues >= 0 && positionWidth in 1..8 && (positionWidth == 8 || cues < (1L shl (8 * positionWidth)))
        fun applyTo(head: ByteArray, count: Int) {
            if (idValueAt + 4 > count || positionAt + positionWidth > count) return
            CUES_ID_BYTES.copyInto(head, idValueAt)
            for (i in 0 until positionWidth) head[positionAt + i] = (cues ushr (8 * (positionWidth - 1 - i))).toByte()
        }
    }

    internal class Entry(val target: Long, val position: Long, val idValueAt: Int, val idLength: Int, val positionAt: Int, val positionWidth: Int)

    internal class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = MkvChainedIndex(upstream.createDataSource(), upstream)
    }

    internal companion object {
        const val TAG = "PovMkv"
        const val HEAD_BYTES = 8 * 1024
        const val SECOND_HEAD_BYTES = 4 * 1024
        private const val EBML = 0x1A45DFA3L
        private const val SEGMENT = 0x18538067L
        private const val SEEK_HEAD = 0x114D9B74L
        private const val SEEK = 0x4DBBL
        private const val SEEK_ID = 0x53ABL
        private const val SEEK_POSITION = 0x53ACL
        private const val VOID = 0xECL
        private const val CRC = 0xBFL
        const val CUES = 0x1C53BB6BL
        private val CUES_ID_BYTES = byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B)
        /** Per link: the patch already worked out, so reopening at the start doesn't read the end again. */
        private val patches: MutableMap<String, Patch> = Collections.synchronizedMap(object : LinkedHashMap<String, Patch>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Patch>?) = size > 32
        })

        /** The chain in [head] (an MKV opening), or null when it has no such entry or already lists Cues. */
        fun plan(head: ByteArray, count: Int): Patch? {
            val ebml = element(head, 0, count) ?: return null
            if (ebml.id != EBML || ebml.size < 0) return null
            val segment = element(head, ebml.dataStart + ebml.size.toInt(), count) ?: return null
            if (segment.id != SEGMENT) return null
            var at = segment.dataStart
            // The first seek head sits before the first cluster, after at most a Void or CRC.
            while (at < count) {
                val child = element(head, at, count) ?: return null
                if (child.id == SEEK_HEAD) {
                    if (child.size < 0 || child.dataStart + child.size > count) return null
                    val entries = seekEntries(head, child.dataStart, child.dataStart + child.size.toInt()) ?: return null
                    if (entries.any { it.target == CUES }) return null
                    val next = entries.firstOrNull { it.target == SEEK_HEAD && it.idLength == 4 } ?: return null
                    return Patch(segment.dataStart.toLong(), next.idValueAt, next.positionAt, next.positionWidth, next.position)
                }
                if (child.id != VOID && child.id != CRC || child.size < 0) return null
                at = child.dataStart + child.size.toInt()
            }
            return null
        }

        /** The Seek entries of the seek head whose children run from [from] to [end] (or that starts at [from]). */
        fun seekEntries(bytes: ByteArray, from: Int, end: Int): List<Entry>? {
            var start = from; var stop = end
            element(bytes, from, end)?.takeIf { it.id == SEEK_HEAD && it.size >= 0 }?.let { head ->
                start = head.dataStart; stop = minOf(end, head.dataStart + head.size.toInt())
            }
            val entries = ArrayList<Entry>()
            var at = start
            while (at < stop) {
                val seek = element(bytes, at, stop) ?: break
                if (seek.size < 0) return null
                val seekEnd = seek.dataStart + seek.size.toInt()
                if (seek.id == SEEK) {
                    var target = -1L; var position = -1L; var idAt = -1; var idLength = 0; var positionAt = -1; var width = 0
                    var inner = seek.dataStart
                    while (inner < seekEnd) {
                        val field = element(bytes, inner, seekEnd) ?: break
                        if (field.size < 0 || field.dataStart + field.size > seekEnd) break
                        val value = (0 until field.size.toInt()).fold(0L) { acc, i -> (acc shl 8) or (bytes[field.dataStart + i].toLong() and 0xFF) }
                        if (field.id == SEEK_ID) { target = value; idAt = field.dataStart; idLength = field.size.toInt() }
                        if (field.id == SEEK_POSITION) { position = value; positionAt = field.dataStart; width = field.size.toInt() }
                        inner = field.dataStart + field.size.toInt()
                    }
                    if (target >= 0 && position >= 0) entries += Entry(target, position, idAt, idLength, positionAt, width)
                }
                at = seekEnd
            }
            return entries
        }

        internal class Element(val id: Long, /** -1: unknown size. */ val size: Long, val dataStart: Int)

        private fun element(b: ByteArray, at: Int, end: Int): Element? {
            if (at >= end) return null
            val idLength = vintLength(b[at]) ?: return null
            if (idLength > 4 || at + idLength > end) return null
            var id = 0L
            for (i in 0 until idLength) id = (id shl 8) or (b[at + i].toLong() and 0xFF)
            val sizeAt = at + idLength
            if (sizeAt >= end) return null
            val sizeLength = vintLength(b[sizeAt]) ?: return null
            if (sizeAt + sizeLength > end) return null
            var size = (b[sizeAt].toLong() and 0xFF) and ((0x80 shr (sizeLength - 1)) - 1).toLong()
            var allOnes = size == ((0x80 shr (sizeLength - 1)) - 1).toLong()
            for (i in 1 until sizeLength) {
                val next = b[sizeAt + i].toLong() and 0xFF
                if (next != 0xFFL) allOnes = false
                size = (size shl 8) or next
            }
            return Element(id, if (allOnes) -1 else size, sizeAt + sizeLength)
        }

        private fun vintLength(first: Byte): Int? {
            val value = first.toInt() and 0xFF
            for (length in 1..8) if (value and (0x80 shr (length - 1)) != 0) return length
            return null
        }
    }
}
