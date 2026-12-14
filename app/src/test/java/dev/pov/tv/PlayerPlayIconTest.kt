package dev.pov.tv

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-television-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
class PlayerPlayIconTest {
    @Test fun `TV Play is a black triangle on focus and a white triangle on 30m or timeline focus`() {
        assumeTrue(DeviceLayout.tv)
        val owner = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val activity = owner.get()
            val view = LayoutInflater.from(activity).inflate(R.layout.pov_player, null, false) as PlayerView
            activity.setContentView(view)
            val controller = view.findViewById<PlayerControlView>(androidx.media3.ui.R.id.exo_controller)
            controller.showTimeoutMs = 0
            controller.show()
            val row = view.findViewById<ViewGroup>(R.id.pov_player_actions)
            val play = view.findViewById<ImageButton>(androidx.media3.ui.R.id.exo_play_pause)
            val jump = view.findViewById<View>(R.id.pov_jump_30)
            val timeline = view.findViewById<View>(androidx.media3.ui.R.id.exo_progress)

            // Media3 displays Play with no player attached. Enable focus targets without starting video.
            jump.visibility = View.VISIBLE
            listOf(play, jump, timeline).forEach {
                it.isEnabled = true
                it.isFocusableInTouchMode = true
            }
            assertTrue(timeline.requestFocus())
            val pill = SlidingFocusPill(row, listOf(play, jump))
            listOf(play, jump).forEach { action ->
                action.setOnFocusChangeListener { _, focused -> pill.focusChanged(action, focused) }
            }
            view.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 960, 540)

            for (destination in listOf(jump, timeline)) {
                moveFocus(play)
                assertSame(play, view.findFocus())
                assertTriangle(play, Color.BLACK)

                moveFocus(destination)
                assertSame(destination, view.findFocus())
                assertTriangle(play, Color.WHITE)
            }
        } finally {
            owner.pause().stop().destroy()
        }
    }

    private fun moveFocus(target: View) {
        assertTrue(target.requestFocus())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
    }

    private fun assertTriangle(play: ImageButton, color: Int) {
        val drawable = requireNotNull(play.drawable)
        val originalBounds = Rect(drawable.bounds)
        val pixels = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, 24, 24)
            drawable.draw(Canvas(pixels))
            assertEquals("Triangle interior", color, pixels.getPixel(11, 12))
            assertEquals("Area above the triangle", Color.TRANSPARENT, pixels.getPixel(12, 4))
        } finally {
            drawable.bounds = originalBounds
            pixels.recycle()
        }
    }
}
