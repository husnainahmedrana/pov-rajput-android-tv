package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AddonTrailersTest {
    private val film = MediaItemData("tt0468569", "movie", "The Dark Knight")
    private val manifest = """{"resources":[{"name":"meta","types":["movie","series"],"idPrefixes":["tt","tmdb:"]}]}"""
    private fun meta(vararg urls: String) = JSONObject("""{"meta":{"trailerStreams":[${urls.joinToString { """{"url":"$it","title":"Trailer 1 · EN"}""" }}]}}""")

    @Test fun `only direct links are read, with their language, and unsafe addresses are left out`() {
        val found = AddonTrailers.parse(JSONObject("""{"meta":{"trailerStreams":[{"ytId":"cdx31ak4KbQ","title":"T"},
            {"url":"https://a.example/1.m3u8","title":"Trailer 1 · EN"},{"url":"https://a.example/1.m3u8"},{"url":"http://a.example/2.mp4"},
            {"url":"http://192.168.1.5/3.mp4","name":"Trailer"},{"url":"file:///etc/hosts"},{"url":"https://u:p@a.example/4.mp4"}],
            "trailers":[{"source":"cdx31ak4KbQ","type":"Trailer"},{"url":"https://a.example/5.mp4"}]}}"""))
        assertEquals(listOf("https://a.example/1.m3u8" to "en", "http://192.168.1.5/3.mp4" to "", "https://a.example/5.mp4" to ""), found.map { it.url to it.language })
    }

    @Test fun `the first add-on in order with trailers wins and the answer is kept`() {
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val trailers = AddonTrailers(fetch = { url -> asked += url
            when { url.endsWith("manifest.json") -> JSONObject(manifest); url.startsWith("https://a.example") -> JSONObject("{}")
                url.startsWith("https://b.example") -> { Thread.sleep(100); meta("https://v.example/b.mp4") }; else -> meta("https://v.example/c.mp4") } })
        val addresses = listOf("https://a.example", "https://b.example", "https://c.example")
        assertEquals(listOf("https://v.example/b.mp4"), trailers.videos(film, addresses).map { it.url })
        val count = asked.size
        trailers.videos(film, addresses)
        assertEquals(count, asked.size)
    }

    @Test fun `an add-on without details is asked for its manifest only once`() {
        var calls = 0
        val trailers = AddonTrailers(fetch = { calls++; JSONObject("""{"resources":["catalog","stream"]}""") })
        trailers.videos(film, listOf("https://a.example")); trailers.videos(film.copy(imdbId = "tt0094862"), listOf("https://a.example"))
        assertEquals(1, calls)
    }

    @Test fun `a slow add-on doesn't hold the trailer up and is asked again later`() {
        var slow = true
        val trailers = AddonTrailers(fetch = { url -> if (slow) Thread.sleep(3_000); if (url.endsWith("manifest.json")) JSONObject(manifest) else meta("https://v.example/a.mp4") }, budgetMs = 200)
        val start = System.nanoTime()
        assertTrue(trailers.videos(film, listOf("https://a.example")).isEmpty())
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
        slow = false
        assertEquals(1, trailers.videos(film, listOf("https://a.example")).size)
    }

    @Test fun `details support is read from both manifest styles`() {
        assertTrue(AddonTrailers.servesDetails(JSONObject(manifest), "movie"))
        assertTrue(AddonTrailers.servesDetails(JSONObject("""{"resources":["catalog","meta"],"types":["movie"]}"""), "movie"))
        assertFalse(AddonTrailers.servesDetails(JSONObject("""{"resources":["meta"],"types":["movie"]}"""), "series"))
        assertFalse(AddonTrailers.servesDetails(JSONObject("""{"resources":["meta"],"idPrefixes":["kitsu:"]}"""), "movie"))
    }

    @Test fun `a chosen language goes before add-on trailers in another one`() {
        val direct = listOf(AddonTrailers.Trailer("https://v/en", "en"), AddonTrailers.Trailer("https://v/es", "es"), AddonTrailers.Trailer("https://v/x", ""))
        assertEquals(listOf("https://v/en", "https://v/es", "https://v/x", "yt"), AddonTrailers.order(direct, listOf("yt"), ""))
        assertEquals(listOf("https://v/es", "https://v/x", "yt", "https://v/en"), AddonTrailers.order(direct, listOf("yt"), "es-MX"))
    }

    @Test fun `the original file leads only when it is chosen`() {
        val found = AddonTrailers.parse(JSONObject("""{"meta":{"trailerStreams":[{"url":"https://v/1.m3u8","title":"Trailer 1 · EN"},
            {"url":"https://v/2.mp4","title":"Trailer 2 · EN"},{"url":"https://v/1.mp4","title":"Trailer 1 Original · EN"}]}}"""))
        assertEquals(listOf(false, false, true), found.map { it.original })
        assertEquals(listOf("https://v/1.m3u8", "https://v/2.mp4", "https://v/1.mp4", "yt"), AddonTrailers.order(found, listOf("yt"), ""))
        assertEquals("https://v/1.mp4", AddonTrailers.order(found, emptyList(), "", AddonTrailers.Quality.ORIGINAL).first())
    }
}
