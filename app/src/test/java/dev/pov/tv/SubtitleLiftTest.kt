package dev.pov.tv

import androidx.media3.common.text.Cue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SubtitleLiftTest {
    private fun text(line: Float? = null, anchor: Int = Cue.ANCHOR_TYPE_END) = Cue.Builder().setText("Hello").apply {
        if (line != null) { setLine(line, Cue.LINE_TYPE_FRACTION); setLineAnchor(anchor) } }.build()

    @Test fun ordinaryLinesMoveAboveTheControls() {
        val moved = SubtitlePreferences.lifted(listOf(text()), 0.78f).single()
        assertEquals(0.78f, moved.line, 0.001f)
        assertEquals(Cue.ANCHOR_TYPE_END, moved.lineAnchor)
    }

    @Test fun linesThatAreNotCoveredStay() {
        val high = listOf(text(0.7f), text(0.1f))
        assertSame(high, SubtitlePreferences.lifted(high, 0.78f))
        val plain = listOf(text())
        assertSame(plain, SubtitlePreferences.lifted(plain, 1f))
    }

    @Test fun stackedLinesKeepTheirDistanceAndTopLinesStay() {
        val moved = SubtitlePreferences.lifted(listOf(text(0.9f), text(0.82f), text(0.1f)), 0.78f)
        assertEquals(listOf(0.78f, 0.70f, 0.1f), moved.map { Math.round(it.line * 100) / 100f })
    }

    @Test fun aFullScreenPictureNeverLeavesTheTop() {
        val picture = Cue.Builder().setBitmap(android.graphics.Bitmap.createBitmap(4, 4, android.graphics.Bitmap.Config.ARGB_8888))
            .setLine(0f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START).setBitmapHeight(1f).build()
        assertEquals(0f, SubtitlePreferences.lifted(listOf(picture), 0.78f).single().line, 0f)
    }
}
