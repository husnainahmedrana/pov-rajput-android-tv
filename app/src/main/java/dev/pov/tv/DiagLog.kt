package dev.pov.tv

/**
 * Diagnostics for preview builds only (start timings, speed split, index reads): release builds never write them, so
 * they can stay in the code between releases. Tags: PovStart, PovSpeed.
 */
internal object DiagLog {
    fun i(tag: String, message: () -> String) {
        if (BuildConfig.DIAG_LOGS) runCatching { android.util.Log.i(tag, message()) }
    }
}
