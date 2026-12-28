package dev.pov.tv

import android.app.Activity
import android.app.AlertDialog
import android.content.DialogInterface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Keeps validation and storage feedback beside the key until the account is connected. */
internal class ApiKeyDialog(
    private val activity: Activity,
    private val service: String,
    private val executor: Executor,
    private val save: (String, () -> Boolean) -> Unit,
    private val onConnected: () -> Unit,
    /** TV: adds "Use phone" to the open box, for a key typed or pasted on the phone. */
    private val phone: (AlertDialog, TvEditText, TextView) -> Unit = { _, _, _ -> }
) {
    private val handler = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    private var dialog: AlertDialog? = null

    fun show() {
        if (dialog != null || activity.isFinishing || activity.isDestroyed) return
        val input = TvEditText(activity).apply {
            hint = L10n.tr(R.string.t_paste_your_x_api_key, "Paste your %1\$s API key", service)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSaveEnabled = false
        }
        val status = TextView(activity).apply {
            textSize = 14f
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (24 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset / 3, inset, inset / 3)
            addView(input, LinearLayout.LayoutParams(-1, -2))
            addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = inset / 3 })
        }
        val window = PovAlertBuilder(activity).setTitle(L10n.tr(R.string.t_x_api_key, "%1\$s API key", service))
            .setView(ScrollView(activity).apply { addView(content) })
            .setPositiveButton(L10n.tr(R.string.t_save, "Save"), null).setNegativeButton(L10n.tr(R.string.t_cancel, "Cancel"), null).create()
        dialog = window
        var busy = false
        fun cancelled() = !active.get() || activity.isFinishing || activity.isDestroyed
        window.setCanceledOnTouchOutside(false)
        window.setOnDismissListener { active.set(false); input.setText("") }
        active.set(true)
        window.show()
        window.submitOnEnter(input)
        phone(window, input, status)
        val positive = window.getButton(DialogInterface.BUTTON_POSITIVE)
        fun failed(error: Exception) {
            if (cancelled()) return
            busy = false
            input.isEnabled = true
            positive.isEnabled = true
            status.text = uiErrorMessage(error)
            status.visibility = View.VISIBLE
            positive.requestFocus()
        }
        // A Builder button listener dismisses immediately, before the worker can report failure.
        positive.setOnClickListener {
            if (busy || cancelled()) return@setOnClickListener
            val key = input.text.toString().trim()
            if (key.isBlank()) {
                input.error = L10n.tr(R.string.t_enter_your_x_api_key, "Enter your %1\$s API key", service)
                input.requestFocus()
                return@setOnClickListener
            }
            input.error = null
            busy = true
            input.isEnabled = false
            positive.isEnabled = false
            status.text = L10n.tr(R.string.t_checking_your_x_account, "Checking your %1\$s account…", service)
            status.visibility = View.VISIBLE
            try {
                executor.execute {
                    if (cancelled()) return@execute
                    try {
                        save(key, ::cancelled)
                        handler.post {
                            if (!cancelled()) {
                                window.dismiss()
                                onConnected()
                            }
                        }
                    } catch (error: Exception) {
                        handler.post { failed(error) }
                    }
                }
            } catch (error: RuntimeException) { failed(error) }
        }
    }

    fun dismiss() { active.set(false); dialog?.dismiss() }
}
