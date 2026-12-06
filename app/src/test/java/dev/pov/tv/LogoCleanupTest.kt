package dev.pov.tv

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LogoCleanupTest {
    private val size = 20

    /** A white square with a red block in the middle; the block's centre pixel is white (part of the logo). */
    private fun logo(back: Int = Color.WHITE): IntArray = IntArray(size * size) { index ->
        val x = index % size; val y = index / size
        when {
            x == 10 && y == 10 -> Color.WHITE
            x in 5..14 && y in 5..14 -> Color.RED
            else -> back
        }
    }

    @Test fun `a flat white square around a logo becomes see-through, white inside the logo stays`() {
        val pixels = logo()
        val background = LogoCleanup.background(pixels, size, size)
        assertEquals(Color.WHITE, background)
        val erased = LogoCleanup.erase(pixels, size, size, background!!)
        assertNotNull(erased)
        val out = erased!!
        assertEquals(0, Color.alpha(out[0]))                    // corner: erased
        assertEquals(255, Color.alpha(out[7 * size + 7]))        // red block: kept
        assertEquals(Color.WHITE, out[10 * size + 10])           // enclosed white: kept
    }

    @Test fun `a black square is cleaned too`() {
        val pixels = logo(Color.BLACK)
        assertEquals(Color.BLACK, LogoCleanup.background(pixels, size, size))
    }

    @Test fun `a logo whose border is not one flat colour is left alone`() {
        val pixels = IntArray(size * size) { Color.rgb((it * 37) % 256, (it * 91) % 256, (it * 13) % 256) }
        assertNull(LogoCleanup.background(pixels, size, size))
        val grey = IntArray(size * size) { Color.rgb(128, 128, 128) }
        assertNull(LogoCleanup.background(grey, size, size))
    }

    @Test fun `almost nothing but background keeps the original`() {
        val pixels = IntArray(size * size) { if (it == 10 * size + 10) Color.RED else Color.WHITE }
        assertNull(LogoCleanup.erase(pixels, size, size, Color.WHITE))
    }

    @Test fun `placeholders count as blank, real logos do not`() {
        val clear = List(400) { android.graphics.Color.TRANSPARENT }
        val black = List(400) { android.graphics.Color.BLACK }
        val logo = List(400) { if (it % 10 == 0) android.graphics.Color.RED else android.graphics.Color.TRANSPARENT }
        org.junit.Assert.assertTrue(LogoCleanup.blank(clear))
        org.junit.Assert.assertTrue(LogoCleanup.blank(black))
        org.junit.Assert.assertFalse(LogoCleanup.blank(logo))
        val badge = List(400) { if (it % 20 == 0) android.graphics.Color.WHITE else android.graphics.Color.RED }
        org.junit.Assert.assertFalse(LogoCleanup.blank(badge))
    }
}
