package dev.pov.tv

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.widget.Button

/**
 * A player row action (Audio & Subtitles, Speed, Screen, Streams, Info, Episodes). On TV it shows only its icon until it
 * has focus, then its label too, so the row fits on screen in every language (Netflix / Google TV style). The phone
 * keeps its labels. The label is always the spoken description.
 */
internal class PlayerActionButton @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = android.R.attr.buttonStyle
) : Button(context, attrs, defStyleAttr) {
    // Set while the superclass constructor runs (its setText), so no initializers here: they would run afterwards.
    private var label: CharSequence? = null
    private var gap = 0
    private var ready = false

    init {
        label = super.getText()
        gap = compoundDrawablePadding
        ready = true
        show()
    }

    override fun setText(text: CharSequence?, type: BufferType?) {
        if (!ready) { super.setText(text, type); return }
        label = text
        show()
    }

    override fun onFocusChanged(focused: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(focused, direction, previouslyFocusedRect)
        show()
    }

    /** The full label, whether or not it is shown right now. */
    val fullLabel: CharSequence get() = label ?: ""

    /**
     * Phone only: a short value shown beside the icon in place of the label (Speed "1.5×" when not at normal speed);
     * null shows the icon alone.
     */
    var phoneText: CharSequence? = null
        set(value) { field = value; if (ready) show() }

    private fun show() {
        // TV: the icon alone, the label beside it on the focused button. Phone: icons only (the row has little room);
        // a long press shows the label as a tooltip.
        val text = if (DeviceLayout.tv) label.takeIf { isFocused || label.isNullOrEmpty() } else phoneText ?: label.takeIf { compoundDrawablesRelative[0] == null }
        super.setText(text ?: "", BufferType.NORMAL)
        compoundDrawablePadding = if (text.isNullOrEmpty()) 0 else gap
        contentDescription = label
        if (!DeviceLayout.tv) tooltipText = label
    }
}
