package dev.pov.tv

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Opt-in TV playback probe. Stage a synthetic high-bitrate MKV in the test target's cache as
 * remux-test-1213.mkv. No account, external host, saved video or provider is needed.
 * Limit each connection for twelve seconds after 22 s of playback to simulate a bandwidth dip.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class RemuxReplay : Instrumentation() {
    @Volatile private var slowUntil = 0L

    private var timeoutMs = 130_000L

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        arguments?.getString("timeoutMs")?.let {
            timeoutMs = it.toLongOrNull() ?: 0L
        }
        start()
    }

    override fun onStart() {
        val failure = try {
            replay()
        } catch (e: Exception) {
            "Replay failed: ${e.javaClass.simpleName}"
        }
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { failure?.let { putString("failure", it) } })
    }

    private fun replay(): String? {
        if (timeoutMs <= 0L) return "timeoutMs must be a positive integer"
        val file = File(targetContext.cacheDir, "remux-test-1213.mkv")
        if (!file.isFile || file.length() == 0L) return "Missing test file"
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (_: IOException) { break }
                thread(isDaemon = true) {
                    try { client.use { serve(it, file) } } catch (_: IOException) { /* seek or close */ }
                }
            }
        }
        var activity: Activity? = null
        var ended = false
        var failure: String? = null
        try {
            val start = SystemClock.elapsedRealtime()
            activity = startActivitySync(Intent(targetContext, PlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra("url", "http://127.0.0.1:${server.localPort}/test.mkv")
                .putExtra("key", "").putExtra("title", "Remux replay").putExtra("playWhenReady", true))
            var last = "no player observed"
            while (!ended && failure == null && SystemClock.elapsedRealtime() - start < timeoutMs) {
                var sample: String? = null
                runOnMainSync {
                    val session = InAppPlaybackSession
                    val p = session.playerOrNull
                    // Player errors can be retried. The session publishes unrecovered errors
                    // to PlayerActivity, which can synchronously reopen the source with mpv.
                    session.error?.let { failure = "Playback error ${it.errorCodeName} (${it.errorCode})" }
                    if (p == null) return@runOnMainSync
                    val now = SystemClock.elapsedRealtime()
                    if (now - start >= timeoutMs) return@runOnMainSync
                    val position = p.currentPosition
                    if (position >= 22_000 && slowUntil == 0L) slowUntil = now + 12_000
                    val counters = (p as? ExoPlayer)?.videoDecoderCounters
                    counters?.ensureUpdated()
                    val engine = when (p) {
                        is ExoPlayer -> "exo"
                        is MpvPlayer -> "mpv"
                        else -> "unknown"
                    }
                    // Auto can switch before the first poll. A direct mpv start lacks this extra.
                    val fallback = session.startIntent?.getBooleanExtra("engine_mpv", false) == true
                    val error = p.playerError ?: session.error
                    val state = p.playbackState
                    sample = listOf(now - start, state, position, p.bufferedPosition,
                        p.isLoading, counters?.renderedOutputBufferCount, counters?.droppedBufferCount,
                        error?.errorCode, now < slowUntil, engine, fallback).joinToString(",")
                    last = "engine=$engine fallback=$fallback state=$state positionMs=$position error=${error?.errorCodeName}"
                    ended = state == Player.STATE_ENDED && error == null
                }
                sample?.let { row -> sendStatus(1, Bundle().apply { putString("sample", row) }) }
                if (!ended && failure == null) SystemClock.sleep(250)
            }
            return if (ended) null else "${failure ?: "Timeout after $timeoutMs ms"} ($last)"
        } finally {
            server.close()
            runOnMainSync { InAppPlaybackSession.stop(); activity?.finish() }
        }
    }

    private fun serve(socket: Socket, file: File) {
        socket.soTimeout = 5_000
        val reader = socket.getInputStream().bufferedReader()
        val method = reader.readLine()?.substringBefore(' ') ?: return
        if (method != "GET" && method != "HEAD") return
        val range = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }
            .firstNotNullOfOrNull { Regex("(?i)range: *bytes=([0-9]+)-([0-9]*)").find(it) }
        val size = file.length()
        val first = range?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val last = minOf(size - 1, range?.groupValues?.get(2)?.toLongOrNull() ?: size - 1)
        val out = socket.getOutputStream()
        if (first > last) {
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val status = if (range == null) "200 OK" else "206 Partial Content\r\nContent-Range: bytes $first-$last/$size"
        out.write(("HTTP/1.1 $status\r\nContent-Type: video/x-matroska\r\nAccept-Ranges: bytes\r\n" +
            "Content-Length: ${last-first+1}\r\nConnection: close\r\n\r\n").toByteArray())
        if (method == "HEAD") return
        RandomAccessFile(file, "r").use { source ->
            source.seek(first)
            val buffer = ByteArray(65536)
            while (source.filePointer <= last) {
                if (SystemClock.elapsedRealtime() < slowUntil) SystemClock.sleep(80)
                val count = source.read(buffer, 0, minOf(buffer.size.toLong(), last - source.filePointer + 1).toInt())
                if (count <= 0) return
                out.write(buffer, 0, count)
            }
        }
    }
}
