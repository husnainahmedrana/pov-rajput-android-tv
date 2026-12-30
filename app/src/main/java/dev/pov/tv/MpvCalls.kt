package dev.pov.tv

import android.view.Surface
import `is`.xyz.mpv.MPV
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * mpv answers a command only when its own thread is free, and it isn't while it reopens its picture and decoder on
 * another view. Asked from the main thread, one small subtitle setting then froze the app past Android's 5 seconds
 * (report #28, Google TV Streamer, going to the full player from the small one). One queue thread waits instead.
 */
internal class MpvCalls(private val failed: (Throwable) -> Unit = { android.util.Log.w("PovMpv", "mpv call failed: ${it.javaClass.simpleName}") }) {
    private val queue = Executors.newSingleThreadExecutor { task -> Thread(task, "mpv-calls").apply { isDaemon = true } }

    @Volatile private var began = 0L
    @Volatile private var working = false

    fun run(call: () -> Unit) { queue.execute {
        began = System.nanoTime(); working = true
        try { call() } catch (error: Exception) { failed(error) } finally { working = false }
    } }

    /** How long mpv has kept the present command waiting for its answer (ms); 0 when it waits for nothing. */
    val heldMs: Long get() = if (working) (System.nanoTime() - began) / 1_000_000 else 0L

    /** Waits until everything asked so far is done, at most [ms]. False: mpv is still busy. */
    fun await(ms: Long): Boolean = try { queue.submit {}.get(ms, TimeUnit.MILLISECONDS); true }
        catch (_: java.util.concurrent.TimeoutException) { false }
        catch (_: InterruptedException) { Thread.currentThread().interrupt(); false }
}

/** One mpv, its queue and its commands. */
internal class MpvEngine(val mpv: MPV) {
    val calls = MpvCalls()
    val out = MpvOut(mpv, calls)
    /** It answers nothing any more and won't by itself. A slow move to another view takes 2–3 s on an onn 4K. */
    val stuck: Boolean get() = calls.heldMs > STUCK_MS

    private companion object { const val STUCK_MS = 6_000L }
}

/** The commands the player gives mpv, sent through [calls] in the order they were given. */
internal class MpvOut(private val mpv: MPV, private val calls: MpvCalls) {
    fun setPropertyString(name: String, value: String) = calls.run { mpv.setPropertyString(name, value) }
    fun setPropertyDouble(name: String, value: Double) = calls.run { mpv.setPropertyDouble(name, value) }
    fun setPropertyBoolean(name: String, value: Boolean) = calls.run { mpv.setPropertyBoolean(name, value) }
    fun setPropertyInt(name: String, value: Int) = calls.run { mpv.setPropertyInt(name, value) }
    fun setOptionString(name: String, value: String) = calls.run { mpv.setOptionString(name, value) }
    fun command(vararg words: String) = calls.run { mpv.command(*words) }
    /** A surface that went away before its turn came is left out: the view that replaces it brings its own. */
    fun attachSurface(surface: Surface) = calls.run { if (surface.isValid) mpv.attachSurface(surface) }
    fun detachSurface() = calls.run { mpv.detachSurface() }
}
