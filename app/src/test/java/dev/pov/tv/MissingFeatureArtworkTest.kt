package dev.pov.tv

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.pov.tv.data.MediaItemData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercise the production publish callback on a shelf item with no available image address. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MissingFeatureArtworkTest {
    @Test fun absentBackdropAndPosterPublishTheSelectedCopyOnNeutral() {
        assumeTrue(DeviceLayout.tv)
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        fun set(name: String, value: Any) {
            activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        }
        val body = LinearLayout(activity)
        val hero = FrameLayout(activity).apply { tag = "featured-hero" }
        body.addView(hero)
        val overlay = FrameLayout(activity)
        val copy = LinearLayout(activity).apply { tag = "feature-copy" }
        val logo = ImageView(activity)
        copy.addView(logo)
        fun text(id: String) = TextView(activity).apply { tag = id; copy.addView(this) }
        val title = text("feature-title")
        text("feature-meta")
        val description = text("feature-description")
        overlay.addView(copy)
        val art = ImageView(activity).apply {
            setImageDrawable(ColorDrawable(Color.RED))
            tag = "previous"
            setTag(R.id.pov_backdrop_key, "backdrop-corner:previous")
        }
        set("body", body)
        set("featurePage", true)
        set("isHome", true)
        set("homeHeroOverlay", overlay)
        set("backdropArt", art)
        val incoming = MediaItemData("local-title", "movie", "Offline title", poster = "missing-poster",
            background = "missing-backdrop", description = "Selected synopsis")
        var releases = 0
        val selected = { true }
        val ready: () -> Unit = { releases++ }
        activity.javaClass.getDeclaredMethod("showHomeFeature", FrameLayout::class.java, MediaItemData::class.java,
            View::class.java, Function0::class.java, Function0::class.java).apply { isAccessible = true }
            .invoke(activity, hero, incoming, null, selected, ready)
        assertEquals(1, releases)
        assertSame(incoming, hero.getTag(R.id.pov_feature_item))
        assertEquals("Offline title", title.text.toString())
        assertEquals(View.VISIBLE, title.visibility)
        assertEquals("Selected synopsis", description.text.toString())
        assertNull(art.drawable)
        assertNull(art.tag)
        assertNull(art.getTag(R.id.pov_backdrop_key))
    }
}
