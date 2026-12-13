package dev.pov.tv

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pov.tv.data.CatalogApi
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
class FeatureAfterDetailsReturnTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun featureFollowsFocusAfterReturnFromDetails() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val type = MainActivity::class.java
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        fun set(name: String, value: Any?) = field(name).set(activity, value)
        fun get(name: String): Any? = field(name).get(activity)
        fun call(name: String, vararg args: Any?): Any? {
            val method = type.declaredMethods.filter { it.name == name }.single()
            return method.apply { isAccessible = true }.invoke(activity, *args)
        }

        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity)
        scroll.addView(body)
        activity.setContentView(scroll)
        controller.visible()
        // The cold-start Home load must not land on the views built below.
        set("generation", 999)
        set("pageSequence", 999)
        idle()

        set("body", body)
        set("scroller", scroll)
        set("destination", "movie")
        set("publicPreview", true)
        set("store", SecureStore(activity))
        set("theme", ThemeSpec.FLIX)
        set("featurePage", true)
        set("focusController", TvFocusController(body, scroll))
        set("heroBackdrop", FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            addView(ImageView(activity), FrameLayout.LayoutParams(-1, -1))
        })
        set("backdropArt", ImageView(activity))

        fun item(id: String, title: String) = MediaItemData(id, "movie", title, "2024", description = "$title synopsis")
        val first = item("mv-first", "First Film")
        val wildwood = item("mv-wildwood", "Wildwood")
        val beloved = item("mv-beloved", "The Beloved")
        val dreamquil = item("mv-dreamquil", "DreamQuil")

        // Like the Movies page load: the feature shows the first title, then the grid.
        call("streamingHero", first, true, emptyList<MediaItemData>(), true, 0, -1, null)
        set("featureShown", first)

        fun tileFor(row: LinearLayout, media: MediaItemData): View {
            val tile = call("tile", media, null, "", false, null, {}) as View
            row.addView(tile, LinearLayout.LayoutParams(120, 180).apply { rightMargin = 8 })
            return tile
        }
        val row1 = LinearLayout(activity).apply { tag = "media-grid-row" }
        val row2 = LinearLayout(activity).apply { tag = "media-grid-row" }
        body.addView(row1)
        body.addView(row2)
        tileFor(row1, wildwood)
        val belovedTile = tileFor(row2, beloved)
        val dreamquilTile = tileFor(row2, dreamquil)
        idle()

        fun featureTitle() = body.findViewWithTag<TextView>("feature-title")?.text?.toString()

        // Before details: the feature follows the focused poster.
        assertTrue(belovedTile.requestFocus())
        idle()
        assertEquals(beloved, get("featureShown"))
        assertEquals("The Beloved", featureTitle())

        // Open details (the page is retained), then Back restores it.
        val retained = call("retainPage")
        body.removeAllViews()
        set("featureShown", null)
        set("featurePage", false)
        idle()
        type.getDeclaredMethod("restorePage", retained!!.javaClass).apply { isAccessible = true }.invoke(activity, retained)
        idle()
        assertEquals(beloved, get("featureShown"))

        // Back lands focus on the title that was opened; prompt moves must move the feature with focus.
        assertTrue(belovedTile.requestFocus())
        idle()
        assertTrue(dreamquilTile.requestFocus())
        idle()
        assertTrue(dreamquilTile.hasFocus())
        assertEquals(dreamquil, get("featureShown"))
        assertEquals("DreamQuil", featureTitle())
    }

    @Test fun featureFollowsFocusAfterRedrawnReturnFromDetails() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val type = MainActivity::class.java
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        fun set(name: String, value: Any?) = field(name).set(activity, value)
        fun get(name: String): Any? = field(name).get(activity)
        fun call(name: String, vararg args: Any?): Any? {
            val method = type.declaredMethods.filter { it.name == name }.single()
            return method.apply { isAccessible = true }.invoke(activity, *args)
        }

        val year = java.time.Year.now(java.time.ZoneOffset.UTC).value
        fun meta(id: String, name: String) =
            """{"id":"$id","name":"$name","type":"movie","year":"$year","description":"$name synopsis"}"""
        val metas = """{"metas":[${meta("tt0000001", "First Film")},${meta("tt0000002", "Wildwood")},${meta("tt0000003", "The Beloved")},${meta("tt0000004", "DreamQuil")}]}"""
        val fakeCatalog = CatalogApi { address ->
            if (address.contains("/meta/")) org.json.JSONObject("""{"meta":{"id":"tt0000003","name":"The Beloved","type":"movie","year":"$year"}}""")
            else org.json.JSONObject(metas)
        }

        fun findByTag(root: View, tag: String): View? {
            if (root.tag == tag) return root
            if (root is ViewGroup) for (i in 0 until root.childCount) findByTag(root.getChildAt(i), tag)?.let { return it }
            return null
        }

        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity)
        scroll.addView(body)
        activity.setContentView(scroll)
        controller.visible()
        set("generation", 999)
        set("pageSequence", 999)
        idle()

        set("body", body)
        set("scroller", scroll)
        set("destination", "movie")
        set("publicPreview", false)
        set("store", SecureStore(activity))
        set("catalog", fakeCatalog)
        set("theme", ThemeSpec.FLIX)
        set("focusController", TvFocusController(body, scroll, { view -> call("placeFlixRow", view) as Boolean }))
        set("heroBackdrop", FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            addView(ImageView(activity), FrameLayout.LayoutParams(-1, -1))
        })
        set("backdropArt", ImageView(activity))
        // Back from details with no retained page: the Movies page is redrawn and focus returns to The Beloved.
        set("pendingFocus", TvFocusSnapshot("media:movie:tt0000003", 0))

        type.getDeclaredMethod("catalogPage", String::class.java, String::class.java, Int::class.javaPrimitiveType, String::class.java, String::class.java)
            .apply { isAccessible = true }
            .invoke(activity, "movie", "", 0, "", CatalogApi.SORT_FEATURED)

        val belovedTag = "media:movie:tt0000003"
        val dreamquilTag = "media:movie:tt0000004"
        val wildwoodTag = "media:movie:tt0000002"
        var belovedTile: View? = null
        var dreamquilTile: View? = null
        var wildwoodTile: View? = null
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            idle()
            belovedTile = findByTag(body, belovedTag)
            dreamquilTile = findByTag(body, dreamquilTag)
            wildwoodTile = findByTag(body, wildwoodTag)
            if (belovedTile != null && dreamquilTile != null && wildwoodTile != null) break
            Thread.sleep(50)
        }
        assertTrue("grid tiles appear", belovedTile != null && dreamquilTile != null && wildwoodTile != null)
        idle()
        fun featureTitle() = (findByTag(body, "feature-title") as? TextView)?.text?.toString()
        assertEquals("The Beloved", featureTitle())

        // Up, Down, Right in quick succession, as after returning from details.
        assertTrue(wildwoodTile!!.requestFocus())
        assertTrue(belovedTile!!.requestFocus())
        assertTrue(dreamquilTile!!.requestFocus())
        idle()
        assertTrue(dreamquilTile!!.hasFocus())
        assertEquals("DreamQuil", featureTitle())
    }
}
