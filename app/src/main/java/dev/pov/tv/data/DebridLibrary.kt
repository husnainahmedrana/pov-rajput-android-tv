package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the viewer keeps on a debrid account, to browse and play: its torrents, and the links it unlocked. Only reads; nothing
 * is added or removed. (TorBox and Offcloud have their own pages, Premiumize its folders.)
 */
internal class DebridLibrary(private val api: LinkDebrids) {
    constructor(store: SecureStore) : this(LinkDebrids(store))

    /** [percent]: -1 when the service doesn't say. [files]: when the list has them already. */
    data class Torrent(val id: String, val name: String, val ready: Boolean, val percent: Int = -1, val files: List<DebridFile>? = null)
    /** [next]: what to ask the following page with, null at the end. */
    data class Page<T>(val items: List<T>, val next: String? = null)

    fun torrents(service: String, from: String? = null): Page<Torrent> {
        val auth = api.bearer(api.credential(service)); val page = from?.toIntOrNull() ?: 0
        return when (service) {
            "realdebrid" -> {
                val list = array(api.transport.get("${LinkDebrids.REAL_DEBRID}/torrents?limit=$SIZE&page=${page + 1}", auth))
                Page(list.map { Torrent(it.optString("id"), it.optString("filename"), it.optString("status") == "downloaded", it.optInt("progress", -1)) }, more(list, page))
            }
            "alldebrid" -> {
                val data = api.allDebridData(api.transport.form("POST", "${LinkDebrids.ALL_DEBRID}/v4.1/magnet/status?agent=${LinkDebrids.AGENT}", auth, emptyList()))
                // Codes above 4 are torrents that failed there.
                Page((data.optJSONArray("magnets")?.let(::objects) ?: data.optJSONObject("magnets")?.let(::values)).orEmpty().filter { it.optInt("statusCode") in 0..4 }
                    .sortedByDescending { it.optLong("uploadDate") }.map {
                        val size = it.optLong("size")
                        Torrent(it.optString("id"), it.optString("filename"), it.optInt("statusCode") == 4, if (size > 0) (it.optLong("downloaded") * 100 / size).toInt() else -1)
                    })
            }
            "debridlink" -> debridLink("seedbox", page, auth) { torrent ->
                Torrent(torrent.optString("id"), torrent.optString("name"), torrent.optInt("downloadPercent") == 100, torrent.optInt("downloadPercent", -1),
                    if (torrent.optBoolean("isZip")) null else debridLinkFiles(torrent))
            }
            "deepbrid" -> {
                val answer = api.json(api.transport.get("${LinkDebrids.DEEPBRID}/torrents/info", auth))
                Page(values(answer).filter { it.optString("filename").isNotBlank() }.sortedByDescending { it.optLong("id") }
                    .map { Torrent(it.optString("id"), it.optString("filename"), it.optString("status") == "downloaded", it.optInt("progress", -1)) })
            }
            "torrin" -> torrin(from, auth) { it.optString("source").ifBlank { "torrent" } == "torrent" }
            else -> error(L10n.tr(R.string.t_unknown_debrid_service, "Unknown debrid service."))
        }
    }

