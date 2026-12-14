package dev.pov.tv

import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import dev.pov.tv.data.EpisodeData
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.PlaybackIdentity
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

/** TV-010/TV-011: an explicit episode survives a round trip to the action row, and the season tabs
 *  restore the active season (first Down included) instead of landing on Season 1. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EpisodeFocusRestoreTest {
    @Test fun explicitEpisodeIsTheDownTargetFromTheActionRow() {
        assumeTrue(DeviceLayout.tv)
        val (activity, root) = openDetails()

        // Season 3 is the active season, activated without ever focusing its tab; focus S3 E6 explicitly.
        root.findViewWithTag<View>("season:local-series:3").performClick()
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        val episode6 = root.findViewWithTag<View>("episode:local-series:3:6")
        assertTrue("Episode 6 card exists", episode6 != null)
        assertTrue(episode6.requestFocus())
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(PlaybackIdentity("local-series", "series", "Crossing", 3, 6),
            ReflectionHelpers.getField<PlaybackIdentity>(activity, "episodeTarget"))
        assertTrue(ReflectionHelpers.getField<View>(activity, "episodeDownTarget") === episode6)

        // Up to the action row (Streams), then Down: focus must return to episode 6, not the
        // episode the row opened on, and the Play target must still be S3 E6.
        val streams = root.findViewWithTag<View>("details-streams")
        assertTrue(streams.requestFocus())
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Down from Streams lands back on episode 6", episode6.hasFocus())
        assertEquals(3, ReflectionHelpers.getField<PlaybackIdentity>(activity, "episodeTarget").season)
        assertEquals(6, ReflectionHelpers.getField<PlaybackIdentity>(activity, "episodeTarget").episode)
    }

    @Test fun upFromCastRestoresSeasonFocusWithADistinctRingAndRecenters() {
        assumeTrue(DeviceLayout.tv)
        val (activity, root) = openDetails()

        // First entry, Shield sequence: activate Season 3 without focusing its tab, focus an episode
        // in it, then press Down for the first time. Focus must land on the active Season 3 tab.
        val season3 = checkNotNull(root.findViewWithTag<View>("season:local-series:3"))
        season3.performClick()
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull("no season tab has had focus yet",
            ReflectionHelpers.getField<View>(activity, "lastFocusedSeasonTab"))
        val episode2 = checkNotNull(root.findViewWithTag<View>("episode:local-series:3:2"))
        assertTrue(episode2.requestFocus())
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("first Down lands on the active Season 3 tab", season3.hasFocus())

        // Selected and focused: the white selected tab needs a dark ring or focus is invisible.
        val ring = season3.foreground
        assertTrue("season tab shows a focus ring", ring is FocusRingDrawable)
        val color = ring!!.javaClass.getDeclaredField("color").apply { isAccessible = true }.getInt(ring)
        assertEquals(Color.BLACK, color)

        // Routine tab moves (Left to Season 2 and back) must not shift either scroll. Horizontal keys are
        // passed through to the Android window by dispatchKeyEvent, and Robolectric's window focus is not the
        // device's, so resolve the horizontal neighbours with focusSearch and focus them directly. The vertical
        // Down/Up moves above and below stay genuine dispatchKeyEvent calls through the app's focus controller.
        val scroller = ReflectionHelpers.getField<View>(activity, "scroller")
        val strip = episode2.parent?.parent as HorizontalScrollView
        val scrollYBeforeTabs = scroller.scrollY
        val stripScrollXBeforeTabs = strip.scrollX
        val season2 = checkNotNull(root.findViewWithTag<View>("season:local-series:2"))
        assertTrue("focusSearch Left from Season 3 finds Season 2", season3.focusSearch(View.FOCUS_LEFT) === season2)
        assertTrue(season2.requestFocus())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(season2.hasFocus())
        assertTrue("focusSearch Right from Season 2 finds Season 3", season2.focusSearch(View.FOCUS_RIGHT) === season3)
        assertTrue(season3.requestFocus())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Right returns to the Season 3 tab", season3.hasFocus())
        assertEquals("routine tab moves do not scroll the page", scrollYBeforeTabs, scroller.scrollY)
        assertEquals("routine tab moves do not shift the episode strip", stripScrollXBeforeTabs, strip.scrollX)

        // Down into Cast (stand-in card; the local fixture has no cast row), scroll into it as the
        // focus reveal would, then Up: the Season 3 tab and the pre-Cast page position must return.
        val body = ReflectionHelpers.getField<ViewGroup>(activity, "body")
        val castCard = View(activity).apply {
            tag = "cast:1"; isFocusable = true; isFocusableInTouchMode = true
        }
        body.addView(castCard, LinearLayout.LayoutParams(-1, 120).apply { topMargin = 8 })
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        val previousPosition = scroller.scrollY
        assertTrue(castCard.requestFocus())
        scroller.scrollTo(0, previousPosition + 120)
        val castScrollY = scroller.scrollY
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_UP))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("Up from Cast restores the Season 3 tab", season3.hasFocus())
        assertEquals("page position from before Cast is restored", previousPosition, scroller.scrollY)
        assertTrue("page left the Cast scroll position", scroller.scrollY < castScrollY)
    }

    /**
     * The activity must be created and visible, not just instantiated: the Down-from-actions intercept requires
     * attached views, and the focus controller's row list needs a real window hierarchy. onCreate resets
     * publicPreview and starts a guarded Home load, so neutralise its generation, let it settle, then build the
     * details page the same way EpisodePickerLayoutTest does.
     */
    private fun openDetails(): Pair<MainActivity, ViewGroup> {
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
        openCachedDetails(activity, show())
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        layoutScreen(activity, root)
        shadowOf(Looper.getMainLooper()).idle()
        return activity to root
    }

    private fun show(): MediaItemData {
        val episodes = (1..3).flatMap { season ->
            (1..6).map { episode -> EpisodeData(season, episode, "Episode $episode", released = "2024-01-0$episode") }
        }
        return MediaItemData("local-series", "series", "Crossing", description = "A sea journey.", episodes = episodes)
    }

    private fun layoutScreen(activity: MainActivity, root: ViewGroup) {
        val metrics = activity.resources.displayMetrics
        root.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    private fun openCachedDetails(activity: MainActivity, show: MediaItemData) {
        val cache = ReflectionHelpers.getField<LruCache<String, Any>>(activity, "detailsCache")
        val entry = MainActivity::class.java.declaredClasses.single { it.simpleName == "CachedDetails" }
            .getDeclaredConstructor(MediaItemData::class.java, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(show, SystemClock.elapsedRealtime())
        cache.put("${show.type}:${show.imdbId}", entry)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "details",
            ReflectionHelpers.ClassParameter.from(MediaItemData::class.java, show))
    }
}
