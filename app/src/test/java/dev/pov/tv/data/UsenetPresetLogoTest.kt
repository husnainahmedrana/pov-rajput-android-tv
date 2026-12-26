package dev.pov.tv.data

import dev.pov.tv.PlaybackDebrid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class UsenetPresetLogoTest {
    @Test fun everyNewsProviderPresetHasItsOwnLogo() {
        val ids = NewsProviders.PRESETS.map { preset -> preset.name to AddonBadges.newsProvider(preset.name, preset.host) }
        ids.forEach { (name, id) -> assertNotNull(name, id) }
        assertEquals("xsnews", AddonBadges.newsProvider("", "reader.xsnews.nl"))
        assertEquals("newsgroupninja", AddonBadges.newsProvider("", "news.newsgroup.ninja"))
        assertEquals("cheapnews", AddonBadges.newsProvider("", "news.cheapnews.eu"))
        assertEquals("hitnews", AddonBadges.newsProvider("Hitnews", "news.hitnews.com"))
        // One picture per service: none falls back to another's logo.
        val pictures = ids.mapNotNull { it.second }.distinct().map(PlaybackDebrid::logo)
        assertEquals(pictures.size, pictures.distinct().size)
    }

    @Test fun indexerPresetsHaveLogos() {
        val without = NewznabIndexers.PRESETS.filter { AddonBadges.indexer(it.name) == null }.map { it.name }
        assertEquals(listOf("aniNZB"), without)
        assertEquals("treasuremaps", AddonBadges.indexer("SceneNZBs"))
        assertEquals("nzbrage", AddonBadges.indexer("NZBRage"))
        assertTrue(AddonBadges.INDEXER_LOGOS.all { it in AddonBadges.INDEXER_NAMES || it == "easynews" })
    }

    @Test fun savedSceneNzbsMovesToTreasureMaps() {
        fun loaded(url: String): String {
            val saved = HashMap<String, String>()
            val config = NewznabIndexers({ saved[it].orEmpty() }, { key, value -> saved[key] = value })
            config.save(listOf(NewznabIndexer("1", "Mine", url, "key")))
            return config.load().single().url
        }
        assertEquals("https://treasure-maps.com/api", loaded("https://scenenzbs.com/api"))
        assertEquals("https://treasure-maps.com/api", loaded("https://www.scenenzbs.com/api"))
        assertEquals("https://notscenenzbs.com/api", loaded("https://notscenenzbs.com/api"))
        assertEquals("https://scenenzbs.com.example.org/api", loaded("https://scenenzbs.com.example.org/api"))
    }

    @Test fun likelyCachedServiceIsNotFaded() {
        val link = SourceItem(title = "Film 2026 1080p", provider = "Torrentio", infoHash = "a".repeat(40), likelyCached = listOf("debridlink"))
        val (keys, faded) = PlaybackDebrid.rowLogoKeys(link, listOf("debridlink", "alldebrid"), null)
        assertTrue("debridlink" in keys && "alldebrid" in keys)
        assertEquals(setOf("alldebrid"), faded)
    }
}
