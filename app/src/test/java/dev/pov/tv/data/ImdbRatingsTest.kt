package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ImdbRatingsTest {
    private fun episode(season: Int, number: Int, rating: Any?, votes: Int = 1000) =
        """{"node":{"series":{"episodeNumber":{"episodeNumber":$number,"seasonNumber":$season}},
            "ratingsSummary":{"aggregateRating":${rating ?: "null"},"voteCount":$votes}}}"""

    @Test fun `a season answer gives the show score and each episode's own score`() {
        val json = JSONObject("""{"data":{"title":{"ratingsSummary":{"aggregateRating":9.5,"voteCount":2702330},
            "episodes":{"episodes":{"edges":[${episode(1, 1, 9.1, 87422)},${episode(1, 2, 8.6)},
            ${episode(2, 1, 8.0)},${episode(1, 3, null, 0)}]}}}}}""")
        val scores = ImdbRatings.parseSeason(json, 1)!!
        assertEquals("9.5", scores.title!!.label)
        assertEquals("2.7M", scores.title!!.votesLabel)
        // Another season's episode and one with no votes yet are left out.
        assertEquals(setOf(1, 2), scores.episodes.keys)
        assertEquals("9.1", scores.episodes.getValue(1).label)
        assertEquals("87K", scores.episodes.getValue(1).votesLabel)
    }

    @Test fun `a request through the client is parsed and a failure is null`() {
        val ok = ImdbRatings { """{"data":{"title":{"ratingsSummary":{"aggregateRating":8.8,"voteCount":2600000}}}}""" }
        assertEquals("8.8", ok.title("tt1375666")!!.label)
        assertNull(ImdbRatings { throw ApiException(403, "Forbidden") }.title("tt1375666"))
        assertNull(ImdbRatings { "<html>403 Forbidden</html>" }.season("tt0903747", 1))
        assertNull(ImdbRatings { """{"data":{"title":null}}""" }.season("tt0903747", 1))
    }

    @Test fun `nearby lookups keep each rating with its requested title and distinguish unrated from unavailable`() {
        val ids = listOf("tt1234567", "tt1234568", "tt1234569")
        val unrated = mutableListOf<String>()
        val api = ImdbRatings { request ->
            val vars = request.getJSONObject("variables")
            ids.forEachIndexed { i, id -> assertEquals(id, vars.getString("id$i")) }
            """{"data":{"t2":null,"t1":{"ratingsSummary":{"aggregateRating":null,"voteCount":0}},
                "t0":{"ratingsSummary":{"aggregateRating":8.3,"voteCount":1200}}}}"""
        }
        assertEquals(mapOf(ids[0] to ImdbRatings.Score(8.3, 1200)), api.nearby(ids) { unrated += it })
        assertEquals(listOf(ids[1]), unrated)

        val partial = ImdbRatings { """{"errors":[{"message":"temporarily unavailable"}],
            "data":{"t0":{"ratingsSummary":{"aggregateRating":null}}}}""" }
        unrated.clear()
        assertEquals(emptyMap<String, ImdbRatings.Score>(), partial.nearby(ids) { unrated += it })
        assertEquals(emptyList<String>(), unrated)
    }

    @Test fun `scores show one decimal and votes are compact`() {
        assertEquals("8.0", ImdbRatings.Score(8.0, 1).label)
        assertEquals("950", ImdbRatings.compactVotes(950))
        assertEquals("1.2K", ImdbRatings.compactVotes(1_234))
        assertEquals("12K", ImdbRatings.compactVotes(12_000))
        assertEquals("654K", ImdbRatings.compactVotes(654_321))
        assertEquals("1M", ImdbRatings.compactVotes(1_000_000))
        assertNull(ImdbRatings.score(JSONObject("""{"aggregateRating":0,"voteCount":0}""")))
    }

    @Test fun `original air dates come with the season, also for unaired episodes, and partial dates are ignored`() {
        val json = JSONObject("""{"data":{"title":{"ratingsSummary":null,"episodes":{"episodes":{"edges":[
            {"node":{"series":{"episodeNumber":{"episodeNumber":1,"seasonNumber":1}},"releaseDate":{"day":20,"month":1,"year":2008},
             "ratingsSummary":{"aggregateRating":9.1,"voteCount":87422}}},
            {"node":{"series":{"episodeNumber":{"episodeNumber":2,"seasonNumber":1}},"releaseDate":{"day":25,"month":6,"year":2027},
             "ratingsSummary":{"aggregateRating":null,"voteCount":0}}},
            {"node":{"series":{"episodeNumber":{"episodeNumber":3,"seasonNumber":1}},"releaseDate":{"day":null,"month":null,"year":2027}}}
        ]}}}}}""")
        val scores = ImdbRatings.parseSeason(json, 1)!!
        assertNull(scores.title)
        assertEquals(setOf(1), scores.episodes.keys)
        assertEquals(mapOf(1 to java.time.LocalDate.of(2008, 1, 20), 2 to java.time.LocalDate.of(2027, 6, 25)), scores.airDates)
    }

    @Test fun `episodes past the first 250 keep their IMDb air date`() {
        // A long soap season: page one ends at episode 250, episode 251 is on the next page.
        fun page(first: Int, last: Int, endCursor: String, hasNextPage: Boolean): String {
            val edges = (first..last).joinToString(",") { n ->
                val (day, month, year) = when (n) {
                    250 -> Triple(10, 4, 1974)
                    251 -> Triple(11, 4, 1974)
                    else -> Triple(1, 1, 1974)
                }
                """{"node":{"series":{"episodeNumber":{"episodeNumber":$n,"seasonNumber":1}},
                    "releaseDate":{"day":$day,"month":$month,"year":$year},
                    "ratingsSummary":{"aggregateRating":8.0,"voteCount":100}}}"""
            }
            return """{"data":{"title":{"ratingsSummary":null,"episodes":{"episodes":{"edges":[$edges],
                "pageInfo":{"endCursor":"$endCursor","hasNextPage":$hasNextPage}}}}}}"""
        }
        val requests = mutableListOf<JSONObject>()
        val api = ImdbRatings { request ->
            requests += request
            if (request.getJSONObject("variables").isNull("after")) page(1, 250, "cursor-250", true)
            else page(251, 251, "cursor-251", false)
        }
        val scores = api.season("tt0069656", 1)!!
        assertEquals(java.time.LocalDate.of(1974, 4, 10), scores.airDates[250])
        assertEquals(java.time.LocalDate.of(1974, 4, 11), scores.airDates[251])
        assertEquals("8.0", scores.episodes.getValue(251).label)
        assertEquals(2, requests.size)
        assertEquals("cursor-250", requests[1].getJSONObject("variables").getString("after"))
        val query = requests[0].getString("query")
        assertTrue(query.contains("pageInfo { endCursor hasNextPage }"))
        assertEquals(query.count { it == '{' }, query.count { it == '}' })
    }

    @Test fun `a season answer without page info is read in one request`() {
        var calls = 0
        val api = ImdbRatings {
            calls++
            """{"data":{"title":{"ratingsSummary":{"aggregateRating":9.5,"voteCount":100},
                "episodes":{"episodes":{"edges":[${episode(1, 1, 9.1)}]}}}}}"""
        }
        val scores = api.season("tt0903747", 1)!!
        assertEquals(1, calls)
        assertEquals(setOf(1), scores.episodes.keys)
    }

    @Test fun `a failed second page keeps the first page's dates and scores`() {
        var calls = 0
        val api = ImdbRatings { request ->
            calls++
            if (request.getJSONObject("variables").isNull("after")) {
                """{"data":{"title":{"ratingsSummary":null,"episodes":{"episodes":{"edges":[
                    {"node":{"series":{"episodeNumber":{"episodeNumber":250,"seasonNumber":1}},
                     "releaseDate":{"day":10,"month":4,"year":1974},
                     "ratingsSummary":{"aggregateRating":8.0,"voteCount":100}}},
                    {"node":{"series":{"episodeNumber":{"episodeNumber":249,"seasonNumber":1}},
                     "releaseDate":{"day":9,"month":4,"year":1974},
                     "ratingsSummary":{"aggregateRating":8.0,"voteCount":100}}}],
                    "pageInfo":{"endCursor":"cursor-250","hasNextPage":true}}}}}}"""
            } else throw ApiException(503, "Service Unavailable")
        }
        val scores = api.season("tt0069656", 1)!!
        assertEquals(2, calls)
        assertEquals(java.time.LocalDate.of(1974, 4, 10), scores.airDates[250])
        assertEquals(setOf(249, 250), scores.airDates.keys)
    }
}
