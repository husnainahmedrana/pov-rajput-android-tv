package dev.pov.tv

import dev.pov.tv.data.AiSearch
import dev.pov.tv.data.ApiException
import dev.pov.tv.data.Net
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AiSearchRetryTest {
    private val setup = AiSearch.Setup(AiSearch.Provider.GEMINI, "key", "gemini-flash-latest")
    private val sent = mutableListOf<JSONObject>()
    private val waits = mutableListOf<Long>()
    private fun answer(text: String) = JSONObject().put("candidates", org.json.JSONArray().put(JSONObject().put("content",
        JSONObject().put("parts", org.json.JSONArray().put(JSONObject().put("text", text))))))
    private val good = answer("""{"titles":[{"title":"Heat","year":1995,"type":"movie"}]}""")
    private fun ai(vararg answers: () -> JSONObject) = AiSearch({ waits += it }) { _, _, body -> sent += body; answers[minOf(sent.size, answers.size) - 1]() }

    @Test fun aBusyServiceAndABrokenAnswerAreAskedAgain() {
        val picks = ai({ throw ApiException(503, "busy") }, { answer("""{"titles":[{"title":"He""") }, { good }).ask(setup, "heists")
        assertEquals("Heat", picks.single().title); assertEquals(listOf(1500L, 3000L), waits)
    }
    @Test fun itStopsAfterThreeTries() {
        assertThrows(ApiException::class.java) { ai({ throw ApiException(503, "busy") }).ask(setup, "heists") }
        assertEquals(3, sent.size)
    }
    @Test fun aWrongKeyALongWaitAndADeclineAreNotRepeated() {
        for (error in listOf(ApiException(403, "key"), ApiException(0, "slow", Net.TIMED_OUT), ApiException(429, "quota", "", 3600))) {
            sent.clear(); assertThrows(ApiException::class.java) { ai({ throw error }).ask(setup, "heists") }; assertEquals(1, sent.size)
        }
        sent.clear()
        assertThrows(IllegalStateException::class.java) { ai({ JSONObject("""{"promptFeedback":{"blockReason":"SAFETY"}}""") }).ask(setup, "heists") }
        assertEquals(1, sent.size); assertTrue(waits.isEmpty())
    }
    @Test fun aRefusedRequestIsNotRepeated() {
        assertThrows(ApiException::class.java) { ai({ throw ApiException(400, "no") }).ask(setup, "heists") }
        assertEquals(1, sent.size); assertTrue(waits.isEmpty())
    }
}
