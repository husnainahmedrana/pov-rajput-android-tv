package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CatalogAddonsLoadTest {
    private fun addons(): Pair<MutableMap<String, String>, CatalogAddons> {
        val saved = mutableMapOf<String, String>()
        return saved to CatalogAddons({ saved[it] ?: "" }, { key, value -> saved[key] = value })
    }

    private fun good(id: String) =
        """{"id":"$id","name":"Addon $id","address":"https://$id.example","catalogs":[{"type":"movie","id":"top","name":"Top · Movies","extra":""}]}"""

    /** A copy of [good] with its name missing: the entry the bug report appends to the stored list. */
    private fun nameless(id: String) =
        """{"id":"$id","address":"https://$id.example","catalogs":[{"type":"movie","id":"top","name":"Top · Movies","extra":""}]}"""

    @Test fun `one unreadable entry does not hide the saved add-ons`() {
        val (saved, addons) = addons()
        saved[CatalogAddons.KEY] = "[" + listOf(good("a1"), good("a2"), good("a3"), good("a4"), nameless("a1")).joinToString(",") + "]"
        val loaded = addons.load()
        assertEquals(listOf("a1", "a2", "a3", "a4"), loaded.map { it.id })
        assertEquals(listOf("Addon a1", "Addon a2", "Addon a3", "Addon a4"), loaded.map { it.name })
        assertTrue(loaded.all { it.catalogs == listOf(AddonCatalog("movie", "top", "Top · Movies")) })
    }

    @Test fun `saving after a bad entry keeps the readable add-ons`() {
        val (saved, addons) = addons()
        saved[CatalogAddons.KEY] = "[" + listOf(good("a1"), good("a2"), nameless("a2"), good("a3")).joinToString(",") + "]"
        // The add-a-new-add-on flow: load, append the new entry, save everything back.
        val fresh = CatalogAddon("new", "New", "https://new.example", listOf(AddonCatalog("movie", "top", "Top · Movies")))
        addons.save(addons.load() + fresh)
        assertEquals(listOf("a1", "a2", "a3", "new"), addons.load().map { it.id })
    }

    @Test fun `a malformed catalog loses only that catalog`() {
        val (saved, addons) = addons()
        val broken = """{"id":"a1","name":"Addon a1","address":"https://a1.example","catalogs":[
            {"type":"movie","id":"top","name":"Top · Movies","extra":""},
            {"type":"series","id":"show"},
            {"type":"tv","id":"live","name":"Live","extra":"","genres":["News"],"needsGenre":true}]}"""
        saved[CatalogAddons.KEY] = "[$broken,${good("a2")}]"
        val loaded = addons.load()
        assertEquals(listOf("a1", "a2"), loaded.map { it.id })
        assertEquals(listOf(AddonCatalog("movie", "top", "Top · Movies"),
            AddonCatalog("tv", "live", "Live", genres = listOf("News"), needsGenre = true)), loaded[0].catalogs)
    }

    @Test fun `entries that are not objects are skipped`() {
        val (saved, addons) = addons()
        saved[CatalogAddons.KEY] = """[${good("a1")},"junk",42,null,${good("a2")}]"""
        assertEquals(listOf("a1", "a2"), addons.load().map { it.id })
    }

    @Test fun `an entry without a catalogs list is kept with none`() {
        val (saved, addons) = addons()
        saved[CatalogAddons.KEY] = """[{"id":"a1","name":"Addon a1","address":"https://a1.example"}]"""
        assertEquals(listOf(CatalogAddon("a1", "Addon a1", "https://a1.example", emptyList())), addons.load())
    }

    @Test fun `an unreadable stored value loads as empty`() {
        val (saved, addons) = addons()
        saved[CatalogAddons.KEY] = "not json"
        assertEquals(emptyList<CatalogAddon>(), addons.load())
        saved[CatalogAddons.KEY] = ""
        assertEquals(emptyList<CatalogAddon>(), addons.load())
    }
}
