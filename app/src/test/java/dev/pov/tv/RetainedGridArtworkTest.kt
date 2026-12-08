package dev.pov.tv

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.util.LruCache
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class RetainedGridArtworkTest {
    @Test fun backFromDetailsRestoresTheVisiblePosterBeforeReload() {
        // Attach only the browse views. Starting the full activity would also fetch the Home catalog.
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val body = LinearLayout(activity)
        val grid = FrameLayout(activity)
        val visible = ImageView(activity)
        val outside = ImageView(activity)
        grid.addView(visible, FrameLayout.LayoutParams(64, 96))
        grid.addView(outside, FrameLayout.LayoutParams(64, 96).apply { leftMargin = 240 })
        body.addView(grid, LinearLayout.LayoutParams(160, 100))
        val scroll = ScrollView(activity)
        scroll.addView(body)
        activity.setContentView(scroll)
        controller.visible()
        shadowOf(Looper.getMainLooper()).idle()

        val type = MainActivity::class.java
        fun set(name: String, value: Any) = type.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
        set("body", body)
        set("destination", "movie")
        set("publicPreview", true)
        set("store", SecureStore(activity))
        set("focusController", TvFocusController(body, scroll))
        set("heroBackdrop", FrameLayout(activity).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) })
        set("backdropArt", ImageView(activity))

        @Suppress("UNCHECKED_CAST")
        val cache = type.getDeclaredField("bitmapCache").apply { isAccessible = true }.get(activity) as LruCache<String, Bitmap>
        val posterImage = type.declaredMethods.single { it.name == "posterImage" }.apply { isAccessible = true }
        val trimmer = type.getDeclaredMethod("getArtworkTrimmer").apply { isAccessible = true }.invoke(activity) as ArtworkTrimmer
        val address = "https://example.invalid/poster"
        val bitmap = Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888)
        cache.put("$address|64x96", bitmap)
        for (view in listOf(visible, outside)) posterImage.invoke(activity, view, "", "movie", address, false)
        trimmer.pass()
        val original = visible.drawable as BitmapDrawable
        assertSame(bitmap, original.bitmap)
        assertSame(bitmap, (outside.drawable as BitmapDrawable).bitmap) // Preloaded beyond the clipped edge.

        val retained = type.getDeclaredMethod("retainPage").apply { isAccessible = true }.invoke(activity)
        body.removeAllViews()
        trimmer.pass()
        cache.evictAll()
        assertNull(visible.drawable)
        assertNull(outside.drawable)

        type.getDeclaredMethod("restorePage", retained.javaClass).apply { isAccessible = true }.invoke(activity, retained)
        // Before another layout, trim pass or decode, Back should show the original drawable.
        assertSame(original, visible.drawable)
        assertNull(outside.drawable)
    }
}
