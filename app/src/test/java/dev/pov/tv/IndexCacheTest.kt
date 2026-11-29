package dev.pov.tv

import dev.pov.tv.usenet.ByteSource
import dev.pov.tv.usenet.IndexCache
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class IndexCacheTest {
    private class Counting(val data: ByteArray) : ByteSource {
        var reads = 0
        override val size: Long get() = data.size.toLong()
        override fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int {
            reads++
            if (position >= data.size) return -1
            val count = minOf(length, data.size - position.toInt())
            System.arraycopy(data, position.toInt(), target, offset, count); return count
        }
        override fun close() {}
    }

    private fun readAll(source: ByteSource, from: Long, count: Int): ByteArray {
        val out = ByteArray(count); var done = 0
        while (done < count) { val n = source.read(from + done, out, done, count - done); if (n <= 0) break; done += n }
        return out
    }

    @Test fun `an index whose start isn't known is learnt from the player's first read near the end`() {
        val dir = java.nio.file.Files.createTempDirectory("pov-index-learn").toFile()
        try {
            val video = Random(8).nextBytes(500_000)
            IndexCache.wrap(Counting(video), IndexCache.LEARN, dir, "mp4").use { played ->
                readAll(played, 0, 100)                                   // the header first: not the index
                assertArrayEquals(video.copyOfRange(420_000, 470_000), readAll(played, 420_000, 50_000))
                readAll(played, 5_000, 100)                               // moved on: saved now
            }
            val replay = Counting(video)
            IndexCache.wrap(replay, IndexCache.LEARN, dir, "mp4").use {
                assertArrayEquals(video.copyOfRange(420_000, 470_000), readAll(it, 420_000, 50_000))
            }
            assertEquals(0, replay.reads)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `the index read on one play is served from disk on the next, other reads still download`() {
        val dir = java.nio.file.Files.createTempDirectory("pov-index").toFile()
        try {
            val video = Random(7).nextBytes(400_000)
            val indexAt = 300_000L
            val first = Counting(video)
            IndexCache.wrap(first, indexAt, dir, "link").use { played ->
                // The player reads the index straight through in pieces, and something else elsewhere.
                assertArrayEquals(video.copyOfRange(300_000, 340_000), readAll(played, indexAt, 40_000))
                readAll(played, 1_000, 500)
            }
            val second = Counting(video)
            IndexCache.wrap(second, indexAt, dir, "link").use { replay ->
                assertArrayEquals(video.copyOfRange(300_000, 340_000), readAll(replay, indexAt, 40_000))
                assertEquals("the saved index needs no download", 0, second.reads)
                assertArrayEquals(video.copyOfRange(340_000, 340_100), readAll(replay, 340_000, 100))
                assertEquals(1, second.reads)
            }
            // Another link, or a different size, never takes it.
            val other = Counting(video.copyOf(399_999))
            IndexCache.wrap(other, indexAt, dir, "link").use { readAll(it, indexAt, 10) }
            assertEquals(1, other.reads)
        } finally { dir.deleteRecursively() }
    }
}
