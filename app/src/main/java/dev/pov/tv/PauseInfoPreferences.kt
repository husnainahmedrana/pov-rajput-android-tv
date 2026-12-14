package dev.pov.tv

import android.content.Context

/** Whether pausing opens the "You're watching" screen (title, details and cast). On by default. */
internal class PauseInfoPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("pov_player", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = prefs.getBoolean("pause_info", true)
        set(value) = prefs.edit().putBoolean("pause_info", value).apply()
}
