package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.PreparedSource
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class FastStartTest {
    private val video = ByteArray(3 * 1024 * 1024 + 321) { (it * 31 + 7).toByte() }
    private val tailStart = video.size - TailAhead.SIZE

    @After fun drop() = TailAhead.begin(null)

    /** Answers one request per connection: [status], and only [send] bytes of the tail. */
    private fun server(status: Int, send: Int = TailAhead.SIZE): ServerSocket {
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        Thread {
            while (!server.isClosed) runCatching {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    val out = socket.getOutputStream()
                    if (status == 206) out.write(("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $tailStart-${video.size - 1}/${video.size}\r\n" +
                        "Content-Length: ${TailAhead.SIZE}\r\nConnection: close\r\n\r\n").toByteArray())
                    else out.write("HTTP/1.1 $status X\r\nContent-Length: ${video.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(video, tailStart, send); out.flush()
                }
            }
        }.apply { isDaemon = true }.start()
        return server
    }

    private class Counting(private val inner: DataSource) : DataSource by inner { var opened = 0
        override fun open(dataSpec: DataSpec): Long { opened++; return inner.open(dataSpec) } }

    private fun check(server: ServerSocket, position: Int, networkOpens: Int) = server.use {
        val address = "http://127.0.0.1:${it.localPort}/film.mkv"
        TailAhead.begin(address)
        val network = Counting(ByteArrayDataSource(video))
        val source = TailAhead.Factory { network }.createDataSource()
        val length = source.open(DataSpec.Builder().setUri(Uri.parse(address)).setPosition(position.toLong()).build())
        assertEquals((video.size - position).toLong(), length)
        val out = java.io.ByteArrayOutputStream(); val buffer = ByteArray(50_000)
        while (true) { val n = source.read(buffer, 0, buffer.size); if (n == C.RESULT_END_OF_INPUT) break; out.write(buffer, 0, n) }
        source.close()
        assertArrayEquals(video.copyOfRange(position, video.size), out.toByteArray())
        assertEquals(networkOpens, network.opened)
    }

    @Test fun theIndexAtTheEndComesFromTheBytesFetchedAhead() = check(server(206), tailStart + 5_000, 0)
    @Test fun aReadBeforeTheEndGoesToTheNetwork() = check(server(206), tailStart - 1, 1)
    @Test fun theStartNeverWaitsForTheEnd() = check(server(206), 0, 1)
    @Test fun aFetchThatStopsShortIsCarriedOnFromTheSameByte() = check(server(206, send = 300_000), tailStart + 5_000, 1)
    @Test fun aServerWithoutRangesIsReadAsBefore() = check(server(200), tailStart + 5_000, 1)

    private val direct = Executor { it.run() }
    private val link = PreparedSource.Direct("https://media.example.invalid/a", PlaybackIdentity("tt1234567", "movie", "Example"))

    @Test fun theTopLinkIsAskedForOnceAndHandedOutOnce() {
        var now = 0L; var asked = 0
        val ahead = LinkAhead { now }
        repeat(3) { ahead.start("a", direct) { asked++; link } }
        assertEquals(1, asked)
        assertNull(ahead.take("b"))
        assertSame(link, ahead.take("a"))
        assertNull(ahead.take("a"))
    }

    @Test fun anOldOrFailedLinkIsNotUsed() {
        var now = 0L
        val ahead = LinkAhead { now }
        ahead.start("a", direct) { link }; now = LinkAhead.KEEP_MS
        assertNull(ahead.take("a"))
        ahead.start("b", direct) { error("refused") }
        assertNull(ahead.take("b"))
    }
}
