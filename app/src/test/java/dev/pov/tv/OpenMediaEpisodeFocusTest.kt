package dev.pov.tv

import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pov.tv.data.EpisodeData
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.PlaybackIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Regression for "Open Media focuses the wrong episode of a resumed show": opening details for a specific
 * episode (S2 E7) must show that season, focus that episode and paint its header, even when stale focus
 * state from an earlier page points at another episode.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
class OpenMediaEpisodeFocusTest {
    private val episodes = (1..3).map { episode(1, it) } + (1..10).map { episode(2, it) }
    private val show = MediaItemData("local-show", "series", "Local show", episodes = episodes)
    private val requested = PlaybackIdentity("local-show", "series", "Local show", 2, 7)

    private fun episode(season: Int, number: Int) = EpisodeData(
        season, number, "S$season Episode $number",
        released = "2024-01-01", overview = "Synopsis S$season E$number")

    @Test fun `requested episode opens its season focused with its header`() {
        assumeTrue(DeviceLayout.tv)
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(body) }
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "body", body)
        ReflectionHelpers.setField(activity, "scroller", scroll)
        ReflectionHelpers.setField(activity, "focusController", TvFocusController(body, scroll))
        // The details header the focused episode paints into.
        val copy = LinearLayout(activity).apply { tag = "feature-copy" }
        copy.addView(TextView(activity).apply { tag = "feature-description"; text = "Show synopsis" })
        body.addView(copy)
        activity.setContentView(scroll)
        // Stale state from an earlier page: season 1 browsed, episode 1 focused.
        @Suppress("UNCHECKED_CAST")
        (ReflectionHelpers.getField(activity, "selectedSeasons") as MutableMap<String, Int>)["local-show"] = 1
        ReflectionHelpers.setField(activity, "episodeTarget",
            PlaybackIdentity("local-show", "series", "Local show", 2, 1))

        ReflectionHelpers.callInstanceMethod<Unit>(activity, "seasonPicker",
            ClassParameter.from(MediaItemData::class.java, show),
            ClassParameter.from(PlaybackIdentity::class.java, requested))
        controller.visible()
        val root = activity.window.decorView
        val metrics = activity.resources.displayMetrics
        root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        shadowOf(Looper.getMainLooper()).idle()

        // Season 2 is shown (not the stale season 1), and its episode 7 card is the focused one.
        assertNotNull(body.findViewWithTag<View>("episode:local-show:2:7"))
        assertNull(body.findViewWithTag<View>("episode:local-show:1:1"))
        assertEquals(requested, ReflectionHelpers.getField<PlaybackIdentity>(activity, "episodeTarget"))
        assertEquals("episode:local-show:2:7",
            (ReflectionHelpers.getField<View>(activity, "episodeDownTarget") as View).tag)
        assertEquals("episode:local-show:2:7", body.findFocus()?.tag)
        // The header shows the requested episode, not episode 1.
        val line = body.findViewWithTag<TextView>("episode-line")
        assertNotNull(line)
        assertTrue("header line was: ${line?.text}", line?.text?.contains("E7") == true)
        assertTrue("header line was: ${line?.text}", line?.text?.contains("S2 Episode 7") == true)
        assertEquals("Synopsis S2 E7", body.findViewWithTag<TextView>("feature-description")?.text)
        activity.finish()
    }
}
