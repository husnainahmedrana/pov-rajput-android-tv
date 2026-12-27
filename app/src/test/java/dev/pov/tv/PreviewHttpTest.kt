package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PreviewHttpTest {
    private val video = ByteArray(6 * 1024 * 1024 + 321) { (it * 31 + 7).toByte() }
    private val connections = AtomicInteger(); private val redirects = AtomicInteger(); private val answers = AtomicInteger()

    /** A server with a link that leads elsewhere, ranges, and connections that stay open. */
    private fun server() = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).also { server ->
        Thread {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                connections.incrementAndGet()
                Thread { runCatching { client.use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1); val out = socket.getOutputStream()
                    while (true) {
                        val asked = reader.readLine() ?: break
                        var range = ""
                        while (true) { val line = reader.readLine(); if (line.isNullOrEmpty()) break; if (line.startsWith("Range:", true)) range = line.substringAfter('=') }
                        if ("/link" in asked) { redirects.incrementAndGet(); out.write("HTTP/1.1 302 Found\r\nLocation: /file\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); continue }
                        answers.incrementAndGet()
                        val from = range.substringBefore('-').toInt(); val to = minOf(range.substringAfter('-').toInt(), video.size - 1)
                        out.write("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes $from-$to/${video.size}\r\nContent-Length: ${to - from + 1}\r\n\r\n".toByteArray())
                        out.write(video, from, to - from + 1); out.flush()
                    }
                } } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun read(source: DataSource, uri: Uri, position: Long, count: Int): ByteArray {
        assertEquals(video.size - position, source.open(DataSpec.Builder().setUri(uri).setPosition(position).build()))
        val out = ByteArray(count); var filled = 0
        while (filled < count) { val n = source.read(out, filled, count - filled); if (n == C.RESULT_END_OF_INPUT) break; filled += n }
        source.close()
        return out.copyOf(filled)
    }

    @Test fun placesShareOneConnectionAndTheOpening() = server().use { server ->
        val uri = Uri.parse("http://127.0.0.1:${server.localPort}/link")
        val http = PreviewHttp(emptyMap())
        val source = http.createDataSource()
        assertArrayEquals(video, read(source, uri, 0, video.size))
        val opening = answers.get()
        assertArrayEquals(video.copyOfRange(0, 900_000), read(http.createDataSource(), uri, 0, 900_000))
        assertEquals(opening, answers.get())                                // the second reader opened from memory
        http.fileIsOpen()
        for (at in listOf(5_900_000, 6_000_000)) assertArrayEquals(video.copyOfRange(at, at + 200_000), read(source, uri, at.toLong(), 200_000))
        assertEquals(1, connections.get()); assertEquals(1, redirects.get())
    }

    @Test fun picturesAreReadInPiecesOverTheSameConnection() = server().use { server ->
        val uri = Uri.parse("http://127.0.0.1:${server.localPort}/link")
        val http = PreviewHttp(emptyMap()); http.fileIsOpen()
        val source = http.createDataSource()
        for (at in listOf(4_000_000, 1_000_000, 2_500_000)) assertArrayEquals(video.copyOfRange(at, at + 700_000), read(source, uri, at.toLong(), 700_000))
        assertEquals(1, connections.get()); assertEquals(1, redirects.get())
    }
}
