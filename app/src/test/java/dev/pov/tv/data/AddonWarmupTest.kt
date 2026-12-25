package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AddonWarmupTest {
    @Before fun clear() { AddonWarmup.clearForTest(); AddonManifests.clearForTest() }

    @Test fun asksEachLinkAddonOnceInAWhile() {
        val on = SourceProvider("a", "A", "https://a.example/manifest.json")
        val off = SourceProvider("b", "B", "https://b.example/manifest.json", enabled = false)
        val subtitles = SourceProvider("c", "C", "https://c.example/manifest.json")
        AddonManifests.remember("https://c.example", org.json.JSONObject("""{"resources":["subtitles"]}"""))
        val now = 1_000_000_000L
        assertEquals(listOf("A" to "https://a.example"), AddonWarmup.due(listOf(on, off, subtitles), now))
        assertEquals(emptyList<Pair<String, String>>(), AddonWarmup.due(listOf(on), now + 60_000))
        assertEquals(1, AddonWarmup.due(listOf(on), now + 5 * 60_000).size)
    }
}
