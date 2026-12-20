package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import dev.pov.tv.data.AddonCatalog
import dev.pov.tv.data.AddonContent
import dev.pov.tv.data.CatalogAddon
import dev.pov.tv.data.CatalogAddons
import dev.pov.tv.data.SecureStore
import org.json.JSONArray
import org.json.JSONObject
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Regression for the late "more channels" bug: asking for Alpha's next page, switching to Beta before the
 * answer arrives, then releasing it must not put Alpha's channels under Beta. The page switch only bumps the
 * in-page load counter (the page generation is unchanged), so the grid filler has to check that counter too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class LiveChannelLatePageTest {
    private lateinit var activity: MainActivity
    private val alphaFirst = CountDownLatch(1)
    private val alphaPage2Started = CountDownLatch(1)
    private val alphaReleased = CountDownLatch(1)
    private val alphaPage2Returned = CountDownLatch(1)
    private val betaFetched = CountDownLatch(1)
    @Volatile private var blockAlphaPage2 = true

    @Implements(CatalogAddons::class, isInAndroidSdk = false)
    class LocalCatalog {
        @Implementation
        @JvmName("load")
        internal fun load() = listOf(CatalogAddon("local", "Local", "https://example.invalid",
            listOf(AddonCatalog("tv", "channels", "Channels", genres = listOf("Alpha", "Beta"), needsGenre = true))))
    }

    @Before fun openShell() {
        assumeTrue(DeviceLayout.tv)
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
        // Swap the lazy add-on content for a fake whose Alpha page 2 answers only when released.
        val fake = AddonContent { url -> fetch(url) }
        MainActivity::class.java.getDeclaredField("addonContent\$delegate").apply { isAccessible = true }
            .set(activity, lazyOf(fake))
    }

    private fun fetch(url: String): JSONObject = when {
        url.contains("genre=Alpha") && url.contains("skip=") -> {
            alphaPage2Started.countDown()
            if (blockAlphaPage2) alphaReleased.await(15, TimeUnit.SECONDS)
            alphaPage2Returned.countDown()
            pageJson("alpha-101", "alpha-102")
        }
        url.contains("genre=Alpha") -> { alphaFirst.countDown(); pageJson("alpha-1", "alpha-2") }
        url.contains("genre=Beta") && url.contains("skip=") -> pageJson("beta-251")
        url.contains("genre=Beta") -> { betaFetched.countDown(); pageJson("beta-249", "beta-250") }
        else -> pageJson()
    }

    private fun pageJson(vararg ids: String) = JSONObject().put("metas", JSONArray(
        ids.map { JSONObject().put("id", it).put("name", "Channel $it").put("type", "tv") }))

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun lateMorePageForOldCategoryDoesNotLandUnderNewCategory() {
        try {
            openLive()
            await(alphaFirst, "Alpha first page")
            awaitShown("live:local:alpha-1")

            byTag("live-more").performClick()
            await(alphaPage2Started, "Alpha page 2 asked for")

            byTag("live-genre:Beta").performClick()
            await(betaFetched, "Beta first page")
            awaitShown("live:local:beta-249")
            assertFalse("Alpha grid replaced", tags().contains("live:local:alpha-1"))

            alphaReleased.countDown()
            await(alphaPage2Returned, "late Alpha page 2")
            settle()

            val shown = tags()
            assertFalse("Late Alpha page 2 under Beta", shown.any { it.startsWith("live:local:alpha") })
            assertTrue("Beta still shown", shown.contains("live:local:beta-249") && shown.contains("live:local:beta-250"))
            assertEquals("Only Beta's More button remains", 1, shown.count { it == "live-more" })
        } finally {
            alphaReleased.countDown()
        }
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun morePageStillLoadsWhenCategoryUnchanged() {
        blockAlphaPage2 = false
        openLive()
        await(alphaFirst, "Alpha first page")
        awaitShown("live:local:alpha-1")

        byTag("live-more").performClick()
        await(alphaPage2Returned, "Alpha page 2")
        awaitShown("live:local:alpha-101")

        val shown = tags()
        assertTrue("Second page appended on the same category",
            shown.contains("live:local:alpha-101") && shown.contains("live:local:alpha-102"))
    }

    private fun openLive() {
        // These tests cover the cards page, which the TV opens only when Cards was picked (Browse is the default).
        activity.getSharedPreferences("pov_live_tv", 0).edit().putBoolean("cards-view:local", true).apply()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, -1), from(String::class.java, null))
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun await(latch: CountDownLatch, what: String) =
        assertTrue("$what arrived", latch.await(15, TimeUnit.SECONDS))

    // A fetch latch fires before the worker posts its UI render, so poll the looper until the card appears.
    private fun awaitShown(tag: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            idle()
            if (tags().contains(tag)) return
            Thread.sleep(10)
        }
        org.junit.Assert.fail("$tag never shown; tags=${tags()}")
    }

    // Give a posted-but-invisible callback (the dropped late page) time to run before asserting absence.
    private fun settle() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            idle()
            Thread.sleep(10)
        }
    }

    private fun root(): ViewGroup = activity.findViewById(android.R.id.content)

    private fun byTag(tag: String): View = checkNotNull(root().findViewWithTag<View>(tag)) { "Missing $tag" }

    private fun tags(): List<String> {
        val out = mutableListOf<String>()
        fun walk(view: View) {
            (view.tag as? String)?.let(out::add)
            if (view is ViewGroup) for (index in 0 until view.childCount) walk(view.getChildAt(index))
        }
        walk(root())
        return out
    }
}
