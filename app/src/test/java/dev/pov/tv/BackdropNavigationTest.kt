package dev.pov.tv

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.util.LruCache
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BackdropNavigationTest {
    private val activity = Robolectric.buildActivity(MainActivity::class.java).get()
    private val art = ImageView(activity)
    private val previous = "https://example.invalid/previous"
    private val selected = "https://example.invalid/selected"

    private fun set(name: String, value: Any) {
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }

    init {
        org.junit.Assume.assumeTrue(DeviceLayout.tv)
        set("theme", ThemeSpec.FLIX)
        set("backdropArt", art)
        set("heroBackdrop", FrameLayout(activity).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) })
        art.tag = previous
        art.setTag(R.id.pov_backdrop_key, "backdrop-corner:$previous")
        art.setImageBitmap(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
    }

    private fun load(address: String) {
        val image = activity.javaClass.declaredMethods.single { it.name == "image" }
        image.isAccessible = true
        // Leave all optional callbacks unset, as when the page requests its backdrop directly.
        val arguments = arrayOf<Any?>(art, address, false, true, false).copyOf(image.parameterTypes.size)
        image.invoke(activity, *arguments)
    }

    @Test fun postersComeInTheCardsSizeWhateverSizeTheListNames() {
        val thumbnail = activity.javaClass.getDeclaredMethod("thumbnail", String::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        fun small(size: String, wide: Boolean = false) = thumbnail.invoke(activity, "https://image.tmdb.org/t/p/$size/a.jpg", wide)
        // Nothing chosen: Fast.
        assertEquals("https://image.tmdb.org/t/p/w185/a.jpg", small("w500"))
        assertEquals("https://image.tmdb.org/t/p/w300/a.jpg", small("original", wide = true))
        set("posterQuality", "")
        for (size in listOf("w600_and_h900_bestv2", "w500", "original", "w342")) assertEquals("https://image.tmdb.org/t/p/w342/a.jpg", small(size))
        assertEquals("https://image.tmdb.org/t/p/w185/a.jpg", small("w185"))
        assertEquals("https://image.tmdb.org/t/p/h632/a.jpg", small("h632"))
        assertEquals("https://image.tmdb.org/t/p/w780/a.jpg", small("w1920_and_h800_multi_faces", wide = true))
    }

    @Test fun cachedDetailsForAnotherTitleNeverBlendsThePreviousFeature() {
        @Suppress("UNCHECKED_CAST")
        val cache = activity.javaClass.getDeclaredField("bitmapCache").apply { isAccessible = true }
            .get(activity) as LruCache<String, Bitmap>
        val incoming = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        cache.put("backdrop:$selected", incoming)
        load(selected)
        assertSame(incoming, (art.drawable as? BitmapDrawable)?.bitmap)
        assertEquals("backdrop:$selected", art.getTag(R.id.pov_backdrop_key))
    }

    @Test fun switchingFromShowsToAnimeClearsTheBackdropBeforeAnimeHasAnyArtwork() {
        val body = LinearLayout(activity)
        val scroll = ScrollView(activity).apply { addView(body) }
        set("body", body)
        set("scroller", scroll)
        set("focusController", TvFocusController(body, scroll))
        val page = activity.javaClass.getDeclaredMethod("page", String::class.java, String::class.java)
            .apply { isAccessible = true }
        set("destination", "series")
        page.invoke(activity, "", "")
        art.tag = previous
        art.setTag(R.id.pov_backdrop_key, "backdrop-corner:$previous")
        art.setImageBitmap(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        set("destination", "anime")
        page.invoke(activity, "", "")
        assertNull(art.drawable)
        assertNull(art.tag)
        assertNull(art.getTag(R.id.pov_backdrop_key))
    }

    @Test fun emptyAddressClearsBothTheOldImageAndItsIdentity() {
        load("")
        assertNull(art.drawable)
        assertNull(art.tag)
        assertNull(art.getTag(R.id.pov_backdrop_key))
    }
}
