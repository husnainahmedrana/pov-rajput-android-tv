package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AioLibraryTest {
    private val base = "https://aio.example/stremio/u/c"
    private val catalog = "8761a2c.aiostreams::library.aiostreams"
    private val entryId = "aiostreams::library.aiostreams.usenet.615cb9"

    private fun api(calls: MutableList<String> = mutableListOf()) = AioLibrary { url ->
        calls += url
        when {
            url == "$base/manifest.json" -> """{"id":"com.aiostreams.viren070","catalogs":[{"type":"library","id":"$catalog","name":"AIOStreams"},{"type":"movie","id":"x"}]}"""
            "/catalog/library/" in url && "skip=100" in url -> """{"metas":[]}"""
            "/catalog/library/" in url -> """{"metas":[{"id":"$entryId","type":"library","name":"Animals.2026.2160p.DV.HDR.WEBRip.x265"}]}"""
            "/meta/library/" in url -> """{"meta":{"id":"$entryId","videos":[{"id":"$entryId:7","title":"Animals.mkv"}]}}"""
            "/stream/library/" in url && url.contains("%3A7") -> """{"streams":[{"name":"stats","streamData":{"type":"statistic"}},
                {"url":"https://aio.example/api/v1/debrid/playback/abc","streamData":{"type":"usenet"}}]}"""
            "/stream/library/" in url -> """{"streams":[{"name":"[x] Library AIO","description":"500 - Internal Server Error"}]}"""
            else -> error(url)
        }
    }

    @Test fun `libraries are found from manifests, listed, and played through the entry's video`() {
        val calls = mutableListOf<String>()
        val library = api(calls)
        val sources = library.sources(listOf(SourceProvider("1", "Meeky AIO", "$base/manifest.json")))
        assertEquals(listOf(AioLibrary.Source("Meeky AIO", base, catalog)), sources)
        val entries = library.entries(sources.single())
        assertEquals(listOf("Animals.2026.2160p.DV.HDR.WEBRip.x265"), entries.map { it.name })
        assertEquals("https://aio.example/api/v1/debrid/playback/abc", library.link(sources.single(), entries.single())?.url)
        assertEquals(0, library.entries(sources.single(), skip = 100).size)
    }

    @Test fun `a failed manifest read is retried next time, a good one is still read once`() {
        val retryBase = "https://aio-retry.example/stremio/u/c"
        var down = true
        var manifestReads = 0
        val library = AioLibrary { url ->
            if (url != "$retryBase/manifest.json") error(url)
            manifestReads++
            if (down) throw RuntimeException("HTTP 503")
            """{"catalogs":[{"type":"library","id":"$catalog"}]}"""
        }
        val provider = SourceProvider("9", "Retry AIO", "$retryBase/manifest.json")
        assertEquals(emptyList<AioLibrary.Source>(), library.sources(listOf(provider)))
        assertEquals(emptyList<AioLibrary.Source>(), library.sources(listOf(provider)))
        assertEquals(2, manifestReads)
        down = false
        val found = listOf(AioLibrary.Source("Retry AIO", retryBase, catalog))
        assertEquals(found, library.sources(listOf(provider)))
        assertEquals(found, library.sources(listOf(provider)))
        assertEquals(3, manifestReads)
    }

    private val source = AioLibrary.Source("Meeky AIO", base, catalog)

    /** One catalog page holding entries [firstId]..[firstId]+[count]-1, as AIOStreams would send it. */
    private fun metas(firstId: Int, count: Int) = (firstId until firstId + count)
        .joinToString(",", """{"metas":[""", "]}") { id -> """{"id":"entry-$id","name":"File $id"}""" }

    private fun skipOf(url: String) = Regex("skip=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    @Test fun `a page repeated for every later skip stops instead of looping on it`() {
        var catalogCalls = 0
        val page = metas(0, 50)
        val library = AioLibrary { url ->
            // The same first 50 files whatever the skip. The fake gives up after ten repeats so a
            // regression fails on the call count instead of looping forever.
            if ("/catalog/library/" in url) { catalogCalls++; if (catalogCalls > 10) """{"metas":[]}""" else page } else error(url)
        }
        val entries = library.firstEntries(source, shown = 100, pageSize = 100)
        assertEquals(50, entries.size)
        assertEquals(2, catalogCalls)
    }

    @Test fun `paging stops when the viewer has left`() {
        var catalogCalls = 0
        var left = false
        val library = AioLibrary { url ->
            if ("/catalog/library/" in url) {
                catalogCalls++; left = true // Back pressed while the first page is in flight.
                metas(skipOf(url), 50)
            } else error(url)
        }
        val entries = library.firstEntries(source, shown = 200, pageSize = 100) { !left }
        assertEquals(50, entries.size)
        assertEquals(1, catalogCalls)
    }

    @Test fun `distinct pages are collected until shown, and a short page ends the library`() {
        var catalogCalls = 0
        val library = AioLibrary { url ->
            if ("/catalog/library/" in url) { catalogCalls++; metas(skipOf(url), 50) } else error(url)
        }
        val entries = library.firstEntries(source, shown = 100, pageSize = 100)
        assertEquals(100, entries.size)
        assertEquals("entry-99", entries.last().id)
        assertEquals(2, catalogCalls)

        var shortCalls = 0
        val short = AioLibrary { url ->
            if ("/catalog/library/" in url) { shortCalls++; if (skipOf(url) == 0) metas(0, 50) else metas(50, 10) } else error(url)
        }
        val shortEntries = short.firstEntries(source, shown = 100, pageSize = 100)
        assertEquals(60, shortEntries.size)
        assertEquals(2, shortCalls)
    }

    @Test fun `providers without a library catalog, or switched off, add nothing`() {
        val none = AioLibrary { """{"catalogs":[{"type":"movie","id":"top"}]}""" }
        assertEquals(emptyList<AioLibrary.Source>(), none.sources(listOf(SourceProvider("2", "Torrentio", "https://torrentio.example"))))
        assertEquals(emptyList<AioLibrary.Source>(), api().sources(listOf(SourceProvider("1", "Off", "$base/manifest.json", enabled = false))))
        assertNull(AioLibrary { """{"streams":[]}""" }.link(AioLibrary.Source("x", base, catalog), AioLibrary.Entry("e", "n")))
    }
}
