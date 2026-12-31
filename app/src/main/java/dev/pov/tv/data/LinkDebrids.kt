package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/**
 * Real-Debrid, AllDebrid, Premiumize, Debrid-Link, Deepbrid and Torrin: an API key, a cache answer and direct HTTPS links.
 *
 * Premiumize and Torrin answer cache questions up front. Real-Debrid, AllDebrid and Debrid-Link removed their
 * instant-availability APIs, so a link is checked by adding it and looking: a cached torrent is ready at
 * once, and an uncached one is removed again so a check never leaves a download behind.
 */
class LinkDebrids internal constructor(
    private val keyFor: (String) -> String,
    private val saveKey: (String, String) -> Unit,
    internal val transport: LinkTransport = LinkTransport.NET,
    private val now: () -> Long = System::nanoTime,
    private val pause: (Long) -> Unit = Thread::sleep
) {
    constructor(store: SecureStore) : this({ store.get(DebridServices.credential(it)) }, { id, key ->
        val old = store.get(DebridServices.credential(id))
        store.put(DebridServices.credential(id), key)
        // Premiumize's news server signs in with the same key.
        if (id == "premiumize") NewsProviders.renewPremiumizeKey(store, old, key)
    })

    fun connected(service: String) = keyFor(service).isNotBlank()

    fun setKey(service: String, value: String, cancelled: () -> Boolean = { false }) {
        if (cancelled()) return
        require(service in IDS)
        val key = value.trim()
        require(key.length in 8..512 && key.none { it.isWhitespace() || it.isISOControl() }) { "Enter your ${DebridServices.name(service)} API key." }
        check(validate(service, key)) { L10n.tr(R.string.t_x_could_not_validate_this_api, "%1\$s could not validate this API key.", DebridServices.name(service)) }
        if (cancelled()) return
        saveKey(service, key)
    }

    fun disconnect(service: String) { require(service in IDS); saveKey(service, "") }

    fun ownsTag(service: String, tag: String) = service in IDS && keyFor(service).let { it.isNotBlank() && tag(it) == tag }

    /** Up-front cache answers; only Premiumize and Torrin offer them. */
    fun cached(service: String, hashes: List<String>): Set<String> {
        if (service == "torrin" && hashes.isNotEmpty()) return torrinAvailability(credential(service), hashes)
            .filterValues { it.optBoolean("available") }.keys.map { it.lowercase(Locale.ROOT) }.toSet()
        if (service != "premiumize" || hashes.isEmpty()) return emptySet()
        val key = credential(service)
        val query = hashes.joinToString("&") { "items[]=$it" }
        val response = json(transport.get(premiumizeUrl("cache/check?$query", key), emptyMap()))
        premiumizeOk(response)
        val answers = response.optJSONArray("response") ?: throw IllegalStateException(L10n.tr(R.string.t_premiumize_cache_availability_is_unknown, "Premiumize cache availability is unknown."))
        check(answers.length() == hashes.size) { L10n.tr(R.string.t_premiumize_cache_availability_is_unknown, "Premiumize cache availability is unknown.") }
        return hashes.filterIndexed { index, _ -> answers.optBoolean(index, false) }.toSet()
    }

    /** The cached files for this torrent, or null when the service does not have it cached. */
    fun prepare(service: String, source: SourceItem, identity: PlaybackIdentity): PreparedSource.Links? {
        val hash = source.infoHash.lowercase(Locale.ROOT)
        require(HASH.matches(hash)) { "This source has no valid torrent hash." }
        val key = credential(service)
        val files = when (service) {
            "realdebrid" -> realDebridAdds(source, hash) { realDebrid(key, hash, source, identity) }
            "alldebrid" -> allDebrid(key, hash)
            "premiumize" -> premiumize(key, hash)
            "debridlink" -> debridLink(key, hash)
            "deepbrid" -> deepbrid(key, hash)
            "torrin" -> torrin(key, hash)
            else -> error(L10n.tr(R.string.t_unknown_debrid_service, "Unknown debrid service."))
        } ?: return null
        return links(service, key, files, source, identity)
    }

    private fun <T> realDebridAdds(source: SourceItem, hash: String, add: () -> T): T = try { add() } catch (error: ApiException) {
        if (!RealDebridFilter.refusal(error)) throw error
        // A name it refuses fails every time; any other refusal is Real-Debrid pausing adds on the account.
        if (RealDebridFilter.refused(source)) { log(source, hash, "refused (name)"); throw IllegalStateException(refusedMessage()) }
        log(source, hash, "refused (account paused)")
        throw RealDebridPausedException(L10n.tr(R.string.t_rd_paused, "Real-Debrid is pausing adds on your account for a moment. Try again in a minute."))
    }

    private fun links(service: String, key: String, files: List<DebridFile>, source: SourceItem, identity: PlaybackIdentity): PreparedSource.Links? {
        val eligible = try { EpisodeFilename.choices(files.map { VideoCandidate(it.id, it.name, it.size) }, source.title, identity) }
            catch (_: IllegalStateException) { return null }
        check(keyFor(service) == key) { L10n.tr(R.string.t_the_x_account_changed_please_try, "The %1\$s account changed. Please try again.", DebridServices.name(service)) }
        return PreparedSource.Links(service, files.filter { file -> eligible.any { it.id == file.id } }, identity,
            EpisodeFilename.preferredId(eligible, source.title), tag(key), source)
    }

    /** A playable HTTPS address for one prepared file. Real-Debrid and AllDebrid hand out hoster links that must be unlocked first. */
    fun streamUrl(prepared: PreparedSource.Links, file: DebridFile): String {
        check(ownsTag(prepared.service, prepared.accountTag)) { L10n.tr(R.string.t_the_x_account_changed_select_the, "The %1\$s account changed. Select the source again.", DebridServices.name(prepared.service)) }
        val key = credential(prepared.service)
        val url = when (prepared.service) {
            "realdebrid" -> {
                // Unlocked a moment ago while preparing (kept 10 minutes; Real-Debrid's links last for hours).
                val kept = unlocked.remove(file.link)?.takeIf { System.nanoTime() - it.first < UNLOCK_KEEP_NS }?.second
                val unlocked = kept ?: unrestricted(key, file.link)
                unlocked.optString("download")
            }
            "alldebrid" -> {
                val data = allDebridData(transport.get("$ALL_DEBRID/v4/link/unlock?agent=$AGENT&link=${Net.encode(file.link)}", bearer(key)))
                data.optString("link").ifBlank {
                    throw IllegalStateException(L10n.tr(R.string.t_alldebrid_is_still_preparing_this_file, "AllDebrid is still preparing this file. Try again in a moment."))
                }
            }
            else -> file.link
        }
        require(isHttps(url)) { "${DebridServices.name(prepared.service)} did not return a supported HTTPS playback link." }
        return url
    }

    private fun validate(service: String, key: String): Boolean = when (service) {
        "realdebrid" -> json(transport.get("$REAL_DEBRID/user", bearer(key))).has("id")
        "alldebrid" -> allDebridData(transport.get("$ALL_DEBRID/v4/user?agent=$AGENT", bearer(key))).optJSONObject("user") != null
        "premiumize" -> json(transport.get(premiumizeUrl("account/info", key), emptyMap())).optString("status") == "success"
        "debridlink" -> json(transport.get("$DEBRID_LINK/account/infos", bearer(key))).optBoolean("success")
        "deepbrid" -> json(transport.get("$DEEPBRID/user", bearer(key))).let { deepbridOk(it) && it.length() > 0 }
        "torrin" -> json(transport.get("$TORRIN/api/me", bearer(key))).has("plan")
        else -> false
    }

    private fun realDebrid(key: String, hash: String, source: SourceItem, identity: PlaybackIdentity): List<DebridFile>? {
        val auth = bearer(key)
        // A torrent this app already made ready on this account (a replay, the next episode of a pack): ask about it
        // instead of adding the magnet again, which costs three more round trips and leaves a duplicate in the list.
        RD_TORRENTS["${tag(key)}:$hash"]?.let { known ->
            val reused = try {
                val info = json(transport.get("$REAL_DEBRID/torrents/info/$known", auth))
                if (info.optString("status") != "downloaded") null else {
                    val selectedFiles = info.optJSONArray("files")?.let { all -> (0 until all.length()).mapNotNull { all.optJSONObject(it) } }.orEmpty()
                        .filter { it.optInt("selected") == 1 }.map { VideoCandidate(it.optLong("id"), it.optString("path"), it.optLong("bytes")) }
                    val wanted = try { EpisodeFilename.choices(selectedFiles, source.title, identity).map { it.id }.toSet() } catch (_: IllegalStateException) { null }
                    wanted?.let { readyFiles(key, known, info, it, source, hash) }
                }
            } catch (error: InterruptedException) { throw error } catch (_: Exception) { null }
            if (reused != null) { log(source, hash, "reused"); return reused }
            RD_TORRENTS.remove("${tag(key)}:$hash")
        }
        val id = json(transport.form("POST", "$REAL_DEBRID/torrents/addMagnet", auth, listOf("magnet" to magnet(hash)))).optString("id")
        check(TORRENT_ID.matches(id)) { L10n.tr(R.string.t_real_debrid_did_not_accept_this, "Real-Debrid did not accept this link.") }
        var keep = false
        try {
            var info = waitFor(4_000) { json(transport.get("$REAL_DEBRID/torrents/info/$id", auth)).takeIf { it.optString("status") != "magnet_conversion" } }
                ?: return null
            var wantedIds = emptySet<Long>()
            if (info.optString("status") == "waiting_files_selection") {
                val all = info.optJSONArray("files") ?: return null
                val files = (0 until all.length()).mapNotNull { all.optJSONObject(it) }
                    .map { VideoCandidate(it.optLong("id"), it.optString("path"), it.optLong("bytes")) }
                // This title's videos must be in it; then every video is selected, as Debrid Media Manager does: a season
                // pack is cached with all its episodes, and one episode on its own may not be ready at once.
                val wanted = try { EpisodeFilename.choices(files, source.title, identity) } catch (_: IllegalStateException) { log(source, hash, "no file for this title"); return null }
                wantedIds = wanted.map { it.id }.toSet()
                val videos = EpisodeFilename.videos(files).ifEmpty { wanted }
                transport.form("POST", "$REAL_DEBRID/torrents/selectFiles/$id", auth, listOf("files" to videos.joinToString(",") { it.id.toString() }))
                info = waitFor(4_000) { json(transport.get("$REAL_DEBRID/torrents/info/$id", auth)).takeIf { it.optString("status") != "waiting_files_selection" && it.optString("status") != "magnet_conversion" } }
                    ?: return null
            }
            if (info.optString("status") != "downloaded") { log(source, hash, "not cached (${info.optString("status")})", info.optString("filename")); return null }
            val files = readyFiles(key, id, info, wantedIds, source, hash) ?: return null
            keep = true
            RD_TORRENTS["${tag(key)}:$hash"] = id
            return files
        } finally {
            if (!keep) runCatching { transport.delete("$REAL_DEBRID/torrents/delete/$id", auth) }
        }
    }

    /** A downloaded Real-Debrid torrent's playable files, with the main one unlocked once (kept for pressing play). */
    private fun readyFiles(key: String, id: String, info: JSONObject, wantedIds: Set<Long>, source: SourceItem, hash: String): List<DebridFile>? {
        val all = info.optJSONArray("files") ?: return null
        val selected = (0 until all.length()).mapNotNull { all.optJSONObject(it) }.filter { it.optInt("selected") == 1 }.sortedBy { it.optLong("id") }
        val links = info.optJSONArray("links") ?: return null
        // Links follow the selected files in order; a mismatch means the files were packed into an archive.
        if (links.length() != selected.size) return null
        // Real-Debrid's copyright filter also judges each file's own name at unrestrict time: a file named like
        // that never plays, and a torrent that looks cached may still be refused, so ask once for the main file.
        val files = selected.mapIndexed { index, file -> DebridFile(file.optLong("id"), file.optString("path").substringAfterLast('/'), file.optLong("bytes"), links.getString(index)) }
            .filterNot { RealDebridFilter.refusedName(it.name) }
        // Ask once for the file that will play (this title's, when a whole pack was selected).
        val main = files.filter { wantedIds.isEmpty() || it.id in wantedIds }.maxByOrNull { it.size } ?: files.maxByOrNull { it.size } ?: return null
        // The answer is kept: pressing play then uses it instead of asking Real-Debrid again (one round trip less).
        try { unlocked[main.link] = System.nanoTime() to unrestricted(key, main.link) }
        catch (error: ApiException) { if (RealDebridFilter.refusal(error)) { log(source, hash, "refused (file name)", main.name); return null } else throw error }
        log(source, hash, "ready (${files.size} file${if (files.size == 1) "" else "s"}, torrent $id)", info.optString("filename"))
        return files
    }

    /** One line per Real-Debrid try (no key): which torrent, and what Real-Debrid said. */
    private fun log(source: SourceItem, hash: String, outcome: String, torrent: String = "") {
        runCatching { dev.pov.tv.DiagLog.i(LOG_TAG, "${hash.take(8)} ${outcome}: ${(torrent.ifBlank { source.torrentName.ifBlank { source.title } }).take(120)}") }
    }

    internal fun unrestrict(key: String, link: String): String = unrestricted(key, link).optString("download")

    /** Real-Debrid unlock answers from preparing a source, by hoster link, with when they were got (see UNLOCK_KEEP_NS). */
    private val unlocked: MutableMap<String, Pair<Long, JSONObject>> get() = UNLOCKED

    /** Real-Debrid's answer for a hoster link: its "download" address and its download "id" (for streams). */
    private fun unrestricted(key: String, link: String): JSONObject = try {
        json(transport.form("POST", "$REAL_DEBRID/unrestrict/link", bearer(key), listOf("link" to link)))
    } catch (error: ApiException) {
        if (RealDebridFilter.refusal(error)) throw ApiException(451, refusedMessage(), "infringing_file") else throw error
    }

    private fun refusedMessage() = L10n.tr(R.string.t_real_debrid_refuses_this_release, "Real-Debrid refuses this release because of its name (copyright filter). Pick another link.")

    private fun allDebrid(key: String, hash: String): List<DebridFile>? {
        val auth = bearer(key)
        val magnet = allDebridData(transport.form("POST", "$ALL_DEBRID/v4/magnet/upload?agent=$AGENT", auth, listOf("magnets[]" to hash)))
            .optJSONArray("magnets")?.optJSONObject(0) ?: return null
        if (magnet.has("error")) return null
        val id = magnet.optLong("id")
        if (!magnet.optBoolean("ready")) {
            // One the viewer is downloading there is answered the same way: it stays. Only what this check added goes.
            val theirs = "${tag(key)}:$hash" in AD_KEPT || runCatching { allDebridStatus(key, id) }.getOrNull()?.let {
                it.optLong("downloaded") > 0 || it.optLong("uploadDate") in 1 until System.currentTimeMillis() / 1000 - 120 } == true
            if (!theirs) runCatching { transport.get("$ALL_DEBRID/v4/magnet/delete?agent=$AGENT&id=$id", auth) }
            return null
        }
        return allDebridFiles(key, id)
    }

    internal fun allDebridFiles(key: String, id: Long): List<DebridFile>? {
        val auth = bearer(key)
        val entries = allDebridData(transport.form("POST", "$ALL_DEBRID/v4/magnet/files?agent=$AGENT", auth, listOf("id[]" to id.toString())))
            .optJSONArray("magnets")?.optJSONObject(0)?.optJSONArray("files") ?: return null
        val files = mutableListOf<DebridFile>()
        fun walk(array: JSONArray) {
            for (index in 0 until array.length()) {
                val entry = array.optJSONObject(index) ?: continue
                entry.optJSONArray("e")?.let(::walk)
                val link = entry.optString("l")
                if (link.isNotBlank()) files += DebridFile(files.size.toLong(), entry.optString("n"), entry.optLong("s"), link)
            }
        }
        walk(entries)
        return files.ifEmpty { null }
    }

    /** One entry of a Premiumize cloud folder: a folder to open, or a file with its download link. */
    data class PremiumizeItem(val id: String, val name: String, val folder: Boolean, val size: Long, val link: String)

    /** The Premiumize cloud folder [id] (null: the top folder, where finished transfers land), folders first. */
    fun premiumizeFolder(id: String?): List<PremiumizeItem> {
        val key = keyFor("premiumize").takeIf { it.isNotBlank() } ?: throw IllegalStateException(L10n.tr(R.string.t_connect_a_debrid_service_in_settings, "Connect a debrid service in Settings."))
        val response = json(transport.get(premiumizeUrl("folder/list" + (id?.let { "?id=${Net.encode(it)}" } ?: ""), key), emptyMap()))
        if (response.optString("status") != "success")
            throw IllegalStateException(response.optString("message").ifBlank { L10n.tr(R.string.t_the_debrid_service_returned_an_unreadable, "The debrid service returned an unreadable response.") })
        val content = response.optJSONArray("content") ?: return emptyList()
        return (0 until content.length()).mapNotNull { content.optJSONObject(it) }.mapNotNull { item ->
            val folder = item.optString("type") == "folder"
            val link = item.optString("link")
            if (!folder && !isHttps(link)) return@mapNotNull null
            PremiumizeItem(item.optString("id"), item.optString("name"), folder, item.optLong("size"), link)
        }.sortedWith(compareBy({ !it.folder }, { it.name.lowercase() }))
    }

    /** Premiumize's news server login: the account's customer ID, and its API key as the password. */
    fun premiumizeNewsLogin(): Pair<String, String> {
        val key = credential("premiumize")
        val account = json(transport.get(premiumizeUrl("account/info", key), emptyMap()))
        premiumizeOk(account)
        val customer = account.optString("customer_id")
        check(customer.isNotBlank()) { L10n.tr(R.string.t_the_debrid_service_returned_an_unreadable, "The debrid service returned an unreadable response.") }
        return customer to key
    }

    /** The account's transfers by id: true ready, false still coming in, null failed. */
    fun premiumizeTransfers(): Map<String, Boolean?> = premiumizeList(credential("premiumize")).associate { it.optString("id") to
        when (it.optString("status")) { "finished", "seeding" -> true; in PM_FAILED -> null; else -> false } }

    private fun premiumizeList(key: String): List<JSONObject> {
        val response = json(transport.get(premiumizeUrl("transfer/list", key), emptyMap()))
        premiumizeOk(response)
        val list = response.optJSONArray("transfers") ?: return emptyList()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
    }

    /** Gives Premiumize an NZB file to fetch; returns its transfer id. */
    fun premiumizeAddNzb(nzb: ByteArray, name: String): String {
        require(nzb.isNotEmpty() && nzb.size <= 24 * 1024 * 1024) { "Invalid NZB." }
        val added = json(transport.upload(premiumizeUrl("transfer/create", credential("premiumize")), emptyMap(), "file", "${name.take(150)}.nzb", nzb))
        val id = added.optString("id")
        if (added.optString("status") != "success" || id.isBlank())
            throw ApiException(0, "Premiumize: " + added.optString("message").ifBlank { L10n.tr(R.string.tc_premiumize_couldnt_get_this_release_choose_another_link, "Premiumize couldn't get this release. Choose another link.") }.take(160))
        return id
    }

    /** Waits up to [waitMs] for an NZB's transfer [id], telling [waiting] how far it is; then the files it brought. */
    fun premiumizeNzbFiles(id: String, waitMs: Long, waiting: (String, Int) -> Unit): List<DebridFile> {
        val key = credential("premiumize"); val started = now(); var missed = 0; var polls = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
            // One lost answer, or a transfer that isn't listed yet, isn't the end of it.
            val seen = try { premiumizeList(key).firstOrNull { it.optString("id") == id } }
                catch (error: ApiException) { if (error.code == 401 || error.code == 403 || missed >= 4) throw error; null }
            if (seen == null) {
                if (++missed > 4) throw ApiException(404, L10n.tr(R.string.tc_premiumize_couldnt_get_this_release_choose_another_link, "Premiumize couldn't get this release. Choose another link."))
                pause(2_000); continue
            }
            missed = 0
            val message = seen.optString("message")
            when (seen.optString("status")) {
                "finished", "seeding" -> return premiumizeFiles(seen)
                in PM_FAILED -> throw ApiException(0, L10n.tr(R.string.tc_premiumize_couldnt_get_this_release_choose_another_link, "Premiumize couldn't get this release. Choose another link.") +
                    if (seen.isNull("message") || message.isBlank()) "" else " (${message.take(120)})")
            }
            val percent = ((seen.optDouble("progress", 0.0).takeIf { it.isFinite() } ?: 0.0) * 100).toInt().coerceIn(0, 100)
            when {
                PM_MOVING.containsMatchIn(message) -> waiting(L10n.tr(R.string.tc_moving_to_cloud_x, "%1\$s has it and is moving it to your cloud…", "Premiumize"), 100)
                percent > 0 -> waiting(L10n.tr(R.string.tc_x_is_fetching, "%1\$s is fetching this release · %2\$s%%", "Premiumize", percent), percent)
                else -> waiting(L10n.tr(R.string.tc_waiting_for_x, "Waiting for %1\$s…", "Premiumize"), -1)
            }
            if ((now() - started) / 1_000_000 > waitMs) throw ApiException(0, L10n.tr(R.string.tc_premiumize_is_still_getting_this_release_play_it,
                "Premiumize is still getting this release. Play it with Premiumize again later and it carries on from there."))
            pause(if (++polls < 10) 2_000 else 5_000)
        }
    }

    /** The files of a finished transfer: a folder (with folders in it), or one file on its own. */
    private fun premiumizeFiles(transfer: JSONObject): List<DebridFile> {
        fun id(name: String) = if (transfer.isNull(name)) "" else transfer.optString(name)
        val found = ArrayList<PremiumizeItem>()
        fun read(folder: String, depth: Int) { premiumizeFolder(folder).forEach { if (!it.folder) found += it else if (depth < 3 && found.size < 500) read(it.id, depth + 1) } }
        // A single file lies loose in the top folder (folder_id is empty then, or that folder): only that file is this transfer's.
        val file = id("file_id")
        if (file.isNotBlank()) {
            val item = json(transport.get(premiumizeUrl("item/details?id=${Net.encode(file)}", credential("premiumize")), emptyMap()))
            if (isHttps(item.optString("link"))) found += PremiumizeItem(file, item.optString("name"), false, item.optLong("size"), item.optString("link"))
        } else if (id("folder_id").isNotBlank()) read(id("folder_id"), 0)
        return found.mapIndexed { index, item -> DebridFile(index.toLong(), item.name, item.size, item.link) }
    }

    private fun premiumize(key: String, hash: String): List<DebridFile>? {
        val response = json(transport.form("POST", premiumizeUrl("transfer/directdl", key), emptyMap(), listOf("src" to magnet(hash))))
        // Only "service_unsupported" means not cached. It answers 200 to a refused key or a used-up limit too: say so.
        if (response.optString("status") == "error" && response.optString("code") !in setOf("", "service_unsupported"))
            throw ApiException(if (response.optString("code") == "authentication_failed") 401 else 0, "Premiumize: " + response.optString("message").ifBlank { response.optString("code") }.take(160))
        if (response.optString("status") != "success") return null
        val content = response.optJSONArray("content") ?: return null
        return (0 until content.length()).mapNotNull { content.optJSONObject(it) }.mapIndexed { index, file ->
            DebridFile(index.toLong(), file.optString("path").substringAfterLast('/'), file.optLong("size"), file.optString("link"))
        }.filter { isHttps(it.link) }.ifEmpty { null }
    }

    private fun debridLink(key: String, hash: String): List<DebridFile>? {
        val auth = bearer(key)
        // The bare hash, not a magnet: Debrid-Link then adds the torrent only when it has it cached, so a check never
        // starts a download and has nothing to remove. (Adding again resets "created", so age can't tell whose it is.)
        val response = try {
            json(transport.json("POST", "$DEBRID_LINK/seedbox/add", auth, JSONObject().put("url", hash).put("async", false)))
        } catch (error: ApiException) { if (error.errorKey == NOT_CACHED) return null else throw error }
        if (!response.optBoolean("success")) return null
        val added = response.optJSONObject("value") ?: return null
        val id = added.optString("id")
        // One with many files answers as a single ZIP; asked for by its id, it lists them.
        val value = if (added.optBoolean("isZip") && added.optInt("downloadPercent") == 100 && TORRENT_ID.matches(id)) debridLinkTorrent(id, auth) ?: added else added
        // One the seedbox already holds is answered as it is: still downloading means not ready, and it stays.
        return debridLinkFiles(value)
    }

    /** The seedbox torrent [id]. An id Debrid-Link doesn't know is answered with the whole seedbox: only the one asked for counts. */
    private fun debridLinkTorrent(id: String, auth: Map<String, String>): JSONObject? =
        json(transport.get("$DEBRID_LINK/seedbox/list?ids=$id", auth)).optJSONArray("value")
            ?.let { list -> (0 until list.length()).firstNotNullOfOrNull { at -> list.optJSONObject(at)?.takeIf { it.optString("id") == id } } }

    /**
     * What [identity] can play from a torrent still downloading: a season pack's episode plays once its own file is
     * there, without the rest. Null until every file it could be is ready.
     */
    private fun debridLinkReady(torrent: JSONObject, key: String, source: SourceItem, identity: PlaybackIdentity): PreparedSource.Links? {
        if (torrent.optBoolean("isZip")) return null
        val rows = torrent.optJSONArray("files")?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it) } }.orEmpty()
        val files = rows.mapIndexed { index, file -> DebridFile(index.toLong(), file.optString("name"), file.optLong("size"), file.optString("downloadUrl")) }
        val found = files.takeIf { it.isNotEmpty() }?.let { links("debridlink", key, it, source, identity) } ?: return null
        return found.takeIf { it.files.isNotEmpty() && it.files.all { file -> rows[file.id.toInt()].optInt("downloadPercent") == 100 && isHttps(file.link) } }
    }

    /** A seedbox torrent's files once it is complete, else null. */
    private fun debridLinkFiles(torrent: JSONObject): List<DebridFile>? {
        val files = torrent.optJSONArray("files")?.let { array -> (0 until array.length()).mapNotNull { array.optJSONObject(it) } }.orEmpty()
        val ready = torrent.optInt("downloadPercent") == 100 && files.isNotEmpty() && files.all { isHttps(it.optString("downloadUrl")) }
        return if (!ready) null else files.mapIndexed { index, file -> DebridFile(index.toLong(), file.optString("name"), file.optLong("size"), file.optString("downloadUrl")) }
    }

    /** One look at a download: [ready] when it can play; [peers] null when the service doesn't say; [line] replaces the text. */
    private class Look(val ready: PreparedSource.Links? = null, val percent: Int = -1, val moving: Boolean = false,
                       val peers: Int? = null, val refused: Boolean = false, val line: String? = null)

    /**
     * Downloads [source] on [service] (one of [WAITS]) and waits for it, for as long as it moves, telling [waiting] how
     * far it is (its line, and percent or -1). It stays on the account, also when the wait ends early (throwing from [waiting]).
     */
    fun download(service: String, source: SourceItem, identity: PlaybackIdentity, waiting: (String, Int) -> Unit): PreparedSource.Links {
        val hash = source.infoHash.lowercase(Locale.ROOT)
        require(HASH.matches(hash)) { "This source has no valid torrent hash." }
        val key = credential(service)
        waiting(L10n.tr(R.string.tc_waiting_for_x, "Waiting for %1\$s…", DebridServices.name(service)), -1)
        return when (service) {
            "realdebrid" -> realDebridAdds(source, hash) { realDebridDownload(key, hash, source, identity, waiting) }
            "alldebrid" -> allDebridDownload(key, hash, source, identity, waiting)
            "premiumize" -> premiumizeDownload(key, hash, source, identity, waiting)
            "debridlink" -> debridLinkDownload(key, source, identity, waiting)
            else -> error(L10n.tr(R.string.t_unknown_debrid_service, "Unknown debrid service."))
        }
    }

    fun downloadOnDebridLink(source: SourceItem, identity: PlaybackIdentity, waiting: (String, Int) -> Unit) = download("debridlink", source, identity, waiting)

    /** Looks every [seconds] until the download is ready, fails or stops moving; each second only looks for Back. */
    private fun watch(service: String, hash: String, seconds: Int, waiting: (String, Int) -> Unit, look: () -> Look?): PreparedSource.Links {
        val name = DebridServices.name(service)
        var line = L10n.tr(R.string.tc_waiting_for_x, "Waiting for %1\$s…", name); var percent = -1
        // [movedAt]: last seen moving; [peersAt]: last seen with a peer, or with no peer count in the answer.
        var movedAt = now(); var peersAt = movedAt; var missed = 0; var refused = false
        while (true) {
            val seen = try { look() } catch (error: ApiException) {
                // One lost answer isn't the end of it; being told to slow down is.
                if (error.code in setOf(401, 403, 429) || error.errorKey == "floodDetected" || ++missed > 4) throw error
                null
            }
            if (seen != null) {
                missed = 0
                seen.ready?.let { return it }
                if (seen.percent > percent) {
                    percent = seen.percent.coerceAtMost(100); movedAt = now()
                    if (percent > 0) line = L10n.tr(R.string.tc_x_is_fetching, "%1\$s is fetching this release · %2\$s%%", name, percent)
                }
                seen.line?.let { line = it }
                // A big file on a slow connection can take longer than the limit for one percent: its speed counts too.
                if (seen.moving) movedAt = now()
                if (seen.moving || seen.peers != 0) peersAt = now()
                refused = seen.refused
            }
            // A private torrent finds peers through its tracker alone: with an error there, waiting on brings nothing.
            check(now() - peersAt < if (refused && TorrentFiles.isPrivate(hash)) REFUSED_NANOS else NO_PEERS_NANOS) {
                L10n.tr(R.string.dl_no_peers_x, "%1\$s found no peers for this torrent, so it isn't downloading. Try another link.", name) }
            check(now() - movedAt < STALLED_NANOS) { L10n.tr(R.string.tc_x_not_moving, "%1\$s keeps downloading this, but it isn't moving now. Play it again later.", name) }
            repeat(seconds) { waiting(line, percent); pause(1_000) }
        }
    }

    private fun failed(service: String): Nothing =
        throw IllegalStateException(L10n.tr(R.string.dl_failed_x, "%1\$s couldn't download this torrent. Try another link.", DebridServices.name(service)))
    private fun noVideo(): Nothing =
        throw IllegalStateException(L10n.tr(R.string.t_no_eligible_video_files_are_available, "No eligible video files are available."))

    private fun debridLinkDownload(key: String, source: SourceItem, identity: PlaybackIdentity, waiting: (String, Int) -> Unit): PreparedSource.Links {
        val auth = bearer(key)
        val id = debridLinkAdd(source.infoHash)
        // Every 10 s: asking too often locks the account out for an hour.
        return watch("debridlink", source.infoHash, 10, waiting) {
            debridLinkTorrent(id, auth)?.let { torrent ->
                val ready = debridLinkReady(torrent, key, source, identity)
                // Complete, and still nothing in it for this title.
                if (ready == null && debridLinkFiles(torrent) != null) noVideo()
                Look(ready, torrent.optInt("downloadPercent"), torrent.optLong("downloadSpeed") > 0,
                    torrent.optInt("peersConnected", -1).takeIf { it >= 0 }, torrent.optInt("error") != 0)
            }
        }
    }

    private fun realDebridDownload(key: String, hash: String, source: SourceItem, identity: PlaybackIdentity, waiting: (String, Int) -> Unit): PreparedSource.Links {
        val auth = bearer(key)
        // Already on the account (an earlier wait ended with Back): go on with that one, not a second copy.
        val listed = try {
            val list = JSONArray(transport.get("$REAL_DEBRID/torrents?limit=100", auth))
            (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                .firstOrNull { it.optString("hash").equals(hash, true) && it.optString("status") !in RD_FAILED }?.optString("id")
        } catch (_: org.json.JSONException) { null } catch (error: ApiException) { if (error.code in setOf(401, 403, 429)) throw error; null }
        val id = listed?.takeIf(TORRENT_ID::matches)
            ?: json(transport.form("POST", "$REAL_DEBRID/torrents/addMagnet", auth, listOf("magnet" to Magnets.download(hash, source.trackers)))).optString("id")
        check(TORRENT_ID.matches(id)) { L10n.tr(R.string.t_real_debrid_did_not_accept_this, "Real-Debrid did not accept this link.") }
        var started = false; var wantedIds = emptySet<Long>()
        try {
            return watch("realdebrid", hash, 4, waiting) {
                val info = json(transport.get("$REAL_DEBRID/torrents/info/$id", auth))
                val status = info.optString("status")
                if (status != "magnet_conversion" && status != "waiting_files_selection") started = true
                when (status) {
                    in RD_FAILED -> failed("realdebrid")
                    "waiting_files_selection" -> {
                        // As when playing: every video, so a season pack comes with all its episodes.
                        val all = info.optJSONArray("files") ?: JSONArray()
                        val files = (0 until all.length()).mapNotNull { all.optJSONObject(it) }.map { VideoCandidate(it.optLong("id"), it.optString("path"), it.optLong("bytes")) }
                        val wanted = try { EpisodeFilename.choices(files, source.title, identity) } catch (error: IllegalStateException) { started = true; throw error }
                        wantedIds = wanted.map { it.id }.toSet()
                        transport.form("POST", "$REAL_DEBRID/torrents/selectFiles/$id", auth,
                            listOf("files" to EpisodeFilename.videos(files).ifEmpty { wanted }.joinToString(",") { it.id.toString() }))
                        started = true
                        Look(moving = true)
                    }
                    "downloaded" -> {
                        val files = readyFiles(key, id, info, wantedIds, source, hash) ?: failed("realdebrid")
                        RD_TORRENTS["${tag(key)}:$hash"] = id
                        Look(links("realdebrid", key, files, source, identity) ?: noVideo())
                    }
                    // Its seeders are only told while it reads the magnet or downloads.
                    else -> Look(null, info.optInt("progress"), info.optLong("speed") > 0 || status == "compressing" || status == "uploading",
                        if (status == "downloading" || status == "magnet_conversion") info.optInt("seeders", -1).takeIf { it >= 0 } else null)
                }
            }
        } catch (left: InterruptedException) {
            // Back while Real-Debrid was still reading the magnet: it only starts once its files are chosen, so do that.
            if (!started) kotlin.concurrent.thread(isDaemon = true, name = "rd-start") { runCatching {
                val info = waitFor(60_000, 3_000) { json(transport.get("$REAL_DEBRID/torrents/info/$id", auth)).takeIf { it.optString("status") != "magnet_conversion" } }
                if (info?.optString("status") == "waiting_files_selection")
                    transport.form("POST", "$REAL_DEBRID/torrents/selectFiles/$id", auth, listOf("files" to "all"))
            } }
            throw left
        }
    }

    private fun allDebridDownload(key: String, hash: String, source: SourceItem, identity: PlaybackIdentity, waiting: (String, Int) -> Unit): PreparedSource.Links {
        val id = allDebridKeep(key, hash)
        return watch("alldebrid", hash, 5, waiting) {
            allDebridStatus(key, id)?.let { magnet ->
                val code = magnet.optInt("statusCode"); val size = magnet.optLong("size")
                when {
                    code == 4 -> Look(allDebridFiles(key, id)?.let { links("alldebrid", key, it, source, identity) } ?: noVideo())
                    code > 4 -> failed("alldebrid")
                    // 0 queued, 1 downloading, 2 packing, 3 uploading.
                    else -> Look(null, if (size > 0) (magnet.optLong("downloaded") * 100 / size).toInt() else -1,
                        magnet.optLong("downloadSpeed") > 0 || code >= 2, if (code == 1) magnet.optInt("seeders", -1).takeIf { it >= 0 } else null)
                }
            }
        }
    }

    /** Adds the torrent to AllDebrid for good (a later cache check leaves it alone) and answers its id. */
    private fun allDebridKeep(key: String, hash: String): Long {
        val magnet = allDebridData(transport.form("POST", "$ALL_DEBRID/v4/magnet/upload?agent=$AGENT", bearer(key), listOf("magnets[]" to Magnets.download(hash))))
            .optJSONArray("magnets")?.optJSONObject(0)
        check(magnet != null && !magnet.has("error")) {
            magnet?.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }?.let { "AllDebrid: $it" }
                ?: L10n.tr(R.string.dl_not_taken_x, "%1\$s did not take this torrent.", "AllDebrid")
        }
        AD_KEPT += "${tag(key)}:$hash"
        return magnet.optLong("id")
    }

    private fun allDebridStatus(key: String, id: Long): JSONObject? {
        val data = allDebridData(transport.form("POST", "$ALL_DEBRID/v4.1/magnet/status?agent=$AGENT", bearer(key), listOf("id" to id.toString())))
        return data.optJSONObject("magnets") ?: data.optJSONArray("magnets")
            ?.let { list -> (0 until list.length()).firstNotNullOfOrNull { at -> list.optJSONObject(at)?.takeIf { it.optLong("id") == id } } }
    }

    private fun premiumizeDownload(key: String, hash: String, source: SourceItem, identity: PlaybackIdentity, waiting: (String, Int) -> Unit): PreparedSource.Links {
        val added = json(transport.form("POST", premiumizeUrl("transfer/create", key), emptyMap(), listOf("src" to Magnets.download(hash, source.trackers))))
        val id = added.optString("id")
        fun transfer(): JSONObject? {
            val list = json(transport.get(premiumizeUrl("transfer/list", key), emptyMap())).optJSONArray("transfers") ?: return null
            return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
                .firstOrNull { if (id.isNotBlank()) it.optString("id") == id else it.optString("src").contains(hash, true) }
        }
        // Refused may only mean that the account already has this transfer: then that one is watched.
        if (added.optString("status") != "success") check(transfer() != null) {
            added.optString("message").takeIf { it.isNotBlank() }?.let { "Premiumize: $it" }
                ?: L10n.tr(R.string.dl_not_taken_x, "%1\$s did not take this torrent.", "Premiumize")
        }
        var before = -1.0
        return watch("premiumize", hash, 10, waiting) {
            transfer()?.let { seen ->
                when (seen.optString("status")) {
                    "finished", "seeding" -> Look(premiumize(key, hash)?.let { links("premiumize", key, it, source, identity) })
                    in PM_FAILED -> failed("premiumize")
                    // Progress is a fraction; any change of it is movement. Downloaded, it starts again at 0 for the
                    // move to the cloud ("Moving to cloud", "Uploading file 1 of 1", "File 1 of 1: … uploaded").
                    else -> { val at = seen.optDouble("progress", 0.0).takeIf { it.isFinite() } ?: 0.0
                        val moved = at > before && at > 0; before = at
                        Look(null, (at * 100).toInt(), moved, line = if (PM_MOVING.containsMatchIn(seen.optString("message")))
                            L10n.tr(R.string.tc_moving_to_cloud_x, "%1\$s has it and is moving it to your cloud…", "Premiumize") else null) }
                }
            }
        }
    }

    /**
     * Torrin asks [hashes] in one go (POST /api/availability); each answer says whether Torrin has the torrent ready
     * and, when it has, its files with signed HTTPS links that play as they are. Its Real-Debrid-style cache check
     * always answers "not cached", so it isn't used.
     */
    private fun torrinAvailability(key: String, hashes: List<String>): Map<String, JSONObject> {
        val body = JSONObject().put("hashes", JSONArray(hashes))
        val answer = json(transport.json("POST", "$TORRIN/api/availability", bearer(key), body))
        return answer.keys().asSequence().mapNotNull { hash -> answer.optJSONObject(hash)?.let { hash.lowercase(Locale.ROOT) to it } }.toMap()
    }

    /**
     * Torrin: a torrent it has ready comes with its files' play links straight from the availability answer, so
     * nothing is added to the account. One it doesn't have is left alone (null): no download is started.
     */
    private fun torrin(key: String, hash: String): List<DebridFile>? {
        val entry = torrinAvailability(key, listOf(hash))[hash]?.takeIf { it.optBoolean("available") } ?: return null
        val files = entry.optJSONArray("files") ?: return null
        return (0 until files.length()).mapNotNull { files.optJSONObject(it) }.mapIndexedNotNull { index, file ->
            val link = file.optString("url")
            if (!isHttps(link)) null else DebridFile(index.toLong(), file.optString("file_name"), file.optLong("size"), link)
        }.takeIf { it.isNotEmpty() }
    }

    /**
     * Deepbrid: no cache API, so the magnet is added and read for a few seconds; a cached torrent is
     * "downloaded" at once and lists one short link per file. Those links carry no names and redirect to the file, so
     * each is followed (the key goes only to Deepbrid's own host) to learn its name and size. A torrent that isn't ready,
     * or fails, is removed again unless it was already on the account.
     */
    private fun deepbrid(key: String, hash: String): List<DebridFile>? {
        val auth = bearer(key)
        val had = deepbridIds(auth)
        val added = json(transport.form("POST", "$DEEPBRID/torrents/add", auth, listOf("magnet" to magnet(hash))))
        if (!deepbridOk(added)) return null
        val id = sequenceOf(added.opt("id"), added.optJSONObject("torrent")?.opt("id"))
            .mapNotNull { value -> value?.toString()?.takeIf { it.matches(Regex("[A-Za-z0-9]{1,40}")) && it != "0" } }.firstOrNull()
            ?: return null
        fun remove() { if (id !in had) runCatching { transport.delete("$DEEPBRID/torrents/delete/${Net.encode(id)}", auth) } }
        val links = try {
            waitFor(DEEPBRID_WAIT_MS) {
                val info = json(transport.get("$DEEPBRID/torrents/info?id=${Net.encode(id)}", auth))
                when (info.optString("status")) {
                    "downloaded" -> info.optJSONArray("links")?.let { array -> (0 until array.length()).map { array.optString(it) }.filter(::isHttps) }
                        ?.takeIf { it.isNotEmpty() }
                    "error", "dead", "magnet_error", "virus" -> emptyList()
                    else -> null
                }
            }
        } catch (error: InterruptedException) { remove(); throw error }
        if (links.isNullOrEmpty()) { remove(); return null }
        return links.take(60).mapIndexedNotNull { index, link ->
            transport.follow(link, if (isDeepbridHost(link)) auth else emptyMap())?.let { (url, name, size) -> DebridFile(index.toLong(), name, size, url) }
        }.takeIf { it.isNotEmpty() }
    }

    /**
     * Deepbrid Usenet: uploads an NZB file (never the indexer link) and returns the files Deepbrid serves from it.
     * Deepbrid reads the NZB at once and streams straight out of the archive, so there is no waiting; a file it can't
     * serve that way (missing volumes, a compressed archive) comes without a link and is left out.
     */
    fun deepbridNzb(nzb: ByteArray, name: String): List<DebridFile> {
        val key = credential("deepbrid")
        val response = json(transport.upload("$DEEPBRID/usenet/add", bearer(key), "nzb_file", "${name.take(150)}.nzb", nzb))
        check(deepbridOk(response)) {
            response.optString("message").takeIf { it.isNotBlank() && it != "OK" }?.let { "Deepbrid: $it" }
                ?: L10n.tr(R.string.t_deepbrid_could_not_read_this_nzb, "Deepbrid couldn't read this NZB. Choose another link.")
        }
        val files = response.optJSONArray("files") ?: return emptyList()
        return (0 until files.length()).mapNotNull { files.optJSONObject(it) }.mapIndexedNotNull { index, file ->
            val link = file.optString("download_url")
            if (!isHttps(link)) null else DebridFile(index.toLong(), file.optString("filename"), file.optLong("filesize"), link)
        }
    }

    /** A Deepbrid short link (Usenet or torrent) followed to the file's own address; the key goes only to Deepbrid. */
    fun deepbridFileUrl(link: String): String {
        val key = credential("deepbrid")
        return transport.follow(link, if (isDeepbridHost(link)) bearer(key) else emptyMap())?.first?.takeIf(::isHttps)
            ?: throw IllegalStateException(L10n.tr(R.string.t_deepbrid_did_not_return_a_playable, "Deepbrid did not return a playable link."))
    }

    /**
     * Starts the torrent [hash] downloading on [service] and leaves it there: the viewer asked for it from a link's
     * hold menu, so it plays from that service once it is ready. Nothing is removed afterwards. A private tracker's
     * torrent goes to Debrid-Link from its .torrent; the others take a magnet.
     */
    fun keep(service: String, hash: String) {
        val value = hash.lowercase(Locale.ROOT)
        require(HASH.matches(value)) { "This source has no valid torrent hash." }
        val name = DebridServices.name(service)
        fun refused(message: String?) = message?.takeIf { it.isNotBlank() }?.let { "$name: $it" }
            ?: L10n.tr(R.string.dl_not_taken_x, "%1\$s did not take this torrent.", name)
        when (service) {
            "realdebrid" -> {
                val auth = bearer(credential(service))
                val id = json(transport.form("POST", "$REAL_DEBRID/torrents/addMagnet", auth, listOf("magnet" to Magnets.download(value)))).optString("id")
                check(TORRENT_ID.matches(id)) { refused(null) }
                // Real-Debrid starts once the files are chosen, which it allows after it has read the torrent.
                val info = waitFor(KEEP_WAIT_MS) { json(transport.get("$REAL_DEBRID/torrents/info/$id", auth)).takeIf { it.optString("status") != "magnet_conversion" } }
                    ?: throw IllegalStateException(L10n.tr(R.string.dl_rd_reading, "Real-Debrid is still reading this torrent. Pick its files on real-debrid.com to start it."))
                if (info.optString("status") == "waiting_files_selection")
                    transport.form("POST", "$REAL_DEBRID/torrents/selectFiles/$id", auth, listOf("files" to "all"))
            }
            "alldebrid" -> allDebridKeep(credential(service), value)
            "premiumize" -> {
                val response = json(transport.form("POST", premiumizeUrl("transfer/create", credential(service)), emptyMap(), listOf("src" to Magnets.download(value))))
                check(response.optString("status") == "success") { refused(response.optString("message")) }
            }
            "debridlink" -> debridLinkKeep(value)
            "deepbrid" -> deepbridKeep(value)
            // Torrin answers with the job: ready at once when it already had it, else downloading.
            "torrin" -> json(transport.json("POST", "$TORRIN/api/jobs", bearer(credential(service)), JSONObject().put("magnet", Magnets.download(value))))
            else -> error(L10n.tr(R.string.t_unknown_debrid_service, "Unknown debrid service."))
        }
    }

    /**
     * Adds an uncached torrent to Deepbrid and leaves it downloading there (the viewer asked for it). Playing the link
     * again once Deepbrid has it finds it ready, and it is never removed by a later check because it is the account's.
     */
    fun deepbridKeep(hash: String) {
        val value = hash.lowercase(Locale.ROOT)
        require(HASH.matches(value)) { "This source has no valid torrent hash." }
        val added = json(transport.form("POST", "$DEEPBRID/torrents/add", bearer(credential("deepbrid")), listOf("magnet" to Magnets.download(value))))
        check(deepbridOk(added)) {
            added.optString("message").takeIf { it.isNotBlank() && it != "OK" }?.let { "Deepbrid: $it" }
                ?: L10n.tr(R.string.t_deepbrid_did_not_take_this_torrent, "Deepbrid did not take this torrent.")
        }
    }

    /**
     * A torrent added to the Debrid-Link seedbox (a private tracker's from its .torrent, with the passkey, see
     * [TorrentFiles]) and left there downloading; Debrid-Link seeds it by the account's own settings.
     */
    fun debridLinkKeep(hash: String) { debridLinkAdd(hash) }

    private fun debridLinkAdd(hash: String): String {
        val value = hash.lowercase(Locale.ROOT)
        require(HASH.matches(value)) { "This source has no valid torrent hash." }
        val auth = bearer(credential("debridlink")); val file = TorrentFiles.file(value)
        if (file == null && TorrentFiles.isPrivate(value))
            throw IllegalStateException(L10n.tr(R.string.tz_torrent_file_gone, "This link's .torrent is no longer on this device. Search again and pick it once more."))
        // A public torrent goes by its magnet; one the seedbox already holds is answered as it is, downloading or ready.
        val added = json(if (file != null) transport.upload("$DEBRID_LINK/seedbox/add", auth, "file", "$value.torrent", file)
            else transport.json("POST", "$DEBRID_LINK/seedbox/add", auth, JSONObject().put("url", Magnets.download(value)).put("async", true)))
        check(added.optBoolean("success")) {
            added.optString("error").takeIf { it.isNotBlank() }?.let { "Debrid-Link: $it" }
                ?: L10n.tr(R.string.tz_debridlink_refused, "Debrid-Link did not take this torrent.")
        }
        return added.optJSONObject("value")?.optString("id").orEmpty()
    }

    private fun deepbridIds(auth: Map<String, String>): Set<String> = try {
        val list = json(transport.get("$DEEPBRID/torrents/info", auth))
        list.keys().asSequence().mapNotNull { list.optJSONObject(it)?.opt("id")?.toString() }.toSet()
    } catch (_: Exception) { emptySet() }

    /** Every Deepbrid answer carries "error": 0 (or nothing) on success. */
    private fun deepbridOk(response: JSONObject): Boolean = when (val error = response.opt("error")) {
        null, JSONObject.NULL, "", false -> true
        else -> error.toString().toIntOrNull() == 0
    }

    private fun <T : Any> waitFor(limitMs: Long, everyMs: Long = 300, attempt: () -> T?): T? {
        val deadline = now() + limitMs * 1_000_000
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException(L10n.tr(R.string.t_source_preparation_cancelled, "Source preparation cancelled."))
            attempt()?.let { return it }
            if (now() >= deadline) return null
            // Real-Debrid usually answers on the first or second look; a short wait keeps the start quick.
            pause(everyMs)
        }
    }

    internal fun credential(service: String) = keyFor(service).also { check(it.isNotBlank()) { L10n.tr(R.string.t_connect_x_in_settings_first, "Connect %1\$s in Settings first.", DebridServices.name(service)) } }
    private fun premiumizeUrl(path: String, key: String) = "$PREMIUMIZE/$path${if ('?' in path) "&" else "?"}apikey=${Net.encode(key)}"
    internal fun bearer(key: String) = mapOf("Authorization" to "Bearer $key")
    internal fun json(text: String): JSONObject = try { JSONObject(text) } catch (_: Exception) { throw IllegalStateException(L10n.tr(R.string.t_the_debrid_service_returned_an_unreadable, "The debrid service returned an unreadable response.")) }

    private fun premiumizeOk(response: JSONObject) =
        check(response.optString("status") == "success") { L10n.tr(R.string.t_premiumize_could_not_complete_the_request, "Premiumize could not complete the request. Check your API key and plan.") }

    internal fun allDebridData(text: String): JSONObject {
        val response = json(text)
        check(response.optString("status") == "success") {
            when (response.optJSONObject("error")?.optString("code")) {
                "AUTH_BAD_APIKEY", "AUTH_MISSING_APIKEY" -> "AllDebrid did not accept this API key."
                "AUTH_BLOCKED" -> "AllDebrid blocked this sign-in. Approve it in the email AllDebrid sent you, then try again."
                "MUST_BE_PREMIUM" -> "AllDebrid needs a premium account for this."
                else -> "AllDebrid could not complete the request."
            }
        }
        return response.optJSONObject("data") ?: JSONObject()
    }

    companion object {
        private val PM_FAILED = setOf("error", "timeout", "banned", "deleted")
        private val PM_MOVING = Regex("(?i)^moving to cloud|^uploading file|\\buploaded\\s*$")
        /** Debrid-Link's answer (HTTP 422) to the bare hash of a torrent it doesn't have cached. */
        private const val NOT_CACHED = "notAddTorrent"
        /** A download that hasn't moved for this long isn't waited for any more. */
        private const val STALLED_NANOS = 5 * 60 * 1_000_000_000L
        private const val NO_PEERS_NANOS = 2 * 60 * 1_000_000_000L
        private const val REFUSED_NANOS = 60 * 1_000_000_000L
        /** Services an uncached torrent can be downloaded on with its progress shown, to play when it is there ([download]). */
        val WAITS = setOf("realdebrid", "alldebrid", "premiumize", "debridlink")
        private val RD_FAILED = setOf("magnet_error", "error", "virus", "dead")
        /** Torrents put on AllDebrid to stay (account tag and hash), since the app started. */
        private val AD_KEPT: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val IDS = listOf("realdebrid", "alldebrid", "premiumize", "debridlink", "deepbrid", "torrin")
        /** Services that can only tell whether a link is cached by trying it. */
        val CHECK_ON_PLAY = setOf("realdebrid", "alldebrid", "debridlink", "deepbrid")
        /**
         * How many links a check-on-play attempt tries before giving up, on every service: Real-Debrid refuses all adds
         * on an account for a while after a few new torrents in a row, and Debrid-Link locks out one that asks too often.
         */
        const val CHECK_LIMIT = 3
        const val LOG_TAG = "PovDebrid"
        internal const val REAL_DEBRID = "https://api.real-debrid.com/rest/1.0"
        internal const val ALL_DEBRID = "https://api.alldebrid.com"
        private const val PREMIUMIZE = "https://www.premiumize.me/api"
        internal const val DEBRID_LINK = "https://debrid-link.com/api/v2"
        /** Deepbrid's REST API (key from deepbrid.com/devices, sent as a Bearer token). */
        internal const val DEEPBRID = "https://www.deepbrid.com/api/v1"
        /** Torrin's own API (key "tr_…" from torrin.app/app/settings, sent as a Bearer token). */
        internal const val TORRIN = "https://api.torrin.app"
        /** A cached torrent shows as downloaded within a few seconds of the add. */
        private const val DEEPBRID_WAIT_MS = 6_000L
        /** How long a download started from the hold menu waits for Real-Debrid to read the torrent. */
        private const val KEEP_WAIT_MS = 12_000L
        /** Shared by every LinkDebrids (the app makes a new one per step), for a short time only. */
        private val UNLOCKED: MutableMap<String, Pair<Long, JSONObject>> = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Pair<Long, JSONObject>>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, JSONObject>>?) = size > 20
        })
        private const val UNLOCK_KEEP_NS = 10L * 60 * 1_000_000_000
        /** Real-Debrid torrents made ready by this app, by account tag and hash, for as long as the app runs. */
        private val RD_TORRENTS: MutableMap<String, String> = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, String>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 300
        })
        internal fun isDeepbridHost(link: String) = try {
            java.net.URI(link).host?.lowercase()?.let { it == "deepbrid.com" || it.endsWith(".deepbrid.com") } == true
        } catch (_: Exception) { false }
        internal const val AGENT = "povrajput"
        private val HASH = Regex("[a-f0-9]{40}")
        private val TORRENT_ID = Regex("[A-Za-z0-9_-]{1,64}")
        private fun magnet(hash: String) = "magnet:?xt=urn:btih:$hash"
        private fun tag(key: String) = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        internal fun isHttps(value: String) = try {
            val uri = URI(value); uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null
        } catch (_: Exception) { false }
    }
}

