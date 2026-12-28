package dev.pov.tv

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pov.tv.data.Reviews
import kotlin.math.roundToInt

/**
 * One review over the whole screen. On a TV its letters are as large as lets all of it show at once, in two columns when it
 * is long; only one too long even for that scrolls with ▲/▼. ◀/▶ (‹ › on a phone) goes to the review before or after it,
 * OK or Back closes it.
 */
internal class ReviewWindow(
    activity: Activity, private val title: String, private val reviews: List<Reviews.Review>, start: Int,
    /** Score, site and date of a review. */
    private val facts: (Reviews.Review) -> String,
    /** The review last read, once the window is gone. */
    private val closed: (Int) -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
    /** The text; [Fitted.scrolls] once it was too long for the screen. */
    val words = Fitted(activity)
    private var reading = start.coerceIn(reviews.indices)
    private val author: TextView; private val about: TextView; private val place: TextView
    private val before: TextView; private val after: TextView

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        fun line(value: String, size: Float, color: Int, bold: Boolean) = TextView(activity).apply {
            text = value; textSize = size; setTextColor(color); includeFontPadding = false; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
        val phone = DeviceLayout.phone
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF101114.toInt()); isClickable = true }
        val names = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        author = line("", 22f, Color.WHITE, true); about = line("", 14f, 0xFFB8C0CC.toInt(), false)
        names.addView(author)
        names.addView(about, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) })
        val head = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(names, LinearLayout.LayoutParams(0, -2, 1f))
        fun arrow(sign: String, by: Int) = line(sign, 26f, Color.WHITE, true).apply { gravity = Gravity.CENTER; if (phone) setOnClickListener { turn(by) } }
        before = arrow("\u2039", -1); after = arrow("\u203a", 1); place = line("", 14f, 0xFFB8C0CC.toInt(), false)
        if (reviews.size > 1) {
            head.addView(before, LinearLayout.LayoutParams(dp(if (phone) 40 else 28), dp(if (phone) 48 else 34)))
            head.addView(place, LinearLayout.LayoutParams(-2, -2))
            head.addView(after, LinearLayout.LayoutParams(dp(if (phone) 40 else 28), dp(if (phone) 48 else 34)))
        }
        if (phone) {
            root.fitsSystemWindows = true
            head.setPadding(dp(18), dp(10), dp(6), 0)
            head.addView(line("\u2715", 20f, Color.WHITE, true).apply {
                gravity = Gravity.CENTER; contentDescription = activity.getString(R.string.t_close); setOnClickListener { dialog.dismiss() }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            words.setPadding(dp(18), 0, dp(18), dp(12))
        } else root.setPadding(dp(56), dp(36), dp(56), dp(32))
        root.addView(head, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(if (phone) 14 else 20) })
        root.addView(words, LinearLayout.LayoutParams(-1, 0, 1f))
        dialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            setWindowAnimations(android.R.style.Animation_Toast)
        }
        dialog.setOnKeyListener { _, code, event ->
            val down = event.action == KeyEvent.ACTION_DOWN
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP -> { if (down) words.scroll(code == KeyEvent.KEYCODE_DPAD_DOWN); true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { if (down && event.repeatCount == 0) turn(if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { if (!down) dialog.dismiss(); true }
                else -> false
            }
        }
        dialog.setOnDismissListener { closed(reading) }
        read()
    }

    fun show() = dialog.show()

    /** Stops at the first and the last one. */
    private fun turn(by: Int) {
        if (reading + by !in reviews.indices) return
        reading += by; read()
        words.animate().cancel(); words.alpha = 0f; words.animate().alpha(1f).setDuration(140).start()
    }

    private fun read() {
        val review = reviews[reading]
        author.text = review.author
        about.text = listOf(title, facts(review)).filter(String::isNotBlank).joinToString("  \u00b7  ")
        place.text = "${reading + 1} / ${reviews.size}"
        before.alpha = if (reading > 0) 1f else 0.25f; after.alpha = if (reading < reviews.lastIndex) 1f else 0.25f
        words.read(review.text)
    }

    /** Shows a text whole in the room it gets. */
    class Fitted(context: Context) : LinearLayout(context) {
        private var value = ""
        var scrolls = false; private set
        private var fittedFor = 0 to 0
        private var page: ScrollView? = null
        private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val width = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight; val height = MeasureSpec.getSize(heightMeasureSpec) - paddingTop - paddingBottom
            if (width > 0 && height > 0 && fittedFor != width to height) { fittedFor = width to height; fit(width, height) }
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }

        fun read(text: String) { value = text; fittedFor = 0 to 0; removeAllViews(); page = null; requestLayout() }

        fun scroll(down: Boolean) { page?.let { it.smoothScrollBy(0, (if (down) 1 else -1) * it.height * 3 / 5) } }

        private fun words(text: CharSequence, size: Int) = TextView(context).apply {
            this.text = text; setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat()); setTextColor(0xFFEDEDED.toInt()); setLineSpacing(0f, SPACING); includeFontPadding = false
        }

        // The same value as LineBreaker's, which only Android 10 and later have.
        @android.annotation.SuppressLint("WrongConstant")
        private fun lines(text: CharSequence, size: Int, width: Int): StaticLayout =
            StaticLayout.Builder.obtain(text, 0, text.length, words("", size).paint, width).setLineSpacing(0f, SPACING).setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY).build()

        private fun fit(width: Int, height: Int) {
            removeAllViews(); page = null; scrolls = false
            if (DeviceLayout.tv) {
                // Lines longer than this are hard to follow from the sofa.
                val one = minOf(width, dp(760))
                for (size in 24 downTo 19) if (lines(value, size, one).height <= height) { addView(words(value, size), LayoutParams(one, -2)); return }
                val gap = dp(40); val half = (width - gap) / 2
                for (size in 19 downTo 14) {
                    val all = lines(value, size, half)
                    val last = (all.lineCount - 1 downTo 0).firstOrNull { all.getLineBottom(it) <= height } ?: continue
                    val rest = value.substring(all.getLineEnd(last)).trimStart()
                    if (rest.isNotEmpty() && lines(rest, size, half).height > height) continue
                    addView(words(value.substring(0, all.getLineEnd(last)).trimEnd(), size), LayoutParams(half, -2))
                    addView(words(rest, size), LayoutParams(half, -2).apply { leftMargin = gap })
                    return
                }
            }
            scrolls = true
            page = ScrollView(context).apply { isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(this@Fitted.dp(28)); isScrollbarFadingEnabled = false; isFocusable = false
                addView(words(value, if (DeviceLayout.phone) 16 else 18).apply { setPadding(0, 0, this@Fitted.dp(14), this@Fitted.dp(24)) }) }
            addView(page, LayoutParams(-1, -1))
        }

        private companion object { const val SPACING = 1.25f }
    }
}
