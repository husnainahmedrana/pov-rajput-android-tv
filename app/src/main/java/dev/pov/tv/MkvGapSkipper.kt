package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.IOException

/**
 * How much missing data one video may skip: [maxGaps] places and [maxBytes] in all. A place already skipped (the viewer
 * went back over it, or the link was opened again) doesn't count twice. Past it the video stops with its error.
 */
internal class MkvGaps(private val maxGaps: Int = 8, private val maxBytes: Long = 64L * 1024 * 1024) {
    private val skipped = HashMap<Long, Long>()

    @Synchronized fun allows(at: Long) = at in skipped || skipped.size < maxGaps && skipped.values.sum() < maxBytes
    @Synchronized fun skipped(at: Long, bytes: Long) { skipped[at] = bytes }
    val count: Int @Synchronized get() = skipped.size
}

/**
 * MKVs with a hole in them: a debrid file with zeros where pieces are missing, or a Usenet article Fill missing pieces
 * replaced by zeros. Zeros inside a picture only glitch, but where a block should begin the reader finds no length and
 * the video used to stop for good. Here the reader is moved to the next cluster (they start every second or so), as a
 * seek there would, and playback goes on. Nothing changes for a file without errors: this acts only on a failed read.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class MkvGapSkipper(private val mkv: Extractor, private val gaps: MkvGaps) : Extractor {
    private var tracksKnown = false
    private var seekMapKnown = false
    private val window = ByteArray(WINDOW)

    override fun sniff(input: ExtractorInput) = mkv.sniff(input)
    override fun getSniffFailureDetails() = mkv.sniffFailureDetails
    override fun getUnderlyingImplementation(): Extractor = mkv.underlyingImplementation
    override fun seek(position: Long, timeUs: Long) = mkv.seek(position, timeUs)
    override fun release() = mkv.release()

    override fun init(output: ExtractorOutput) = mkv.init(object : ExtractorOutput {
        override fun track(id: Int, type: Int) = output.track(id, type)
        override fun endTracks() { tracksKnown = true; output.endTracks() }
        override fun seekMap(seekMap: SeekMap) { seekMapKnown = true; output.seekMap(seekMap) }
    })

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = try {
        mkv.read(input, seekPosition)
    } catch (damaged: IllegalStateException) { skipGap(input, damaged) } catch (damaged: ParserException) { skipGap(input, damaged) }

    private fun skipGap(input: ExtractorInput, damaged: Exception): Int {
        // A damaged opening can't be skipped: without the track list there is nothing to play.
        val from = input.position
        if (!tracksKnown || !seekMapKnown || !gaps.allows(from)) throw damaged
        val found = try { findCluster(input) } catch (cut: java.io.EOFException) { throw damaged }
        if (!found && input.position - from >= MAX_GAP) throw damaged
        gaps.skipped(from, input.position - from)
        DiagLog.i("PovPlayer", "damaged part at $from: skipped ${(input.position - from) / 1024} KB (${gaps.count} so far)")
        // The gap reached the end of the file: the video ends there.
        if (!found) return Extractor.RESULT_END_OF_INPUT
        mkv.seek(input.position, 0)
        return Extractor.RESULT_CONTINUE
    }

    /** Moves [input] to the start of the next cluster; false at the end of the file or after [MAX_GAP] without one. */
    private fun findCluster(input: ExtractorInput): Boolean {
        val from = input.position
        while (input.position - from < MAX_GAP) {
            input.resetPeekPosition()
            var filled = 0
            while (filled < WINDOW) {
                val count = input.peek(window, filled, WINDOW - filled)
                if (count == C.RESULT_END_OF_INPUT) break
                filled += count
            }
            for (at in 0..filled - NEEDED) if (isCluster(window, at)) { input.skipFully(at); return true }
            if (filled < WINDOW) { input.skipFully(filled); return false }
            input.skipFully(filled - NEEDED + 1)
        }
        return false
    }

    companion object {
        const val WINDOW = 64 * 1024
        /** Longer than any usual cluster, so a gap this long isn't a small one. */
        const val MAX_GAP = 24L * 1024 * 1024
        /** Cluster ID, its size (up to 8 bytes) and the ID of what comes first inside. */
        const val NEEDED = 13

        /** A cluster really starts at [at]: its ID, a readable size, and inside it first an element clusters begin with. */
        fun isCluster(data: ByteArray, at: Int): Boolean {
            if (data[at] != 0x1F.toByte() || data[at + 1] != 0x43.toByte() || data[at + 2] != 0xB6.toByte() || data[at + 3] != 0x75.toByte()) return false
            val size = data[at + 4].toInt() and 0xFF
            if (size == 0) return false
            val first = data[at + 4 + Integer.numberOfLeadingZeros(size) - 24 + 1].toInt() and 0xFF
            // Timecode, CRC-32, Void, PrevSize, Position.
            return first == 0xE7 || first == 0xBF || first == 0xEC || first == 0xAB || first == 0xA7
        }
    }
}

/** The usual readers, with the MKV one able to pass a hole ([MkvGapSkipper]). */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class, androidx.media3.common.util.ExperimentalApi::class])
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal class GapSkippingExtractors(private val usual: ExtractorsFactory, private val gaps: MkvGaps) : ExtractorsFactory {
    private fun wrap(all: Array<Extractor>): Array<Extractor> =
        Array(all.size) { all[it].let { one -> if (one.underlyingImplementation is MatroskaExtractor) MkvGapSkipper(one, gaps) else one } }

    override fun createExtractors() = wrap(usual.createExtractors())
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>) = wrap(usual.createExtractors(uri, responseHeaders))
    override fun setSubtitleParserFactory(factory: SubtitleParser.Factory): ExtractorsFactory { usual.setSubtitleParserFactory(factory); return this }
    override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory { usual.experimentalSetTextTrackTranscodingEnabled(enabled); return this }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): ExtractorsFactory { usual.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs); return this }
    override fun setParseHagcMetadata(parse: Boolean): ExtractorsFactory { usual.setParseHagcMetadata(parse); return this }
}
