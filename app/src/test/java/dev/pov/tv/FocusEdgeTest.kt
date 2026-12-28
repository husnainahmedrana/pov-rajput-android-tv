package dev.pov.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.google.common.util.concurrent.MoreExecutors
import dev.pov.tv.data.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
class FocusEdgeTest {
    private lateinit var activity: MainActivity
    private lateinit var store: SecureStore

    @Before fun openShell() {
        assumeTrue(DeviceLayout.tv)
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        store = SecureStore(activity)
        ReflectionHelpers.setField(activity, "store", store)
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
    }

    @Implements(CatalogAddons::class, isInAndroidSdk = false)
    class LocalCatalog {
        @Implementation
        @JvmName("load")
        internal fun load() = listOf(CatalogAddon("local", "Local", "https://example.invalid",
            listOf(AddonCatalog("tv", "channels", "Channels"))))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun liveGridLetsTheFocusedChannelDrawOutsideItsRow() {
        activity.getSharedPreferences("pov_live_tv", 0).edit()
            .putString("source", "favourites")
            .putString("favourites", """[{"addon":"local","id":"news","name":"Local News"}]""").apply()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, -1), from(String::class.java, null))

        val card = focus("live:local:news")
        val row = card.parent as ViewGroup
        assertFalse("Live grid clips the focused channel at its row edge", (row.parent as ViewGroup).clipChildren)
    }

    @Test fun personalListsLetTheFocusedPosterDrawOutsideItsList() {
        val tracker = object : Tracker by WeTrakrApi(store) {
            override fun connected() = true
            override fun signedIn() = true
            override fun continueWatching() = emptyList<Pair<PlaybackIdentity, Double>>()
            override fun nextEpisodes() = emptyList<PlaybackIdentity>()
            override fun watchlist(type: String) = emptyList<MediaItemData>()
            override fun lists() = listOf("weekend" to "Weekend")
            override fun listItems(id: String) = listOf(MediaItemData("local-film", "movie", "Island"))
            override fun likedLists() = emptyList<Pair<String, String>>()
        }
        ReflectionHelpers.getField<MutableMap<String, Tracker>>(activity, "trackerApis")[Trackers.WETRAKR] = tracker
        ReflectionHelpers.setField(activity, "worker", MoreExecutors.newDirectExecutorService())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "weTrakrPage")

        val poster = focus("row:Weekend:movie:local-film")
        val list = generateSequence(poster) { it.parent as? View }
            .first { it.getTag(R.id.pov_list_scope) == "playlist:weekend" }
        assertFalse("Personal lists container clips the focused poster at its list edge", (list.parent as ViewGroup).clipChildren)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rankOutlinesFitInLargeAndMediumTilesAtRestAndFocused() {
        val body = ReflectionHelpers.getField<ViewGroup>(activity, "body")
        val items = (1..10).map { MediaItemData("rank-$it", "movie", "Movie $it") }
        val overhangs = mutableListOf<String>()
        val looper = shadowOf(Looper.getMainLooper())
        val settleFocus = Duration.ofMillis(200)
        val previousSize = ThemeSpec.posterSize
        try {
            for (size in listOf("large", "medium")) {
                ThemeSpec.posterSize = size
                body.removeAllViews()
                val focusParking = View(activity).apply { isFocusableInTouchMode = true }
                body.addView(focusParking, ViewGroup.LayoutParams(1, 1))
                ReflectionHelpers.callInstanceMethod<Unit>(activity, "rankedRow",
                    from(String::class.java, "Top 10 Movies"), from(List::class.java, items))
                val root = layout()
                assertTrue(focusParking.requestFocus())
                looper.idleFor(settleFocus)
                for (rank in 1..10) {
                    val tile = root.findViewWithTag<ViewGroup>("top10:movie:rank-$rank")
                    val atRest = leftmostRankInk(tile)
                    if (atRest < 0) overhangs += "$size rank $rank at rest starts at x=$atRest"
                    assertTrue("$size rank $rank took focus", tile.requestFocus())
                    looper.idleFor(settleFocus)
                    val poster = tile.findViewWithTag<View>("rank-poster")
                    assertEquals("$size rank $rank poster zoom", 1.05f, tile.scaleX * poster.scaleX, 0.001f)
                    val focused = leftmostRankInk(tile)
                    if (focused < 0) overhangs += "$size rank $rank focused starts at x=$focused (rest x=$atRest)"
                    assertTrue(focusParking.requestFocus())
                }
            }
        } finally {
            ThemeSpec.posterSize = previousSize
        }
        assertTrue(overhangs.joinToString("\n"), overhangs.isEmpty())
    }

    private fun leftmostRankInk(tile: ViewGroup): Int {
        val number = (0 until tile.childCount).firstNotNullOf { tile.getChildAt(it) as? RankNumberView }
        val padding = number.height / 4
        val width = number.width + 2 * padding
        val height = number.height + 2 * padding
        val pixels = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        // Draw the numeral with its real transforms, outside its normal layer bounds.
        number.draw(Canvas(pixels).apply {
            translate(padding.toFloat(), padding.toFloat())
            concat(tile.matrix)
            translate(number.left.toFloat(), number.top.toFloat())
            concat(number.matrix)
        })
        val ink = IntArray(width * height)
        pixels.getPixels(ink, 0, width, 0, 0, width, height)
        pixels.recycle()
        return ink.indices.asSequence().filter { Color.alpha(ink[it]) > 0 }
            .minOf { it % width } - padding
    }

    private fun layout(): ViewGroup {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val metrics = activity.resources.displayMetrics
        root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        return root
    }

    private fun focus(tag: String): View {
        val root = layout()
        return checkNotNull(root.findViewWithTag<View>(tag)) { "Missing $tag" }.also {
            assertTrue("Measured $tag", it.width > 0 && it.height > 0)
            assertTrue("$tag took focus", it.requestFocus())
        }
    }
}
