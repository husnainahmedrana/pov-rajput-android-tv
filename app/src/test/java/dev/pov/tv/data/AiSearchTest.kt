package dev.pov.tv.data

import org.json.JSONArray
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
class AiSearchTest {
    @Test fun `reads the titles object, a bare array and an answer in code fences`() {
        val picks = AiSearch.parse("""{"titles":[{"title":"Inception","year":2010,"type":"movie"},{"title":"Dark","year":"2017","type":"tv"}]}""")
        assertEquals(listOf(AiSearch.Pick("Inception", 2010, "movie"), AiSearch.Pick("Dark", 2017, "series")), picks)
        assertEquals("Heat", AiSearch.parse("""[{"title":"Heat","year":1995,"type":"movie"}]""").single().title)
        assertEquals("Heat", AiSearch.parse("```json\n{\"titles\":[{\"title\":\"Heat\",\"year\":1995}]}\n```").single().title)
        assertEquals("Heat", AiSearch.parse("Here you go: {\"titles\":[{\"title\":\"Heat\"}]} enjoy").single().title)
    }

    @Test fun `drops empty titles, repeats and impossible years`() {
        val picks = AiSearch.parse("""{"titles":[{"title":""},{"title":"Heat","year":1995},{"title":"heat","year":1995},{"title":"Up","year":99999}]}""")
        assertEquals(listOf("Heat", "Up"), picks.map { it.title })
        assertNull(picks[1].year)
    }

    @Test fun `matches by title and year, never by the model's id`() {
        val found = listOf(
            MediaItemData("tt0000001", "movie", "The Thing", "2011"),
            MediaItemData("tt0084787", "movie", "The Thing", "1982"),
            MediaItemData("tt0000003", "series", "The Thing", "1982"))
        assertEquals("tt0084787", AiSearch.bestMatch(AiSearch.Pick("Thing", 1982, "movie"), found)?.imdbId)
        assertNull(AiSearch.bestMatch(AiSearch.Pick("Inception", 2010, "movie"), found))
        assertEquals("tt0000003", AiSearch.bestMatch(AiSearch.Pick("The Thing", null, "series"), found)?.imdbId)
        assertEquals("amelie", AiSearch.normalize("Amélie"))
    }

    @Test fun `each provider gets its own request and the key goes only to it`() {
        val sent = mutableListOf<Triple<String, Map<String, String>, JSONObject>>()
        val answer = """{"titles":[{"title":"Heat","year":1995,"type":"movie"}]}"""
        val ai = AiSearch { url, headers, body ->
            sent += Triple(url, headers, body)
            when {
                "googleapis" in url -> JSONObject().put("candidates", JSONArray().put(JSONObject().put("content", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", answer))))))
                "anthropic" in url -> JSONObject().put("stop_reason", "end_turn").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", answer)))
                else -> JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", answer))))
            }
        }
        for (provider in AiSearch.Provider.entries) {
            val setup = AiSearch.Setup(provider, "k-${provider.id}", provider.defaultModel.ifBlank { "llama3" }, "http://192.168.1.5:11434/v1/")
            assertEquals("Heat", ai.ask(setup, "  bank robbers vs cop, De Niro  ").single().title)
        }
        assertTrue(sent[0].first.startsWith("https://generativelanguage.googleapis.com/") && sent[0].second["x-goog-api-key"] == "k-gemini")
        assertEquals("https://api.anthropic.com/v1/messages", sent[1].first)
        assertEquals("k-claude", sent[1].second["x-api-key"])
        assertEquals("json_schema", sent[1].third.getJSONObject("output_config").getJSONObject("format").getString("type"))
        assertEquals("https://api.openai.com/v1/chat/completions", sent[2].first)
        assertEquals("Bearer k-openai", sent[2].second["Authorization"])
        assertEquals("http://192.168.1.5:11434/v1/chat/completions", sent[3].first)
        assertTrue(sent.none { it.first.contains("k-") })
    }

    @Test fun `a custom server needs an address before it counts as set up`() {
        val store = mapOf(AiSearch.PROVIDER_KEY to "custom", AiSearch.SECRET_KEY to "x", AiSearch.MODEL_KEY to "llama3")
        assertNull(AiSearch.load { store[it].orEmpty() })
        assertEquals("gemini-flash-latest", AiSearch.load { mapOf(AiSearch.PROVIDER_KEY to "gemini", AiSearch.SECRET_KEY to "x")[it].orEmpty() }?.model)
    }
}