/** Requests go through [Net]; tests replace this with canned responses. */
internal interface LinkTransport {
    fun get(url: String, headers: Map<String, String>): String
    fun delete(url: String, headers: Map<String, String>): String
    fun form(method: String, url: String, headers: Map<String, String>, fields: List<Pair<String, String>>): String
    fun json(method: String, url: String, headers: Map<String, String>, body: JSONObject): String
    /**
     * Follows a short download link's redirects (sending [headers] only to the first host) and returns the final HTTPS
     * address with the file's name and size, or null when it leads nowhere usable. Reads no more than the headers.
     */
    fun follow(url: String, headers: Map<String, String>): Triple<String, String, Long>? = LinkFollower.follow(url, headers)
    /** A form post with one file part (an NZB for Deepbrid). */
    fun upload(url: String, headers: Map<String, String>, field: String, fileName: String, bytes: ByteArray): String =
        Net.multipart(url, emptyMap(), headers, mapOf(field to (fileName to bytes))).toString()

    companion object {
        val NET = object : LinkTransport {
            override fun get(url: String, headers: Map<String, String>) = Net.raw(url, "GET", headers)
            override fun delete(url: String, headers: Map<String, String>) = Net.raw(url, "DELETE", headers)
            override fun form(method: String, url: String, headers: Map<String, String>, fields: List<Pair<String, String>>) = Net.form(url, method, headers, fields)
            override fun json(method: String, url: String, headers: Map<String, String>, body: JSONObject) = Net.raw(url, method, headers, body)
        }
    }
}

