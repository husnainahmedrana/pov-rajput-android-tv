package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import dev.pov.tv.data.CatalogApi
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.ExecutorService

/**
 * An unavailable Home row's Retry fills its own slot in place: the rest of Home (the sentinel first child
 * here, standing in for the hero and rows above) is the same view afterwards, not a rebuilt page.
 * publicPreview keeps rowPage off the account store; each shelf id below picks the rowPage path under test
 * without any network call.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
class HomeRowRetryTest {
    private val activity = Robolectric.buildActivity(MainActivity::class.java).get()
    private val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val sentinel = TextView(activity).apply { text = "hero" }

    init {
        set("body", body)
        set("publicPreview", true)
        body.addView(sentinel)
    }

    @After fun shutdown() {
        (activity.javaClass.getDeclaredField("worker").apply { isAccessible = true }.get(activity) as ExecutorService).shutdownNow()
    }

    @Test fun `retry that answers empty fills only its own slot`() {
        // rowPage answers an unrecognised id with no titles and no network call: an answered, empty catalog.
        val slot = unavailable(CatalogApi.HomeShelf("Popular Movies", "movie", emptyList(), unavailable = true, id = "answered:empty"))
        val retry = retryButton(slot)
        retry.performClick()
        await("the slot to settle") { texts(slot).contains(activity.getString(R.string.t_no_titles_returned_for_this_catalog)) }
        assertEquals(2, body.childCount)
        assertSame(sentinel, body.getChildAt(0))
        assertTrue("empty row has no link to a blank grid", !slot.getChildAt(0).isClickable)
        assertTrue("no Retry left to press", texts(body).none { it.startsWith("Retry") })
    }

    @Test fun `a catalog that still fails keeps its Retry in place`() {
        // tmdb:now_playing with no TMDB key fails at once, standing in for a catalog still returning 503.
        val slot = unavailable(CatalogApi.HomeShelf("Now Playing in Cinemas", "movie", emptyList(), unavailable = true, id = "tmdb:now_playing"))
        val retry = retryButton(slot)
        val label = retry.text.toString()
        retry.performClick()
        await("Retry to come back") { retry.text.toString() == label }
        assertEquals(2, body.childCount)
        assertSame(sentinel, body.getChildAt(0))
        assertSame(slot, retry.parent)
    }

    @Test fun `an empty but reachable catalog has no Retry to press`() {
        val slot = unavailable(CatalogApi.HomeShelf("Popular Movies", "movie", emptyList(), unavailable = false, id = "popular:movie"))
        assertEquals(activity.getString(R.string.t_no_titles_returned_for_this_catalog),
            texts(slot).single { it == activity.getString(R.string.t_no_titles_returned_for_this_catalog) })
        assertTrue(texts(slot).none { it.startsWith("Retry") })
    }

    /** Adds the row's slot to the page body and returns it. */
    private fun unavailable(shelf: CatalogApi.HomeShelf): ViewGroup {
        activity.javaClass.getDeclaredMethod("unavailableShelf", Int::class.javaPrimitiveType, CatalogApi.HomeShelf::class.java)
            .apply { isAccessible = true }.invoke(activity, 0, shelf)
        return body.getChildAt(body.childCount - 1) as ViewGroup
    }

    private fun retryButton(slot: ViewGroup): TextView =
        descendants(slot).filterIsInstance<TextView>().single { it.text.toString().startsWith("Retry") }

    private fun await(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            assertTrue("timed out waiting for $what", System.nanoTime() < deadline)
            Thread.sleep(10)
        }
    }

    private fun texts(view: View): List<String> =
        descendants(view).filterIsInstance<TextView>().map { it.text.toString() }

    private fun descendants(view: View): List<View> = listOf(view) +
        if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun set(name: String, value: Any) {
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }
}
