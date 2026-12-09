package dev.pov.tv

import android.graphics.Rect
import android.os.SystemClock
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.pov.tv.data.EpisodeData
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EpisodePickerLayoutTest {
    @Test fun changingEpisodeKeepsTheSynopsisControlsAndPickerInPlace() {
        assumeTrue(DeviceLayout.tv)
        val episodes = listOf(
            EpisodeData(4, 8, "The crossing", "2020-05-12", overview = "They leave at dawn.\nA storm arrives.\nThey turn back."),
            EpisodeData(4, 9, "The return", "2020-05-19", overview = "They reach the coast.\nThe clouds clear."),
            EpisodeData(4, 10, "Home", overview = "The journey ends.")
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
        fun layoutScreen() {
            val metrics = activity.resources.displayMetrics
            root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        }
        fun bounds(tag: String): Rect {
            val view = checkNotNull(root.findViewWithTag<View>(tag))
            return Rect(0, 0, view.width, view.height).also { root.offsetDescendantRectToMyCoords(view, it) }
        }
        layoutScreen()
        val synopsis = root.findViewWithTag<TextView>("feature-description")
        val anchors = listOf("episode-line", "feature-description", "details-streams", "episode:local-series:4:8", "season:local-series:4")
        fun focus(episode: EpisodeData): List<Pair<Int, Int>> {
            val card = root.findViewWithTag<View>("episode:local-series:4:${episode.episode}")
            assertTrue("Episode ${episode.episode} took focus", card.requestFocus())
            layoutScreen()
            assertEquals(episode.overview, synopsis.text.toString())
            assertEquals(episode.released.isBlank(), root.findViewWithTag<TextView>("episode-date").text.isBlank())
            return anchors.map { tag ->
                val rect = bounds(tag)
                assertTrue("Measured $tag", rect.height() > 0)
                rect.top to rect.bottom
            }
        }
        val initial = focus(episodes[0])
        for (episode in listOf(episodes[1], episodes[2], episodes[0])) {
            assertEquals("Vertical bounds at episode ${episode.episode} for $anchors", initial, focus(episode))
        }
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
