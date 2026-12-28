package dev.pov.tv

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * A number picked on a slider: Left/Right on the remote move it in quick steps (faster while held) and Up/Down by one;
 * on a touch screen it is dragged or tapped, with − and + for one at a time. On TV, OK saves and Back cancels; touch
 * screens get buttons, which stay in view on a short screen (a car's) while the rest scrolls.
 */
internal object NumberStepper {
    private const val CARD = 0xFF1C1F26.toInt()
    private const val MUTED = 0xFF9AA3B2.toInt()

    /** What one press of Left/Right, or the slider under a finger, moves by. */
    internal fun quickStep(range: IntRange) = when (range.last - range.first) { in 0..60 -> 1; in 61..600 -> 5; else -> 10 }
    /** The next stop from [value]: round numbers (25, 30, 35), and always the lowest and highest themselves. */
    internal fun quick(value: Int, range: IntRange, up: Boolean, times: Int = 1): Int {
        val step = quickStep(range)
        val next = if (up) (Math.floorDiv(value, step) + times) * step else -(Math.floorDiv(-value, step) + times) * step
        return next.coerceIn(range)
    }
    /** The value for a spot on the slider: the nearest round number, or an end. */
    internal fun snap(value: Int, range: IntRange): Int {
        if (value <= range.first || value >= range.last) return value.coerceIn(range)
        val step = quickStep(range)
        return (Math.floorDiv(value + step / 2, step) * step).coerceIn(range)
    }

    fun show(context: Context, title: String, detail: String, value: Int, range: IntRange,
             label: (Int) -> String = { it.toString() }, done: (Int) -> Unit): Dialog {
        val density = context.resources.displayMetrics.density
        fun dp(value: Int) = (value * density).roundToInt()
        fun rounded(color: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
            setColor(color); cornerRadius = dp(radius).toFloat(); if (stroke > 0) setStroke(dp(stroke), strokeColor)
        }
        fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
            text = value; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, size); includeFontPadding = false
            typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        }
        var current = value.coerceIn(range)
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        // The TV app on a screen that can be touched (some car screens) needs the buttons too: there may be no OK key.
        val touch = DeviceLayout.phone || context.resources.configuration.touchscreen == Configuration.TOUCHSCREEN_FINGER

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(CARD, 22, 1, 0x1FFFFFFF); setPadding(dp(28), dp(22), dp(28), dp(20))
        }
        // Everything but the buttons: on a screen too short for all of it, this part scrolls.
        val main = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        card.addView(ScrollView(context).apply { isFocusable = false; isVerticalScrollBarEnabled = false; addView(main, FrameLayout.LayoutParams(-1, -2)) },
            LinearLayout.LayoutParams(-1, -2, 1f))
        main.addView(text(title, 20f, Color.WHITE, true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2))
        if (detail.isNotBlank()) main.addView(text(detail, 13f, MUTED).apply { gravity = Gravity.CENTER; setLineSpacing(dp(2).toFloat(), 1f) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        // The value between − and +: a large number with its unit underneath.
        fun arrow(sign: String) = text(sign, 26f, Color.WHITE).apply { gravity = Gravity.CENTER; background = rounded(0x14FFFFFF, 26); isFocusable = false }
        val down = arrow("−"); val up = arrow("+")
        val big = text("", 46f, Color.WHITE, true).apply { gravity = Gravity.CENTER }
        val unit = text("", 14f, MUTED).apply { gravity = Gravity.CENTER }
        val dial = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12)); minimumWidth = dp(170)
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv
        }
        dial.addView(big, LinearLayout.LayoutParams(-2, -2))
        dial.addView(unit, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(6) })
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        row.addView(down, LinearLayout.LayoutParams(dp(52), dp(52)))
        row.addView(dial, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(14); rightMargin = dp(14) })
        row.addView(up, LinearLayout.LayoutParams(dp(52), dp(52)))
        main.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })

        // The remote's keys stay with the number above, so the slider itself takes no focus.
        val slider = SeekBar(context).apply {
            max = (range.last - range.first).coerceAtLeast(1); isFocusable = false; splitTrack = false
            progressTintList = ColorStateList.valueOf(Color.WHITE); progressBackgroundTintList = ColorStateList.valueOf(0x66FFFFFF)
            thumb = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setSize(dp(24), dp(24)) }
            thumbOffset = dp(12); setPadding(dp(14), 0, dp(14), 0); contentDescription = title
        }
        main.addView(slider, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(10) })
        val ends = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        ends.addView(text(label(range.first), 11f, MUTED), LinearLayout.LayoutParams(0, -2, 1f))
        ends.addView(text(label(range.last), 11f, MUTED).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, -2, 1f))
        main.addView(ends, LinearLayout.LayoutParams(-1, -2))

        fun paintDial(focused: Boolean) { dial.background = rounded(if (focused) 0x24FFFFFF else 0x14FFFFFF, 18, if (focused) 2 else 0, Color.WHITE) }
        fun render(animate: Boolean) {
            val shown = label(current)
            val number = Regex("^-?\\d+").find(shown)?.value
            big.text = number ?: shown
            big.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (number != null) 46f else 32f)
            unit.text = if (number != null) shown.removePrefix(number).trim() else ""
            unit.visibility = if (unit.text.isNullOrBlank()) View.GONE else View.VISIBLE
            up.alpha = if (current < range.last) 1f else 0.25f; down.alpha = if (current > range.first) 1f else 0.25f
            dial.contentDescription = "$title: $shown"
            if (slider.progress != current - range.first) slider.progress = current - range.first
            if (animate) { big.animate().cancel(); big.scaleX = 1.12f; big.scaleY = 1.12f; big.animate().scaleX(1f).scaleY(1f).setDuration(140).start() }
        }
        fun set(next: Int, animate: Boolean = true) { if (next != current) { current = next; render(animate) } }
        fun step(by: Int) = set((current + by).coerceIn(range))
        dial.setOnFocusChangeListener { _, focused -> paintDial(focused) }
        dial.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            // Held down it speeds up; a single press always makes one step.
            val times = when { event.repeatCount > 24 -> 4; event.repeatCount > 8 -> 2; else -> 1 }
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> { set(quick(current, range, true, times)); true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { set(quick(current, range, false, times)); true }
                KeyEvent.KEYCODE_DPAD_UP -> { step(times); true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { step(-times); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { done(current); dialog.dismiss(); true }
                else -> false
            }
        }
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) { if (fromUser) set(snap(range.first + progress, range), animate = false) }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            // The knob ends up on the round number it stands for.
            override fun onStopTrackingTouch(bar: SeekBar) { bar.progress = current - range.first }
        })
        // Tapped: one. Held: keeps counting until let go.
        fun hold(view: View, by: Int) {
            view.setOnClickListener { step(by) }
            view.setOnLongClickListener {
                view.post(object : Runnable { override fun run() { if (view.isPressed && view.isAttachedToWindow) { step(by); view.postDelayed(this, 70) } } }); true
            }
        }
        hold(up, 1); hold(down, -1)

        val quick = quickStep(range)
        main.addView(text(when {
            !DeviceLayout.tv -> L10n.tr(R.string.t_tap_or_to_change, "Drag the slider, or tap − and +")
            quick > 1 -> L10n.tr(R.string.ns_keys_fine, "◀ ▶  by %1\$s      ▲ ▼  by 1      OK  save      Back  cancel", quick)
            else -> L10n.tr(R.string.t_change_ok_save_back_cancel, "◀ ▶  change      OK  save      Back  cancel")
        }, 12f, MUTED).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        // Touch screens get buttons; on TV, OK and Back do the same without leaving the number.
        if (touch) {
            val buttons = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            fun pill(label: String, filled: Boolean, action: () -> Unit) = text(label, 15f, if (filled) Color.BLACK else Color.WHITE, true).apply {
                gravity = Gravity.CENTER; isClickable = true; tag = if (filled) "save" else "cancel"
                background = if (filled) rounded(Color.WHITE, 24) else rounded(Color.TRANSPARENT, 24, 1, 0x66FFFFFF)
                setOnClickListener { action() }
            }
            buttons.addView(pill(L10n.tr(R.string.t_cancel, "Cancel"), false) { dialog.dismiss() }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(10) })
            buttons.addView(pill(L10n.tr(R.string.t_save, "Save"), true) { done(current); dialog.dismiss() }, LinearLayout.LayoutParams(0, dp(46), 1f))
            card.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        }

        val outer = FrameLayout(context).apply { setPadding(dp(16), dp(16), dp(16), dp(16)) }
        outer.addView(card, FrameLayout.LayoutParams(minOf(dp(440), context.resources.displayMetrics.widthPixels - dp(32)), -2, Gravity.CENTER))
        dialog.setContentView(outer)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.6f)
        }
        render(false); paintDial(false)
        dialog.show()
        dial.post { dial.requestFocus() }
        return dialog
    }
}
