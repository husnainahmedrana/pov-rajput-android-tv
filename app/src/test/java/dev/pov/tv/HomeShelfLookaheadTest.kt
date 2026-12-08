package dev.pov.tv

import android.app.Activity
import android.view.View
import android.widget.LinearLayout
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
