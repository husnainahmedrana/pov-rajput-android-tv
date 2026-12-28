package dev.pov.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.widget.FrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-television-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SeekFilmStripTest {
    private val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
    private val strip = SeekFilmStrip(activity, Color.RED).also { activity.setContentView(it, FrameLayout.LayoutParams(1920, it.fullHeight)); it.layout(0, 0, 1920, it.fullHeight) }
    private fun after(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun plain(color: Int) = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    private fun drawn(): Bitmap = Bitmap.createBitmap(1920, strip.fullHeight, Bitmap.Config.ARGB_8888).also { strip.draw(Canvas(it)) }
    /** The middle picture's centre, and the one beside it. */
    private val row = strip.fullHeight - 24 * 2 - 94
    private fun Bitmap.middle() = getPixel(960, row)
    private fun Bitmap.beside() = getPixel(960 + 354, row)

    @Test fun holdingTheKeyShowsOneStandingPictureAndStoppingBringsTheRowBack() {
        var asked = 0
        strip.settled = { asked++ }
        strip.picture = { plain(Color.GREEN) }
        strip.show(600_000, 10_000, 7_200_000, first = true)
        assertEquals(Color.GREEN, drawn().beside())
        after(400); strip.show(610_000, 10_000, 7_200_000, first = false)
        assertFalse("a single press keeps the row", strip.roaming)
        for (k in 2..8) { after(50); strip.show(600_000 + k * 10_000L, 10_000, 7_200_000, first = false) }
        assertTrue(strip.roaming); assertTrue(strip.pace > 100_000); assertEquals(listOf(680_000L), strip.spots())
        after(150)
        drawn().let { assertEquals(Color.GREEN, it.middle()); assertEquals(0, Color.alpha(it.beside())) }
        after(600)
        assertFalse(strip.roaming); assertEquals(1, asked); assertTrue(strip.spots().size > 5)
        assertEquals(Color.GREEN, drawn().beside())
    }

    @Test fun aMissingPictureLeavesTheLastSceneDimmed() {
        strip.picture = { if (it <= 620_000) plain(Color.GREEN) else null }
        strip.show(600_000, 10_000, 7_200_000, first = true)
        for (k in 1..4) { after(50); strip.show(600_000 + k * 10_000L, 10_000, 7_200_000, first = false); drawn() }
        assertEquals("not dimmed at once", Color.GREEN, drawn().middle())
        for (k in 5..12) { after(50); strip.show(600_000 + k * 10_000L, 10_000, 7_200_000, first = false); drawn() }
        val late = drawn().middle()
        assertTrue("dimmed: ${Integer.toHexString(late)}", Color.green(late) in 80..190)
        strip.arrived(plain(Color.BLUE)); assertEquals(Color.BLUE, drawn().middle())
    }
}
