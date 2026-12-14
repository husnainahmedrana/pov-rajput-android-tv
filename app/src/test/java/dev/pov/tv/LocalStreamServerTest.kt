package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.HttpURLConnection
import java.net.URL

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [28])
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class LocalStreamServerTest {
    private val video = ByteArray(1_000_000) { (it * 31 + 7).toByte() }
    private fun server() = LocalStreamServer(DataSource.Factory { ByteArrayDataSource(video) }, Uri.parse("https://example.invalid/x#pov-nzb"),
        "First Blood (1982) 2160p.mkv")

    private fun get(address: String, range: String? = null, method: String = "GET"): Triple<Int, Map<String, String>, ByteArray> {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.requestMethod = method
        range?.let { connection.setRequestProperty("Range", it) }
        val code = connection.responseCode
        val headers = connection.headerFields.filterKeys { it != null }.mapKeys { it.key.lowercase() }.mapValues { it.value.first() }
        val body = if (code < 400) connection.inputStream.use { it.readBytes() } else ByteArray(0)
        connection.disconnect()
        return Triple(code, headers, body)
    }

    @Test fun wholeVideo() = server().use { server ->
        val (code, headers, body) = get(server.address)
        assertEquals(200, code)
        assertEquals("1000000", headers["content-length"])
        assertEquals("bytes", headers["accept-ranges"])
        assertEquals("video/x-matroska", headers["content-type"])
        assertArrayEquals(video, body)
    }

    @Test fun byteRangesForSeeking() = server().use { server ->
        val (code, headers, body) = get(server.address, "bytes=500000-500099")
        assertEquals(206, code)
        assertEquals("bytes 500000-500099/1000000", headers["content-range"])
        assertArrayEquals(video.copyOfRange(500000, 500100), body)
        val (openCode, openHeaders, tail) = get(server.address, "bytes=999990-")
        assertEquals(206, openCode)
        assertEquals("bytes 999990-999999/1000000", openHeaders["content-range"])
        assertArrayEquals(video.copyOfRange(999990, 1000000), tail)
        val (suffixCode, _, last) = get(server.address, "bytes=-16")
        assertEquals(206, suffixCode)
        assertArrayEquals(video.copyOfRange(999984, 1000000), last)
        assertEquals(416, get(server.address, "bytes=1000000-").first)
    }

    @Test fun headAndWrongAddresses() = server().use { server ->
        val (code, headers, body) = get(server.address, method = "HEAD")
        assertEquals(200, code); assertEquals("1000000", headers["content-length"]); assertEquals(0, body.size)
        // Without the token nothing is served, so the address can't be guessed.
        assertEquals(404, get(server.address.substringBeforeLast('/') + "x/" + server.address.substringAfterLast('/')).first)
        assertEquals(404, get("http://127.0.0.1:" + URL(server.address).port + "/").first)
    }

    @Test fun nothingAfterClose() {
        val server = server(); val address = server.address; server.close()
        // Another server (any test running alongside) may take the freed port at once and answer in its own way;
        // what matters is that the closed server's video is never served again.
        val after = runCatching { get(address) }.getOrNull()
        assertEquals(false, after != null && after.first in 200..299 && after.third.contentEquals(video))
    }

    @Test fun rangeParsing() {
        assertNull(LocalStreamServer.parseRange(null, 100))
        assertNull(LocalStreamServer.parseRange("items=0-1", 100))
        assertEquals(LocalStreamServer.Range(10, 99), LocalStreamServer.parseRange("bytes=10-", 100))
        assertEquals(LocalStreamServer.Range(10, 99), LocalStreamServer.parseRange("bytes=10-500", 100))
        assertEquals(LocalStreamServer.Range(90, 99), LocalStreamServer.parseRange("bytes=-10", 100))
        assertEquals(LocalStreamServer.Range.UNSATISFIABLE, LocalStreamServer.parseRange("bytes=100-", 100))
        assertEquals(LocalStreamServer.Range(0, 9), LocalStreamServer.parseRange("bytes=0-9, 20-29", 100))
    }

    @Test fun zeroLengthSuffixRangeIs416() {
        // Valid suffix on an empty video is unsatisfiable; unknown length and bad syntax stay ignored (null).
        assertEquals(LocalStreamServer.Range.UNSATISFIABLE, LocalStreamServer.parseRange("bytes=-8", 0))
        assertNull(LocalStreamServer.parseRange("bytes=-8", -1))
        assertNull(LocalStreamServer.parseRange("bytes=-0", 0))
        assertNull(LocalStreamServer.parseRange("bytes=-x", 0))
        assertEquals(LocalStreamServer.Range(92, 99), LocalStreamServer.parseRange("bytes=-8", 100))
        // Actual HTTP response on a zero-length upstream: 416 with the unsatisfiable headers, no 206 body.
        val url = "https://example.invalid/empty"
        val factory = DataSource.Factory { FixtureDataSource(mapOf(url to ByteArray(0)), mutableListOf()) }
        LocalStreamServer(factory, Uri.parse(url), "empty.mkv").use { empty ->
            val (code, headers, body) = get(empty.address, "bytes=-8")
            assertEquals(416, code)
            assertEquals("bytes */0", headers["content-range"])
            assertEquals("0", headers["content-length"])
            assertEquals(0, body.size)
        }
        // Valid suffix on a non-empty upstream still returns 206 with the tail bytes.
        server().use { srv ->
            val (code, headers, body) = get(srv.address, "bytes=-16")
            assertEquals(206, code)
            assertEquals("bytes 999984-999999/1000000", headers["content-range"])
            assertEquals("16", headers["content-length"])
            assertArrayEquals(video.copyOfRange(999984, 1000000), body)
        }
    }

    @Test fun safeNames() {
        assertEquals("First.Blood.1982.2160p.mkv", LocalStreamServer.safeName("First Blood (1982) 2160p.mkv"))
        assertEquals("Movie.Title.mkv", LocalStreamServer.safeName("Movie Title"))
        assertEquals("a.mp4", LocalStreamServer.safeName("dir/a.mp4"))
        assertEquals("video.mkv", LocalStreamServer.safeName("???"))
    }

    @Test fun subtitlesForOtherPlayers() {
        val subs = listOf(dev.pov.tv.data.StreamSubtitle("https://s/a.srt", "fre", "A"), dev.pov.tv.data.StreamSubtitle("https://s/b.srt", "eng", "B"),
            dev.pov.tv.data.StreamSubtitle("file:///x.srt", "eng"), dev.pov.tv.data.StreamSubtitle("https://s/b.srt", "eng"))
        assertEquals(listOf("https://s/b.srt", "https://s/a.srt"), ExternalPlayer.orderSubtitles(subs, "en").map { it.url })
        assertEquals(listOf("https://s/a.srt", "https://s/b.srt"), ExternalPlayer.orderSubtitles(subs, "").map { it.url })
        assertEquals(emptyList<String>(), ExternalPlayer.orderSubtitles(subs, "off").map { it.url })
    }

    @Test fun playheadFollowsPlayingReadsNotProbes() {
        val big = ByteArray(20 * 1024 * 1024)
        LocalStreamServer(DataSource.Factory { ByteArrayDataSource(big) }, Uri.parse("https://example.invalid/big"), "big.mkv").use { server ->
            assertEquals(-1L, server.playhead)
            get(server.address, "bytes=${big.size - 1024 * 1024}-")              // an index probe at the end: ignored
            assertEquals(-1L, server.playhead)
            get(server.address, "bytes=1000-")                                   // playing from near the start
            assertEquals(big.size.toLong(), server.playhead)
            assertEquals(big.size.toLong(), server.knownSize)
        }
    }

    @Test fun matroskaDuration() {
        fun hex(text: String) = text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val duration = java.nio.ByteBuffer.allocate(4).putFloat(7_200_000f).array()
        // EBML header (empty), Segment of unknown size, Info { TimestampScale 1 ms, Duration 7 200 000 }.
        val mkv = hex("1A45DFA3 80 18538067 01FFFFFFFFFFFFFF 1549A966 8E 2AD7B1 83 0F4240 4489 84") + duration
        assertEquals(7_200_000L, VideoDuration.read(mkv))
    }

    @Test fun mp4Duration() {
        val out = java.io.ByteArrayOutputStream(); val data = java.io.DataOutputStream(out)
        data.writeInt(16); data.writeBytes("ftyp"); data.writeBytes("isom"); data.writeInt(0)
        data.writeInt(36); data.writeBytes("moov")
        data.writeInt(28); data.writeBytes("mvhd"); data.writeInt(0); data.writeInt(0); data.writeInt(0); data.writeInt(1000); data.writeInt(5_400_000)
        assertEquals(5_400_000L, VideoDuration.read(out.toByteArray()))
        assertNull(VideoDuration.read(ByteArray(64)))
    }

    /** A data source that serves fixed bytes per upstream address and records every open. */
    private class FixtureDataSource(
        private val files: Map<String, ByteArray>,
        private val opened: MutableList<String>,
    ) : DataSource {
        private var data: ByteArray? = null
        private var pos = 0
        private var left = 0L
        private var uri: Uri? = null
        override fun addTransferListener(transferListener: TransferListener) {}
        override fun open(dataSpec: DataSpec): Long {
            val key = dataSpec.uri.toString()
            opened += key
            val bytes = files[key] ?: throw java.io.IOException("no fixture for $key")
            uri = dataSpec.uri
            val start = dataSpec.position.toInt()
            require(start in 0..bytes.size) { "fixture open past end: $key at $start" }
            data = bytes; pos = start
            val available = (bytes.size - start).toLong()
            left = if (dataSpec.length == C.LENGTH_UNSET.toLong()) available else minOf(available, dataSpec.length)
            return left
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (left <= 0L) return C.RESULT_END_OF_INPUT
            val count = minOf(length.toLong(), left).toInt()
            System.arraycopy(checkNotNull(data), pos, buffer, offset, count)
            pos += count; left -= count
            return count
        }

        override fun getUri(): Uri? = uri
        override fun getResponseHeaders(): MutableMap<String, List<String>> = mutableMapOf()
        override fun close() { data = null }
    }

    @Test fun relativeHlsSegmentsAreResolvedAgainstTheUpstreamPlaylist() {
        val playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:4,\nseg0.ts\n".toByteArray()
        val segment = ByteArray(100_000) { (it * 17 + 3).toByte() }
        val variant = "#EXTM3U\n#EXTINF:4,\nseg1.ts\n".toByteArray()
        val variantSegment = ByteArray(50_000) { (it * 13 + 5).toByte() }
        val files = mapOf(
            "https://example.invalid/live/b/playlist.m3u8" to playlist,
            "https://example.invalid/live/b/seg0.ts" to segment,
            "https://example.invalid/live/b/hls/variant.m3u8" to variant,
            "https://example.invalid/live/b/hls/seg1.ts?sig=1" to variantSegment,
        )
        val opened = java.util.concurrent.CopyOnWriteArrayList<String>()
        LocalStreamServer(DataSource.Factory { FixtureDataSource(files, opened) },
            Uri.parse("https://example.invalid/live/b/playlist.m3u8"), "Local Live B").use { server ->
            val folder = server.address.substringBeforeLast('/')
            // A relative segment: the player resolves it against the loopback address, the server against the
            // original playlist, so the segment comes from the playlist's own folder upstream.
            val (segCode, segHeaders, segBody) = get("$folder/seg0.ts")
            assertEquals(200, segCode)
            assertArrayEquals(segment, segBody)
            assertEquals("video/mp2t", segHeaders["content-type"])
            assertEquals(segment.size.toString(), segHeaders["content-length"])
            assertTrue("opened: $opened", "https://example.invalid/live/b/seg0.ts" in opened)
            assertEquals(-1L, server.knownSize)   // a segment is not the main video's size
            // The playlist itself is still served at the main address.
            val (code, _, body) = get(server.address)
            assertEquals(200, code); assertArrayEquals(playlist, body)
            assertEquals(playlist.size.toLong(), server.knownSize)
            // A variant playlist in a subfolder, and its segment carrying its own query.
            val (varCode, varHeaders, varBody) = get("$folder/hls/variant.m3u8")
            assertEquals(200, varCode); assertArrayEquals(variant, varBody)
            assertEquals("application/x-mpegurl", varHeaders["content-type"])
            val (queryCode, _, queryBody) = get("$folder/hls/seg1.ts?sig=1")
            assertEquals(200, queryCode); assertArrayEquals(variantSegment, queryBody)
            assertTrue("opened: $opened", "https://example.invalid/live/b/hls/seg1.ts?sig=1" in opened)
            val before = opened.size
            val (prefixCode, prefixHeaders, prefix) = get("$folder/seg0.ts", "bytes=0-99")
            assertEquals(206, prefixCode)
            assertEquals("bytes 0-99/${segment.size}", prefixHeaders["content-range"])
            assertArrayEquals(segment.copyOf(100), prefix)
            assertEquals("reuse the segment opening", 1, opened.size - before)
            assertArrayEquals(segment.takeLast(8).toByteArray(), get("$folder/seg0.ts", "bytes=-8").third)
            assertEquals(416, get("$folder/seg0.ts", "bytes=100000-").first)
            // A range request on a segment.
            val (rangeCode, rangeHeaders, rangeBody) = get("$folder/seg0.ts", "bytes=10-19")
            assertEquals(206, rangeCode)
            assertEquals("bytes 10-19/${segment.size}", rangeHeaders["content-range"])
            assertArrayEquals(segment.copyOfRange(10, 20), rangeBody)
            // Without the token nothing is served, segments either.
            assertEquals(404, get("http://127.0.0.1:" + URL(server.address).port + "/wrongtoken/seg0.ts").first)
        }
    }

    @Test fun relativeNamesResolveAgainstTheUpstreamPlaylistOnly() {
        val upstream = Uri.parse("https://example.invalid/live/b/playlist.m3u8?key=1#frag")
        fun resolved(relative: String) = LocalStreamServer.resolveAgainst(upstream, relative)?.toString()
        assertEquals("https://example.invalid/live/b/seg0.ts", resolved("seg0.ts"))
        assertEquals("https://example.invalid/live/b/hls/variant.m3u8", resolved("hls/variant.m3u8"))
        assertEquals("https://example.invalid/live/shared/seg.ts", resolved("../shared/seg.ts"))
        assertEquals("https://example.invalid/live/b/seg.ts?sig=1", resolved("seg.ts?sig=1"))
        // Absolute names and another authority are never read through the token folder.
        assertNull(resolved("//evil.invalid/seg.ts"))
        assertNull(resolved("https://evil.invalid/seg.ts"))
        assertNull(resolved(""))
    }

    @Test fun warmedStartIsServedThenTheRestStreams() {
        var opens = 0
        LocalStreamServer(DataSource.Factory { opens++; ByteArrayDataSource(video) }, Uri.parse("https://example.invalid/x"), "x.mkv").use { server ->
            server.warm(300_000)
            val before = opens
            val (code, _, body) = get(server.address, "bytes=1000-")
            assertEquals(206, code)
            assertArrayEquals(video.copyOfRange(1000, video.size), body)       // head from memory, then the stream
            assertEquals(before + 1, opens)
            val (_, _, start) = get(server.address, "bytes=0-99")
            assertArrayEquals(video.copyOfRange(0, 100), start)
            assertEquals(before + 1, opens)                                     // answered from the warmed start alone
        }
    }
}
