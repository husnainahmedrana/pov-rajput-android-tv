package dev.pov.tv

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import dev.pov.tv.data.AddonVideo
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Add-on twin of EpisodeFocusRestoreTest (TV-011): the first Down onto the real add-on season tabs
 *  lands on the active season, and Up from below the tabs (Cast) restores the page position captured
 *  when the add-on tabs lost focus, not a stale value from an earlier page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AddonSeasonRestoreTest {
    @Test fun firstDownOntoAddonTabsLandsOnTheActiveSeason() {
        assumeTrue(DeviceLayout.tv)
        val (activity, root, actions) = openAddonPage()

        // Season 3 is active (the next episode is in it) but no tab has had focus yet.
        assertNull("no add-on season tab has had focus yet",
            ReflectionHelpers.getField<View>(activity, "lastFocusedSeasonTab"))
        val season3 = checkNotNull(root.findViewWithTag<View>("addon-season:3"))
        assertTrue(actions.requestFocus())
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("first Down lands on the active Season 3 tab, not Season 1", season3.hasFocus())
    }

    @Test fun upFromCastRestoresAddonTabAndPreCastScrollPosition() {
        assumeTrue(DeviceLayout.tv)
        val (activity, root, _) = openAddonPage()
        val scroller = ReflectionHelpers.getField<View>(activity, "scroller")
        val season3 = checkNotNull(root.findViewWithTag<View>("addon-season:3"))
        val episode = checkNotNull(root.findViewWithTag<View>("addon-episode:v3-1"))

        // Focus the active tab, put the page at a known position, then leave the tabs
        // (Down through the episodes into the Cast stand-in below them, as on the real page).
        assertTrue(season3.requestFocus())
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        // A visible nonzero page position with padding above the tab: a quarter of the tab's
        // top in scroller content coordinates. Scrolling flush to the tab top (the full value)
        // leaves no padding, so Android's focus reveal scrolls back to make room; a quarter
        // keeps the tab fully visible with room to spare. Zero would match the stale default.
        val scrollerLoc = IntArray(2); scroller.getLocationOnScreen(scrollerLoc)
        val tabLoc = IntArray(2); season3.getLocationOnScreen(tabLoc)
        val previousPosition = (tabLoc[1] - scrollerLoc[1] + scroller.scrollY) / 4
        assertTrue("pre-Cast position is nonzero, so a stale 0 cannot pass", previousPosition > 0)
        scroller.scrollTo(0, previousPosition)
        assertEquals(previousPosition, scroller.scrollY)
        // Leaving the tabs Down into the episode row (the real first step toward Cast) must
        // capture this position; the add-on tab listener captured nothing before the fix.
        assertTrue(episode.requestFocus())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("scroll position captured when the add-on tabs lost focus", previousPosition,
            ReflectionHelpers.getField<Int>(activity, "scrollBeforeCast"))
        val castCard = checkNotNull(root.findViewWithTag<View>("cast:1"))
        assertTrue(castCard.requestFocus())
        scroller.scrollTo(0, previousPosition + 200)
        val castScrollY = scroller.scrollY

        // Up lands on an episode first (the tabs sit above the episode row on an add-on page),
        // the next Up lands on the tabs and must restore the pre-Cast position, not stale 0.
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Up from Cast lands on an episode card", episode.hasFocus())
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Up onto the tabs restores the Season 3 tab", season3.hasFocus())
        assertEquals("page position from before Cast is restored", previousPosition, scroller.scrollY)
        assertTrue("page left the Cast scroll position", scroller.scrollY < castScrollY)
    }

    /**
     * Real shell and scroller like EpisodeFocusRestoreTest, with the production addonEpisodes
     * picker mounted in them (the ShowSeasonFocusTest route), a production actions row above the
     * tabs, and a tall focusable Cast stand-in below the episode row.
     */
    private fun openAddonPage(): Triple<MainActivity, ViewGroup, View> {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.setField(activity, "generation", 999)
        ReflectionHelpers.setField(activity, "pageSequence", 999)
        controller.visible()
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setField(activity, "generation", 999)
        ReflectionHelpers.setField(activity, "pageSequence", 999)
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")

        val body = ReflectionHelpers.getField<ViewGroup>(activity, "body")
        val actionsRow = ReflectionHelpers.callInstanceMethod<ViewGroup>(activity, "horizontalRow",
            ClassParameter.from(LinearLayout::class.java, body))
        val actions = TextView(activity).apply {
            text = "Play"; tag = "details-play"; isFocusable = true; isFocusableInTouchMode = true
        }
        actionsRow.addView(actions)

        val show = MediaItemData("local-show", "series", "Local show")
        val videos = (1..3).flatMap { season ->
            (1..3).map { episode -> AddonVideo("v$season-$episode", "Episode $episode", season, episode, "", "") }
        }
        val next = videos.first { it.season == 3 && it.episode == 1 }
        val name: (AddonVideo) -> String = { "S${it.season} E${it.episode}" }
        val unexpectedAction: (AddonVideo) -> Unit = { error("Navigation opened episode ${it.id}") }
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "addonEpisodes",
            ClassParameter.from(MediaItemData::class.java, show),
            ClassParameter.from(MediaItemData::class.java, show),
            ClassParameter.from(List::class.java, videos),
            ClassParameter.from(AddonVideo::class.java, next),
            ClassParameter.from(Function1::class.java, name),
            ClassParameter.from(Function1::class.java, unexpectedAction),
            ClassParameter.from(Function1::class.java, unexpectedAction))

        val castCard = View(activity).apply {
            tag = "cast:1"; isFocusable = true; isFocusableInTouchMode = true
        }
        body.addView(castCard, LinearLayout.LayoutParams(-1, 1500).apply { topMargin = 8 })

        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        return Triple(activity, root, actions)
    }

    private fun layoutScreen(activity: MainActivity, root: ViewGroup) {
        val metrics = activity.resources.displayMetrics
        root.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }
}
