package dev.pov.tv

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A small panel at the top of the video: Left/Right move subtitles 0.1 s earlier/later while they keep playing below,
 * so the viewer can watch the correction live. Holding a direction repeats the step.
 *
 * For a subtitle Nabrio added (a whole file it can read), Down opens the subtitle's lines around this moment: the viewer
 * picks the line just heard and presses OK as it is spoken, and the shift is worked out from that (any size, one press).
 * Sync to speech listens to the video instead and lines the subtitle up with when people talk.
 */
internal object SubtitleSyncPicker {
    private const val STEP_MS = 100L
    private const val VISIBLE = 5

    fun show(context: Context, subtitleUrl: String? = null, positionMs: () -> Long = { 0L }, dismissed: () -> Unit = {}): AlertDialog {
        fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
        fun chip(focused: Boolean) = GradientDrawable().apply {
            setColor(if (focused) Color.WHITE else 0x24FFFFFF); cornerRadius = dp(20).toFloat()
        }
        val content = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(6), dp(24), dp(4)) }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val value = TextView(context).apply {
            textSize = 26f; gravity = Gravity.CENTER; typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; background = chip(false); setTextColor(Color.WHITE)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            setOnFocusChangeListener { _, focused -> background = chip(focused); setTextColor(if (focused) Color.BLACK else Color.WHITE) }
        }
        fun update() {
            value.text = SubtitleSync.label()
            value.contentDescription = L10n.tr(R.string.t_subtitle_sync_x_left_for_earlier, "Subtitle sync %1\$s. Left for earlier, right for later.", SubtitleSync.label())
        }
        fun step(button: String, ms: Long) = TextView(context).apply {
            text = button; textSize = 28f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { setColor(0x14FFFFFF); cornerRadius = dp(12).toFloat() }
            // Remote users press Left/Right on the value; these stay clickable for touch without taking focus.
            isFocusable = false; isClickable = true; setOnClickListener { SubtitleSync.adjust(ms); update() }
        }
        row.addView(step("−", -STEP_MS), LinearLayout.LayoutParams(dp(64), dp(56)))
        row.addView(value, LinearLayout.LayoutParams(dp(170), dp(56)).apply { marginStart = dp(12); marginEnd = dp(12) })
        row.addView(step("+", STEP_MS), LinearLayout.LayoutParams(dp(64), dp(56)))
        content.addView(row, LinearLayout.LayoutParams(-1, -2))
        val hint = TextView(context).apply {
            text = L10n.tr(R.string.t_left_subtitles_earlier_right_subtitles_later, "◀  Left: subtitles earlier  ·  Right: subtitles later  ▶"); textSize = 14f; gravity = Gravity.CENTER
            setTextColor(0xFFB6C6D8.toInt()); setPadding(0, dp(10), 0, 0)
        }
        content.addView(hint, LinearLayout.LayoutParams(-1, -2))
        // Sync to speech: what it is doing, under the value while it listens.
        val speechStatus = TextView(context).apply {
            textSize = 14f; gravity = Gravity.CENTER; setTextColor(0xFFE8D48A.toInt()); setPadding(0, dp(8), 0, 0); visibility = android.view.View.GONE
        }
        content.addView(speechStatus, LinearLayout.LayoutParams(-1, -2))

        // The heard line: the subtitle's lines around this moment, read once the panel opens.
        var lines: List<dev.pov.tv.data.SubtitleAligner.Line> = emptyList()
        var selected = 0
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; visibility = android.view.View.GONE
            background = GradientDrawable().apply { setColor(0x14FFFFFF); cornerRadius = dp(14).toFloat() }
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val listHint = TextView(context).apply { textSize = 13f; gravity = Gravity.CENTER; setTextColor(0xFF8A919C.toInt()); setPadding(0, dp(8), 0, 0); visibility = android.view.View.GONE }
        content.addView(list, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        content.addView(listHint, LinearLayout.LayoutParams(-1, -2))
        fun clock(ms: Long): String { val total = (ms.coerceAtLeast(0) / 1000); return if (total >= 3600) String.format(java.util.Locale.US, "%d:%02d:%02d", total / 3600, total / 60 % 60, total % 60) else String.format(java.util.Locale.US, "%d:%02d", total / 60, total % 60) }
        var firstShown = 0
        fun renderList() {
            list.removeAllViews()
            if (lines.isEmpty()) return
            val from = (selected - VISIBLE / 2).coerceIn(0, (lines.size - VISIBLE).coerceAtLeast(0))
            firstShown = from
            for (index in from until minOf(lines.size, from + VISIBLE)) {
                val line = lines[index]; val on = index == selected && list.hasFocus()
                val item = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(7), dp(12), dp(7))
                    background = if (on) GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(10).toFloat() } else null
                }
                item.addView(TextView(context).apply { text = clock(SubtitleSync.shownAtMs(line.startMs)); textSize = 13f; setTextColor(if (on) 0xFF3A3F47.toInt() else 0xFF8A919C.toInt()) },
                    LinearLayout.LayoutParams(dp(64), -2))
                item.addView(TextView(context).apply {
                    text = line.text.replace(Regex("<[^>]*>"), ""); textSize = 15f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(if (on) Color.BLACK else if (index == selected) Color.WHITE else 0xFFC9D1DB.toInt())
                }, LinearLayout.LayoutParams(0, -2, 1f))
                list.addView(item)
            }
        }
        list.setOnFocusChangeListener { _, _ -> renderList() }
        /** The heard line is being spoken now: it shows from here on. */
        fun pick(index: Int) {
            selected = index
            SubtitleSync.lineUp(lines[index].startMs, positionMs()); update()
            listHint.text = L10n.tr(R.string.ssync_lined_up, "Lined up · %1\$s", SubtitleSync.label())
            renderList()
        }
        // Touch (phone): drag up/down moves through the lines a row at a time, a tap picks the line tapped.
        if (!DeviceLayout.tv) {
            val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
            var downY = 0f; var lastY = 0f; var dragged = false
            list.setOnTouchListener { view, event ->
                if (lines.isEmpty()) return@setOnTouchListener false
                val row = (list.getChildAt(0)?.height ?: dp(34)).coerceAtLeast(1)
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { downY = event.y; lastY = event.y; dragged = false; view.parent?.requestDisallowInterceptTouchEvent(true) }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        if (kotlin.math.abs(event.y - downY) > slop) dragged = true
                        val steps = ((event.y - lastY) / row).toInt()
                        if (dragged && steps != 0) {
                            // Finger down = earlier lines, like scrolling a list.
                            val next = (selected - steps).coerceIn(0, lines.lastIndex)
                            lastY += steps * row
                            if (next != selected) { selected = next; renderList() }
                        }
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                        if (!dragged) {
                            var y = list.paddingTop; var hit = -1
                            for (child in 0 until list.childCount) { val h = list.getChildAt(child).height; if (event.y < y + h) { hit = child; break }; y += h }
                            if (hit >= 0) { pick(firstShown + hit); view.performClick() }
                        }
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> view.parent?.requestDisallowInterceptTouchEvent(false)
                }
                true
            }
        }
        fun nearestLine(): Int {
            val now = positionMs()
            return lines.indexOfFirst { SubtitleSync.shownAtMs(it.endMs) >= now }.let { if (it < 0) lines.lastIndex else it }
        }
        // The buttons sit between the value and the lines (moved there when the panel shows): Down goes value → buttons → lines.
        var focusButtons: () -> Boolean = { false }
        fun focusLines(): Boolean {
            if (lines.isEmpty() || list.visibility != android.view.View.VISIBLE) return false
            selected = nearestLine(); list.requestFocus(); renderList(); return true
        }
        value.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (event.action == KeyEvent.ACTION_DOWN && !focusButtons()) focusLines()
                return@setOnKeyListener true
            }
            val direction = when (keyCode) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; else -> 0 }
            if (direction == 0) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN) { SubtitleSync.adjust(direction * STEP_MS); update(); renderList() }
            true
        }
        list.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener keyCode in setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> { if (selected > 0) { selected--; renderList() } else if (!focusButtons()) value.requestFocus(); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { if (selected < lines.lastIndex) { selected++; renderList() }; true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { value.requestFocus(); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    // OK as the line is spoken: it shows now from here on.
                    pick(selected); value.requestFocus(); renderList(); true
                }
                else -> false
            }
        }
        if (subtitleUrl != null) {
            listHint.visibility = android.view.View.VISIBLE
            listHint.text = L10n.tr(R.string.ssync_reading, "Reading the subtitle…")
            Thread({
                val read = runCatching { dev.pov.tv.data.SubtitleAligner.parse(AutoSubtitleSync.text(subtitleUrl)) }.getOrDefault(emptyList())
                list.post {
                    lines = read
                    if (read.isEmpty()) { listHint.visibility = android.view.View.GONE; return@post }
                    list.visibility = android.view.View.VISIBLE
                    listHint.text = if (DeviceLayout.tv) L10n.tr(R.string.ssync_pick_hint, "Heard a line? Down, pick it, OK as it is spoken")
                        else L10n.tr(R.string.ssync_pick_hint_touch, "Heard a line? Swipe to it, tap it as it is spoken")
                    selected = nearestLine(); renderList()
                }
            }, "pov-subtitle-lines").apply { isDaemon = true }.start()
        }
        update()
        val canListen = subtitleUrl != null && InAppPlaybackSession.canSyncToSpeech()
        val builder = PovAlertBuilder(context).setTitle(L10n.tr(R.string.t_subtitle_sync, "Subtitle sync")).setView(content)
            .setPositiveButton(L10n.tr(R.string.t_done, "Done"), null).setNeutralButton(L10n.tr(R.string.t_reset_to_0, "Reset to 0"), null)
        if (canListen) builder.setNegativeButton(L10n.tr(R.string.ssync_speech, "Sync to speech"), null)
        val dialog = builder.create()
        val listening = object : InAppPlaybackSession.SpeechSyncListener {
            override fun progress(heardSeconds: Int, paused: Boolean) {
                speechStatus.visibility = android.view.View.VISIBLE
                speechStatus.text = if (paused) L10n.tr(R.string.ssync_speech_paused, "Play the video so Nabrio can match its speech")
                    else L10n.tr(R.string.ssync_speech_listening, "Matching subtitles to the video's speech… %1\$s checked", clock(heardSeconds * 1000L))
            }
            override fun done(result: dev.pov.tv.data.SpeechAligner.Result?) {
                speechStatus.visibility = android.view.View.VISIBLE
                speechStatus.text = if (result != null) L10n.tr(R.string.ssync_speech_done, "Synced to speech · %1\$s", SubtitleSync.label())
                    else L10n.tr(R.string.ssync_speech_failed, "No clear match. Try again during a scene with talking, or pick a heard line.")
                update(); renderList()
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.isEnabled = true
            }
        }
        dialog.setOnDismissListener { InAppPlaybackSession.stopWatchingSpeechSync(listening); dismissed() }
        dialog.setOnShowListener {
            // Buttons above the subtitle lines: a long subtitle's list never lets Down reach a row below it.
            val panel = dialog.findViewById<android.view.ViewGroup>(context.resources.getIdentifier("buttonPanel", "id", "android"))
            val bar = panel?.getChildAt(0)
            if (panel != null && bar != null) {
                panel.removeView(bar); panel.visibility = android.view.View.GONE
                content.addView(bar, content.indexOfChild(list), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
                val buttons = listOf(AlertDialog.BUTTON_NEUTRAL, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE).mapNotNull { dialog.getButton(it) }
                focusButtons = {
                    val target = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.takeIf { it.visibility == android.view.View.VISIBLE && it.isEnabled }
                        ?: dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                    target?.requestFocus() == true
                }
                buttons.forEach { button ->
                    button.setOnKeyListener { _, keyCode, event ->
                        when (keyCode) {
                            KeyEvent.KEYCODE_DPAD_UP -> { if (event.action == KeyEvent.ACTION_DOWN) value.requestFocus(); true }
                            KeyEvent.KEYCODE_DPAD_DOWN -> { if (event.action == KeyEvent.ACTION_DOWN) focusLines(); true }
                            else -> false
                        }
                    }
                }
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { SubtitleSync.reset(); update(); value.requestFocus() }
            if (canListen) dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener { button ->
                // Focus moves to the value first, so the remote never sits on a disabled button.
                value.requestFocus(); button.isEnabled = false
                speechStatus.visibility = android.view.View.VISIBLE
                speechStatus.text = L10n.tr(R.string.ssync_speech_starting, "Matching subtitles to the video's speech…")
                InAppPlaybackSession.syncToSpeech(listening)
            }
            dialog.window?.apply {
                setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                setLayout(minOf(context.resources.displayMetrics.widthPixels - dp(32), dp(if (subtitleUrl != null) 760 else 560)), -2)
                attributes = attributes.apply { y = dp(16); dimAmount = 0.1f }
            }
            value.requestFocus()
        }
        dialog.show()
        return dialog
    }
}
