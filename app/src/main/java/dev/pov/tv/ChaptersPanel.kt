package dev.pov.tv

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The video's chapters over the whole screen, four to a row (three on a phone): a picture of each, its name and start,
 * the one playing marked. Without seek previews, a plain list on the right side. The video plays on behind it. Only the cards on screen hold a picture.
 */
internal class ChaptersPanel(
    private val activity: Activity, title: String, private val chapters: List<VideoChapter>, private val accent: Int,
    /** False: no previews for this video, so the cards are only text. */
    private val pictures: Boolean,
    /** The chapters on screen, first to last: their pictures are wanted ([refresh] when one is there). */
    private val wanted: (List<Int>) -> Unit,
    private val picture: (Int) -> Bitmap?,
    private val picked: (VideoChapter) -> Unit
) {
    private class Card(val view: View, val image: ImageView?, val number: View?, val name: TextView, val time: TextView)

    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private val columns = if (!pictures) 1 else if (DeviceLayout.phone) 3 else 4
    private var playing = -1
    private val cards = ArrayList<Card>()
    private val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false; clipToPadding = false; setPadding(0, dp(4), 0, dp(16)) }
    val dialog = Dialog(activity)

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; isClickable = true
            if (!pictures) background = GradientDrawable().apply { setColor(0xF2101216.toInt()); cornerRadius = dp(14).toFloat() }
            if (pictures) setPadding(dp(32), dp(22), dp(32), 0) else setPadding(dp(16), dp(16), dp(16), 0)
        }
        panel.addView(text(activity.getString(R.string.ch_chapters).uppercase(), 11f, MUTED, true).apply { letterSpacing = 0.08f; setPadding(dp(6), 0, dp(6), 0) })
        panel.addView(text(title, 18f, Color.WHITE, true).apply { setPadding(dp(6), dp(4), dp(6), dp(10)) })
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        chapters.indices.chunked(columns).forEach { few ->
            val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            repeat(columns) { column ->
                val view = few.getOrNull(column)?.let { index -> card(index).also { cards += it }.view } ?: View(activity)
                row.addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply { if (column > 0) marginStart = dp(6) })
            }
            rows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
        scroll.addView(rows)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val metrics = activity.resources.displayMetrics
        val frame = FrameLayout(activity).apply { setBackgroundColor(if (pictures) 0xE6000000.toInt() else 0x99000000.toInt()); setOnClickListener { dialog.dismiss() } }
        val width = maxOf((metrics.widthPixels * 0.5f).toInt(), minOf(dp(420), metrics.widthPixels - dp(16)))
        frame.addView(panel, if (pictures) FrameLayout.LayoutParams(-1, -1)
            else FrameLayout.LayoutParams(width, -1, Gravity.END).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) })
        dialog.setContentView(frame)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setWindowAnimations(android.R.style.Animation_Toast)
        }
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> refresh() }
        dialog.setOnShowListener {
            @Suppress("DEPRECATION")
            dialog.window?.decorView?.systemUiVisibility = activity.window.decorView.systemUiVisibility
            val at = cards[playing.coerceAtLeast(0)].view
            at.requestFocus()
            scroll.post {
                // The one playing starts near the top, with the row before it showing.
                (at.parent as? View)?.let { row -> scroll.scrollTo(0, (row.top - row.height / 2).coerceAtLeast(0)) }
                refresh()
            }
        }
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean) = TextView(activity).apply {
        text = value; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, size); includeFontPadding = false
        typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END
    }

    private fun card(index: Int): Card {
        val view = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(5), dp(5), dp(5), dp(8))
            isFocusable = true; isFocusableInTouchMode = DeviceLayout.tv; isClickable = true
            setOnFocusChangeListener { focused, on ->
                paint(index)
                // The last row stops short of the screen's edge.
                if (on && index / columns == (chapters.size - 1) / columns) scroll.post { if (focused.isFocused) scroll.smoothScrollTo(0, scroll.getChildAt(0)?.height ?: 0) }
            }
            setOnClickListener { dialog.dismiss(); picked(chapters[index]) }
        }
        val image = if (!pictures) null else object : ImageView(activity) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val w = MeasureSpec.getSize(widthMeasureSpec); setMeasuredDimension(w, w * 9 / 16)
            }
        }.apply {
            scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF1E2229.toInt()); clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() { override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(7).toFloat()) }
        }
        // The number stands in until the picture is there.
        val number = image?.let { text("${index + 1}", 26f, 0x40FFFFFF, true) }
        if (image != null) view.addView(FrameLayout(activity).apply {
            addView(image, FrameLayout.LayoutParams(-1, -2)); addView(number, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }, LinearLayout.LayoutParams(-1, -2))
        val name = text(label(activity, chapters, index), 14f, Color.WHITE, false)
        val time = text("", 12f, MUTED, false)
        view.addView(name, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(4), dp(8), dp(4), 0) })
        view.addView(time, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(4), dp(4), dp(4), 0) })
        return Card(view, image, number, name, time)
    }

    private fun paint(index: Int) {
        val card = cards.getOrNull(index) ?: return
        card.view.background = GradientDrawable().apply {
            cornerRadius = dp(11).toFloat()
            setColor(if (card.view.isFocused || index == playing) 0x26FFFFFF else Color.TRANSPARENT)
            if (card.view.isFocused) setStroke(dp(2), accent)
        }
        val at = DpadSeekPreview.time(chapters[index].startMs)
        val time = if (index == playing) "${activity.getString(R.string.ch_playing)} · $at" else at
        if (card.time.text.toString() != time) card.time.text = time
        card.time.setTextColor(if (index == playing) Color.WHITE else MUTED)
    }

    /** Marks the chapter playing now. */
    fun playing(index: Int) {
        if (index == playing) return
        val before = playing; playing = index
        if (before == -1) cards.indices.forEach(::paint) else { paint(before); paint(index) }
    }

    /** Shows the pictures there are for the cards on screen, and asks for the rest. */
    fun refresh() {
        if (!pictures || !dialog.isShowing || scroll.height == 0) return
        val box = Rect()
        val shown = cards.indices.filter { cards[it].view.getLocalVisibleRect(box) }
        cards.forEachIndexed { index, card ->
            val image = card.image ?: return@forEachIndexed
            if (index !in shown) { if (image.drawable != null) image.setImageDrawable(null) }
            else if (image.drawable == null) picture(index)?.let(image::setImageBitmap)
            card.number?.visibility = if (image.drawable == null) View.VISIBLE else View.GONE
        }
        wanted(shown.filter { cards[it].image?.drawable == null })
    }

    companion object {
        private const val MUTED = 0xFFB8C0CC.toInt()
        fun label(context: android.content.Context, chapters: List<VideoChapter>, index: Int): String =
            chapters[index].name ?: context.getString(R.string.ch_chapter_x, index + 1)
    }
}
