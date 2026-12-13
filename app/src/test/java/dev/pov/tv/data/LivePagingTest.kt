package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LivePagingTest {

    private fun channel(id: String) = LiveChannel(id, "tv", "Channel $id", "")

    @Test fun `a failed page asks again instead of ending the list`() {
        val seen = mutableSetOf("1", "2")
        val failed = LivePaging.nextPage(Result.failure(IOException("add-on down")), seen, emptySet())
        assertTrue(failed === ChannelPage.Failed)
        assertEquals(setOf("1", "2"), seen)
        val retried = LivePaging.nextPage(Result.success(listOf(channel("3"))), seen, emptySet())
        assertTrue(retried is ChannelPage.Page)
        assertEquals(listOf("3"), (retried as ChannelPage.Page).channels.map { it.id })
    }

    @Test fun `an empty answered page ends the list`() {
        assertTrue(LivePaging.nextPage(Result.success(emptyList()), mutableSetOf(), emptySet()) === ChannelPage.Exhausted)
    }

    @Test fun `duplicates and hidden channels are dropped from a page`() {
        val seen = mutableSetOf("1")
        val page = LivePaging.nextPage(Result.success(listOf(channel("1"), channel("2"), channel("3"))), seen, setOf("3"))
        assertTrue(page is ChannelPage.Page)
        assertEquals(listOf("2"), (page as ChannelPage.Page).channels.map { it.id })
        assertEquals(setOf("1", "2", "3"), seen)
    }

    @Test fun `a page with nothing new ends the list`() {
        val page = LivePaging.nextPage(Result.success(listOf(channel("1"))), mutableSetOf("1"), emptySet())
        assertTrue(page === ChannelPage.Exhausted)
    }

    @Test fun `the page after a failed request loads on retry`() {
        var down = true
        val content = AddonContent(fetch = { url ->
            if (down && url.contains("skip=100")) throw IOException("fixture down")
            JSONObject("""{"metas":[{"id":"c101","name":"Channel 101"}]}""")
        })
        val addon = CatalogAddon("x1", "Loopback", "https://x.example/u/p", listOf(AddonCatalog("tv", "live", "Live")))
        val seen = (1..100).map { "c$it" }.toMutableSet()
        val first = LivePaging.nextPage(runCatching { content.channels(addon, addon.catalogs[0], skip = 100) }, seen, emptySet())
        assertTrue(first === ChannelPage.Failed)
        down = false
        val second = LivePaging.nextPage(runCatching { content.channels(addon, addon.catalogs[0], skip = 100) }, seen, emptySet())
        assertTrue(second is ChannelPage.Page)
        assertEquals(listOf("c101"), (second as ChannelPage.Page).channels.map { it.id })
    }
}
