package dev.pov.tv

import dev.pov.tv.data.SecureStore
import dev.pov.tv.data.UsenetLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NzbGrabOnceTest {
    /** Downloaded ahead for one episode, then played, then the next episode: one grab at the indexer. */
    @Test fun `a season pack is grabbed once for all its episodes`() {
        val grabs = AtomicInteger()
        val body = "<nzb><file><segments><segment bytes=\"1\" number=\"1\">a@b</segment></segments></file></nzb>"
        ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
            thread(isDaemon = true) {
                while (!server.isClosed) runCatching {
                    server.accept().use { socket ->
                        val lines = socket.getInputStream().bufferedReader()
                        while (lines.readLine().orEmpty().isNotEmpty()) Unit
                        grabs.incrementAndGet()
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray()); flush() }
                    }
                }
            }
            val context = RuntimeEnvironment.getApplication(); val store = SecureStore(context)
            val link = "http://127.0.0.1:${server.localPort}/get/pack"
            val first = UsenetLinks.mark(link, 1 to 1); val second = UsenetLinks.mark(link, 1 to 2)
            UsenetPlayback.prefetchNzb(first, store, context.cacheDir)
            val until = System.currentTimeMillis() + 10_000
            while (UsenetPlayback.cachedNzb(first, context.cacheDir) == null && System.currentTimeMillis() < until) Thread.sleep(20)
            assertTrue("downloaded ahead of play", UsenetPlayback.cachedNzb(first, context.cacheDir) != null)
            assertEquals(body, UsenetPlayback.nzbFor(first, store, context.cacheDir))
            UsenetPlayback.prefetchNzb(second, store, context.cacheDir)
            assertEquals(body, UsenetPlayback.nzbFor(second, store, context.cacheDir))
            Thread.sleep(300)
            assertEquals(1, grabs.get())
        }
    }
}
