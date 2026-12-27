package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The search page's results while typing, part by part. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LiveSearchTest {
    private val asked = ArrayList<String>()
    private fun metas(vararg titles: Pair<String, String>) = JSONObject("""{"metas":[${titles.joinToString(",") { """{"id":"${it.first}","name":"${it.second}"}""" }}]}""")
    private fun api(addon: MetadataSource?, addonAnswer: (String) -> JSONObject) = CatalogApi({ addon },
        { asked += it; addonAnswer(it) }, { asked += it; metas("tt0000009" to "From Cinemeta") })
    private val both = MetadataSource("Mine", "https://addon.example", mapOf("movie" to "find", "series" to "find"), false)

    @Test fun anAddonsNothingFoundStands() {
        val parts = api(both) { metas() }.searchParts("pahe")
        assertEquals(listOf("movie", "series"), parts.map { it.first })
        parts.forEach { assertTrue(it.second().isEmpty()) }
        assertTrue("Only the add-on is asked", asked.all { it.startsWith("https://addon.example/") })
    }

    @Test fun cinemetaAnswersWhenTheAddonFails() {
        val parts = api(both) { throw IllegalStateException("down") }.searchParts("pahe")
        assertEquals("From Cinemeta", parts[0].second().single().title)
    }

    @Test fun withoutAnAddonSuggestionsComeFirst() {
        val parts = api(null) { JSONObject("""{"d":[]}""") }.searchParts("Toy Sto")
        assertEquals(listOf("suggestions", "movie", "series"), parts.map { it.first })
        parts[0].second()
        assertTrue(asked.single(), asked.single().endsWith("/toy%20sto.json") || asked.single().endsWith("/toy+sto.json"))
    }

    @Test fun suggestionsKeepOnlyFilmsAndShows() {
        val found = api(null) { JSONObject() }.suggestions(JSONObject("""{"d":[
            {"id":"tt0903747","l":"Breaking Bad","qid":"tvSeries","y":2008,"yr":"2008-2013"},
            {"id":"in0000274","l":"Breaking Bad"},
            {"id":"tt0115751","l":"Breaking the Waves","qid":"movie","y":1996},
            {"id":"tt0000123","l":"A game","qid":"videoGame","y":2001},
            {"id":"nm0186505","l":"Bryan Cranston"}]}"""))
        assertEquals(listOf("series" to "Breaking Bad", "movie" to "Breaking the Waves"), found.map { it.type to it.title })
        assertEquals(listOf("2008-2013", "1996"), found.map { it.year })
    }

    @Test fun aCutSearchStartsNoMoreRequests() {
        val cut = Net.Cut()
        assertFalse(cut.done)
        cut.cut()
        assertTrue(cut.done)
        try { cut.add(java.net.URL("https://addon.example/").openConnection() as java.net.HttpURLConnection); fail("A cut search must not open connections") }
        catch (_: java.io.IOException) { }
    }
}
