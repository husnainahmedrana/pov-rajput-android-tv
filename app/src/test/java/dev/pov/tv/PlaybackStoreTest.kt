package dev.pov.tv

import android.content.Context
import dev.pov.tv.data.PlaybackIdentity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class PlaybackStoreTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val movie = PlaybackIdentity("tt1234567", "movie", "A Movie")

    @Before fun clearPreferences() {
        check(context.getSharedPreferences("playback", Context.MODE_PRIVATE).edit().clear().commit())
    }

    @Test fun `removing continue watching persists without losing resume or pending Trakt events`() {
        val store = PlaybackStore(context)
        store.save("source-a", "A Movie", movie, 60_000, 600_000)
        val revision = store.queue(movie, 10.0, "pause")
        store.hide("source-a", movie)
        val reopened = PlaybackStore(context)
        assertTrue(reopened.continueWatching().isEmpty())
        assertEquals(60_000, reopened.resume("source-a"))
        assertEquals(revision, reopened.pending().single().revision)
        // A periodic save from the current player must not immediately resurrect the item.
        reopened.save("source-a", "A Movie", movie, 70_000, 600_000)
        assertTrue(reopened.continueWatching().isEmpty())
        assertTrue(reopened.isHidden(identity = movie.copy(title = "Renamed")))
        reopened.show("source-b", movie)
        assertEquals(1, reopened.continueWatching().size)
    }

    @Test fun `hide is episode specific and cloud files without identities remain independent`() {
        val store = PlaybackStore(context)
        val one = movie.copy(type = "series", season = 1, episode = 1)
        val two = one.copy(episode = 2)
        store.save("one", "Episode 1", one, 60_000, 600_000)
        store.save("two", "Episode 2", two, 60_000, 600_000)
        store.save("cloud:a", "Cloud A", null, 60_000, 600_000)
        store.save("cloud:b", "Cloud B", null, 60_000, 600_000)
        store.hide("one", one); store.hide("cloud:a", null)
        assertEquals(setOf("two", "cloud:b"), store.continueWatching().map { it.key }.toSet())
        assertFalse(store.isHidden(identity = two))
        store.show("cloud:a", null)
        assertEquals(3, store.continueWatching().size)
    }

    @Test fun `successful older pause never acknowledges a newer completed event`() {
        val history = PlaybackStore(context)
        val pauseRevision = history.queue(movie, 25.0, "pause")
        val stopRevision = history.queue(movie, 100.0, "stop")
        assertNotEquals(pauseRevision, stopRevision)
        history.acknowledge(movie, pauseRevision)
        assertEquals(stopRevision, history.pending().single().revision)
        assertEquals("stop", history.pending().single().action)
        assertEquals(100.0, history.pending().single().percent, 0.001)
        history.acknowledge(movie, stopRevision)
        assertTrue(history.pending().isEmpty())
    }

    @Test fun `queue revision and acknowledgment work across separate activity stores`() {
        val main = PlaybackStore(context)
        val player = PlaybackStore(context)
        val old = main.queue(movie, 20.0, "pause")
        val recent = player.queue(movie.copy(title = "Updated title"), 80.0, "pause")
        main.acknowledge(movie, old)
        assertEquals(recent, player.pending().single().revision)
        main.acknowledge(movie, recent)
        assertTrue(player.pending().isEmpty())
    }

    @Test fun `concurrent stores preserve independent title updates`() {
        val first = PlaybackStore(context)
        val second = PlaybackStore(context)
        val executor = Executors.newFixedThreadPool(2)
        val begin = CountDownLatch(1)
        try {
            val writes = (1..16).map { index -> executor.submit {
                check(begin.await(10, TimeUnit.SECONDS))
                (if (index % 2 == 0) first else second).queue(movie.copy(imdbId = "tt${1000000 + index}"), index.toDouble(), "pause")
            } }
            begin.countDown()
            writes.forEach { it.get(30, TimeUnit.SECONDS) }
            assertEquals(16, first.pending().size)
            assertEquals(16, first.pending().map { it.identity.imdbId }.distinct().size)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun `legacy pending entries receive a stable persisted revision`() {
        val legacy = JSONArray().put(JSONObject().put("identity", movie.toJson()).put("percent", 44.0).put("action", "pause"))
        check(context.getSharedPreferences("playback", Context.MODE_PRIVATE).edit().putString("pending", legacy.toString()).commit())
        val first = PlaybackStore(context)
        val revision = first.pending().single().revision
        assertTrue(revision.isNotBlank())
        val reopened = PlaybackStore(context)
        assertEquals(revision, reopened.pending().single().revision)
        reopened.acknowledge(movie, revision)
        assertTrue(first.pending().isEmpty())
    }

    @Test fun `disconnect cleanup removes unsent progress but preserves local resume`() {
        val history = PlaybackStore(context)
        history.save("movie", movie.title, movie, 90_000, 900_000)
        history.queue(movie, 10.0, "pause")
        history.clearPending()
        assertTrue(history.pending().isEmpty())
        assertEquals(90_000L, history.resume("movie"))
    }

    @Test fun `shorter switched stream past its end does not erase the longer resumable point`() {
        val store = PlaybackStore(context)
        val silo = PlaybackIdentity("tt14688458", "series", "Silo", 2, 7)
        val key = "media:tt14688458:2:7"
        store.save(key, "Silo", silo, 77_000, 180_000)
        // The reported pair after switching to the 20.032-second stream: position past its own duration.
        store.save(key, "Silo", silo, 43_644, 20_032)
        assertEquals(77_000, store.resume(key))
        assertEquals(listOf(77_000L), store.continueWatching().map { it.position })
    }

    @Test fun `a save past the end of its own duration is not stored`() {
        val store = PlaybackStore(context)
        store.save("short", "Short", movie, 43_644, 20_032)
        assertTrue(store.recent().isEmpty())
        assertEquals(0, store.resume("short"))
    }

    @Test fun `finishing a shorter switched stream keeps the longer resumable point`() {
        val store = PlaybackStore(context)
        val silo = PlaybackIdentity("tt14688458", "series", "Silo", 2, 7)
        val key = "media:tt14688458:2:7"
        store.save(key, "Silo", silo, 77_000, 180_000)
        store.save(key, "Silo", silo, 20_032, 20_032)
        assertEquals(77_000, store.resume(key))
        assertEquals(1, store.continueWatching().size)
    }

    @Test fun `finishing the same stream still removes it from continue watching`() {
        val store = PlaybackStore(context)
        store.save("movie", movie.title, movie, 60_000, 600_000)
        store.save("movie", movie.title, movie, 600_000, 600_000)
        assertTrue(store.continueWatching().isEmpty())
        assertEquals(0, store.resume("movie"))
    }
}
