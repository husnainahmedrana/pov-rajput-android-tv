package dev.pov.tv

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** ◀/▶ on a shelf finds the same card as the page-wide search, from the shelf alone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ShelfStepTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(activity).apply { addView(body) }
    private val controller = TvFocusController(body, scroll)
    private fun card() = FrameLayout(activity).apply { isFocusable = true; isFocusableInTouchMode = true }
    private fun shelf(count: Int): List<View> {
        val row = LinearLayout(activity); val cards = List(count) { card() }
        cards.forEach { row.addView(it, LinearLayout.LayoutParams(100, 150)) }
        body.addView(HorizontalScrollView(activity).apply { isFocusable = false; addView(row) }, LinearLayout.LayoutParams(-1, 150))
        return cards
    }
    private fun lay() {
        if (scroll.parent == null) activity.setContentView(scroll)
        scroll.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY))
        scroll.layout(0, 0, 1920, 1080)
    }

    @Test fun theNeighbourIsTheOneThePageSearchFinds() {
        shelf(4); val cards = shelf(5); shelf(4); lay()
        cards.forEachIndexed { index, card ->
            assertTrue(card.requestFocus())
            assertSame(cards.getOrNull(index + 1), controller.beside(View.FOCUS_RIGHT))
            assertSame(cards.getOrNull(index - 1), controller.beside(View.FOCUS_LEFT))
            assertSame(controller.next(View.FOCUS_RIGHT), controller.beside(View.FOCUS_RIGHT))
            assertSame(controller.next(View.FOCUS_LEFT), controller.beside(View.FOCUS_LEFT))
        }
        assertNull(controller.beside(View.FOCUS_DOWN))
    }

    @Test fun upAndDownReachTheSameCardAsThePageSearch() {
        val shelves = List(4) { shelf(4) }
        body.addView(LinearLayout(activity).apply { addView(card(), 100, 50); addView(card(), 100, 50) })
        shelves[2].forEach { it.visibility = View.GONE }; shelves[3][0].visibility = View.GONE; lay()
        var moved = 0
        for (from in listOf(shelves[0], shelves[1], shelves[3])) for (direction in listOf(View.FOCUS_DOWN, View.FOCUS_UP)) {
            val start = from[2]; start.requestFocus()
            val expected = controller.next(direction)
            val stepped = controller.stepShelf(direction)
            // The ends, and the buttons below the last shelf, are left to the full rules.
            if (expected == null || expected.parent.parent !is HorizontalScrollView) { assertFalse(stepped); assertTrue(start.isFocused) }
            else { assertTrue(stepped); assertTrue(expected.isFocused); moved++ }
        }
        assertEquals(4, moved)
    }

    /** Bug #25 (0.4.43): a link above the focused one moving below it was added one place past the end. */
    @Test fun everyNewOrderOfTheLinksIsReachedWithoutTakingOutTheFocusedOne() {
        val list = LinearLayout(activity); val rows = List(6) { View(activity) }
        val random = java.util.Random(25)
        val orders = List(3_000) { rows.shuffled(random) to rows[random.nextInt(6)] } + ((rows - rows[4] + rows[4]) to rows[5])
        for ((order, focused) in orders) {
            list.removeAllViews()
            // Some rows are new to the list, the focused one never is.
            rows.filter { it === focused || random.nextInt(5) > 0 }.forEach(list::addView)
            placeInOrder(list, order, focused) { view, index, _ -> assertNotSame(focused, view); list.addView(view, index) }
            assertEquals(order, List(list.childCount, list::getChildAt))
        }
        placeInOrder(list, rows, null) { view, index, _ -> list.addView(view, index) }
        assertEquals(rows, List(list.childCount, list::getChildAt))
    }

    @Test fun removedCardsAreSteppedOver() {
        val cards = shelf(4); cards[1].visibility = View.GONE; lay()
        cards[0].requestFocus()
        assertSame(cards[2], controller.beside(View.FOCUS_RIGHT))
        cards[2].requestFocus()
        assertSame(cards[0], controller.beside(View.FOCUS_LEFT))
    }

    @Test fun offAShelfOrBesideAnUnusualCardThePageSearchDecides() {
        val plain = LinearLayout(activity); val button = card(); plain.addView(button, 100, 50); plain.addView(card(), 100, 50); body.addView(plain)
        val cards = shelf(3)
        (cards[1] as ViewGroup).apply { isFocusable = false; addView(card(), 50, 50) }
        lay()
        button.requestFocus(); assertNull(controller.beside(View.FOCUS_RIGHT))
        cards[0].requestFocus(); assertNull(controller.beside(View.FOCUS_RIGHT))
    }
}
