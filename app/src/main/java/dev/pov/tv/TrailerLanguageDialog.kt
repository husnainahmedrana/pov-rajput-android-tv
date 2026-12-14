package dev.pov.tv

import android.app.AlertDialog
import android.content.Context
import android.content.DialogInterface
import android.widget.ListView

internal fun showTrailerLanguageDialog(context: Context, onChoose: (DialogInterface, String) -> Unit): AlertDialog {
    val choices = TrailerLanguage.CHOICES
    val selected = TrailerLanguage.get(context)
    val dialog = AlertDialog.Builder(context)
        .setTitle(R.string.t_trailer_language)
        .setSingleChoiceItems(choices.map { TrailerLanguage.label(context, it.code) }.toTypedArray(),
            choices.indexOfFirst { it.code == selected }) { picker, index ->
            onChoose(picker, choices[index].code)
        }
        .setNegativeButton(R.string.t_cancel, null)
        .show()
    if (DeviceLayout.tv) {
        dialog.listView.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            fitWholeLanguageRows(view as ListView)
        }
    }
    return dialog
}

// Size the viewport to whole choices. Every visible pixel keeps native hit testing.
internal fun fitWholeLanguageRows(list: ListView) {
    val first = list.getChildAt(0) ?: return
    val step = first.height + list.dividerHeight
    if (step <= 0 || list.count <= list.childCount && !list.canScrollVertically(1) && !list.canScrollVertically(-1)) return
    val available = list.height - list.listPaddingTop - list.listPaddingBottom + list.dividerHeight
    if (available < step) return
    val excess = available % step
    if (excess == 0) return
    val target = list.height - excess
    if (list.layoutParams.height != target) {
        list.layoutParams = list.layoutParams.apply { height = target }
    }
}
