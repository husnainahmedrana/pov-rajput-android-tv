package dev.pov.tv.usenet

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import java.nio.channels.SeekableByteChannel
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile

/** Reads the archive over NNTP; only decoded video is spooled locally, never archive entry paths. */
internal object SevenZipMedia {
    private const val RESERVE = 64L * 1024 * 1024
    private val videos = setOf("mkv", "mp4", "avi", "m2ts", "ts", "wmv", "mov", "mpg", "mpeg", "m4v", "webm")

    /** [wanted]: a season pack's entry name test (the episode's file); null plays the biggest video. */
    fun open(source: ByteSource, cache: File?, password: String? = null, log: (String) -> Unit = {}, wanted: ((String) -> Boolean)? = null): UsenetMedia.Opened {
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        var archive: SevenZFile? = null
        var spool: File? = null
        try {
            val channel = SourceChannel(source)
            archive = FastSha256.during { SevenZFile.builder().setSeekableByteChannel(channel)
                .setMaxMemoryLimitKiB(64 * 1024).setPassword(password).get() }
            log("7z: directory read in ${ms()} ms (${channel.readCalls} reads), ${archive.entries.count()} entries")
            archivesInside(source, archive, channel, log, wanted, cache, password)?.let { return it }
            val candidates = archive.entries.filter { !it.isDirectory && it.name.orEmpty().substringAfterLast('.').lowercase() in videos &&
                (wanted == null || wanted(it.name.orEmpty().substringAfterLast('/'))) }
            val entry = ArchiveVideo.best(candidates, { it.name.orEmpty() }, { it.size }) ?: throw IOException(if (wanted != null) L10n.tr(R.string.t_season_pack_entry_not_found, "This season pack's archive doesn't start with the episode, so it can't be played. Choose another link.")
                    else L10n.tr(R.string.t_the_7z_archive_contains_no_video, "The 7z archive contains no video."))
            if (entry.size <= 0) throw IOException(L10n.tr(R.string.t_the_7z_video_is_empty, "The 7z video is empty."))
            SevenZipAes.open(source, archive, entry, password)?.also { log("7z: encrypted video, key ready at ${ms()} ms") }?.let { direct ->
                try {
                    // Long enough for a second MPEG-TS/M2TS sync byte: a wrong password must not pass as a video.
                    val head = ByteArray(minOf(256L, entry.size).toInt())
                    var count = 0
                    while (count < head.size) {
                        val n = direct.read(count.toLong(), head, count, head.size - count)
                        if (n <= 0) break
                        count += n
                    }
                    if (!UsenetMedia.looksLikeVideo(head.copyOf(count)))
                        throw IOException(L10n.tr(R.string.t_the_supplied_7z_password_could_not, "The supplied 7z password could not unlock a recognizable video."))
                    log("7z: first bytes checked at ${ms()} ms")
                    // The seek index (exactly, for an MKV) and the opening, ahead of the player, as for a plain file.
                    return UsenetMedia.warmIndex(UsenetMedia.Opened(direct, entry.name, "7z · encrypted · direct"), log)
                } catch (error: Exception) { direct.close(); throw error }
            }
            val readsBefore = channel.readCalls
            val input = archive.getInputStream(entry)
            val methods = entry.contentMethods?.toList().orEmpty()
            // A COPY-only stream with no data consumed while opening starts at the channel's current
            // position. Solid entries requiring earlier bytes to be skipped use the conservative cache path.
            if (methods.isNotEmpty() && methods.all { it.method == org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY }
                && channel.readCalls == readsBefore) {
                val start = channel.position()
                if (start < 0 || entry.size > source.size - start) throw IOException(L10n.tr(R.string.t_the_stored_7z_video_exceeds_the, "The stored 7z video exceeds the archive size."))
                log("7z: stored video ready at ${ms()} ms")
                // The video is usually not the archive's last entry, so the set's own tail isn't its end: its seek index
                // and its opening are fetched now, through Stored.prefetch.
                return UsenetMedia.warmIndex(UsenetMedia.Opened(Stored(source, archive, start, entry.size), entry.name, "7z · direct"), log)
            }
            if (cache == null) throw IOException(L10n.tr(R.string.t_compressed_7z_playback_needs_a_temporary, "Compressed 7z playback needs a temporary cache directory."))
            val directory = File(cache, "usenet-decoded")
            if (!directory.isDirectory && !directory.mkdirs()) throw IOException(L10n.tr(R.string.t_can_t_create_the_7z_playback, "Can't create the 7z playback cache."))
            // One playback session owns this directory. Remove leftovers from a killed process.
            directory.listFiles()?.filter { it.name.startsWith("video-") && it.name.endsWith(".tmp") }?.forEach { it.delete() }
            if (entry.size > (directory.usableSpace - RESERVE).coerceAtLeast(0))
                throw IOException(L10n.tr(R.string.t_7z_playback_needs_1f_gb_of, "7z playback needs %.1f GB of free temporary storage. Choose a smaller release or a plain video.").format(entry.size / 1e9 + RESERVE / 1e9))
            spool = File.createTempFile("video-", ".tmp", directory)
            val decoded = Decoded(source, archive, input, spool, entry.size)
            return UsenetMedia.Opened(decoded, entry.name, "7z · temporary cache · forward seeks may buffer")
        } catch (error: Exception) {
            try { archive?.close() } finally { source.close(); spool?.delete() }
            if (error is org.apache.commons.compress.PasswordRequiredException)
                throw IOException(L10n.tr(R.string.t_this_7z_release_needs_a_password, "This 7z release needs a password, but its NZB did not provide one."), error)
            throw IOException(L10n.tr(R.string.t_7z_playback_x, "7z playback: %1\$s", error.message ?: "this archive could not be opened"), error)
        }
    }

