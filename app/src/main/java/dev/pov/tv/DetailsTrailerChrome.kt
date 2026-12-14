package dev.pov.tv

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent

/** Details-only idle overlay. A reveal gesture is consumed through release, preventing hidden clicks. */
internal class DetailsTrailerChrome(private val eligible: () -> Boolean,
    private val hide: () -> Unit, private val show: () -> Unit) {
    private val handler = Handler(Looper.getMainLooper())
    private var playing = false
    private val held = mutableSetOf<Int>()
    private val revealKeys = mutableSetOf<Int>()
    var hidden = false; private set
    private val idle = Runnable {
        if (playing && eligible() && held.isEmpty()) { hidden = true; hide() }
    }
    fun playbackChanged(active: Boolean) {
        if (playing == active) return
        playing = active
        if (active && eligible()) arm() else restore()
    }
    private fun arm() {
        handler.removeCallbacks(idle)
        if (playing && eligible() && held.isEmpty()) handler.postDelayed(idle, 2_000)
    }
    private fun restore() {
        handler.removeCallbacks(idle)
        if (hidden) { hidden = false; show() }
    }
    fun key(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            held.remove(code)
            val consume = revealKeys.remove(code)
            arm()
            return consume
        }
        if (event.action != KeyEvent.ACTION_DOWN) return code in revealKeys
        if (!playing || !eligible()) { restore(); return code in revealKeys }
        held += code; handler.removeCallbacks(idle)
        if (hidden) {
            // Restore before dispatch. Navigation moves immediately, but a hidden OK must
            // never activate a title that the viewer could not see.
            when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE,
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> restore()
                else -> { revealKeys += code; restore() }
            }
        }
        return code in revealKeys
    }
    private var touchReveal = false

    /** Touch (phone): a tap while the page is hidden brings it back and is used up; any touch keeps it shown. */
    fun touch(event: android.view.MotionEvent): Boolean {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                touchReveal = false
                if (!playing || !eligible()) { restore(); return false }
                handler.removeCallbacks(idle)
                if (hidden) { touchReveal = true; restore(); return true }
                return false
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                val used = touchReveal; touchReveal = false; arm(); return used
            }
        }
        return touchReveal
    }
    fun stop() {
        playing = false; held.clear(); revealKeys.clear(); touchReveal = false; restore()
    }
}
