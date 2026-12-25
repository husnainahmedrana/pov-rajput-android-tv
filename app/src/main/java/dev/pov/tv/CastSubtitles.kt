package dev.pov.tv

import android.content.Context
import dev.pov.tv.data.ExternalSubtitles
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.StreamSubtitle
import java.io.Closeable
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom

/**
 * Subtitles for a video cast to a TV. The Cast receiver shows only WebVTT and only from servers that allow it (CORS),
 * which add-on and OpenSubtitles links don't, so this phone fetches them, turns SubRip into WebVTT, and serves them on
 * the home network ([Server]). The viewer's subtitle language comes first.
 */
internal object CastSubtitles {
    /** One converted subtitle: WebVTT text, its language code and a label for the TV's subtitle menu. */
    data class Track(val vtt: ByteArray, val language: String, val label: String)

    private const val MAX = 6
    private const val MAX_BYTES = 3 * 1024 * 1024

    /**
     * Up to [MAX] subtitles: those the link's add-on sent, then (with a title and a two-letter [language]) the ones the
     * built-in player would find (OpenSubtitles, subtitle add-ons) in that language. Network: call off the main thread.
     */
    fun prepare(attached: List<StreamSubtitle>, identity: PlaybackIdentity?, language: String, fileName: String): List<Track> {
        if (language == "off") return emptyList()
        val ordered = ExternalPlayer.orderSubtitles(attached, language).map { Triple(it.url, it.language, ExternalSubtitles.label(it.language, it.source.ifBlank { "Stream" })) }
        val wanted = ExternalSubtitles.iso3(language)
        val haveWanted = language.isNotEmpty() && ordered.any { ExternalSubtitles.iso3(it.second) == wanted }
        val found = if (identity == null || !ExternalSubtitles.searchable(language) || haveWanted) emptyList()
            else runCatching { ExternalSubtitles().find(identity, language, fileName, attached = attached) }.getOrDefault(emptyList())
                .filter { it.mime != ExternalSubtitles.SSA }.map { Triple(it.url, it.language, it.label) }
        // The wanted language first, then whatever the add-on sent.
        val candidates = (found + ordered).filter { ExternalSubtitles.safeUrl(it.first) }.distinctBy { it.first }
        val tracks = mutableListOf<Track>()
        for ((url, lang, label) in candidates) {
            if (tracks.size >= MAX) break
            val text = runCatching { decode(download(url)) }.getOrNull() ?: continue
            val vtt = toVtt(text) ?: continue
            tracks += Track(vtt.toByteArray(Charsets.UTF_8), lang, label)
        }
        return tracks
    }

    private fun download(address: String): ByteArray {
        val connection = (URL(address).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000; readTimeout = 15_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Nabrio")
        }
        try {
            if (connection.responseCode !in 200..299) throw IOException("HTTP ${connection.responseCode}")
            val out = java.io.ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) { val count = input.read(buffer); if (count < 0) break; out.write(buffer, 0, count); if (out.size() > MAX_BYTES) throw IOException("too large") }
            }
            return out.toByteArray()
        } finally { connection.disconnect() }
    }

    /** UTF-8 (with or without a byte order mark) when the bytes are valid UTF-8, else Windows-1252, as most old SubRip files are. */
    fun decode(bytes: ByteArray): String {
        val strict = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try { strict.decode(ByteBuffer.wrap(bytes)).toString() } catch (_: CharacterCodingException) { String(bytes, Charset.forName("windows-1252")) }
        return text.removePrefix("\uFEFF")
    }

    private val TIMING = Regex("""(\d{1,2}:\d{2}:\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}:\d{2}:\d{2})[,.](\d{1,3})""")

    /** WebVTT from WebVTT or SubRip text; null when it is neither (ASS, a zip, an error page). */
    fun toVtt(text: String): String? {
        val clean = text.replace("\r\n", "\n").replace('\r', '\n').trim()
        if (clean.startsWith("WEBVTT")) return clean + "\n"
        if (!TIMING.containsMatchIn(clean)) return null
        val out = StringBuilder("WEBVTT\n\n")
        for (line in clean.split('\n')) {
            val timing = TIMING.find(line)
            if (timing != null) {
                val (start, startMs, end, endMs) = timing.destructured
                out.append(pad(start)).append('.').append(startMs.padEnd(3, '0')).append(" --> ")
                    .append(pad(end)).append('.').append(endMs.padEnd(3, '0')).append('\n')
            } else out.append(line.replace("{\\i1}", "<i>").replace("{\\i0}", "</i>").replace("{\\b1}", "<b>").replace("{\\b0}", "</b>")
                .replace(Regex("""\{\\[^}]*\}"""), "")).append('\n')
        }
        return out.toString()
    }

    private fun pad(time: String) = if (time.indexOf(':') == 1) "0$time" else time

    /**
     * Serves the converted subtitles to the Cast device on the home network, at `http://<host>:<port>/<token>/<n>.vtt`,
     * with the CORS header the receiver needs. Random token per video; nothing else is served.
     */
    class Server(private val lanHost: String, private val tracks: List<Track>) : Closeable {
        private val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        private val socket = ServerSocket(0, 8, InetAddress.getByName("0.0.0.0"))
        @Volatile private var closed = false

        init { Thread({ loop() }, "cast-subtitles").apply { isDaemon = true }.start() }

        fun address(index: Int) = "http://$lanHost:${socket.localPort}/$token/$index.vtt"

        private fun loop() {
            while (!closed) {
                val client = try { socket.accept() } catch (_: IOException) { break }
                Thread({ answer(client) }, "cast-subtitle").apply { isDaemon = true }.start()
            }
        }

        private fun answer(client: Socket) = client.use { connection ->
            runCatching {
                connection.soTimeout = 10_000
                val reader = connection.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val line = reader.readLine() ?: return@runCatching
                while (true) { val header = reader.readLine() ?: break; if (header.isEmpty()) break }
                val parts = line.split(' ')
                val method = parts.getOrNull(0).orEmpty(); val path = parts.getOrNull(1).orEmpty().substringBefore('?')
                val index = path.removePrefix("/$token/").removeSuffix(".vtt").toIntOrNull()
                val body = if (path.startsWith("/$token/") && path.endsWith(".vtt")) index?.let(tracks::getOrNull)?.vtt else null
                val cors = "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\nAccess-Control-Allow-Headers: *\r\n"
                val output = connection.getOutputStream()
                when {
                    method == "OPTIONS" -> output.write("HTTP/1.1 204 No Content\r\n${cors}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    body == null || (method != "GET" && method != "HEAD") -> output.write("HTTP/1.1 404 Not Found\r\n${cors}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    else -> {
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: text/vtt; charset=utf-8\r\n${cors}Content-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        if (method == "GET") output.write(body)
                    }
                }
                output.flush()
            }
        }

        override fun close() { closed = true; runCatching { socket.close() } }
    }

    /** The viewer's subtitle language from Settings ("" = automatic, "off" = none). */
    fun language(context: Context): String = SubtitlePreferences(context).language
        // Forced tracks live inside the video file; the subtitles a cast adds are full ones, so none.
        .let { if (it == SubtitlePreferences.FORCED_ONLY) "off" else it }
}
