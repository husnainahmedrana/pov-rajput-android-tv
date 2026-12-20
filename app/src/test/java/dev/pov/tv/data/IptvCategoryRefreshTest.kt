package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IptvCategoryRefreshTest {
    @get:Rule val folder = TemporaryFolder()

    private val account = IptvAccount("acc1", "Guide 30", IptvAccount.M3U, "https://lists.example/guide30.m3u")

    private fun playlist(group: String) = """
        #EXTM3U
        #EXTINF:-1 group-title="$group",Channel One
        https://a.example/1.m3u8
        #EXTINF:-1 group-title="$group",Channel Two
        https://a.example/2.m3u8
    """.trimIndent()

    /** Saved add-ons over a plain map, counting writes. */
    private class FakeStore {
        val values = mutableMapOf<String, String>()
        var puts = 0
        val addons = CatalogAddons({ values[it] ?: "" }, { key, value -> values[key] = value; puts++ })
        fun savedGenres() = addons.load().single().catalogs.first { it.id == Iptv.LIVE_CATALOG }.genres
    }

    private fun savedSource(store: FakeStore, genres: List<String>) = store.addons.save(listOf(
        CatalogAddon(account.id, account.name, account.address, listOf(
            AddonCatalog(CatalogAddons.LIVE, Iptv.LIVE_CATALOG, account.name, genres = genres),
            AddonCatalog("movie", "m1", "Films")))))

    @Test fun `a background playlist refresh moves the saved categories to the renamed group`() {
        val store = FakeStore()
        savedSource(store, listOf("Third"))
        val body = AtomicReference(playlist("Third"))
        // Held shut while the stale copy is served, so the background download cannot win that read.
        val gate = AtomicReference<CountDownLatch?>(null)
        fun iptv() = Iptv({ listOf(account) }, folder.root, open = { _, _ ->
            gate.get()?.await(10, TimeUnit.SECONDS)
            body.get().byteInputStream()
        }, onGroups = { acc, groups -> store.addons.refreshLiveGenres(acc.id, Iptv.LIVE_CATALOG, groups) })

        assertEquals(listOf("Third"), iptv().channels(account).map { it.group }.distinct())
        assertEquals(listOf("Third"), store.savedGenres())

        // The playlist renames its group and the kept channel file ages past its freshness span.
        body.set(playlist("Renamed"))
        check(File(folder.root, "acc1-channels.v2.json")
            .setLastModified(System.currentTimeMillis() - Iptv.CHANNELS_KEEP_MS - 60_000))
        gate.set(CountDownLatch(1))
        val relaunched = iptv()
        // The stale copy is served at once, as before; the fresh download runs in the background.
        assertEquals(listOf("Third"), relaunched.channels(account).map { it.group }.distinct())
        assertEquals(listOf("Third"), store.savedGenres())
        gate.get()!!.countDown()
        val until = System.currentTimeMillis() + 10_000
        while (store.savedGenres() != listOf("Renamed") && System.currentTimeMillis() < until) Thread.sleep(20)
        assertEquals(listOf("Renamed"), store.savedGenres())

        // Memory moved with the download too, so this process and a relaunch read the same list.
        assertEquals(listOf("Renamed"), relaunched.channels(account).map { it.group }.distinct())
        fun metas(genre: String) = relaunched.handle("https://iptv.nabrio.invalid/acc1/catalog/tv/live/genre=$genre.json")!!
            .getJSONArray("metas").length()
        assertEquals(2, metas("Renamed"))
        assertEquals(0, metas("Third"))
    }

    @Test fun `refreshLiveGenres saves a changed live catalog once and leaves the rest alone`() {
        val store = FakeStore()
        savedSource(store, listOf("Third"))
        assertEquals(1, store.puts)
        assertFalse(store.addons.refreshLiveGenres("other", Iptv.LIVE_CATALOG, listOf("Renamed")))
        assertFalse(store.addons.refreshLiveGenres(account.id, Iptv.LIVE_CATALOG, listOf("Third")))
        assertEquals(1, store.puts)
        assertTrue(store.addons.refreshLiveGenres(account.id, Iptv.LIVE_CATALOG, listOf("Renamed")))
        assertEquals(2, store.puts)
        assertEquals(listOf("Renamed"), store.savedGenres())
        val films = store.addons.load().single().catalogs.first { it.id == "m1" }
        assertEquals("Films", films.name)
        assertEquals(emptyList<String>(), films.genres)
    }
}
