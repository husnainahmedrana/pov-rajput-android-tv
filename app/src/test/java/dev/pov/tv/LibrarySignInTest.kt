package dev.pov.tv

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pov.tv.data.SecureStore
import dev.pov.tv.data.SourceProvider
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

/**
 * With only one library source, Library opens it in place of the source list. Signed out, that path used to
 * show the sign-in dialog over the still blank Library page, so cancelling it (Back) left only the heading:
 * no sign-in control to retry with. The signed-out library page must be shown instead.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class LibrarySignInTest {
    private lateinit var activity: MainActivity
    private lateinit var body: LinearLayout

    @Before fun openShell() {
        assumeTrue(DeviceLayout.tv)
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        activity.getSharedPreferences("pov_accounts_encrypted", 0).edit().clear().commit()
        val scroll = ScrollView(activity)
        body = LinearLayout(activity)
        scroll.addView(body)
        activity.setContentView(scroll)
        fun set(name: String, value: Any) =
            activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        set("theme", ThemeSpec.FLIX)
        set("store", SecureStore(activity))
        set("body", body)
        set("scroller", scroll)
        set("focusController", TvFocusController(body, scroll))
        set("heroBackdrop", FrameLayout(activity))
        set("backdropArt", ImageView(activity))
        set("destination", "library")
        set("backdropDestination", "library")
    }

    @Test fun `only StreamNZB source signed out opens its library page with a sign-in button, not a dialog over a blank page`() {
        val provider = SourceProvider("p1", "RuntimeStreamNZB", "https://nzb.example/token")
        val type = Class.forName("dev.pov.tv.MainActivity\$StreamNzbSource")
        val library = type.getDeclaredConstructor(SourceProvider::class.java, String::class.java, String::class.java)
            .apply { isAccessible = true }
            .newInstance(provider, "https://nzb.example/token", "https://nzb.example")
        callOpen("openStreamNzbLibrary", type, library)

        assertTrue("no sign-in control on the page", texts().contains(activity.getString(R.string.t_sign_in_to_the_streamnzb_library)))
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue("sign-in dialog shown over the page", dialog == null || !dialog.isShowing)
    }

    @Test fun `only AltMount source signed out opens its library page with a connect button, not a dialog over a blank page`() {
        val provider = SourceProvider("p2", "AltMount", "https://alt.example/stremio/token")
        val type = Class.forName("dev.pov.tv.MainActivity\$AltMountSource")
        val library = type.getDeclaredConstructor(SourceProvider::class.java, String::class.java)
            .apply { isAccessible = true }
            .newInstance(provider, "https://alt.example")
        callOpen("openAltMountLibrary", type, library)

        assertTrue("no connect control on the page", texts().contains(activity.getString(R.string.t_connect_the_altmount_library)))
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue("connect dialog shown over the page", dialog == null || !dialog.isShowing)
    }

    private fun callOpen(name: String, libraryType: Class<*>, library: Any) {
        try {
            activity.javaClass.getDeclaredMethod(name, libraryType, Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .invoke(activity, library, true)
        } catch (error: Exception) {
            fail("$name failed: ${error.cause ?: error}")
        }
    }

    private fun texts(): List<String> {
        fun collect(view: View): List<String> = when (view) {
            is TextView -> listOf(view.text.toString())
            is ViewGroup -> (0 until view.childCount).flatMap { collect(view.getChildAt(it)) }
            else -> emptyList()
        }
        return collect(body)
    }
}
