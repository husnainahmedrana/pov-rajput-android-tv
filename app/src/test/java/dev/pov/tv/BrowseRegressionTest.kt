package dev.pov.tv

import android.app.AlertDialog
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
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
class BrowseRegressionTest {
    private lateinit var activity: MainActivity
    private val picked = mutableListOf<String>()

    @Before fun setup() {
        assumeTrue(DeviceLayout.tv)
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
    }

    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun open(title: Int): AlertDialog {
        val menu = field("catalogFilters").get(activity) as CatalogFilterMenu
        menu.show(activity, title, listOf("Sort", "Genre", "Search").map { label ->
            label to { picked += label }
        })
        return ShadowAlertDialog.getLatestAlertDialog()
    }

    private fun press(code: Int, dispatch: (KeyEvent) -> Boolean) {
        assertTrue(dispatch(KeyEvent(KeyEvent.ACTION_DOWN, code)))
        assertTrue(dispatch(KeyEvent(KeyEvent.ACTION_UP, code)))
    }

    @Test fun moviesDownBeforeWindowFocusThenCenterInDialogChoosesGenre() {
        val dialog = open(R.string.t_movies)
        // No looper idle between the filter click, Down in the activity, and OK in the dialog.
        press(KeyEvent.KEYCODE_DPAD_DOWN, activity::dispatchKeyEvent)
        press(KeyEvent.KEYCODE_DPAD_CENTER, dialog::dispatchKeyEvent)
        assertEquals(listOf("Genre"), picked)
        assertFalse(dialog.isShowing)
    }

    @Test fun showsRapidDownAndCenterBeforeListLayoutChoosesGenre() {
        val dialog = open(R.string.t_tv_shows)
        press(KeyEvent.KEYCODE_DPAD_DOWN, dialog::dispatchKeyEvent)
        press(KeyEvent.KEYCODE_DPAD_CENTER, dialog::dispatchKeyEvent)
        assertEquals(listOf("Genre"), picked)
    }

    @Test fun spacedDownHighlightsGenreAndUpReturnsToSort() {
        val dialog = open(R.string.t_tv_shows)
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        press(KeyEvent.KEYCODE_DPAD_DOWN, dialog::dispatchKeyEvent)
        main.idle()
        assertEquals(1, dialog.listView.selectedItemPosition)
        press(KeyEvent.KEYCODE_DPAD_UP, dialog::dispatchKeyEvent)
        main.idle()
        assertEquals(0, dialog.listView.selectedItemPosition)
        press(KeyEvent.KEYCODE_ENTER, dialog::dispatchKeyEvent)
        assertEquals(listOf("Sort"), picked)
    }

    @Test fun canceledCenterAndCancelRowDoNotOpenSubmenus() {
        val dialog = open(R.string.t_movies)
        shadowOf(Looper.getMainLooper()).idle()
        val ok = KeyEvent.KEYCODE_DPAD_CENTER
        dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, ok))
        dialog.dispatchKeyEvent(KeyEvent.changeFlags(KeyEvent(KeyEvent.ACTION_UP, ok), KeyEvent.FLAG_CANCELED))
        assertTrue(dialog.isShowing)
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN, dialog::dispatchKeyEvent) }
        press(ok, dialog::dispatchKeyEvent)
        assertTrue(picked.isEmpty())
        assertFalse(dialog.isShowing)
    }

    @Test fun immediateCenterKeepsSortAndNextOpeningStartsFresh() {
        val first = open(R.string.t_movies)
        press(KeyEvent.KEYCODE_DPAD_DOWN, first::dispatchKeyEvent)
        first.dismiss()
        val second = open(R.string.t_tv_shows)
        shadowOf(Looper.getMainLooper()).idle()
        press(KeyEvent.KEYCODE_DPAD_CENTER, activity::dispatchKeyEvent)
        assertFalse(second.isShowing)
        assertEquals(listOf("Sort"), picked)
    }
}
