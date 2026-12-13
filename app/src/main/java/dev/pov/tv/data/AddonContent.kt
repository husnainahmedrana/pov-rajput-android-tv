package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** A live channel from an add-on's `tv` catalog. [id] is the add-on's own id for it (e.g. "cnc:…"). */
internal data class LiveChannel(val id: String, val type: String, val name: String, val logo: String)

/** An episode (or the single video) of an add-on title, named by the add-on's own video id. */
internal data class AddonVideo(val id: String, val title: String, val season: Int, val episode: Int, val thumbnail: String, val released: String)

/** An add-on title's details, straight from the add-on's meta answer. */
internal data class AddonMeta(
    val id: String, val type: String, val name: String, val poster: String, val background: String, val description: String,
    val year: String, val genres: List<String>, val cast: List<String>, val videos: List<AddonVideo>,
)

/**
 * Titles and live channels that only one add-on knows (ids like "cnc:…" with no IMDb id): the add-on's own catalog,
 * details and links are used, as Stremio does. Network calls run on a worker.
 */
internal class AddonContent(private val fetch: (String) -> JSONObject = { Net.json(it) }) {

    /** One page of an add-on-only catalog, as cards. Each card's id carries the add-on and its own id ([itemId]). */
    fun titles(addon: CatalogAddon, catalog: AddonCatalog, skip: Int = 0): List<MediaItemData> =
        parseTitles(fetch(catalogUrl(addon.address, catalog, skip)), addon.id, catalog.type)

    /** One page of a live catalog, optionally narrowed to one of its categories, or the add-on's answer to a search. */
    fun channels(addon: CatalogAddon, catalog: AddonCatalog, genre: String = "", skip: Int = 0, search: String = ""): List<LiveChannel> {
        val extra = when {
            search.isNotBlank() -> "search=${search.trim().take(80)}"
            genre.isNotBlank() -> "genre=$genre"
            else -> ""
        }
        return parseChannels(fetch(catalogUrl(addon.address, catalog.copy(extra = extra), skip)), catalog.type)
    }

    /**
     * Every channel matching [query]: the add-on's search pages are followed until a page adds nothing new (an
     * add-on that ignores `skip` repeats its first page), so a broad search is never cut at the first page. A
     * source whose search finds nothing falls back to its first page filtered by name, as before.
     */
    fun searchChannels(addon: CatalogAddon, catalog: AddonCatalog, query: String, maxPages: Int = 200, hiddenIds: Set<String> = emptySet()): List<LiveChannel> {
        val found = mutableListOf<LiveChannel>()
        val seen = mutableSetOf<String>()
        var skip = 0
        var pages = 0
        while (pages < maxPages) {
            val page = runCatching { channels(addon, catalog, skip = skip, search = query) }.getOrDefault(emptyList())
            if (page.isEmpty()) break
            pages++
            skip += page.size
            val fresh = page.filter { seen.add(it.id) }
            found += fresh.filter { LiveSearch.matches(it.name, query) }
            if (fresh.isEmpty()) break
        }
        return LiveSearch.searchHits(found, query, hiddenIds) {
            runCatching { channels(addon, catalog) }.getOrDefault(emptyList())
        }
    }

    fun meta(address: String, type: String, id: String): AddonMeta =
        parseMeta(fetch("$address/meta/${Net.encode(type)}/${Net.encode(id)}.json").optJSONObject("meta")
            ?: throw IllegalStateException("The add-on has no details for this title."), type, id)

