package dev.pov.tv

import dev.pov.tv.data.Reviews
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ReviewsTest {
    private val same = "Fascinating viewing. 'Lee' is very well made and expertly acted. As others have noted, it's quite the thing."

    @Test fun theSameReviewOnBothSitesIsShownOnce() {
        val tmdb = Reviews.fromTmdb(JSONObject().put("results", JSONArray()
            .put(JSONObject().put("author", "r96sk").put("content", same).put("created_at", "2024-09-20T00:01:00Z")
                .put("author_details", JSONObject().put("name", "").put("avatar_path", "/abc.jpg").put("rating", 8)))
            .put(JSONObject().put("author", "short").put("content", "Great!").put("author_details", JSONObject()))
            .put(JSONObject().put("author", "none").put("content", "No score was given with this one, only plenty of words about it.")
                .put("author_details", JSONObject().put("rating", JSONObject.NULL).put("avatar_path", JSONObject.NULL)))))
        assertEquals(listOf("r96sk", "none"), tmdb.map { it.author })
        assertEquals("https://image.tmdb.org/t/p/w185/abc.jpg", tmdb[0].avatar)
        assertEquals(listOf(8.0, 0.0), tmdb.map { it.rating })
        fun comment(name: String, text: String, language: String, rating: Any) = JSONObject().put("comment", text).put("language", language)
            .put("created_at", "2024-10-21T18:58:18.000Z").put("user_rating", JSONObject.NULL).put("user_stats", JSONObject().put("rating", rating))
            .put("user", JSONObject().put("username", name).put("name", JSONObject.NULL))
        val trakt = Reviews.fromTrakt(JSONArray().put(comment("r96sk", same.replace(". ", ".\r\n\r\n"), "en", 8))
            .put(comment("anna", "Kate Winslet is good, but this is one of those made-for-TV biopics.", "en", JSONObject.NULL))
            .put(comment("jan", "Een goede film over een fotograaf in de oorlog, zeker het kijken waard.", "nl", 7)), setOf("en"))
        assertEquals(listOf("r96sk", "anna"), trakt.map { it.author })
        assertEquals(listOf(8.0, 0.0), trakt.map { it.rating })
        assertEquals("2024-10-21", trakt[1].date)
        assertEquals(listOf("TMDB", "Trakt", "TMDB").sorted(), Reviews.merged(tmdb, trakt).map { it.source }.sorted())
        assertEquals(1, Reviews.merged(tmdb, trakt).count { it.author == "r96sk" })
    }

    @Test fun theFirstSiteShowsAtOnceAndTheOtherAddsToIt() {
        fun review(author: String, source: String) = Reviews.Review(author, "", 7.0, "2024-01-02", "$author wrote this. ".repeat(12).trim(), source)
        val folder = java.nio.file.Files.createTempDirectory("reviews").toFile(); val slow = java.util.concurrent.CountDownLatch(1)
        var time = 1_000L; val second = java.util.concurrent.TimeUnit.SECONDS
        val ask = dev.pov.tv.data.ReviewLoader(folder) { time }.ask("movie:tt0000001:en", { slow.await(); listOf(review("anna", "TMDB")) }, { listOf(review("jan", "Trakt")) })
        assertEquals(listOf("jan"), ask.first.get(5, second).map { it.author })
        assertEquals(false, ask.all.isDone)
        slow.countDown()
        assertEquals("what was shown keeps its place", listOf("jan", "anna"), ask.all.get(5, second).map { it.author })
        // Kept on the device: a new start asks nobody.
        var tries = 0
        while (folder.listFiles().orEmpty().none { it.name.endsWith(".json") } && tries++ < 100) Thread.sleep(20)
        val again = dev.pov.tv.data.ReviewLoader(folder) { time }.ask("movie:tt0000001:en", { error("asked") }, { error("asked") })
        assertEquals(ask.all.get(), again.all.get(5, second))
        // One site down: the other's still show, and the next visit asks again.
        time += 25 * 60 * 60_000L
        val loader = dev.pov.tv.data.ReviewLoader(folder) { time }
        assertEquals(listOf("jan"), loader.ask("movie:tt0000001:en", { error("down") }, { listOf(review("jan", "Trakt")) }).all.get(5, second).map { it.author })
        folder.deleteRecursively()
    }

    @Test fun advertsForTheirOwnSiteAreTakenOut() {
        assertEquals("Rating: A-\n\nThe weakest of the three. Still good.",
            Reviews.plain("Check out my full review @ https://example.com/dune-review/ Rating: A-\n\nThe weakest of the three. Still good."))
        assertEquals("Still good.", Reviews.plain("Still good. Read the review on my blog: www.example.com/a"))
        assertEquals("The trailer is at  and it spoils nothing.", Reviews.plain("The trailer is at https://example.com/t and it spoils nothing."))
    }

    @Test fun reviewsWithAScoreAndWordsComeFirst() {
        fun review(author: String, rating: Double, length: Int) = Reviews.Review(author, "", rating, "", author + "x".repeat(length), "Trakt")
        val all = listOf(review("banger", 0.0, 60), review("short", 9.0, 60), review("words", 0.0, 400), review("both", 7.0, 400))
        assertEquals(listOf("both", "short", "words"), Reviews.merged(all, emptyList()).map { it.author })
        // Too few others: nothing is left out.
        assertEquals(listOf("short", "banger"), Reviews.merged(all.take(2), emptyList()).map { it.author })
    }

    @Test fun markupIsTakenOutOfTheText() {
        assertEquals("A bold and quiet film.\n\nRead more & see 2 * 3 * 4, snake_case_name <3",
            Reviews.plain("# A **bold** and _quiet_ <em>film</em>.\r\n\r\n\r\n[Read more](https://example.com/x) &amp; see 2 * 3 * 4, snake_case_name <3"))
        assertEquals("He dies at the end.", Reviews.plain("[spoiler]He dies at the end.[/spoiler]"))
    }
}
