package dev.pov.tv

import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

/** TV-008: timed billboard rotation runs until a directional key puts focus on a banner action. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HeroRotationFreezeTest {
    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        idle()
    }

    @Test fun rotationRunsBeforeInteractionFreezesOnActionsAndResumesWhenFocusLeaves() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val type = MainActivity::class.java
        fun field(name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        fun set(name: String, value: Any?) = field(name).set(activity, value)
        fun get(name: String): Any? = field(name).get(activity)
        fun call(name: String, vararg args: Any?): Any? =
            type.declaredMethods.filter { it.name == name }.single()
                .apply { isAccessible = true }.invoke(activity, *args)

        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(activity)
        scroll.addView(body)
        // A focusable view outside the page body stands in for the rail/menu: leaving the
        // actions for it is where timed rotation resumes.
        val outside = Button(activity)
        val root = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        root.addView(scroll)
        root.addView(outside)
        activity.setContentView(root)
        controller.visible()
        // The cold-start Home load must not land on the views built below.
        set("generation", 999)
        set("pageSequence", 999)
        idle()

        set("body", body)
        set("scroller", scroll)
        set("destination", "home")
        set("isHome", true)
        set("publicPreview", true)
        set("store", SecureStore(activity))
        set("theme", ThemeSpec.FLIX)
        set("featurePage", true)
        // Robolectric's visible() leaves MainActivity.resumed false in this harness (diagnosed
        // from the first failure: the timed step returned on !resumed). On real Home the
        // activity is resumed, which is the state under test.
        set("resumed", true)
        set("focusController", TvFocusController(body, scroll))
        set("heroBackdrop", FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(-1, -1)
            addView(ImageView(activity), FrameLayout.LayoutParams(-1, -1))
        })
        set("backdropArt", ImageView(activity))

        fun item(id: String, title: String) = MediaItemData(id, "movie", title, "2024", description = "$title synopsis")
        val first = item("mv-first", "First Film")
        val second = item("mv-second", "Second Film")
        val third = item("mv-third", "Third Film")
        val rotation = listOf(first, second, third)

        call("streamingHero", first, true, rotation, false, 0, -1, null)

        // A plain button, not a real tile: tile() shows its item in the banner on focus,
        // which would overwrite the rotation tag this test is watching.
        val tile = Button(activity)
        val row = LinearLayout(activity).apply { tag = "media-grid-row" }
        row.addView(tile, LinearLayout.LayoutParams(120, 180))
        body.addView(row)
        idle()
        scroll.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
        scroll.layout(0, 0, 960, 540)
        root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 960, 540)
        idle()

        val hero = body.findViewWithTag<View>("featured-hero")!!
        val actions = hero.findViewWithTag<View>("feature-actions")!!
        val play = (actions as LinearLayout).getChildAt(0)
        fun shownId() = (hero.getTag(R.id.pov_feature_item) as MediaItemData).imdbId
        fun press(code: Int) {
            assertTrue(activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code)))
            activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            idle()
        }

        fun diag(): String {
            val gate = get("heroRotationGate") as HeroRotationGate
            return "resumed=${get("resumed")} featurePage=${get("featurePage")} theme=${get("theme")} " +
                "featureHeroSame=${call("featureHero") === hero} " +
                "findFocus=${body.findFocus()} gateAllowsInActions=${gate.allowsTimedRotation(true)} " +
                "destroyed=${activity.isDestroyed}"
        }

        // Opening Home focuses Play with no key press: idle rotation still runs.
        assertTrue((get("focusController") as TvFocusController).first())
        assertSame(play, body.findFocus())
        assertEquals(first.imdbId, shownId())
        advance(5_100)
        assertEquals(diag(), second.imdbId, shownId())

        // A directional key down to the shelf and back up onto the actions freezes the title:
        // two more intervals pass with no change under the focused action.
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertSame(tile, body.findFocus())
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertSame(play, body.findFocus())
        advance(6_000)
        assertEquals(diag(), second.imdbId, shownId())
        // A still remote: after IDLE_RESUME_MS the banner moves on even with focus on Play.
        advance(5_000)
        assertEquals(diag(), third.imdbId, shownId())

        // Focus leaving the actions (here, outside the page body) resumes timed rotation.
        assertTrue(outside.requestFocus())
        idle()
        assertNull(body.findFocus())
        advance(5_100)
        assertEquals(diag(), first.imdbId, shownId())
    }

    @Test fun gateFreezesOnlyAfterDirectionalInteractionWhileInActions() {
        var now = 1_000L
        val gate = HeroRotationGate { now }
        assertTrue(gate.allowsTimedRotation(focusInActions = true))
        gate.onDirectionalKey()
        assertTrue(!gate.allowsTimedRotation(focusInActions = true))
        assertTrue(gate.allowsTimedRotation(focusInActions = false))
        // A still remote lets the banner move on again.
        now += HeroRotationGate.IDLE_RESUME_MS - 1
        assertTrue(!gate.allowsTimedRotation(focusInActions = true))
        now += 1
        assertTrue(gate.allowsTimedRotation(focusInActions = true))
        gate.onDirectionalKey()
        assertTrue(!gate.allowsTimedRotation(focusInActions = true))
        gate.reset()
        assertTrue(gate.allowsTimedRotation(focusInActions = true))
    }
}
