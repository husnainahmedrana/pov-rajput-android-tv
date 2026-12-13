package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.google.common.util.concurrent.MoreExecutors
import dev.pov.tv.data.*
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

// PR #63: a hidden channel must stay out of Favourites and Search, not only the source grid.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
class HiddenChannelsTest {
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
        activity.getSharedPreferences("pov_live_tv", 0).edit().clear().commit()
    }

    @Implements(CatalogAddons::class, isInAndroidSdk = false)
    class LocalCatalog {
        @Implementation
        @JvmName("load")
        internal fun load() = listOf(CatalogAddon("local", "Local", "https://example.invalid",
            listOf(AddonCatalog("tv", "channels", "Channels"))))
    }

    // The local add-on answers in-process through Net.localAddon, so search reads two canned channels.
    private fun localChannels() {
        Net.localAddon = { url ->
            if (url.contains("/catalog/")) org.json.JSONObject("""{"metas":[{"id":"201","name":"Queue TV 201"},{"id":"202","name":"Queue TV 202"}]}""") else null
        }
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun hiddenFavouriteChannelIsNotShownInFavourites() {
        activity.getSharedPreferences("pov_live_tv", 0).edit()
            .putString("favourites", """[{"addon":"local","id":"201","name":"Queue TV 201"},{"addon":"local","id":"202","name":"Queue TV 202"}]""")
            .putString("hidden-channels:local", "201")
            .commit()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, -2), from(String::class.java, null))

        assertNull("Hidden favourite still shown", findTag("live:local:201"))
        assertNotNull("Visible favourite missing", findTag("live:local:202"))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun hiddenChannelIsNotReturnedBySearch() {
        localChannels()
        activity.getSharedPreferences("pov_live_tv", 0).edit()
            .putString("hidden-channels:local", "201")
            .commit()
        ReflectionHelpers.setField(activity, "worker", MoreExecutors.newDirectExecutorService())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "liveSearchPage", from(String::class.java, "Queue TV 201"))
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertNull("Hidden channel still in search results", findTag("live:local:201"))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun visibleChannelIsStillReturnedBySearch() {
        localChannels()
        ReflectionHelpers.setField(activity, "worker", MoreExecutors.newDirectExecutorService())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "liveSearchPage", from(String::class.java, "Queue TV 202"))
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertNotNull("Visible channel missing from search results", findTag("live:local:202"))
    }

    private fun findTag(tag: String): View? {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        return root.findViewWithTag<View>(tag)
    }
}
