package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MdbRatingsCacheTest {
    @Test fun `answers survive a restart and expire after three days`() {
        val file = File.createTempFile("mdb", ".json").also { it.delete() }
        var clock = 1_000_000L
        val ratings = listOf(MdbListRatings.Rating("imdb", 8.1), MdbListRatings.Rating("tomatoes", 93.0, certified = true))
        MdbRatingsCache(file) { clock }.apply { put("tt0111161", ratings); flush() }

        val reopened = MdbRatingsCache(file) { clock }
        assertEquals(ratings, reopened.get("tt0111161"))
        assertNull(reopened.get("tt0000001"))

        clock += MdbRatingsCache.TTL_MS + 1
        assertNull(MdbRatingsCache(file) { clock }.get("tt0111161"))
        file.delete()
    }
}
