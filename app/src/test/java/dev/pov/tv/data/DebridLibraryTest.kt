package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class DebridLibraryTest {
    private val asked = ArrayList<String>()
    private fun library(vararg answers: Pair<String, String>): DebridLibrary {
        fun answer(url: String): String { asked += url; return answers.firstOrNull { it.first in url }?.second ?: error("Unexpected request: $url") }
        return DebridLibrary(LinkDebrids({ "synthetic-key" }, { _, _ -> }, object : LinkTransport {
            override fun get(url: String, headers: Map<String, String>): String { assertEquals("Bearer synthetic-key", headers["Authorization"]); return answer(url) }
            override fun delete(url: String, headers: Map<String, String>) = error("A library never deletes")
            override fun form(method: String, url: String, headers: Map<String, String>, fields: List<Pair<String, String>>) = answer(url)
            override fun json(method: String, url: String, headers: Map<String, String>, body: JSONObject) = answer(url)
        }))
    }

    @Test fun realDebrid() {
        val library = library("/torrents?limit=100&page=1" to """[{"id":"AB1","filename":"Dune","status":"downloaded","progress":100},{"id":"AB2","filename":"Lee","status":"downloading","progress":43}]""",
            "/torrents/info/AB1" to """{"files":[{"id":2,"path":"/Dune/Dune.mkv","bytes":9,"selected":1},{"id":1,"path":"/Dune/a.txt","bytes":1,"selected":0}],"links":["https://real-debrid.com/d/X"]}""",
            "/unrestrict/link" to """{"download":"https://x.download.real-debrid.com/Dune.mkv"}""", "/downloads?limit=100&page=1" to "")
        val torrents = library.torrents("realdebrid")
        assertEquals(listOf(true, false), torrents.items.map { it.ready }); assertEquals(43, torrents.items[1].percent); assertNull(torrents.next)
        val file = library.files("realdebrid", torrents.items[0]).single()
        assertEquals("Dune.mkv", file.name)
        assertEquals("https://x.download.real-debrid.com/Dune.mkv", library.url("realdebrid", file))
        assertEquals("an empty list is no answer at all", 0, library.links("realdebrid").items.size)
        // One already unlocked is not unlocked again.
        val before = asked.size
        assertEquals("https://x/y.mkv", library.url("realdebrid", DebridFile(1, "y.mkv", 1, "https://x/y.mkv"), unlocked = true)); assertEquals(before, asked.size)
    }

    @Test fun debridLink() {
        val library = library("/seedbox/list?ids=z1" to """{"success":true,"value":[{"id":"z1","files":[{"name":"E1.mkv","size":5,"downloadUrl":"https://dl/e1.mkv"}]}]}""",
            "/seedbox/list?page=0" to """{"success":true,"value":[{"id":"t1","name":"Old","created":1,"downloadPercent":100,"files":[{"name":"Old.mkv","size":5,"downloadUrl":"https://dl/old.mkv"}]},
                {"id":"z1","name":"Pack","created":2,"downloadPercent":100,"isZip":true,"files":[{"name":"Pack.zip","size":5,"downloadUrl":"https://dl/pack.zip"}]}],"pagination":{"page":0,"pages":2,"next":1}}""",
            "/downloader/list?page=1" to """{"success":true,"value":[{"id":"l1","name":"Lee.mkv","created":3,"size":7,"downloadUrl":"https://dl/lee.mkv"},{"id":"l2","name":"Gone.mkv","expired":true,"downloadUrl":"https://dl/gone.mkv"}],"pagination":{"page":1,"pages":2}}""")
        val torrents = library.torrents("debridlink")
        assertEquals("newest first", listOf("Pack", "Old"), torrents.items.map { it.name }); assertEquals("1", torrents.next)
        assertEquals(listOf("E1.mkv"), library.files("debridlink", torrents.items[0]).map { it.name })
        assertEquals("https://dl/old.mkv", library.url("debridlink", library.files("debridlink", torrents.items[1]).single()))
        val links = library.links("debridlink", "1")
        assertEquals(listOf("Lee.mkv"), links.items.map { it.name }); assertNull(links.next)
    }

    @Test fun allDebridDeepbridAndTorrin() {
        val library = library("/v4.1/magnet/status" to """{"status":"success","data":{"magnets":[{"id":5,"filename":"Dune","statusCode":4,"size":10,"downloaded":10,"uploadDate":9},{"id":6,"filename":"Bad","statusCode":7},{"id":7,"filename":"Lee","statusCode":1,"size":10,"downloaded":4,"uploadDate":10}]}}""",
            "/v4/magnet/files" to """{"status":"success","data":{"magnets":[{"id":"5","files":[{"n":"Dune","e":[{"n":"Dune.mkv","s":10,"l":"https://alldebrid.com/f/a"}]}]}]}}""",
            "/v4/user/links" to """{"status":"success","data":{"links":[{"link":"https://h/a","filename":"A.mkv","size":1,"date":1}]}}""",
            "/v4/user/history" to """{"status":"success","data":{"links":[{"link":"https://h/b","filename":"B.mkv","size":1,"date":2},{"link":"https://h/a","filename":"A.mkv","size":1,"date":1}]}}""",
            "/v4/link/unlock" to """{"status":"success","data":{"link":"https://cdn/a.mkv"}}""",
            "/api/v1/torrents/info" to """{"error":1,"message":"No data"}""", "/api/v1/downloads" to """{"success":true,"data":[{"id":1,"filename":"C.mkv","size":2,"download":"https://c/c.mkv"}]}""",
            "/api/jobs/j1/sign" to """{"job_id":"j1","streams":[{"file_name":"T.mkv","size":3,"signed_url":"https://t/t.mkv"}]}""",
            "/api/jobs?limit=100" to """[{"id":"j1","name":"T","source":"torrent","status":"seeding"},{"id":"j2","name":"N","source":"usenet","status":"complete"},{"id":"j3","name":"F","source":"torrent","status":"failed"}]""")
        val magnets = library.torrents("alldebrid").items
        assertEquals(listOf("Lee" to 40, "Dune" to 100), magnets.map { it.name to it.percent }); assertFalse(magnets[0].ready)
        assertEquals("https://cdn/a.mkv", library.url("alldebrid", library.files("alldebrid", magnets[1]).single()))
        assertEquals(listOf("B.mkv", "A.mkv"), library.links("alldebrid").items.map { it.name })
        assertEquals(0, library.torrents("deepbrid").items.size)
        assertEquals(listOf("C.mkv"), library.links("deepbrid").items.map { it.name })
        assertEquals(listOf("T"), library.torrents("torrin").items.map { it.name }); assertEquals(listOf("N"), library.others().items.map { it.name })
        assertEquals("https://t/t.mkv", library.url("torrin", library.files("torrin", library.torrents("torrin").items[0]).single()))
    }
}
