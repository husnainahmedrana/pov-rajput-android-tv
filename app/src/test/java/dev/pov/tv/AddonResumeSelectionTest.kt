package dev.pov.tv

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AddonResumeSelectionTest {
    private val context get() = RuntimeEnvironment.getApplication()

    // Progress keys in the shape MainActivity builds for an add-on show's videos.
    private fun key(videoId: String) = "addon:series:addon|fixture|unique-show#$videoId"
    private val e1 = key("e1")
    private val e5 = key("e5")
    private val episodes = listOf(e1, e5)

    @Before fun clearPreferences() {
        check(context.getSharedPreferences("playback", Context.MODE_PRIVATE).edit().clear().commit())
    }

    @Test fun `the episode last left part-way wins over an earlier part-watched one`() {
        // E5 was played after E1, so its key is first in most-recent-first order. The old code took the
        // first episode in list order with a resume point (E1); Play must offer E5.
        assertEquals(e5, AddonResumeSelection.next(episodes, listOf(e5, e1)) { true })
    }

    @Test fun `entries for other titles in between are skipped`() {
        val other = key("other-show-e9")
        assertEquals(e1, AddonResumeSelection.next(episodes, listOf(other, e1)) { true })
    }

    @Test fun `a finished most-recent episode falls back to an older part-watched one`() {
        assertEquals(e1, AddonResumeSelection.next(episodes, listOf(e5, e1)) { it == e1 })
    }

    @Test fun `with nothing part-way the first episode is offered`() {
        assertEquals(e1, AddonResumeSelection.next(episodes, listOf(e5, e1)) { false })
        assertEquals(e1, AddonResumeSelection.next(episodes, emptyList()) { false })
    }

    @Test fun `an empty episode list offers nothing`() {
        assertNull(AddonResumeSelection.next(emptyList(), listOf(e1)) { true })
    }

    @Test fun `saved progress for E1 then E5 offers E5 until E1 is played again`() {
        // The reported repro: E1 stopped at 32,620 ms of 03:00, then E5 at 38,747 ms.
        val store = PlaybackStore(context)
        store.save(e1, "Show · S1 E1", null, 32_620, 180_000)
        store.save(e5, "Show · S1 E5", null, 38_747, 180_000)
        assertEquals(listOf(e5, e1), store.recent().map { it.key })
        assertEquals(e5, AddonResumeSelection.next(episodes, store.recent().map { it.key }) { store.resume(it) > 0 })

        store.save(e1, "Show · S1 E1", null, 35_000, 180_000)
        assertEquals(e1, AddonResumeSelection.next(episodes, store.recent().map { it.key }) { store.resume(it) > 0 })
    }
}
