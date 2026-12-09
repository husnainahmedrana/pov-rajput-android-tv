package dev.pov.tv

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HomeShelfLookaheadTest {
    @Test fun secondForwardShelfStaysSeparateFromReversalAtTheBoundary() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            val scroll = ScrollView(activity).apply { addView(body) }
            activity.setContentView(scroll)
            val cards = List(4) { View(activity).apply { isFocusable = true; body.addView(this) } }
            val focus = TvFocusController(body, scroll)

            val down = focus.verticalNeighbours(cards[1], View.FOCUS_RIGHT, depth = 2)
            assertEquals(listOf(cards[2], cards[3]), down.forward)
            assertEquals(cards[0], down.reverse)
            val atBottom = focus.verticalNeighbours(cards[2], View.FOCUS_DOWN, depth = 2)
            assertEquals(listOf(cards[3]), atBottom.forward)
            assertEquals(cards[1], atBottom.reverse)
            val up = focus.verticalNeighbours(cards[2], View.FOCUS_UP, depth = 2)
            assertEquals(listOf(cards[1], cards[0]), up.forward)
            assertEquals(cards[3], up.reverse)
        }
    }

    @Test fun seeAllWarmsSecondForwardShelfAfterImmediateMovesAndReversals() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val wrap = View(activity)
            val left = View(activity)
            val deeperLeft = View(activity)
            val nextShelf = View(activity)
            val reverseShelf = View(activity)
            val secondShelf = View(activity)
            val horizontal = listOf(wrap, left, deeperLeft)
            val vertical = listOf(nextShelf, reverseShelf)

            val candidates = seeAllLookahead(horizontal, vertical, secondShelf)
            assertEquals(listOf(wrap, nextShelf), candidates.take(2))
            assertEquals(listOf(wrap, nextShelf, left, reverseShelf), candidates.take(4))
            assertEquals(listOf(wrap, nextShelf, left, reverseShelf, secondShelf, deeperLeft), candidates)
            assertEquals(listOf(wrap, nextShelf, left, reverseShelf, deeperLeft),
                seeAllLookahead(horizontal, vertical, null))
        }
    }

    @Test fun posterTailWarmsTheWrapAndReversalAlongsideTheNextTitle() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val row = LinearLayout(activity)
            activity.setContentView(row)
            fun child(title: Boolean = true) = View(activity).apply {
                isFocusable = true
                if (title) setTag(R.id.pov_tile_item, true)
                row.addView(this)
            }

            val first = child()
            repeat(5) { child() }
            val prior = child()
            val penultimate = child()
            child().isEnabled = false
            child().visibility = View.GONE
            val last = child()
            val seeAll = child(title = false)

            assertEquals(listOf(last, prior, first),
                row.posterShelfTailCards(penultimate, View.FOCUS_RIGHT, depth = 2))
            assertEquals(listOf(first, penultimate, prior),
                row.posterShelfTailCards(last, View.FOCUS_RIGHT, depth = 2))
            assertEquals(listOf(first, last, penultimate),
                row.posterShelfTailCards(seeAll, View.FOCUS_RIGHT, depth = 2))
            assertEquals(listOf(last, first, penultimate),
                row.posterShelfTailCards(seeAll, View.FOCUS_LEFT, depth = 2))
            assertNull(row.posterShelfTailCards(first, View.FOCUS_RIGHT, depth = 2))
        }
    }
}
