package dev.pov.tv

import org.robolectric.RuntimeEnvironment
import dev.pov.tv.data.PlaybackIdentity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LastPickStoreTest {
    @Test fun `the release playing replaces another, read from the player's joined name`() {
        val store = LastPickStore(RuntimeEnvironment.getApplication())
        val episode = PlaybackIdentity("tt0460649", "series", "How I Met Your Mother", 2, 10)
        store.played(episode, "How.I.Met.Your.Mother.S02E10.1080p.AMZN.WEB-DL.DDP2.0.H265-SiGMA.mkv")
        assertEquals("SiGMA", store.get("tt0460649")?.group)
        // File name, then the link's title lines and a long details line, as the player gets it.
        store.played(episode, "How I Met Your Mother S02E10 Single Stamina (1080p x265 Joy).m4v · How I Met Your Mother S02E10 Single Stamina (1080p x265 Joy).m4v\n" +
            "👤 12 💾 162.89 MB ⚙️ ThePirateBay and a much longer line of details than the release name itself · Torrentio")
        assertEquals("Joy", store.get("tt0460649")?.group)
        assertEquals(1080, store.get("tt0460649")?.height)
    }
}
