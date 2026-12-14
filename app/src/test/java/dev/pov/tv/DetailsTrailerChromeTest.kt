package dev.pov.tv

import android.os.Looper
import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class) @Config(sdk=[28])
class DetailsTrailerChromeTest {
    private fun waitMs(ms:Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun key(action:Int,code:Int=KeyEvent.KEYCODE_DPAD_CENTER,repeat:Int=0) = KeyEvent(0,0,action,code,repeat)
    @Test fun `only playing details fade after two seconds`() {
        var eligible=false;var hides=0
        val chrome=DetailsTrailerChrome({eligible},{hides++},{})
        chrome.playbackChanged(true);waitMs(3000);assertEquals(0,hides)
        chrome.playbackChanged(false);eligible=true;chrome.playbackChanged(true)
        waitMs(1999);assertFalse(chrome.hidden);waitMs(1);assertTrue(chrome.hidden);assertEquals(1,hides)
        chrome.stop()
    }
    @Test fun `first OK reveals without clicking and second OK works normally`() {
        var shows=0
        val chrome=DetailsTrailerChrome({true},{},{shows++})
        chrome.playbackChanged(true);waitMs(2000)
        assertTrue(chrome.key(key(KeyEvent.ACTION_DOWN)))
        assertFalse(chrome.hidden);assertEquals(1,shows)
        assertTrue(chrome.key(key(KeyEvent.ACTION_UP)))
        assertFalse(chrome.key(key(KeyEvent.ACTION_DOWN)))
        assertFalse(chrome.key(key(KeyEvent.ACTION_UP)))
        waitMs(2000);assertTrue(chrome.hidden);chrome.stop()
    }
    @Test fun `holding the reveal key does not click or hide until released`() {
        val chrome=DetailsTrailerChrome({true},{},{})
        chrome.playbackChanged(true);waitMs(2000)
        assertTrue(chrome.key(key(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_CENTER)))
        waitMs(3000);assertFalse(chrome.hidden)
        assertTrue(chrome.key(key(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_CENTER,4)))
        assertTrue(chrome.key(key(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_DPAD_CENTER)))
        waitMs(1999);assertFalse(chrome.hidden);waitMs(1);assertTrue(chrome.hidden);chrome.stop()
    }
    @Test fun `Back while hidden is not consumed so one press leaves the page`() {
        var shows=0
        val chrome=DetailsTrailerChrome({true},{},{shows++})
        chrome.playbackChanged(true);waitMs(2000);assertTrue(chrome.hidden)
        // Down and up both pass through (normal Back fires on up); the chrome comes back first.
        assertFalse(chrome.key(key(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_BACK)))
        assertFalse(chrome.hidden);assertEquals(1,shows)
        assertFalse(chrome.key(key(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_BACK)))
        // Still on the page afterwards (Back taken elsewhere): the idle fade re-arms as usual.
        waitMs(2000);assertTrue(chrome.hidden);chrome.stop()
    }
    @Test fun `Escape while hidden behaves like Back`() {
        val chrome=DetailsTrailerChrome({true},{},{})
        chrome.playbackChanged(true);waitMs(2000);assertTrue(chrome.hidden)
        assertFalse(chrome.key(key(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_ESCAPE)))
        assertFalse(chrome.hidden)
        assertFalse(chrome.key(key(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_ESCAPE)))
        chrome.stop()
    }
    @Test fun `slow arrows restore the page and navigate on the same press including repeats`() {
        var shows = 0
        val chrome = DetailsTrailerChrome({ true }, {}, { shows++ })
        chrome.playbackChanged(true)
        val directions = listOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)
        directions.forEachIndexed { index, code ->
            waitMs(2500)
            assertTrue(chrome.hidden)
            assertFalse(chrome.key(key(KeyEvent.ACTION_DOWN, code)))
            assertFalse(chrome.hidden)
            assertEquals(index + 1, shows)
            waitMs(2500)
            assertFalse(chrome.hidden)
            assertFalse(chrome.key(key(KeyEvent.ACTION_DOWN, code, 2)))
            assertFalse(chrome.key(key(KeyEvent.ACTION_UP, code)))
        }
        chrome.stop()
    }
    @Test fun `held Back while hidden still reaches the hold-to-Settings gesture`() {
        // dispatchKeyEvent order: chrome first, then BackHoldGesture.
        var opened=0
        val chrome=DetailsTrailerChrome({true},{},{})
        val hold=BackHoldGesture{opened++}
        fun dispatch(e:KeyEvent)=chrome.key(e)||hold.intercept(e)
        chrome.playbackChanged(true);waitMs(2000);assertTrue(chrome.hidden)
        // A short tap: neither consumes, so ordinary Back leaves at once. No Settings.
        assertFalse(dispatch(KeyEvent(1000,1000,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_BACK,0)))
        assertFalse(dispatch(KeyEvent(1000,1100,KeyEvent.ACTION_UP,KeyEvent.KEYCODE_BACK,0)))
        assertEquals(0,opened);assertFalse(chrome.hidden)
        waitMs(2000);assertTrue(chrome.hidden)
        // A hold: the gesture fires while held and swallows the release, exactly as when visible.
        assertFalse(dispatch(KeyEvent(5000,5000,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_BACK,0)))
        waitMs(700);assertEquals(1,opened);assertFalse(chrome.hidden)
        assertTrue(dispatch(KeyEvent(5000,5900,KeyEvent.ACTION_UP,KeyEvent.KEYCODE_BACK,0)))
        assertEquals(1,opened);chrome.stop()
    }
    @Test fun `ending trailer restores chrome and cancels idle work`() {
        var shows=0
        val chrome=DetailsTrailerChrome({true},{},{shows++})
        chrome.playbackChanged(true);waitMs(2000)
        chrome.playbackChanged(false);assertFalse(chrome.hidden);assertEquals(1,shows)
        waitMs(5000);assertFalse(chrome.hidden)
        chrome.playbackChanged(true);chrome.stop();waitMs(5000);assertFalse(chrome.hidden)
    }
}
