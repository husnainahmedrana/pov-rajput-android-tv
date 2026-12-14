package dev.pov.tv

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pov.tv.data.CatalogApi
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.Shadows.shadowOf

/**
 * TV-004: picking Movies or TV shows on the results page keeps focus on that filter, not All.
 * TV-013: Back from typed results returns focus to the text field the viewer typed in, not the mic.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class SearchFilterReturnFocusTest {

    private fun idle() { shadowOf(Looper.getMainLooper()).idle() }

    private fun findByTag(root: View, tag: String): View? {
        if (root.tag == tag) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            findByTag(root.getChildAt(index), tag)?.let { return it }
        }
        return null
    }

    private fun findEditText(root: View): EditText? {
        if (root is EditText) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) {
            findEditText(root.getChildAt(index))?.let { return it }
        }
        return null
    }

    private class Harness {
        lateinit var activity: MainActivity
        lateinit var body: LinearLayout
        lateinit var scroll: ScrollView
        lateinit var controller: TvFocusController
        fun set(name: String, value: Any?) {
            MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        }
        fun get(name: String): Any? =
            MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)
    }

    private fun harness(): Harness {
        val h = Harness()
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        h.activity = controller.get()
        h.activity.setTheme(R.style.AppTheme)
        h.scroll = ScrollView(h.activity).apply { isFillViewport = true }
        h.body = LinearLayout(h.activity).apply { orientation = LinearLayout.VERTICAL }
        h.scroll.addView(h.body, FrameLayout.LayoutParams(-1, -2))
        h.activity.setContentView(h.scroll)
        controller.visible()
        h.set("body", h.body)
        h.set("scroller", h.scroll)
        h.set("destination", "search")
        h.set("publicPreview", true)
        h.set("store", SecureStore(h.activity))
        h.set("theme", ThemeSpec.FLIX)
        h.controller = TvFocusController(h.body, h.scroll)
        h.set("focusController", h.controller)
        h.set("heroBackdrop", FrameLayout(h.activity).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) })
        h.set("backdropArt", ImageView(h.activity))
        @Suppress("UNCHECKED_CAST")
        val cache = MainActivity::class.java.getDeclaredField("searchBrowseCache").apply { isAccessible = true }
            .get(h.activity) as MutableMap<String, List<MediaItemData>>
        cache["popular:movie"] = (0 until 10).map { index ->
            MediaItemData(imdbId = "x$index", type = "movie", title = "Title $index", year = "2024")
        }
        idle()
        return h
    }

    private fun layout(h: Harness) {
        h.scroll.measure(
            View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY)
        )
        h.scroll.layout(0, 0, 960, 540)
        idle()
    }

    private fun invokeSearchPage(h: Harness, query: String) {
        MainActivity::class.java.getDeclaredMethod("searchPage", String::class.java, Int::class.java)
            .apply { isAccessible = true }.invoke(h.activity, query, 0)
        idle()
    }

    private fun invokeSearchResults(h: Harness, filter: String, cached: CatalogApi.SearchResults) {
        MainActivity::class.java.getDeclaredMethod(
            "searchResults", String::class.java, String::class.java, CatalogApi.SearchResults::class.java
        ).apply { isAccessible = true }.invoke(h.activity, "dune", filter, cached)
        idle()
    }

    private fun assertBackDispatch(input: EditText, consumed: Boolean) {
        assertTrue(input.requestFocus())
        assertTrue(input.isFocused)
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            assertEquals(consumed, input.dispatchKeyEventPreIme(KeyEvent(action, KeyEvent.KEYCODE_BACK)))
        }
    }

    @Test fun emptySearchDoesNotSwallowBackOnEntry() {
        val h = harness()
        invokeSearchPage(h, "")
        layout(h)
        val input = findEditText(h.body) ?: error("search text field not found")
        assertBackDispatch(input, consumed = false)
    }

    @Test fun clearingLastCharacterRestoresNormalBackDispatch() {
        org.junit.Assume.assumeTrue(DeviceLayout.tv)
        val h = harness()
        invokeSearchPage(h, "x")
        layout(h)
        val input = findEditText(h.body) ?: error("search text field not found")
        assertBackDispatch(input, consumed = true)
        assertEquals("x", input.text.toString())
        input.text.clear()
        assertBackDispatch(input, consumed = false)
        input.setText("y")
        assertBackDispatch(input, consumed = true)
    }

    @Test fun backFromTypedResultsRestoresTextFieldNotMic() {
        val h = harness()
        invokeSearchPage(h, "dune")
        layout(h)
        val input = findEditText(h.body) ?: error("search text field not found")
        val mic = findByTag(h.body, "search-mic") ?: error("search mic not found")
        assertEquals("search-input", input.tag)
        assertTrue(input.requestFocus())
        idle()
        assertSame(input, h.body.findFocus())
        // What navigate() saved when the typed query was submitted.
        val snapshot = h.controller.capture()
        assertEquals("search-input", snapshot.key)

        // Back: onBackPressed puts the saved snapshot in pendingFocus and redraws the search page.
        h.set("pendingFocus", snapshot)
        invokeSearchPage(h, "dune")
        layout(h)

        val focused = h.body.findFocus()
        assertTrue("Back must return focus to a text field, got $focused", focused is EditText)
        assertEquals("search-input", focused.tag)
        assertEquals("dune", (focused as EditText).text.toString())
        assertTrue("The mic must not take focus on return", focused !== mic)
    }

    @Test fun selectingFilterKeepsFocusOnThatFilter() {
        val h = harness()
        val cached = CatalogApi.SearchResults(
            listOf(
                MediaItemData(imdbId = "m1", type = "movie", title = "Dune", year = "2021"),
                MediaItemData(imdbId = "s1", type = "series", title = "Dune Prophecy", year = "2024")
            ),
            emptyList()
        )
        invokeSearchResults(h, "all", cached)
        layout(h)

        val movies = findByTag(h.body, "search-filter:movie") as TextView
        assertTrue(movies.requestFocus())
        idle()
        assertTrue(movies.performClick())
        idle(); layout(h)
        var focused = h.body.findFocus()
        assertEquals("search-filter:movie", focused.tag)
        assertTrue("Movies must stay focused and checked", (focused as TextView).text.toString().startsWith("✓"))

        val series = findByTag(h.body, "search-filter:series") as TextView
        assertTrue(series.requestFocus())
        idle()
        assertTrue(series.performClick())
        idle(); layout(h)
        focused = h.body.findFocus()
        assertEquals("search-filter:series", focused.tag)
        assertTrue((focused as TextView).text.toString().startsWith("✓"))
    }
}
