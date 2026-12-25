package dev.pov.tv.data

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CloudMetadataTest {
    @Test fun `movie filename yields title and release year without codec or release group`() {
        assertEquals(CloudMetadata.Query("The Example Movie", "2025", null), CloudMetadata.query("[Group] The.Example.Movie.2025.2160p.WEB-DL.DV.HEVC.mkv"))
    }
    @Test fun `numeric movie names are not confused with their release year`() {
        assertEquals(CloudMetadata.Query("1917", "2019", null), CloudMetadata.query("1917.2019.1080p.mkv"))
    }
    @Test fun `season packs and episodes use the show title`() {
        assertEquals(CloudMetadata.Query("Example Show", "", "series"), CloudMetadata.query("Example.Show.S02E03.1080p.mkv"))
        assertEquals(CloudMetadata.Query("Example Show", "", "series"), CloudMetadata.query("Example.Show.S02.1080p"))
    }
    @Test fun `a site before the name and the word season are understood`() {
        assertEquals(CloudMetadata.Query("Example Film 2", "2024", null), CloudMetadata.query("www.ExampleSite.com - Example Film 2 2024 1080p.mkv"))
        assertEquals(CloudMetadata.Query("Example Show", "", "series"), CloudMetadata.query("Example Show Season 1"))
        assertEquals(CloudMetadata.Query("Open Season 2", "2008", null), CloudMetadata.query("Open.Season.2.2008.1080p.mkv"))
    }
    @Test fun `a download without a telling name is named after its biggest video`() {
        val files = listOf(CloudFile(1, "Sample.mkv", 5), CloudFile(2, "Example.Show.S01E02.1080p.mkv", 900), CloudFile(3, "notes.txt", 2000))
        assertEquals(CloudMetadata.Query("Example Show", "", "series"), CloudMetadata.query("4b03d21d147a071b30e0bcaecf52ba9af5368e3e", files))
        assertEquals(CloudMetadata.Query("Example Show", "", "series"), CloudMetadata.query("Torrentio", files))
        assertEquals("1999", CloudMetadata.query("Other.Film.1999.mkv", files)?.year)
        assertNull(CloudMetadata.query("4b03d21d147a071b30e0bcaecf52ba9af5368e3e", emptyList()))
    }
    @Test fun `artwork is remembered, a title without any is asked for again after a day`() {
        val saved = HashMap<String, String>(); var time = 1_000L; var asked = 0
        val art = CloudArtwork({ saved[it] }, saved::set, { saved.size }, saved::clear) { time }
        val show = CloudMetadata.Query("Example Show", "", "series"); val other = CloudMetadata.Query("Unknown", "", null)
        repeat(2) { assertEquals("https://p", art.find(show) { asked++; MediaItemData("tt1234567", "series", "Example Show", poster = "https://p") }?.poster) }
        assertEquals(1, asked)
        repeat(2) { assertEquals(false, art.find(other) { asked++; null }?.found) }
        assertEquals(2, asked)
        time += CloudArtwork.KEEP_MISSING
        art.find(other) { asked++; null }; assertEquals(3, asked)
        assertNull(art.find(CloudMetadata.Query("Offline", "", null)) { error("offline") }); assertEquals(2, saved.size)
    }
    @Test fun `ambiguous titles are not assigned posters from an arbitrary remake`() {
        val one = MediaItemData("tt1234567", "movie", "Example", "1990")
        val two = one.copy(imdbId = "tt7654321", year = "2025")
        assertNull(CloudMetadata.match(CloudMetadata.Query("Example", "", null), listOf(one, two)))
        assertEquals(two, CloudMetadata.match(CloudMetadata.Query("Example", "2025", null), listOf(one, two)))
        assertNull(CloudMetadata.match(CloudMetadata.Query("Example", "2024", null), listOf(one, two)))
    }
    @Test fun `partial search matches and different media types are rejected`() {
        val movie = MediaItemData("tt1234567", "movie", "Example Show")
        assertNull(CloudMetadata.match(CloudMetadata.Query("Example", "", null), listOf(movie)))
        assertNull(CloudMetadata.match(CloudMetadata.Query("Example Show", "", "series"), listOf(movie)))
        assertNull(CloudMetadata.query("1080p.WEB-DL.mkv"))
    }
}
