package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject

/** TorBox v1 API. These methods perform real requests and must run off the UI thread. */
class TorBoxApi internal constructor(
    private val store: TorBoxCredentials,
    private val transport: (String, String, Map<String, String>, JSONObject?) -> JSONObject = Net::json,
    private val elapsedRealtime: () -> Long = SystemClock::elapsedRealtime,
    private val multipart: (String, Map<String, String>, Map<String, String>) -> JSONObject = { url, fields, headers -> Net.multipart(url, fields, headers) },
    /** A form post with file parts (an NZB for TorBox Usenet). */
    private val upload: (String, Map<String, String>, Map<String, String>, Map<String, Pair<String, ByteArray>>) -> JSONObject = Net::multipart,
) {
    constructor(store: SecureStore) : this(object : TorBoxCredentials {
        override fun get(key: String) = store.get(key)
        override fun put(key: String, value: String) { store.put(key, value) }
        override fun remove(key: String) { store.remove(key) }
    })

    private data class Pending(val started: Long, val expiresSeconds: Int, val intervalSeconds: Int,
        val credentialGeneration: Long, var lastPoll: Long = 0)
    private val devices = mutableMapOf<String, Pending>()
    private var authGeneration = 0L

    @Synchronized
    fun startDeviceAuth(): DeviceAuth {
        val (generation, account) = synchronized(authStateLock) { devices.clear(); ++authGeneration to credentialGeneration }
        val started = elapsedRealtime()
        val value = objectData(call("/user/auth/device/start?app=${Net.encode(dev.pov.tv.BuildConfig.APP_NAME)}", authenticated = false))
        val auth = DeviceAuth(
            required(value, "device_code"), value.optString("code", value.optString("user_code")),
            value.optString("verification_url", value.optString("friendly_verification_url")),
            value.optInt("interval", 5).coerceAtLeast(1), value.optInt("expires_in", 600).coerceAtLeast(1)
        )
        if (auth.userCode.isBlank() || !auth.verificationUrl.startsWith("https://")) malformed()
        synchronized(authStateLock) {
            if (generation != authGeneration || account != credentialGeneration) endedSession()
            devices[auth.deviceCode] = Pending(started, auth.expiresSeconds, auth.intervalSeconds, account)
        }
        return auth
    }

    /** Cancel without waiting on a device/token or account-verification network request. */
    fun cancelDeviceAuth(auth: DeviceAuth? = null) {
        synchronized(authStateLock) {
            if (auth == null) { devices.clear(); authGeneration++ }
            else devices.remove(auth.deviceCode)
        }
    }

    /** A late device or API-key verification must not silently undo Disconnect. */
    fun disconnect() = synchronized(authStateLock) {
        devices.clear(); authGeneration++; credentialGeneration++
        store.remove("torbox.token")
    }

    /** False means pending; an expired, declined, or failed authorization is an exception. */
    @Synchronized
    fun pollDeviceAuth(auth: DeviceAuth): Boolean {
        val now = elapsedRealtime()
        val state = synchronized(authStateLock) {
            devices[auth.deviceCode]?.takeIf { it.credentialGeneration == credentialGeneration }
        } ?: endedSession()
        if (now - state.started >= state.expiresSeconds.toLong() * 1000) {
            synchronized(authStateLock) { devices.remove(auth.deviceCode) }
            throw ApiException(410, L10n.tr(R.string.t_the_torbox_linking_code_has_expired, "The TorBox linking code has expired. Start linking again."))
        }
        if (state.lastPoll != 0L && now - state.lastPoll < state.intervalSeconds.toLong() * 1000) return false
        state.lastPoll = now
        val response = try {
            call("/user/auth/device/token", "POST", JSONObject().put("device_code", auth.deviceCode), authenticated = false)
        } catch (e: ApiException) {
            when (e.errorKey) {
                "DEVICE_CODE_NOT_USED", "authorization_pending" -> return false
                "ITEM_NOT_FOUND", "expired_token" -> throw ApiException(410, L10n.tr(R.string.t_the_torbox_linking_code_has_expired, "The TorBox linking code has expired. Start linking again."))
                "DEVICE_CODE_USED" -> throw ApiException(409, L10n.tr(R.string.t_this_torbox_linking_code_has_already, "This TorBox linking code has already been used. Start linking again."))
                else -> throw e
            }
        }
        val token = required(objectData(response), "access_token")
        synchronized(authStateLock) { if (devices[auth.deviceCode] !== state || state.credentialGeneration != credentialGeneration) endedSession() }
        // Verify the token before replacing a working account connection.
        verifyAccount(token)
        synchronized(authStateLock) {
            if (devices[auth.deviceCode] !== state || state.credentialGeneration != credentialGeneration) endedSession()
            saveToken(token)
            credentialGeneration++
            devices.remove(auth.deviceCode)
        }
        return true
    }

    fun setApiKey(key: String) {
        val token = key.trim()
        if (token.isBlank() || token.length > 4096 || token.any { it.isWhitespace() || it.code < 32 }) {
            throw ApiException(0, L10n.tr(R.string.t_enter_a_valid_torbox_api_key, "Enter a valid TorBox API key."))
        }
        val generation = synchronized(authStateLock) { devices.clear(); authGeneration++; ++credentialGeneration }
        verifyAccount(token)
        synchronized(authStateLock) {
            if (generation != credentialGeneration) {
                throw ApiException(401, L10n.tr(R.string.t_the_torbox_connection_changed_while_this, "The TorBox connection changed while this request was running. Try again with the current account."))
            }
            saveToken(token)
        }
    }

    fun account(): JSONObject = verifyAccount(token())

    fun ownsTag(value: String): Boolean = store.get("torbox.token").let { it.isNotBlank() && tag(it) == value }

    /** Cached-only resolution: resolve direct URLs, then remove only a new entry from this request. */
    fun prepareCached(source: SourceItem, identity: PlaybackIdentity, selectedFile: CloudFile? = null,
        progress: (String) -> Unit = {}): PreparedSource.Files = synchronized(cachedLock) {
        val began = elapsedRealtime(); val stages = StringBuilder()
        fun trace(stage: String) { stages.append(" · ").append(stage).append(" at ").append(elapsedRealtime() - began); runCatching { progress(stage) } }
        val key = token()
        val deadline = elapsedRealtime() + 20_000
        val hash = source.infoHash.lowercase()
        require(hash.matches(Regex("[a-f0-9]{40}"))) { "Invalid TorBox source identifier." }
        trace("cache_recheck")
        check(hash in cached(listOf(hash))) { L10n.tr(R.string.t_this_source_is_no_longer_cached, "This source is no longer cached. Refresh sources.") }
        fun current() {
            check(store.get("torbox.token") == key) { L10n.tr(R.string.t_the_torbox_account_changed_select_the, "The TorBox account changed. Select the source again.") }
            check(elapsedRealtime() < deadline) { L10n.tr(R.string.t_torbox_source_preparation_took_too_long, "TorBox source preparation took too long. Refresh sources and try again.") }
        }
        val headers = mapOf("Authorization" to "Bearer $key")
        fun scoped(path: String, method: String = "GET", body: JSONObject? = null): Any? =
            unwrap(transport("$BASE$path", method, headers, body))
        val entries = mutableListOf<JSONObject>()
        val seen = mutableSetOf<Long>()
        var offset = 0
        while (true) {
            current()
            trace("library_snapshot")
            val page = scoped("/torrents/mylist?limit=1000&offset=$offset&bypass_cache=true")
            val items = when (page) { is JSONArray -> page; null, JSONObject.NULL -> JSONArray(); else -> malformed() }
            var added = 0
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                val itemId = item.getLong("id")
                check(itemId >= 0) { L10n.tr(R.string.t_torbox_returned_an_invalid_library_identifier, "TorBox returned an invalid library identifier.") }
                if (seen.add(itemId)) { entries += item; added++ }
            }
            if (items.length() < 1000) break
            check(added > 0) { L10n.tr(R.string.t_could_not_verify_the_complete_torbox, "Could not verify the complete TorBox library. No cached transfer was created.") }
            offset += items.length()
            check(offset < 100_000) { L10n.tr(R.string.t_the_torbox_library_is_too_large, "The TorBox library is too large to verify safely.") }
        }
        val existingIds = entries.map { it.getLong("id") }.toSet()
        val existing = entries.firstOrNull { it.optString("hash").equals(hash, true) }?.getLong("id")
        current()
        trace("cached_entry")
        val id = existing ?: objectData(unwrap(multipart("$BASE/torrents/createtorrent", mapOf(
            "magnet" to "magnet:?xt=urn:btih:$hash", "seed" to "3", "allow_zip" to "false",
            "add_only_if_cached" to "true"
        ), headers))).optLong("torrent_id", -1)
        check(id >= 0) { L10n.tr(R.string.t_torbox_did_not_return_a_torrent, "TorBox did not return a torrent identifier.") }
        val owned = id !in existingIds && existing == null
        // Opening converted: the torrent stays for as long as that plays ([removeConverted] takes it out).
        val convert = wantConverted?.takeIf { it.hash == hash }.also { wantConverted = null }
        var kept = false
        // Still there from a converted video that is open now: it leaves with that one, so it counts as added by Nabrio.
        val noted = store.get(CONVERTED) == "${tag(key)}:$id"
        try {
            trace("cached_files")
            val raw = scoped("/torrents/mylist?id=$id&bypass_cache=true")
            val item = when (raw) {
                is JSONObject -> raw
                is JSONArray -> (0 until raw.length()).mapNotNull { raw.optJSONObject(it) }.firstOrNull { it.optLong("id", -1) == id }
                else -> null
            } ?: throw IllegalStateException(L10n.tr(R.string.t_torbox_did_not_return_the_cached, "TorBox did not return the cached entry. Check your dashboard before retrying."))
            val folder = parseFolder(item, "torrents")
            check(folder.id == id) { L10n.tr(R.string.t_torbox_returned_a_different_transfer, "TorBox returned a different transfer.") }
            check(folder.ready) { L10n.tr(R.string.t_the_cached_source_is_not_ready, "The cached source is not ready. Refresh sources and try again.") }
            current()
            val eligible = EpisodeFilename.choices(folder.files.map { VideoCandidate(it.id, it.name, it.size) }, source.title, identity)
            // Large packs are choices, not a batch download-link request. Resolve one selection.
            val selected = if (selectedFile != null) {
                listOf(eligible.filter { it.name == selectedFile.name && it.size == selectedFile.size }.singleOrNull()
                    ?: throw IllegalStateException(L10n.tr(R.string.t_the_selected_cached_file_changed_or, "The selected cached file changed or is ambiguous. Refresh sources.")))
            } else if (eligible.size == 1) eligible else emptyList()
            // The converted video is asked for while the link is made.
            val early = selected.singleOrNull()?.takeIf { convert != null }?.let { file ->
                val entry = TorBoxFiles.Entry("torrents", id, file.id, if (owned || noted) hash else "", file.name, file.size)
                val track = convert!!.language?.let(::language)?.let { files.sound(entry, it) } ?: 0
                if (owned) keepConverted(id)
                kept = true
                java.util.concurrent.FutureTask { createStream(id, file.id, "torrent", convert.height, track) }
                    .also { Thread(it, "torbox-convert").start() }.let { Early(convert.height, track, it) }
            }
            val urls = selected.associate { file ->
                current()
                trace("cached_link")
                val url = scoped("/torrents/requestdl?token=${Net.encode(key)}&torrent_id=$id&file_id=${file.id}&redirect=false") as? String
                    ?: malformed()
                val uri = try { java.net.URI(url) } catch (_: Exception) { null }
                check(uri != null && uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null) { L10n.tr(R.string.t_torbox_did_not_return_a_secure, "TorBox did not return a secure playback link.") }
                file.id to url
            }
            current()
            if (early != null) urls.values.singleOrNull()?.let { ahead = it to early }
            val choices = if (selectedFile != null) selected else eligible
            selected.forEach { file -> urls[file.id]?.let { url ->
                runCatching { files.remember(url, TorBoxFiles.Entry("torrents", id, file.id, if (owned || noted) hash else "", file.name, file.size)) } } }
            runCatching { dev.pov.tv.DiagLog.i("PovStart") { "torbox link${stages} · done at ${elapsedRealtime() - began} ms" } }
            PreparedSource.Files(folder, choices.map { CloudFile(it.id, it.name, it.size) }, identity,
                EpisodeFilename.preferredId(choices, source.title), urls, tag(key), hash)
        } catch (error: Exception) {
            if (kept) Thread { runCatching { removeConverted() } }.start()
            throw error
        } finally {
            if (owned && !kept) {
                trace("remove_temporary_entry")
                // The captured account is deliberate: never send an old transfer ID to a newly linked account.
                val body = JSONObject().put("torrent_id", id).put("operation", "delete")
                try { scoped("/torrents/controltorrent", "POST", body) }
                catch (_: Exception) {
                    try { scoped("/torrents/controltorrent", "POST", body) }
                    catch (_: Exception) { throw IllegalStateException(L10n.tr(R.string.t_torbox_could_not_remove_the_temporary, "TorBox could not remove the temporary cached entry. Check your dashboard before retrying.")) }
                }
            }
        }
    }

    fun cloud(kind: String): List<CloudFolder> {
        checkKind(kind)
        val result = mutableListOf<CloudFolder>()
        val seen = mutableSetOf<Long>()
        var offset = 0
        while (true) {
            val data = call("/$kind/mylist?limit=1000&offset=$offset&bypass_cache=true")
            val array = when (data) {
                is JSONArray -> data
                JSONObject.NULL, null -> JSONArray()
                else -> malformed()
            }
            var added = 0
            for (i in 0 until array.length()) {
                val item = parseFolder(array.getJSONObject(i), kind)
                if (seen.add(item.id)) { result.add(item); added++ }
            }
            if (array.length() < 1000 || added == 0) break
            offset += array.length()
            if (offset >= 100_000) throw ApiException(0, L10n.tr(R.string.t_this_cloud_library_is_too_large, "This cloud library is too large to load at once."))
        }
        return result
    }

    fun folder(kind: String, id: Long): CloudFolder {
        checkKind(kind)
        require(id >= 0) { "Invalid TorBox folder." }
        val data = call("/$kind/mylist?id=$id&bypass_cache=true")
        val value = when (data) {
            is JSONObject -> data
            is JSONArray -> (0 until data.length()).mapNotNull { data.optJSONObject(it) }.firstOrNull { it.optLong("id", -1) == id }
            else -> null
        } ?: throw ApiException(404, L10n.tr(R.string.t_this_torbox_folder_is_unavailable, "This TorBox folder is unavailable."))
        return parseFolder(value, kind)
    }

    fun streamUrl(kind: String, folderId: Long, fileId: Long): String {
        checkKind(kind)
        require(folderId >= 0 && fileId >= 0) { "Invalid TorBox file." }
        val idKey = when (kind) { "usenet" -> "usenet_id"; "webdl" -> "web_id"; else -> "torrent_id" }
        // TorBox requires the API key in this particular endpoint's query. Never log it.
        val value = call("/$kind/requestdl?token=${Net.encode(token())}&$idKey=$folderId&file_id=$fileId&redirect=false")
        val result = (value as? String).orEmpty()
        if (!result.startsWith("https://")) throw ApiException(0, L10n.tr(R.string.t_torbox_did_not_return_a_secure, "TorBox did not return a secure playback link."))
        runCatching { files.remember(result, TorBoxFiles.Entry(kind, folderId, fileId, "", "", 0L)) }
        return result
    }

    private val files = TorBoxFiles(store)

    /** Whether TorBox could send this link's video converted: it is a file in the viewer's TorBox. */
    fun canConvert(link: String): Boolean = files.find(link) != null

    /** The torrent about to be opened converted, so [prepareCached] keeps it and asks for the converted video at once. */
    fun openConverted(hash: String, height: Int, language: String?) { wantConverted = if (height > 0) Wanted(hash.lowercase(), height, language) else null }

    private class Wanted(val hash: String, val height: Int, val language: String?)
    private class Early(val height: Int, val track: Int, val stream: java.util.concurrent.Future<JSONObject>)

    /** Notes torrent [id] to be taken out later; one still noted from before (its video never opened) goes now. */
    private fun keepConverted(id: Long) {
        val old = store.get(CONVERTED); val new = "${tag(token())}:$id"
        store.put(CONVERTED, new)
        if (old.isNotBlank() && old != new) Thread { runCatching { deleteConverted(old) } }.start()
    }

    private fun createStream(id: Long, fileId: Long, type: String, height: Int, audio: Int): JSONObject = try {
        objectData(call("/stream/createstream?id=$id&file_id=$fileId&type=$type&chosen_audio_index=$audio" +
            "&chosen_resolution_index=${RESOLUTIONS.getValue(height)}&scrobbling_enabled=false"))
    } catch (error: ApiException) {
        if (error.errorKey == "PLAN_RESTRICTED_FEATURE" || error.errorKey == "UPGRADE_REQUIRED")
            throw ApiException(error.code, L10n.tr(R.string.tc_quality_needs_pro, "TorBox changes the quality only with its Pro plan."), error.errorKey)
        // Its own trouble (STREAM_INFO_ERROR: it couldn't read the video's details), in words that say what failed.
        if (error.code in 500..599 || error.errorKey == STREAM_TROUBLE)
            throw ApiException(error.code, L10n.tr(R.string.tc_convert_refused, "TorBox couldn't convert this video."), STREAM_TROUBLE)
        throw error
    }

    /** Settings → Sources → TorBox transcoding: files bigger than this height start converted to it; 0 is off. */
    fun startHeight(): Int = store.get(START_HEIGHT).toIntOrNull()?.takeIf { it in START_HEIGHTS } ?: 0
    fun setStartHeight(height: Int) = store.put(START_HEIGHT, height.toString())

    /** Whether [link] is a TorBox file known (from its name or [name]) to be bigger than [height]. */
    fun biggerThan(link: String, name: String, height: Int): Boolean {
        val file = files.find(link) ?: return false
        return (SourceMetadata.qualityHeight(file.name) ?: SourceMetadata.qualityHeight(name) ?: 0) > height
    }

    /** [audio] of [audios]: the sound track asked for, by its place in the file. */
    data class Converted(val url: String, val audio: Int, val audios: Int, /** How long each step took, for the log. */ val times: String = "")

    /**
     * [link]'s video converted by TorBox to [height] (1080, 720 or 480) with the sound in [audioLanguage] (Pro plan).
     * [track]: that sound's place in the file when the player knows it, so TorBox is asked once instead of twice.
     * A torrent that was only in the library while its link was made is added again; [removeConverted] takes it out.
     */
    fun convert(link: String, height: Int, audioLanguage: String?, track: Int = -1): Converted {
        val entry = files.find(link) ?: throw ApiException(404, L10n.tr(R.string.t_this_torbox_folder_is_unavailable, "This TorBox folder is unavailable."))
        var id = entry.id; var fileId = entry.fileId
        val times = StringBuilder(); var last = elapsedRealtime()
        fun step(name: String) { val now = elapsedRealtime(); times.append(if (times.isEmpty()) "" else " · ").append(name).append(' ').append(now - last).append(" ms"); last = now }
        fun addAgain() {
            id = objectData(unwrap(multipart("$BASE/torrents/createtorrent", mapOf(
                "magnet" to "magnet:?xt=urn:btih:${entry.hash}", "seed" to "3", "allow_zip" to "false", "add_only_if_cached" to "true"),
                authorization()))).optLong("torrent_id", -1)
            if (id < 0) malformed()
            step("added")
            val raw = call("/torrents/mylist?id=$id&bypass_cache=true")
            val item = raw as? JSONObject ?: (raw as? JSONArray)?.let { list -> (0 until list.length()).mapNotNull(list::optJSONObject).firstOrNull { it.optLong("id", -1) == id } } ?: malformed()
            // Made just now: this added it, so it goes afterwards. An older one is the viewer's own (TorBox answers with
            // it instead of adding a second), as is one whose age can't be read.
            if (justAdded(item.optString("created_at"))) keepConverted(id)
            // The same file again, by name and size: its number is TorBox's to give.
            fileId = parseFolder(item, "torrents").files.firstOrNull { it.name == entry.name && it.size == entry.size }?.id
                ?: throw ApiException(404, L10n.tr(R.string.t_this_torbox_folder_is_unavailable, "This TorBox folder is unavailable."))
            step("file")
        }
        val type = when (entry.kind) { "usenet" -> "usenet"; "webdl" -> "webdownload"; else -> "torrent" }
        fun ask(audio: Int): JSONObject = createStream(id, fileId, type, height, audio)
        val wanted = audioLanguage?.let(::language)
        val early = ahead?.takeIf { it.first == link }?.second?.takeIf { it.height == height }
        ahead = null
        // The track the player is on, the one asked for already, the one that was right last time, or the first.
        val first = if (early != null) early.track else if (track >= 0) track else wanted?.let { files.sound(entry, it) } ?: 0
        // A torrent added a moment ago (or just taken out by the play before) can still be "not found": asked again shortly.
        // A big file it hasn't converted before can take TorBox longer than one request may last: asked twice more.
        // Its own trouble with the file may be a hiccup right after adding: asked once more.
        var tries = 0; var slow = 0; var trouble = 0
        var stream: JSONObject
        while (true) {
            try {
                stream = if (early != null && tries == 0) try { early.stream.get() } catch (error: java.util.concurrent.ExecutionException) { throw error.cause ?: error }
                    else { if (entry.hash.isNotEmpty()) addAgain(); ask(first) }
                break
            } catch (error: ApiException) {
                if (error.errorKey == Net.TIMED_OUT && ++slow <= 2) { tries++; step("still preparing"); continue }
                if (error.errorKey == STREAM_TROUBLE && ++trouble <= 1) { tries++; step("refused"); Thread.sleep(1_500); continue }
                if (entry.hash.isEmpty() && early == null || error.code != 404 && error.errorKey != "ITEM_NOT_FOUND" || ++tries >= 4) throw error
                step("not there yet")
                Thread.sleep(1_000L * tries)
            }
        }
        step("stream")
        val audios = stream.optJSONObject("metadata")?.optJSONArray("audios") ?: JSONArray()
        fun spoken(index: Int) = language(audios.optJSONObject(index)?.optString("language").orEmpty())
        val asked = if (first < audios.length()) first else 0
        val audio = if (wanted == null || spoken(asked) == wanted) asked else (0 until audios.length()).firstOrNull { spoken(it) == wanted } ?: asked
        if (wanted != null && spoken(audio) == wanted) runCatching { files.rememberSound(entry, wanted, audio) }
        if (audio != first) { stream = ask(audio); step("sound") }
        val url = stream.optString("hls_url")
        if (!url.startsWith("https://")) throw ApiException(0, L10n.tr(R.string.t_torbox_did_not_return_a_secure, "TorBox did not return a secure playback link."))
        return Converted(url, audio, audios.length(), times.toString())
    }

    /** Takes the torrent [convert] added back out of the library, once its video is no longer playing. */
    fun removeConverted(only: String? = null) {
        val noted = store.get(CONVERTED)
        // [only]: a video that ended takes out its own torrent, never the one the next video just added.
        if (noted.isBlank() || only != null && only != noted) return
        store.remove(CONVERTED)
        deleteConverted(noted)
    }

    /** The torrent [removeConverted] would take out now. */
    fun converted(): String = store.get(CONVERTED)

    private fun deleteConverted(noted: String) {
        val (account, id) = noted.split(':').takeIf { it.size == 2 } ?: return
        // Never an old number sent to a newly linked account.
        if (!ownsTag(account)) return
        call("/torrents/controltorrent", "POST", JSONObject().put("torrent_id", id.toLong()).put("operation", "delete"))
    }

    /** TorBox's time ("2026-12-25T13:48:49Z", UTC) within the last few minutes. */
    private fun justAdded(created: String): Boolean = runCatching {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        kotlin.math.abs(System.currentTimeMillis() - format.parse(created.take(19))!!.time) < 5 * 60_000L
    }.getOrDefault(false)

    /** "en", "eng" and "en-US" as one; blank or unknown gives null. */
    private fun language(code: String): String? {
        val short = code.trim().lowercase().substringBefore('-').takeIf { it.length in 2..3 && it != "und" } ?: return null
        val known = BIBLIOGRAPHIC[short] ?: short
        return runCatching { java.util.Locale(known).isO3Language }.getOrNull()?.takeIf { it.isNotBlank() } ?: known
    }

    fun cached(hashes: List<String>): Set<String> {
        val normalized = hashes.map { it.lowercase() }.distinct()
        if (normalized.any { !it.matches(Regex("[a-f0-9]{40}|[a-f0-9]{64}")) }) {
            throw ApiException(0, L10n.tr(R.string.t_a_source_contains_an_invalid_torrent, "A source contains an invalid torrent identifier."))
        }
        val result = mutableSetOf<String>()
        normalized.chunked(100).forEach { batch ->
            val value = call("/torrents/checkcached?format=list&list_files=false", "POST", JSONObject().put("hashes", JSONArray(batch)))
            when (value) {
                is JSONArray -> for (i in 0 until value.length()) {
                    val entry = value.optJSONObject(i)
                    val hash = entry?.optString("hash")?.lowercase() ?: value.optString(i).lowercase()
                    if (hash in batch) result.add(hash)
                }
                is JSONObject -> value.keys().forEach { hash -> if (hash.lowercase() in batch) result.add(hash.lowercase()) }
                JSONObject.NULL, null -> Unit
                else -> malformed()
            }
        }
        return result
    }

    /** Adds only the selected source. No torrent is created merely by browsing results. */
    fun addMagnet(hash: String): Long {
        val value = hash.trim()
        if (!value.matches(Regex("[A-Fa-f0-9]{40}|[A-Za-z2-7]{32}"))) {
            throw ApiException(0, L10n.tr(R.string.t_a_source_contains_an_invalid_torrent, "A source contains an invalid torrent identifier."))
        }
        // A private tracker's torrent (Torznab, see TorrentFiles): its .torrent, which carries the passkey; a hash alone
        // would find no peers there. Seed "2" (always) so the tracker's seeding rules are met as far as TorBox can.
        val file = TorrentFiles.file(value)
        if (file == null && TorrentFiles.isPrivate(value))
            throw ApiException(0, L10n.tr(R.string.tz_torrent_file_gone, "This link's .torrent is no longer on this device. Search again and pick it once more."))
        val response = if (file != null) upload("$BASE/torrents/createtorrent", mapOf("seed" to "2", "allow_zip" to "false"),
            authorization(), mapOf("file" to ("${value.lowercase()}.torrent" to file)))
        else multipart("$BASE/torrents/createtorrent", mapOf(
            "magnet" to "magnet:?xt=urn:btih:$value", "seed" to "3", "allow_zip" to "false"
        ), authorization())
        val data = objectData(unwrap(response))
        return data.optLong("torrent_id", -1).takeIf { it >= 0 }
            ?: throw ApiException(0, L10n.tr(R.string.t_torbox_did_not_return_a_torrent, "TorBox did not return a torrent identifier."))
    }

    /**
     * Which of these Usenet hashes (MD5, see [TorBoxUsenet.hashes]) TorBox already has. Its cache is shared: a release
     * any TorBox user has fetched counts, matched by the NZB's own message IDs.
     */
    fun usenetCached(hashes: List<String>): Set<String> {
        val wanted = hashes.map { it.lowercase() }.filter { it.matches(Regex("[a-f0-9]{32}")) }.distinct()
        val result = mutableSetOf<String>()
        wanted.chunked(100).forEach { batch ->
            when (val value = call("/usenet/checkcached?format=object&list_files=false", "POST", JSONObject().put("hashes", JSONArray(batch)))) {
                is JSONObject -> value.keys().forEach { hash -> if (hash.lowercase() in batch && value.opt(hash) != null && value.opt(hash) != JSONObject.NULL) result.add(hash.lowercase()) }
                is JSONArray -> for (i in 0 until value.length()) {
                    val hash = (value.optJSONObject(i)?.optString("hash") ?: value.optString(i)).lowercase()
                    if (hash in batch) result.add(hash)
                }
                JSONObject.NULL, null -> Unit
                else -> malformed()
            }
        }
        return result
    }

    /**
     * Uploads an NZB file (the bytes, never the indexer link, so the indexer's API key stays on this device) and returns
     * TorBox's Usenet download id. [onlyIfCached] attaches it only when TorBox has it already (else the error's key is
     * [NOT_CACHED]). [password] opens a protected archive. TorBox takes 60 of these an hour.
     */
    fun addNzb(nzb: ByteArray, name: String, onlyIfCached: Boolean = false, password: String? = null): Long {
        require(nzb.isNotEmpty() && nzb.size <= 24 * 1024 * 1024) { "Invalid NZB." }
        val fields = buildMap {
            // TorBox refuses names of 200 characters or more, and empty ones.
            name.trim().take(190).takeIf { it.isNotBlank() }?.let { put("name", it) }
            put("post_processing", "-1")
            password?.takeIf { it.isNotBlank() }?.let { put("password", it) }
            if (onlyIfCached) put("add_only_if_cached", "true")
        }
        val data = try {
            unwrap(upload("$BASE/usenet/createusenetdownload", fields, authorization(), mapOf("file" to ("${name.take(150)}.nzb" to nzb))))
        } catch (error: ApiException) { throw usenetProblem(error) }
        val id = (data as? JSONObject)?.let { value ->
            listOf("usenetdownload_id", "usenet_id", "id").firstNotNullOfOrNull { key -> value.optLong(key, -1).takeIf { it >= 0 } }
        }
        return id ?: throw ApiException(0, L10n.tr(R.string.t_torbox_did_not_return_a_usenet_download, "TorBox did not return a Usenet download."))
    }

    /** TorBox's reasons for refusing an NZB, in plain words (its answers come as HTTP errors with a key). */
    private fun usenetProblem(error: ApiException): ApiException {
        val message = when (error.errorKey) {
            "PLAN_RESTRICTED_FEATURE", "UPGRADE_REQUIRED" -> L10n.tr(R.string.tc_torbox_plays_usenet_only_with_the_pro_plan, "TorBox plays Usenet only with the Pro plan.")
            "RATE_LIMIT_EXCEEDED" -> L10n.tr(R.string.tc_torbox_takes_60_usenet_releases_an_hour_try, "TorBox takes 60 Usenet releases an hour. Try again later.")
            "ACTIVE_LIMIT" -> L10n.tr(R.string.tc_torbox_is_already_fetching_as_many_downloads_as, "TorBox is already fetching as many downloads as your plan allows. Try again when one is done.")
            "MONTHLY_LIMIT", "COOLDOWN_LIMIT", "DAILY_BANDWIDTH_LIMIT_EXCEEDED" -> L10n.tr(R.string.tc_your_torbox_account_has_reached_its_limit_for, "Your TorBox account has reached its limit for now.")
            "DOWNLOAD_TOO_LARGE" -> L10n.tr(R.string.tc_this_release_is_too_large_for_your_torbox, "This release is too large for your TorBox plan.")
            "BOZO_NZB" -> L10n.tr(R.string.tc_torbox_couldnt_read_this_nzb_choose_another_link, "TorBox couldn't read this NZB. Choose another link.")
            "ITEM_NOT_ALLOWED" -> L10n.tr(R.string.tc_torbox_doesnt_allow_this_release_choose_another_link, "TorBox doesn't allow this release. Choose another link.")
            "NO_SERVERS_AVAILABLE_ERROR" -> L10n.tr(R.string.tc_torbox_has_no_free_usenet_server_at_the, "TorBox has no free Usenet server at the moment. Try again shortly.")
            else -> return error
        }
        return ApiException(0, message, error.errorKey, error.retryAfterSeconds)
    }

    /** One of the account's Usenet downloads as TorBox reports it (state, progress, files), or null when it's gone. */
    fun usenetJob(id: Long): JSONObject? {
        require(id >= 0)
        return try { call("/usenet/myitem?id=$id&bypass_cache=true") as? JSONObject }
            catch (error: ApiException) { if (error.code == 404) null else throw error }
    }

    /** One of TorBox's CDN regions ("indi", "erth"…), its server, a test file on it, and whether it is the closest. */
    class CdnRegion(val code: String, val server: String, val testUrl: String, val closest: Boolean)

    /**
     * TorBox's CDN regions as TorBox lists them now (its speed-test route, which needs no account): the only values the
     * account's CDN setting takes ("any available CDN", per TorBox's API).
     */
    fun cdnRegions(): List<CdnRegion> {
        val list = call("/speedtest", authenticated = false) as? JSONArray ?: malformed()
        return (0 until list.length()).mapNotNull { list.optJSONObject(it) }.mapNotNull { item ->
            val code = item.optString("region").takeIf { it.matches(Regex("[a-z0-9_-]{2,16}")) } ?: return@mapNotNull null
            val url = item.optString("url").takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            CdnRegion(code, item.optString("name"), url, item.optBoolean("closest"))
        }.distinctBy { it.code }
    }

    /** The account's CDN setting (TorBox website → Settings → CDN selection): a region code, or null for TorBox's own pick. */
    fun cdn(): String? = (objectData(call("/user/me?settings=true")).optJSONObject("settings")?.opt("cdn_selection") as? String)
        ?.takeIf { it.isNotBlank() && it != AUTO_CDN }

    /**
     * Changes the account's CDN setting through TorBox's own settings call (as its website does); null lets TorBox pick.
     * True when TorBox then reports the new value.
     */
    fun setCdn(code: String?): Boolean {
        // torbox.app's own value for its "Auto" choice is "auto" (null isn't taken).
        call("/user/settings/editsettings", "PUT", JSONObject().put("cdn_selection", code ?: AUTO_CDN))
        return cdn() == code
    }

    /** The account's login for TorBox's own news server. [password] is empty when TorBox no longer shows it. */
    class NewsLogin(val user: String, val password: String)

    /**
     * The news server login (Pro plan). TorBox makes the account on the first request and shows its password only in that
     * answer; later ones give "********". [newPassword] makes a new one, so the viewer's other Usenet apps need it too:
     * only ever on their own choice.
     */
    fun newsServerLogin(newPassword: Boolean = false): NewsLogin {
        val data = try {
            objectData(if (newPassword) call("/usenet/provider/account/resetpw", "POST") else call("/usenet/provider/account"))
        } catch (error: ApiException) {
            if (error.errorKey == "PLAN_RESTRICTED_FEATURE") throw ApiException(error.code, L10n.tr(R.string.tc_torboxs_news_server_needs_the_pro_plan, "TorBox's news server needs the Pro plan."), error.errorKey)
            throw error
        }
        val password = data.optString("password").takeUnless { data.isNull("password") || it.all { c -> c == '*' } }.orEmpty()
        if (newPassword && password.isEmpty()) malformed()
        return NewsLogin(required(data, "username"), password)
    }

    /** The beta news server's login: the account's email, and its key as the password. */
    fun betaNewsLogin(): NewsLogin {
        val account = account()
        if (account.optInt("plan", 2) != 2) throw ApiException(0, L10n.tr(R.string.tc_torboxs_news_server_needs_the_pro_plan, "TorBox's news server needs the Pro plan."))
        return NewsLogin(required(account, "email"), token())
    }

    /** Keeps the key, and gives it to the beta news server where that used the one before. */
    private fun saveToken(token: String) {
        val old = store.get("torbox.token")
        store.put("torbox.token", token)
        runCatching { val config = NewsProviders(store::get, store::put); NewsProviders.withNewTorBoxKey(config.load(), old, token)?.let(config::save) }
    }

    private fun verifyAccount(token: String): JSONObject = objectData(unwrap(transport("$BASE/user/me", "GET", mapOf("Authorization" to "Bearer $token"), null)))

    private fun token(): String = store.get("torbox.token").takeIf { it.isNotBlank() }
        ?: throw ApiException(401, L10n.tr(R.string.t_connect_your_torbox_account_first, "Connect your TorBox account first."))

    private fun authorization(): Map<String, String> = mapOf("Authorization" to "Bearer ${token()}")

    private fun call(path: String, method: String = "GET", body: JSONObject? = null, authenticated: Boolean = true): Any? =
        unwrap(transport("$BASE$path", method, if (authenticated) authorization() else emptyMap(), body))

    private fun unwrap(json: JSONObject): Any? {
        if (!json.optBoolean("success", false)) {
            val error = json.optString("error").takeIf { it.matches(Regex("[A-Za-z0-9_]{1,80}")) }.orEmpty()
            val message = when (error) {
                "DEVICE_CODE_NOT_USED" -> "Waiting for TorBox authorization."
                "ITEM_NOT_FOUND" -> "The requested TorBox item is unavailable."
                "BAD_TOKEN", "AUTH_ERROR", "UNAUTHORIZED" -> "Connect your TorBox account again."
                "DOWNLOAD_TOO_LARGE", "ACTIVE_LIMIT", "MONTHLY_LIMIT" -> "Your TorBox account limit prevents this request."
                else -> "TorBox could not complete this request."
            }
            throw ApiException(0, message, error)
        }
        return json.opt("data")
    }

    private fun objectData(value: Any?): JSONObject = value as? JSONObject ?: malformed()
    private fun required(value: JSONObject, key: String): String = value.optString(key).takeIf { it.isNotBlank() } ?: malformed()
    private fun checkKind(kind: String) { require(kind in setOf("torrents", "usenet", "webdl")) { "Invalid TorBox library type." } }
    private fun malformed(): Nothing = throw ApiException(0, L10n.tr(R.string.t_torbox_returned_an_unreadable_response, "TorBox returned an unreadable response."))
    private fun endedSession(): Nothing = throw ApiException(410, L10n.tr(R.string.t_this_torbox_linking_session_has_ended, "This TorBox linking session has ended. Choose Connect TorBox to get a new code."))

    internal fun parseFolder(value: JSONObject, kind: String): CloudFolder {
        val id = value.optLong("id", -1)
        if (id < 0) malformed()
        val files = value.optJSONArray("files") ?: JSONArray()
        val parsed = (0 until files.length()).mapNotNull { index ->
            files.optJSONObject(index)?.let { item ->
                val fileId = item.optLong("id", -1)
                if (fileId < 0) null else CloudFile(fileId,
                    item.optString("short_name", item.optString("name", "File ${fileId}")), item.optLong("size"))
            }
        }
        val ready = value.optBoolean("download_finished", false) && value.optBoolean("download_present", true)
        return CloudFolder(id, kind, value.optString("name", "Download $id"), ready, parsed,
            value.optDouble("progress", -1.0).takeIf { it >= 0 }?.let { (it * 100).toInt().coerceIn(0, 100) } ?: -1)
    }

    companion object {
        /** TorBox's names for its regions (support article "TorBox CDN (Hyperdrive)"); others show their code. */
        private val NAMES = mapOf("erth" to "Cloudflare (global)", "hare" to "BunnyCDN (global)", "earth" to "Earth",
            "wnam" to "US West", "enam" to "US East", "cnam" to "US Central", "snam" to "US South", "latm" to "Latin America",
            "ecan" to "Canada East",
            "apac" to "Asia Pacific", "soce" to "South Oceania", "indi" to "India", "japn" to "Japan",
            "weur" to "West Europe", "neur" to "North Europe", "ceur" to "Central Europe", "seur" to "South Europe",
            "nord" to "Norway", "slav" to "Ukraine", "safr" to "South Africa", "meas" to "Middle East")

        fun cdnName(code: String): String = NAMES[code] ?: code.uppercase()

        /** The account setting's value for TorBox picking the server itself (as torbox.app saves it). */
        const val AUTO_CDN = "auto"

        /** TorBox's error key when something asked for "only if cached" isn't cached. */
        const val NOT_CACHED = "DOWNLOAD_NOT_CACHED"

        /**
         * This device's download speed from a TorBox test file (bits per second): up to 12 MB or 6 s, timed from the
         * first byte so the connection's set-up isn't counted. -1 when it doesn't answer.
         */
        fun measureSpeed(url: String): Long = try {
            val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            connection.connectTimeout = 5_000; connection.readTimeout = 5_000
            connection.setRequestProperty("Range", "bytes=0-${12L * 1024 * 1024 - 1}")
            try {
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    if (input.read(buffer) < 0) return@use -1L
                    val started = System.nanoTime()
                    var read = 0L
                    while (System.nanoTime() - started < 6_000_000_000L) {
                        val n = input.read(buffer); if (n < 0) break; read += n
                    }
                    val seconds = (System.nanoTime() - started) / 1e9
                    if (read <= 0 || seconds <= 0.05) -1L else (read * 8 / seconds).toLong()
                }
            } finally { connection.disconnect() }
        } catch (_: Exception) { -1L }

        private const val BASE = "https://api.torbox.app/v1/api"
        /** The torrent added for a converted video: "<account>:<id>". */
        private const val START_HEIGHT = "torbox.start_height"
        val START_HEIGHTS = listOf(0, 1080, 720)
        private const val CONVERTED = "torbox.converted"
        @Volatile private var wantConverted: Wanted? = null
        /** The converted video already asked for, with the link it belongs to. */
        private const val STREAM_TROUBLE = "STREAM_INFO_ERROR"
        @Volatile private var ahead: Pair<String, Early>? = null
        /** TorBox's numbers for the picture heights the player offers. */
        private val RESOLUTIONS = mapOf(480 to 3, 720 to 4, 1080 to 5)
        /** The other three-letter codes video files use. */
        private val BIBLIOGRAPHIC = mapOf("fre" to "fra", "ger" to "deu", "dut" to "nld", "chi" to "zho", "cze" to "ces", "gre" to "ell",
            "rum" to "ron", "slo" to "slk", "per" to "fas", "may" to "msa", "ice" to "isl", "alb" to "sqi", "arm" to "hye", "baq" to "eus",
            "bur" to "mya", "geo" to "kat", "mac" to "mkd", "tib" to "bod", "wel" to "cym")
        private val authStateLock = Any()
        private var credentialGeneration = 0L
        private val cachedLock = Any()
        private fun tag(key: String) = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }
}

/** Narrow adapter permits offline authorization tests without Android Keystore. */
internal interface TorBoxCredentials {
    fun get(key: String): String
    fun put(key: String, value: String)
    fun remove(key: String) { put(key, "") }
}
