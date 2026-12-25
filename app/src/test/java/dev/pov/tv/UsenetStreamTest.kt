package dev.pov.tv

import dev.pov.tv.usenet.ByteSource
import dev.pov.tv.usenet.MissingArticleException
import dev.pov.tv.usenet.NntpPool
import dev.pov.tv.usenet.NntpRefusedException
import dev.pov.tv.usenet.NntpServer
import dev.pov.tv.usenet.Nzb
import dev.pov.tv.usenet.NzbFile
import dev.pov.tv.usenet.NzbSegment
import dev.pov.tv.usenet.UnsupportedSetException
import dev.pov.tv.usenet.UsenetMedia
import dev.pov.tv.usenet.UsenetStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UsenetStreamTest {
    /** A news server on localhost holding files cut into yEnc articles. */
    private class FakeServer(val missing: Set<String> = emptySet(), val password: String = "secret", val maxConnections: Int = 100, val corrupt: Boolean = false) {
        /** Halfway through each article, the server pauses this long (a slow connection to a far server). */
        @Volatile var pauseMidArticleMs = 0L
        /** A server that doesn't answer whether an article exists. */
        @Volatile var noStat = false
        /** These articles trickle: a tenth of the body every second (one bad connection among good ones). */
        @Volatile var crawling: Set<String> = emptySet()
        private class Article(val file: ByteArray, val begin: Int, val size: Int, val part: Int, val total: Int, val name: String)
        private val articles = HashMap<String, Article>()
        private var posted = 0
        val socket = ServerSocket(0)
        val busiest = AtomicInteger()
        val served = AtomicInteger()
        private val servedKeys = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun servedIds(): Set<String> = servedKeys
        val accepted = AtomicInteger()
        private val live = AtomicInteger()
        @Volatile var open = true
        /** Articles being sent right now across every fake server, and the most at once: for the chain's limit. */
        val sendingHere = AtomicInteger()

        /** Posts [file] as articles of [partSizes] and returns its NZB entry. */
        fun post(file: ByteArray, partSizes: List<Int>, name: String, subject: String = "\"$name\" yEnc"): NzbFile {
            val id = ++posted
            var at = 0
            val segments = partSizes.mapIndexed { index, size ->
                val key = "f$id-p${index + 1}@test"
                articles[key] = Article(file, at, size, index + 1, partSizes.size, name)
                at += size
                NzbSegment(index + 1, size + 900L, key)
            }
            check(at == file.size)
            return NzbFile(subject, segments)
        }

        init {
            Thread {
                while (open) {
                    val client = try { socket.accept() } catch (_: IOException) { break }
                    accepted.incrementAndGet()
                    Thread { try { serve(client) } catch (_: IOException) {} finally { client.close() } }.start()
                }
            }.start()
        }

        private fun serve(client: Socket) {
            val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val out = client.getOutputStream()
            fun line(text: String) { out.write((text + "\r\n").toByteArray(Charsets.ISO_8859_1)) }
            if (live.incrementAndGet() > maxConnections) { live.decrementAndGet(); line("502 Too many connections"); out.flush(); return }
            try {
                busiest.accumulateAndGet(live.get(), ::maxOf)
                line("200 hello"); out.flush()
                while (true) {
                    val command = input.readLine() ?: return
                    when {
                        command.startsWith("AUTHINFO USER ") -> line("381 PASS required")
                        command.startsWith("AUTHINFO PASS ") -> line(if (command.removePrefix("AUTHINFO PASS ") == password) "281 Welcome" else "481 Authentication failed")
                        command.startsWith("BODY <") -> {
                            val key = command.removePrefix("BODY <").removeSuffix(">")
                            val article = articles[key]
                            if (article == null || key in missing) line("430 No such article")
                            else {
                                served.incrementAndGet(); servedKeys += key; line("222 0 <$key>")
                                val body = encode(article)
                                sendingHere.incrementAndGet()
                                // Counted until just before the article's last byte: the client can't have the whole
                                // article (and ask for the next) before this one stops counting. Counting until write()
                                // returned overlapped the next article on slow machines (CI saw 4 with a limit of 3).
                                var counted = true
                                try {
                                    if (key in crawling) {
                                        val step = body.size / 10
                                        for (part in 0 until 9) { out.write(body, part * step, step); out.flush(); Thread.sleep(1_000) }
                                        out.write(body, 9 * step, body.size - 9 * step - 1)
                                    } else if (pauseMidArticleMs > 0) {
                                        out.write(body, 0, body.size / 2); out.flush(); Thread.sleep(pauseMidArticleMs)
                                        out.write(body, body.size / 2, body.size - body.size / 2 - 1)
                                    } else out.write(body, 0, body.size - 1)
                                    out.flush(); sendingHere.decrementAndGet(); counted = false
                                    out.write(body, body.size - 1, 1)
                                } finally { if (counted) sendingHere.decrementAndGet() }
                            }
                        }
                        command.startsWith("STAT <") && !noStat -> command.removePrefix("STAT <").removeSuffix(">").let { key ->
                            line(if (key in articles && key !in missing) "223 0 <$key>" else "430 No such article") }
                        else -> line("500 What?")
                    }
                    if (!input.ready()) out.flush()
                }
            } finally { live.decrementAndGet() }
        }

        /** One article body: yEnc lines of 128 encoded bytes, dot-stuffed, ending with the lone dot. */
        private fun encode(article: Article): ByteArray {
            val out = ByteArrayOutputStream(article.size + article.size / 40 + 300)
            fun text(value: String) = out.write((value + "\r\n").toByteArray(Charsets.ISO_8859_1))
            text("=ybegin part=${article.part} total=${article.total} line=128 size=${article.file.size} name=${article.name}")
            text("=ypart begin=${article.begin + 1} end=${article.begin + article.size}")
            val line = ByteArrayOutputStream(140)
            fun endLine() {
                val bytes = line.toByteArray(); line.reset()
                if (bytes.isNotEmpty() && bytes[0] == '.'.code.toByte()) out.write('.'.code)
                out.write(bytes); out.write('\r'.code); out.write('\n'.code)
            }
            for (at in article.begin until article.begin + article.size) {
                val value = (article.file[at] + 42) and 0xFF
                if (value == 0 || value == 10 || value == 13 || value == 61) { line.write('='.code); line.write((value + 64) and 0xFF) } else line.write(value)
                if (line.size() >= 128) endLine()
            }
            if (line.size() > 0) endLine()
            val crc = CRC32().apply { update(article.file, article.begin, article.size) }
            text("=yend size=${article.size} part=${article.part} pcrc32=${java.lang.Long.toHexString(if (corrupt) crc.value xor 1L else crc.value).padStart(8, '0')}")
            text(".")
            return out.toByteArray()
        }

        fun server(pass: String = password) = NntpServer("127.0.0.1", socket.localPort, false, "user", pass)
        fun close() { open = false; socket.close() }
    }

    private val servers = ArrayList<FakeServer>()
    private val pools = ArrayList<NntpPool>()
    @After fun tearDown() { pools.forEach { it.close() }; servers.forEach { it.close() } }

    private fun server(missing: Set<String> = emptySet(), maxConnections: Int = 100) = FakeServer(missing, maxConnections = maxConnections).also { servers += it }

    /** TorBox allows 10 connections and all of them stream: the check must not need one more. */
    @Test fun theMissingPartsCheckUsesTheStreamsOwnConnection() {
        val server = server(missing = setOf("f1-p3@test"), maxConnections = 1)
        val file = ByteArray(40_000) { it.toByte() }
        val ids = server.post(file, List(4) { 10_000 }, "a.mkv").segments.map { it.messageId }
        val pool = NntpPool(server.server(), 1, 2).also { pools += it }
        server.pauseMidArticleMs = 50
        val reading = (1..20).map { pool.fetch(ids[it % 2], false) }
        assertEquals(listOf("f1-p3@test"), pool.missing(ids))
        reading.forEach { assertEquals(10_000, checkNotNull(it.await(10_000)).size) }
        assertEquals(1, server.accepted.get())
    }

    @Test fun aServerThatCannotCheckStillStreamsOnTheSameConnection() {
        val server = server(maxConnections = 1).apply { noStat = true }
        val ids = server.post(ByteArray(20_000), List(2) { 10_000 }, "a.mkv").segments.map { it.messageId }
        val pool = NntpPool(server.server(), 1, 2).also { pools += it }
        try { pool.missing(ids); throw AssertionError("the check should fail") } catch (_: IOException) {}
        assertEquals(10_000, checkNotNull(pool.fetch(ids[0], true).await(10_000)).size)
        assertEquals(1, server.accepted.get())
    }
    private fun pool(server: FakeServer, connections: Int, depth: Int = 1, pass: String = server.password) =
        NntpPool(server.server(pass), connections, depth).also { pools += it }

    @Test fun `a slow sign-in doesn't hold up the first articles when another connection is ready`() {
        val server = server()
        val file = Random(7).nextBytes(4000)
        val nzb = server.post(file, listOf(2000, 2000), "slow.mkv")
        // The first connection takes 3 s to open (a bad route's TLS handshake); the second opens at once.
        val opened = AtomicInteger()
        val pool = NntpPool(server.server(), 2, open = { target ->
            if (opened.incrementAndGet() == 1) Thread.sleep(3_000)
            dev.pov.tv.usenet.NntpConnection.openSocket(target)
        }).also { pools += it }
        val started = System.nanoTime()
        val first = pool.fetch(nzb.segments[0].messageId)
        val second = pool.fetch(nzb.segments[1].messageId)
        while (!first.done && System.nanoTime() - started < 10_000_000_000L) Thread.sleep(10)
        val firstMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("the first article waited for the slow sign-in (${firstMs} ms)", first.result != null && firstMs < 1_500)
        while (!second.done && System.nanoTime() - started < 10_000_000_000L) Thread.sleep(10)
        assertTrue(second.result != null)
    }

    private fun even(total: Int, part: Int) = ArrayList<Int>().apply { var left = total; while (left > 0) { add(minOf(part, left)); left -= part } }

    private fun readAll(source: ByteSource, from: Long, count: Int): ByteArray {
        val out = ByteArray(count)
        var done = 0
        while (done < count) {
            val read = source.read(from + done, out, done, minOf(count - done, 9000))
            if (read < 0) break
            done += read
        }
        return out.copyOf(done)
    }

    private fun assertReadsLike(file: ByteArray, source: ByteSource, seed: Int) {
        assertEquals(file.size.toLong(), source.size)
        assertArrayEquals(file, readAll(source, 0, file.size))
        val random = Random(seed)
        repeat(40) {
            val from = random.nextInt(file.size); val count = minOf(random.nextInt(1, 150_000), file.size - from)
            assertArrayEquals("from $from", file.copyOfRange(from, from + count), readAll(source, from.toLong(), count))
        }
        assertEquals(-1, source.read(file.size.toLong(), ByteArray(10), 0, 10))
    }

    // ---- RAR volume builders ----

    private fun le(value: Long, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }
    private fun vint(value: Long): ByteArray {
        val out = ByteArrayOutputStream(); var left = value
        while (true) { val low = (left and 0x7F).toInt(); left = left ushr 7; if (left == 0L) { out.write(low); break }; out.write(low or 0x80) }
        return out.toByteArray()
    }

    /** Old-format (RAR 4) volumes holding [inner] stored under [name], [perVolume] data bytes each. */
    private fun rar4(inner: ByteArray, name: String, perVolume: Int, method: Int = 0x30, large: Boolean = false, password: Boolean = false): List<ByteArray> {
        val count = (inner.size + perVolume - 1) / perVolume
        return (0 until count).map { index ->
            val data = inner.copyOfRange(index * perVolume, minOf(inner.size, (index + 1) * perVolume))
            val nameBytes = name.toByteArray()
            var flags = 0x8000 or (if (index > 0) 0x01 else 0) or (if (index < count - 1) 0x02 else 0) or (if (large) 0x100 else 0) or (if (password) 0x04 else 0)
            val headSize = 32 + (if (large) 8 else 0) + nameBytes.size
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf('R'.code.toByte(), 'a'.code.toByte(), 'r'.code.toByte(), '!'.code.toByte(), 0x1a, 0x07, 0x00))
            out.write(byteArrayOf(0, 0, 0x73) + le(if (index == 0) 0x0101 else 0x0001, 2) + le(13, 2) + ByteArray(6))
            out.write(byteArrayOf(0, 0, 0x74) + le(flags.toLong(), 2) + le(headSize.toLong(), 2) + le(data.size.toLong(), 4) + le(inner.size.toLong(), 4) +
                byteArrayOf(2) + ByteArray(4) + ByteArray(4) + byteArrayOf(0x14, method.toByte()) + le(nameBytes.size.toLong(), 2) + le(0x20, 4) +
                (if (large) ByteArray(8) else ByteArray(0)) + nameBytes)
            out.write(data)
            out.write(byteArrayOf(0, 0, 0x7b) + le(0x4000, 2) + le(7, 2))
            out.toByteArray()
        }
    }

    /** New-format (RAR 5) volumes: [extra] small files stored whole in the first volume, then [inner] across all of them. */
    private fun rar5(inner: ByteArray, name: String, perVolume: Int, extra: List<Pair<String, ByteArray>> = emptyList()): List<ByteArray> {
        fun block(body: ByteArray) = ByteArray(4) + vint(body.size.toLong()) + body
        fun file(fileName: String, data: ByteArray, total: Int, before: Boolean, after: Boolean): ByteArray {
            val flags = 0x02L or (if (before) 0x08 else 0) or (if (after) 0x10 else 0)
            val nameBytes = fileName.toByteArray()
            return block(vint(2) + vint(flags) + vint(data.size.toLong()) + vint(0) + vint(total.toLong()) + vint(0x20) + vint(0) + vint(0) +
                vint(nameBytes.size.toLong()) + nameBytes) + data
        }
        val count = (inner.size + perVolume - 1) / perVolume
        return (0 until count).map { index ->
            val data = inner.copyOfRange(index * perVolume, minOf(inner.size, (index + 1) * perVolume))
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf('R'.code.toByte(), 'a'.code.toByte(), 'r'.code.toByte(), '!'.code.toByte(), 0x1a, 0x07, 0x01, 0x00))
            out.write(block(vint(1) + vint(0) + vint(1)))
            if (index == 0) extra.forEach { (extraName, bytes) -> out.write(file(extraName, bytes, bytes.size, before = false, after = false)) }
            out.write(file(name, data, inner.size, before = index > 0, after = index < count - 1))
            out.write(block(vint(5) + vint(0) + vint(0)))
            out.toByteArray()
        }
    }

    /** New-format volumes holding several stored [files] laid end to end, [perVolume] data bytes each, split across volumes. */
    private fun rar5Set(files: List<Pair<String, ByteArray>>, perVolume: Int): List<ByteArray> {
        fun block(body: ByteArray) = ByteArray(4) + vint(body.size.toLong()) + body
        fun file(fileName: String, data: ByteArray, total: Int, before: Boolean, after: Boolean): ByteArray {
            val flags = 0x02L or (if (before) 0x08 else 0) or (if (after) 0x10 else 0)
            val nameBytes = fileName.toByteArray()
            return block(vint(2) + vint(flags) + vint(data.size.toLong()) + vint(0) + vint(total.toLong()) + vint(0x20) + vint(0) + vint(0) +
                vint(nameBytes.size.toLong()) + nameBytes) + data
        }
        val volumes = ArrayList<ByteArray>()
        var out = ByteArrayOutputStream(); var room = perVolume
        fun open() { out = ByteArrayOutputStream(); room = perVolume
            out.write(byteArrayOf('R'.code.toByte(), 'a'.code.toByte(), 'r'.code.toByte(), '!'.code.toByte(), 0x1a, 0x07, 0x01, 0x00)); out.write(block(vint(1) + vint(0) + vint(1))) }
        fun close() { out.write(block(vint(5) + vint(0) + vint(0))); volumes += out.toByteArray() }
        open()
        files.forEachIndexed { index, (name, data) ->
            var at = 0
            while (at < data.size) {
                if (room == 0) { close(); open() }
                val take = minOf(room, data.size - at)
                out.write(file(name, data.copyOfRange(at, at + take), data.size, before = at > 0, after = at + take < data.size))
                at += take; room -= take
            }
            if (room == 0 && index < files.lastIndex) { close(); open() }
        }
        close()
        return volumes
    }

    private fun mkv(size: Int, seed: Int) = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + Random(seed).nextBytes(size - 4)

    // ---- tests ----
    @Test fun `scrambled sample led RAR ignores trailing sidecar when retrying by article name`() {
        val server = server()
        val movie = mkv(450_000, 71)
        val parts = rar5Set(listOf("sample.mkv" to mkv(100_000, 1),
            "Film.mkv" to movie), 100_000)
        val files = parts.mapIndexed { i, bytes ->
            server.post(bytes, even(bytes.size, 40_000), "movie.part%02d.rar".format(i + 1), "hidden $i")
        } + server.post(ByteArray(100), listOf(100), "info.nfo", "hidden info")
        val opened = UsenetMedia.open(pool(server, 4), Nzb(files, null))
        assertEquals("Film.mkv", opened.name)
        assertReadsLike(movie, opened.source, 3)
    }

    @Test fun `missing episode after a sample reports an episode error`() {
        val server = server()
        val parts = rar5Set(listOf("sample.mkv" to mkv(100_000, 1),
            "Series.S01E01.mkv" to mkv(200_000, 71)), 100_000)
        val files = parts.mapIndexed { i, bytes ->
            server.post(bytes, even(bytes.size, 40_000), "series.part%02d.rar".format(i + 1))
        }
        try {
            UsenetMedia.open(pool(server, 4), Nzb(files, null), episode = 1 to 2)
            fail("Missing episode should be rejected")
        } catch (error: UnsupportedSetException) {
            assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("episode"))
        }
    }

    @Test fun `inner movie starts on a later volume after a teaser`() {
        val movie = mkv(450_000, 71)
        val inner = rar5Set(listOf("teaser.mp4" to mkv(130_000, 72),
            "Trailer.Park.Boys.2006.mkv" to movie), 100_000)
        checkFeature(inner.mapIndexed { i, bytes -> "movie.part%02d.rar".format(i + 1) to bytes }, 180_000, movie)
    }

    @Test fun `7z keeps the requested episode ahead of a larger matching trailer and other episodes`() {
        val directory = java.nio.file.Files.createTempDirectory("archive-video").toFile()
        try {
            val movie = mkv(310_000, 41)
            val archive = java.io.File(directory, "series.7z")
            org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(archive).use { out ->
                out.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY)
                fun put(name: String, bytes: ByteArray) {
                    val entry = org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry()
                    entry.name = name
                    out.putArchiveEntry(entry)
                    out.write(bytes)
                    out.closeArchiveEntry()
                }
                put("Show.S01E01.mkv", mkv(500_000, 42))
                put("Trailers/Show.S01E02.mkv", mkv(400_000, 43))
                put("Show.S01E02.mkv", movie)
            }
            val server = server()
            val bytes = archive.readBytes()
            val nzb = Nzb(listOf(server.post(bytes, even(bytes.size, 40_000), archive.name)), null)
            val opened = UsenetMedia.open(pool(server, 4), nzb, directory, episode = 1 to 2)
            assertEquals("Show.S01E02.mkv", opened.name)
            assertReadsLike(movie, opened.source, 3)
        } finally { directory.deleteRecursively() }
    }

    private fun checkFeature(files: List<Pair<String, ByteArray>>, partSize: Int, movie: ByteArray) {
        val server = server()
        val outer = rar5Set(files, perVolume = partSize)
        val nzb = Nzb(outer.mapIndexed { i, bytes ->
            server.post(bytes, even(bytes.size, 40_000), "repack.part%02d.rar".format(i + 1))
        }, null)
        val opened = UsenetMedia.open(pool(server, 4), nzb)
        assertEquals("Trailer.Park.Boys.2006.mkv", opened.name)
        assertReadsLike(movie, opened.source, 8)
    }

    @Test fun `outer trailer does not hide a movie in a nested RAR`() {
        val movie = mkv(450_000, 71)
        val inner = rar5(movie, "Trailer.Park.Boys.2006.mkv", perVolume = 100_000)
        checkFeature(listOf("Movie.TRAILER.1080p.mp4" to mkv(60_000, 72)) +
            inner.mapIndexed { i, bytes -> "movie.part%02d.rar".format(i + 1) to bytes }, 180_000, movie)
    }

    @Test fun `movie can begin after a sample spans RAR volumes`() {
        val movie = mkv(450_000, 71)
        checkFeature(listOf("Sample/clip.mkv" to mkv(130_000, 72),
            "Trailer.Park.Boys.2006.mkv" to movie), 100_000, movie)
    }

    @Test fun `larger trailer does not outrank direct feature`() {
        val movie = mkv(450_000, 71)
        checkFeature(listOf("Movie-trailer.mkv" to mkv(500_000, 72),
            "Trailer.Park.Boys.2006.mkv" to movie), 1_000_000, movie)
    }


    @Test fun `RAR volumes inside a RAR set play straight from the outer volumes`() {
        val video = mkv(1_300_000, 71)
        val server = server()
        val inner = rar5(video, "Movie.2024.1080p.mkv", perVolume = 200_000)
        val innerFiles = listOf("info.nfo" to Random(5).nextBytes(900)) + inner.mapIndexed { index, bytes -> "movie.part%02d.rar".format(index + 1) to bytes }
        val outer = rar5Set(innerFiles, perVolume = 330_000)
        val nzb = Nzb(outer.mapIndexed { index, bytes -> server.post(bytes, even(bytes.size, 40_000), "repack.part%02d.rar".format(index + 1)) }, null)
        val opened = UsenetMedia.open(pool(server, 4), nzb)
        assertEquals("Movie.2024.1080p.mkv", opened.name)
        assertTrue(opened.kind, opened.kind.startsWith("RAR in RAR"))
        assertArrayEquals(video.copyOfRange(900_000, 900_700), readAll(opened.source, 900_000, 700))
        assertReadsLike(video, opened.source, 8)
    }

    @Test fun `RAR volumes inside a split 7z play instead of the sample beside them`() {
        val directory = java.nio.file.Files.createTempDirectory("pov-rar-in-7z").toFile()
        try {
            val video = mkv(1_300_000, 73)
            val sample = mkv(60_000, 74)
            val inner = rar5(video, "Stolen.2023.1080p.mkv", perVolume = 200_000)
            val archive = java.io.File(directory, "outer.7z")
            org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(archive).use { out ->
                out.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY)
                fun put(name: String, bytes: ByteArray) {
                    val entry = org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry(); entry.name = name
                    out.putArchiveEntry(entry); out.write(bytes); out.closeArchiveEntry()
                }
                put("Stolen/stolen.nfo", Random(6).nextBytes(500))
                put("Stolen/Sample/stolen-sample.mkv", sample)
                inner.forEachIndexed { index, bytes -> put("Stolen/stolen.part%02d.rar".format(index + 1), bytes) }
            }
            val packed = archive.readBytes()
            val server = server()
            val parts = packed.asList().chunked(400_000).map { it.toByteArray() }
            val nzb = Nzb(parts.mapIndexed { i, part -> server.post(part, even(part.size, 40_000), "x9bd.7z.%03d".format(i + 1)) }, null)
            val logs = java.util.Collections.synchronizedList(ArrayList<String>())
            val opened = UsenetMedia.open(pool(server, 4), nzb, directory, { logs += it })
            assertEquals(logs.joinToString("\n"), "Stolen.2023.1080p.mkv", opened.name)
            assertTrue(opened.kind, opened.kind.startsWith("RAR in 7z"))
            assertEquals(video.size.toLong(), opened.source.size)
            assertArrayEquals(video.copyOfRange(700_000, 700_900), readAll(opened.source, 700_000, 900))
            assertReadsLike(video, opened.source, 8)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `a 7z inside a RAR set plays through the outer volumes`() {
        val directory = java.nio.file.Files.createTempDirectory("pov-nested-7z").toFile()
        try {
            val video = mkv(700_000, 72)
            val archive = java.io.File(directory, "inner.7z")
            org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(archive).use { out ->
                out.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY)
                val entry = org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry()
                entry.name = "Show.S01E02.mkv"
                out.putArchiveEntry(entry); out.write(video); out.closeArchiveEntry()
            }
            val server = server()
            val outer = rar5Set(listOf("show.7z" to archive.readBytes()), perVolume = 150_000)
            val nzb = Nzb(outer.mapIndexed { index, bytes -> server.post(bytes, even(bytes.size, 30_000), "show.part%02d.rar".format(index + 1)) }, null)
            val opened = UsenetMedia.open(pool(server, 3), nzb, directory)
            assertEquals("Show.S01E02.mkv", opened.name)
            assertTrue(opened.kind, opened.kind.startsWith("7z in RAR"))
            assertReadsLike(video, opened.source, 9)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `nzb lists files and articles in order and refuses unsafe message ids`() {
        val nzb = Nzb.parse("""<?xml version="1.0"?><!DOCTYPE nzb PUBLIC "x" "http://example.invalid/nzb.dtd"><nzb>
            <head><meta type="password">pw&amp;1</meta></head>
            <file poster="a &lt;b@c&gt;" date="1" subject="My &quot;file&quot; (1/2)"><groups><group>g</group></groups><segments>
              <segment bytes="20" number="2">two@x</segment><segment bytes="10" number="1">one&amp;1@x</segment>
              <segment bytes="5" number="3">bad id
BODY evil</segment>
            </segments></file>
            <file subject="second"><segments><segment number="1" bytes="7">s@x</segment></segments></file></nzb>""")
        assertEquals("pw&1", nzb.password)
        assertEquals(2, nzb.files.size)
        assertEquals("My \"file\" (1/2)", nzb.files[0].subject)
        assertEquals(listOf("one&1@x", "two@x"), nzb.files[0].segments.map { it.messageId })
        assertEquals(30L, nzb.files[0].statedBytes)
        assertEquals(listOf("s@x"), nzb.files[1].segments.map { it.messageId })
    }

    @Test fun `a file reads back whole and from any position over several pipelined connections`() {
        for (depth in listOf(1, 2, 3, 10, 20)) {
        val file = Random(7).nextBytes(1_000_003)
        val server = server()
        val posted = server.post(file, even(file.size, 64_000), "test video.mkv")
        val stream = UsenetStream(pool(server, connections = 4, depth = depth), posted.segments, windowBytes = 640_000)
        stream.prepare()
        assertEquals("test video.mkv", stream.name)
        assertReadsLike(file, stream, 11)
        assertTrue("used ${server.busiest.get()} connections", server.busiest.get() in 2..4)
        }
    }

    @Test fun `a warm connection is used by the next pool instead of signing in again`() {
        val file = Random(11).nextBytes(200_000)
        val server = server()
        val posted = server.post(file, even(file.size, 50_000), "warm.mkv")
        dev.pov.tv.usenet.WarmConnections.warm(server.server(), 1)
        val deadline = System.currentTimeMillis() + 5_000
        while (server.accepted.get() < 1 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        Thread.sleep(200)                                  // let the warm connection finish signing in
        val stream = UsenetStream(pool(server, connections = 1), posted.segments, windowBytes = 100_000)
        stream.prepare()
        assertReadsLike(file, stream, 3)
        assertEquals("the pool reused the warm connection", 1, server.accepted.get())
    }

    @Test fun `prestart signs connections in before any article is asked for`() {
        val file = Random(12).nextBytes(200_000)
        val server = server()
        val posted = server.post(file, even(file.size, 50_000), "early.mkv")
        val pool = pool(server, connections = 4)
        pool.prestart(3)
        val deadline = System.currentTimeMillis() + 5_000
        while (pool.connected < 3 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(3, pool.connected)
        assertTrue(pool.firstConnectedAt > 0)
        val stream = UsenetStream(pool, posted.segments, windowBytes = 100_000)
        stream.prepare()
        assertReadsLike(file, stream, 4)
    }

    @Test fun `an MKV's seek index is fetched at open, where its SeekHead says, and survives read-ahead`() {
        val cuesAt = 600_000L
        val head = MkvIndexTest.head(cuesAt - MkvIndexTest.segmentStart())
        val file = head + Random(13).nextBytes(800_000 - head.size)
        val server = server()
        val nzb = Nzb(listOf(server.post(file, even(file.size, 40_000), "Film.2020.1080p.mkv")), null)
        val opened = UsenetMedia.open(pool(server, 2), nzb)
        val cuesArticle = (cuesAt / 40_000).toInt() + 1
        val deadline = System.currentTimeMillis() + 5_000
        while (!server.servedIds().contains("f1-p$cuesArticle@test") && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("the Cues article was fetched before the player asked", server.servedIds().contains("f1-p$cuesArticle@test"))
        // The player reads the head, then a little further (read-ahead moves on), then jumps to the Cues.
        readAll(opened.source, 0, 120_000)
        assertArrayEquals(file.copyOfRange(cuesAt.toInt(), cuesAt.toInt() + 50_000), readAll(opened.source, cuesAt, 50_000))
        assertReadsLike(file, opened.source, 5)
    }

    @Test fun `the video's opening is fetched beside its seek index and survives the player's jump there`() {
        val cuesAt = 11_000_000L
        val head = MkvIndexTest.head(cuesAt - MkvIndexTest.segmentStart())
        val file = head + Random(19).nextBytes(12_000_000 - head.size)
        val server = server()
        val nzb = Nzb(listOf(server.post(file, even(file.size, 384_000), "Film.2020.1080p.mkv")), null)
        val opened = UsenetMedia.open(pool(server, 3), nzb)
        // Article 20 holds byte ~7.3 MB: inside the opening that is asked for at open, before the player reads past the head.
        val deadline = System.currentTimeMillis() + 10_000
        while (!server.servedIds().contains("f1-p20@test") && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("the opening was fetched before the player asked", server.servedIds().contains("f1-p20@test"))
        // Articles served more than once (the first article is asked twice at open, on purpose).
        fun repeats() = server.served.get() - server.servedIds().size
        val repeatsBefore = repeats()
        // The player peeks at the head, jumps to the Cues, then plays from the start: the opening isn't fetched again.
        readAll(opened.source, 0, 4_000)
        assertArrayEquals(file.copyOfRange(cuesAt.toInt(), cuesAt.toInt() + 50_000), readAll(opened.source, cuesAt, 50_000))
        assertArrayEquals(file.copyOfRange(0, 7_000_000), readAll(opened.source, 0, 7_000_000))
        val again = repeats() - repeatsBefore
        assertTrue("the opening wasn't let go when the player jumped to the Cues ($again articles fetched again)", again <= 3)
        assertReadsLike(file, opened.source, 5)
    }

    @Test fun `an MKV in RAR volumes has its seek index in the last volume fetched at open`() {
        val cuesAt = 1_150_000L
        val head = MkvIndexTest.head(cuesAt - MkvIndexTest.segmentStart())
        val inner = head + Random(17).nextBytes(1_200_000 - head.size)
        val server = server()
        val volumes = rar4(inner, "Film.2024.2160p.mkv", perVolume = 200_000)
        val names = listOf("film.rar") + (0 until volumes.size - 1).map { "film.r%02d".format(it) }
        val nzb = Nzb(volumes.mapIndexed { index, bytes -> server.post(bytes, even(bytes.size, 30_000), names[index]) }, null)
        val opened = UsenetMedia.open(pool(server, 3), nzb)
        val lastVolume = volumes.size
        // Beyond the last volume's first article (its size): the Cues articles, asked for before the player jumps there.
        val deadline = System.currentTimeMillis() + 5_000
        fun cuesFetched() = server.servedIds().any { it.startsWith("f$lastVolume-p") && it != "f$lastVolume-p1@test" }
        while (!cuesFetched() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("the last volume's Cues articles were fetched before the player asked", cuesFetched())
        readAll(opened.source, 0, 4_000)
        assertArrayEquals(inner.copyOfRange(cuesAt.toInt(), cuesAt.toInt() + 40_000), readAll(opened.source, cuesAt, 40_000))
        assertReadsLike(inner, opened.source, 3)
    }

    @Test fun `parts of uneven sizes are still found by position`() {
        val file = Random(3).nextBytes(500_000)
        val sizes = listOf(64_000) + even(file.size - 64_000 - 30_000, 50_000) + listOf(30_000)
        val server = server()
        val stream = UsenetStream(pool(server, 3), server.post(file, sizes, "a.mkv").segments, windowBytes = 300_000)
        stream.prepare()
        assertReadsLike(file, stream, 5)
    }

    @Test fun `a missing article fails the read with that reason`() {
        val file = Random(1).nextBytes(300_000)
        val server = server(missing = setOf("f1-p4@test"))
        val stream = UsenetStream(pool(server, 2), server.post(file, even(file.size, 50_000), "a.mkv").segments)
        assertArrayEquals(file.copyOfRange(0, 150_000), readAll(stream, 0, 150_000))
        try { readAll(stream, 150_000, 10); fail("expected a missing article") } catch (_: MissingArticleException) {}
        // The articles after the hole are still readable.
        assertArrayEquals(file.copyOfRange(200_000, 300_000), readAll(stream, 200_000, 100_000))
    }

    @Test fun `a wrong password fails with the server's refusal`() {
        val server = server()
        val posted = server.post(Random(2).nextBytes(100_000), even(100_000, 50_000), "a.mkv")
        val made = pool(server, 2, pass = "wrong")
        try { UsenetStream(made, posted.segments).prepare(); fail("expected a refusal") } catch (error: NntpRefusedException) { assertEquals(481, error.code) }
        assertEquals(0, made.connected)
    }

    @Test fun `connections the server refuses are left out and the rest carry the file`() {
        val file = Random(9).nextBytes(800_000)
        val server = server(maxConnections = 2)
        val made = pool(server, 6)
        val stream = UsenetStream(made, server.post(file, even(file.size, 40_000), "a.mkv").segments, windowBytes = 400_000)
        assertArrayEquals(file, readAll(stream, 0, file.size))
        assertTrue(made.connected <= 2)
        // Connections sign in before taking articles, so the two allowed ones can carry the whole file before a
        // refused one's answer is in: wait for it instead of checking the instant the read ends.
        val deadline = System.currentTimeMillis() + 3_000
        while (made.refusal == null && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(502, made.refusal?.code)
    }

    @Test fun `a closed stream stops readers`() {
        val server = server()
        val made = pool(server, 2)
        val stream = UsenetStream(made, server.post(Random(4).nextBytes(200_000), even(200_000, 50_000), "a.mkv").segments)
        stream.prepare()
        stream.close(); made.close()
        try { stream.read(120_000, ByteArray(10), 0, 10); fail("expected closed") } catch (_: IOException) {}
        assertNull(made.refusal)
    }

    @Test fun `a video beside its repair files plays as a plain file`() {
        val file = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + Random(21).nextBytes(400_000)
        val server = server()
        val nzb = Nzb(listOf(
            server.post(Random(1).nextBytes(90_000), even(90_000, 30_000), "Show.S01E02.1080p.vol00+01.par2"),
            server.post(file, even(file.size, 30_000), "Show.S01E02.1080p.mkv", subject = "[1/3] - \"Show.S01E02.1080p.mkv\" yEnc (1/14)"),
            server.post("nfo".toByteArray(), listOf(3), "Show.S01E02.1080p.nfo")), null)
        val opened = UsenetMedia.open(pool(server, 3), nzb)
        assertEquals("Show.S01E02.1080p.mkv", opened.name)
        assertEquals("single file", opened.kind)
        assertReadsLike(file, opened.source, 2)
    }

    @Test fun `a season pack plays the asked episode, not the biggest file, and refuses one it can't find`() {
        val header = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())
        val first = header + Random(31).nextBytes(500_000)          // episode 1 is the biggest file
        val second = header + Random(32).nextBytes(300_000)
        val server = server()
        val nzb = Nzb(listOf(
            server.post(first, even(first.size, 50_000), "Show.S01E01.1080p.mkv"),
            server.post(second, even(second.size, 50_000), "Show.S01E02.1080p.mkv")), null)
        val opened = UsenetMedia.open(pool(server, 3), nzb, episode = 1 to 2)
        assertEquals("Show.S01E02.1080p.mkv", opened.name)
        assertReadsLike(second, opened.source, 2)
        opened.source.close()
        try { UsenetMedia.open(pool(server, 3), nzb, episode = 1 to 9); fail("expected a refusal") }
        catch (error: UnsupportedSetException) { assertTrue(error.message, "S01E09" in error.message!!) }
    }

    @Test fun `a stored old-format set with scrambled subjects reads straight through its volumes`() {
        val inner = Random(31).nextBytes(1_500_000)
        val server = server()
        val volumes = rar4(inner, "Movie.2023.1080p.mkv", perVolume = 200_000)
        val names = listOf("movie.rar") + (0 until volumes.size - 1).map { "movie.r%02d".format(it) }
        val nzb = Nzb(volumes.mapIndexed { index, bytes -> server.post(bytes, even(bytes.size, 30_000), names[index], subject = "x${Random(index).nextInt()}") }, null)
        val opened = UsenetMedia.open(pool(server, 4), nzb)
        assertEquals("Movie.2023.1080p.mkv", opened.name)
        assertEquals("RAR · 8 parts", opened.kind)
        // A jump into the middle of a far volume, before anything else has been read.
        assertArrayEquals(inner.copyOfRange(1_050_000, 1_050_500), readAll(opened.source, 1_050_000, 500))
        assertReadsLike(inner, opened.source, 3)
    }

    @Test fun `named volumes listed out of order are put in volume order`() {
        val inner = Random(41).nextBytes(900_000)
        val server = server()
        val volumes = rar4(inner, "Film.mkv", perVolume = 150_000, large = true)
        val names = listOf("film.rar") + (0 until volumes.size - 1).map { "film.r%02d".format(it) }
        // Alphabetical listing puts .r00 … before .rar.
        val order = (1 until volumes.size).toList() + 0
        val nzb = Nzb(order.map { server.post(volumes[it], even(volumes[it].size, 40_000), names[it]) }, null)
        assertReadsLike(inner, UsenetMedia.open(pool(server, 3), nzb).source, 4)
    }

    @Test fun `scrambled subjects listed out of order are sorted by the names inside the articles`() {
        val inner = Random(51).nextBytes(700_000)
        val server = server()
        val volumes = rar4(inner, "Film.mkv", perVolume = 150_000)
        val names = listOf("film.rar") + (0 until volumes.size - 1).map { "film.r%02d".format(it) }
        val order = (1 until volumes.size).toList() + 0
        val nzb = Nzb(order.map { server.post(volumes[it], even(volumes[it].size, 40_000), names[it], subject = "scrambled $it") }, null)
        assertReadsLike(inner, UsenetMedia.open(pool(server, 3), nzb).source, 6)
    }

    @Test fun `a new-format set with small files before the video is read too`() {
        val inner = Random(61).nextBytes(1_100_000)
        val server = server()
        val volumes = rar5(inner, "Movie.2160p.mkv", perVolume = 250_000, extra = listOf("info.nfo" to Random(1).nextBytes(700), "Sample.txt" to Random(2).nextBytes(90_000)))
        val nzb = Nzb(volumes.mapIndexed { index, bytes -> server.post(bytes, even(bytes.size, 50_000), "movie.part%02d.rar".format(index + 1)) } +
            server.post(Random(8).nextBytes(60_000), even(60_000, 30_000), "movie.vol00+02.par2"), null)
        val opened = UsenetMedia.open(pool(server, 4), nzb)
        assertEquals("Movie.2160p.mkv", opened.name)
        assertReadsLike(inner, opened.source, 7)
    }

    @Test fun `compressed or password-protected sets are refused with the reason`() {
        val server = server()
        fun open(volumes: List<ByteArray>) = UsenetMedia.open(pool(server, 2), Nzb(volumes.mapIndexed { index, bytes ->
            server.post(bytes, even(bytes.size, 40_000), if (index == 0) "a.rar" else "a.r%02d".format(index - 1)) }, null))
        val inner = Random(71).nextBytes(200_000)
        try { open(rar4(inner, "a.mkv", 90_000, method = 0x33)); fail("expected a refusal") } catch (error: UnsupportedSetException) { assertTrue(error.message, "compressed" in error.message!!) }
        try { open(rar4(inner, "a.mkv", 90_000, password = true)); fail("expected a refusal") } catch (error: UnsupportedSetException) { assertTrue(error.message, "password" in error.message!!) }
    }

    @Test fun `a backup provider supplies the articles the main one is missing`() {
        val file = Random(81).nextBytes(600_000)
        val main = server(missing = setOf("f1-p3@test", "f1-p9@test"))
        val backup = server()
        val posted = main.post(file, even(file.size, 40_000), "a.mkv")
        backup.post(file, even(file.size, 40_000), "a.mkv")
        val chain = dev.pov.tv.usenet.ProviderChain(listOf(pool(main, 3), pool(backup, 2)))
        val stream = UsenetStream(chain, posted.segments, windowBytes = 400_000)
        stream.prepare()
        assertReadsLike(file, stream, 12)
        assertTrue("rescued ${chain.rescued.get()}", chain.rescued.get() >= 2)
        // With no provider holding an article, the read fails with that reason.
        val alone = dev.pov.tv.usenet.ProviderChain(listOf(pool(main, 2), pool(server(missing = setOf("f1-p3@test")).also { it.post(file, even(file.size, 40_000), "a.mkv") }, 2)))
        try { readAll(UsenetStream(alone, posted.segments), 80_000, 50_000); fail("expected a missing article") } catch (_: MissingArticleException) {}
    }

    @Test fun `several main providers share the articles and fill each other's holes`() {
        val file = Random(83).nextBytes(1_200_000)
        val first = server(missing = setOf("f1-p4@test"))
        val second = server(missing = setOf("f1-p7@test"))
        val backup = server()
        val posted = first.post(file, even(file.size, 40_000), "a.mkv")
        second.post(file, even(file.size, 40_000), "a.mkv")
        backup.post(file, even(file.size, 40_000), "a.mkv")
        val chain = dev.pov.tv.usenet.ProviderChain(listOf(pool(first, 3), pool(second, 3), pool(backup, 2)), mains = 2)
        assertEquals(6, chain.connections)
        val stream = UsenetStream(chain, posted.segments, windowBytes = 400_000)
        stream.prepare()
        assertReadsLike(file, stream, 12)
        val shares = chain.shares.map { it.get() }
        assertTrue("shares $shares", shares.all { it >= 5 })
        // Each main provider's hole was filled by the other one, so the backup wasn't needed for them.
        assertTrue("rescued ${chain.rescued.get()}", chain.rescued.get() >= 1)
        // Marked all backup, the first is still treated as main.
        assertEquals(1, dev.pov.tv.usenet.ProviderChain(listOf(pool(backup, 1)), mains = 0).mains)
    }

    @Test fun `several main providers keep to the total limit for read-ahead`() {
        val file = Random(93).nextBytes(1_600_000)
        val servers = List(3) { server().also { it.pauseMidArticleMs = 60 } }
        val posted = servers.map { it.post(file, even(file.size, 40_000), "a.mkv") }.first()
        val chain = dev.pov.tv.usenet.ProviderChain(servers.map { pool(it, 4) }, mains = 3, totalLimit = 3)
        assertEquals(3, chain.limit())
        // The most articles these three servers send at once, sampled while the fetches run.
        val busiest = AtomicInteger(); val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread { while (sampling.get()) { busiest.accumulateAndGet(servers.sumOf { it.sendingHere.get() }, ::maxOf); Thread.sleep(2) } }.apply { start() }
        val fetches = posted.segments.map { chain.fetch(it.messageId) }
        // await wakes on progress too: wait until the whole article is there.
        fun whole(fetch: dev.pov.tv.usenet.Fetch): Int {
            val end = System.nanoTime() + 20_000_000_000L
            while (fetch.result == null) { fetch.await(500); assertTrue("article never came", System.nanoTime() < end) }
            return fetch.result!!.size
        }
        fetches.forEach { fetch -> assertEquals(40_000, whole(fetch)) }
        sampling.set(false); sampler.join()
        // Read-ahead only: never more than the limit at once, though the three providers have 12 connections.
        assertTrue("busiest ${busiest.get()}", busiest.get() in 1..3)
        // Automatic: never below the biggest single provider, never above all together.
        val auto = dev.pov.tv.usenet.ProviderChain(servers.map { pool(it, 4) }, mains = 3)
        assertTrue("auto ${auto.limit()}", auto.limit() in 4..12)
        // A held article the player waits on is sent at once.
        val held = chain.fetch(posted.segments[0].messageId)
        chain.hurry(held)
        assertEquals(40_000, whole(held))
    }

    @Test fun `after a jump the quickest main provider brings everything, then the others join`() {
        val file = Random(94).nextBytes(4_800_000)
        val slow = server().also { it.pauseMidArticleMs = 120 }
        // Three times quicker, not a thousand: sharing gives a provider far slower than the other nothing at all.
        val quick = server().also { it.pauseMidArticleMs = 40 }
        val posted = slow.post(file, even(file.size, 120_000), "a.mkv")
        quick.post(file, even(file.size, 120_000), "a.mkv")
        val chain = dev.pov.tv.usenet.ProviderChain(listOf(pool(slow, 3), pool(quick, 3)), mains = 2, totalLimit = 6)
        fun fetch(range: IntRange) = posted.segments.slice(range).map { chain.fetch(it.messageId) }.forEach { fetch ->
            val end = System.nanoTime() + 20_000_000_000L
            while (fetch.result == null) { fetch.await(500); assertTrue("article never came", System.nanoTime() < end) }
        }
        chain.jumped()
        assertEquals(-1, chain.leading())                       // off unless the player turned it on
        fetch(0..11)
        val before = chain.shares.map { it.get() }
        assertTrue("shares $before", before.all { it > 0 })
        chain.leadMs = 60_000; chain.jumped()
        assertEquals(1, chain.leading())
        fetch(12..23)
        assertEquals(before[0], chain.shares[0].get())
        assertEquals(before[1] + 12, chain.shares[1].get())
        chain.leadMs = 1; chain.jumped(); Thread.sleep(20)
        // Alone while the player has enough loaded, together when it runs low, alone again once it is well ahead.
        fun loaded(ms: Long): Int { dev.pov.tv.usenet.PlayerBuffer.tell(ms); return chain.leading() }
        assertEquals(1, loaded(8_000)); assertEquals(1, loaded(4_000)); assertEquals(-1, loaded(2_000)); assertEquals(-1, loaded(8_000)); assertEquals(1, loaded(12_000))
        assertEquals(-1, loaded(1_000))
        fetch(24..39)
        assertTrue("shares ${chain.shares.map { it.get() }}", chain.shares[0].get() > before[0])
    }

    @Test fun `only the connections the line needs download until the player runs low`() {
        val file = Random(96).nextBytes(60 * 120_000)
        val server = server().also { it.pauseMidArticleMs = 100 }
        val posted = server.post(file, even(file.size, 120_000), "a.mkv")
        val pool = pool(server, 24)
        fun busiest(range: IntRange): Int {
            val fetches = posted.segments.slice(range).map { pool.fetch(it.messageId) }
            var most = 0; val end = System.nanoTime() + 20_000_000_000L
            while (fetches.any { it.result == null }) { most = maxOf(most, server.sendingHere.get()); Thread.sleep(2); assertTrue("articles never came", System.nanoTime() < end) }
            return most
        }
        assertEquals(24, pool.inUse())                          // off unless the player turned it on
        pool.adapt()
        assertEquals(10, pool.inUse())
        val few = busiest(0..29)
        assertTrue("busiest $few", few in 1..minOf(pool.connections - 1, 12))
        // Settled after the jump and running low: all of them; well ahead: few again.
        dev.pov.tv.usenet.PlayerBuffer.tell(1_000)
        assertTrue(dev.pov.tv.usenet.PlayerBuffer.low(false)); assertTrue(pool.inUse() <= 12)   // not within a jump's first seconds
        dev.pov.tv.usenet.PlayerBuffer.tell(8_000)
        assertTrue(dev.pov.tv.usenet.PlayerBuffer.low(true)); assertTrue(!dev.pov.tv.usenet.PlayerBuffer.low(false))
        assertTrue(busiest(30..59) in 1..13)
        assertArrayEquals(file.copyOfRange(0, 120_000), pool.fetch(posted.segments[0].messageId).await(10_000)!!.data.copyOf(120_000))
    }

    @Test fun `a main provider that slows down is given fewer articles`() {
        val file = Random(85).nextBytes(2_400_000)
        val quick = server()
        val slow = server().also { it.pauseMidArticleMs = 150 }
        val posted = quick.post(file, even(file.size, 120_000), "a.mkv")
        slow.post(file, even(file.size, 120_000), "a.mkv")
        val chain = dev.pov.tv.usenet.ProviderChain(listOf(pool(quick, 3), pool(slow, 3)), mains = 2)
        val stream = UsenetStream(chain, posted.segments, windowBytes = 400_000)
        stream.prepare()
        assertReadsLike(file, stream, 12)
        val (toQuick, toSlow) = chain.shares.map { it.get() }
        assertTrue("quick $toQuick, slow $toSlow", toQuick > toSlow)
    }

    @Test fun `reading from two places in turn keeps the read-ahead at both instead of seeking each time`() {
        // An MP4 whose video and audio lie far apart: the player reads a bit here, a bit there, moving on at both.
        val file = Random(87).nextBytes(4_000_000)
        val server = server()
        val posted = server.post(file, even(file.size, 40_000), "a.mp4")
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val stream = UsenetStream(pool(server, 4), posted.segments, windowBytes = 400_000, log = { logs += it })
        stream.prepare()
        var video = 400_000L; var audio = 2_400_000L
        repeat(12) {
            assertArrayEquals(file.copyOfRange(video.toInt(), video.toInt() + 60_000), readAll(stream, video, 60_000)); video += 60_000
            assertArrayEquals(file.copyOfRange(audio.toInt(), audio.toInt() + 20_000), readAll(stream, audio, 20_000)); audio += 20_000
        }
        assertTrue(logs.joinToString("\n"), logs.any { it.contains("two places in turn") })
        // Only the first visits to the two places are jumps; every switch after that isn't.
        assertTrue(logs.joinToString("\n"), logs.count { it.startsWith("jump to article") } <= 2)
    }

    @Test fun `a short step back is not a seek and finds what was just read`() {
        // The MP4 of 2026-12-12: audio ~15 articles before the video, read 21715 → 21700 → 21715 → 21703.
        val file = Random(89).nextBytes(4_000_000)
        val server = server()
        val posted = server.post(file, even(file.size, 40_000), "a.mp4")
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val stream = UsenetStream(pool(server, 30), posted.segments, windowBytes = 1_200_000, log = { logs += it })   // window 30, 15 behind
        stream.prepare()
        // Both move on together: the audio for a moment sits a fixed ~10 articles before its video.
        var video = 2_000_000L
        repeat(10) {
            assertArrayEquals(file.copyOfRange(video.toInt(), video.toInt() + 50_000), readAll(stream, video, 50_000))
            val audio = video - 10 * 40_000L
            assertArrayEquals(file.copyOfRange(audio.toInt(), audio.toInt() + 10_000), readAll(stream, audio, 10_000))
            video += 50_000
        }
        assertTrue(logs.joinToString("\n"), logs.count { it.startsWith("jump to article") } <= 1)
    }

    @Test fun `open files share one memory budget and still read correctly`() {
        val before = dev.pov.tv.usenet.ArticleMemory.budget
        dev.pov.tv.usenet.ArticleMemory.budget = 12 * 40_000L
        try {
            val one = Random(91).nextBytes(2_000_000); val two = Random(92).nextBytes(2_000_000)
            val server = server()
            val first = server.post(one, even(one.size, 40_000), "a.part01.rar")
            val second = server.post(two, even(two.size, 40_000), "a.part02.rar")
            val logs = java.util.Collections.synchronizedList(ArrayList<String>())
            val a = UsenetStream(pool(server, 8), first.segments, windowBytes = 400_000, pinEnds = false, log = { logs += it })
            val b = UsenetStream(pool(server, 8), second.segments, windowBytes = 400_000, pinEnds = false, log = { logs += it })
            a.prepare(); b.prepare()
            assertArrayEquals(one.copyOfRange(0, 600_000), readAll(a, 0, 600_000))       // a holds its whole window
            assertArrayEquals(two.copyOfRange(0, 600_000), readAll(b, 0, 600_000))       // b gets what's left
            assertTrue(logs.joinToString("\n"), logs.any { it.startsWith("memory budget: read-ahead cut") })
            a.close(); b.close()
        } finally { dev.pov.tv.usenet.ArticleMemory.budget = before }
    }

    @Test fun `a video split into numbered parts plays straight through them`() {
        val file = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + Random(91).nextBytes(900_000)
        val server = server()
        val parts = (0 until 4).map { file.copyOfRange(it * 250_000, minOf(file.size, (it + 1) * 250_000)) }
        // Listed out of order, as some NZBs are.
        val nzb = Nzb(listOf(2, 0, 3, 1).map { server.post(parts[it], even(parts[it].size, 50_000), "Film.2024.mkv.%03d".format(it + 1)) }, null)
        val opened = UsenetMedia.open(pool(server, 3), nzb)
        assertEquals("split · 4 parts", opened.kind)
        assertReadsLike(file, opened.source, 13)
    }

    @Test fun `a 7z set or a file that is not a video is refused with the reason, not handed to the player`() {
        val server = server()
        // A 7z start header: signature, version, then the archive header's offset (here just after the data).
        val sevenZip = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C, 0, 4) + ByteArray(4) + le(600_000 - 32 - 10, 8) + ByteArray(12)
        val archive = sevenZip + Random(5).nextBytes(600_000 - sevenZip.size)
        archive[600_000 - 10] = 0x17
        val parts = (0 until 3).map { archive.copyOfRange(it * 200_000, (it + 1) * 200_000) }
        val named = Nzb(parts.mapIndexed { index, part -> server.post(part, even(part.size, 50_000), "lfjn00aB.7z.%03d".format(index + 1)) }, null)
        try { UsenetMedia.open(pool(server, 2), named); fail("expected a refusal") } catch (error: IOException) { assertTrue(error.message, "7z" in error.message!!) }
        // Scrambled names: the biggest file is a middle part, which starts like nothing the player knows.
        val scrambled = Nzb(listOf(server.post(Random(6).nextBytes(300_000), even(300_000, 50_000), "x", subject = "ad79477ebe2c5d94")), null)
        try { UsenetMedia.open(pool(server, 2), scrambled); fail("expected a refusal") } catch (error: UnsupportedSetException) { assertTrue(error.message, "isn't a video" in error.message!!) }
        assertTrue(UsenetMedia.looksLikeVideo(byteArrayOf(0, 0, 0, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())))
        assertEquals("film.mkv" to 2, UsenetMedia.splitOrder("film.mkv.002"))
    }

    @Test fun `bad checksums fail instead of delivering corrupt bytes and a backup can rescue them`() {
        val bad = FakeServer(corrupt = true).also { servers += it }
        val good = server()
        val bytes = Random(12).nextBytes(20_000)
        val file = bad.post(bytes, even(bytes.size, 10_000), "movie.mkv")
        good.post(bytes, even(bytes.size, 10_000), "movie.mkv")
        try { UsenetStream(pool(bad, 1), file.segments).prepare(); fail("corruption must fail") }
        catch (error: IOException) { assertTrue(error.message!!.contains("checksum")) }
        val chain = dev.pov.tv.usenet.ProviderChain(listOf(pool(bad, 1), pool(good, 1)))
        UsenetStream(chain, file.segments).use { assertArrayEquals(bytes, readAll(it, 0, bytes.size)) }
        assertTrue(chain.rescued.get() > 0)
    }

    @Test fun `real compressed 7z single and split archives support seeks and remove the decoded cache`() {
        for (method in listOf(org.apache.commons.compress.archivers.sevenz.SevenZMethod.LZMA2,
            org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY)) {
            val directory = java.nio.file.Files.createTempDirectory("pov-7z-test").toFile()
            try {
                val video = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + Random(45).nextBytes(400_000)
                val archive = java.io.File(directory, "test.7z")
                org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(archive).use { out ->
                    out.setContentCompression(method)
                    val info = org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry()
                    info.name = "info.nfo"
                    out.putArchiveEntry(info); out.write(ByteArray(200)); out.closeArchiveEntry()
                    val entry = org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry()
                    entry.name = "../../movie.mkv"
                    out.putArchiveEntry(entry); out.write(video); out.closeArchiveEntry()
                }
                val packed = archive.readBytes()
                for (split in listOf(false, true)) {
                    val server = server()
                    val parts = if (split) packed.asList().chunked(100_000).map { it.toByteArray() } else listOf(packed)
                    val nzb = Nzb(parts.mapIndexed { i, part ->
                        server.post(part, even(part.size, 20_000), if (split) "film.7z.%03d".format(i + 1) else "film.7z")
                    }, null)
                    val opened = UsenetMedia.open(pool(server, 3), nzb, directory)
                    assertTrue(opened.kind.startsWith("7z"))
                    opened.source.use { source ->
                        assertArrayEquals(video.copyOfRange(0, 4096), readAll(source, 0, 4096))
                        if (method == org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY) {
                            assertTrue(opened.kind, opened.kind.startsWith("7z · direct"))
                            assertTrue(java.io.File(directory, "usenet-decoded").listFiles().isNullOrEmpty())
                        } else assertTrue(java.io.File(directory, "usenet-decoded").listFiles()!!.single().length() < video.size)
                        assertArrayEquals(video.copyOfRange(300_000, 304_096), readAll(source, 300_000, 4096))
                        assertArrayEquals(video.copyOfRange(1000, 5096), readAll(source, 1000, 4096))
                        assertReadsLike(video, source, 4)
                    }
                    assertTrue(java.io.File(directory, "usenet-decoded").listFiles().isNullOrEmpty())
                }
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun `encrypted 7z stored video seeks directly without disk cache and password is automatic`() {
        val directory = java.nio.file.Files.createTempDirectory("pov-encrypted-7z").toFile()
        try {
            val video = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + Random(46).nextBytes(400_003)
            val archive = java.io.File(directory, "test.7z")
            val password = "test-only-password"
            org.apache.commons.compress.archivers.sevenz.SevenZOutputFile(archive, password.toCharArray()).use { out ->
                out.setContentCompression(org.apache.commons.compress.archivers.sevenz.SevenZMethod.COPY)
                val entry = org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry()
                entry.name = "movie.mkv"
                out.putArchiveEntry(entry); out.write(video); out.closeArchiveEntry()
            }
            val packed = archive.readBytes()
            val server = server()
            val parts = packed.asList().chunked(100_003).map { it.toByteArray() }
            val files = parts.mapIndexed { i, part ->
                server.post(part, even(part.size, 20_000), "film.7z.%03d".format(i + 1))
            }
            for (bad in listOf(null, "wrong-password")) {
                pool(server, 2, 2).use { articles ->
                    try { val o = UsenetMedia.open(articles, Nzb(files, bad), directory); fail("Password must be required: bad=$bad kind=${o.kind}") }
                    catch (expected: IOException) { assertTrue(expected.message, expected.message!!.contains("password")) }
                }
            }
            pool(server, 2, 2).use { articles ->
                val opened = UsenetMedia.open(articles, Nzb(files, password), null)
                assertTrue(opened.kind, opened.kind.startsWith("7z · encrypted · direct"))
                opened.source.use { source ->
                    assertReadsLike(video, source, 8)
                    for (position in listOf(0, 1, 15, 16, 17, 99_999, 262_143, 262_144, video.size - 31))
                        assertArrayEquals(video.copyOfRange(position, position + 31), readAll(source, position.toLong(), 31))
                    // The player and seek previews read the same video at once, at different places: every byte
                    // must still come out right (each window decrypted once, none thrown away under a reader).
                    val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
                    val readers = (0 until 6).map { worker ->
                        Thread {
                            try {
                                val random = Random(100 + worker)
                                repeat(40) {
                                    val position = random.nextInt(video.size - 4_096)
                                    val length = 1 + random.nextInt(4_096)
                                    assertArrayEquals(video.copyOfRange(position, position + length), readAll(source, position.toLong(), length))
                                }
                            } catch (error: Throwable) { errors += error }
                        }.apply { start() }
                    }
                    readers.forEach { it.join(30_000) }
                    errors.firstOrNull()?.let { throw it }
                }
            }
            assertTrue(java.io.File(directory, "usenet-decoded").listFiles().isNullOrEmpty())
        } finally { directory.deleteRecursively() }
    }

    @Test fun `official 7zip encrypted headers and solid folders stream with the NZB password`() {
        val video = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(131073) { ((it * 31 + it / 257) % 256).toByte() }
        for (compressed in listOf(false, true)) {
            val directory = java.nio.file.Files.createTempDirectory("pov-7zip-header").toFile()
            try {
                val fixture = if (compressed) "encrypted-compressed.7z" else "encrypted-stored.7z"
                val packed = javaClass.getResourceAsStream("/usenet/$fixture")!!.use { it.readBytes() }
                val server = server()
                val parts = packed.asList().chunked(30_003).map { it.toByteArray() }
                val files = parts.mapIndexed { i, part -> server.post(part, even(part.size, 4096), "film.7z.%03d".format(i + 1)) }
                pool(server, 2, 2).use { articles ->
                    val opened = UsenetMedia.open(articles, Nzb(files, "fixture-only"), directory)
                    assertEquals(!compressed, "direct" in opened.kind)
                    opened.source.use { source -> assertReadsLike(video, source, 6) }
                }
                assertTrue(java.io.File(directory, "usenet-decoded").listFiles().isNullOrEmpty())
            } finally { directory.deleteRecursively() }
        }
    }

    @Test fun `NZB password metadata supports aliases quotes CDATA and escaped characters`() {
        assertEquals("a&b<123", Nzb.parse("<nzb><head><meta type='PASSWORD'>a&amp;b&lt;123</meta></head></nzb>").password)
        assertEquals("a&#38;b", Nzb.parse("<meta type = 'pwd'><![CDATA[a&#38;b]]></meta>").password)
        assertEquals("a&b", Nzb.parse("<meta type=\"pass\">a&#38;b</meta>").password)
        assertNull(Nzb.parse("<meta type='password'>" + "x".repeat(513) + "</meta>").password)
        assertNull(Nzb.parse("<meta type='password'></meta>").password)
        assertEquals("&amp;", Nzb.parse("<meta type='password'>&#38;amp;</meta>").password)
        assertEquals("&#38;", Nzb.parse("<meta type='password'>&amp;#38;</meta>").password)
    }

    @Test fun `subject names and volume order are read from the usual spellings`() {
        assertEquals("Movie.2023.mkv", UsenetMedia.subjectName("[01/20] - \"Movie.2023.mkv\" yEnc (1/400)"))
        assertEquals("Movie.2023.part03.rar", UsenetMedia.subjectName("Movie.2023.part03.rar (3/400)"))
        assertNull(UsenetMedia.subjectName("IokWnOOZCgGk0x6VNSbbsRbHJ"))
        assertEquals("movie" to 0, UsenetMedia.rarOrder("Movie.rar"))
        assertEquals("movie" to 1, UsenetMedia.rarOrder("Movie.r00"))
        assertEquals("movie" to 100, UsenetMedia.rarOrder("Movie.r99"))
        assertEquals("movie" to 101, UsenetMedia.rarOrder("Movie.s00"))
        assertEquals("movie" to 2, UsenetMedia.rarOrder("Movie.part03.rar"))
        assertNull(UsenetMedia.rarOrder("Movie.mkv"))
    }

    @Test
    fun jumpBatchFollowsTheLineSpeed() {
        val article = 700L * 1024
        val mbit = 1_000_000L / 8
        // Unknown speed: a middle batch; slow lines: the minimum; 60 Mbit/s: what 1 s brings; fast: everything.
        assertEquals(8, UsenetStream.jumpBatch(0, 0, article, 42))
        assertEquals(6, UsenetStream.jumpBatch(10 * mbit / 4, 0, article, 42))
        assertEquals(6, UsenetStream.jumpBatch(30 * mbit, 0, article, 42))
        assertEquals(10, UsenetStream.jumpBatch(60 * mbit, 0, article, 42))
        assertEquals(42, UsenetStream.jumpBatch(300 * mbit, 0, article, 42))
        // A far server: one round trip more of the line is asked, so it doesn't sit idle while requests travel.
        assertEquals(8, UsenetStream.jumpBatch(30 * mbit, 600, article, 42))
        // A stalled answer isn't taken for distance.
        assertEquals(UsenetStream.jumpBatch(30 * mbit, 2_000, article, 42), UsenetStream.jumpBatch(30 * mbit, 60_000, article, 42))
        // A small window is never exceeded.
        assertEquals(3, UsenetStream.jumpBatch(300 * mbit, 0, article, 3))
        // A fast line gives every connection an article at a jump; a slow one keeps the line-sized batch.
        assertEquals(20, UsenetStream.jumpBatch(64 * mbit, 170, article, 42, connections = 20))
        assertEquals(6, UsenetStream.jumpBatch(30 * mbit, 0, article, 42, connections = 20))
        assertEquals(12, UsenetStream.jumpBatch(64 * mbit, 170, article, 12, connections = 20))
    }

    @Test fun `the start of an arriving article is read before the whole article has come`() {
        val server = server()
        val file = Random(11).nextBytes(800_000)
        val posted = server.post(file, listOf(400_000, 400_000), "progressive.mkv")
        val pool = pool(server, connections = 2)
        val stream = UsenetStream(pool, posted.segments, windowBytes = 400_000)
        stream.prepare()
        server.pauseMidArticleMs = 2_500
        // Article 2, asked fresh: its first half arrives at once, the rest only after the pause.
        val started = System.nanoTime()
        val head = ByteArray(64 * 1024)
        val count = stream.read(400_000, head, 0, head.size)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("the first piece waited for the whole article ($ms ms)", ms < 2_000)
        assertTrue(count > 0)
        assertArrayEquals(file.copyOfRange(400_000, 400_000 + count), head.copyOf(count))
        // The rest still reads back exactly, once it has come.
        assertArrayEquals(file.copyOfRange(400_000, 800_000), readAll(stream, 400_000, 400_000))
    }

    @Test fun `an article that trickles in gets a second copy from another provider`() {
        val file = Random(95).nextBytes(20 * 700_000)
        val first = server(); val second = server()
        val posted = first.post(file, even(file.size, 700_000), "a.mkv")
        second.post(file, even(file.size, 700_000), "a.mkv")
        // Reached by reading on, and the one the player lands next to after a jump.
        first.crawling = setOf("f1-p13@test")
        val chain = dev.pov.tv.usenet.ProviderChain(listOf(pool(first, 8), pool(second, 8)))
        val stream = UsenetStream(chain, posted.segments, windowBytes = 8_400_000)
        stream.prepare()
        val started = System.nanoTime()
        assertArrayEquals(file.copyOfRange(10 * 700_000, 14 * 700_000), readAll(stream, 10L * 700_000, 4 * 700_000))
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("the trickling article held the player for $ms ms", ms < 5_000)
    }

    @Test fun `read-ahead leaves free connections so a seek's article starts at once`() {
        val server = server()
        val file = Random(13).nextBytes(32 * 200_000)
        val posted = server.post(file, even(file.size, 200_000), "reserve.mkv")
        val pool = pool(server, connections = 10)
        // The first article signs a connection in; then every article pauses halfway (a slow far server).
        pool.fetch(posted.segments[0].messageId).await(10_000)
        server.pauseMidArticleMs = 3_000
        val readAhead = posted.segments.subList(1, 30).map { pool.fetch(it.messageId) }
        Thread.sleep(1_500)
        val started = System.nanoTime()
        val seek = pool.fetch(posted.segments[31].messageId, urgent = true)
        while (seek.partial == null && seek.result == null && System.nanoTime() - started < 5_000_000_000L) Thread.sleep(10)
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue("the seek article waited for a busy connection ($ms ms)", ms < 1_000)
        readAhead.forEach { it.cancel() }
    }

    // ---- Hole filling and PAR2 names ----

    @Test fun `a hole is filled with zeros of its size within the budget, then reads fail again`() {
        val file = Random(41).nextBytes(500_000)
        val server = server(missing = setOf("f1-p4@test", "f1-p7@test", "f1-p8@test"))
        val stream = UsenetStream(pool(server, 2), server.post(file, even(file.size, 50_000), "a.mkv").segments)
        stream.prepare()
        stream.holes = dev.pov.tv.usenet.HolePolicy(maxTotal = 2, maxRun = 1)
        // Article 4 (150 000–199 999) is gone everywhere: zeros, and everything around it is the real file.
        val read = readAll(stream, 100_000, 200_000)
        assertArrayEquals(file.copyOfRange(100_000, 150_000), read.copyOfRange(0, 50_000))
        assertArrayEquals(ByteArray(50_000), read.copyOfRange(50_000, 100_000))
        assertArrayEquals(file.copyOfRange(200_000, 300_000), read.copyOfRange(100_000, 200_000))
        // Articles 7 and 8 in a row: over the run limit of one, so the read fails as before.
        try { readAll(stream, 300_000, 120_000); fail("expected a missing article") } catch (_: MissingArticleException) {}
    }

    @Test fun `without hole filling a missing article still fails the read`() {
        val file = Random(42).nextBytes(300_000)
        val server = server(missing = setOf("f1-p3@test"))
        val stream = UsenetStream(pool(server, 2), server.post(file, even(file.size, 50_000), "a.mkv").segments)
        try { readAll(stream, 90_000, 30_000); fail("expected a missing article") } catch (_: MissingArticleException) {}
    }

    @Test fun `a RAR set posted with scrambled names and out of order is opened by its PAR2 names`() {
        val inner = Random(43).nextBytes(900_000)
        val volumes = rar4(inner, "Film.2020.1080p.mkv", 250_000)
        assertTrue(volumes.size >= 3)
        val real = volumes.indices.map { "Film.2020.1080p.part${it + 1}.rar" }
        val par2 = Par2Fixture.index(real.zip(volumes))
        val server = server()
        val random = Random(44)
        fun hidden() = (1..16).joinToString("") { "0123456789abcdef"[random.nextInt(16)].toString() }
        // Every name random (subject and yEnc), the second volume listed first, the PAR2 index among them.
        val order = listOf(1, 0) + (2 until volumes.size)
        val files = order.map { index -> hidden().let { name -> server.post(volumes[index], even(volumes[index].size, 60_000), name, "\"$name\" yEnc") } } +
            hidden().let { name -> server.post(par2, listOf(par2.size), name, "\"$name\" yEnc") }
        val opened = UsenetMedia.open(pool(server, 3), Nzb(files, null))
        assertEquals("Film.2020.1080p.mkv", opened.name)
        assertReadsLike(inner, opened.source, 8)
    }

    @Test fun `scrambled names are told from real ones`() {
        assertTrue(dev.pov.tv.usenet.Par2Names.scrambled(null))
        assertTrue(dev.pov.tv.usenet.Par2Names.scrambled("8f3a9c1d2e7b4f60"))
        assertTrue(dev.pov.tv.usenet.Par2Names.scrambled("8f3a9c1d2e7b4f60.001"))
        assertTrue(dev.pov.tv.usenet.Par2Names.scrambled("abc.x7k2q9w"))
        assertTrue(!dev.pov.tv.usenet.Par2Names.scrambled("Film.2020.part01.rar"))
        assertTrue(!dev.pov.tv.usenet.Par2Names.scrambled("Film.2020.r00"))
        assertTrue(!dev.pov.tv.usenet.Par2Names.scrambled("Film.2020.mkv.001"))
        assertTrue(!dev.pov.tv.usenet.Par2Names.scrambled("Film.2020.vol00+01.par2"))
    }

}

/** Builds a PAR2 index (main FileDesc packets only) the way par2cmdline lays them out. */
internal object Par2Fixture {
    private fun le(value: Long, bytes: Int) = ByteArray(bytes) { (value shr (8 * it)).toByte() }
    private fun md5(bytes: ByteArray, from: Int = 0, to: Int = bytes.size) =
        java.security.MessageDigest.getInstance("MD5").apply { update(bytes, from, to - from) }.digest()

    fun index(files: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        val set = ByteArray(16) { it.toByte() }
        for ((name, data) in files) {
            val nameBytes = name.toByteArray(Charsets.UTF_8).let { it.copyOf((it.size + 3) / 4 * 4) }
            val body = md5(name.toByteArray() + le(data.size.toLong(), 8)) + md5(data) + md5(data, 0, minOf(16 * 1024, data.size)) +
                le(data.size.toLong(), 8) + nameBytes
            val type = "PAR 2.0\u0000FileDesc".toByteArray(Charsets.ISO_8859_1)
            val tail = set + type + body
            val length = 32L + tail.size
            out.write("PAR2\u0000PKT".toByteArray(Charsets.ISO_8859_1)); out.write(le(length, 8)); out.write(md5(tail)); out.write(tail)
        }
        return out.toByteArray()
    }
}
