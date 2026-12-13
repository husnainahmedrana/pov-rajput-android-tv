package dev.pov.tv

import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import com.google.common.util.concurrent.MoreExecutors
import dev.pov.tv.data.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

/**
 * PR #45: a hidden channel must be bring-back-able from the Cards view even when the
 * source has only a short category list (QueueIPTV: Alpha and Beta), where the category
 * picker that normally carries "Hidden channels" is never shown. A card for an already
 * hidden channel (on a card drawn before the hide) must offer Show, not Hide again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
class HiddenChannelsRestoreTest {
    private lateinit var activity: MainActivity

    @Before fun openShell() {
        assumeTrue(DeviceLayout.tv)
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.setField(activity, "worker", MoreExecutors.newDirectExecutorService())
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
        prefs().edit().clear().apply()
    }

    @Implements(CatalogAddons::class, isInAndroidSdk = false)
    class LocalCatalog {
        @Implementation
        @JvmName("load")
        internal fun load() = listOf(CatalogAddon("local", "Local", "https://example.invalid",
            listOf(AddonCatalog("tv", "channels", "QueueIPTV", genres = listOf("Alpha", "Beta")))))
    }

    private fun prefs() = activity.getSharedPreferences("pov_live_tv", 0)

    private fun root(): ViewGroup = activity.findViewById(android.R.id.content)

    private fun openSource() {
        prefs().edit().putString("source", "local:channels")
            .putString("hidden-channels:local", "queue-tv-201")
            .putString("hidden-channel-names:local", """{"queue-tv-201":"Queue TV 201"}""").apply()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, 0), from(String::class.java, null))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun shortCategoryListCardsViewOffersHiddenChannelsButton() {
        openSource()

        val button = root().findViewWithTag<View>("live-hidden-channels")
        assertNotNull("Cards view with a short category list offers no way back to a hidden channel", button)
        assertEquals(activity.getString(R.string.live_hidden_channels, 1), (button as TextView).text.toString())

        // The button lists the hidden channel, and picking it shows the channel again.
        button.performClick()
        val dialog = ShadowDialog.getLatestDialog()
        assertTrue("Hidden channels list did not open", dialog.isShowing)
        val list = findList(dialog.window?.decorView ?: throw AssertionError("No dialog window"))
        assertEquals("Queue TV 201", list.adapter.getItem(0).toString())
        list.performItemClick(null, 0, list.adapter.getItemId(0))
        assertFalse("Picking the hidden channel did not show it again",
            (prefs().getString("hidden-channels:local", "") ?: "").contains("queue-tv-201"))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun noHiddenChannelsNoButton() {
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, 0), from(String::class.java, null))

        assertNull(root().findViewWithTag<View>("live-hidden-channels"))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun hiddenChannelCardOffersShowNotHideAgain() {
        // Open Favourites explicitly (LIVE_FAVOURITES = -2). The default route falls back
        // to the first source and saves it when every favourite is hidden.
        prefs().edit().putString("source", "favourites")
            .putString("favourites", """[{"addon":"local","id":"queue-tv-201","name":"Queue TV 201"}]""")
            .putString("hidden-channels:local", "queue-tv-201").apply()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, -2), from(String::class.java, null))

        val tag = "live:local:queue-tv-201"
        assertNull("Hidden channels must stay out of Favourites", root().findViewWithTag<View>(tag))
        assertTrue(prefs().getString("favourites", "").orEmpty().contains("queue-tv-201"))

        // Restoring it brings the stored favourite back. A card already on screen can
        // outlive a later hide, so the hold menu checks the current preference.
        prefs().edit().remove("hidden-channels:local").apply()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, -2), from(String::class.java, null))
        val card = checkNotNull(root().findViewWithTag<View>(tag)) { "Missing restored favourite" }
        prefs().edit().putString("hidden-channels:local", "queue-tv-201").apply()
        assertTrue(card.performLongClick())
        val show = holdOption(2)
        assertEquals(activity.getString(R.string.live_show_channel), show.text.toString())

        show.performClick()
        assertFalse("Show channel did not unhide the channel",
            (prefs().getString("hidden-channels:local", "") ?: "").contains("queue-tv-201"))
    }

    @Test
    @Config(shadows = [LocalCatalog::class], instrumentedPackages = ["dev.pov.tv.data"])
    fun visibleChannelCardOffersHide() {
        prefs().edit().putString("source", "favourites")
            .putString("favourites", """[{"addon":"local","id":"news-1","name":"News One"}]""").apply()
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "livePage",
            from(Int::class.javaPrimitiveType, -1), from(String::class.java, null))

        val card = checkNotNull(root().findViewWithTag<View>("live:local:news-1")) { "Missing favourite card" }
        assertTrue(card.performLongClick())
        assertEquals(activity.getString(R.string.live_hide_channel), holdOption(2).text.toString())
    }

    private fun holdOption(index: Int): TextView {
        val dialog = ShadowDialog.getLatestDialog()
        val decor = dialog.window?.decorView ?: throw AssertionError("No hold menu window")
        return decor.findViewWithTag<TextView>("pov_hold_option_$index")
            ?: throw AssertionError("Missing hold option $index")
    }

    private fun findList(view: View): ListView {
        if (view is ListView) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) {
            try {
                return findList(view.getChildAt(i))
            } catch (_: AssertionError) {
            }
        }
        throw AssertionError("No ListView in dialog")
    }
}
