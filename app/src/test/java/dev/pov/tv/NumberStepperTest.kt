package dev.pov.tv

import android.app.Activity
import android.app.Dialog
import android.graphics.Rect
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NumberStepperTest {
    private var saved = -1
    private fun open(value: Int, range: IntRange = 1..500): Dialog {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        return NumberStepper.show(activity, "Highest bitrate", "Auto-play picks links up to this bitrate. ".repeat(3), value, range, { "$it Mbps" }) { saved = it }
            .also { Shadows.shadowOf(Looper.getMainLooper()).idle() }
    }
    private fun all(view: View): List<View> = listOf(view) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { all(group.getChildAt(it)) } } ?: emptyList())
    private fun views(dialog: Dialog) = all(dialog.window!!.decorView)

    @Test fun stepsLandOnRoundNumbersAndBothEnds() {
        val range = 1..500
        assertEquals(30, NumberStepper.quick(25, range, true)); assertEquals(20, NumberStepper.quick(25, range, false))
        assertEquals(30, NumberStepper.quick(27, range, true)); assertEquals(25, NumberStepper.quick(27, range, false))
        assertEquals(1, NumberStepper.quick(5, range, false)); assertEquals(5, NumberStepper.quick(1, range, true))
        assertEquals(500, NumberStepper.quick(498, range, true, 4))
        assertEquals(1, NumberStepper.snap(1, range)); assertEquals(65, NumberStepper.snap(66, range)); assertEquals(500, NumberStepper.snap(500, range))
        assertEquals(8, NumberStepper.quick(7, 0..60, true))
    }

    @Test @Config(sdk = [28], qualifiers = "w960dp-h540dp-land-television-notouch-dpad") fun remoteMovesQuicklyAndFinelyAndOkSaves() {
        val dialog = open(25)
        fun press(code: Int) = dialog.window!!.decorView.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }; press(KeyEvent.KEYCODE_DPAD_UP); press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(41, saved)
    }

    @Test @Config(sdk = [28], qualifiers = "w800dp-h300dp-land-finger") fun buttonsStayOnAShortTouchScreen() {
        val dialog = open(25)
        val decor = dialog.window!!.decorView
        val screen = decor.resources.displayMetrics
        decor.measure(View.MeasureSpec.makeMeasureSpec(screen.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(screen.heightPixels, View.MeasureSpec.AT_MOST))
        decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
        val save = views(dialog).firstOrNull { it.tag == "save" }
        assertNotNull(save)
        val spot = Rect(0, 0, save!!.width, save.height); (decor as ViewGroup).offsetDescendantRectToMyCoords(save, spot)
        assertTrue("$spot in ${decor.height} of ${screen.heightPixels}", spot.height() > 0 && spot.bottom <= decor.height && decor.height <= screen.heightPixels)
        assertTrue(views(dialog).any { it is SeekBar && it.isEnabled })
        save.performClick(); assertEquals(25, saved)
    }
}