    /** Random access to unchanged archive bytes. NNTP still validates each article's yEnc checksum. */
    /**
     * A 7z whose real content is another archive (RAR volumes, a 7z) beside a sample: the archive inside is opened,
     * not the sample. Two Stolen (2023) releases played a 17 MB sample and a 21 MB one, or failed resuming past its
     * end (2026-12-13). Only when the archives hold far more than any video beside them, and every entry is stored
     * (COPY): stored entries lie end to end in the 7z, so each one's place is the first's plus the sizes before it.
     * A wrong place can't play wrong bytes: the inner archive's own headers must read as one, or opening fails.
     */
    private fun archivesInside(source: ByteSource, archive: SevenZFile, channel: SourceChannel, log: (String) -> Unit,
                               wanted: ((String) -> Boolean)?, cache: File?, password: String?): UsenetMedia.Opened? {
        val data = archive.entries.filter { !it.isDirectory && it.hasStream() && it.size > 0 }
        fun leaf(entry: SevenZArchiveEntry) = entry.name.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        val inner = data.filter { NestedArchive.isArchiveName(leaf(it)) }
        if (inner.isEmpty()) return null
        val video = data.filter { leaf(it).substringAfterLast('.').lowercase() in videos && !ArchiveVideo.isExtra(it.name.orEmpty()) }.maxOfOrNull { it.size } ?: 0L
        val held = inner.sumOf { it.size }
        if (held < video * 4) return null
        val copy = org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY
        // Where the first stored entry starts: where the channel stands once it is opened, before any of it is read.
        val before = channel.readCalls
        archive.getInputStream(data[0])
        if (channel.readCalls != before) return null
        val base = channel.position()
        // The library lists an entry's methods once it's opened (and only for some); any it lists must be COPY.
        // Compressed bytes would also fail the inner archive's header check, so an unlisted one can't play wrong bytes.
        val listed = data.map { it.contentMethods?.toList().orEmpty() }.filter { it.isNotEmpty() }
        if (listed.isEmpty() || listed.any { methods -> methods.any { it.method != copy } }) {
            log("7z holds archives, but compressed: playing what it holds beside them"); return null
        }
        if (base < 0 || base + data.sumOf { it.size } > source.size) return null
        val starts = HashMap<SevenZArchiveEntry, Long>()
        var at = base
        for (entry in data) { starts[entry] = at; at += entry.size }
        val files = inner.map { entry ->
            val pieces = piecesOf(source, starts.getValue(entry), entry.size) ?: return null
            NestedArchive.Stored(leaf(entry), entry.size, pieces, stored = true, encrypted = false)
        }
        log("7z holds archives, not a video (${inner.size} of ${data.size} files, ${held / 1_000_000} MB; biggest video ${video / 1_000_000} MB): opening the archive inside")
        return PeekReads.headersOnly { NestedArchive.openFiles(files, log, wanted, cache, password, outer = "7z") }
    }

