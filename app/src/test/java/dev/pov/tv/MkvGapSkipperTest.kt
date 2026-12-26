package dev.pov.tv

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A small MKV with holes made on purpose, read by the player's real MKV reader. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MkvGapSkipperTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun element(id: ByteArray, body: ByteArray) = id + ByteArray(8) { if (it == 0) 1 else (body.size.toLong() ushr (8 * (7 - it))).toByte() } + body
    private val clusterStarts = ArrayList<Int>()

    /** [clusters] clusters a second apart, each with ten 1000-byte sound blocks. */
    private fun video(clusters: Int): ByteArray {
        val header = element(bytes(0x1A, 0x45, 0xDF, 0xA3), element(bytes(0x42, 0x82), "matroska".toByteArray()))
        val info = element(bytes(0x15, 0x49, 0xA9, 0x66), element(bytes(0x2A, 0xD7, 0xB1), bytes(0x0F, 0x42, 0x40)))
        val sound = element(bytes(0xE1), element(bytes(0x9F), bytes(1)) + element(bytes(0x62, 0x64), bytes(16)) + element(bytes(0xB5), bytes(0x47, 0x3B, 0x80, 0x00)))
        val track = element(bytes(0xAE), element(bytes(0xD7), bytes(1)) + element(bytes(0x83), bytes(2)) +
            element(bytes(0x86), "A_PCM/INT/LIT".toByteArray()) + sound)
        var file = header + bytes(0x18, 0x53, 0x80, 0x67, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF) + info + element(bytes(0x16, 0x54, 0xAE, 0x6B), track)
        clusterStarts.clear()
        repeat(clusters) { number ->
            clusterStarts += file.size
            val time = number * 1000
            var body = element(bytes(0xE7), bytes(time ushr 16, time ushr 8, time))
            repeat(10) { block -> val at = block * 100; body += element(bytes(0xA3), bytes(0x81, at ushr 8, at, 0x80) + ByteArray(1000) { 7 }) }
            file += element(bytes(0x1F, 0x43, 0xB6, 0x75), body)
        }
        return file
    }

    /** The times (ms) of every block the player would get. */
    private fun play(file: ByteArray, gaps: MkvGaps = MkvGaps()): List<Long> {
        val times = ArrayList<Long>()
        val track = object : TrackOutput {
            override fun format(format: Format) = Unit
            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int) = input.read(ByteArray(length), 0, length)
            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) = data.skipBytes(length)
            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) { times += timeUs / 1000 }
        }
        val reader = MkvGapSkipper(MatroskaExtractor(SubtitleParser.Factory.UNSUPPORTED), gaps)
        reader.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int) = track
            override fun endTracks() = Unit
            override fun seekMap(seekMap: SeekMap) = Unit
        })
        var at = 0
        // Small, uneven answers, as a network gives.
        val input = DefaultExtractorInput({ buffer, offset, length ->
            if (at >= file.size) C.RESULT_END_OF_INPUT
            else minOf(length, 777, file.size - at).also { System.arraycopy(file, at, buffer, offset, it); at += it }
        }, 0, file.size.toLong())
        val seek = PositionHolder()
        while (true) when (reader.read(input, seek)) {
            Extractor.RESULT_END_OF_INPUT -> return times
            Extractor.RESULT_SEEK -> error("no seek expected")
        }
    }

    private fun ByteArray.hole(from: Int, to: Int) = copyOf().also { it.fill(0, from, minOf(to, it.size)) }

    @Test fun `a whole file plays every block`() {
        val gaps = MkvGaps()
        assertEquals((0 until 200).map { it * 100L }, play(video(20), gaps))
        assertEquals(0, gaps.count)
    }

    @Test fun `a hole over block starts loses only that cluster's rest`() {
        val file = video(20); val from = clusterStarts[5] + 3_500
        val times = play(file.hole(from, from + 3_000))
        assertTrue(times.containsAll((0 until 50).map { it * 100L }))
        assertTrue(times.containsAll((60 until 200).map { it * 100L }))
        assertTrue(times.size < 200)
        assertEquals(times.sorted(), times)
    }

    @Test fun `a hole over several clusters goes on at the next whole one`() {
        val file = video(20)
        val times = play(file.hole(clusterStarts[5] + 3_500, clusterStarts[9] + 50))
        assertTrue(times.none { it in 6_000L until 10_000L })
        assertTrue(times.containsAll((100 until 200).map { it * 100L }))
    }

    @Test fun `a hole to the end ends the video`() {
        val file = video(20)
        assertEquals((0 until 150).map { it * 100L }, play(file.hole(clusterStarts[15], file.size)))
    }

    @Test fun `too many holes stop the video, and the same holes don't count twice`() {
        var file = video(20)
        listOf(3, 6, 9).forEach { file = file.hole(clusterStarts[it] + 3_500, clusterStarts[it] + 6_500) }
        val enough = MkvGaps(maxGaps = 3)
        assertEquals(play(file, enough), play(file, enough))
        assertEquals(3, enough.count)
        try { play(file, MkvGaps(maxGaps = 2)); fail("should have stopped") } catch (_: IllegalStateException) { }
    }

    @Test fun `a damaged opening still fails`() {
        val file = video(3)
        try { play(file.hole(60, clusterStarts[0])); fail("should have stopped") } catch (_: Exception) { }
    }
}
