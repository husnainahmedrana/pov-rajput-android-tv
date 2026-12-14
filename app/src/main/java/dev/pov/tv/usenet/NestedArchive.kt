package dev.pov.tv.usenet

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.io.IOException
import java.util.Locale

/**
 * A release whose RAR set holds another archive instead of the video: RAR volumes inside RAR (a scene release repacked
 * by an uploader), or a 7z (one file or split .7z.001 parts) inside RAR. Both must be stored, not compressed.
 *
 * Every outer volume's headers say where each stored file's bytes lie in the volumes. An inner RAR is then read through
 * those pieces to find its video, and the video's pieces are mapped back to the outer volumes: playback reads one plain
 * [VolumeSet] over the downloaded volumes, with the same read-ahead, seeking and volume hand-over as any RAR release.
 * An inner 7z is read through the outer pieces by the 7z reader, as a split 7z set is.
 */
internal object NestedArchive {
    /** One file stored in the outer set, and where its bytes lie in the outer volumes, in order. */
    class Stored(val name: String, val size: Long, val pieces: List<VolumeSet.Piece>, val stored: Boolean, val encrypted: Boolean)

    private val SEVEN_ZIP = Regex("(?i)\\.7z(\\.\\d{3})?$")
    private val PART_NUMBER = Regex("\\.(\\d{3})$")

    /** Whether a file in a RAR set is itself an archive volume (named .rar, .r00, .part01.rar, .7z, .7z.001). */
    fun isArchiveName(name: String) = UsenetMedia.rarOrder(name) != null || SEVEN_ZIP.containsMatchIn(name)

    /** A sample may fill the first volume or sit beside the real archive. Keep ordinary opens cheap. */
    fun needsLayout(entries: List<Rar.Entry>, count: Int): Boolean {
        val videos = entries.filter { isVideo(it.name) }
        return videos.all { ArchiveVideo.isExtra(it.name) } &&
            (entries.any { isArchiveName(it.name) } || (videos.isNotEmpty() && count > 1))
    }

