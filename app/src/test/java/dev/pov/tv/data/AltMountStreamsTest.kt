package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AltMountStreamsTest {
    private val torbox = object : SourceTorBox {
        override fun cached(hashes: List<String>) = emptySet<String>()
        override fun addMagnet(hash: String) = error("unused")
        override fun folder(kind: String, id: Long) = error("unused")
        override fun streamUrl(kind: String, folderId: Long, fileId: Long) = error("unused")
    }

    @Test fun `AltMount add-on links are known by their name and carry the indexer and news provider`() {
        // The shape of a real AltMount Usenet add-on stream (community.altmount 1.1.0), whatever the viewer named the add-on.
        val stream = JSONObject().put("name", "AltMount 4K - Inception (2010) [2160p]")
            .put("title", "Inception.2010.HYBRID.2160p.UHD.BluRay.REMUX.DV.HDR.HEVC.DTS-HD.MA.5.1-FraMeSToR\n💾 80.90 GB 🌐 Geek")
            .put("url", "https://alt.example/stremio/token/play?release=abc&type=movie&indexer=Geek&source=newsnab&id=tt1375666")
        val resolver = SourceResolver({ "" }, torbox, publicJson = { JSONObject().put("streams", JSONArray().put(stream)) },
            configuredProviders = { listOf(SourceProvider("p", "Meeky usenet", "https://alt.example/stremio/token", newsProvider = "easynews")) })
        val link = resolver.sources(PlaybackIdentity("tt1375666", "movie", "Inception")).single()
        assertEquals(AddonBadges.ALTMOUNT, link.addon)
        assertTrue(link.usenet)
        assertEquals("Geek", link.indexer)
        assertEquals("easynews", link.newsProvider)
    }

    @Test fun `StreamNZB add-on links are known by their name and carry the indexer and news provider`() {
        // The shape of a real StreamNZB stream (community.streamnzb 6.4.0).
        val stream = JSONObject().put("name", "StreamNZB\nHunny")
            .put("description", "Inception\nInception.2010.1080p.MGMP.WEB-DL.DDP.5.1.H.264-PiRaTeS\n🇬🇧\n🔍 Crawler")
            .put("url", "https://nzb.example/token/play/stream:Hunny:movie:tt1375666:3")
            .put("behaviorHints", JSONObject().put("bingeGroup", "streamnzb-1080p").put("filename", "Inception.2010.1080p.MGMP.WEB-DL.DDP.5.1.H.264-PiRaTeS")
                .put("videoSize", 6579328554L).put("cached", false))
        val resolver = SourceResolver({ "" }, torbox, publicJson = { JSONObject().put("streams", JSONArray().put(stream)) },
            configuredProviders = { listOf(SourceProvider("p", "Hunny nzb", "https://nzb.example/token", newsProvider = "easynews")) })
        val link = resolver.sources(PlaybackIdentity("tt1375666", "movie", "Inception")).single()
        assertEquals(AddonBadges.STREAMNZB, link.addon)
        assertTrue(link.usenet)
        assertEquals("Crawler", link.indexer)
        assertEquals(listOf("streamnzb", "easynews", "usenetcrawler"), dev.pov.tv.SourceBadges.cachedOn(link))
    }

    @Test fun `Plunder links show its logo then the scraper's, with seeders, by their play address`() {
        // The shapes of real Plunder 0.3.15 streams: each keeps its scraper's name, and the add-on may be named anything.
        val torrentio = JSONObject().put("name", "Torrentio\n4k HDR")
            .put("title", "Inception 2010 PROPER Bluray 2160p AV1 HDR10 OPUS 5.1-UH\n👤 312 💾 8.91 GB ⚙️ 1337x")
            .put("url", "https://box.example/b359b81aab2c3bb44f1e1c354820b457/play/2849211f150e966ef7924f43aec22727a644e10d/0/Inception.2010.mkv?up=1")
            .put("behaviorHints", JSONObject().put("filename", "Inception.2010.PROPER.Bluray.2160p.AV1.HDR10.OPUS.5.1-UH.mkv").put("notWebReady", true))
        val meteor = JSONObject().put("name", "[P2P] Meteor\n2160p")
            .put("description", "📄 Inception.2010.2160p.UHD.BluRay.REMUX.HEVC.HDR.DTS-HDMA5.1-DreamHD.mkv\n💾 67.76 GiB   👥 4 seeders")
            .put("url", "https://box.example/b359b81aab2c3bb44f1e1c354820b457/play/ed98ba1960e72ddfd650d4b53ee86fb9378a7f4d/0/Inception.mkv?up=2")
            .put("behaviorHints", JSONObject().put("filename", "Inception.2010.2160p.UHD.BluRay.REMUX.HEVC.HDR.DTS-HDMA5.1-DreamHD.mkv").put("seeders", 4))
        val resolver = SourceResolver({ "" }, torbox, publicJson = { JSONObject().put("streams", JSONArray().put(torrentio).put(meteor)) },
            configuredProviders = { listOf(SourceProvider("p", "My streams", "https://box.example/b359b81aab2c3bb44f1e1c354820b457")) })
        val links = resolver.sources(PlaybackIdentity("tt1375666", "movie", "Inception"))
        val fromTorrentio = links.single { it.title.contains("AV1") }
        val fromMeteor = links.single { it.title.contains("REMUX") }
        assertEquals(AddonBadges.PLUNDER, fromTorrentio.addon)
        assertEquals(listOf("plunder", "torrentio"), dev.pov.tv.SourceBadges.cachedOn(fromTorrentio))
        assertEquals(listOf("plunder", "meteor"), dev.pov.tv.SourceBadges.cachedOn(fromMeteor))
        assertEquals("plunder|torrentio", dev.pov.tv.PlaybackDebrid.tag(fromTorrentio))
        assertEquals(312, fromTorrentio.seeders)
        assertEquals(4, fromMeteor.seeders)
    }
}
