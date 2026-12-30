package dev.pov.tv

import android.app.Activity
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Nabrio's own application: only puts [CrashReport] in place, as early as the app starts, so even a crash before the
 * first screen (a Mi Box S closed at every start since 0.4.8, 2026-12-17) can be seen and sent.
 */
class NabrioApplication : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        CrashReport.install(this)
    }
}

/**
 * When Nabrio stops on an uncaught error: the report (error, Nabrio version, device model and Android version, and
 * Nabrio's own recent log lines) is saved as a text file, and [CrashActivity] opens in its own small process with a
 * Send button. Nothing is sent unless the person presses it. Native crashes can't be caught here: see [NativeCrash].
 */
object CrashReport {
    private const val BUG_SUBMIT = "https://bug.nabrio.app/submit"
    /** The bug form takes at most 5,000 characters. */
    internal const val SEND_LIMIT = 4_800

    fun install(context: Context) {
        if (inCrashProcess()) return
        val app = context.applicationContext ?: context
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val report = describe(app, thread, error)
                val saved = runCatching { save(app, report) }.getOrNull()
                app.startActivity(Intent(app, CrashActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(CrashActivity.REPORT, report.take(SEND_LIMIT))
                    .putExtra(CrashActivity.SAVED, saved))
                Process.killProcess(Process.myPid())
                System.exit(10)
            } catch (_: Throwable) {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    private fun inCrashProcess(): Boolean =
        runCatching { File("/proc/self/cmdline").readText().trim('\u0000', ' ').endsWith(":crash") }.getOrDefault(false)

    private fun version(context: Context): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()

    /** The line the bug form shows as "App", like Settings → Report a bug. */
    fun appLine(context: Context): String =
        "${BuildConfig.APP_NAME} ${version(context)} · ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.SUPPORTED_ABIS.joinToString()}"

    private fun describe(context: Context, thread: Thread, error: Throwable): String {
        val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
        return "${appLine(context)}\nThread: ${thread.name}\n\n$trace"
    }

    /** Nabrio's own log lines from before the crash (an app may read its own; no permission); [allRuns]: also of the run before this one. */
    private fun recentLog(allRuns: Boolean): String = runCatching {
        val command = listOf("logcat", "-d", "-v", "time", "-t", if (allRuns) "3000" else "400") + if (allRuns) emptyList() else listOf("--pid=${Process.myPid()}")
        val logcat = ProcessBuilder(command).redirectErrorStream(true).start()
        logcat.inputStream.bufferedReader().use { it.readText() }.takeLast(200_000)
    }.getOrDefault("")

    /** The kept copy of the last report with its log, for the crash screen to save in Download later (Android 9). */
    fun lastFile(context: Context) = File(context.filesDir, "last-crash.txt")

    fun fileName(): String = "${BuildConfig.APP_NAME}-crash-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.txt"

    /**
     * Saves the report with the recent log in Download: straight away on Android 10 and newer (no permission needed)
     * and on older Android when storage access was given, else in Nabrio's own folder on shared storage (the crash
     * screen then asks for access and copies it to Download). Returns where it is.
     */
    internal fun save(context: Context, report: String, allRuns: Boolean = false): String {
        val name = fileName()
        val text = report + "\n\n--- Recent log ---\n" + recentLog(allRuns)
        lastFile(context).writeText(text)
        toDownload(context, name, text)?.let { return it }
        val folder = context.getExternalFilesDir(null) ?: return "${context.filesDir}/last-crash.txt"
        File(folder, name).writeText(text)
        return "Android/data/${context.packageName}/files/$name"
    }

    /** Writes [text] to Download as [name]; where, or null when this device needs storage access first. */
    @Suppress("DEPRECATION")
    fun toDownload(context: Context, name: String, text: String): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching null
            context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } ?: return@runCatching null
        } else {
            if (context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) return@runCatching null
            val folder = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
            folder.mkdirs(); File(folder, name).writeText(text)
        }
        "Download/$name"
    }.getOrNull()

    /** Sends the report to the bug form; the report number, or null when it couldn't be sent. */
    fun send(context: Context, report: String): String? = runCatching {
        val firstLine = report.lineSequence().drop(2).firstOrNull { it.isNotBlank() }.orEmpty()
        val title = ("Crash: " + firstLine.substringAfterLast('.').ifBlank { firstLine }).take(140).padEnd(3, '.')
        val body = org.json.JSONObject()
            .put("title", title).put("body", report.take(SEND_LIMIT).padEnd(10, ' '))
            .put("email", "").put("app", appLine(context).take(200)).put("website", "")
        val connection = URL(BUG_SUBMIT).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.connectTimeout = 15_000; connection.readTimeout = 20_000
            connection.setRequestProperty("content-type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            if (connection.responseCode !in 200..299) return@runCatching null
            val answer = org.json.JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            answer.optLong("number", 0).takeIf { it > 0 }?.toString() ?: ""
        } finally { connection.disconnect() }
    }.getOrNull()
}

