package dev.pov.tv

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser

/**
 * Online and add-on subtitles drawn by Nabrio itself, over ExoPlayer's video.
 *
 * Media3 takes a new subtitle file only by rebuilding the video's source, which paused the picture each time one was
 * added (at the start ~1–4.6 s on the TCL, 2026-12-17). Here each file is read with Media3's own parsers (SRT, WebVTT,
 * SSA/ASS, TTML) and its lines are shown on the same SubtitleView, so the viewer's style, position and sync all apply and
 * the video never reopens. The file's own (embedded) subtitles stay ExoPlayer's tracks; mpv adds files itself.
 */
@UnstableApi
internal class OverlaySubtitles {
    class Item(val subtitle: dev.pov.tv.data.ExternalSubtitle, val label: String) {
        /** Parsed lines, by start; null while loading or when the file couldn't be read. */
        @Volatile var lines: List<CuesWithTiming>? = null
        /** As a track Format, for the menu label, the Info sheet and the language flag. */
        val format: Format = Format.Builder().setId("pov-sub-overlay").setLanguage(subtitle.language).setLabel(label)
            .setSampleMimeType(subtitle.mime).build()
    }

    /** This video's added subtitles (main thread). */
    var items: List<Item> = emptyList()
        private set
    /** The one shown, or -1 (main thread). */
    var chosen = -1
        private set

    val active: Item? get() = items.getOrNull(chosen)

    fun reset() { items = emptyList(); chosen = -1 }

    fun set(list: List<Item>) { items = list; chosen = -1 }

    /** Shows [index] (or none for -1). False when it isn't loaded. */
    fun choose(index: Int): Boolean {
        if (index >= 0 && items.getOrNull(index)?.lines == null) return false
        chosen = index
        return true
    }

    /** The lines to show at playback [positionMs], with the viewer's sync applied. */
    fun cuesAt(positionMs: Long): List<Cue> {
        val lines = active?.lines ?: return emptyList()
        return at(lines, SubtitleSync.mappedPositionUs(positionMs * 1000))
    }

    companion object {
        private val factory = DefaultSubtitleParserFactory()

        fun supports(mime: String): Boolean = factory.supportsFormat(Format.Builder().setSampleMimeType(mime).build())

        /** The lines of a subtitle file, by start time; an empty list when it holds none. */
        fun parse(bytes: ByteArray, mime: String): List<CuesWithTiming> {
            val parser: SubtitleParser = factory.create(Format.Builder().setSampleMimeType(mime).build())
            val out = ArrayList<CuesWithTiming>()
            try { parser.parse(bytes, SubtitleParser.OutputOptions.allCues()) { out += it } } finally { parser.reset() }
            out.sortBy { it.startTimeUs }
            return out
        }

        /**
         * Lines showing at [timeUs]: each runs from its start for its duration; one without a duration (formats whose
         * lines replace each other) runs until the next line starts.
         */
        fun at(lines: List<CuesWithTiming>, timeUs: Long): List<Cue> {
            // Lines are sorted by start: the last one starting at or before timeUs, then back over the ones before it.
            var high = lines.size - 1; var low = 0; var last = -1
            while (low <= high) { val mid = (low + high) ushr 1; if (lines[mid].startTimeUs <= timeUs) { last = mid; low = mid + 1 } else high = mid - 1 }
            if (last < 0) return emptyList()
            val shown = ArrayList<Cue>()
            // Overlapping lines are rare and short; a minute back finds them all.
            var i = last
            while (i >= 0 && timeUs - lines[i].startTimeUs <= LOOK_BACK_US) {
                val line = lines[i]
                val end = if (line.durationUs != C.TIME_UNSET) line.startTimeUs + line.durationUs
                    else lines.getOrNull(i + 1)?.startTimeUs ?: Long.MAX_VALUE
                if (timeUs < end) shown.addAll(0, line.cues)
                if (line.durationUs == C.TIME_UNSET) break
                i--
            }
            return shown
        }

        private const val LOOK_BACK_US = 60_000_000L
    }
}