    companion object {
        /** Card ids for add-on titles: "addon|<catalog add-on id>|<the add-on's own id>". */
        const val ITEM = "addon|"
        // Blank-looking names: some add-ons send a Braille blank (U+2800) or other invisible text instead of a name.

        fun itemId(addonId: String, id: String) = "$ITEM$addonId|$id"
        fun isItem(id: String) = id.startsWith(ITEM)
        /** (catalog add-on id, the add-on's own id) from a card id, or null for any other card. */
        fun parseItem(id: String): Pair<String, String>? {
            if (!isItem(id)) return null
            val rest = id.removePrefix(ITEM)
            val split = rest.indexOf('|').takeIf { it > 0 } ?: return null
            val own = rest.substring(split + 1).takeIf { it.isNotBlank() } ?: return null
            return rest.substring(0, split) to own
        }

        internal fun catalogUrl(address: String, catalog: AddonCatalog, skip: Int) =
            "$address/catalog/${Net.encode(catalog.type)}/${Net.encode(catalog.id)}${CatalogAddons.extraPath(catalog.extra, skip)}.json"

        /** Invisible and blank characters (any run of them) as one space, trimmed. A plain loop: it runs over huge IPTV lists. */
        internal fun cleanName(value: String): String {
            val out = StringBuilder(value.length)
            var gap = false
            for (char in value) {
                if (char.isWhitespace() || char == '\u2800' || char in '\u200B'..'\u200D' || char == '\u2060' || char == '\uFEFF' || char == '\u3164') gap = true
                else { if (gap && out.isNotEmpty()) out.append(' '); gap = false; out.append(char) }
            }
            return out.toString()
        }

        private fun artwork(value: String): String = try {
            val uri = URI(value.trim())
            if ((uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && !uri.host.isNullOrBlank() && uri.userInfo == null) value.trim() else ""
        } catch (_: Exception) { "" }

        private fun JSONObject.strings(name: String): List<String> = optJSONArray(name)?.let { array ->
            (0 until array.length()).mapNotNull { index -> (array.opt(index) as? String)?.trim()?.takeIf { it.isNotBlank() } }
        }.orEmpty()

        private fun metas(answer: JSONObject): List<JSONObject> {
            val metas = answer.optJSONArray("metas") ?: throw IllegalStateException("The catalog is temporarily unavailable.")
            return (0 until metas.length()).mapNotNull { metas.optJSONObject(it) }
        }

        internal fun parseTitles(answer: JSONObject, addonId: String, catalogType: String): List<MediaItemData> = metas(answer).mapNotNull { meta ->
            val id = meta.optString("id").trim().takeIf { it.isNotBlank() && it.length <= 2000 } ?: return@mapNotNull null
            val poster = artwork(meta.optString("poster"))
            val name = cleanName(meta.optString("name"))
            // A card needs a picture or a name to be any use.
            if (poster.isBlank() && name.isBlank()) return@mapNotNull null
            MediaItemData(
                imdbId = itemId(addonId, id), type = meta.optString("type").ifBlank { catalogType }, title = name.take(300),
                year = meta.optString("releaseInfo").ifBlank { meta.optString("year") }.take(20), poster = poster,
                background = artwork(meta.optString("background")), description = meta.optString("description").take(1200),
                genres = meta.strings("genres").take(10),
            )
        }.distinctBy { it.imdbId }

        internal fun parseChannels(answer: JSONObject, catalogType: String): List<LiveChannel> = metas(answer).mapNotNull { meta ->
            val id = meta.optString("id").trim().takeIf { it.isNotBlank() && it.length <= 4000 } ?: return@mapNotNull null
            val name = cleanName(meta.optString("name")).ifBlank { return@mapNotNull null }
            LiveChannel(id, meta.optString("type").ifBlank { catalogType }, name.take(200),
                artwork(meta.optString("logo")).ifBlank { artwork(meta.optString("poster")) }.ifBlank { artwork(meta.optString("background")) })
        }.distinctBy { it.id }

        internal fun parseMeta(meta: JSONObject, type: String, id: String): AddonMeta {
            val videos = meta.optJSONArray("videos") ?: JSONArray()
            val list = (0 until videos.length()).mapNotNull { index ->
                val video = videos.optJSONObject(index) ?: return@mapNotNull null
                val videoId = video.optString("id").trim().takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val episode = video.optInt("episode", video.optInt("number", 0))
                AddonVideo(videoId, cleanName(video.optString("title").ifBlank { video.optString("name") }).ifBlank { if (episode > 0) "Episode $episode" else "" },
                    video.optInt("season", 0), episode, artwork(video.optString("thumbnail")), video.optString("released").take(10))
            }.distinctBy { it.id }.sortedWith(compareBy({ it.season }, { it.episode }))
            val cast = meta.strings("cast").ifEmpty {
                meta.optJSONObject("app_extras")?.optJSONArray("cast")?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it)?.optString("name")?.trim()?.takeIf(String::isNotBlank) } }.orEmpty()
            }
            return AddonMeta(
                id = meta.optString("id").ifBlank { id }, type = meta.optString("type").ifBlank { type }, name = cleanName(meta.optString("name")).take(300),
                poster = artwork(meta.optString("poster")), background = artwork(meta.optString("background")),
                description = meta.optString("description").trim().take(2000),
                year = meta.optString("releaseInfo").ifBlank { meta.optString("year") }.take(20), genres = meta.strings("genres").take(8),
                cast = cast.take(12), videos = list,
            )
        }
    }
}

/**
 * Folds fetched catalog pages into the channels to show, skipping hidden ones. [fetched] is the raw server offset
 * for the next page (every fetched channel counts, hidden or not); [exhausted] is set only by an empty page or a
 * page with no new channels, never by a page whose new channels are all hidden — that is not the end of the list.
 */
internal class ChannelPager {
    private val seen = mutableSetOf<String>()
    var fetched = 0
        private set
    var exhausted = false
        private set

    /** The visible channels in [page] that no earlier page brought. */
    fun accept(page: List<LiveChannel>, hidden: Set<String>): List<LiveChannel> {
        fetched += page.size
        val before = seen.size
        val next = LivePaging.nextPage(Result.success(page), seen, hidden)
        if (seen.size == before) exhausted = true
        return (next as? ChannelPage.Page)?.channels.orEmpty()
    }
}

