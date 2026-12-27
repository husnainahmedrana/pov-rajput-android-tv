package dev.pov.tv.data

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class MdbListListsTest {
    @Test fun itemsMergeMoviesAndShowsInListOrder() {
        val answer = """{"movies":[{"rank":2,"title":"Beetlejuice Beetlejuice","imdb_id":"tt2049403","mediatype":"movie","release_year":2024,"poster":"https://image.tmdb.org/a.jpg"},
            {"rank":4,"title":"No id","imdb_id":"","mediatype":"movie"}],
            "shows":[{"rank":1,"title":"English Teacher","imdb_id":"tt20782190","mediatype":"show","release_year":2024},
            {"rank":3,"title":"From ids","ids":{"imdb":"tt1234567"},"mediatype":"show"}]}"""
        val items = MdbListLists.parseItems(answer)
        assertEquals(listOf("tt20782190", "tt2049403", "tt1234567"), items.map { it.imdbId })
        assertEquals(listOf("series", "movie", "series"), items.map { it.type })
        assertEquals("2024", items[0].year)
        assertEquals("https://image.tmdb.org/a.jpg", items[1].poster)
        assertEquals("", items[0].poster)
    }

    @Test fun unifiedArrayIsRead() {
        val items = MdbListLists.parseItems("""[{"rank":1,"title":"A","imdb_id":"tt0111161","mediatype":"movie"}]""")
        assertEquals("tt0111161", items.single().imdbId)
    }

    @Test fun aSortedListKeepsTheAnsweredOrderAndItsOwnCache() {
        val store = HashMap<String, String>(); val urls = ArrayList<String>()
        val cache = object : QueuedUpCatalog.Cache {
            override fun get(key: String) = store[key]
            override fun put(key: String, value: String) { store[key] = value }
        }
        val api = MdbListLists({ "key" }, { url -> urls += url
            """[{"rank":9,"title":"New","imdb_id":"tt0000009","mediatype":"movie"},{"rank":1,"title":"Old","imdb_id":"tt0000001","mediatype":"show"}]""" }, cache) { 0L }
        assertEquals(listOf("New", "Old"), api.items(5, sort = ListSort.NEWEST).map { it.title })
        assertEquals(listOf("New", "Old"), api.items(5, sort = ListSort.NEWEST).map { it.title })
        assertEquals(listOf("Old", "New"), api.items(5).map { it.title })
        assertEquals(2, urls.size)
        assertEquals(true, "sort=released&order=asc&unified=true" in urls[0]); assertEquals(false, "sort=" in urls[1])
    }

    @Test fun linksBecomeApiPaths() {
        assertEquals("garycrawfordgc/latest-tv-shows", MdbListLists.linkPath("https://mdblist.com/lists/garycrawfordgc/latest-tv-shows/"))
        assertEquals("user/list", MdbListLists.linkPath("mdblist.com/lists/user/list?sort=rank"))
        assertEquals("user/list", MdbListLists.linkPath("user/list"))
        assertEquals("12345", MdbListLists.linkPath(" 12345 "))
        assertNull(MdbListLists.linkPath("https://mdblist.com/"))
        assertNull(MdbListLists.linkPath("a/b/c"))
    }

    @Test fun savedListsRoundTripAndRowIds() {
        val lists = listOf(MdbList(7, "Seven", "me", 10), MdbList(9, "Nine"))
        val loaded = MdbListLists.load(MdbListLists.save(lists + MdbList(7, "Dup")))
        assertEquals(lists, loaded)
        assertEquals(7L, MdbListLists.listId(MdbListLists.rowId(lists[0])))
        assertNull(MdbListLists.listId("addon:7"))
        assertEquals(2, MdbListLists.parseLists(JSONArray("""[{"id":1,"name":"A","user_name":"u"},{"id":2,"name":"B"},{"id":0,"name":"bad"}]""")).size)
    }

    @Test fun firstPageIsCachedAndStaleCopyCoversFailure() {
        val store = HashMap<String, String>()
        val cache = object : QueuedUpCatalog.Cache {
            override fun get(key: String) = store[key]
            override fun put(key: String, value: String) { store[key] = value }
        }
        var calls = 0; var fail = false; var time = 0L
        val api = MdbListLists({ "key" }, { url ->
            calls++; if (fail) throw java.io.IOException("down")
            check("apikey=key" in url && "/lists/5/items" in url)
            """{"movies":[{"rank":1,"title":"A","imdb_id":"tt0111161","mediatype":"movie"}]}"""
        }, cache) { time }
        assertEquals(1, api.items(5).size); assertEquals(1, api.items(5).size); assertEquals(1, calls)
        time += 7 * 60 * 60 * 1000L; fail = true
        assertEquals(1, api.items(5).size); assertEquals(2, calls)
    }
}
