package dev.pov.tv

import dev.pov.tv.data.AiRows
import dev.pov.tv.data.ListSort
import dev.pov.tv.data.MediaItemData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AiRowsTest {
    private val files = mutableMapOf<String, String>()
    private val saved get() = files[AiRows.FILE]
    private val rows = AiRows({ files[it] }, { file, json -> files[file] = json })
    private fun film(id: Int, year: Int = 2000, title: String = "Film $id", rating: String = "") = MediaItemData("tt$id", "movie", title, year.toString(), rating = rating)
    private fun ids(row: String) = AiRows({ files[it] }, { _, _ -> }).row(row)!!.items.map { it.imdbId.removePrefix("tt").toInt() }

    @Test fun aNewRowIsNewestFirstAndSurvivesARestart() {
        val row = rows.add(" Heists ", "90s heist films", "movie", listOf(film(1, 1995), film(2, 2001), film(3, 1998), film(1, 1995)))!!
        assertEquals(listOf(2, 3, 1), ids(row.id))
        val again = AiRows({ files[it] }, { _, _ -> }).row(row.id)!!
        assertEquals(listOf("Heists", "90s heist films", "movie"), listOf(again.name, again.query, again.filter))
    }

    @Test fun everyOrder() {
        val id = rows.add("Row", "q", "all", listOf(film(1, 1995, "The Zoo", "7.1"), film(2, 2001, "Anna"), film(3, 1998, "Heat", "8.3")))!!.id
        assertEquals(1, rows.extend(id, listOf(film(4, 1990, "Boat"), film(2))))
        fun by(sort: ListSort): List<Int> { rows.sort(id, sort); return ids(id) }
        assertEquals(listOf(1, 2, 3, 4), by(ListSort.DEFAULT))
        assertEquals(listOf(2, 3, 1, 4), by(ListSort.NEWEST))
        assertEquals(listOf(4, 1, 3, 2), by(ListSort.OLDEST))
        assertEquals(listOf(4, 1, 2, 3), by(ListSort.ADDED))
        assertEquals(listOf(2, 4, 3, 1), by(ListSort.TITLE))
        assertEquals(listOf(3, 1, 2, 4), by(ListSort.RATING))
        rows.rated(id, mapOf("movie:tt4" to "9.0"))
        assertEquals(listOf(4, 3, 1, 2), ids(id))
    }

    @Test fun refreshWithNothingFoundKeepsTheTitles() {
        val id = rows.add("Row", "q", "all", listOf(film(1), film(2)))!!.id
        assertFalse(rows.replace(id, emptyList()))
        assertEquals(2, ids(id).size)
        assertTrue(rows.replace(id, listOf(film(9))))
        assertEquals(listOf(9), ids(id))
        rows.remove(id, film(9)); assertTrue(ids(id).isEmpty())
        rows.delete(id); assertNull(rows.row(id))
    }

    @Test fun limitsHoldForARowAndForAllOfThem() {
        var next = 1
        fun many(count: Int) = List(count) { film(next++) }
        val first = rows.add("Row", "q", "all", many(250), now = 1)!!
        assertEquals(200, first.entries.size)
        assertEquals(0, rows.extend(first.id, many(5)))
        repeat(4) { rows.add("Row", "q", "all", many(200), now = 2L + it) }
        assertNull(rows.add("Row", "q", "all", many(5), now = 9))
        assertTrue(rows.replace(first.id, many(200)))
        assertEquals(1000, rows.rows().sumOf { it.entries.size })
    }

    @Test fun fullRowsLeaveRoomInTheBackup() {
        val random = java.util.Random(7)
        fun hash() = (1..27).map { "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ0123456789"[random.nextInt(58)] }.joinToString("")
        repeat(5) { row -> rows.add("Row $row", "q", "all", List(200) { MediaItemData("tt${random.nextInt(30_000_000)}", "movie", hash().take(18), "${1950 + random.nextInt(75)}",
            "https://image.tmdb.org/t/p/w500/${hash()}.jpg", "https://image.tmdb.org/t/p/w1280/${hash()}.jpg", rating = "7.${random.nextInt(10)}") }, now = row.toLong()) }
        val packed = java.io.ByteArrayOutputStream().also { out -> java.util.zip.DeflaterOutputStream(out, java.util.zip.Deflater(9)).use { it.write(saved!!.toByteArray()) } }.size()
        assertTrue("${packed / 1024} KB", packed * 4 / 3 < 160 * 1024)
    }

    @Test fun brokenSavedRowsAreIgnored() {
        assertTrue(AiRows.decode("not json").isEmpty())
        assertTrue(AiRows.decode("""[{"id":"mdblist:1"},{"name":"x"}]""").isEmpty())
    }

    @Test fun homeReadsOnlyItsOwnSmallFile() {
        val id = rows.add("Row", "q", "all", List(200) { film(it + 1, 1800 + it) })!!.id
        val asked = mutableListOf<String>()
        val home = AiRows({ asked += it; files[it] }, { _, _ -> })
        assertEquals((200 downTo 181).toList(), home.home().single().entries.map { it.item.imdbId.removePrefix("tt").toInt() })
        val before = home.revision
        assertEquals(setOf(AiRows.HOME_FILE), asked.toSet())
        assertTrue("${files[AiRows.HOME_FILE]!!.length}", files[AiRows.HOME_FILE]!!.length < saved!!.length / 5)
        rows.sort(id, ListSort.OLDEST)
        assertFalse(before == home.revision)
        assertEquals("tt1", home.home().single().entries.first().item.imdbId)
    }

    @Test fun savedHomeTakesTheRowsAsTheyAreNow() {
        fun shelf(id: String, vararg films: Int) = dev.pov.tv.data.CatalogApi.HomeShelf(id, "mixed", films.map { film(it) }, id = id)
        val saved = listOf(shelf("top"), shelf("ai:1", 1), shelf("popular", 5), shelf("ai:gone", 9), shelf("liked:1"))
        val now = dev.pov.tv.data.AiRows.placed(saved, listOf(shelf("ai:1", 2, 3), shelf("ai:new", 4))) { it.id.startsWith("liked") }
        assertEquals(listOf("top", "ai:1", "popular", "ai:new", "liked:1"), now.map { it.id })
        assertEquals(2, now[1].items.size)
    }
}