/** Channel search: every word of the query somewhere in the name, ignoring case, accents and symbols. */
internal object LiveSearch {
    /**
     * A channel name without its group label and picture-quality tags, for a card with no logo:
     * "PAK: GEO ENT 4K" → "GEO ENT", "UK | Sky Sports Main Event FHD" → "Sky Sports Main Event".
     */
    fun shortName(name: String): String {
        var value = name.trim()
        val mark = value.take(14).let { head -> maxOf(head.lastIndexOf(':'), head.lastIndexOf('|')) }
        if (mark in 1 until value.length - 1) value = value.substring(mark + 1).trim()
        val words = value.split(' ').filter(String::isNotBlank).toMutableList()
        while (words.size > 1 && words.last().uppercase().trim('(', ')', '[', ']') in QUALITY_WORDS) words.removeAt(words.lastIndex)
        return words.joinToString(" ").ifBlank { name.trim() }
    }
    private val QUALITY_WORDS = setOf("HD", "FHD", "UHD", "SD", "4K", "8K", "HEVC", "H265", "1080P", "720P", "HQ", "LQ", "RAW", "BACKUP")

    private fun words(value: String): List<String> = AddonMatch.key(value).split(' ').filter(String::isNotBlank)

    fun matches(name: String, query: String): Boolean {
        val wanted = words(query)
        if (wanted.isEmpty()) return false
        val have = words(name)
        // "starsports" finds "Star Sports" too: the name's words are also tried run together.
        val joined = have.joinToString("")
        return wanted.all { word -> have.any { it.startsWith(word) || it.contains(word) && word.length >= 3 } || joined.contains(word) }
    }

    /**
     * What a search shows for one source: the searched channels whose names match, hidden ones left out.
     * Only when the search found no name matches (no search, or the query was ignored) is [catalog] asked,
     * and its matches are held to the same.
     */
    fun searchHits(searched: List<LiveChannel>, query: String, hiddenIds: Set<String>, catalog: () -> List<LiveChannel>): List<LiveChannel> {
        val matched = searched.filter { matches(it.name, query) }.ifEmpty { catalog().filter { matches(it.name, query) } }
        return matched.filter { it.id !in hiddenIds }
    }
}

/** What one fetched live page means for the channel grid: show it, the list is over, or ask again. */
internal sealed interface ChannelPage {
    /** The add-on could not be asked, or answered badly: the More button stays so the same page can be retried. */
    object Failed : ChannelPage

    /** The add-on answered and nothing new was on the page: the list is over. */
    object Exhausted : ChannelPage

    /** New channels to show. */
    data class Page(val channels: List<LiveChannel>) : ChannelPage
}

/** Turns one fetched live page into what the grid should do with it, dropping channels already shown or hidden. */
internal object LivePaging {
    fun nextPage(fetched: Result<List<LiveChannel>>, seen: MutableSet<String>, hidden: Set<String>): ChannelPage {
        val page = fetched.getOrNull() ?: return ChannelPage.Failed
        val fresh = page.filter { seen.add(it.id) && it.id !in hidden }
        return if (fresh.isEmpty()) ChannelPage.Exhausted else ChannelPage.Page(fresh)
    }
}

/** Matching an add-on title to an IMDb title: same name (ignoring case and symbols) and the same year (one either way). */
internal object AddonMatch {
    private val YEAR = Regex("(19|20)\\d{2}")

    /**
     * Lower case, accents dropped, "&" as "and", every run of other symbols as one space. A plain loop, not regular
     * expressions: IPTV libraries put 200,000 names through this on a TV's processor.
     */
    private fun plain(value: String): String {
        val text = if (value.all { it.code < 128 }) value else java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        val out = StringBuilder(text.length + 8)
        var gap = false
        for (char in text) {
            when {
                char.isLetterOrDigit() -> { if (gap && out.isNotEmpty()) out.append(' '); gap = false; out.append(char.lowercaseChar()) }
                Character.getType(char) == Character.NON_SPACING_MARK.toInt() -> Unit
                char == '&' -> { if (out.isNotEmpty()) out.append(' '); out.append("and"); gap = true }
                else -> gap = true
            }
        }
        return out.toString()
    }

    /** "Dark (Season 1) Dual Audio …" → "Dark": drops bracketed notes and anything after them. */
    fun cleanTitle(value: String): String {
        return AddonContent.cleanName(dropBracketed(value).substringBefore(" | ")).take(120)
    }

    /** "(…)", "[…]" and "{…}" notes as a space (an opener runs to the first closer of any kind, as NOISE did); a plain loop. */
    private fun dropBracketed(value: String): String {
        if (value.none { it == '[' || it == '(' || it == '{' }) return value
        val out = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '[' || char == '(' || char == '{') {
                var end = index + 1
                while (end < value.length && value[end] != ']' && value[end] != ')' && value[end] != '}') end++
                if (end < value.length) { out.append(' '); index = end + 1; continue }
            }
            out.append(char); index++
        }
        return out.toString()
    }

    fun same(first: String, second: String): Boolean = plain(first).isNotBlank() && plain(first) == plain(second)

    /** The form names are compared in, for indexing: lower case, no accents or symbols. */
    fun key(value: String): String = plain(value)

    fun sameYear(first: String, second: String): Boolean {
        val a = YEAR.find(first)?.value?.toIntOrNull()
        val b = YEAR.find(second)?.value?.toIntOrNull()
        // Without a year on the add-on's side the name alone has to do; with both, they must be within a year.
        return b == null || (a != null && kotlin.math.abs(a - b) <= 1)
    }
}
