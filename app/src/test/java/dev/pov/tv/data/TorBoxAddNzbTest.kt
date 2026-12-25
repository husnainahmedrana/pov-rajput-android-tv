package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Checked against TorBox's own API description (2026-12-25). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TorBoxAddNzbTest {
    private val sent = mutableListOf<Map<String, String>>()
    private val calls = mutableListOf<String>()
    private val credentials = object : TorBoxCredentials {
        override fun get(key: String) = "token"
        override fun put(key: String, value: String) = Unit
    }

    private fun api(get: () -> JSONObject = { JSONObject() }, answer: () -> JSONObject = { JSONObject(ADDED) }) = TorBoxApi(credentials,
        { address, method, _, _ -> calls += "$method ${address.substringAfter("/v1/api")}"; get() },
        upload = { address, fields, _, files ->
            assertTrue(address.endsWith("/usenet/createusenetdownload")); assertEquals(setOf("file"), files.keys)
            sent += fields; answer()
        })

    @Test fun sendsTheFileItsPasswordAndAShortEnoughName() {
        assertEquals(7L, api().addNzb(byteArrayOf(1), "x".repeat(400), onlyIfCached = true, password = "secret"))
        val fields = sent.single()
        assertTrue(fields.getValue("name").length < 200)
        assertEquals("secret", fields["password"]); assertEquals("true", fields["add_only_if_cached"]); assertEquals("-1", fields["post_processing"])
        assertFalse("link" in fields)
    }

    @Test fun nothingEmptyIsSent() {
        api().addNzb(byteArrayOf(1), " ", password = "")
        assertEquals(setOf("post_processing"), sent.single().keys)
    }

    @Test fun refusalsAreExplainedAndKeepTheirKey() {
        val plan = assertThrows(ApiException::class.java) { api { throw ApiException(403, "no", "PLAN_RESTRICTED_FEATURE") }.addNzb(byteArrayOf(1), "a") }
        assertTrue(plan.message!!.contains("Pro plan"))
        val cached = assertThrows(ApiException::class.java) { api { throw ApiException(404, "no", TorBoxApi.NOT_CACHED) }.addNzb(byteArrayOf(1), "a", true) }
        assertEquals(TorBoxApi.NOT_CACHED, cached.errorKey)
    }

    @Test fun oneDownloadIsReadByItsId() {
        assertEquals(7L, api({ JSONObject("""{"success":true,"error":null,"data":{"id":7,"download_state":"cached"}}""") }).usenetJob(7)!!.getLong("id"))
        assertEquals("GET /usenet/myitem?id=7&bypass_cache=true", calls.single())
        assertNull(api({ throw ApiException(404, "gone") }).usenetJob(7))
        assertThrows(ApiException::class.java) { api({ throw ApiException(500, "busy") }).usenetJob(7) }
    }

    @Test fun aDownloadSentEarlierIsWaitedForUntilItEndsOrFails() {
        fun fetching(json: String) = dev.pov.tv.TorBoxUsenetPlayback.stillFetching(JSONObject(json))
        assertTrue(fetching("""{"download_state":"downloading","download_finished":false}"""))
        assertTrue(fetching("""{"download_state":"queued"}"""))
        assertFalse(fetching("""{"download_state":"failed (Aborted)","download_finished":false}"""))
        assertFalse(fetching("""{"download_state":"expired","download_finished":true}"""))
    }

    private companion object { const val ADDED = """{"success":true,"error":null,"data":{"hash":"h","usenetdownload_id":7,"auth_id":"a"}}""" }
}
