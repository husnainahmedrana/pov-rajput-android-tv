package dev.pov.tv

import android.widget.LinearLayout
import android.widget.TextView
import dev.pov.tv.data.MediaItemData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
class EmptyGridMessageTest {
    private val activity = Robolectric.buildActivity(MainActivity::class.java).get()

    private fun emptyGridText(empty: String?): String {
        activity.setTheme(R.style.AppTheme)
        val host = LinearLayout(activity)
        val grid = MainActivity::class.java.declaredMethods.single {
            it.name == "mediaGrid" && !it.isSynthetic && it.parameterCount == 4
        }.apply { isAccessible = true }
        grid.invoke(activity, emptyList<MediaItemData>(), false, host, empty)
        assertEquals(2, host.childCount)
        val back = host.getChildAt(1) as TextView
        assertEquals(activity.getString(R.string.t_back), back.text.toString())
        assertEquals(true, back.isFocusable)
        return (host.getChildAt(0) as TextView).text.toString()
    }

    @Test fun emptyShelfGridDoesNotTellTheViewerToChangeASearch() {
        // A Home shelf (and any other non-search grid) passes no wording of its own.
        val shown = emptyGridText(null)
        assertEquals(activity.getString(R.string.t_no_titles_found), shown)
        assertNotEquals(activity.getString(R.string.t_no_titles_found_try_a_different), shown)
    }

    @Test fun emptySearchResultsCanStillSuggestADifferentSearch() {
        val searchWording = activity.getString(R.string.t_no_titles_found_try_a_different)
        assertEquals(searchWording, emptyGridText(searchWording))
    }
}
