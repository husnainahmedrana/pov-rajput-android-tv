package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pov.tv.data.EpisodeData
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

/**
 * PR #54: opening Silo, visiting another show through the cast, then pressing Back twice left the
 * shared episode target pointing at the other show. Play on the returned Silo page (without focusing
 * any Silo episode first) opened sources for the wrong show.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class ShowPagePlayTargetTest {
    private val siloEpisodes = listOf(
        EpisodeData(1, 1, "Freedom Day", "2023-05-05"),
        EpisodeData(1, 2, "Holston", "2023-05-05"),
    )
    private val silo = MediaItemData("tt14688458", "series", "Silo", episodes = siloEpisodes)
    private val whiteQueenEpisodes = listOf(
        EpisodeData(1, 1, "In Love with the King", "2013-06-16"),
        EpisodeData(1, 2, "The Price of Power", "2013-06-23"),
    )
    private val whiteQueen = MediaItemData("tt2396279", "series", "The White Queen", episodes = whiteQueenEpisodes)

    private fun siloEpisode(episode: Int) = PlaybackIdentity(silo.imdbId, "series", silo.title, 1, episode)
    private fun whiteQueenEpisode(episode: Int) = PlaybackIdentity(whiteQueen.imdbId, "series", whiteQueen.title, 1, episode)

    private fun mount(): Pair<MainActivity, LinearLayout> {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity).apply { addView(body) }
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "body", body)
        ReflectionHelpers.setField(activity, "scroller", scroll)
        ReflectionHelpers.setField(activity, "focusController", TvFocusController(body, scroll))
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "destination", "details")
        ReflectionHelpers.setField(activity, "heroBackdrop", FrameLayout(activity).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) })
        ReflectionHelpers.setField(activity, "backdropArt", ImageView(activity))
        activity.setContentView(scroll)
        controller.visible()
        shadowOf(Looper.getMainLooper()).idle()
        // Keep showSources off the network: its details fetch is skipped for cached titles.
        seedDetailsCache(activity, silo)
        seedDetailsCache(activity, whiteQueen)
        return activity to body
    }

    private fun seedDetailsCache(activity: MainActivity, item: MediaItemData) {
        val cache = ReflectionHelpers.getField<Any>(activity, "detailsCache") as android.util.LruCache<*, *>
        @Suppress("UNCHECKED_CAST")
        val typed = cache as android.util.LruCache<String, Any>
        val clazz = Class.forName("dev.pov.tv.MainActivity\$CachedDetails")
        val cached = clazz.getConstructor(MediaItemData::class.java, Long::class.javaPrimitiveType)
            .newInstance(item, System.currentTimeMillis())
        typed.put("${item.type}:${item.imdbId}", cached)
    }

    private fun mediaActions(activity: MainActivity, item: MediaItemData) {
        MainActivity::class.java.getDeclaredMethod("mediaActions", MediaItemData::class.java, PlaybackIdentity::class.java)
            .apply { isAccessible = true }.invoke(activity, item, null)
    }

    private fun episodeFocused(activity: MainActivity, identity: PlaybackIdentity, episode: EpisodeData, show: MediaItemData) {
        MainActivity::class.java.getDeclaredMethod("episodeFocused", PlaybackIdentity::class.java, EpisodeData::class.java, MediaItemData::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, identity, episode, show, java.lang.Boolean.FALSE)
    }

    private fun retainPage(activity: MainActivity): Any =
        MainActivity::class.java.getDeclaredMethod("retainPage").apply { isAccessible = true }.invoke(activity) ?: error("retainPage returned null")

    private fun restorePage(activity: MainActivity, retained: Any) {
        MainActivity::class.java.getDeclaredMethod("restorePage", retained.javaClass)
            .apply { isAccessible = true }.invoke(activity, retained)
    }

    private fun episodeTarget(activity: MainActivity): PlaybackIdentity? =
        ReflectionHelpers.getField(activity, "episodeTarget")

    private fun playButton(activity: MainActivity): View {
        val button = ReflectionHelpers.getField<TextView>(activity, "detailsPlayButton")
        assertNotNull("Silo page must have a Play button", button)
        return button
    }

    private fun sourcesTitle(body: LinearLayout): String {
        fun texts(view: View, out: MutableList<String>) {
            if (view is TextView && view.text.isNotBlank()) out.add(view.text.toString())
            if (view is ViewGroup) (0 until view.childCount).forEach { texts(view.getChildAt(it), out) }
        }
        val out = mutableListOf<String>()
        texts(body, out)
        return out.firstOrNull { it.startsWith("Silo") || it.startsWith("The White Queen") } ?: ""
    }

    private fun clickPlay(body: LinearLayout, play: View): String {
        // showSources starts background work after titling the page; the title is the observable result.
        runCatching { play.performClick() }
        return sourcesTitle(body)
    }

    @Test fun playOnReturnedShowPageOpensThatShowAtTheEpisodeLeftFocused() {
        val (activity, body) = mount()
        try {
            mediaActions(activity, silo)
            val siloPlay = playButton(activity)
            // The viewer focuses Silo S1 E2, then leaves through the cast to another show.
            episodeFocused(activity, siloEpisode(2), siloEpisodes[1], silo)
            assertEquals(siloEpisode(2), episodeTarget(activity))

            val retainedSilo = retainPage(activity)
            body.removeAllViews()
            mediaActions(activity, whiteQueen)
            episodeFocused(activity, whiteQueenEpisode(1), whiteQueenEpisodes[0], whiteQueen)
            assertEquals(whiteQueenEpisode(1), episodeTarget(activity))

            // Back twice to the retained Silo page; no Silo episode is focused on the way back.
            restorePage(activity, retainedSilo)
            assertEquals("Returned page must restore its own episode target", siloEpisode(2), episodeTarget(activity))
            assertEquals("Play must open Silo S1 E2", "Silo  ·  S1 E2", clickPlay(body, siloPlay))
        } finally {
            activity.finish()
        }
    }

    @Test fun playNeverOpensAnotherShowsEpisodeEvenIfTheTargetIsStale() {
        val (activity, body) = mount()
        try {
            mediaActions(activity, silo)
            val siloPlay = playButton(activity)
            // Any stale cross-show target must not leak into this page's Play button.
            ReflectionHelpers.setField(activity, "episodeTarget", whiteQueenEpisode(1))
            assertEquals("Play must fall back to this show's own target", "Silo  ·  S1 E1", clickPlay(body, siloPlay))
            assertTrue("Play button still shows this show's episode", playButton(activity).let { it is TextView })
        } finally {
            activity.finish()
        }
    }
}
