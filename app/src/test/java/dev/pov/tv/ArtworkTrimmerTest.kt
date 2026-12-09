package dev.pov.tv

import android.app.Activity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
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
class ArtworkTrimmerTest {
    @Test fun deferredSweepLeavesDirectStartsAndReleaseAvailable() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val page = FrameLayout(activity)
            activity.setContentView(page)
            val preparedPoster = ImageView(activity)
            val readyPoster = ImageView(activity)
            page.addView(preparedPoster, 80, 80)
            page.addView(readyPoster, 80, 80)
            val size = View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
            page.measure(size, size)
            page.layout(0, 0, 500, 500)

            var deferred = true
            val trimmer = ArtworkTrimmer(page, deferSweepStarts = { deferred }) { page }
            val starts = mutableListOf<ImageView>()
            for (poster in listOf(preparedPoster, readyPoster)) {
                trimmer.track(poster) {
                    starts.add(poster)
                    trimmer.finished(poster)
                }
            }

            trimmer.pass()
            assertTrue(starts.isEmpty())
            trimmer.prepare(preparedPoster)
            assertEquals(listOf(preparedPoster), starts)
            assertTrue(trimmer.visibleReady(page))
            assertEquals(listOf(preparedPoster, readyPoster), starts)

            preparedPoster.offsetLeftAndRight(4_000)
            trimmer.pass()
            assertFalse(trimmer.wanted(preparedPoster))
            preparedPoster.offsetLeftAndRight(-4_000)
            trimmer.pass()
            assertEquals(listOf(preparedPoster, readyPoster), starts)

            deferred = false
            trimmer.pass()
            assertEquals(listOf(preparedPoster, readyPoster, preparedPoster), starts)
        }
    }

    @Test fun pinnedHomeSweepSkipsHiddenShelfButExplicitLookaheadCanStartIt() {
        Robolectric.buildActivity(Activity::class.java).setup().use { controller ->
            val activity = controller.get()
            val page = FrameLayout(activity)
            activity.setContentView(page)
            val hiddenShelf = FrameLayout(activity).apply { alpha = 0f }
            val tile = FrameLayout(activity)
            val hiddenPoster = ImageView(activity)
            val visiblePoster = ImageView(activity)
            page.addView(hiddenShelf)
            hiddenShelf.addView(tile)
            tile.addView(hiddenPoster, 80, 80)
            page.addView(visiblePoster, 80, 80)
            val size = View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
            page.measure(size, size)
            page.layout(0, 0, 500, 500)

            val trimmer = ArtworkTrimmer(page) { page }
            var hiddenStarts = 0
            var visibleStarts = 0
            trimmer.track(hiddenPoster) {
                hiddenStarts++
                trimmer.finished(hiddenPoster)
            }
            trimmer.track(visiblePoster) {
                visibleStarts++
                trimmer.finished(visiblePoster)
            }

            trimmer.pass()
            assertEquals(1, visibleStarts)
            assertEquals(0, hiddenStarts)
            assertTrue(trimmer.visibleReady(page))
            assertEquals(0, hiddenStarts)

            trimmer.prepare(tile)
            assertEquals(1, hiddenStarts)
            trimmer.pass()
            assertEquals(1, hiddenStarts)
        }
    }
}
