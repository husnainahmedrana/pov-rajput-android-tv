package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// org.json is Android's: Robolectric supplies the real one.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LocalListTest {
    @Test fun roundTripKeepsOrderAndArtwork() {
        val items = listOf(
            MediaItemData("tt1", "movie", "One", "2020", "p1", "b1"),
            MediaItemData("tt2", "series", "Two", "", "p2", ""),
        )
        val back = LocalList.decode(LocalList.encode(items))
        assertEquals(items.map { it.imdbId to it.type }, back.map { it.imdbId to it.type })
        assertEquals("p1", back[0].poster); assertEquals("b1", back[0].background); assertEquals("2020", back[0].year)
    }

    @Test fun brokenOrUnknownEntriesAreSkipped() {
        assertTrue(LocalList.decode("not json").isEmpty())
        assertTrue(LocalList.decode(null).isEmpty())
        val back = LocalList.decode("""[{"id":"tt1","type":"movie","title":"A"},{"id":"","type":"movie"},{"id":"tt3","type":"tv"},7]""")
        assertEquals(listOf("tt1"), back.map { it.imdbId })
    }
}
