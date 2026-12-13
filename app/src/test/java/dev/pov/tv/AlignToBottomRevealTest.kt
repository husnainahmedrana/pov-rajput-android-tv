package dev.pov.tv

import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.time.Duration
import java.util.concurrent.ExecutorService

/**
 * Movie details on the Flix TV layout open through alignToBottom, which must
 * run its reveal callback (riseIn) once the page sits at the foot of the
 * screen. The callback used to be lost to a same-named local function, so
 * the parts appeared in their settled positions instead of rising in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class AlignToBottomRevealTest {
    @Test fun `aligned details run their reveal callback exactly once`() {
        val harness = harness()
        try {
            var reveals = 0
            alignToBottom(harness.activity, 0) { reveals++ }
            assertEquals(0f, harness.body.alpha, 0f)
            // Grow the content so a layout pass fires the bottom aligner.
            harness.child.layoutParams = harness.child.layoutParams.apply { height += 40 }
            harness.body.requestLayout()
            layout(harness.activity)
            shadowOf(Looper.getMainLooper()).idle()
            // The 1.2 s fallback must not reveal a second time.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1500))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, reveals)
            assertEquals(1f, harness.body.alpha, 0f)
        } finally {
            shutdown(harness.activity)
        }
    }

    @Test fun `a stale generation never runs the reveal callback`() {
        val harness = harness()
        try {
            var reveals = 0
            alignToBottom(harness.activity, 99) { reveals++ }
            harness.child.layoutParams = harness.child.layoutParams.apply { height += 40 }
            harness.body.requestLayout()
            layout(harness.activity)
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1500))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, reveals)
            assertEquals(0f, harness.body.alpha, 0f)
        } finally {
            shutdown(harness.activity)
        }
    }

    private data class Harness(val activity: MainActivity, val body: LinearLayout, val child: View)

    private fun harness(): Harness {
        // Attach only the browse views. Starting the full activity would fetch Home.
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        activity.setTheme(R.style.AppTheme)
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val child = View(activity)
        body.addView(child, LinearLayout.LayoutParams(-1, 48))
        body.addView(View(activity), LinearLayout.LayoutParams(-1, 32))
        val scroll = ScrollView(activity)
        scroll.addView(body)
        activity.setContentView(scroll)
        controller.visible()
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setField(activity, "body", body)
        ReflectionHelpers.setField(activity, "scroller", scroll)
        layout(activity)
        return Harness(activity, body, child)
    }

    private fun alignToBottom(activity: MainActivity, generation: Int, reveal: () -> Unit) {
        MainActivity::class.java
            .getDeclaredMethod("alignToBottom", Int::class.javaPrimitiveType, Function0::class.java)
            .apply { isAccessible = true }
            .invoke(activity, generation, reveal)
    }

    private fun layout(activity: MainActivity) {
        val root = activity.window.decorView
        val metrics = activity.resources.displayMetrics
        root.measure(
            View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
    }

    private fun shutdown(activity: MainActivity) {
        for (name in listOf("worker", "images")) {
            (MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
                .get(activity) as ExecutorService).shutdownNow()
        }
    }
}
