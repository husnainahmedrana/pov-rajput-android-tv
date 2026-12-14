package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class ParallelHttpDataSourceTest {
    private val video = ByteArray(10 * 1024 * 1024 + 12_345) { (it * 31 + 7).toByte() }

    private fun readAll(source: DataSource, position: Long, beforeClose: () -> Unit = {}): ByteArray {
        val length = source.open(DataSpec.Builder().setUri(Uri.parse(address)).setPosition(position).build())
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) { val count = source.read(buffer, 0, buffer.size); if (count == C.RESULT_END_OF_INPUT) break; out.write(buffer, 0, count) }
        beforeClose()
        source.close()
        assertEquals(video.size - position, length)
        return out.toByteArray()
    }

    private lateinit var address: String

    @Test fun piecesOverSeveralConnectionsComeBackInOrder() {
        // Nabrio's own local server answers ranged requests like a debrid CDN.
        LocalStreamServer(DataSource.Factory { ByteArrayDataSource(video) }, Uri.parse("https://example.invalid/v"), "v.mkv").use { server ->
            address = server.address
            val source = ParallelHttpDataSource(DefaultHttpDataSource.Factory().createDataSource(), emptyMap(), connections = 4, chunkSize = 1024 * 1024, switchAfter = 1024 * 1024)
            assertArrayEquals(video, readAll(source, 0))
            val seek = 3_333_333L
            val again = ParallelHttpDataSource(DefaultHttpDataSource.Factory().createDataSource(), emptyMap(), connections = 4, chunkSize = 1024 * 1024, switchAfter = 1024 * 1024)
            assertArrayEquals(video.copyOfRange(seek.toInt(), video.size), readAll(again, seek))
        }
    }

    @Test fun aServerThatIgnoresRangesIsReportedAndStillPlays() {
        // Like Google's download links: every request gets 200 and the whole file, whatever range was asked for.
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    runCatching {
                        client.use { socket ->
                            val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            while (reader.readLine()?.isNotEmpty() == true) Unit
                            val out = socket.getOutputStream()
                            out.write("HTTP/1.1 200 OK\r\nContent-Length: ${video.size}\r\nContent-Type: video/x-matroska\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(video); out.flush()
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
        try {
            address = "http://127.0.0.1:${server.localPort}/v"
            val reported = java.util.concurrent.CopyOnWriteArrayList<String>()
            val source = ParallelHttpDataSource(DefaultHttpDataSource.Factory().createDataSource(), emptyMap(), connections = 4,
                chunkSize = 1024 * 1024, switchAfter = 1024 * 1024, noRanges = { reported += it.toString() })
            assertArrayEquals(video, readAll(source, 0))
            assertEquals(listOf(address), reported)
        } finally { server.close() }
    }

    @Test fun completedRangesReuseLoopbackConnections() {
        runLoopback(null)
    }

    @Test fun malformedRedirectIsDisconnectedBeforeSourceClose() {
        runLoopback(CountDownLatch(1))
    }

    private fun runLoopback(redirectClosed: CountDownLatch?) {
        val sockets = ConcurrentHashMap.newKeySet<Socket>()
        val requests = AtomicInteger()
        val workers = Executors.newCachedThreadPool()
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        workers.submit {
            while (!server.isClosed) {
                val socket = server.accept()
                sockets.add(socket)
                workers.submit { socket.use { serveRanges(it, requests, redirectClosed) } }
            }
        }
        try {
            address = "http://127.0.0.1:${server.localPort}/video"
            val chunk = 256 * 1024 + 13
            var buffers = 0
            val source = ParallelHttpDataSource(ByteArrayDataSource(video), emptyMap(), connections = 4,
                chunkSize = chunk, switchAfter = 0, allocate = { buffers++; ByteArray(it) })
            val actual = try {
                readAll(source, 0) {
                    if (redirectClosed != null) assertTrue("Redirect connection still open", redirectClosed.await(2, TimeUnit.SECONDS))
                }
            } finally { source.close() }
            assertArrayEquals(video, actual)
            println("loopback buffers=$buffers bytes=${actual.size} requests=${requests.get()} sockets=${sockets.size}")
            assertEquals((video.size + chunk - 1) / chunk + (if (redirectClosed != null) 1 else 0), requests.get())
            assertTrue(sockets.size < requests.get() / 2)
            assertEquals("four workers plus two queued pieces", 6, buffers)
        } finally {
            server.close()
            sockets.forEach { it.close() }
            workers.shutdownNow()
        }
    }

    private fun serveRanges(socket: Socket, requests: AtomicInteger, redirectClosed: CountDownLatch?) {
        socket.soTimeout = 5000
        val input = socket.getInputStream().bufferedReader()
        val output = socket.getOutputStream()
        while (input.readLine() != null) {
            val headers = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            val range = headers.first { it.startsWith("Range:", ignoreCase = true) }.substringAfter("bytes=")
            val start = range.substringBefore('-').toInt()
            val end = minOf(range.substringAfter('-').toInt(), video.lastIndex)
            val size = end - start + 1
            if (requests.incrementAndGet() == 2 && redirectClosed != null) {
                // Invalid Location fails during redirect resolution, before request() returns.
                output.write("HTTP/1.1 302 Found\r\nLocation: /bad path\r\nContent-Length: 1000000\r\n\r\n".toByteArray())
                output.flush()
                if (input.read() == -1) redirectClosed.countDown()
                return
            }
            output.write(("HTTP/1.1 206 Partial Content\r\nContent-Length: $size\r\n" +
                "Content-Range: bytes $start-$end/${video.size}\r\n\r\n").toByteArray())
            output.write(video, start, size)
            output.flush()
        }
    }
}
