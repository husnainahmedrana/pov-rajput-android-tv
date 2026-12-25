package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TorBoxConvertTest {
    private val hash = "a".repeat(40)
    private val values = HashMap(mapOf("torbox.token" to "fixture-secret"))
    private val credentials = object : TorBoxCredentials {
        override fun get(key: String) = values[key].orEmpty()
        override fun put(key: String, value: String) { values[key] = value }
    }
    private val asked = mutableListOf<String>()
    private val deleted = mutableListOf<Long>()
    private var creates = 0
    private var created = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())
    private var refusal: String? = null
    private var slow = 0
    private var trouble = 0
    private fun success(data: Any) = JSONObject().put("success", true).put("data", data)
    private val api = TorBoxApi(credentials, { url, _, _, body ->
        asked += url.substringAfter("/v1/api")
        when {
            "/requestdl" in url -> success("https://files.example/film.mkv?t=1")
            "/controltorrent" in url -> { deleted += body!!.getLong("torrent_id"); success(JSONObject()) }
            "mylist?id=" in url -> success(JSONObject().put("id", 7).put("created_at", created).put("name", "Film").put("download_finished", true).put("download_present", true)
                .put("files", JSONArray().put(JSONObject().put("id", 3).put("short_name", "film.mkv").put("name", "film.mkv").put("size", 9000))))
            "/createstream" in url && slow > 0 -> { slow--; throw ApiException(0, "Too slow", Net.TIMED_OUT) }
            "/createstream" in url -> refusal?.also { if (it == "ITEM_NOT_FOUND" || it == "STREAM_INFO_ERROR" && --trouble <= 0) refusal = null }?.let { JSONObject().put("success", false).put("error", it) } ?: success(JSONObject()
                .put("hls_url", "https://stream.example/play").put("metadata", JSONObject().put("audios", JSONArray()
                    .put(JSONObject().put("language", "hin")).put(JSONObject().put("language", "eng")))))
            else -> error("unexpected request")
        }
    }, { 0L }, { _, _, _ -> creates++; success(JSONObject().put("torrent_id", 7)) })

    @Test fun `a stored Usenet file is asked for by its number with the sound that was playing`() {
        val link = api.streamUrl("usenet", 12, 5)
        assertTrue(api.canConvert(link))
        val made = api.convert(link, 1080, "en")
        assertEquals("https://stream.example/play", made.url)
        assertEquals(1, made.audio)
        val last = asked.last()
        listOf("id=12", "file_id=5", "type=usenet", "chosen_audio_index=1", "chosen_resolution_index=5").forEach { assertTrue(it, it in last) }
        assertEquals(0, creates)
        api.removeConverted()
        assertTrue(deleted.isEmpty())
    }

    @Test fun `the track the player is on is asked for straight away`() {
        val link = api.streamUrl("usenet", 12, 5)
        assertEquals(1, api.convert(link, 1080, "en", track = 1).audio)
        assertEquals(1, asked.count { "/createstream" in it })
    }

    @Test fun `a torrent TorBox does not find straight after adding is asked for again`() {
        TorBoxFiles(credentials).remember("https://files.example/new", TorBoxFiles.Entry("torrents", 1, 1, hash, "film.mkv", 9000))
        refusal = "ITEM_NOT_FOUND"
        assertEquals("https://stream.example/play", api.convert("https://files.example/new", 1080, null).url)
        assertEquals(2, asked.count { "/createstream" in it })
    }

    @Test fun `a file TorBox has trouble with is asked for once more, then the reason is said`() {
        val link = api.streamUrl("usenet", 12, 5)
        refusal = "STREAM_INFO_ERROR"; trouble = 1
        assertEquals("https://stream.example/play", api.convert(link, 1080, null).url)
        refusal = "STREAM_INFO_ERROR"; trouble = 2
        assertEquals("STREAM_INFO_ERROR", assertThrows(ApiException::class.java) { api.convert(link, 1080, null) }.errorKey)
    }

    @Test fun `TorBox is given more time for a big file`() {
        val link = api.streamUrl("usenet", 12, 5)
        slow = 2
        assertEquals("https://stream.example/play", api.convert(link, 1080, null).url)
        slow = 3
        assertThrows(ApiException::class.java) { api.convert(link, 1080, null) }
    }

    @Test fun `the right sound track is remembered for the next time`() {
        val link = api.streamUrl("usenet", 12, 5)
        assertEquals(1, api.convert(link, 1080, "en").audio)
        asked.clear()
        assertEquals(1, api.convert(link, 1080, "en").audio)
        assertEquals(1, asked.count { "/createstream" in it })
    }

    @Test fun `a video that ended leaves the torrent of the next one alone`() {
        TorBoxFiles(credentials).remember("https://files.example/next", TorBoxFiles.Entry("torrents", 1, 1, hash, "film.mkv", 9000))
        api.convert("https://files.example/next", 1080, null)
        api.removeConverted("other:3")
        assertTrue(deleted.isEmpty())
        api.removeConverted(api.converted())
        assertEquals(1, deleted.size)
    }

    @Test fun `a torrent that had left the library is added again and removed afterwards`() {
        TorBoxFiles(credentials).remember("https://files.example/old", TorBoxFiles.Entry("torrents", 1, 1, hash, "film.mkv", 9000))
        api.convert("https://files.example/old", 720, null)
        assertEquals(1, creates)
        assertTrue("id=7&file_id=3&type=torrent" in asked.last() && "chosen_resolution_index=4" in asked.last())
        api.removeConverted(); api.removeConverted()
        assertEquals(listOf(7L), deleted)
    }

    @Test fun `a torrent the viewer keeps is never removed`() {
        created = "2026-01-01T00:00:00Z"
        TorBoxFiles(credentials).remember("https://files.example/old", TorBoxFiles.Entry("torrents", 1, 1, hash, "film.mkv", 9000))
        api.convert("https://files.example/old", 720, null)
        api.removeConverted()
        assertTrue(deleted.isEmpty())
    }

    @Test fun `without Pro the plan is named and other links are not offered`() {
        val link = api.streamUrl("torrents", 7, 3)
        refusal = "PLAN_RESTRICTED_FEATURE"
        assertTrue("Pro" in assertThrows(ApiException::class.java) { api.convert(link, 1080, null) }.message.orEmpty())
        assertFalse(api.canConvert("https://files.example/other.mkv"))
        assertFalse("files.example" in values["torbox.files"].orEmpty())
    }
}