    /** [length] bytes at [offset] of [source], as pieces of the Usenet volumes under it; null when it isn't made of them. */
    private fun piecesOf(source: ByteSource, offset: Long, length: Long): List<VolumeSet.Piece>? = when (source) {
        is VolumeSet -> NestedArchive.slice(source.pieces(), offset, length)
        is UsenetStream -> listOf(VolumeSet.Piece(source, offset, length))
        else -> null
    }

    private class Stored(private val source: ByteSource, private val archive: SevenZFile,
                         private val start: Long, override val size: Long) : ByteSource {
        @Volatile private var closed = false
        override fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int {
            if (closed) throw IOException(L10n.tr(R.string.t_the_7z_stream_is_closed, "The 7z stream is closed."))
            require(position >= 0 && offset >= 0 && length >= 0 && offset <= target.size - length)
            if (length == 0) return 0
            if (position >= size) return -1
            val got = source.read(start + position, target, offset, minOf(length.toLong(), size - position).toInt())
            if (got < 0) throw IOException(L10n.tr(R.string.t_the_stored_7z_video_ended_early, "The stored 7z video ended early."))
            return got
        }
        override fun prefetch(position: Long, length: Long, urgent: Boolean) {
            if (position < 0 || length <= 0 || position >= size) return
            source.prefetch(start + position, minOf(length, size - position), urgent)
        }
        override fun close() { closed = true; try { archive.close() } finally { source.close() } }
    }

    /** On-demand extraction: no whole-file RAM buffer and no download worker left running after Stop. */
    private class Decoded(
        private val source: ByteSource, private val archive: SevenZFile, private val input: InputStream,
        private val file: File, override val size: Long
    ) : ByteSource {
        private val lock = Any()
        private val output = RandomAccessFile(file, "rw")
        private val buffer = ByteArray(256 * 1024)
        private var decoded = 0L
        private var failure: IOException? = null
        @Volatile private var closed = false

        override fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int = synchronized(lock) {
            if (closed) throw IOException(L10n.tr(R.string.t_the_7z_stream_is_closed, "The 7z stream is closed."))
            failure?.let { throw it }
            require(position >= 0 && offset >= 0 && length >= 0 && offset <= target.size - length)
            if (length == 0) return@synchronized 0
            if (position >= size) return@synchronized -1
            val count = minOf(length.toLong(), size - position).toInt()
            val end = position + count
            try {
                while (decoded < end) {
                    if (closed) throw IOException(L10n.tr(R.string.t_the_7z_stream_is_closed, "The 7z stream is closed."))
                    if (file.parentFile!!.usableSpace < RESERVE) throw IOException(L10n.tr(R.string.t_not_enough_free_storage_for_the, "Not enough free storage for the 7z playback cache."))
                    val got = input.read(buffer, 0, minOf(buffer.size.toLong(), end - decoded).toInt())
                    if (got <= 0) throw IOException(L10n.tr(R.string.t_the_7z_video_ended_before_its, "The 7z video ended before its stated size."))
                    output.seek(decoded); output.write(buffer, 0, got); decoded += got
                }
                output.seek(position); output.readFully(target, offset, count)
                count
            } catch (error: IOException) { failure = error; throw error }
        }

        override fun close() {
            closed = true
            source.close() // Interrupt a blocked NNTP read before waiting for the decoder lock.
            synchronized(lock) {
                try { archive.close() } finally { try { output.close() } finally { file.delete() } }
            }
        }
    }

    private class SourceChannel(private val source: ByteSource) : SeekableByteChannel {
        var readCalls = 0L; private set
        private var at = 0L
        private var open = true
        private val buffer = ByteArray(64 * 1024)
        private fun checkOpen() { if (!open) throw ClosedChannelException() }
        override fun isOpen() = open
        override fun position(): Long { checkOpen(); return at }
        override fun position(newPosition: Long): SeekableByteChannel {
            checkOpen(); require(newPosition >= 0); at = newPosition; return this
        }
        override fun size(): Long { checkOpen(); return source.size }
        override fun read(dst: ByteBuffer): Int {
            checkOpen()
            if (!dst.hasRemaining()) return 0
            readCalls++
            val got = source.read(at, buffer, 0, minOf(buffer.size, dst.remaining()))
            if (got > 0) { dst.put(buffer, 0, got); at += got }
            return got
        }
        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()
        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()
        override fun close() { open = false; source.close() }
    }
}
