package dev.pov.tv

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class StartBytesTest {
    private val mb = 1024 * 1024
    private val film = ByteArray(24 * mb) { (it * 31 + it / 977).toByte() }
    private val address = "https://example.invalid/film.mp4"
    private val opens = java.util.Collections.synchronizedList(ArrayList<Long>())
    private val closed = java.util.concurrent.atomic.AtomicInteger()
    private var most = Int.MAX_VALUE

    private fun player(parking: Boolean = true): DataSource {
        StartBytes.reset(address, parking)
        val live = java.util.concurrent.atomic.AtomicInteger()
        return StartBytes.Factory {
            val inner = ByteArrayDataSource(film)
            object : DataSource by inner {
                private var isOpen = false
                override fun open(dataSpec: DataSpec): Long {
                    if (live.get() >= most) throw java.io.IOException("too many")
                    opens += dataSpec.position; live.incrementAndGet(); isOpen = true
                    return inner.open(dataSpec)
                }
                override fun close() { if (isOpen) { isOpen = false; live.decrementAndGet(); closed.incrementAndGet() }; inner.close() }
                override fun getResponseHeaders(): Map<String, List<String>> = emptyMap()
            }
        }.createDataSource()
    }

    /** Opens at [position], checks every one of [count] bytes against the film, and closes. */
    private fun DataSource.look(position: Int, count: Int) {
        assertEquals((film.size - position).toLong(), open(DataSpec.Builder().setUri(Uri.parse(address)).setPosition(position.toLong()).build()))
        val got = ByteArray(count); var filled = 0
        while (filled < count) { val n = read(got, filled, minOf(50_000, count - filled)); assertTrue(n > 0); filled += n }
        assertArrayEquals(film.copyOfRange(position, position + count), got)
        close()
    }

    @Test fun theFilmsDownloadCarriesOnAfterALookAtSubtitles() {
        val source = player()
        source.look(0, 5 * mb)
        source.look(20 * mb, 40)
        // Audio a little ahead, then the video a little back, as the 17.5 GB film asked for them.
        source.look(5 * mb + 170_000, 3_000)
        source.look(5 * mb - 100_000, 6 * mb)
        source.look(21 * mb, 40)
        source.look(11 * mb - 100_000, 3 * mb)
        assertEquals(listOf(0L, 20L * mb, 21L * mb), opens.toList())
    }

    @Test fun subtitlesJustAheadDoNotLoseThePlaceInTheFilm() {
        val source = player()
        source.look(0, 5 * mb)
        // 1.7 MB ahead and back again, as at 19:03:27 on 2026-12-28.
        source.look(5 * mb + 1_765_066, 56)
        source.look(5 * mb + 1_765_064, 2)
        source.look(5 * mb, 3 * mb)
        assertEquals(listOf(0L), opens.toList())
    }

    @Test fun aFilmThatGoesFarBackIsRememberedLongerNextTime() {
        val source = player()
        source.look(5 * mb, 14 * mb)
        source.look(13 * mb, 8 * mb)                                        // 6 MB back: lost once
        source.look(17 * mb + mb / 2, 4 * mb)                               // and again, from memory
        assertEquals(listOf(5L * mb, 13L * mb), opens.toList())
        val plenty = 200L * mb
        assertEquals(9 * mb, StartBytes.tailFor(6L * mb, 3 * mb, plenty))
        assertEquals(16 * mb, StartBytes.tailFor(12L * mb, 3 * mb, plenty))
        assertEquals(3 * mb, StartBytes.tailFor(40L * mb, 3 * mb, plenty))
        assertEquals(3 * mb, StartBytes.tailFor(6L * mb, 3 * mb, 20L * mb))
    }

    @Test fun aSeekIsToldApartFromATrouble() {
        assertTrue(StartBytes.left(java.io.IOException(java.io.InterruptedIOException("thread interrupted"))))
        org.junit.Assert.assertFalse(StartBytes.left(java.io.IOException(java.net.SocketTimeoutException())))
        org.junit.Assert.assertFalse(StartBytes.left(java.io.IOException("reset")))
    }

    @Test fun aSeekClosesTheWaitingDownload() {
        val source = player()
        source.look(0, 5 * mb)
        source.look(15 * mb, mb)
        source.look(5 * mb, 1_000)
        assertEquals(listOf(0L, 15L * mb, 5L * mb), opens.toList())
    }

    @Test fun aServerWithOneConnectionStillPlays() {
        most = 1
        val source = player()
        source.look(0, 5 * mb)
        source.look(20 * mb, 40)
        source.look(5 * mb, 3 * mb)
        source.look(20 * mb + 300_000, 40)
        source.look(8 * mb, mb)
        assertEquals(listOf(0L, 20L * mb, 5L * mb, 20L * mb + 300_000, 8L * mb), opens.toList())
    }

    @Test fun closingThePlayerClosesTheWaitingDownload() {
        val source = player()
        source.look(0, 5 * mb)
        assertEquals(0, closed.get())
        StartBytes.letGo()
        val until = System.currentTimeMillis() + 5_000
        while (closed.get() == 0 && System.currentTimeMillis() < until) Thread.sleep(10)
        assertEquals(1, closed.get())
    }

    @Test fun nothingWaitsWhereItIsNotAllowed() {
        val source = player(parking = false)
        source.look(0, 5 * mb)
        assertEquals(1, closed.get())
    }

    @Test fun aSmallStepBackReadsABlockAroundIt() {
        // Empty subtitle entries, 2 bytes each, asked for last to first.
        assertEquals(3_690_311_459L - StartBytes.STEP_BACK, StartBytes.blockStart(3_690_311_461L, 3_690_311_459L))
        assertEquals(0L, StartBytes.blockStart(102L, 100L))
    }

    @Test fun otherJumpsAreReadAsBefore() {
        assertNull(StartBytes.blockStart(-1L, 0L))
        assertNull(StartBytes.blockStart(500L, 500L))
        assertNull(StartBytes.blockStart(500L, 900L))
        assertNull(StartBytes.blockStart(7_389_848_948L, 7_363_209_977L))
    }
}
