package dev.pov.tv

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.ListView
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrailerLanguageDialogTest {
    @Test fun `TV picker fits whole choices and keeps selection usable after scrolling`() {
        assumeTrue(DeviceLayout.tv)
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.AppTheme)
        var picked: String? = null
        val dialog = showTrailerLanguageDialog(activity) { picker, code ->
            picked = code
            picker.dismiss()
        }
        try {
            shadowOf(Looper.getMainLooper()).idle()
            val list = dialog.listView
            assertEquals(0, list.checkedItemPosition)
            val width = 600
            val row = list.adapter.getView(0, null, list)
            row.measure(exact(width), View.MeasureSpec.UNSPECIFIED)
            val rowHeight = row.measuredHeight
            val height = list.listPaddingTop + list.listPaddingBottom + 2 * rowHeight + rowHeight / 2

            list.setSelectionFromTop(0, 0)
            list.layoutAt(width, height)
            val fitted = list.layoutParams.height
            assertEquals(height - rowHeight / 2 + list.dividerHeight, fitted)
            list.layoutAt(width, fitted)
            val visible = (0 until list.childCount).map { list.getChildAt(it) }.filter {
                it.bottom > list.listPaddingTop && it.top < fitted - list.listPaddingBottom
            }
            assertEquals(visible.map { it.top to it.bottom }.toString(), 2, visible.size)
            assertTrue(visible.all { it.top >= list.listPaddingTop && it.bottom <= fitted - list.listPaddingBottom })
            assertEquals(fitted - list.listPaddingBottom, list.getChildAt(1).bottom)
            list.setSelectionFromTop(1, 0)
            list.forceLayout()
            list.layoutAt(width, fitted)
            val revealed = list.getChildAt(2 - list.firstVisiblePosition)
            assertEquals(2, list.getPositionForView(revealed))
            assertTrue(revealed.top >= list.listPaddingTop && revealed.bottom <= fitted - list.listPaddingBottom)
            assertEquals(1f, revealed.alpha, 0f)
            assertEquals(0, list.checkedItemPosition)

            list.performItemClick(revealed, 2, list.adapter.getItemId(2))
            assertEquals("es-MX", picked)
            assertFalse(dialog.isShowing)
        } finally {
            dialog.dismiss()
            activity.finish()
        }
    }

    private fun ListView.layoutAt(width: Int, height: Int) {
        measure(exact(width), exact(height))
        layout(0, 0, width, height)
    }

    private fun exact(size: Int) = View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY)
}
