package dev.pov.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShelfDrawingTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun allRankOutlinesFitTheirOwnLayerAtEveryTvPosterHeight() {
        for (height in listOf(144, 159, 192, 210, 225)) {
            for (rank in 1..10) {
                val number = RankNumberView(context, rank.toString(), height, Color.WHITE, Color.RED)
                val width = number.minimumWidth
                number.layout(0, 0, width, height)
                // Draw onto a larger canvas. The actual ink, including antialiasing, must fit
                // inside the hardware layer's allocated rectangle without relying on its clip.
                val margin = 12
                val stride = width + 2 * margin
                val bitmap = Bitmap.createBitmap(stride, height + 2 * margin, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.translate(margin.toFloat(), margin.toFloat())
                number.draw(canvas)
                val pixels = IntArray(stride * bitmap.height)
                bitmap.getPixels(pixels, 0, stride, 0, 0, stride, bitmap.height)
                val visible = pixels.indices.filter { Color.alpha(pixels[it]) > 0 }
                assertTrue("Missing digit $rank at $height", visible.size > height)
                assertTrue("Clipped digit $rank at $height", visible.all {
                    it % stride in margin until margin + width && it / stride in margin until margin + height
                })
            }
        }
    }

    @Test fun pinnedHeroClipsOnlyAboveTheCopyAndKeepsTheFocusedLeftEdge() {
        val body = CullingLinearLayout(context, 0).apply { clipChildren = false; shelfClipTop = 12 }
        val shelf = View(context).apply { setBackgroundColor(Color.RED) }
        body.addView(shelf, LinearLayout.LayoutParams(32, 30))
        body.layout(0, 0, 60, 40)
        shelf.layout(-8, 0, 24, 30)
        val bitmap = Bitmap.createBitmap(90, 40, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.translate(15f, 0f)
        body.draw(canvas)
        assertEquals(Color.TRANSPARENT, bitmap.getPixel(10, 10))
        assertEquals(Color.RED, bitmap.getPixel(10, 18))
    }

    @Test fun lastCardHasVisibleSuccessorsWithoutChangingNavigationOrder() {
        val row = CullingLinearLayout(context, 0).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(0, 0, 160, 0)
        }
        val cards = listOf(Color.RED, Color.BLUE, Color.GREEN).mapIndexed { index, color ->
            View(context).apply {
                setBackgroundColor(color)
                row.addView(this, LinearLayout.LayoutParams(24 + 6 * index, 24).apply { rightMargin = 4 })
            }
        }
        fun layout() {
            row.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(24, View.MeasureSpec.EXACTLY))
            row.layout(0, 0, 300, 24)
        }
        fun pixelAfterLast(): Int {
            val bitmap = Bitmap.createBitmap(128, 24, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.translate(-cards.last().left.toFloat(), 0f)
            row.draw(canvas)
            assertEquals(Color.GREEN, bitmap.getPixel(4, 12))
            return bitmap.getPixel(cards.last().width + 8, 12)
        }
        layout()
        row.wrapAt(cards.last())
        assertEquals(Color.RED, pixelAfterLast())
        assertEquals(cards, (0 until row.childCount).map(row::getChildAt))
        cards.first().visibility = View.GONE
        layout()
        assertEquals(Color.BLUE, pixelAfterLast())
        row.wrapAt(cards[1])
        assertEquals(0f, cards[1].translationX, 0f)
    }

    @Test fun cullingUsesTheScaledCardEdges() {
        val scroller = HorizontalScrollView(context)
        val row = CullingLinearLayout(context, 0)
        val card = View(context).apply { setBackgroundColor(Color.RED) }
        scroller.addView(row)
        row.addView(card, LinearLayout.LayoutParams(40, 24))
        scroller.layout(0, 0, 100, 24)
        row.layout(0, 0, 148, 24)
        card.layout(108, 0, 148, 24)
        card.scaleX = 2f
        val bitmap = Bitmap.createBitmap(100, 24, Bitmap.Config.ARGB_8888)
        row.draw(Canvas(bitmap))
        assertEquals(Color.TRANSPARENT, bitmap.getPixel(87, 12))
        assertEquals(Color.RED, bitmap.getPixel(95, 12))
    }
}
