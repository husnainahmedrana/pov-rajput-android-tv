package dev.pov.tv

import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.view.KeyEvent

/** The TV catalog filter has to accept Down, OK even before the list's first layout. */
internal class CatalogFilterMenu {
    private var active: AlertDialog? = null

    fun key(event: KeyEvent): Boolean {
        val dialog = active?.takeIf { it.isShowing } ?: return false
        return dialog.dispatchKeyEvent(event)
    }

    fun show(context: Context, title: Int, options: List<Pair<String, () -> Unit>>) {
        val dialog = AlertDialog.Builder(context).setTitle(title)
            .setItems(options.map { it.first }.toTypedArray()) { _, index -> options[index].second() }
            .setNegativeButton(R.string.t_cancel, null).create()
        if (DeviceLayout.tv) {
            active = dialog
            dialog.setOnDismissListener { if (active === dialog) active = null }
            // Keep one cursor across the activity/dialog handoff. ListView may still
            // report the old selection until its next layout. Cancel follows the list.
            var cursor = 0
            var pressed: Int? = null
            dialog.setOnKeyListener { _, code, event ->
                when (code) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            pressed = null
                            val step = if (code == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                            cursor = (cursor + step).coerceIn(0, options.size)
                            if (cursor == options.size) {
                                dialog.getButton(DialogInterface.BUTTON_NEGATIVE).requestFocus()
                            } else {
                                dialog.listView.requestFocus()
                                dialog.listView.setSelection(cursor)
                            }
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) pressed = code
                        if (event.action == KeyEvent.ACTION_UP && pressed == code) {
                            pressed = null
                            if (!event.isCanceled) {
                                dialog.dismiss()
                                options.getOrNull(cursor)?.second?.invoke()
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        dialog.show()
    }
}
