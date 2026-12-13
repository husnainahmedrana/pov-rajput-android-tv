package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AddonContentTest {

    @Test fun `live catalogs keep their categories and drop the type tag from their names`() {
        val manifest = JSONObject("""{"catalogs":[
            {"type":"tv","id":"jio","name":"Jio Tv + (tv)","extra":[{"name":"genre","options":["News","Sports"]},{"name":"search"},{"name":"skip"}]},
            {"type":"tv","id":"events","name":"⚡ Live Events","extra":[{"name":"genre","isRequired":true,"options":["🏏 Cricket"]}]},
            {"type":"tv","id":"broken","name":"Needs a category, lists none","extraRequired":["genre"]},
            {"type":"other","id":"netflix","name":"Netflix (other)","extra":[{"name":"genre"},{"name":"skip"}]},
            {"type":"other","id":"find","name":"Find","extra":[{"name":"search","isRequired":true}]}]}""")
        val found = CatalogAddons.parseCatalogs(manifest)
        assertEquals(listOf("jio", "events", "netflix"), found.map { it.id })
        assertEquals(AddonCatalog("tv", "jio", "Jio Tv +", genres = listOf("News", "Sports")), found[0])
        assertTrue(found[0].live && !found[0].native)
        assertTrue(found[1].needsGenre)
        assertEquals("Netflix", found[2].name)
        assertTrue(!found[2].live && !found[2].native)
    }

    @Test fun `sports add-ons' event lists count as live`() {
        val found = CatalogAddons.parseCatalogs(JSONObject("""{"catalogs":[{"type":"sport","id":"sports_live","name":"Live Now"},{"type":"movie","id":"top","name":"Top"}]}"""))
        assertTrue(found[0].live)
        assertTrue(!found[1].live)
    }

    @Test fun `live categories survive saving`() {
        val saved = mutableMapOf<String, String>()
        val addons = CatalogAddons({ saved[it].orEmpty() }, { k, v -> saved[k] = v })
        val live = AddonCatalog("tv", "events", "Live Events", genres = listOf("Cricket", "Football"), needsGenre = true)
        addons.save(listOf(CatalogAddon("a", "CNC", "https://x.example/u/p", listOf(live))))
        assertEquals(live, addons.load().single().catalogs.single())
    }

    @Test fun `add-on titles keep the add-on's ids, blank names and all`() {
        val asked = mutableListOf<String>()
        val addons = CatalogAddons({ "" }, { _, _ -> }, fetch = { url ->
            asked += url
            JSONObject("""{"metas":[{"id":"cnc:abc","type":"other","name":"⠀","poster":"https://img.example/p.jpg"},
                {"id":"cnc:def","type":"other","name":"Dark (Season 1)","poster":""},{"id":"cnc:none","name":" "}]}""")
        })
        val addon = CatalogAddon("x1", "CNC", "https://cnc.example/u/p", listOf(AddonCatalog("other", "cnc_Netflix_other", "Netflix")))
        val items = addons.items(addon, addon.catalogs[0], skip = 20)
        assertEquals(listOf("addon|x1|cnc:abc", "addon|x1|cnc:def"), items.map { it.imdbId })
        assertEquals("", items[0].title)
        assertEquals("Dark (Season 1)", items[1].title)
        assertEquals("https://cnc.example/u/p/catalog/other/cnc_Netflix_other/skip=20.json", asked.single())
        assertEquals("x1" to "cnc:abc", AddonContent.parseItem(items[0].imdbId))
        assertNull(AddonContent.parseItem("tt1234567"))
    }

    @Test fun `channels ask for the chosen category and use the logo`() {
        val asked = mutableListOf<String>()
        val content = AddonContent { url -> asked += url
            JSONObject("""{"metas":[{"id":"cnc:1","type":"tv","name":"Star Sports 1","poster":"https://lo.example/s.png"},{"id":"cnc:2","name":""}]}""") }
        val addon = CatalogAddon("a", "CNC", "https://cnc.example/u/p", emptyList())
        val channels = content.channels(addon, AddonCatalog("tv", "cnc_JioTvPlus_tv", "Jio Tv +"), "🏏 Cricket")
        assertEquals(listOf(LiveChannel("cnc:1", "tv", "Star Sports 1", "https://lo.example/s.png")), channels)
        assertEquals("https://cnc.example/u/p/catalog/tv/cnc_JioTvPlus_tv/genre=%F0%9F%8F%8F%20Cricket.json", asked.single())
    }

    @Test fun `channel search asks the add-on and matches names loosely`() {
        val asked = mutableListOf<String>()
        val content = AddonContent { url -> asked += url; JSONObject("""{"metas":[]}""") }
        val addon = CatalogAddon("a", "CNC", "https://cnc.example/u/p", emptyList())
        content.channels(addon, AddonCatalog("tv", "jio", "Jio"), genre = "News", skip = 60, search = "star sports")
        assertEquals("https://cnc.example/u/p/catalog/tv/jio/search=star%20sports&skip=60.json", asked.single())
        assertTrue(LiveSearch.matches("Star Sports 1 HD", "star sports"))
        assertTrue(LiveSearch.matches("Star Sports 1 HD", "starsports"))
        assertTrue(LiveSearch.matches("Zee Café", "cafe"))
        assertTrue(!LiveSearch.matches("Sony Ten 1", "star"))
        assertTrue(!LiveSearch.matches("Anything", "  "))
    }

    @Test fun `channel search follows every page instead of stopping at the first hundred`() {
        val asked = mutableListOf<String>()
        val all = (1..250).map { "Queue TV " + it.toString().padStart(3, '0') }
        val content = AddonContent { url ->
            asked += url
            val skip = Regex("skip=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val metas = JSONArray()
            all.drop(skip).take(100).forEachIndexed { index, name ->
                metas.put(JSONObject().put("id", "q:${skip + index + 1}").put("name", name))
            }
            JSONObject().put("metas", metas)
        }
        val addon = CatalogAddon("a", "Q", "https://q.example", emptyList())
        val found = content.searchChannels(addon, AddonCatalog("tv", "live", "QueueFixture"), "Queue")
        assertEquals(250, found.size)
        assertEquals("Queue TV 001", found.first().name)
        assertEquals("Queue TV 061", found[60].name)
        assertEquals("Queue TV 250", found.last().name)
        assertEquals(listOf(
            "https://q.example/catalog/tv/live/search=Queue.json",
            "https://q.example/catalog/tv/live/search=Queue&skip=100.json",
            "https://q.example/catalog/tv/live/search=Queue&skip=200.json",
            "https://q.example/catalog/tv/live/search=Queue&skip=250.json"), asked)

        // Filtering hidden matches must not change the offset the provider receives.
        val offsets = asked.toList()
        asked.clear()
        val visible = content.searchChannels(addon, AddonCatalog("tv", "live", "QueueFixture"), "Queue",
            hiddenIds = setOf(found.first().id, found[100].id, found.last().id))
        assertEquals(247, visible.size)
        assertEquals("Queue TV 002", visible.first().name)
        assertEquals("Queue TV 102", visible[99].name)
        assertEquals("Queue TV 249", visible.last().name)
        assertEquals(offsets, asked)
    }

    @Test fun `channel search stops when an add-on repeats its first page`() {
        var calls = 0
        val content = AddonContent { _ ->
            calls++
            JSONObject("""{"metas":[{"id":"q:1","name":"Queue TV 1"},{"id":"q:2","name":"Other TV"}]}""")
        }
        val addon = CatalogAddon("a", "Q", "https://q.example", emptyList())
        val found = content.searchChannels(addon, AddonCatalog("tv", "live", "QueueFixture"), "Queue")
        assertEquals(listOf("Queue TV 1"), found.map { it.name })
        assertEquals(2, calls)
    }

    @Test fun `channel search falls back to the first page filtered by name`() {
        val asked = mutableListOf<String>()
        val content = AddonContent { url ->
            asked += url
            if (url.contains("search=")) JSONObject("""{"metas":[]}""")
            else JSONObject("""{"metas":[{"id":"q:1","name":"Queue TV 1"},{"id":"q:2","name":"Other TV"}]}""")
        }
        val addon = CatalogAddon("a", "Q", "https://q.example", emptyList())
        val found = content.searchChannels(addon, AddonCatalog("tv", "live", "QueueFixture"), "Queue")
        assertEquals(listOf("Queue TV 1"), found.map { it.name })
        assertEquals(listOf(
            "https://q.example/catalog/tv/live/search=Queue.json",
            "https://q.example/catalog/tv/live.json"), asked)
    }

    @Test fun `search results leave out hidden channels`() {
        val one = LiveChannel("q:1", "tv", "Queue TV 001", "")
        val two = LiveChannel("q:2", "tv", "Queue TV 002", "")
        // Hiding the only match (holds OK on its card) takes it off the results, count included.
        assertEquals(emptyList<LiveChannel>(), LiveSearch.searchHits(listOf(one, two), "Queue TV 001", setOf(one.id)) { error("catalog not asked") })
        assertEquals(listOf(one), LiveSearch.searchHits(listOf(one, two), "Queue TV 001", emptySet()) { error("catalog not asked") })
        // No searched matches: the catalog page is matched by name, hidden ones still left out.
        assertEquals(listOf(two), LiveSearch.searchHits(listOf(one), "Queue TV 002", setOf(one.id)) { listOf(one, two) })
        // Searched matches that are all hidden stay hidden: the catalog is not asked for replacements.
        var asked = false
        assertEquals(emptyList<LiveChannel>(), LiveSearch.searchHits(listOf(one), "Queue TV 001", setOf(one.id)) { asked = true; listOf(two) })
        assertTrue(!asked)
    }

    @Test fun `add-on titles match an IMDb title only on name and year`() {
        assertEquals("Dark", AddonMatch.cleanTitle("Dark (Season 1) [Dual Audio]"))
        assertTrue(AddonMatch.same("Fast & Furious", "fast and furious"))
        assertTrue(!AddonMatch.same("Dark", "Dark Matter"))
        assertTrue(AddonMatch.sameYear("2017–2020", "2017"))
        assertTrue(AddonMatch.sameYear("2017", ""))
        assertTrue(!AddonMatch.sameYear("2009", "2017"))
        assertTrue(!AddonMatch.sameYear("", "2017"))
    }

    @Test fun `details list episodes in order and read cast from either field`() {
        val meta = AddonContent.parseMeta(JSONObject("""{"id":"cnc:s","type":"other","name":"Shaque","description":"A thriller.","releaseInfo":"2026",
            "app_extras":{"cast":[{"name":"Parineeti Chopra"}]},
            "videos":[{"id":"cnc:e2","title":"Episode 2","season":1,"episode":2},{"id":"cnc:e1","title":"Episode 1","season":1,"episode":1}]}"""), "other", "cnc:s")
        assertEquals(listOf("cnc:e1", "cnc:e2"), meta.videos.map { it.id })
        assertEquals(listOf("Parineeti Chopra"), meta.cast)
        assertEquals("2026", meta.year)
    }

    @Test fun `a channel card without a logo shows the channel's short name`() {
        assertEquals("GEO ENT", LiveSearch.shortName("PAK: GEO ENT 4K"))
        assertEquals("Sky Sports Main Event", LiveSearch.shortName("UK | Sky Sports Main Event FHD"))
        assertEquals("HUM ENT", LiveSearch.shortName("PAK:HUM ENT 4K"))
        assertEquals("Star Plus", LiveSearch.shortName("Star Plus"))
        assertEquals("HD", LiveSearch.shortName("HD"))
    }
}
