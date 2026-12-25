package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class FreeCollectionsTest {
    private fun row(series: String, name: String, id: Int, date: String) =
        """{"series":{"value":"$series"},"seriesLabel":{"value":"$name"},"imdb":{"value":"tt00000$id"},"filmLabel":{"value":"Film $id"},"date":{"value":"${date}T00:00:00Z"}}"""
    private fun answer(vararg rows: String) = """{"results":{"bindings":[${rows.joinToString(",")}]}}"""

    @Test fun `the smallest series wins, in release order and without repeats`() {
        val big = (10..20).map { row("u", "Universe", it, "20$it-01-01") }
        val found = FreeCollections { _, _ -> answer(*big.toTypedArray(), row("s", "Series", 18, "2018-05-01"), row("s", "Series", 12, "2012-05-01"), row("s", "Series", 12, "2013-05-01"), row("one", "Alone", 12, "2012-05-01")) }
            .of("tt0000012", "Film series")!!
        assertEquals("Series", found.name)
        assertEquals(listOf("tt0000012", "tt0000018"), found.items.map { it.imdbId })
        assertEquals("2012-05-01", found.dates["tt0000012"]); assertEquals("2012", found.items.first().year)
    }

    @Test fun `long lists are no series, and films that follow each other are used instead`() {
        val list = (100..160).map { row("l", "Greatest films", it, "2000-01-01") }.toTypedArray()
        fun of(chain: String) = FreeCollections { url, _ -> if ("P156" in url) chain else answer(*list) }.of("tt00000100", "Film series")
        val found = of(answer(row("", "", 101, "2024-11-01"), row("", "", 100, "2000-05-01")))!!
        assertEquals("Film series", found.name); assertEquals(listOf("Film 100", "Film 101"), found.items.map { it.title })
        assertNull(of(answer(row("", "", 100, "2000-05-01"))))
    }

    @Test fun `a passing server error is asked again`() {
        var asked = 0
        val found = FreeCollections { _, _ -> if (++asked == 1) error("502") else answer(row("s", "Series", 11, "2011-01-01"), row("s", "Series", 12, "2012-01-01")) }.of("tt0000011", "x")
        assertEquals(2, found!!.items.size); assertEquals(2, asked)
    }
}