    /** The files of a finished torrent. A link in them still goes through [url]. */
    fun files(service: String, torrent: Torrent): List<DebridFile> {
        torrent.files?.let { return it }
        check(ID.matches(torrent.id)) { L10n.tr(R.string.t_the_debrid_service_returned_an_unreadable, "The debrid service returned an unreadable response.") }
        val key = api.credential(service); val auth = api.bearer(key)
        return when (service) {
            "realdebrid" -> {
                val info = api.json(api.transport.get("${LinkDebrids.REAL_DEBRID}/torrents/info/${torrent.id}", auth))
                val chosen = info.optJSONArray("files")?.let(::objects).orEmpty().filter { it.optInt("selected") == 1 }.sortedBy { it.optLong("id") }
                val links = info.optJSONArray("links") ?: JSONArray()
                // Links follow the chosen files in order; another count means they were packed into an archive.
                if (links.length() != chosen.size) emptyList()
                else chosen.mapIndexed { index, file -> DebridFile(file.optLong("id"), file.optString("path").substringAfterLast('/'), file.optLong("bytes"), links.optString(index)) }
            }
            "alldebrid" -> api.allDebridFiles(key, torrent.id.toLongOrNull() ?: 0).orEmpty()
            "debridlink" -> api.json(api.transport.get("${LinkDebrids.DEBRID_LINK}/seedbox/list?ids=${torrent.id}", auth)).optJSONArray("value")?.let(::objects).orEmpty()
                .firstOrNull { it.optString("id") == torrent.id }?.let(::debridLinkFiles).orEmpty()
            "deepbrid" -> {
                val links = api.json(api.transport.get("${LinkDebrids.DEEPBRID}/torrents/info?id=${torrent.id}", auth)).optJSONArray("links") ?: JSONArray()
                // Its links carry no names: each is followed to its file.
                (0 until minOf(links.length(), 60)).map { links.optString(it) }.filter(LinkDebrids::isHttps).mapIndexedNotNull { index, link ->
                    api.transport.follow(link, if (LinkDebrids.isDeepbridHost(link)) auth else emptyMap())?.let { (url, name, size) -> DebridFile(index.toLong(), name, size, url) }
                }
            }
            "torrin" -> api.json(api.transport.json("POST", "${LinkDebrids.TORRIN}/api/jobs/${torrent.id}/sign", auth, JSONObject())).optJSONArray("streams")?.let(::objects).orEmpty()
                .mapIndexed { index, file -> DebridFile(index.toLong(), file.optString("file_name"), file.optLong("size"), file.optString("signed_url")) }
            else -> emptyList()
        }
    }

    /** The links unlocked on the account, newest first. (Torrin: what it fetched from elsewhere has its own list, [others].) */
    fun links(service: String, from: String? = null): Page<DebridFile> {
        val auth = api.bearer(api.credential(service)); val page = from?.toIntOrNull() ?: 0
        fun file(json: JSONObject, name: String, size: String, link: String) = DebridFile(json.optString(link).hashCode().toLong(), json.optString(name), json.optLong(size), json.optString(link))
        return when (service) {
            "realdebrid" -> {
                val list = array(api.transport.get("${LinkDebrids.REAL_DEBRID}/downloads?limit=$SIZE&page=${page + 1}", auth))
                Page(list.map { file(it, "filename", "filesize", "download") }, more(list, page))
            }
            "alldebrid" -> {
                fun list(of: String) = api.allDebridData(api.transport.get("${LinkDebrids.ALL_DEBRID}/v4/user/$of?agent=${LinkDebrids.AGENT}", auth)).optJSONArray("links")?.let(::objects).orEmpty()
                // Saved ones and recent ones; an account may keep no history.
                Page((list("links") + runCatching { list("history") }.getOrDefault(emptyList())).distinctBy { it.optString("link") }
                    .sortedByDescending { it.optLong("date") }.map { file(it, "filename", "size", "link") })
            }
            "debridlink" -> debridLink("downloader", page, auth) { it }.let { list ->
                Page(list.items.filter { !it.optBoolean("expired") }.map { file(it, "name", "size", "downloadUrl") }, list.next)
            }
            "deepbrid" -> {
                val answer = api.json(api.transport.get("${LinkDebrids.DEEPBRID}/downloads?limit=$SIZE&offset=${page * SIZE}", auth))
                val list = answer.optJSONArray("data")?.let(::objects).orEmpty()
                Page(list.map { file(it, "filename", "size", "download") }, more(list, page))
            }
            else -> Page(emptyList())
        }.let { found -> found.copy(items = found.items.filter { LinkDebrids.isHttps(it.link) }.distinctBy { it.link }) }
    }

