package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import com.google.common.util.concurrent.MoreExecutors
import dev.pov.tv.data.ApiException
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import kotlin.jvm.functions.Function0
import kotlin.jvm.functions.Function1

/**
 * A failed "load more" page (PR #37): Try again must reload the failed page (same skip), keeping the titles
 * already shown, instead of restarting the screen from page 1. First-page errors keep the restart behaviour.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
class EndlessPagingRetryTest {
    private lateinit var activity: MainActivity

    @Before fun openShell() {
        assumeTrue(DeviceLayout.tv)
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
        ReflectionHelpers.setField(activity, "worker", MoreExecutors.newDirectExecutorService())
    }

    private fun body(): LinearLayout = ReflectionHelpers.getField(activity, "body")

    private fun idle() = Shadows.shadowOf(Looper.getMainLooper()).idle()

    private fun pageId(): Int {
        val page = MainActivity::class.java.getDeclaredMethod("page", String::class.java, String::class.java)
        page.isAccessible = true
        return page.invoke(activity, "Retry test", "") as Int
    }

    private fun read(id: Int, work: () -> List<String>, retrySameLoad: Boolean, done: (List<String>) -> Unit) {
        @Suppress("UNCHECKED_CAST")
        val method = MainActivity::class.java.getDeclaredMethod(
            "read", Int::class.javaPrimitiveType, Function0::class.java, Boolean::class.javaPrimitiveType, Function1::class.java)
        method.isAccessible = true
        method.invoke(activity, id, work, retrySameLoad, done)
    }

    private fun endlessMore(host: LinearLayout, next: () -> Unit) {
        val method = MainActivity::class.java.getDeclaredMethod("endlessMore", LinearLayout::class.java, Function0::class.java)
        method.isAccessible = true
        method.invoke(activity, host, next)
    }

    private fun tryAgainButton(): View? {
        val tag = "action:" + activity.getString(R.string.t_try_again_2)
        fun find(view: View): View? {
            if (view.tag == tag) return view
            if (view is ViewGroup) for (index in 0 until view.childCount) find(view.getChildAt(index))?.let { return it }
            return null
        }
        return find(body())
    }

    private fun markers(host: ViewGroup): List<View> =
        (0 until host.childCount).map(host::getChildAt).filter { it.tag == "endless-more" }

    @Test fun failedContinuationRetriesTheSameSkipAndKeepsShownTitles() {
        val id = pageId()
        val shown = View(activity)
        body().addView(shown)
        var attempts = 0
        val skips = mutableListOf<Int>()
        val done = mutableListOf<List<String>>()
        val work: () -> List<String> = {
            attempts++
            skips += 60
            if (attempts == 1) throw ApiException(503, "The catalog is temporarily unavailable.") else listOf("movie-61")
        }
        read(id, work, retrySameLoad = true) { done += it }
        idle()

        val again = tryAgainButton()
        assertNotNull("Try again shown after the failed page", again)
        assertEquals(1, attempts)
        assertTrue(done.isEmpty())

        checkNotNull(again).performClick()
        idle()

        assertEquals("Try again reloads the failed page, not page 1", listOf(60, 60), skips)
        assertEquals(listOf(listOf("movie-61")), done)
        assertNull("Error cleared after the retry loads", tryAgainButton())
        assertSame("Titles already shown stay on screen", body(), shown.parent)
    }

    @Test fun failedFirstPageTryAgainStillRerunsTheScreen() {
        val id = pageId()
        var screenRuns = 0
        val restart: () -> Unit = { screenRuns++ }
        ReflectionHelpers.setField(activity, "current", restart)
        var attempts = 0
        val work: () -> List<String> = { attempts++; throw ApiException(503, "The catalog is temporarily unavailable.") }
        read(id, work, retrySameLoad = false) { }
        idle()

        val again = tryAgainButton()
        assertNotNull(again)
        checkNotNull(again).performClick()
        idle()

        assertEquals(1, screenRuns)
        assertEquals("First-page failure does not silently rerun only the load", 1, attempts)
    }

    @Test fun endlessMarkerStaysDisabledWhileLoadingUntilTheNextPageReplacesIt() {
        pageId()
        val host = LinearLayout(activity)
        body().addView(host)
        var nextRuns = 0
        endlessMore(host) { nextRuns++ }
        val marker = markers(host).single()

        marker.performClick()
        assertEquals(1, nextRuns)
        assertSame("Marker is not removed before the page outcome is known", host, marker.parent)
        assertFalse(marker.isEnabled)

        marker.performClick()
        assertEquals("A disabled marker cannot start the same page twice", 1, nextRuns)

        endlessMore(host) { }
        val live = markers(host)
        assertEquals(1, live.size)
        assertNotSame(marker, live.single())
        assertTrue(live.single().isEnabled)
    }
}
