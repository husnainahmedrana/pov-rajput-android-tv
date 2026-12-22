package dev.pov.tv

import android.animation.TimeInterpolator
import kotlin.math.exp

/**
 * A shelf's slide as a spring that never overshoots: from [from] to [to] (px), starting at [speed] (px/s). A press
 * halfway through a slide starts the next one at the speed the row already has, so quick presses run into each other
 * instead of stopping and starting (a fixed curve began again from its own start each time).
 */
internal class ShelfSpring(private val from: Float, private val to: Float, private val speed: Float = 0f,
                           /** Higher settles sooner. */
                           private val stiff: Float = STIFF) {
    private val push get() = speed + stiff * (from - to)

    /** Where the row is [seconds] after the start. */
    fun at(seconds: Float) = to + (from - to + push * seconds) * exp(-stiff * seconds)

    /** How fast it is going there, in px/s. */
    fun speedAt(seconds: Float) = (push - stiff * (from - to + push * seconds)) * exp(-stiff * seconds)

    companion object {
        private const val STIFF = 14f
        /** By now less than a pixel of a poster's step is left. */
        const val TIME_MS = 600L
        /** The same move from rest, for what goes along with the row (the card's zoom). */
        val CURVE = TimeInterpolator { if (it >= 1f) 1f else ShelfSpring(0f, 1f).at(it * TIME_MS / 1000f) }
    }
}
