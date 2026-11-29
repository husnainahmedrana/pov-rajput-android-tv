package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TraktApiTest {
    private class Memory : WeTrakrCredentials {
        val values = mutableMapOf<String, String>()
        @Synchronized override fun get(key: String) = values[key].orEmpty()
        @Synchronized override fun put(values: Map<String, String>) { this.values.putAll(values) }
    }
    private class Harness {
        val store = Memory()
        var time = 1_800_000_000_000L
        val calls = mutableListOf<String>()
        var handler: (String, String) -> String = { _, _ -> "[]" }
        val api = TraktApi(store, { path, method, _, _ -> synchronized(calls) { calls.add("$method $path") }; handler(path, method) }, { time }, { time }, { })
        fun connect() { store.put(mapOf("access_token" to "fixture-access", "refresh_token" to "fixture-refresh",
            "expires_at" to (time + 6 * 86_400_000L).toString(), "account_revision" to UUID.randomUUID().toString())) }
    }
    private val movie = PlaybackIdentity("tt1234567", "movie", "Example")

    @Test fun `sign-in and refresh go to auth host, everything else to api host`() {
        assertEquals("https://auth.trakt.tv/oauth/token", TraktApi.urlFor("/oauth/token"))
        assertEquals("https://auth.trakt.tv/oauth/device/code", TraktApi.urlFor("/oauth/device/code"))
        assertEquals("https://api.trakt.tv/scrobble/start", TraktApi.urlFor("/scrobble/start"))
    }

    @Test fun `a read rate limit does not hold up a scrobble`() {
        val h = Harness(); h.connect()
        h.handler = { path, method ->
            if (method == "GET") throw ApiException(429, "busy", retryAfterSeconds = 120)
            assertEquals("/scrobble/start", path); """{"action":"start","progress":10}"""
        }
        assertEquals(429, (runCatching { h.api.watchedStamp() }.exceptionOrNull() as ApiException).code)
        assertNotNull(h.api.waitMessage())
        assertTrue(h.api.progressForAccount(movie, 10.0, "start", h.api.accountRevision(), h.api.scrobbleRevision()))
        assertTrue("POST /scrobble/start" in h.calls)
    }

    @Test fun `a sign-in code limit does not pause syncing`() {
        val h = Harness(); h.connect()
        h.handler = { path, _ -> if (path == "/oauth/device/code") throw ApiException(429, "busy", retryAfterSeconds = 600) else "{\"movies\":{\"watched_at\":\"x\"},\"episodes\":{}}" }
        assertEquals(429, (runCatching { h.api.startDeviceAuth() }.exceptionOrNull() as ApiException).code)
        assertNull(h.api.waitMessage())
        h.api.watchedStamp()
    }

    @Test fun `a sign-in that can no longer be renewed asks to link again`() {
        val h = Harness(); h.connect()
        assertNull(h.api.relinkMessage())
        h.time += 7 * 86_400_000L
        h.handler = { path, _ -> if (path == "/oauth/token") throw ApiException(400, "invalid_grant", "invalid_grant") else "[]" }
        assertEquals(400, (runCatching { h.api.watchedStamp() }.exceptionOrNull() as ApiException).code)
        assertFalse(h.api.signedIn())
        assertNotNull(h.api.relinkMessage())
        h.api.disconnect()
        assertNull("A deliberate disconnect is not a lapsed sign-in", h.api.relinkMessage())
    }

    @Test fun `removing from continue watching reads first, then deletes`() {
        val h = Harness(); h.connect()
        h.handler = { path, method ->
            when {
                method == "GET" && path == "/sync/playback/movies" -> """[{"id":77,"progress":40,"movie":{"title":"Example","ids":{"imdb":"tt1234567"}}}]"""
                method == "DELETE" -> { assertEquals("/sync/playback/77", path); "" }
                else -> "[]"
            }
        }
        h.api.removeContinueWatching(movie, h.api.accountRevision())
        assertEquals(listOf("GET /sync/playback/movies", "DELETE /sync/playback/77"), h.calls)
        assertFalse(h.api.progressForAccount(movie, 50.0, "pause", h.api.accountRevision(), h.api.scrobbleRevision()))
        h.api.allowPlayback(movie)
        h.handler = { _, _ -> """{"action":"pause","progress":50}""" }
        assertTrue(h.api.progressForAccount(movie, 50.0, "pause", h.api.accountRevision(), h.api.scrobbleRevision()))
    }
}
