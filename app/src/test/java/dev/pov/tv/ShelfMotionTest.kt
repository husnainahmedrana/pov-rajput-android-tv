package dev.pov.tv

import android.app.Activity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ShelfMotionTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val strip = HorizontalScrollView(activity)
    private val row = LinearLayout(activity).apply { setPadding(0, 0, 1000, 0) }
    private val cards = List(4) { FrameLayout(activity).apply { addView(View(activity).apply { tag = "expand-layer" }, FrameLayout.LayoutParams(400, -1)) } }
    private val motion = ShelfMotion(strip, row, 4f, 320, LinearInterpolator())
    private fun layout() {
        strip.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY))
        strip.layout(0, 0, 1000, 240)
    }
    private fun wide(index: Int) = cards.forEachIndexed { at, card -> card.layoutParams = LinearLayout.LayoutParams(if (at == index) 400 else 160, 240).apply { rightMargin = 10 } }
    private fun seen(index: Int) = cards[index].let { it.left + it.translationX - strip.scrollX }
    private fun edge(index: Int) = seen(index) + cards[index].width

    private fun setUp() { cards.forEach(row::addView); strip.addView(row); activity.setContentView(strip); wide(0); layout() }
    private fun move() { motion.begin(); wide(1); strip.scrollTo(170, 0); layout(); row.viewTreeObserver.dispatchOnPreDraw() }

    @Test fun `a move starts exactly where the cards were seen and ends on their laid out places`() {
        setUp()
        val places = cards.indices.map { seen(it) to edge(it) }
        move()
        assertTrue(motion.running)
        assertEquals("nothing jumps on the first frame", places, cards.indices.map { seen(it) to edge(it) })
        motion.finish()
        assertFalse(motion.running)
        assertEquals(listOf(-170f to -10f, 0f to 400f, 410f to 570f, 580f to 740f), cards.indices.map { seen(it) to edge(it) })
        assertEquals(listOf(0f, 1f), cards.take(2).map { it.getChildAt(0).alpha })
        assertFalse(cards[1].clipToOutline)
    }

    @Test fun `a second press goes on from where the first had got to`() {
        setUp(); move()
        val places = cards.indices.map { seen(it) to edge(it) }
        motion.begin(); wide(2); strip.scrollTo(340, 0); layout(); row.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(places, cards.indices.map { seen(it) to edge(it) })
        motion.finish()
        assertEquals(0f to 400f, seen(2) to edge(2))
    }
}