    /**
     * Opens the video inside a nested set. [volumes] are the outer RAR volumes in order; [ready] the streams already made
     * for some of them (by index). All outer volume headers are read side by side: about one article per volume.
     */
    fun open(volumes: List<NzbFile>, ready: Map<Int, UsenetStream>, stream: (NzbFile, Boolean) -> UsenetStream,
             log: (String) -> Unit, wanted: ((String) -> Boolean)?, cache: java.io.File?, password: String?): UsenetMedia.Opened {
        val streams = volumes.mapIndexed { index, file -> ready[index] ?: stream(file, index == 0 || index == volumes.lastIndex) }
        try {
            streams.forEach { it.begin() }
            val files = layout(streams)
            log("nested archive: the RAR set holds " + files.take(12).joinToString(" | ") { "${it.name} (${it.size} bytes)" } +
                if (files.size > 12) " | … ${files.size} files" else "")
            val direct = ArchiveVideo.best(files.filter { isVideo(it.name) && (wanted == null || wanted(it.name)) },
                { it.name }, { it.size })
            val hasArchive = files.any { isArchiveName(it.name) }
            if (wanted != null && direct == null && !hasArchive)
                throw UnsupportedSetException(L10n.tr(R.string.t_season_pack_entry_not_found, "This season pack's archive doesn't start with the episode, so it can't be played. Choose another link."))
            val opened = if (direct != null && (!ArchiveVideo.isExtra(direct.name) || !hasArchive)) {
                if (direct.encrypted) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_password_protected, "This set is password-protected."))
                if (!direct.stored) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_compressed_so_it, "This set is compressed, so it can't be streamed."))
                UsenetMedia.warmIndex(UsenetMedia.Opened(VolumeSet(direct.size, direct.pieces), direct.name, "RAR"), log)
            } else openFiles(files, log, wanted, cache, password)
            // Volumes holding nothing the video needs (an .nfo, a sample's) are let go.
            val used = (opened.source as? VolumeSet)?.volumes()
            if (used != null) streams.filter { it !in used }.forEach { it.close() }
            return opened
        } catch (error: Exception) {
            streams.forEach { it.close() }
            throw error
        }
    }

    /**
     * How many volumes' headers are read side by side. Each waits on 2–3 single articles one after another (~0.5–1.5 s
     * each at 160–250 ms ping), so 8 at a time took a 31-volume set ~4 rounds; a server-side engine opened the same set
     * in 6.6 s reading them all at once (2026-12-12).
     */
    private const val HEADER_READERS = 32

    /** Every file stored across [volumes], read from all their headers at once. */
    internal fun layout(volumes: List<UsenetStream>): List<Stored> {
        val workers = java.util.concurrent.Executors.newFixedThreadPool(minOf(HEADER_READERS, volumes.size).coerceAtLeast(1)) { work ->
            Thread(work, "nested-archive-headers").apply { isDaemon = true }
        }
        val listed = try {
            // Each volume's headers are a few small reads far apart (one per inner volume, ~200 MB apart): read as peeks,
            // not seeks, and let go of once read. As seeks each asked 20–46 articles and kept them: 31 volumes held ~1 GB
            // and the app ran out of memory, and the queue made the opening take ~60 s (In Waves, 2026-12-12).
            volumes.map { volume -> workers.submit(java.util.concurrent.Callable {
                try { PeekReads.headersOnly { volume.prepare(); Rar.entries(volume, limit = 400) } }
                finally { volume.releaseWhenDone() }
            }) }.map { it.get() }
        } catch (error: java.util.concurrent.ExecutionException) {
            throw (error.cause as? IOException) ?: IOException(error.cause?.message ?: "The set's headers can't be read.", error.cause)
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt(); throw java.io.InterruptedIOException("Opening was cancelled.")
        } finally { workers.shutdownNow() }
        return layout(volumes, listed)
    }

    /** The files [listed] (each volume's entries) describe, with their pieces in [volumes]. */
    internal fun layout(volumes: List<UsenetStream>, listed: List<List<Rar.Entry>>): List<Stored> {
        val files = ArrayList<Stored>()
        var first: Rar.Entry? = null
        var pieces = ArrayList<VolumeSet.Piece>()
        fun finish() {
            val entry = first ?: return
            // A stored file's pieces add up to its size; the last one is cut to it in case a volume states more.
            var left = entry.unpackedSize
            val cut = pieces.mapNotNull { piece -> if (left <= 0) null else VolumeSet.Piece(piece.volume, piece.offset, minOf(piece.length, left)).also { left -= it.length } }
            if (left > 0 && entry.stored) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_is_incomplete, "The set is incomplete."))
            files += Stored(entry.name, entry.unpackedSize, cut, entry.stored, entry.encrypted)
            first = null; pieces = ArrayList()
        }
        listed.forEachIndexed { index, entries ->
            for (entry in entries) {
                if (entry.splitBefore) {
                    if (first?.name != entry.name) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_s_parts_don_t, "The set's parts don't follow one another."))
                } else { finish(); first = entry }
                pieces += VolumeSet.Piece(volumes[index], entry.dataOffset, entry.packedSize)
                if (!entry.splitAfter) finish()
            }
        }
        finish()
        return files
    }

    /** The inner archive among [files]: its biggest RAR set or 7z, opened through the outer pieces. */
    internal fun openFiles(files: List<Stored>, log: (String) -> Unit, wanted: ((String) -> Boolean)?, cache: java.io.File?, password: String?, outer: String = "RAR"): UsenetMedia.Opened {
        val rarSet = files.mapNotNull { file -> UsenetMedia.rarOrder(file.name.substringAfterLast('/').substringAfterLast('\\'))?.let { Triple(it.first, it.second, file) } }
            .groupBy { it.first }.values.maxByOrNull { set -> set.sumOf { it.third.size } }?.sortedBy { it.second }?.map { it.third }.orEmpty()
        val sevenSet = files.filter { SEVEN_ZIP.containsMatchIn(it.name) }
            .groupBy { it.name.lowercase(Locale.ROOT).replace(PART_NUMBER, "") }.values
            .maxByOrNull { set -> set.sumOf { it.size } }?.sortedBy { PART_NUMBER.find(it.name)?.groupValues?.get(1)?.toInt() ?: 0 }.orEmpty()
        val inner = if (sevenSet.sumOf { it.size } > rarSet.sumOf { it.size }) sevenSet else rarSet
        if (inner.isEmpty()) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_holds_no_file, "The set holds no file."))
        if (inner.any { it.encrypted }) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_password_protected, "This set is password-protected."))
        if (inner.any { !it.stored }) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_compressed_so_it, "This set is compressed, so it can't be streamed."))
        if (inner === sevenSet) {
            val all = inner.flatMap { it.pieces }
            log("nested archive: 7z in $outer · ${inner.size} part(s) · ${inner.sumOf { it.size }} bytes")
            val opened = SevenZipMedia.open(VolumeSet(inner.sumOf { it.size }, all), cache, password, log, wanted)
            return UsenetMedia.Opened(opened.source, opened.name, "7z in $outer · ${opened.kind}", opened.indexStart)
        }
        return openRar(inner, log, wanted, outer)
    }

    /** The video in an inner RAR set ([volumes] in order), as pieces of the outer volumes. */
    internal fun openRar(parts: List<Stored>, log: (String) -> Unit, wanted: ((String) -> Boolean)?, outer: String = "RAR"): UsenetMedia.Opened {
        val all = parts.map { VolumeSet(it.size, it.pieces) }
        var start = 0
        var entries = Rar.entries(all.first())
        fun feature(entry: Rar.Entry) = isVideo(entry.name) && !ArchiveVideo.isExtra(entry.name) &&
            (wanted == null || wanted(entry.name))
        // A clip can span several inner volumes. Only inspect later headers for a clip-led set.
        if (entries.any { isVideo(it.name) && ArchiveVideo.isExtra(it.name) } && entries.none(::feature)) {
            for (i in 1 until all.size) {
                val next = PeekReads.headersOnly { Rar.entries(all[i]) }
                if (next.any { !it.splitBefore && feature(it) }) {
                    start = i
                    entries = next
                    break
                }
            }
        }
        val volumes = parts.drop(start)
        val sources = all.drop(start)
        log("nested archive: inner RAR volume ${start + 1} holds " + entries.joinToString(" | ") { "${it.name} (${it.unpackedSize} bytes${if (it.stored) "" else ", compressed"})" })
        val entry = if (wanted != null) ArchiveVideo.best(entries.filter { isVideo(it.name) && wanted(it.name) }, { it.name }, { it.unpackedSize })
            ?: throw UnsupportedSetException(L10n.tr(R.string.t_season_pack_entry_not_found, "This season pack's archive doesn't start with the episode, so it can't be played. Choose another link."))
        else ArchiveVideo.best(entries.filter { isVideo(it.name) }, { it.name }, { it.unpackedSize }) ?: entries.maxByOrNull { it.unpackedSize }
            ?: throw UnsupportedSetException(L10n.tr(R.string.t_the_set_holds_no_file, "The set holds no file."))
        if (entry.splitBefore) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_s_first_part_is, "The set's first part is missing."))
        if (entry.encrypted) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_password_protected, "This set is password-protected."))
        if (!entry.stored) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_compressed_so_it, "This set is compressed, so it can't be streamed."))
        // Where the video lies in the inner volumes: (volume, offset, length).
        val inner = ArrayList<Triple<Int, Long, Long>>()
        inner += Triple(0, entry.dataOffset, minOf(entry.packedSize, entry.unpackedSize))
        var left = entry.unpackedSize - inner[0].third
        if (left > 0) {
            if (!entry.splitAfter || volumes.size < 2) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_is_incomplete, "The set is incomplete."))
            fun header(index: Int): Rar.Entry {
                val next = Rar.entries(sources[index], limit = 1).firstOrNull()
                if (next == null || !next.splitBefore || next.name != entry.name) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_s_parts_don_t, "The set's parts don't follow one another."))
                if (!next.stored) throw UnsupportedSetException(L10n.tr(R.string.t_this_set_is_compressed_so_it, "This set is compressed, so it can't be streamed."))
                // A part whose header says it holds no bytes is broken, not compressed.
                if (next.packedSize <= 0) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_s_parts_are_damaged, "The set's parts are damaged."))
                return next
            }
            val second = header(1)
            var index = 1
            while (left > 0) {
                if (index >= volumes.size) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_is_incomplete_x_parts, "The set is incomplete: %1\$s parts listed, more are needed.", volumes.size))
                // Middle volumes are alike: the second one's header stands for any of the same size, so the opening
                // doesn't wait on one article per inner volume. The last (shorter) one, or any different, is read.
                val alike = index > 1 && index < volumes.lastIndex && volumes[index].size == volumes[1].size
                val here = if (index == 1 || alike) second else header(index)
                val length = minOf(here.packedSize, left)
                inner += Triple(index, here.dataOffset, length)
                left -= length; index++
            }
        }
        val pieces = inner.flatMap { (index, offset, length) -> slice(volumes[index].pieces, offset, length) }
        val set = VolumeSet(entry.unpackedSize, pieces)
        log("nested archive: RAR in $outer · ${entry.name} · ${entry.unpackedSize} bytes in ${inner.size} inner of ${volumes.size} parts, ${pieces.size} pieces")
        if (!isVideo(entry.name)) {
            val head = ByteArray(16)
            val count = set.read(0, head, 0, head.size)
            if (!UsenetMedia.looksLikeVideo(head.copyOf(maxOf(count, 0))))
                throw UnsupportedSetException(L10n.tr(R.string.t_the_set_holds_no_video_x, "The set holds no video (%1\$s).", entry.name.takeLast(60)))
        }
        return UsenetMedia.warmIndex(UsenetMedia.Opened(set, entry.name, "RAR in $outer · ${volumes.size} parts"), log)
    }

    /** The part of [pieces] (laid end to end) from [offset], [length] bytes long. */
    internal fun slice(pieces: List<VolumeSet.Piece>, offset: Long, length: Long): List<VolumeSet.Piece> {
        val out = ArrayList<VolumeSet.Piece>()
        var skip = offset; var left = length
        for (piece in pieces) {
            if (left <= 0) break
            if (skip >= piece.length) { skip -= piece.length; continue }
            val take = minOf(piece.length - skip, left)
            out += VolumeSet.Piece(piece.volume, piece.offset + skip, take)
            left -= take; skip = 0
        }
        if (left > 0) throw UnsupportedSetException(L10n.tr(R.string.t_the_set_is_incomplete, "The set is incomplete."))
        return out
    }

    private val VIDEO = setOf("mkv", "mp4", "avi", "m2ts", "ts", "wmv", "mov", "mpg", "mpeg", "m4v", "webm")
    private fun isVideo(name: String) = name.substringAfterLast('.', "").lowercase(Locale.ROOT) in VIDEO
}