data class DebridFile(val id: Long, val name: String, val size: Long, val link: String)

/** Redirect walking for [LinkTransport.follow]: a ranged GET of one byte at each hop, so no file is downloaded. */
internal object LinkFollower {
    private val FILENAME = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)

    fun follow(start: String, headers: Map<String, String>): Triple<String, String, Long>? {
        var address = start
        val firstHost = runCatching { java.net.URL(start).host }.getOrNull() ?: return null
        repeat(10) {
            val url = java.net.URL(address)
            if (url.protocol != "https") return null
            val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 15_000
                setRequestProperty("Range", "bytes=0-0")
                if (url.host == firstHost) headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    address = java.net.URL(url, connection.getHeaderField("Location") ?: return null).toString()
                    return@repeat
                }
                if (code !in 200..299) return null
                val size = connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                    ?: connection.getHeaderField("Content-Length")?.toLongOrNull() ?: 0L
                val named = FILENAME.find(connection.getHeaderField("Content-Disposition").orEmpty())?.groupValues?.get(1)
                val raw = named ?: url.path.substringAfterLast('/')
                val name = runCatching { java.net.URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
                return Triple(address, name.ifBlank { "video" }, size)
            } finally { connection.disconnect() }
        }
        return null
    }
}

/** Real-Debrid is refusing every add on the account for a while (its 451 on names it otherwise takes). */
class RealDebridPausedException(message: String) : IllegalStateException(message)
