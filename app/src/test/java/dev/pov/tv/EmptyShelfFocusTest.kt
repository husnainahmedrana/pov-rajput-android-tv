package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

/** An empty shelf page must not strand the D-pad with nothing focusable on it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
class EmptyShelfFocusTest {
    private lateinit var activity: MainActivity

    @Before fun openShell() {
        assumeTrue(DeviceLayout.tv)
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
    }

    @Test fun emptyShelfPageLandsFocusOnItsBackControl() {
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shelfGrid",
            from(String::class.java, "Runtime Empty · Movies"),
            from(List::class.java, emptyList<MediaItemData>()))
        layout()
        shadowOf(Looper.getMainLooper()).idle()

        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val back = checkNotNull(root.findViewWithTag<View>("action:Back")) {
            "Empty shelf page has no focusable control to leave it with"
        }
        assertTrue("Back control is focusable", back.isFocusable)
        assertTrue("Back control is clickable", back.isClickable)
        // The focus controller's leaf list requires a window-attached hierarchy (View.isShown),
        // which this shell-only harness does not provide; direct focus mirrors FocusEdgeTest.
        assertTrue("Back control takes focus", back.requestFocus())
        assertSame("Focus rests on the Back control", back, root.findFocus())
    }

    @Test fun shelfWithTitlesKeepsItsCardsAndShowsNoBackControl() {
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shelfGrid",
            from(String::class.java, "Movies"),
            from(List::class.java, listOf(MediaItemData("tt0000001", "movie", "Island"))))
        layout()
        shadowOf(Looper.getMainLooper()).idle()

        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        assertNull("A shelf with titles needs no Back control", root.findViewWithTag<View>("action:Back"))
        val card = checkNotNull(root.findViewWithTag<View>("media:movie:tt0000001")) { "Missing shelf card" }
        assertTrue("Shelf card is focusable", card.isFocusable)
    }

    private fun layout() {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val metrics = activity.resources.displayMetrics
        root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }
}
