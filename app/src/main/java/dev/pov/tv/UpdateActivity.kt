package dev.pov.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import dev.pov.tv.data.GitHubUpdates
import java.util.concurrent.Executors

/** User-confirmed, signed GitHub release updates for sideloaded TVs. */
class UpdateActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var updates: GitHubUpdates
    private lateinit var status: TextView
    private lateinit var notes: TextView
    private var notesScroll: ScrollView? = null
    private lateinit var progress: ProgressBar
    private lateinit var action: TextView
    private var release: GitHubUpdates.Release? = null
    private var ready = false
    private var busy = false

    private val phone = DeviceLayout.phone
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    /** The same buttons as the Flix details page: a white main action and a translucent grey secondary one. */
    private fun button(label: String, primary: Boolean, click: () -> Unit) = TextView(this).apply {
        text = label; textSize = 16f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true; setPadding(dp(28), 0, dp(28), 0)
        val idle = if (primary) Color.argb(225, 255, 255, 255) else Color.argb(150, 109, 109, 110)
        val lit = if (primary) Color.WHITE else Color.argb(220, 140, 140, 142)
        setTextColor(if (primary) Color.BLACK else Color.WHITE)
        // Pill buttons, as everywhere else in the app (MainActivity.CHIP_RADIUS).
        background = rounded(idle, BUTTON_RADIUS)
        setOnFocusChangeListener { view, focused ->
            view.background = rounded(if (focused) lit else idle, BUTTON_RADIUS)
            view.foreground = if (focused) FocusRingDrawable(Color.WHITE, dp(BUTTON_RADIUS).toFloat(), true, dp(1).toFloat()) else null
            view.animate().scaleX(if (focused) 1.06f else 1f).scaleY(if (focused) 1.06f else 1f).setDuration(120).start()
        }
        setOnClickListener { if (isEnabled) click() }
    }

    // The app's own language (Settings → Language); "Device language" leaves the context as it is.
    override fun attachBaseContext(newBase: android.content.Context) {
        L10n.attach(AppLanguage.wrap(newBase.applicationContext ?: newBase))
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        val scroll = notesScroll
        if (scroll != null && event.action == android.view.KeyEvent.ACTION_DOWN &&
            (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN || event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP)) {
            val step = (scroll.height * 0.6f).toInt().coerceAtLeast(dp(80))
            scroll.smoothScrollBy(0, if (event.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) step else -step)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        updates = GitHubUpdates(this)
        window.decorView.setBackgroundColor(BACKGROUND)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(BACKGROUND)
            clipChildren = false      // the selected button grows past its row; the notes clip themselves (clipToOutline)
            clipToPadding = false     // …and past the screen's margin, where it was cut off flat
            if (phone) {
                // Android 15 draws edge to edge: keep the title below the status bar and the buttons above the gesture bar.
                setPadding(dp(20), dp(20), dp(20), dp(16))
                setOnApplyWindowInsetsListener { view, insets ->
                    @Suppress("DEPRECATION") view.setPadding(dp(20), dp(20) + insets.systemWindowInsetTop, dp(20), dp(16) + insets.systemWindowInsetBottom)
                    insets
                }
            } else setPadding(dp(64), dp(44), dp(64), dp(36))
        }
        fun label(value: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply {
            text = value; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        content.addView(label(getString(R.string.t_app_updates), 13f, MUTED, true).apply { letterSpacing = 0.12f })
        content.addView(label("${BuildConfig.APP_NAME}", if (phone) 28f else 34f, bold = true), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        status = label(getString(R.string.t_checking_for_updates), if (phone) 16f else 18f, Color.WHITE)
        content.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; isIndeterminate = true
            // A slim red bar on a dark track, like the player's.
            progressDrawable = LayerDrawable(arrayOf(rounded(TRACK, 2), ClipDrawable(rounded(ACCENT, 2), Gravity.START, ClipDrawable.HORIZONTAL)))
                .apply { setId(0, android.R.id.background); setId(1, android.R.id.progress) }
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ACCENT)
        }
        content.addView(progress, LinearLayout.LayoutParams(if (phone) -1 else dp(520), dp(4)).apply { topMargin = dp(16) })
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(PANEL, 16)
            if (phone) setPadding(dp(18), dp(16), dp(18), dp(16)) else setPadding(dp(28), dp(22), dp(28), dp(22))
        }
        notes = label("", if (phone) 15f else 16f, TEXT).apply { setLineSpacing(dp(4).toFloat(), 1f) }
        card.addView(notes, LinearLayout.LayoutParams(-1, -2))
        // Long notes: Up / Down on the remote scroll them (the buttons only use Left / Right), with a visible bar.
        val scroll = ScrollView(this).apply {
            isFocusable = false; isVerticalScrollBarEnabled = true; scrollBarStyle = android.view.View.SCROLLBARS_OUTSIDE_OVERLAY
            isScrollbarFadingEnabled = false; isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(28))
            clipToOutline = true; outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: android.view.View, outline: android.graphics.Outline) { outline.setRoundRect(0, 0, view.width, view.height, dp(16).toFloat()) }
            }
            addView(card, ViewGroup.LayoutParams(-1, -2))
        }
        notesScroll = scroll
        content.addView(scroll, LinearLayout.LayoutParams(if (phone) -1 else dp(820), 0, 1f).apply { topMargin = dp(if (phone) 18 else 24) })
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false; clipToPadding = false }
        action = button(getString(R.string.t_check_again), true) { when { ready -> install(); release != null -> download(); else -> checkUpdates() } }.apply { isEnabled = false }
        if (phone) {
            // Full-width buttons stacked under the notes, main action first, within thumb reach.
            buttons.orientation = LinearLayout.VERTICAL
            buttons.addView(action, LinearLayout.LayoutParams(-1, dp(50)))
            buttons.addView(button(getString(R.string.t_back), false) { finish() }, LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(10) })
        } else {
            buttons.addView(action, LinearLayout.LayoutParams(-2, dp(48)).apply { rightMargin = dp(16) })
            buttons.addView(button(getString(R.string.t_back), false) { finish() }, LinearLayout.LayoutParams(-2, dp(48)))
        }
        content.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (phone) 16 else 24) })
        setContentView(content)
        checkUpdates()
    }

    /** Release notes are Markdown: headings become bold lines, list items bullets, and **text** bold. */
    private fun formatNotes(markdown: String): CharSequence {
        val out = SpannableStringBuilder()
        markdown.lineSequence().map { it.trimEnd() }.forEach { line ->
            val heading = Regex("^(#{1,6})\\s+(.*)").find(line)
            val start = out.length
            when {
                heading != null -> {
                    if (heading.groupValues[1].length == 1) return@forEach  // the version title is already shown above
                    if (out.isNotEmpty()) out.append("\n")
                    out.append(heading.groupValues[2])
                    out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.setSpan(RelativeSizeSpan(1.2f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    out.append("\n")
                }
                line.isBlank() -> return@forEach
                Regex("^\\s*[-*]\\s+").containsMatchIn(line) -> { appendInline(out, "•  " + line.replaceFirst(Regex("^\\s*[-*]\\s+"), "")); out.append("\n") }
                line.startsWith("Source and GPL") -> return@forEach
                else -> { appendInline(out, line); out.append("\n") }
            }
        }
        return out.trimEnd()
    }

    private fun appendInline(out: SpannableStringBuilder, line: String) {
        Regex("\\*\\*(.+?)\\*\\*").let { bold ->
            var last = 0
            bold.findAll(line).forEach { match ->
                out.append(line.substring(last, match.range.first))
                val start = out.length; out.append(match.groupValues[1])
                out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                last = match.range.last + 1
            }
            out.append(line.substring(last))
        }
    }

    private fun checkUpdates() {
        if (busy) return
        ready = false; release = null; notes.text = ""; status.text = getString(R.string.t_checking_for_updates)
        work({ updates.latest() }) { latest ->
            release = latest
            if (latest == null) {
                status.text = getString(R.string.t_you_re_up_to_date)
                notes.text = getString(R.string.t_installed_x_updates_come_from_x, installedVersion(), GitHubUpdates.REPOSITORY)
                action.text = getString(R.string.t_check_again)
            } else {
                val installed = installedVersion().removeSuffix("-rajput")
                status.text = getString(R.string.t_version_x_is_available, latest.version.removeSuffix("-rajput")) +
                    if (phone) "\nYou have $installed" else getString(R.string.t_you_have_x, installed)
                notes.text = latest.candidate.notes.ifBlank { getString(R.string.t_a_new_version_of_x_is, BuildConfig.APP_NAME) }.let(::formatNotes)
                action.text = getString(R.string.t_download_and_install)
            }
            action.requestFocus()
        }
    }

    private fun download() {
        val selected = release ?: return
        status.text = getString(R.string.t_downloading_x, selected.version); progress.isIndeterminate = false; progress.progress = 0
        work({ updates.download(selected) { bytes, total -> runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                progress.progress = (bytes * 100 / total).toInt().coerceIn(0, 100)
                status.text = getString(R.string.t_downloading_x_x, selected.version, progress.progress)
            }
        } } }) {
            ready = true; action.text = getString(R.string.t_install_update); status.text = getString(R.string.t_download_verified_ready_to_install_x, selected.version)
            install()
        }
    }

    private fun install() {
        val selected = release ?: return
        if (busy) return
        if (!packageManager.canRequestPackageInstalls()) {
            SpacedChoiceDialog.show(this, getString(R.string.t_allow_app_updates),
                getString(R.string.t_allow_x_to_install_apps_on, BuildConfig.APP_NAME),
                getString(R.string.t_open_settings_2), getString(R.string.t_later)) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                catch (_: android.content.ActivityNotFoundException) { status.text = getString(R.string.t_open_android_settings_security_install_unknown, BuildConfig.APP_NAME) }
            }
            return
        }
        status.text = getString(R.string.t_verifying_update_before_installation)
        work({ updates.validate(updates.apkFile, selected) }) {
            val uri = FileProvider.getUriForFile(this, "$packageName.updates", updates.apkFile)
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri("${BuildConfig.APP_NAME} update", uri)
            try { startActivity(intent); status.text = getString(R.string.t_choose_install_on_the_next_screen) }
            catch (_: android.content.ActivityNotFoundException) { status.text = getString(R.string.t_no_apk_installer_is_available_on) }
        }
    }

    private fun <T> work(task: () -> T, done: (T) -> Unit) {
        busy = true; action.isEnabled = false; progress.visibility = View.VISIBLE
        if (!ready) progress.isIndeterminate = release == null
        worker.execute {
            try {
                val result = task()
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        busy = false; action.isEnabled = true; progress.visibility = View.GONE; done(result)
                    }
                }
            } catch (error: Exception) {
                runOnUiThread {
                    if (!isDestroyed && !isFinishing) {
                        busy = false; action.isEnabled = true; progress.visibility = View.GONE
                        status.text = if (error is IllegalStateException) error.message else getString(R.string.t_could_not_complete_the_update_request)
                        action.text = if (ready) getString(R.string.t_install_update) else if (release != null) getString(R.string.t_retry_download) else getString(R.string.t_check_again)
                        action.requestFocus()
                    }
                }
            }
        }
    }
    private fun installedVersion() = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
    override fun onDestroy() { worker.shutdownNow(); super.onDestroy() }

    private companion object {
        const val BUTTON_RADIUS = 20
        val BACKGROUND = Color.rgb(20, 20, 20)
        val PANEL = Color.rgb(31, 31, 31)
        val TEXT = Color.rgb(229, 229, 229)
        val MUTED = Color.rgb(179, 179, 179)
        val ACCENT = BuildConfig.BRAND_ACCENT
        val TRACK = Color.rgb(74, 74, 74)
    }
}
