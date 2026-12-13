package dev.pov.tv

import android.os.SystemClock
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.pov.tv.data.EpisodeData
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

/** PR #34: focusing a not-yet-released episode must not silently retarget the show page's Play and Streams. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UnreleasedEpisodeFocusTest {
    private fun identity(episode: Int) = PlaybackIdentity("local-series", "series", "Crossing", 1, episode)

    private fun openShow(): Pair<MainActivity, ViewGroup> {
        assumeTrue(DeviceLayout.tv)
        val episodes = listOf(
            EpisodeData(1, 1, "First", "2020-01-01", overview = "Two friends meet."),
            EpisodeData(1, 2, "Second", "2020-01-08", overview = "The road out."),
            EpisodeData(1, 8, "Finale", "2999-01-01", overview = "Not aired yet.")
        )
        val show = MediaItemData("local-series", "series", "Crossing", description = "A sea journey.", episodes = episodes)
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
        openCachedDetails(activity, show)
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        layout(root)
        return activity to root
    }

    private fun layout(root: ViewGroup) {
        val metrics = root.resources.displayMetrics
        root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    private fun focus(root: ViewGroup, episode: Int) {
        val card = root.findViewWithTag<View>("episode:local-series:1:$episode")
        assertNotNull("Episode $episode card", card)
        assertTrue("Episode $episode took focus", card.requestFocus())
        layout(root)
    }

    private fun playButton(activity: MainActivity): TextView =
        checkNotNull(ReflectionHelpers.getField<TextView>(activity, "detailsPlayButton")) { "Play button" }

    private fun target(activity: MainActivity): Any? =
        ReflectionHelpers.getField<Any>(activity, "episodeTarget")

    @Test fun focusingANotYetReleasedEpisodeLeavesPlayAndStreamsOnTheReleasedOne() {
        val (activity, root) = openShow()
        val play = playButton(activity)
        assertEquals(activity.getString(R.string.t_play_s_x_e_x, 1, 1), play.text.toString())
        assertEquals(identity(1), target(activity))
        assertNotNull("Streams button", root.findViewWithTag<View>("details-streams"))

        focus(root, 8)

        // The header still shows the focused future episode (proving episodeFocused ran)...
        assertTrue(root.findViewWithTag<TextView>("episode-line").text.toString().contains("E8"))
        assertTrue(root.findViewWithTag<TextView>("episode-date").text.toString().contains("2999"))
        // ...but Play and Streams still act on the released episode. Their clicks read episodeTarget, asserted
        // here; the Play label mirrors it only while attached to a window, which this harness never attaches.
        assertEquals(identity(1), target(activity))
    }

    @Test fun focusingAReleasedEpisodeStillRetargetsPlay() {
        val (activity, root) = openShow()
        focus(root, 2)
        assertTrue(root.findViewWithTag<TextView>("episode-line").text.toString().contains("E2"))
        assertEquals(identity(2), target(activity))
    }

    private fun openCachedDetails(activity: MainActivity, show: MediaItemData) {
        // Use the same details entry as opening a prefetched show. The local ID has no remote artwork or ratings.
        val cache = ReflectionHelpers.getField<LruCache<String, Any>>(activity, "detailsCache")
        val entry = MainActivity::class.java.declaredClasses.single { it.simpleName == "CachedDetails" }
            .getDeclaredConstructor(MediaItemData::class.java, Long::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(show, SystemClock.elapsedRealtime())
        cache.put("${show.type}:${show.imdbId}", entry)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "details",
            ReflectionHelpers.ClassParameter.from(MediaItemData::class.java, show))
    }
}
