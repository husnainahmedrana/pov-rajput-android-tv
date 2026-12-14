package dev.pov.tv

import android.app.AlertDialog
import android.view.KeyEvent

/** Audio and subtitle choices use the platform's single-line, equal-height radio rows. */
internal fun AlertDialog.configureLanguagePicker() {
    if (!DeviceLayout.tv) return
    val list = listView
    list.isVerticalFadingEdgeEnabled = false
    list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        fitWholeLanguageRows(list)
        // A resize can leave ListView's selection between slots even with fading edges off.
        // Align to the nearest whole row without changing which language has focus.
        val selected = list.selectedView ?: return@addOnLayoutChangeListener
        val step = selected.height + list.dividerHeight
        val available = list.height - list.listPaddingTop - list.listPaddingBottom + list.dividerHeight
        if (step <= 0 || available < step || available % step != 0) return@addOnLayoutChangeListener
        val offset = selected.top - list.listPaddingTop
        val slot = ((offset + step / 2) / step).coerceIn(0, available / step - 1)
        val delta = offset - slot * step
        if (delta != 0) list.scrollListBy(delta)
    }

    // The checked item can open flush against the top. Native arrow scrolling can spend
    // the first Up revealing a sliver of the preceding row without selecting it.
    list.setOnKeyListener { _, key, event ->
        if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
        val direction = when (key) {
            KeyEvent.KEYCODE_DPAD_UP -> -1
            KeyEvent.KEYCODE_DPAD_DOWN -> 1
            else -> return@setOnKeyListener false
        }
        val current = list.selectedItemPosition
        val next = current + direction
        // Keep normal focus transfer to Cancel and normal activation of the checked item.
        if (current < 0 || next !in 0 until list.count) return@setOnKeyListener false
        val row = list.getChildAt(0) ?: return@setOnKeyListener false
        val step = row.height + list.dividerHeight
        val available = list.height - list.listPaddingTop - list.listPaddingBottom + list.dividerHeight
        if (step <= 0 || available < step) return@setOnKeyListener false
        val slot = (next - list.firstVisiblePosition).coerceIn(0, available / step - 1)
        list.setSelectionFromTop(next, slot * step)
        true
    }
}
