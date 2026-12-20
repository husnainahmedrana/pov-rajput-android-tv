package dev.pov.tv

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import dev.pov.tv.data.*
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

/**
 * PR #58: with only one live source enabled, Favourite channels was a trap. The source
 * chips were only drawn for more than one source, and OK on the already-selected
 * Favourite channels chip did nothing, so the page could not be left. Saved source
 * "favourites" also reopened the trap on every return to Live TV.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
class LiveFavouritesTest {
    private lateinit var activity: MainActivity

    @Implements(CatalogAddons::class, isInAndroidSdk = false)
    class LocalCatalog {
        @Implementation
        @JvmName("load")
        internal fun load() = listOf(CatalogAddon("local", "Local", "https://example.invalid",
            listOf(AddonCatalog("tv", "channels", "Channels"))))
    }

    /** Drops channel loads instead of calling the network; chip state changes stay synchronous. */
    private class DroppingExecutor : AbstractExecutorService() {
        override fun execute(command: Runnable) = Unit
        override fun shutdown() = Unit
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    @Before fun openShell() {
        assumeTrue(DeviceLayout.tv)
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        val store = SecureStore(activity)
        ReflectionHelpers.setField(activity, "store", store)
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.setField(activity, "worker", DroppingExecutor())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
    }

    @After fun cleanup() { activity.finish() }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun favouritesPageWithOneSourceShowsTheSourceChip() {
        openLive("favourites")
        assertTrue("Favourites starts selected", chipText("live-favourites").startsWith("●"))
        assertNotNull("One source must still offer its chip to leave Favourites",
            tagView("live-source:local"))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun okOnSelectedFavouritesReturnsToTheOnlySource() {
        openLive("favourites")
        tagView("live-favourites").performClick()
        assertFalse("Favourites no longer selected after OK on it",
            chipText("live-favourites").startsWith("●"))
        assertTrue("The only source is selected after leaving Favourites",
            chipText("live-source:local").startsWith("●"))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun enteringAndLeavingFavouritesInOneVisitReturnsToTheSource() {
        openLive("local:channels")
        tagView("live-favourites").performClick()
        assertTrue("Favourites selected after entering it", chipText("live-favourites").startsWith("●"))
        tagView("live-favourites").performClick()
        assertFalse("OK on selected Favourites leaves it in the same visit",
            chipText("live-favourites").startsWith("●"))
        assertTrue("Back on the only source", chipText("live-source:local").startsWith("●"))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun sourcePageWithAFavouriteShowsTheSourceChip() {
        openLive("local:channels")
        assertNotNull("Source chip is shown when Favourites holds a channel from it",
            tagView("live-source:local"))
        assertTrue("Source starts selected", chipText("live-source:local").startsWith("●"))
    }

    private fun openLive(savedSource: String) {
        activity.getSharedPreferences("pov_live_tv", 0).edit()
            .putString("source", savedSource)
            .putString("favourites", """[{"addon":"local","id":"201","name":"Channel 201"}]""")
            // The cards page (the TV opens Browse unless Cards was picked).
            .putBoolean("cards-view:local", true)
            .apply()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, -1), from(String::class.java, null))
    }

    private fun tagView(tag: String): View {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        return checkNotNull(root.findViewWithTag<View>(tag)) { "Missing $tag" }
    }

    private fun chipText(tag: String) = (tagView(tag) as TextView).text.toString()
}