    /** Torrin's finished links, videos and NZBs open like its torrents. */
    fun others(from: String? = null): Page<Torrent> = torrin(from, api.bearer(api.credential("torrin"))) { it.optString("source") !in setOf("", "torrent") }

    /** The address [file] plays from. A Real-Debrid or AllDebrid torrent's file is unlocked first ([unlocked]: it already is). */
    fun url(service: String, file: DebridFile, unlocked: Boolean = false): String {
        val key = api.credential(service)
        val url = when {
            service == "realdebrid" && !unlocked -> api.unrestrict(key, file.link)
            service == "alldebrid" -> api.allDebridData(api.transport.get("${LinkDebrids.ALL_DEBRID}/v4/link/unlock?agent=${LinkDebrids.AGENT}&link=${Net.encode(file.link)}", api.bearer(key)))
                .optString("link").ifBlank { throw IllegalStateException(L10n.tr(R.string.t_alldebrid_is_still_preparing_this_file, "AllDebrid is still preparing this file. Try again in a moment.")) }
            service == "deepbrid" && LinkDebrids.isDeepbridHost(file.link) -> api.deepbridFileUrl(file.link)
            else -> file.link
        }
        require(LinkDebrids.isHttps(url)) { "${DebridServices.name(service)} did not return a supported HTTPS playback link." }
        return url
    }

    private fun torrin(from: String?, auth: Map<String, String>, wanted: (JSONObject) -> Boolean): Page<Torrent> {
        val list = array(api.transport.get("${LinkDebrids.TORRIN}/api/jobs?limit=$SIZE" + (from?.let { "&before=${Net.encode(it)}" } ?: ""), auth))
        return Page(list.filter { wanted(it) && it.optString("status") !in setOf("failed", "evicted") }.map {
            Torrent(it.optString("id"), it.optString("name"), it.optString("status") in setOf("complete", "seeding"))
        }, list.lastOrNull()?.optString("created_at")?.takeIf { list.size >= SIZE && it.isNotBlank() })
    }

    private fun <T> debridLink(of: String, page: Int, auth: Map<String, String>, read: (JSONObject) -> T): Page<T> {
        val answer = api.json(api.transport.get("${LinkDebrids.DEBRID_LINK}/$of/list?page=$page&perPage=50", auth))
        check(answer.optBoolean("success")) { L10n.tr(R.string.t_the_debrid_service_returned_an_unreadable, "The debrid service returned an unreadable response.") }
        val pages = answer.optJSONObject("pagination")?.optInt("pages") ?: 0
        return Page(answer.optJSONArray("value")?.let(::objects).orEmpty().sortedByDescending { it.optLong("created") }.map(read), (page + 1).toString().takeIf { page + 1 < pages })
    }

    private fun debridLinkFiles(torrent: JSONObject) = torrent.optJSONArray("files")?.let(::objects).orEmpty()
        .mapIndexed { index, file -> DebridFile(index.toLong(), file.optString("name"), file.optLong("size"), file.optString("downloadUrl")) }

    private fun more(list: List<JSONObject>, page: Int) = (page + 1).toString().takeIf { list.size >= SIZE }
    /** Real-Debrid answers an empty list with nothing at all. */
    private fun array(text: String): List<JSONObject> = if (text.isBlank()) emptyList() else try { objects(JSONArray(text)) } catch (_: org.json.JSONException) {
        throw IllegalStateException(L10n.tr(R.string.t_the_debrid_service_returned_an_unreadable, "The debrid service returned an unreadable response.")) }
    private fun objects(array: JSONArray) = (0 until array.length()).mapNotNull(array::optJSONObject)
    private fun values(json: JSONObject) = json.keys().asSequence().toList().mapNotNull(json::optJSONObject)

    companion object {
        private const val SIZE = 100
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")
        val SERVICES = setOf("realdebrid", "alldebrid", "debridlink", "deepbrid", "torrin")
    }
}
