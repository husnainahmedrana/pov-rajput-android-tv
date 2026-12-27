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

    @Test fun `a list liked a moment ago is found after a refresh`() {
        val h = Harness(); h.connect(); var lists = 1
        h.handler = { _, _ -> (1..lists).joinToString(",", "[", "]") { "{\"list\":{\"name\":\"L$it\",\"ids\":{\"trakt\":$it}}}" } }
        assertEquals(1, h.api.likedLists().size)
        lists = 2
        assertEquals("kept for a while", 1, h.api.likedLists().size)
        h.api.refreshLikedLists()
        assertEquals(listOf("1" to "L1", "2" to "L2"), h.api.likedLists())
    }

    @Test fun `a pasted list is found and its titles come in the picked order`() {
        val h = Harness(); h.connect()
        h.handler = { path, _ -> if (path == "/users/a/lists/b") """{"name":"Mine","ids":{"trakt":55}}""" else """[{"type":"movie","movie":{"title":"Example","ids":{"imdb":"tt1234567"}}}]""" }
        assertEquals("55" to "Mine", h.api.findList("/users/a/lists/b"))
        assertEquals("tt1234567", h.api.likedListPreview("55", ListSort.NEWEST).single().imdbId)
        assertEquals("GET /lists/55/items/movie,show?page=1&limit=20&sort_by=released&sort_how=desc", h.calls.last())
        h.api.likedListItems("55", ListSort.NEWEST)
        assertTrue(h.calls.last().startsWith("GET /lists/55/items/movie,show?sort_by=released&sort_how=desc&page=1"))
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

    @Test fun `Up Next is built from watched shows when Trakt refuses its own list to the app`() {
        val h = Harness(); h.connect()
        h.handler = { path, _ ->
            when {
                path.startsWith("/sync/progress/up_next") -> throw ApiException(403, "not for this app")
                path.startsWith("/sync/watched/shows") -> """[
                    {"last_watched_at":"2026-11-01T10:00:00.000Z","show":{"title":"Older","ids":{"trakt":2,"imdb":"tt0000002"}}},
                    {"last_watched_at":"2026-12-01T10:00:00.000Z","show":{"title":"Newer","ids":{"trakt":1,"imdb":"tt0000001"}}},
                    {"last_watched_at":"2026-10-01T10:00:00.000Z","show":{"title":"Finished","ids":{"trakt":3,"imdb":"tt0000003"}}}]"""
                path.startsWith("/shows/1/") -> """{"aired":10,"completed":4,"next_episode":{"season":1,"number":5,"title":"Five"}}"""
                path.startsWith("/shows/2/") -> """{"aired":8,"completed":2,"next_episode":{"season":2,"number":1}}"""
                path.startsWith("/shows/3/") -> """{"aired":6,"completed":6,"next_episode":null}"""
                else -> "[]"
            }
        }
        val next = h.api.nextEpisodes()
        assertEquals(listOf("tt0000001" to 5, "tt0000002" to 1), next.map { it.imdbId to it.episode })
        assertEquals(listOf(1, 2), next.map { it.season })
        // Read again within the cache time: no new requests.
        val before = h.calls.size
        h.api.nextEpisodes()
        assertEquals(before, h.calls.size)
    }
}
