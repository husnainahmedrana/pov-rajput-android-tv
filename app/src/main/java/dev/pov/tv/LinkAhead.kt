package dev.pov.tv

import dev.pov.tv.data.PreparedSource
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask

/**
 * The top link of the list, got ready while the viewer is still looking at it: one link at a time, asked for once.
 * Anything that goes wrong is silent, and the link is then prepared as usual when it is picked.
 */
internal class LinkAhead(private val now: () -> Long = android.os.SystemClock::elapsedRealtime) {
    private class Entry(val key: String, val at: Long, val task: FutureTask<PreparedSource>)
    private var entry: Entry? = null

    @Synchronized fun start(key: String, worker: Executor, prepare: () -> PreparedSource) {
        if (entry?.let { it.key == key && now() - it.at < KEEP_MS } == true) return
        val task = FutureTask(prepare)
        try { worker.execute(task) } catch (_: java.util.concurrent.RejectedExecutionException) { return }
        entry = Entry(key, now(), task)
    }

    /** The prepared link for [key], waiting if it is under way; null when there is none. Handed out once. Not on the main thread. */
    fun take(key: String): PreparedSource? {
        val kept = synchronized(this) { entry?.takeIf { it.key == key }?.also { entry = null } } ?: return null
        if (now() - kept.at >= KEEP_MS) return null
        // Still queued behind other work: done here and now (does nothing when it is running or finished).
        kept.task.run()
        return try { kept.task.get() } catch (_: ExecutionException) { null } catch (_: java.util.concurrent.CancellationException) { null }
    }

    companion object { const val KEEP_MS = 5 * 60_000L }
}
