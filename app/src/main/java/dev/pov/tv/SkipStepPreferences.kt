package dev.pov.tv

import android.content.Context

/** How far one press of Left/Right (or a phone double-tap) skips in the player: 5, 10, 15, 30 or 60 seconds. */
internal class SkipStepPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("pov_player", Context.MODE_PRIVATE)
    var seconds: Int
        get() = prefs.getInt("skip_step", DEFAULT).takeIf { it in OPTIONS } ?: DEFAULT
        set(value) { require(value in OPTIONS); prefs.edit().putInt("skip_step", value).apply() }
    val milliseconds: Long get() = seconds * 1000L

    companion object {
        val OPTIONS = listOf(5, 10, 15, 30, 60)
        const val DEFAULT = 10
    }
}
