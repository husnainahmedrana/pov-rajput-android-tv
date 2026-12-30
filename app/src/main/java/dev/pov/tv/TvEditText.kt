package dev.pov.tv

import android.content.Context
import android.app.AlertDialog
import android.content.DialogInterface
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** A text field whose Back press closes the TV keyboard and hands focus to the dialog's actions. */
internal class TvEditText(context: Context, private val openKeyboardOnCenter: Boolean = false) : EditText(context) {
    var onBack: (() -> Unit)? = null

    private var keyboardPressDownTime: Long? = null

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (openKeyboardOnCenter && keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val keyboardVisible = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
                keyboardPressDownTime = if (keyboardVisible) null else event.downTime
            }
            if (keyboardPressDownTime == event.downTime) {
                // Keep the whole opening press away from the IME, including the release.
                if (event.action == KeyEvent.ACTION_UP) {
                    keyboardPressDownTime = null
                    if (!event.isCanceled) {
                        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this, 0)
                    }
                }
                return true
            }
        }
        val handler = onBack
        // Phones keep the standard Back: close the keyboard, then the search or dialog.
        if (keyCode == KeyEvent.KEYCODE_BACK && handler != null && DeviceLayout.tv) {
            if (event.action == KeyEvent.ACTION_UP) handler()
            return true
        }
        return super.onKeyPreIme(keyCode, event)
    }
}

/** Enter submits the last field; Back closes the TV keyboard and focuses the main action. */
internal fun AlertDialog.submitOnEnter(vararg fields: TvEditText): AlertDialog {
    val positive = getButton(DialogInterface.BUTTON_POSITIVE)
    fields.forEachIndexed { index, field ->
        val last = index == fields.lastIndex
        field.imeOptions = if (last) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
        fun hideKeyboard() = (field.context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(field.windowToken, 0)
        fun advance(): Boolean {
            hideKeyboard()
            // Done with nothing typed only leaves the keyboard: saving nothing closed the box before "Use phone" could be picked.
            if (last) positive?.let { it.requestFocus(); if (it.isEnabled && field.text.isNotBlank()) it.performClick() } else fields[index + 1].requestFocus()
            return true
        }
        field.setOnEditorActionListener { _, action, event ->
            when {
                action != EditorInfo.IME_NULL -> advance()
                event?.keyCode in setOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER) -> { if (event?.action == KeyEvent.ACTION_UP) advance(); true }
                else -> false
            }
        }
        field.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_ENTER || key == KeyEvent.KEYCODE_NUMPAD_ENTER) { if (event.action == KeyEvent.ACTION_UP) advance(); true } else false
        }
        field.onBack = { hideKeyboard(); positive?.requestFocus() }
    }
    return this
}
