package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

/**
 * Settings → Home rows: moving a row to the first or last place rebuilds the page and restores focus to the
 * Up/Down button that was pressed. At the boundary that button is disabled, so focus must land on another
 * control of the same row instead of being lost.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HomeRowBoundaryFocusTest {
    private val rowId = "latest:series"

    @Test fun `moving up to the first place keeps focus on the same row`() {
        exercise(pressedTag = "row-up:$rowId", upEnabled = false, downEnabled = true, expected = "row-down:$rowId")
    }

    @Test fun `moving down to the last place keeps focus on the same row`() {
        exercise(pressedTag = "row-down:$rowId", upEnabled = true, downEnabled = false, expected = "row-up:$rowId")
    }

    @Test fun `a single row keeps focus on its on-off control`() {
        exercise(pressedTag = "row-up:$rowId", upEnabled = false, downEnabled = false, expected = "row-on:$rowId")
    }

    @Test fun `an enabled pressed control keeps focus as before`() {
        exercise(pressedTag = "row-up:$rowId", upEnabled = true, downEnabled = true, expected = "row-up:$rowId")
    }

    private fun exercise(pressedTag: String, upEnabled: Boolean, downEnabled: Boolean, expected: String) {
        assumeTrue(DeviceLayout.tv)
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(body) }
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "body", body)
        ReflectionHelpers.setField(activity, "scroller", scroll)
        ReflectionHelpers.setField(activity, "focusController", TvFocusController(body, scroll))
        activity.setContentView(scroll)
        try {
            // The window already has focus, as on screen, before the row is pressed and the page rebuilds.
            controller.visible()
            shadowOf(Looper.getMainLooper()).idle()
            layout(activity)

            // The row as first shown, with the pressed button focused.
            val shown = rowLine(activity, body, upEnabled = true, downEnabled = true)
            layout(activity)
            val pressed = checkNotNull(shown.findViewWithTag<View>(pressedTag)) { "Missing $pressedTag" }
            assertTrue("Pressed button takes focus", pressed.requestFocus())

            // The press moves the row and rebuilds the page: the old line (and its focus) is gone, and at the
            // boundary the pressed button now comes back disabled.
            body.removeAllViews()
            assertNull("Rebuilding the page drops the old focus", body.findFocus())
            rowLine(activity, body, upEnabled = upEnabled, downEnabled = downEnabled)
            layout(activity)

            keepPlace(activity, pressedTag)
            shadowOf(Looper.getMainLooper()).idle()
            layout(activity)
            shadowOf(Looper.getMainLooper()).idle()
            layout(activity)

            val focused: View? = body.findFocus()
            assertNotNull("A control must have focus after the page rebuilds", focused)
            assertEquals(expected, focused!!.tag.toString())
        } finally {
            activity.finish()
        }
    }

    /** The same controls homeRowsPage puts on one line: title, Up, Down and On/Off. */
    private fun rowLine(activity: MainActivity, body: ViewGroup, upEnabled: Boolean, downEnabled: Boolean): ViewGroup {
        val line = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        line.addView(TextView(activity).apply { text = "Latest Releases" })
        fun arrow(tag: String, enabled: Boolean) = TextView(activity).apply {
            this.tag = tag; text = tag.substringBefore(':')
            isFocusable = enabled; isEnabled = enabled; isClickable = true
        }
        line.addView(arrow("row-up:$rowId", upEnabled))
        line.addView(arrow("row-down:$rowId", downEnabled))
        line.addView(arrow("row-on:$rowId", true))
        body.addView(line)
        return line
    }

    private fun keepPlace(activity: MainActivity, tag: String) {
        val generation = ReflectionHelpers.getField<Int>(activity, "generation")
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "keepPlace",
            from(Int::class.javaPrimitiveType, generation),
            from(String::class.java, tag),
            from(Int::class.javaPrimitiveType, 0))
    }

    private fun layout(activity: MainActivity) {
        val root = activity.window.decorView
        val metrics = activity.resources.displayMetrics
        root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }
}
