package dev.pov.tv.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackerRetryTest {
    @Test fun `rejected or invalid queued updates are dropped`() {
        listOf(400, 404, 409, 422).forEach { assertTrue("HTTP $it", Trackers.permanentFailure(ApiException(it, "x"))) }
        assertTrue(Trackers.permanentFailure(IllegalArgumentException("bad item")))
        assertTrue(Trackers.permanentFailure(java.time.format.DateTimeParseException("bad", "x", 0)))
    }

    @Test fun `network, sign-in, permission and rate-limit failures stay queued`() {
        listOf(0, 401, 403, 408, 410, 420, 423, 426, 429, 500, 502, 503).forEach {
            assertFalse("HTTP $it", Trackers.permanentFailure(ApiException(it, "x")))
        }
        assertFalse(Trackers.permanentFailure(java.io.IOException("offline")))
        assertFalse(Trackers.permanentFailure(IllegalStateException("store")))
    }

    @Test fun `log text carries the status and message only`() {
        val text = Trackers.describe(ApiException(403, "Forbidden", errorKey = "forbidden"))
        assertTrue(text, text.startsWith("HTTP 403 forbidden: Forbidden"))
    }
}
