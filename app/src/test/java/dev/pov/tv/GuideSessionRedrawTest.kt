package dev.pov.tv

import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.media3.common.Player
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * PR #39: redrawing the guide (the preview-mode button calls liveGuidePage again, and page() stops the old
 * preview) must keep the channel already playing in the guide's picture, instead of handing it to the mini
 * player (or stopping it when the mini player is off). Leaving the guide still hands it off.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class GuideSessionRedrawTest {
    private val activity = Robolectric.buildActivity(MainActivity::class.java).get()
    private val calls = mutableListOf<String>()
    private var detached = false

    private fun set(name: String, value: Any?) {
        activity.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }

    private fun field(name: String): Any? {
        val f = activity.javaClass.getDeclaredField(name).apply { isAccessible = true }
        return f.get(activity)
    }

    /** A stand-in player: records calls, plays nothing. hasActive() only needs it to be present. */
    private fun fakePlayer(): Player = Proxy.newProxyInstance(
        Player::class.java.classLoader, arrayOf(Player::class.java)
    ) { _, method, _ ->
        calls += method.name
        when (method.returnType) {
            java.lang.Boolean.TYPE -> false
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            else -> null
        }
    } as Player

    private fun installFakeSession() {
        val session = InAppPlaybackSession::class.java.getDeclaredField("player").apply { isAccessible = true }
        session.set(InAppPlaybackSession, fakePlayer())
        set("guideSessionChannel", "local-live-a")
        set("guideOwnsSession", true)
        set("guideSessionDetach", { detached = true })
    }

    private fun clearSession() {
        runCatching {
            InAppPlaybackSession::class.java.getDeclaredField("player").apply { isAccessible = true }
                .set(InAppPlaybackSession, null)
        }
    }

    @Before fun setup() {
        Assume.assumeTrue(DeviceLayout.tv)
        set("theme", ThemeSpec.FLIX)
        set("backdropArt", android.widget.ImageView(activity))
        set("heroBackdrop", FrameLayout(activity).apply { layoutParams = FrameLayout.LayoutParams(-1, -1) })
        val body = LinearLayout(activity)
        val scroll = ScrollView(activity).apply { addView(body) }
        set("body", body)
        set("scroller", scroll)
        set("focusController", TvFocusController(body, scroll))
        set("destination", "live")
        set("guideKeepSessionOnRedraw", false)
        clearSession()
    }

    @After fun cleanup() {
        set("guideKeepSessionOnRedraw", false)
        clearSession()
        activity.finish()
    }

    private fun page() {
        activity.javaClass.getDeclaredMethod("page", String::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(activity, "", "")
    }

    private fun stopGuidePreview() {
        activity.javaClass.getDeclaredMethod("stopGuidePreview")
            .apply { isAccessible = true }.invoke(activity)
    }

    @Test fun redrawingTheGuideKeepsThePlayingPicture() {
        installFakeSession()
        // liveGuidePage redraws the same guide: page() runs stopGuidePreview with the keep flag set.
        set("guideKeepSessionOnRedraw", true)
        page()
        assertEquals("local-live-a", field("guideSessionChannel"))
        assertTrue(InAppPlaybackSession.hasActive())
        assertFalse("release" in calls)
        assertFalse("stop" in calls)
        assertTrue("the old picture view is detached for the new page", detached)
    }

    @Test fun leavingTheGuideStillHandsTheChannelOff() {
        installFakeSession()
        MiniPlayerPreferences(activity).enabled = false
        // No keep flag: stopping the guide stops the channel (mini player off) and clears it.
        stopGuidePreview()
        assertEquals("", field("guideSessionChannel"))
        assertFalse(InAppPlaybackSession.hasActive())
        assertTrue("release" in calls)
        assertTrue(detached)
    }
}
