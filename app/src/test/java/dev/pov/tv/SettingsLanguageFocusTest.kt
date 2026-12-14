package dev.pov.tv

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.pov.tv.data.SecureStore
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsLanguageFocusTest {
    private fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun firstUpFromEnglishReachesAutomaticInAudio() = checkPicker("audioLanguage", 1, false, false)

    @Test fun firstUpFromEnglishReachesForcedOnlyInSubtitles() = checkPicker("subtitleLanguage", 3, false)

    @Test fun secondAudioKeepsNoneCheckedWhileScrolling() = checkPicker("audioLanguage", 0, false, true)

    @Test fun expandedSubtitleListKeepsWholeRowsAroundEnglish() =
        checkPicker("subtitleLanguage", SubtitlePreferences.LANGUAGES.indexOfFirst { it.first == "en" }, true)

    private fun checkPicker(method: String, checked: Int, vararg flags: Boolean) {
        assumeTrue(DeviceLayout.tv)
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        activity.setContentView(FrameLayout(activity))
        controller.visible()
        val types = Array(flags.size) { Boolean::class.javaPrimitiveType!! }
        MainActivity::class.java.getDeclaredMethod(method, *types).apply { isAccessible = true }
            .invoke(activity, *flags.toTypedArray())
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        try {
            idle()
            val list = dialog.listView
            assertEquals(checked, list.checkedItemPosition)
            val row = list.adapter.getView(0, null, list)
            row.measure(exact(600), View.MeasureSpec.UNSPECIFIED)
            val twoRows = list.listPaddingTop + list.listPaddingBottom + 2 * row.measuredHeight + list.dividerHeight
            fun layout(height: Int) {
                list.forceLayout()
                list.measure(exact(600), exact(height))
                list.layout(0, 0, 600, height)
            }
            fun assertRows(position: Int) {
                val bounds = (0 until list.childCount).joinToString { index ->
                    val child = list.getChildAt(index)
                    "${list.getPositionForView(child)}=[${child.top},${child.bottom})"
                }
                val offset = list.selectedView?.let { it.top - list.listPaddingTop }
                val details = "selected=${list.selectedItemPosition} checked=${list.checkedItemPosition} " +
                    "viewport=[${list.listPaddingTop},${list.height - list.listPaddingBottom}) divider=${list.dividerHeight} " +
                    "offset=$offset fade=${list.verticalFadingEdgeLength} rows=$bounds"
                assertEquals(details, position, list.selectedItemPosition)
                assertEquals(details, checked, list.checkedItemPosition)
                val bottom = list.height - list.listPaddingBottom
                val visible = (0 until list.childCount).map { list.getChildAt(it) }
                    .filter { it.bottom > list.listPaddingTop && it.top < bottom }
                assertFalse(details, list.isVerticalFadingEdgeEnabled)
                assertTrue(details, offset == 0 || offset == row.measuredHeight + list.dividerHeight)
                assertEquals(details, 2, visible.size)
                assertTrue(details, visible.all { it.top >= list.listPaddingTop && it.bottom <= bottom && it.alpha == 1f })
                assertTrue(details, visible.any { list.getPositionForView(it) == position })
            }
            assertTrue(list.requestFocus())
            list.setSelectionFromTop(checked, 0)
            layout(twoRows + row.measuredHeight / 2)
            assertEquals(twoRows, list.layoutParams.height)
            layout(twoRows)
            assertRows(checked)
            fun move(key: Int, position: Int) {
                assertTrue(list.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
                list.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
                layout(twoRows)
                assertRows(position)
            }
            if (checked > 0) {
                move(KeyEvent.KEYCODE_DPAD_UP, checked - 1)
                // Also exercise the reported first Up with the preceding choice fully offscreen.
                list.setSelectionFromTop(checked, 0)
                layout(twoRows)
                assertRows(checked)
                assertEquals(list.listPaddingTop, list.selectedView.top)
                move(KeyEvent.KEYCODE_DPAD_UP, checked - 1)
            }
            for (position in list.selectedItemPosition + 1 until list.count) move(KeyEvent.KEYCODE_DPAD_DOWN, position)
            move(KeyEvent.KEYCODE_DPAD_UP, list.count - 2)
            assertTrue(dialog.isShowing)
        } finally {
            dialog.dismiss()
            activity.finish()
        }
    }

    @Test fun subtitleStyleOpensWithFocusRingOnAppDefault() {
        assumeTrue(DeviceLayout.tv)
        // Attach the page without starting Home. Keep focus outside it until the page asks for focus.
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(body, FrameLayout.LayoutParams(-1, -2)) }
        val previous = View(activity).apply { isFocusableInTouchMode = true }
        activity.setContentView(FrameLayout(activity).apply { addView(previous, 1, 1); addView(scroll) })
        controller.visible()
        fun set(name: String, value: Any) {
            MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        }
        set("body", body)
        set("scroller", scroll)
        set("focusController", TvFocusController(body, scroll))
        set("publicPreview", true)
        set("store", SecureStore(activity))
        set("heroBackdrop", FrameLayout(activity).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) })
        set("backdropArt", ImageView(activity))
        assertTrue(previous.requestFocus())
        MainActivity::class.java.getDeclaredMethod("subtitleStylePage").apply { isAccessible = true }.invoke(activity)
        scroll.measure(exact(960), exact(540))
        scroll.layout(0, 0, 960, 540)
        idle()
        val focused = body.findFocus() ?: error("No initial subtitle style focus")
        assertEquals("tile:preset:default", focused.tag)
        assertTrue(focused.foreground is FocusRingDrawable)
        activity.finish()
    }
}
