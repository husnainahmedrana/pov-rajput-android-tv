package dev.pov.tv

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import java.io.File

/** The title, the text box and the buttons of a key box start and end on the same lines. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DialogAlignTest {
    private fun left(view: View) = IntArray(2).also(view::getLocationInWindow)[0]
    private fun texts(view: View): List<View> = if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else listOf(view)

    private var checked = 0
    private fun check(name: String) {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get().apply { setTheme(R.style.AppTheme) }
        var asked = 0
        ApiKeyDialog(activity, "AllDebrid", { it.run() }, { _, _ -> }, {}, phone = { dialog, _, _ ->
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).apply { text = "Use phone"; visibility = View.VISIBLE; setOnClickListener { asked++ } }
        }).show()
        shadowOf(Looper.getMainLooper()).idle()
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        val root = dialog.window!!.decorView
        File("build/dialog-$name.png").outputStream().use { out ->
            Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888).also { root.draw(Canvas(it)) }.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        val title = root.findViewById<View>(root.resources.getIdentifier("alertTitle", "id", "android"))
        val field = texts(root).filterIsInstance<TvEditText>().single()
        val buttons = listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL).map(dialog::getButton)
        assertTrue("the box is selected first", field.isFocused)
        var around = field.parent
        while (around is View) { if (around is android.widget.ScrollView) assertFalse("an unseen stop for the remote", around.isFocusable); around = around.parent }
        // As the TV does it: the selection starts on the area around the buttons.
        val panel = root.findViewById<ViewGroup>(root.resources.getIdentifier("buttonPanel", "id", "android"))
        panel.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        panel.isFocusableInTouchMode = true; panel.requestFocus(); assertTrue(panel.isFocused)
        panel.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (!root.isInTouchMode) { DialogFit.selectSomethingSeen(root); assertTrue("moved to the box", field.isFocused); checked++ }
        assertEquals("box", left(title), left(field))
        assertEquals("first button", left(title), buttons.minOf(::left))
        assertEquals("last button", left(field) + field.width, buttons.maxOf { left(it) + it.width })
        assertEquals("one row", 1, buttons.map { IntArray(2).also(it::getLocationInWindow)[1] }.distinct().size)
        buttons[2].performClick(); assertEquals(1, asked); assertTrue(dialog.isShowing)
        dialog.dismiss()
    }

    @Test @Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi") fun onTheTv() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        check("tv"); assertEquals(1, checked)
    }
    @Test @Config(sdk = [34], qualifiers = "w411dp-h891dp-port-xhdpi") fun onAPhone() = check("phone")
}
