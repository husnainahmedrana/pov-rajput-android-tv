package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** The Search page poster grid: Down and Up must keep the focused column (PR #23). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class SearchGridFocusTest {
    @Test fun downFromFourthSearchPosterStaysInFourthColumn() {
        // Attach only the browse views, as in RetainedGridArtworkTest: a full start would fetch the Home catalog.
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val scroll = ScrollView(activity).apply { isFillViewport = true }
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body, FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(scroll)
        controller.visible()
        val type = MainActivity::class.java
        fun set(name: String, value: Any?) {
            type.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        }
        set("body", body)
        set("scroller", scroll)
        set("destination", "search")
        set("publicPreview", true)
        set("store", SecureStore(activity))
        set("theme", ThemeSpec.FLIX)
        set("focusController", TvFocusController(body, scroll))
        set("heroBackdrop", FrameLayout(activity).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) })
        set("backdropArt", ImageView(activity))
        // The first category comes from the cache, so the grid builds with no catalog load.
        @Suppress("UNCHECKED_CAST")
        val cache = type.getDeclaredField("searchBrowseCache").apply { isAccessible = true }
            .get(activity) as MutableMap<String, List<MediaItemData>>
        cache["popular:movie"] = (0 until 10).map { index ->
            MediaItemData(imdbId = "x$index", type = "movie", title = "Title $index", year = "2024")
        }
        type.getDeclaredMethod("searchPage", String::class.java, Int::class.java)
            .apply { isAccessible = true }.invoke(activity, "", 0)
        shadowOf(Looper.getMainLooper()).idle()
        scroll.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
        scroll.layout(0, 0, 960, 540)
        shadowOf(Looper.getMainLooper()).idle()

        // The grid column is the one TvScrollView child grid in the split; its children are the poster rows.
        val rows = gridRows(body)
        assertEquals(2, rows.size)
        rows.forEach { row ->
            assertEquals("media-grid-row", row.tag)
            assertEquals(5, row.childCount)
        }
        val focusController = type.getDeclaredField("focusController").apply { isAccessible = true }
            .get(activity) as TvFocusController
        assertTrue(rows[0].getChildAt(3).requestFocus())
        assertSame(rows[0].getChildAt(3), body.findFocus())
        assertTrue(focusController.move(View.FOCUS_DOWN))
        assertSame("Down must land on the card below, in the same column", rows[1].getChildAt(3), body.findFocus())
        assertTrue(focusController.move(View.FOCUS_UP))
        assertSame("Up must return to the same column", rows[0].getChildAt(3), body.findFocus())
    }

    private fun gridRows(root: View): List<ViewGroup> {
        var grid: ViewGroup? = null
        fun visit(view: View) {
            if (grid != null) return
            if (view.javaClass.simpleName == "TvScrollView" && view is ViewGroup && view.childCount == 1) {
                grid = view.getChildAt(0) as? ViewGroup
                return
            }
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        visit(root)
        val host = grid ?: error("search grid not found")
        return (0 until host.childCount).map { host.getChildAt(it) as ViewGroup }
    }
}
