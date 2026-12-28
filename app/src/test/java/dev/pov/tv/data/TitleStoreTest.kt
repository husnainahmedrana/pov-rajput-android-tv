package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TitleStoreTest {
    @Test fun aTitleComesBackAsItWasAndGoesAfterAWeek() {
        val folder = java.nio.file.Files.createTempDirectory("titles").toFile(); var time = 5_000_000_000L
        val store = TitleStore(folder) { time }
        val cast = listOf(TmdbCatalog.CastMember(7, "Zendaya", "Chani", "https://image/z.jpg"))
        val extra = TmdbCatalog.DetailExtras(emptyList(), emptyList(), 99, true, listOf("Budget" to "$190M"), listOf(TmdbCatalog.CastMember(8, "Denis", "Director", "", true)),
            listOf("Max" to "https://image/m.png"), 726871, "Dune Collection")
        val series = TmdbCatalog.MovieCollection("Dune Collection", listOf(MediaItemData("tt1160419", "movie", "Dune", "2021", genres = listOf("Drama"))), mapOf("tt1160419" to "2021-09-15"))
        store.save("cast", "movie:tt1", TitleStore.cast(cast)); store.save("page", "movie:tt1", TitleStore.extras(extra)); store.save("series", "tmdb:726871", TitleStore.collection(series))
        val again = TitleStore(folder) { time }
        assertEquals(cast, TitleStore.cast(again.load("cast", "movie:tt1")!!.json))
        assertEquals(extra, TitleStore.extras(again.load("page", "movie:tt1")!!.json))
        assertEquals(series, TitleStore.collection(again.load("series", "tmdb:726871")!!.json))
        assertEquals(true, again.load("cast", "movie:tt1")!!.fresh)
        time += 2 * TitleStore.FRESH_MS
        assertEquals("shown, and renewed behind it", false, again.load("cast", "movie:tt1")!!.fresh)
        time += TitleStore.KEEP_MS
        assertNull(again.load("cast", "movie:tt1")); assertNull(again.load("cast", "movie:tt2"))
        repeat(TitleStore.MAX_FILES + 5) { store.save("cast", "movie:n$it", TitleStore.cast(cast)) }
        assertEquals(TitleStore.MAX_FILES, folder.listFiles()!!.size)
        folder.deleteRecursively()
    }
}
