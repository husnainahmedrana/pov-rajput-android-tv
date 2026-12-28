package dev.pov.tv

import dev.pov.tv.data.ImdbRatings
import dev.pov.tv.data.MediaItemData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TitleLineTest {
    private val film = MediaItemData("tt5112584", "movie", "Lee", "2024", genres = listOf("Biography", "Drama", "History"), runtime = "117 min")

    @Test fun aFilmShowsGenresItsDayLengthAndAgeRating() {
        val facts = ImdbRatings { """{"data":{"t0":{"certificate":{"rating":"R"},"releaseDate":{"day":13,"month":9,"year":2024},
            "runtime":{"seconds":7020},"genres":{"genres":[{"text":"Drama"}]}},"t1":null}}""" }.facts(listOf("tt5112584", "tt0903747"))
        assertEquals(setOf("tt5112584"), facts.keys)
        assertEquals(LocalDate.of(2024, 9, 13), facts.getValue("tt5112584").released)
        assertEquals("Biography / Drama  |  13 Sep 2024  |  1h 57m  |  R", TitleLine.of(film, facts["tt5112584"]).toString())
        // Before IMDb has answered: what the catalog knows.
        assertEquals("Biography / Drama  |  2024  |  1h 57m", TitleLine.of(film, null).toString())
    }

    @Test fun aShowKeepsItsYearsAndABareCardIsFilledIn() {
        val facts = ImdbRatings.Facts("TV-MA", LocalDate.of(2008, 1, 20), 48, listOf("Crime", "Drama", "Thriller"))
        assertEquals(listOf("Crime / Drama", "2008-2013", "48m", "TV-MA"), TitleLine.parts(MediaItemData("tt0903747", "series", "Breaking Bad", "2008-2013"), facts))
        assertEquals(emptyList<String>(), TitleLine.parts(MediaItemData("tt1", "movie", "Unknown"), null))
    }

    @Test fun lengthsAreWrittenInOneStyle() {
        assertEquals(listOf("1h 36m", "1h 57m", "2h", "48m", "1h 48m"), listOf("1h36min", "117 min", "2h", "48 min", "1h 48m").map(TitleLine::length))
        assertNull(TitleLine.length("")); assertNull(TitleLine.length("N/A"))
    }

    @Test fun unratedIsNotAnAgeRating() {
        val facts = ImdbRatings { """{"data":{"t0":{"certificate":{"rating":"Not Rated"},"releaseDate":{"day":null,"month":null,"year":2027},"runtime":null,"genres":null}}}""" }.facts(listOf("tt5112584"))
        assertEquals(ImdbRatings.Facts("", null, 0, emptyList()), facts["tt5112584"])
    }
}
