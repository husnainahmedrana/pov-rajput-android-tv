package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

/**
 * Search by description ("the film where they steal dreams", "90s heist films like Heat"): the viewer's own AI key
 * turns the words into a short list of titles, and the app looks each one up in the catalog itself. The key is sent
 * only to the AI service the viewer picked, never to our servers. IMDb ids from the model are never trusted: every
 * pick is matched by title and year against the catalog, and picks that match nothing are dropped.
 */
class AiSearch(
    private val pause: (Long) -> Unit = Thread::sleep,
    // The whole list is written before the first byte comes: an ordinary answer takes 5–20 s, a slow one far longer.
    private val post: (String, Map<String, String>, JSONObject) -> JSONObject = { url, headers, body -> Net.json(url, "POST", headers, body, waitMs = 90_000) },
) {
    /** The AI answered, but with nothing usable; asked again it usually does better. */
    private class Unreadable(message: String) : IllegalStateException(message)

    enum class Provider(val id: String, val label: String, val defaultModel: String, val models: List<String>) {
        GEMINI("gemini", "Gemini", "gemini-flash-latest", listOf("gemini-flash-latest", "gemini-flash-lite-latest", "gemini-pro-latest")),
        CLAUDE("claude", "Claude", "claude-opus-5-5", listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5")),
        OPENAI("openai", "ChatGPT", "gpt-5-mini", listOf("gpt-5-mini", "gpt-5-nano", "gpt-5")),
        CUSTOM("custom", "OpenAI-compatible", "", emptyList());

        companion object {
            fun of(id: String): Provider? = entries.firstOrNull { it.id == id }
        }
    }

    data class Setup(val provider: Provider, val key: String, val model: String, val address: String = "") {
        // A custom server (a local Ollama, say) may need no key; the others always do.
        val ready get() = model.isNotBlank() && if (provider == Provider.CUSTOM) address.isNotBlank() else key.isNotBlank()
    }

    data class Pick(val title: String, val year: Int?, val type: String)

    /** Asks the AI for titles that fit [query]. Blocking: call from a worker thread. */
    fun ask(setup: Setup, query: String, shown: List<String> = emptyList()): List<Pick> {
        val asked = query.trim().take(MAX_QUERY)
        require(asked.isNotEmpty())
        // "More results": the titles already on screen go along, so the AI names new ones instead of the same list.
        val words = if (shown.isEmpty()) asked else "$asked\n\nAlready shown, do not repeat any of these: " + shown.take(MAX_SHOWN).joinToString("; ")
        val started = System.nanoTime()
        fun seconds() = (System.nanoTime() - started) / 1_000_000_000
        var tries = 0
        while (true) {
            tries++
            // The log says what went wrong and how long it took, never the key or the viewer's words.
            try {
                val text = when (setup.provider) {
                    Provider.GEMINI -> gemini(setup, words)
                    Provider.CLAUDE -> claude(setup, words)
                    Provider.OPENAI -> openAi(OPENAI_URL, setup, words)
                    Provider.CUSTOM -> openAi(setup.address, setup, words)
                }
                return parse(text).also { android.util.Log.i(TAG, "${setup.provider.id}: ${it.size} titles after ${seconds()} s, try $tries") }
            } catch (error: Exception) {
                val wait = retryAfter(error, tries).takeIf { seconds() < GIVE_UP_SECONDS }
                android.util.Log.w(TAG, "${setup.provider.id}: failed after ${seconds()} s, try $tries: " +
                    (if (error is ApiException) "HTTP ${error.code} ${error.errorKey}" else error.javaClass.simpleName) + if (wait != null) ", asking again" else "")
                pause(wait ?: throw error)
            }
        }
    }

    /** Milliseconds to wait before asking again; null when that wouldn't help (a wrong key, a declined search, a full wait). */
    private fun retryAfter(error: Exception, tries: Int): Long? {
        if (tries >= MAX_TRIES) return null
        val worthIt = when (error) {
            is Unreadable -> true
            is ApiException -> error.code in BUSY && error.retryAfterSeconds <= 10 || error.code == 0 && error.errorKey != Net.TIMED_OUT
            else -> false
        }
        return if (worthIt) maxOf(error.let { (it as? ApiException)?.retryAfterSeconds ?: 0 } * 1000L, tries * 1500L) else null
    }

    private fun gemini(setup: Setup, words: String): String {
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray().put(JSONObject().put("text", words)))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json"))
        val answer = post("https://generativelanguage.googleapis.com/v1beta/models/${Net.encode(setup.model)}:generateContent",
            mapOf("x-goog-api-key" to setup.key), body)
        val parts = answer.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: throw answer.optJSONObject("promptFeedback")?.optString("blockReason")?.takeIf { it.isNotBlank() }
                ?.let { IllegalStateException("Gemini declined this search ($it).") } ?: Unreadable("Gemini sent no answer.")
        return (0 until parts.length()).joinToString("") { parts.optJSONObject(it)?.optString("text").orEmpty() }
    }

    private fun claude(setup: Setup, words: String): String {
        val schema = JSONObject().put("type", "object").put("additionalProperties", false).put("required", JSONArray().put("titles"))
            .put("properties", JSONObject().put("titles", JSONObject().put("type", "array").put("items",
                JSONObject().put("type", "object").put("additionalProperties", false)
                    .put("required", JSONArray().put("title").put("year").put("type"))
                    .put("properties", JSONObject()
                        .put("title", JSONObject().put("type", "string"))
                        .put("year", JSONObject().put("type", "integer"))
                        .put("type", JSONObject().put("type", "string").put("enum", JSONArray().put("movie").put("series")))))))
        val body = JSONObject()
            .put("model", setup.model)
            .put("max_tokens", 4000)
            .put("system", SYSTEM)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", words)))
            // A title list is a quick job: low effort keeps the wait and the cost down.
            .put("output_config", JSONObject().put("effort", "low").put("format", JSONObject().put("type", "json_schema").put("schema", schema)))
        val headers = mutableMapOf("x-api-key" to setup.key, "anthropic-version" to ANTHROPIC_VERSION)
        // On a safety decline the newest Opus/Sonnet models re-run the request on a fallback model in the same call.
        if (setup.model in FALLBACK_MODELS) { headers["anthropic-beta"] = "server-side-fallback-2026-07-01"; body.put("fallbacks", "default") }
        val answer = post("https://api.anthropic.com/v1/messages", headers, body)
        if (answer.optString("stop_reason") == "refusal") throw IllegalStateException("Claude declined this search. Try other words.")
        val content = answer.optJSONArray("content") ?: throw Unreadable("Claude sent no answer.")
        return (0 until content.length()).mapNotNull { content.optJSONObject(it)?.takeIf { block -> block.optString("type") == "text" }?.optString("text") }
            .joinToString("")
    }

    private fun openAi(address: String, setup: Setup, words: String): String {
        val body = JSONObject()
            .put("model", setup.model)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", SYSTEM))
                .put(JSONObject().put("role", "user").put("content", words)))
            // json_object (not json_schema) because most OpenAI-compatible servers (OpenRouter, Groq, Ollama…) take it.
            .put("response_format", JSONObject().put("type", "json_object"))
        val headers = if (setup.key.isBlank()) emptyMap() else mapOf("Authorization" to "Bearer ${setup.key}")
        val answer = post(chatAddress(address), headers, body)
        return answer.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content")
            ?.takeIf { it.isNotBlank() } ?: throw Unreadable("The AI sent no answer.")
    }

    companion object {
        const val PROVIDER_KEY = "ai.provider"
        const val SECRET_KEY = "ai.key"
        const val MODEL_KEY = "ai.model"
        const val ADDRESS_KEY = "ai.address"
        const val MAX_QUERY = 300
        private const val TAG = "PovAi"
        private const val MAX_TRIES = 3
        /** Past this the viewer has waited long enough: no new try. */
        private const val GIVE_UP_SECONDS = 60
        private val BUSY = setOf(429, 500, 502, 503, 504, 529)
        const val MAX_PICKS = 40
        const val MAX_SHOWN = 200
        const val OPENAI_URL = "https://api.openai.com/v1"
        const val ANTHROPIC_VERSION = "2026-10-21"
        private val FALLBACK_MODELS = setOf("claude-opus-5-5", "claude-sonnet-5-5")

        internal val SYSTEM = """
            You help people find movies and TV shows to watch. The user describes what they want: a plot they half remember,
            an actor, a mood, "like X", a decade, a language. Reply with JSON only, in this exact shape:
            {"titles":[{"title":"Inception","year":2010,"type":"movie"}]}
            Rules: up to $MAX_PICKS real, released titles, best match first. "title" is the original English release title as
            listed on IMDb, with no year or extra words. "year" is the first release year (for a show, the year it started).
            "type" is "movie" or "series". If the user names one specific title, put it first. Never invent titles.
        """.trimIndent()

        fun load(get: (String) -> String): Setup? {
            val provider = Provider.of(get(PROVIDER_KEY)) ?: return null
            return Setup(provider, get(SECRET_KEY), get(MODEL_KEY).ifBlank { provider.defaultModel }, get(ADDRESS_KEY))
                .takeIf { it.ready }
        }

        /** "https://openrouter.ai/api/v1" (or with /chat/completions already on it) → the chat completions address. */
        fun chatAddress(address: String): String {
            val base = address.trim().trimEnd('/')
            return if (base.endsWith("/chat/completions")) base else "$base/chat/completions"
        }

        /** Reads the model's JSON, tolerating code fences, a bare array, or text around the object. */
        fun parse(text: String): List<Pick> {
            val cleaned = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            val array = runCatching { JSONObject(cleaned).optJSONArray("titles") ?: JSONObject(cleaned).optJSONArray("results") }.getOrNull()
                ?: runCatching { JSONArray(cleaned) }.getOrNull()
                ?: cleaned.indexOf('{').takeIf { it >= 0 }?.let { start ->
                    runCatching { JSONObject(cleaned.substring(start, cleaned.lastIndexOf('}') + 1)).optJSONArray("titles") }.getOrNull()
                }
                ?: throw Unreadable("The AI's answer could not be read. Try again.")
            return (0 until array.length()).mapNotNull { index ->
                val entry = array.optJSONObject(index) ?: return@mapNotNull null
                val title = entry.optString("title").trim().takeIf { it.isNotEmpty() && it.length <= 200 } ?: return@mapNotNull null
                val year = entry.opt("year")?.toString()?.take(4)?.toIntOrNull()?.takeIf { it in 1880..2100 }
                val type = when (entry.optString("type").lowercase(Locale.ROOT)) { "series", "show", "tv", "tv show", "tvseries" -> "series"; else -> "movie" }
                Pick(title, year, type)
            }.distinctBy { normalize(it.title) to it.type }.take(MAX_PICKS)
        }

        /** Lower case letters and digits only, accents removed, a leading "the" dropped: "The Dark Knight" = "dark knight". */
        fun normalize(title: String): String {
            val plain = Normalizer.normalize(title.lowercase(Locale.ROOT).replace("&", " and "), Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            return plain.replace(Regex("[^a-z0-9]+"), " ").trim().removePrefix("the ").replace(" ", "")
        }

        /** The catalog result that is this pick: same type, same title (or one starts with the other), year within one. */
        fun bestMatch(pick: Pick, found: List<MediaItemData>): MediaItemData? {
            val wanted = normalize(pick.title)
            if (wanted.isEmpty()) return null
            fun yearOk(item: MediaItemData) = pick.year == null || item.year.take(4).toIntOrNull()?.let { kotlin.math.abs(it - pick.year) <= 1 } != false
            val sameType = found.filter { it.type == pick.type && it.imdbId.isNotBlank() }
            return sameType.firstOrNull { normalize(it.title) == wanted && yearOk(it) }
                ?: sameType.firstOrNull { val name = normalize(it.title); name.isNotEmpty() && (name.startsWith(wanted) || wanted.startsWith(name)) && yearOk(it) && pick.year != null }
        }
    }
}
