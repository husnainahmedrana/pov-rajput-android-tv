package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertFalse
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
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class MyListFocusTest {
    private lateinit var activity: MainActivity
    private lateinit var root: ViewGroup

    private fun call(name: String, vararg args: Any?) =
        MainActivity::class.java.declaredMethods.single { it.name == name }
            .apply { isAccessible = true }.invoke(activity, *args)

    private fun action(label: String) = checkNotNull(root.findViewWithTag<View>("action:$label"))

    @Before fun openMyList() {
        assumeTrue(DeviceLayout.tv)
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "isHome", true)
        ReflectionHelpers.setField(activity, "featurePage", true)
        call("shell")
        controller.visible()
        root = ReflectionHelpers.getField(activity, "shellRoot")
        // The shell-only harness skips onCreate's global focus listener.
        val listener = ReflectionHelpers.getField<ViewTreeObserver.OnGlobalFocusChangeListener>(activity, "contentFocusChanged")
        root.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
        call("streamingHero", MediaItemData("local-film", "movie", "Film"), true,
            emptyList<MediaItemData>(), false, 0, -1, null)
        shadowOf(Looper.getMainLooper()).idle()
        val myList = action(activity.getString(R.string.t_my_list))
        assertTrue(myList.requestFocus())
        // With no tracker the button saves on this device and stays on Home.
        assertTrue(myList.performClick())
        assertTrue(dev.pov.tv.data.LocalList(activity).contains("local-film"))
        // An empty My List (from the menu) offers Connect; its focus must land there without another press.
        dev.pov.tv.data.LocalList(activity).clear()
        val open: () -> Unit = { call("weTrakrPage") }
        call("navigate", open)
    }

    @Test fun myListReclaimsFocusFromHomeSidebar() {
        // Recreate Android's fallback to Home while the old page is being replaced.
        call("setRailExpanded", true, false)
        // The collapsed rail starts at zero width. Lay it out before asking Home for focus.
        root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 960, 540)
        val home = checkNotNull(root.findViewWithTag<View>("nav:home"))
        assertTrue(home.requestFocus())
        assertTrue(ReflectionHelpers.getField<Boolean>(activity, "railExpanded"))
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(action(activity.getString(R.string.t_connect_x, "WeTrakr")), root.findFocus())
        assertFalse(ReflectionHelpers.getField<Boolean>(activity, "railExpanded"))
    }

    @Test fun myListFocusesConnectWithoutAnotherDpadPress() {
        // No page action owns focus when the sidebar was already closed.
        root.isFocusableInTouchMode = true
        assertTrue(root.requestFocus())
        shadowOf(Looper.getMainLooper()).idle()
        assertSame(action(activity.getString(R.string.t_connect_x, "WeTrakr")), root.findFocus())
    }
}
