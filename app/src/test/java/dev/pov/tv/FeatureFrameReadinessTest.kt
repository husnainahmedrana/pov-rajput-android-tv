package dev.pov.tv

import android.view.View
import android.view.ViewTreeObserver
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class FeatureFrameReadinessTest {
    private val activity = Robolectric.buildActivity(MainActivity::class.java).get()

    private fun set(name: String, value: Any) {
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }

    @Test fun openRailCanDrawWithoutRevealingAnIncompleteTab() {
        org.junit.Assume.assumeTrue(DeviceLayout.tv)
        set("theme", ThemeSpec.FLIX)
        val hero = FrameLayout(activity).apply { tag = "featured-hero" }
        val body = LinearLayout(activity).apply { addView(hero) }
        val scroll = ScrollView(activity).apply { addView(body) }
        val overlay = FrameLayout(activity)
        val backdrop = FrameLayout(activity)
        set("body", body)
        set("scroller", scroll)
        set("homeHeroOverlay", overlay)
        set("heroBackdrop", backdrop)
        set("featurePage", true)
        set("featureFramePending", true)
        set("featureArtPending", true)
        set("railExpanded", true)
        val preDraw = activity.javaClass.getDeclaredField("pinHomeViewport").apply { isAccessible = true }
            .get(activity) as ViewTreeObserver.OnPreDrawListener
        assertEquals(true, preDraw.onPreDraw())
        val layers = listOf(scroll, overlay, backdrop)
        for (layer in layers) assertEquals(0f, layer.alpha, 0f)

        set("railExpanded", false)
        assertEquals(false, preDraw.onPreDraw())
        set("featureArtPending", false)
        val size = View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        for (layer in layers) { layer.measure(size, size); layer.layout(0, 0, 500, 500) }
        assertEquals(true, preDraw.onPreDraw())
        for (layer in layers) assertEquals(1f, layer.alpha, 0f)
    }
}
