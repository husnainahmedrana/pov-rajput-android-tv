package dev.pov.tv

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.Button
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class PlayerOptionSheetTest {
    @Test fun `single track panel shows its track status once without repeating the heading`() {
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val status = "2 tracks · 1 unavailable"
        val column = PlayerSheetColumn("Audio", status, listOf(PlayerSheetChoice("Automatic", checked = true) {}))
        val dialog = PlayerOptionSheet.create(owner.get(), "Audio", "", listOf(column), 0xFF00D5ED.toInt(), 0)
        try {
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            val sheet = dialog.window!!.decorView.findViewWithTag<View>("pov_player_sheet")
            fun matches(text: String) = ArrayList<View>().apply {
                sheet.findViewsWithText(this, text, View.FIND_VIEWS_WITH_TEXT)
            }
            assertEquals(1, matches(status).size)
            assertEquals(1, matches("Audio").size)
        } finally { dialog.dismiss(); owner.pause().stop().destroy() }
    }

    @Test fun `unavailable track remains focusable without selecting it or closing the explanation`() {
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        var unsupportedRequests = 0
        var supportedRequests = 0
        val dialog = PlayerOptionSheet.create(owner.get(), "Audio", "2 tracks · 1 unavailable", listOf(
            PlayerSheetChoice("Japanese · Unavailable: unsupported codec", selectable = false) { unsupportedRequests++ },
            PlayerSheetChoice("English · AAC") { supportedRequests++ }
        ), 0xFF00D5ED.toInt())
        try {
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            val unavailable = dialog.window!!.decorView.findViewWithTag<Button>("pov_sheet_choice_0")
            assertTrue(unavailable.isFocusable)
            assertTrue(unavailable.requestFocus())
            unavailable.performClick()
            assertEquals(0, unsupportedRequests)
            assertTrue(dialog.isShowing)
            dialog.window!!.decorView.findViewWithTag<Button>("pov_sheet_choice_1").performClick()
            assertEquals(1, supportedRequests)
            assertFalse(dialog.isShowing)
        } finally { dialog.dismiss(); owner.pause().stop().destroy() }
    }

    @Test fun `settings stay pinned above a long track list and the track in use is teal`() {
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        var synced = 0
        val tracks = List(17) { index -> PlayerSheetChoice("Subtitle ${index + 1}", checked = index == 12) {} }
        val column = PlayerSheetColumn("Subtitles", "", tracks, pinned = listOf(PlayerSheetChoice("Subtitle sync (+1.2 s)") { synced++ },
            PlayerSheetChoice("Subtitle style") {}))
        val dialog = PlayerOptionSheet.create(owner.get(), "Subtitles", "", listOf(column), 0xFF00D5ED.toInt(), 0)
        try {
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            val root = dialog.window!!.decorView
            val sync = root.findViewWithTag<Button>("pov_sheet_pinned_0")
            val firstTrack = root.findViewWithTag<Button>("pov_sheet_choice_0")
            // The pinned buttons come before the list (above it on screen), not after the 17 tracks.
            val sheet = root.findViewWithTag<android.view.ViewGroup>("pov_player_sheet")
            fun order(view: View): Int { var v: View = view; while (v.parent !== sheet) v = v.parent as View; return sheet.indexOfChild(v) }
            assertTrue(order(sync) < order(firstTrack))
            assertNull(root.findViewWithTag<Button>("pov_sheet_choice_17"))
            // The track in use (focus moved off it): teal text and a teal tick; others white.
            sync.requestFocus(); shadowOf(Looper.getMainLooper()).idle()
            val inUse = root.findViewWithTag<Button>("pov_sheet_choice_12")
            assertEquals(PlayerOptionSheet.IN_USE, inUse.currentTextColor)
            assertTrue(inUse.text.startsWith("✓"))
            assertEquals(android.graphics.Color.WHITE, firstTrack.currentTextColor)
            sync.performClick()
            assertEquals(1, synced)
            assertFalse(dialog.isShowing)
        } finally { dialog.dismiss(); owner.pause().stop().destroy() }
    }

    @Test fun `subtitle rows with details show the track in use in teal too`() {
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        val column = PlayerSheetColumn("Subtitles", "", listOf(PlayerSheetChoice("English", detail = "OpenSubtitles") {},
            PlayerSheetChoice("French", detail = "Embedded", checked = true) {}))
        val dialog = PlayerOptionSheet.create(owner.get(), "Subtitles", "", listOf(column), 0xFF00D5ED.toInt(), 0)
        try {
            dialog.show()
            shadowOf(Looper.getMainLooper()).idle()
            val root = dialog.window!!.decorView
            fun label(tag: String) = ArrayList<View>().also { root.findViewWithTag<View>(tag).findViewsWithText(it, if (tag.endsWith("1")) "French" else "English", View.FIND_VIEWS_WITH_TEXT) }
                .filterIsInstance<android.widget.TextView>().first()
            assertEquals(PlayerOptionSheet.IN_USE, label("pov_sheet_choice_1").currentTextColor)
            assertTrue(label("pov_sheet_choice_1").text.startsWith("✓"))
            assertEquals(android.graphics.Color.WHITE, label("pov_sheet_choice_0").currentTextColor)
        } finally { dialog.dismiss(); owner.pause().stop().destroy() }
    }
}
