package dev.pov.tv

import android.app.Activity
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class StreamsPanelTest {
    private fun entry(source: String, playing: Boolean = false) = StreamsPanel.Entry(
        listOf(source), PlayerSheetChoice("$source link", playing = playing) {}, playing)

    // A playing first, another A link, then two B links, as in the TV-007 report.
    private val entries = listOf(entry("A", playing = true), entry("A"), entry("B"), entry("B"))

    @Test fun `Right from a filtered source lands on its first link, not the pinned playing link`() {
        assertEquals(2, StreamsPanel.entryFocusIndex(entries, "B"))
    }

    @Test fun `Right from the playing link's own source lands on that pinned link`() {
        assertEquals(0, StreamsPanel.entryFocusIndex(entries, "A"))
    }

    @Test fun `Right with no filter lands on the first link`() {
        assertEquals(0, StreamsPanel.entryFocusIndex(entries, null))
        assertEquals(0, StreamsPanel.entryFocusIndex(entries, ""))
    }

    @Test fun `Right with no matching and no playing link has nowhere to land`() {
        val plain = listOf(entry("A"), entry("B"))
        assertEquals(-1, StreamsPanel.entryFocusIndex(plain, "C"))
        assertEquals(-1, StreamsPanel.entryFocusIndex(emptyList(), null))
    }

    @Test fun `Right with no matching link falls back to the pinned playing link`() {
        assertEquals(0, StreamsPanel.entryFocusIndex(entries, "C"))
    }

    @Test fun `the playing link stays visible under another source's filter`() {
        assertTrue(StreamsPanel.isEntryVisible(entries[0], "B"))
        assertFalse(StreamsPanel.isEntryVisible(entries[1], "B"))
        assertTrue(StreamsPanel.isEntryVisible(entries[2], "B"))
        assertTrue(StreamsPanel.isEntryVisible(entries[1], null))
    }

    @Test fun `filtered Right lands on the matching link, Left returns to its source, and Back closes`() {
        assumeTrue(DeviceLayout.tv)
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val activity = owner.get()
        val dialog = StreamsPanel.create(activity, "Title", entries)
        try {
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            val decor = dialog.window!!.decorView
            // Robolectric does not lay the dialog window out on its own; without real bounds the
            // link rows measure 0 wide and cannot take focus.
            val metrics = activity.resources.displayMetrics
            decor.measure(
                View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            decor.layout(0, 0, decor.measuredWidth, decor.measuredHeight)
            shadowOf(Looper.getMainLooper()).idle()
            fun link(index: Int) = decor.findViewWithTag<View>("pov_stream_$index")

            val sourceB = decor.findViewWithTag<TextView>("B")
            assertTrue(sourceB.requestFocus())
            shadowOf(Looper.getMainLooper()).idle()
            // The pinned A link stays on screen; the other A link is filtered out.
            assertEquals(View.VISIBLE, link(0).visibility)
            assertEquals(View.GONE, link(1).visibility)

            assertTrue(sourceB.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("pov_stream_2", decor.findFocus()?.tag)

            val focusedLink = decor.findFocus()
            assertTrue(focusedLink!!.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)))
            shadowOf(Looper.getMainLooper()).idle()
            assertSame(sourceB, decor.findFocus())

            assertTrue(sourceB.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("pov_stream_2", decor.findFocus()?.tag)

            assertTrue(dialog.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
        } finally {
            if (dialog.isShowing) dialog.dismiss()
            owner.pause().stop().destroy()
        }
    }
}