/** The screen shown after a crash, in its own process: the error, where it was saved, Send report and Close. */
class CrashActivity : Activity() {
    companion object {
        const val REPORT = "report"
        const val SAVED = "saved"
    }

    private fun dp(value: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val report = intent.getStringExtra(REPORT).orEmpty()
        var saved = intent.getStringExtra(SAVED)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(20, 20, 20))
            setPadding(dp(48), dp(32), dp(48), dp(24))
        }
        fun text(value: String, size: Float, color: Int) = TextView(this).apply { text = value; textSize = size; setTextColor(color) }
        page.addView(text(getString(R.string.crash_title, BuildConfig.APP_NAME), 26f, Color.WHITE))
        page.addView(text(getString(R.string.crash_note), 15f, Color.rgb(190, 190, 190)).apply { setPadding(0, dp(8), 0, 0) })
        val where = text(saved?.let { getString(R.string.crash_saved_x, it) }.orEmpty(), 14f, Color.rgb(160, 160, 160)).apply { setPadding(0, dp(6), 0, 0) }
        page.addView(where)
        savedLine = where
        val status = text("", 15f, Color.rgb(120, 200, 140)).apply { setPadding(0, dp(10), 0, 0) }
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(16), 0, dp(12)) }
        val send = Button(this).apply { text = getString(R.string.crash_send); isFocusable = true }
        val close = Button(this).apply { text = getString(R.string.crash_close); isFocusable = true }
        buttons.addView(send); buttons.addView(close, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(16) })
        // Android 9 and older: Download needs storage access, asked for only when this button is pressed (a popup
        // on its own looks suspicious). Send report never needs it.
        if (saved?.startsWith("Download/") != true && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && CrashReport.lastFile(this).exists()) {
            val download = Button(this).apply { text = getString(R.string.crash_save); isFocusable = true }
            download.setOnClickListener {
                if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED) copyToDownload()
                else requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
            }
            buttons.addView(download, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(16) })
            saveButton = download
        }
        page.addView(buttons); page.addView(status)
        val details = ScrollView(this).apply { isFocusable = false }
        details.addView(text(report, 12f, Color.rgb(150, 150, 150)).apply { typeface = android.graphics.Typeface.MONOSPACE })
        page.addView(details, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        setContentView(page)

        val main = Handler(Looper.getMainLooper())
        send.setOnClickListener {
            send.isEnabled = false
            status.setTextColor(Color.rgb(190, 190, 190)); status.text = getString(R.string.crash_sending)
            Thread {
                val number = CrashReport.send(this, report)
                main.post {
                    if (number != null) {
                        status.setTextColor(Color.rgb(120, 200, 140))
                        status.text = if (number.isEmpty()) getString(R.string.crash_sent) else getString(R.string.crash_sent_x, number)
                        close.requestFocus()
                    } else {
                        status.setTextColor(Color.rgb(240, 120, 120)); status.text = getString(R.string.crash_failed)
                        send.isEnabled = true; send.requestFocus()
                    }
                }
            }.start()
        }
        close.setOnClickListener { finishAndRemoveTask() }
        send.requestFocus()
        page.gravity = Gravity.START
    }

    private var savedLine: TextView? = null
    private var saveButton: Button? = null

    private fun copyToDownload() {
        val text = runCatching { CrashReport.lastFile(this).readText() }.getOrNull() ?: return
        CrashReport.toDownload(this, CrashReport.fileName(), text)?.let {
            savedLine?.text = getString(R.string.crash_saved_x, it)
            saveButton?.isEnabled = false
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) copyToDownload()
    }
}
