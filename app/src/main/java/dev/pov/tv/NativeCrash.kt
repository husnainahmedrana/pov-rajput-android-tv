package dev.pov.tv

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A crash inside native code (mpv, FFmpeg, a video driver) ends the app before [CrashReport] can act.
 * Android keeps its own record of it, which the app may read at its next start: that one is shown on the crash screen
 * then, once, with the same Send button. A released build shows only crashes and freezes that happened on the screen;
 * test builds also show being closed for memory or by a signal.
 */
internal object NativeCrash {
    private const val SEEN = "seen"

    /** Call when the app opens. Does its work on a thread of its own. */
    fun check(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val app = context.applicationContext
        Thread { runCatching { show(app) } }.start()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun show(context: Context) {
        val prefs = context.getSharedPreferences("pov_native_crash", 0)
        val exits = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 10)
        val seen = prefs.getLong(SEEN, 0)
        // The first start only notes the time (a fresh install has no earlier ends at all): older ends are not this build's.
        if (seen == 0L) { prefs.edit().putLong(SEEN, System.currentTimeMillis()).apply(); return }
        exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong(SEEN, maxOf(it, seen)).apply() }
        val exit = exits.firstOrNull { it.timestamp > seen && counts(it, context.packageName.contains("preview")) } ?: return
        val trace = runCatching { exit.traceInputStream?.use { it.readBytes() } }.getOrNull()
        val report = buildString {
            append(CrashReport.appLine(context)).append('\n')
            append("Closed at ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(exit.timestamp))).append("\n\n")
            append(kind(exit.reason)).append(" (status ").append(exit.status).append(", importance ").append(exit.importance)
            append(", memory ").append(exit.pss / 1024).append(" MB, rss ").append(exit.rss / 1024).append(" MB)\n")
            exit.description?.let { append(it).append('\n') }
            if (trace != null) append('\n').append(if (exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) Tombstone.read(trace) else String(trace).take(4_000))
        }
        val saved = runCatching { CrashReport.save(context, report, allRuns = true) }.getOrNull()
        context.startActivity(Intent(context, CrashActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(CrashActivity.REPORT, report.take(CrashReport.SEND_LIMIT)).putExtra(CrashActivity.SAVED, saved))
    }

    /** Ends that are a fault. In a released build, and for being closed by Android, only while the app was in front. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun counts(exit: ApplicationExitInfo, test: Boolean): Boolean {
        val inFront = exit.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        return when (exit.reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR -> test || inFront
        ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_SIGNALED -> test && inFront
        else -> false
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun kind(reason: Int) = when (reason) {
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "Native crash"
        ApplicationExitInfo.REASON_ANR -> "Not responding"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "Closed by Android: low memory"
        else -> "Closed by a signal"
    }
}

/** Android's native crash record (a protobuf "tombstone"): the signal, the abort message and the crashed thread's calls. */
internal object Tombstone {
    private class Field(val number: Int, val value: Long, val bytes: ByteArray?)

    fun read(data: ByteArray): String = runCatching { parse(data) }.getOrNull()?.takeIf { it.isNotBlank() } ?: words(data)

    private fun parse(data: ByteArray): String {
        val top = fields(data)
        val crashed = top.firstOrNull { it.number == 6 }?.value
        return buildString {
            top.firstOrNull { it.number == 10 }?.bytes?.let(::fields)?.let { signal ->
                append("Signal ").append(signal.text(2)).append(' ').append(signal.text(4))
                signal.firstOrNull { it.number == 9 }?.let { append(" at 0x").append(java.lang.Long.toHexString(it.value)) }
                append('\n')
            }
            top.text(14).takeIf { it.isNotBlank() }?.let { append(it).append('\n') }
            top.filter { it.number == 15 }.forEach { cause -> cause.bytes?.let(::fields)?.text(1)?.takeIf { it.isNotBlank() }?.let { append("Cause: ").append(it).append('\n') } }
            // Threads are a map: 1 = thread id, 2 = the thread (2 = name, 4 = its calls).
            val threads = top.filter { it.number == 16 }.mapNotNull { it.bytes?.let(::fields) }
            threads.firstOrNull { entry -> entry.firstOrNull { it.number == 1 }?.value == crashed }?.firstOrNull { it.number == 2 }?.bytes?.let(::fields)?.let { thread ->
                append("Thread: ").append(thread.text(2)).append('\n')
                thread.filter { it.number == 4 }.take(40).forEachIndexed { index, frame ->
                    val call = frame.bytes?.let(::fields) ?: return@forEachIndexed
                    append('#').append(index).append(' ').append(java.lang.Long.toHexString(call.firstOrNull { it.number == 1 }?.value ?: 0)).append(' ')
                    append(call.text(6).substringAfterLast('/')).append(' ').append(call.text(4)).append('\n')
                }
            }
        }
    }

    private fun List<Field>.text(number: Int) = firstOrNull { it.number == number }?.bytes?.let { String(it) }.orEmpty()

    private fun fields(data: ByteArray): List<Field> {
        val found = ArrayList<Field>(); var at = 0
        fun varint(): Long { var value = 0L; var shift = 0
            while (true) { val byte = data[at++].toInt(); value = value or ((byte and 0x7f).toLong() shl shift); if (byte and 0x80 == 0) return value; shift += 7 } }
        while (at < data.size) {
            val key = varint().toInt()
            when (key and 7) {
                0 -> found += Field(key ushr 3, varint(), null)
                1 -> at += 8
                2 -> { val size = varint().toInt(); found += Field(key ushr 3, 0, data.copyOfRange(at, at + size)); at += size }
                5 -> at += 4
                else -> error("not a tombstone")
            }
        }
        return found
    }

    /** Whatever can be read when the record has another shape. */
    private fun words(data: ByteArray): String = Regex("[\\x20-\\x7e]{6,}").findAll(String(data, Charsets.ISO_8859_1)).map { it.value }.take(200).joinToString("\n")
}
