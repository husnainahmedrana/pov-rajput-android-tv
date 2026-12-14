package dev.pov.tv

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertSame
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class CatalogSidebarFocusTest {
    @Test fun moviesReturnToFirstPosterAfterDescendingInColumnFour() =
        roundTrip("movie", 4)

    @Test fun showsReturnToFirstPosterAfterDescendingInColumnTwo() =
        roundTrip("series", 2)

    @Test fun showsReturnToSameOccurrenceAfterDescendingInColumnFive() =
        roundTrip("series", 5, duplicateFirst = true)

    private fun roundTrip(destination: String, column: Int, duplicateFirst: Boolean = false) {
        assumeTrue(DeviceLayout.tv)
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "destination", destination)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
        controller.visible()
        val body = ReflectionHelpers.getField<LinearLayout>(activity, "body")
        val root = ReflectionHelpers.getField<ViewGroup>(activity, "shellRoot")
        val looper = shadowOf(Looper.getMainLooper())

        fun row(index: Int) = LinearLayout(activity).apply {
            tag = "media-grid-row"
            repeat(5) { col ->
                addView(View(activity).apply {
                    isFocusableInTouchMode = true
                    val id = if (duplicateFirst && col == 0) "same" else "$index-$col"
                    tag = "media:$destination:$id"
                }, LinearLayout.LayoutParams(120, 120))
            }
            body.addView(this)
        }
        fun layout() {
            root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 960, 540)
            looper.idle()
        }
        fun press(code: Int) {
            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }

        val upper = row(0)
        val lower = row(1)
        layout()
        assertTrue(upper.getChildAt(column - 1).requestFocus())
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertSame(lower.getChildAt(column - 1), body.findFocus())

        // Native horizontal focus changes do not pass through TvFocusController.move().
        for (col in column - 2 downTo 0) assertTrue(lower.getChildAt(col).requestFocus())
        val leftmost = lower.getChildAt(0)
        assertSame(leftmost, body.findFocus())
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        layout()
        assertTrue(checkNotNull(root.findViewWithTag<View>("nav:$destination")).hasFocus())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertSame(leftmost, body.findFocus())
    }
}
