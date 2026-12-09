package dev.pov.tv

import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.pov.tv.data.AddonVideo
import dev.pov.tv.data.EpisodeData
import dev.pov.tv.data.MediaItemData
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
class ShowSeasonFocusTest {
    private val episodes = listOf(1, 35, 36, 37).flatMap { season ->
        (1..2).map { episode -> EpisodeData(season, episode, "Episode $episode") }
    }
    private val show = MediaItemData("local-show", "series", "Local show", episodes = episodes)

    @Test fun `add-on show enters episodes with Down and returns to the browsed chip with Up`() {
        exercisePicker("addon-season:", "addon-episode:", KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP) { activity ->
            val videos = episodes.map { AddonVideo("${it.season}:${it.episode}", it.title, it.season, it.episode, "", "") }
            val name: (AddonVideo) -> String = { it.title }
            val unexpectedAction: (AddonVideo) -> Unit = { error("Navigation opened episode ${it.id}") }
            ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "addonEpisodes",
                ClassParameter.from(MediaItemData::class.java, show),
                ClassParameter.from(MediaItemData::class.java, show),
                ClassParameter.from(List::class.java, videos),
                ClassParameter.from(AddonVideo::class.java, videos.first()),
                ClassParameter.from(Function1::class.java, name),
                ClassParameter.from(Function1::class.java, unexpectedAction),
                ClassParameter.from(Function1::class.java, unexpectedAction))
        }
    }

    @Test fun `regular show enters episodes with Up and returns to the browsed chip with Down`() {
        exercisePicker("season:local-show:", "episode:local-show:", KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN) { activity ->
            ReflectionHelpers.callInstanceMethod<Unit>(activity, "seasonPicker", ClassParameter.from(MediaItemData::class.java, show))
        }
    }

    private fun exercisePicker(seasonTag: String, episodeTag: String, enterKey: Int, returnKey: Int, mount: (MainActivity) -> Unit) {
        assumeTrue(DeviceLayout.tv)
        // Mount the production picker without starting Home or fetching metadata.
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(body) }
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "body", body)
        ReflectionHelpers.setField(activity, "scroller", scroll)
        ReflectionHelpers.setField(activity, "focusController", TvFocusController(body, scroll))
        activity.setContentView(scroll)

        fun layout() {
            val root = activity.window.decorView
            val metrics = activity.resources.displayMetrics
            root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        }

        fun press(code: Int) {
            check(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }

        fun focused(): View = checkNotNull(body.findFocus())

        try {
            mount(activity)
            controller.visible()
            layout()

            val picked = body.findViewWithTag<View>("${seasonTag}37")
            val browsed = body.findViewWithTag<View>("${seasonTag}35")
            check(picked.requestFocus() && picked.performClick())
            layout()
            // Android normally performs sideways focus search after the activity leaves the key unhandled.
            check(focused().focusSearch(View.FOCUS_LEFT)?.requestFocus() == true)
            check(focused().tag == "${seasonTag}36")
            check(focused().focusSearch(View.FOCUS_LEFT)?.requestFocus() == true)
            check(focused() === browsed)

            press(enterKey)
            val strip = focused().parent as ViewGroup
            val first = "${episodeTag}37:1"
            val second = "${episodeTag}37:2"
            assertEquals("Season 37 stays selected while browsing Season 35",
                listOf(first, second),
                (0 until strip.childCount).map { strip.getChildAt(it).tag })
            assertEquals("First entry", first, focused().tag)

            check(focused().focusSearch(View.FOCUS_RIGHT)?.requestFocus() == true)
            check(focused().tag == second)
            press(returnKey)
            val returnedChip = focused()
            press(enterKey)
            assertEquals("Re-entry starts at episode 1", first, focused().tag)
            assertEquals("Return to the last focused chip", browsed, returnedChip)
        } finally {
            activity.finish()
        }
    }
}
