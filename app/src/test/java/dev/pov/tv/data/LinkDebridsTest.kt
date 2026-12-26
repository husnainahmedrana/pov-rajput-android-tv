package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LinkDebridsTest {
    private val hash = "a".repeat(40)
    private val movie = PlaybackIdentity("tt1234567", "movie", "Movie")
    private val source = SourceItem("Movie.2024.1080p.mkv", "Torrentio", hash)

    /** Answers by URL prefix and records every request. */
    private class Fake(val answers: Map<String, String>) : LinkTransport {
        val calls = mutableListOf<String>()
        var getHeaders = emptyMap<String, String>()
        var failure: ApiException? = null
        var onGet: () -> Unit = {}
        private fun answer(method: String, url: String): String {
            calls += "$method $url"
            return answers.entries.firstOrNull { (prefix, _) -> "$method $url".startsWith(prefix) }?.value ?: "{}"
        }
        override fun get(url: String, headers: Map<String, String>): String {
            getHeaders = headers
            onGet()
            failure?.let { throw it }
            return answer("GET", url)
        }
        override fun delete(url: String, headers: Map<String, String>) = answer("DELETE", url)
        /** Requests ("METHOD url" prefix) that fail with this error, like Real-Debrid's 451 copyright refusal. */
        var refuse = emptyMap<String, ApiException>()
        override fun form(method: String, url: String, headers: Map<String, String>, fields: List<Pair<String, String>>): String {
            refuse.entries.firstOrNull { (prefix, _) -> "$method $url".startsWith(prefix) }?.let { calls += "$method $url"; throw it.value }
            return answer(method, url)
        }
        override fun json(method: String, url: String, headers: Map<String, String>, body: JSONObject) = answer(method, url)
        /** Uploaded files (address, field, file name, size); never touches the network. */
        val uploads = mutableListOf<List<Any>>()
        override fun upload(url: String, headers: Map<String, String>, field: String, fileName: String, bytes: ByteArray): String {
            uploads += listOf(url, field, fileName, bytes.size)
            return answer("UPLOAD", url)
        }
        /** Followed short links and the headers each got; never touches the network. */
        val followed = mutableListOf<Pair<String, Map<String, String>>>()
        override fun follow(url: String, headers: Map<String, String>): Triple<String, String, Long>? {
            followed += url to headers
            return Triple("https://cdn.example/${url.substringAfterLast('/')}.mkv", "Movie.2024.1080p.mkv", 4_000_000_000)
        }
    }

    private fun api(fake: Fake) = LinkDebrids({ "key-12345678" }, { _, _ -> }, fake, now = { 0L }, pause = {})

    @Test fun `pasted real-debrid key is trimmed validated saved and connected on reload`() {
        val credentials = mutableMapOf<String, String>()
        val fake = Fake(mapOf("GET https://api.real-debrid.com/rest/1.0/user" to """{"id":123,"username":"test"}"""))
        fun client() = LinkDebrids({ credentials[it].orEmpty() }, { id, key -> credentials[id] = key }, fake)
        assertFalse(client().connected("realdebrid"))
        client().setKey("realdebrid", " \nsynthetic-test-key\r\n ")
        assertEquals(mapOf("Authorization" to "Bearer synthetic-test-key"), fake.getHeaders)
        assertEquals("synthetic-test-key", credentials["realdebrid"])
        assertTrue(client().connected("realdebrid"))
        assertEquals(listOf("GET https://api.real-debrid.com/rest/1.0/user"), fake.calls)
    }

    @Test fun `failed validation never replaces a saved key`() {
        var saved = "previous-test-key"
        val client = LinkDebrids({ saved }, { _, key -> saved = key }, Fake(emptyMap()))
        assertThrows(IllegalStateException::class.java) { client.setKey("realdebrid", "replacement-test-key") }
        assertEquals("previous-test-key", saved)
    }

    @Test fun `network or authorization failure never marks an unsaved key connected`() {
        for (code in listOf(0, 401, 403, 429, 503)) {
            var saved = ""
            val fake = Fake(emptyMap()).apply { failure = ApiException(code, "Test failure") }
            val client = LinkDebrids({ saved }, { _, key -> saved = key }, fake)
            assertThrows(ApiException::class.java) { client.setKey("realdebrid", "synthetic-test-key") }
            assertEquals("", saved)
            assertFalse(client.connected("realdebrid"))
        }
    }

    @Test fun `cancel during account validation preserves the previous key`() {
        var saved = "previous-test-key"
        var cancelled = false
        val fake = Fake(mapOf("GET https://api.real-debrid.com/rest/1.0/user" to """{"id":123}"""))
            .apply { onGet = { cancelled = true } }
        val client = LinkDebrids({ saved }, { _, key -> saved = key }, fake)
        client.setKey("realdebrid", "replacement-test-key") { cancelled }
        assertEquals(1, fake.calls.size)
        assertEquals("previous-test-key", saved)
    }

    @Test fun `cancelled connection never starts validation or writes credentials`() {
        val fake = Fake(emptyMap())
        val client = LinkDebrids({ "" }, { _, _ -> fail("Cancelled request must not save") }, fake)
        client.setKey("realdebrid", "synthetic-test-key") { true }
        assertTrue(fake.calls.isEmpty())
    }

    @Test fun `real-debrid plays a cached torrent and keeps it`() {
        val fake = Fake(mapOf(
            "POST https://api.real-debrid.com/rest/1.0/torrents/addMagnet" to """{"id":"T1"}""",
            "GET https://api.real-debrid.com/rest/1.0/torrents/info/T1" to
                """{"status":"downloaded","files":[{"id":1,"path":"/Movie.2024.1080p.mkv","bytes":5,"selected":1}],"links":["https://real-debrid.com/d/X"]}""",
            "POST https://api.real-debrid.com/rest/1.0/unrestrict/link" to """{"download":"https://cdn.real-debrid.com/file.mkv"}"""))
        val prepared = api(fake).prepare("realdebrid", source, movie)!!
        assertEquals(listOf("Movie.2024.1080p.mkv"), prepared.files.map { it.name })
        assertEquals("https://cdn.real-debrid.com/file.mkv", api(fake).streamUrl(prepared, prepared.files.single()))
        assertTrue(fake.calls.none { it.startsWith("DELETE") })
    }

    private fun infringing() = ApiException(451, "The service request failed (HTTP 451).", "infringing_file")

    @Test fun `real-debrid skips and removes a cached torrent its copyright filter refuses at unrestrict`() {
        val fake = Fake(mapOf(
            "POST https://api.real-debrid.com/rest/1.0/torrents/addMagnet" to """{"id":"T3"}""",
            "GET https://api.real-debrid.com/rest/1.0/torrents/info/T3" to
                """{"status":"downloaded","files":[{"id":1,"path":"/Movie.2024.1080p.mkv","bytes":5,"selected":1}],"links":["https://real-debrid.com/d/X"]}""")
        ).apply { refuse = mapOf("POST https://api.real-debrid.com/rest/1.0/unrestrict/link" to infringing()) }
        assertNull(api(fake).prepare("realdebrid", source, movie))
        assertTrue("DELETE https://api.real-debrid.com/rest/1.0/torrents/delete/T3" in fake.calls)
    }

    @Test fun `real-debrid add refusal of a refused name reads as copyright, of a clean name as the account pause`() {
        val fake = Fake(emptyMap()).apply { refuse = mapOf("POST https://api.real-debrid.com/rest/1.0/torrents/addMagnet" to infringing()) }
        val named = assertThrows(IllegalStateException::class.java) {
            api(fake).prepare("realdebrid", SourceItem("Movie.2024.1080p.mkv", "Torrentio", hash, torrentName = "Movie [2024] WEB-DL 1080p"), movie)
        }
        assertTrue(named !is RealDebridPausedException && named.message!!.contains("copyright"))
        assertThrows(RealDebridPausedException::class.java) { api(fake).prepare("realdebrid", source, movie) }
    }

    @Test fun `real-debrid selects every video of a pack and plays this episode`() {
        val episode = PlaybackIdentity("tt9813792", "series", "From", 1, 1)
        val fake = Fake(mapOf(
            "POST https://api.real-debrid.com/rest/1.0/torrents/addMagnet" to """{"id":"T5"}""",
            "GET https://api.real-debrid.com/rest/1.0/torrents/info/T5" to
                """{"status":"waiting_files_selection","files":[{"id":1,"path":"/From.S01E01.mkv","bytes":9,"selected":0},{"id":2,"path":"/From.S01E02.mkv","bytes":8,"selected":0},{"id":3,"path":"/info.nfo","bytes":1,"selected":0}],"links":[]}"""))
        val calls = mutableListOf<List<Pair<String, String>>>()
        var clock = 0L
        val api = LinkDebrids({ "key-12345678" }, { _, _ -> }, object : LinkTransport by fake {
            override fun form(method: String, url: String, headers: Map<String, String>, fields: List<Pair<String, String>>): String {
                if (url.contains("selectFiles")) calls += fields
                return fake.form(method, url, headers, fields)
            }
        }, now = { clock += 1_000_000_000L; clock }, pause = {})
        api.prepare("realdebrid", SourceItem("From.S01E01.mkv", "Torrentio", hash), episode)
        assertEquals(listOf(listOf("files" to "1,2")), calls)
    }

    @Test fun `real-debrid drops pack files whose own names it refuses`() {
        val fake = Fake(mapOf(
            "POST https://api.real-debrid.com/rest/1.0/torrents/addMagnet" to """{"id":"T4"}""",
            "GET https://api.real-debrid.com/rest/1.0/torrents/info/T4" to
                """{"status":"downloaded","files":[{"id":1,"path":"/Movie.2024.1080p.WEB-DL.mkv","bytes":9,"selected":1},{"id":2,"path":"/Movie.2024.1080p.BluRay.x265.mkv","bytes":5,"selected":1}],"links":["https://real-debrid.com/d/A","https://real-debrid.com/d/B"]}""",
            "POST https://api.real-debrid.com/rest/1.0/unrestrict/link" to """{"download":"https://cdn.real-debrid.com/b.mkv"}"""))
        val prepared = api(fake).prepare("realdebrid", SourceItem("Movie 2024 pack", "Torrentio", hash), movie)!!
        assertEquals(listOf("Movie.2024.1080p.BluRay.x265.mkv"), prepared.files.map { it.name })
    }

    @Test fun `real-debrid removes a torrent that is not cached`() {
        val fake = Fake(mapOf(
            "POST https://api.real-debrid.com/rest/1.0/torrents/addMagnet" to """{"id":"T2"}""",
            "GET https://api.real-debrid.com/rest/1.0/torrents/info/T2" to """{"status":"downloading","files":[],"links":[]}"""))
        assertNull(api(fake).prepare("realdebrid", source, movie))
        assertTrue("DELETE https://api.real-debrid.com/rest/1.0/torrents/delete/T2" in fake.calls)
    }

    @Test fun `alldebrid uses the ready flag and deletes uncached magnets`() {
        val cached = Fake(mapOf(
            "POST https://api.alldebrid.com/v4/magnet/upload" to """{"status":"success","data":{"magnets":[{"id":7,"ready":true}]}}""",
            "POST https://api.alldebrid.com/v4/magnet/files" to
                """{"status":"success","data":{"magnets":[{"files":[{"n":"Movie","e":[{"n":"Movie.2024.1080p.mkv","s":9,"l":"https://alldebrid.com/f/Y"}]}]}]}}"""))
        assertEquals("https://alldebrid.com/f/Y", api(cached).prepare("alldebrid", source, movie)!!.files.single().link)
        val uncached = Fake(mapOf("POST https://api.alldebrid.com/v4/magnet/upload" to
            """{"status":"success","data":{"magnets":[{"id":8,"ready":false}]}}"""))
        assertNull(api(uncached).prepare("alldebrid", source, movie))
        assertTrue(uncached.calls.any { it.startsWith("GET https://api.alldebrid.com/v4/magnet/delete") && it.endsWith("id=8") })
    }

    @Test fun `premiumize answers the cache up front`() {
        val other = "b".repeat(40)
        val fake = Fake(mapOf("GET https://www.premiumize.me/api/cache/check" to """{"status":"success","response":[false,true]}"""))
        assertEquals(setOf(other), api(fake).cached("premiumize", listOf(hash, other)))
        assertEquals(emptySet<String>(), api(fake).cached("realdebrid", listOf(hash)))
    }

    @Test fun `torrin answers the cache up front and plays a ready torrent from its signed links without adding it`() {
        val other = "b".repeat(40)
        val fake = Fake(mapOf("POST https://api.torrin.app/api/availability" to
            """{"$hash":{"available":true,"files":[{"file_name":"Movie.2024.1080p.mkv","size":4000000000,"url":"https://beam-in.torrin.app/blobs/b_1?expires=1&sig=x"},
                {"file_name":"Sample.mkv","size":20000000,"url":"http://insecure.example/sample.mkv"}]},"$other":{"available":false}}"""))
        assertEquals(setOf(hash), api(fake).cached("torrin", listOf(hash, other)))
        val prepared = checkNotNull(api(fake).prepare("torrin", source, movie))
        assertEquals(listOf("Movie.2024.1080p.mkv"), prepared.files.map { it.name })
        assertEquals("https://beam-in.torrin.app/blobs/b_1?expires=1&sig=x", api(fake).streamUrl(prepared, prepared.files.single()))
        // Only availability questions: nothing was added to the account.
        assertTrue(fake.calls.all { it == "POST https://api.torrin.app/api/availability" })
        assertNull(api(Fake(mapOf("POST https://api.torrin.app/api/availability" to """{"$hash":{"available":false}}"""))).prepare("torrin", source, movie))
    }

    @Test fun `a download started from the hold menu is left on the service`() {
        // Real-Debrid: added, its files chosen once it has read the torrent, and never removed.
        val rd = Fake(mapOf("POST https://api.real-debrid.com/rest/1.0/torrents/addMagnet" to """{"id":"ABC123"}""",
            "GET https://api.real-debrid.com/rest/1.0/torrents/info/ABC123" to """{"status":"waiting_files_selection"}"""))
        api(rd).keep("realdebrid", hash.uppercase())
        assertTrue(rd.calls.contains("POST https://api.real-debrid.com/rest/1.0/torrents/selectFiles/ABC123"))
        assertTrue(rd.calls.none { it.startsWith("DELETE") })
        // Torrin: one job.
        val torrin = Fake(mapOf("POST https://api.torrin.app/api/jobs" to """{"id":"j1","status":"downloading"}"""))
        api(torrin).keep("torrin", hash)
        assertEquals(listOf("POST https://api.torrin.app/api/jobs"), torrin.calls)
        // A refusal is told, with the service's own reason.
        val ad = Fake(mapOf("POST https://api.alldebrid.com/v4/magnet/upload" to """{"status":"success","data":{"magnets":[{"error":{"message":"Too many magnets"}}]}}"""))
        assertEquals("AllDebrid: Too many magnets", runCatching { api(ad).keep("alldebrid", hash) }.exceptionOrNull()?.message)
    }

    @Test fun `debrid-link is asked with the bare hash, and a refusal means not cached`() {
        var error = ApiException(422, "The torrent could not be added.", "notAddTorrent")
        val sent = mutableListOf<String>(); val fake = Fake(emptyMap())
        val transport = object : LinkTransport by fake {
            override fun json(method: String, url: String, headers: Map<String, String>, body: JSONObject): String { sent += body.getString("url"); throw error }
        }
        val client = LinkDebrids({ "key-12345678" }, { _, _ -> }, transport)
        assertNull(client.prepare("debridlink", source, movie))
        assertEquals(listOf(hash), sent)
        assertTrue(fake.calls.isEmpty())
        // Any other error is a real problem, not a miss.
        error = ApiException(429, "Too many requests.", "floodDetected")
        assertTrue(runCatching { client.prepare("debridlink", source, movie) }.exceptionOrNull() is ApiException)
    }

    @Test fun `every service has a name, a credential and a place in the priority list`() {
        LinkDebrids.IDS.forEach { id ->
            assertTrue(DebridServices.name(id).isNotBlank())
            assertEquals("$id.key", DebridServices.credential(id))
        }
        assertEquals(listOf("torbox", "offcloud") + LinkDebrids.IDS, DebridServices.parsePriority("torbox,offcloud", ""))
    }

    @Test fun `deepbrid plays a cached torrent from its followed link`() {
        val fake = Fake(mapOf(
            "POST https://www.deepbrid.com/api/v1/torrents/add" to """{"error":0,"id":"77"}""",
            "GET https://www.deepbrid.com/api/v1/torrents/info?id=77" to """{"error":0,"status":"downloaded","links":["https://www.deepbrid.com/dl/abc"]}""",
            "GET https://www.deepbrid.com/api/v1/torrents/info" to """{"0":{"id":"12"}}"""))
        val prepared = api(fake).prepare("deepbrid", source, movie)!!
        assertEquals(listOf("Movie.2024.1080p.mkv"), prepared.files.map { it.name })
        assertEquals("https://cdn.example/abc.mkv", api(fake).streamUrl(prepared, prepared.files.single()))
        // The key went to Deepbrid's own host only, and nothing was deleted.
        assertEquals(mapOf("Authorization" to "Bearer key-12345678"), fake.followed.single().second)
        assertTrue(fake.calls.none { it.startsWith("DELETE") })
    }

    @Test fun `deepbrid removes a torrent that is not cached`() {
        var clock = 0L
        val fake = Fake(mapOf(
            "POST https://www.deepbrid.com/api/v1/torrents/add" to """{"error":0,"id":"78"}""",
            "GET https://www.deepbrid.com/api/v1/torrents/info?id=78" to """{"error":0,"status":"downloading","progress":3}"""))
        val client = LinkDebrids({ "key-12345678" }, { _, _ -> }, fake, now = { clock }, pause = { clock += it * 1_000_000 })
        assertNull(client.prepare("deepbrid", source, movie))
        assertTrue("DELETE https://www.deepbrid.com/api/v1/torrents/delete/78" in fake.calls)
    }

    @Test fun `a private torrent goes to the Debrid-Link seedbox as its torrent file`() {
        val folder = kotlin.io.path.createTempDirectory("torrents").toFile()
        val before = TorrentFiles.dir
        try {
            TorrentFiles.dir = folder
            java.io.File(folder, "$hash.torrent").writeBytes("d4:infod4:name1:aee".toByteArray())
            val fake = Fake(mapOf("UPLOAD https://debrid-link.com/api/v2/seedbox/add" to """{"success":true,"value":{"id":"abc"}}"""))
            api(fake).debridLinkKeep(hash.uppercase())
            assertEquals(listOf(listOf<Any>("https://debrid-link.com/api/v2/seedbox/add", "file", "$hash.torrent", 19)), fake.uploads)
            // A refusal is said, not swallowed.
            val refused = Fake(mapOf("UPLOAD https://debrid-link.com/api/v2/seedbox/add" to """{"success":false,"error":"badToken"}"""))
            val error = runCatching { api(refused).debridLinkKeep(hash) }.exceptionOrNull()
            assertEquals("Debrid-Link: badToken", error?.message)
            // Without its file on the device there is nothing to send.
            assertTrue(runCatching { api(fake).debridLinkKeep("b".repeat(40)) }.isFailure)
        } finally { TorrentFiles.dir = before; folder.deleteRecursively() }
    }

    @Test fun `a private torrent is waited for on Debrid-Link and then plays`() {
        val folder = kotlin.io.path.createTempDirectory("torrents").toFile(); val before = TorrentFiles.dir
        try {
            TorrentFiles.dir = folder
            java.io.File(folder, "$hash.torrent").writeBytes("d4:infod4:name1:aee".toByteArray())
            fun list(percent: Int, link: String) = """{"success":true,"value":[{"id":"other","downloadPercent":100,"files":[{"name":"Wrong.mkv","size":9,"downloadUrl":"https://dl.example/wrong"}]},
                {"id":"mine","downloadPercent":$percent,"files":[{"name":"Movie.mkv","size":9000000000,"downloadPercent":$percent,"downloadUrl":"$link"}]}]}"""
            var at = 0
            val steps = listOf(list(0, ""), list(40, ""), list(100, "https://dl.example/movie"))
            val fake = object : LinkTransport by Fake(mapOf("UPLOAD https://debrid-link.com/api/v2/seedbox/add" to """{"success":true,"value":{"id":"mine"}}""")) {
                override fun get(url: String, headers: Map<String, String>) = steps[at++]
            }
            var clock = 0L; val shown = mutableListOf<Int>()
            val client = LinkDebrids({ "key-12345678" }, { _, _ -> }, fake, now = { clock }, pause = { clock += it * 1_000_000 })
            val ready = client.downloadOnDebridLink(source, movie) { _, percent -> if (shown.lastOrNull() != percent) shown += percent }
            assertEquals(listOf("https://dl.example/movie"), ready.files.map { it.link })
            assertEquals(listOf(-1, 0, 40), shown)
        } finally { TorrentFiles.dir = before; folder.deleteRecursively() }
    }

    @Test fun `a download already in the Debrid-Link seedbox is never removed by a check`() {
        // Adding it again resets "created" to now, as the real service does.
        val now = System.currentTimeMillis() / 1000
        val fake = Fake(mapOf("POST https://debrid-link.com/api/v2/seedbox/add" to """{"success":true,"value":{"id":"theirs","created":$now,"downloadPercent":35,"files":[]}}"""))
        assertNull(api(fake).prepare("debridlink", source, movie))
        assertTrue(fake.calls.none { it.startsWith("DELETE") })
    }
}
