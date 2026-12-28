package dev.pov.tv

import androidx.media3.common.Metadata
import androidx.media3.common.Tracks
import androidx.media3.extractor.metadata.Chapter

/** One chapter of the video: where it starts, and its own name (null when the file only numbers them). */
internal data class VideoChapter(val startMs: Long, val name: String?)

/** The chapters a file carries (MKV and MP4; mpv lists its own the same way). The player has read them while opening. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal object Chapters {
    /** Nothing to choose from below this. */
    private const val FEWEST = 2
    /** Closer together than this is one chapter; nearer the end than this is none. */
    private const val SHORTEST_MS = 1_000L
    /** "Chapter 07", "12", "00:12:30.000": a number, not a name. */
    private val NUMBERED = Regex("(?:(?:chapter|chapitre|kapitel|cap[ií]tulo|capitolo|hoofdstuk)\\s*)?\\d{1,3}", RegexOption.IGNORE_CASE)
    private val TIME = Regex("\\d{1,2}:\\d{2}(?::\\d{2})?(?:[.,:]\\d+)?")

    fun of(tracks: Tracks, durationMs: Long): List<VideoChapter> {
        for (group in tracks.groups) for (index in 0 until group.length) {
            val found = of(group.getTrackFormat(index).metadata, durationMs)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    fun of(metadata: Metadata?, durationMs: Long): List<VideoChapter> {
        if (metadata == null) return emptyList()
        return clean(raw(metadata), durationMs)
    }

    private fun raw(metadata: Metadata) = (0 until metadata.length()).mapNotNull { metadata.get(it) as? Chapter }.filterNot { it.isHidden }
        .map { it.startTimeMs to it.title?.value }

    /** For the log: the first chapters as the file has them, before [clean]. */
    fun asWritten(tracks: Tracks): String = tracks.groups.asSequence().flatMap { group -> (0 until group.length).asSequence().map { group.getTrackFormat(it).metadata } }
        .filterNotNull().map(::raw).firstOrNull { it.isNotEmpty() }.orEmpty().let { all -> "${all.size} in the file: " + all.take(3).joinToString { "${it.first} \"${it.second?.take(40)}\"" } }

    fun clean(raw: List<Pair<Long, String?>>, durationMs: Long): List<VideoChapter> {
        if (durationMs <= 0) return emptyList()
        val kept = ArrayList<VideoChapter>()
        for ((start, name) in raw.sortedBy { it.first }) {
            if (start < 0 || start > durationMs - SHORTEST_MS) continue
            if (kept.isNotEmpty() && start - kept.last().startMs < SHORTEST_MS) continue
            kept += VideoChapter(start, name?.trim()?.takeUnless { it.isEmpty() || NUMBERED.matches(it) || TIME.matches(it) })
        }
        return if (kept.size < FEWEST) emptyList() else kept
    }

    /** The chapter [positionMs] is in, or -1 before the first one. */
    fun indexAt(chapters: List<VideoChapter>, positionMs: Long): Int = chapters.indexOfLast { it.startMs <= positionMs }

    /**
     * The chapter just chosen, while the film is still short of its start (a jump lands on the keyframe beside it, which
     * may come a few seconds before); otherwise the one [positionMs] is in.
     */
    fun playing(chapters: List<VideoChapter>, positionMs: Long, chosenMs: Long?): Int {
        if (chosenMs != null && positionMs in chosenMs - LANDS_BEFORE_MS until chosenMs)
            chapters.indexOfFirst { it.startMs == chosenMs }.takeIf { it >= 0 }?.let { return it }
        return indexAt(chapters, positionMs)
    }
    private const val LANDS_BEFORE_MS = 12_000L
}
