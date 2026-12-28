package dev.pov.tv

import android.view.SurfaceView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MpvOutputTest {
    @Test fun theOldViewCannotTakeThePictureFromTheNewOne() {
        val full = SurfaceView(RuntimeEnvironment.getApplication()); val mini = SurfaceView(RuntimeEnvironment.getApplication())
        // The small player has the picture; the full one is cleared after it.
        assertFalse(MpvOutput.inUse(full, mini.holder, null)); assertFalse(MpvOutput.inUse(full.holder, mini.holder, null))
        assertTrue(MpvOutput.inUse(mini, mini.holder, null)); assertTrue(MpvOutput.inUse(mini.holder, mini.holder, null))
        assertTrue(MpvOutput.inUse(null, mini.holder, null))
    }
}
