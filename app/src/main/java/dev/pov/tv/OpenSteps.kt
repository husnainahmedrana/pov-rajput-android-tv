package dev.pov.tv

import android.os.SystemClock

/** How long each step of opening the player held the screen, in one log line (main thread only). */
internal object OpenSteps {
    private val line = StringBuilder()
    private var last = 0L
    private var began = 0L

    fun begin() { line.setLength(0); began = SystemClock.elapsedRealtime(); last = began }

    fun mark(step: String) {
        if (began == 0L) return
        val now = SystemClock.elapsedRealtime()
        line.append(" · ").append(step).append(' ').append(now - last)
        last = now
    }

    fun end() {
        if (began == 0L) return
        val text = "player screen: ${SystemClock.elapsedRealtime() - began} ms$line"
        began = 0L
        DiagLog.i("PovStart") { text }
    }
}

/** What the opening card did on screen, from its first frame to the player's picture: when, and every freeze (main thread only). */
internal object CardLog {
    private const val FREEZE_MS = 100L
    private var began = 0L
    private var frame = 0L
    private var screen = ""

    private fun at() = SystemClock.uptimeMillis() - began
    fun begin(picturesReady: String) {
        began = SystemClock.uptimeMillis(); frame = began; screen = "card"
        DiagLog.i("PovCard") { "card opened · $picturesReady" }
    }
    fun note(what: String) { if (began != 0L) at().let { ms -> DiagLog.i("PovCard") { "$what at $ms ms" } } }

    /** Every animation frame of the card and of the player's loading screen: a long gap is a freeze the viewer sees. */
    fun frame(on: String) {
        if (began == 0L) return
        val now = SystemClock.uptimeMillis()
        val gap = now - frame
        if (gap >= FREEZE_MS) { val from = frame - began; val before = screen; DiagLog.i("PovCard") { "FROZEN $gap ms from $from ms ($before to $on)" } }
        frame = now; screen = on
    }
    fun end(why: String) { note(why); began = 0L }
}
