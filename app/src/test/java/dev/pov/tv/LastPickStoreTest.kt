package dev.pov.tv

import dev.pov.tv.data.PlaybackIdentity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LastPickStoreTest {
    private fun episode(number: Int) = PlaybackIdentity("tt0460649", "series", "How I Met Your Mother", 2, number)

    @Test fun `the release playing is read from the player's joined name, not an add-on's formatter line`() {
        val store = LastPickStore(RuntimeEnvironment.getApplication())
        store.played(episode(10), "1080p WEB-DL x265 · How I Met Your Mother S02E10 Single Stamina (1080p x265 Joy).m4v\n" +
            "👤 12 💾 162.89 MB ⚙️ ThePirateBay and a much longer line of details than the release name itself · Torrentio")
        assertEquals("Joy", store.get("tt0460649")?.group)
        assertEquals(1080, store.get("tt0460649")?.height)
    }

    @Test fun `what plays without a hand pick never switches the remembered release to another group`() {
        val store = LastPickStore(RuntimeEnvironment.getApplication())
        store.played(episode(9), "How I Met Your Mother S02E09 (1080p x265 Joy).m4v")
        store.played(episode(10), "How.I.Met.Your.Mother.S02E10.1080p.AMZN.WEB-DL.DDP2.0.H265-SiGMA.mkv")
        assertEquals("Joy", store.get("tt0460649")?.group)
        // The same release on the next episode moves the pick along.
        store.played(episode(11), "How I Met Your Mother S02E11 (1080p x265 Joy).m4v")
        assertEquals(11, store.get("tt0460649")?.episode)
    }

    @Test fun `a release named with a spaced dash keeps its group`() {
        val store = LastPickStore(RuntimeEnvironment.getApplication())
        store.played(episode(10), "How I Met Your Mother - S02E10 - Single Stamina 1080p AMZN Multi WEB-DL x265 - Papaya.mkv")
        assertEquals("Papaya", store.get("tt0460649")?.group)
    }
}
