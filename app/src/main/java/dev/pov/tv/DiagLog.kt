package dev.pov.tv

/**
 * Diagnostics for preview builds only (start timings, speed split, index reads, search and playback steps): release
 * builds never write them, so they can stay in the code between releases. Warnings and errors still go to the log, so
 * a crash report keeps the few lines that explain it.
 */
internal object DiagLog {
    private val on: Boolean get() = BuildConfig.DIAG_LOGS
    fun i(tag: String, message: () -> String) {
        if (on) runCatching { android.util.Log.i(tag, message()) }
    }
    fun v(tag: String?, message: String): Int = if (on) android.util.Log.v(tag, message) else 0
    fun d(tag: String?, message: String): Int = if (on) android.util.Log.d(tag, message) else 0
    fun d(tag: String?, message: String, error: Throwable?): Int = if (on) android.util.Log.d(tag, message, error) else 0
    fun i(tag: String?, message: String): Int = if (on) android.util.Log.i(tag, message) else 0
    fun i(tag: String?, message: String, error: Throwable?): Int = if (on) android.util.Log.i(tag, message, error) else 0
}
