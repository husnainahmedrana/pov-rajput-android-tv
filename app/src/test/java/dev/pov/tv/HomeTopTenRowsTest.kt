package dev.pov.tv

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pov.tv.data.CatalogApi
import dev.pov.tv.data.HomeShelfCache
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SecureStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.util.concurrent.ExecutorService

/**
 * PR #25 regression: with Continue Watching on screen (compact Home) and every regular
 * row switched off, both Top 10 rows must still render. The deferred Top 10 placement
 * used to wait for the first regular shelf with items, which never comes when all
 * regular rows are off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HomeTopTenRowsTest {

    @Test fun `top ten rows render on compact home when all regular rows are off`() {
        val texts = renderHome(withRegularShelf = false)
        assertTrue("Continue Watching card missing: $texts", "Fixture One" in texts)
        assertTrue("Top 10 Movies missing: $texts", "Top 10 Movies" in texts)
        assertTrue("Top 10 Shows missing: $texts", "Top 10 Shows" in texts)
    }

    @Test fun `top ten rows still render when a regular row has items`() {
        val texts = renderHome(withRegularShelf = true)
        assertTrue("Top 10 Movies missing: $texts", "Top 10 Movies" in texts)
        assertTrue("Top 10 Shows missing: $texts", "Top 10 Shows" in texts)
    }

    /** Builds Home from the saved-shelves cache with a Continue Watching item present. */
    private fun renderHome(withRegularShelf: Boolean): List<String> {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val body = LinearLayout(activity)
        val scroller = ScrollView(activity)
        scroller.addView(body)
        activity.setContentView(scroller)
        controller.visible()
        shadowOf(Looper.getMainLooper()).idle()

        val type = MainActivity::class.java
        fun set(name: String, value: Any) = type.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        set("body", body)
        set("scroller", scroller)
        set("store", SecureStore(activity))
        set("history", PlaybackStore(activity))
        set("focusController", TvFocusController(body, scroller))
        set("heroBackdrop", FrameLayout(activity).apply { layoutParams = FrameLayout.LayoutParams(-1, 1) })
        set("backdropArt", ImageView(activity))

        // Something in progress: Home goes compact, as after playing a fixture title.
        val recent = JSONArray().put(
            JSONObject().put("key", "fx1").put("title", "Fixture One")
                .put("identity", PlaybackIdentity("fx1", "movie", "Fixture One").toJson())
                .put("position", 60_000).put("duration", 3_600_000)
        )
        check(activity.getSharedPreferences("playback", Context.MODE_PRIVATE).edit().putString("recent", recent.toString()).commit())

        // Every regular row switched off; Top 10 stays on. Order untouched (the default).
        val builtIn = listOf(
            "latest:movie", "tmdb:now_playing", "latest:series",
            "popular:movie", "popular:series",
            "featured:movie", "featured:series"
        )
        val hidden = (if (withRegularShelf) builtIn - "latest:movie" else builtIn) +
            listOf("addon:runtime-test:1", "addon:runtime-test:2", "addon:runtime-test:3")
        check(
            activity.getSharedPreferences("pov_home_rows", Context.MODE_PRIVATE).edit()
                .putString("home_rows.hidden", JSONArray(hidden).toString()).commit()
        )

        val shelves = mutableListOf(
            CatalogApi.HomeShelf(
                "Top 10 Movies", "movie",
                listOf(MediaItemData("fxm1", "movie", "Fixture Movie One"), MediaItemData("fxm2", "movie", "Fixture Movie Two")),
                id = "top10:movie"
            ),
            CatalogApi.HomeShelf(
                "Top 10 Shows", "series",
                listOf(MediaItemData("fxs1", "series", "Fixture Show One"), MediaItemData("fxs2", "series", "Fixture Show Two")),
                id = "top10:series"
            )
        )
        if (withRegularShelf) shelves += CatalogApi.HomeShelf(
            "Latest Releases · Movies", "movie", listOf(MediaItemData("fxr1", "movie", "Regular One")),
            id = "latest:movie"
        )
        val revision = type.getDeclaredMethod("shelfRevision").apply { isAccessible = true }
            .invoke(activity) as String
        HomeShelfCache(File(activity.filesDir, "home_shelves.json")).save(revision, shelves)

        try {
            type.getDeclaredMethod("home").apply { isAccessible = true }.invoke(activity)
            shadowOf(Looper.getMainLooper()).idle()
            return descendants(body).filterIsInstance<TextView>().map { it.text.toString() }
        } finally {
            for (name in listOf("worker", "images")) {
                (type.getDeclaredField(name).apply { isAccessible = true }.get(activity) as? ExecutorService)?.shutdownNow()
            }
        }
    }

    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
}
