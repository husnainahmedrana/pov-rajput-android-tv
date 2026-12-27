package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ListSortTest {
    @Test fun eachServiceGetsItsOwnNamesForNewestFirst() {
        assertEquals("&sort=released&order=asc&unified=true", ListSort.NEWEST.mdbQuery)
        assertEquals("&sort_by=released&sort_how=desc", ListSort.NEWEST.traktQuery)
        assertEquals("&sort_by=release_date&sort_dir=desc", ListSort.NEWEST.weTrakrQuery)
        assertEquals("", ListSort.DEFAULT.mdbQuery + ListSort.DEFAULT.traktQuery + ListSort.DEFAULT.weTrakrQuery)
    }

    @Test fun pastedLinksKeepTheirOrder() {
        val mdb = "https://mdblist.com/lists/givemeworld/indian-movies-imdb-trending"
        assertEquals(ListSort.NEWEST, ListSort.fromMdbLink("$mdb?sort=released&sortorder=asc"))
        assertEquals(ListSort.OLDEST, ListSort.fromMdbLink("$mdb?sort=released&sortorder=desc"))
        assertNull(ListSort.fromMdbLink(mdb)); assertNull(ListSort.fromMdbLink("$mdb?sort=&sortorder="))
        assertEquals(ListSort.NEWEST, ListSort.fromTraktLink("https://trakt.tv/users/a/lists/b?sort=released,desc"))
        assertEquals(ListSort.OLDEST, ListSort.fromTraktLink("https://app.trakt.tv/users/a/lists/b?sort_by=released&sort_how=asc"))
        assertEquals(ListSort.NEWEST, ListSort.fromWeTrakrLink("https://wetrakr.com/lists/24200?sort_by=release_date&sort_dir=desc"))
    }

    @Test fun listLinksNameTheServiceAndList() {
        assertEquals(ListLink("trakt", "/users/donxy/lists/marvel-cinematic-universe", ListSort.NEWEST),
            ListLink.parse(" https://trakt.tv/users/donxy/lists/marvel-cinematic-universe?sort=released,desc "))
        assertEquals("/lists/2142753", ListLink.parse("trakt.tv/lists/2142753")?.path)
        assertEquals("/lists/imdb-top-rated-movies", ListLink.parse("https://trakt.tv/lists/official/imdb-top-rated-movies")?.path)
        assertEquals(ListLink("wetrakr", "/lists/24200", null), ListLink.parse("https://wetrakr.com/lists/24200"))
        listOf("", "https://trakt.tv/users/a", "https://wetrakr.com/lists/liked", "https://trakt.tv/lists/..", "https://nottrakt.tv/lists/5").forEach { assertNull(it, ListLink.parse(it)) }
    }

    @Test fun savedOrdersRoundTripWithoutTheDefault() {
        val saved = ListSort.save(mapOf("mdblist:7" to ListSort.NEWEST, "liked:trakt:9" to ListSort.DEFAULT))
        assertEquals(mapOf("mdblist:7" to ListSort.NEWEST), ListSort.load(saved))
        assertEquals(emptyMap<String, ListSort>(), ListSort.load("broken"))
        assertEquals(true, BackupSnapshot.isSetting(ListSort.KEY))
    }

    @Test fun aReReleasedFilmGoesToItsOwnYear() {
        fun film(title: String, year: String) = MediaItemData("tt0000001", "movie", title, year)
        val answer = listOf(film("Re-release", "1997"), film("A", "2021"), film("B", "2021"), film("No year", ""), film("C", "2018"))
        assertEquals(listOf("A", "B", "C", "Re-release", "No year"), ListSort.NEWEST.byYear(answer).map { it.title })
        assertEquals(listOf("Re-release", "C", "A", "B", "No year"), ListSort.OLDEST.byYear(answer).map { it.title })
        assertEquals(answer, ListSort.RATING.byYear(answer))
    }

    @Test fun removingOneRowLeavesLongerIdsAlone() {
        val store = HashMap<String, String?>()
        val rows = HomeRows({ store[it] }, { key, value -> store[key] = value })
        rows.setOrder(listOf("mdblist:7", "mdblist:70")); rows.setVisible("mdblist:70", false)
        rows.forgetRow("mdblist:7")
        assertEquals(listOf("mdblist:70"), rows.order); assertEquals(setOf("mdblist:70"), rows.hidden)
    }

    @Test fun aListRowIsKeptPerOrderAndAskedForAgainAfterHours() {
        val folder = java.nio.file.Files.createTempDirectory("rows").toFile(); var time = 1L
        val cache = ListRowCache(folder) { time }
        val items = listOf(MediaItemData("tt0000001", "movie", "One", "2026"))
        assertNull(cache.load("liked:trakt:1", ListSort.NEWEST))
        cache.save("liked:trakt:1", ListSort.NEWEST, items)
        assertEquals("One", cache.load("liked:trakt:1", ListSort.NEWEST)!!.items.single().title)
        assertEquals(true, cache.load("liked:trakt:1", ListSort.NEWEST)!!.fresh)
        assertNull("another order is asked for", cache.load("liked:trakt:1", ListSort.OLDEST))
        time += ListRowCache.FRESH_MS
        assertEquals(false, cache.load("liked:trakt:1", ListSort.NEWEST)!!.fresh)
        cache.delete("liked:trakt:1"); assertNull(cache.load("liked:trakt:1", ListSort.NEWEST))
        folder.deleteRecursively()
    }
}
