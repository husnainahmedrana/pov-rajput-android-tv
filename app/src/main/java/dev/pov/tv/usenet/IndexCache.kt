package dev.pov.tv.usenet

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * The video's seek index kept between plays. The player reads it (an MKV's Cues, an MP4's moov, a transport stream's
 * last timestamps) at every start, resume and replay, and on a far news server that took 3–8 s each time (2026-11-29).
 * What the player reads from the index's start on, straight through, is recorded and saved once it moves on; the next
 * play of the same link answers those reads from disk at once. Kept 14 days, like the NZB itself.
 *
 * The start is exact for an MKV whose SeekHead lists its Cues; otherwise ([LEARN]) it is the player's first read in
 * the file's last stretch, and saved with the bytes.
 */
internal class IndexCache private constructor(
    private val source: ByteSource,
    private val file: File,
    @Volatile private var indexStart: Long,
    /** Saved bytes from [indexStart] on (empty: nothing saved yet, so this play records them). */
    private val saved: ByteArray,
    private val log: (String) -> Unit,
) : ByteSource {
    override val size: Long get() = source.size
    private val lock = Any()
    private val recorded = if (saved.isEmpty()) ByteArrayOutputStream() else null
    @Volatile private var full = false
    @Volatile private var written = false

    override fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int {
        if (saved.isNotEmpty() && position >= indexStart && position < indexStart + saved.size) {
            val at = (position - indexStart).toInt()
            val count = minOf(length, saved.size - at)
            System.arraycopy(saved, at, target, offset, count)
            return count
        }
        val count = source.read(position, target, offset, length)
        val record = recorded ?: return count
        if (count <= 0 || written) return count
        var save = false
        synchronized(lock) {
            // Not known yet: the player's first read in the file's last stretch is where its index starts.
            if (indexStart == LEARN && position >= size - LEARN_TAIL && position > size / 2) indexStart = position
            val start = indexStart
            when {
                start < 0 -> Unit
                // Only reads that carry on straight from what is recorded: the index is one run of bytes.
                position == start + record.size() -> if (record.size() + count > MAX_BYTES) full = true else record.write(target, offset, count)
                // The player has moved on from the index: keep what it read now, not only when the stream closes.
                record.size() >= MIN_BYTES && (position < start || position > start + record.size()) -> save = true
            }
        }
        if (save) save()
        return count
    }

    override fun prefetch(position: Long, length: Long, urgent: Boolean) {
        // What is saved needs no download.
        if (saved.isNotEmpty() && position >= indexStart && position + length <= indexStart + saved.size) return
        source.prefetch(position, length, urgent)
    }

    private fun save() {
        val bytes = recorded ?: return
        val (start, data) = synchronized(lock) {
            if (written) return
            written = true
            indexStart to bytes.toByteArray()
        }
        if (start < 0 || data.size < MIN_BYTES) return
        runCatching {
            file.parentFile?.mkdirs()
            val temp = File(file.path + ".tmp")
            DataOutputStream(temp.outputStream().buffered()).use { out ->
                out.writeInt(MAGIC); out.writeLong(source.size); out.writeLong(start); out.writeInt(data.size); out.write(data)
            }
            if (!temp.renameTo(file)) { file.delete(); temp.renameTo(file) }
            file.parentFile?.listFiles()?.filter { it.name.endsWith(".idx") }?.sortedByDescending { it.lastModified() }
                ?.drop(KEEP_FILES)?.forEach { it.delete() }
            log("seek index kept for the next play: ${data.size / 1024} KB")
        }
    }

    override fun close() {
        save()
        source.close()
    }

    companion object {
        /** The index's start isn't known in advance: learnt from the player's first read near the end. */
        const val LEARN = -2L
        private const val MAGIC = 0x4E425849           // "NBXI"
        private const val MIN_BYTES = 16 * 1024
        /** An index past this (a 4K remux's Cues reach ~15 MB) isn't kept whole; the start of it still is. */
        private const val MAX_BYTES = 32 * 1024 * 1024
        /** Where a learnt index may start: within the file's last stretch (an MP4's moov, a TS's final timestamps). */
        private const val LEARN_TAIL = 64L * 1024 * 1024
        private const val KEEP_FILES = 40
        private const val KEEP_MS = 14L * 24 * 60 * 60 * 1000

        /** Whether this link's index is saved and fresh (the opening then needn't fetch it). */
        fun saved(cache: File?, key: String): Boolean = cache != null &&
            File(File(cache, "usenet-index"), "$key.idx").let { it.isFile && System.currentTimeMillis() - it.lastModified() <= KEEP_MS }

        /**
         * [source] with its index served from disk when this link was played before (or recorded this time). [key]
         * names the link (a season pack's episodes differ). [indexStart]: the index's byte position, [LEARN], or
         * -1 to leave the source as it is.
         */
        fun wrap(source: ByteSource, indexStart: Long, cache: File?, key: String, log: (String) -> Unit = {}): ByteSource {
            if (cache == null || indexStart == -1L || indexStart >= source.size) return source
            val file = File(File(cache, "usenet-index"), "$key.idx")
            var start = indexStart
            val saved = runCatching {
                if (!file.isFile || System.currentTimeMillis() - file.lastModified() > KEEP_MS) null
                else DataInputStream(file.inputStream().buffered()).use { input ->
                    if (input.readInt() != MAGIC || input.readLong() != source.size) null
                    else {
                        val at = input.readLong()
                        // An exact start must match; a learnt one comes from the file.
                        if (indexStart != LEARN && at != indexStart) null
                        else { start = at; ByteArray(input.readInt().coerceIn(0, MAX_BYTES)).also { input.readFully(it) } }
                    }
                }
            }.getOrNull() ?: ByteArray(0)
            if (saved.isEmpty()) start = indexStart
            else { file.setLastModified(System.currentTimeMillis()); log("seek index from the last play: ${saved.size / 1024} KB, no download") }
            return IndexCache(source, file, start, saved, log)
        }
    }
}
