package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R
import dev.pov.tv.RarSlice
import dev.pov.tv.usenet.ByteSource
import dev.pov.tv.usenet.Rar
import dev.pov.tv.usenet.UnsupportedSetException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Plays a file-hoster link the viewer gives. A connected debrid service turns it into a
 * direct address; a stored RAR, single or in parts, then plays from inside the archive, without being downloaded first.
 */
internal object HosterLinks {
    /** What the player gets. [service] is the debrid that unlocked it, null when the link was already a direct file. */
    class Playable(val url: String, val name: String, val size: Long, val service: String?, val fromRar: Boolean)

    private class Unlocked(val url: String, val name: String)
    /** The first bytes and facts of an address; [html] when it is a web page. */
    private class Probe(val url: String, val name: String, val size: Long, val head: ByteArray, val html: Boolean, val ranges: Boolean)

    /** Those that give a direct address at once; TorBox copies the file to its own servers first, so it is left out. */
    val SERVICES = listOf("realdebrid", "alldebrid", "debridlink", "premiumize")
    private const val MEGA = "megadebrid"
    private fun name(service: String) = if (service == MEGA) "Mega-Debrid" else DebridServices.name(service)
    private val VIDEO = Regex("(?i)\\.(mkv|mp4|m4v|avi|mov|ts|m2ts|mts|webm|mpg|mpeg|wmv|flv)$")
    private const val MAX_LINKS = 100
    private val FILENAME = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?", RegexOption.IGNORE_CASE)
    private val LINK = Regex("(?i)\\bhttps?://[^\\s\"'<>|]+")

    /** File hosters whose links open a web page, so they need unlocking. Sites that stream directly (Pixeldrain) are left out. */
    private val HOSTERS = mapOf("rapidgator.net" to "Rapidgator", "rg.to" to "Rapidgator", "nitroflare.com" to "Nitroflare", "nitro.download" to "Nitroflare",
        "1fichier.com" to "1fichier", "turbobit.net" to "Turbobit", "turb.to" to "Turbobit", "hitfile.net" to "Hitfile", "katfile.com" to "Katfile",
        "ddownload.com" to "DDownload", "ddl.to" to "DDownload", "mega.nz" to "MEGA", "mediafire.com" to "MediaFire", "uploady.io" to "Uploady",
        "uploadrar.com" to "UploadRAR", "clicknupload.click" to "ClicknUpload", "clicknupload.to" to "ClicknUpload", "filefactory.com" to "FileFactory",
        "k2s.cc" to "Keep2Share", "keep2share.cc" to "Keep2Share", "fboom.me" to "FileBoom", "fikper.com" to "Fikper", "alfafile.net" to "Alfafile",
        "dailyuploads.net" to "DailyUploads", "send.cm" to "Send", "usersdrive.com" to "UsersDrive", "filestore.me" to "Filestore", "mexa.sh" to "MexaShare",
        "wipfiles.net" to "WipFiles", "worldbytez.com" to "WorldBytez", "isra.cloud" to "Isra.cloud", "filespace.com" to "FileSpace", "emload.com" to "Emload",
        "tezfiles.com" to "TezFiles", "drop.download" to "Drop.Download", "file.al" to "File.al", "gigapeta.com" to "GigaPeta", "hexupload.net" to "HexUpload")

    /** The hoster's name for a link to one of its file pages, else null. Its download servers (other subdomains) don't count. */
    fun hosterOf(link: String): String? = runCatching { URI(link).host }.getOrNull()?.lowercase()?.removePrefix("www.")?.let(HOSTERS::get)

    /** Whether any connected service can unlock hoster links. */
    fun ready(store: SecureStore) = MegaDebrid.connected(store) || DebridServices.connected(store).any { it in SERVICES }

    /** Every web link in typed, pasted or shared text, separated by spaces, new lines or "|". */
    fun find(text: String?): List<String> = text?.let { LINK.findAll(it).map { match -> match.value.trimEnd('.', ',', ';', ')', ']') } }?.filter { link ->
        runCatching { URI(link).let { !it.host.isNullOrBlank() && it.userInfo == null } }.getOrDefault(false) }?.distinct()?.take(MAX_LINKS)?.toList().orEmpty()

    /** Blocking: call off the main thread. [step] says what is happening. */
    fun open(store: SecureStore, links: List<String>, step: (String) -> Unit): Playable {
        if (links.size == 1) { val (probe, service) = unlock(store, links[0], step); return playable(probe, service, step) }
        // The parts of one RAR: a few unlocked at a time, so the debrid service isn't flooded.
        step(L10n.tr(R.string.tc_unlocking_x_parts, "Unlocking %1\$s parts…", links.size))
        val done = java.util.concurrent.atomic.AtomicInteger()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            val tasks = links.mapIndexed { index, link -> pool.submit(java.util.concurrent.Callable {
                try { unlock(store, link) {}.also { step(L10n.tr(R.string.tc_unlocked_x_of_x_parts, "Unlocked %1\$s of %2\$s parts…", done.incrementAndGet(), links.size)) } }
                catch (error: Exception) { throw IOException(L10n.tr(R.string.tc_link_x_of_x, "Link %1\$s of %2\$s:", index + 1, links.size) + "\n${error.message}", error) }
            }) }
            val parts = tasks.map { task -> try { task.get() } catch (error: java.util.concurrent.ExecutionException) { throw error.cause as? Exception ?: error } }
            return joined(parts, pool, step)
        } finally { pool.shutdownNow() }
    }

    /** The file behind [link], with the debrid that unlocked it (null for a link that was already a direct file). */
    private fun unlock(store: SecureStore, link: String, step: (String) -> Unit): Pair<Probe, String?> {
        step(L10n.tr(R.string.tc_checking_the_link, "Checking the link…"))
        // Already a direct file: no debrid needed. A known hoster's page never is, so it isn't asked.
        if (hosterOf(link) == null) runCatching { probe(link) }.getOrNull()?.takeIf { !it.html && (isVideo(it) || Rar.isRar(it.head)) }?.let { return it to null }
        val services = DebridServices.connected(store).filter { it in SERVICES } + listOfNotNull(MEGA.takeIf { MegaDebrid.connected(store) })
        check(services.isNotEmpty()) { L10n.tr(R.string.tc_connect_hoster_service_x, "Connect a supported debrid service in Settings → Sources → Debrid services first (%1\$s).", (SERVICES + MEGA).joinToString(", ") { name(it) }) }
        val problems = ArrayList<String>()
        for (service in services) {
            val name = name(service)
            step(L10n.tr(R.string.tc_unlocking_with_x, "Unlocking with %1\$s…", name))
            val unlocked = try { when (service) {
                "realdebrid" -> realDebrid(store, link)
                "alldebrid" -> allDebrid(store, link, step)
                "debridlink" -> debridLink(store, link)
                "premiumize" -> premiumize(store, link)
                else -> MegaDebrid.unlock(store, link).let { (address, title) -> Unlocked(https(address), title) }
            } }
                catch (error: Exception) { problems += "$name: ${error.message ?: L10n.tr(R.string.tc_could_not_unlock_this_link, "could not unlock this link.")}"; continue }
            val probe = try { probe(unlocked.url, unlocked.name) }
                catch (error: Exception) { problems += "$name: " + L10n.tr(R.string.tc_unlocked_file_no_answer, "the unlocked file did not answer (%1\$s).", error.message.orEmpty()); continue }
            if (probe.html) { problems += L10n.tr(R.string.tc_x_returned_a_web_page, "%1\$s returned a web page, not a file.", name); continue }
            return probe to service.takeIf { it != MEGA }
        }
        throw IOException(problems.joinToString("\n"))
    }

    /** A part's place in its set, from its name: part1.rar, part2.rar… or the older .rar, .r00, .r01… Null when it has none. */
    private fun partNumber(name: String): Int? {
        Regex("(?i)\\.part(\\d{1,4})\\.rar$").find(name)?.let { return it.groupValues[1].toInt() }
        Regex("(?i)\\.([r-z])(\\d{2})$").find(name)?.let { return 2 + (it.groupValues[1].lowercase()[0] - 'r') * 100 + it.groupValues[2].toInt() }
        return if (name.endsWith(".rar", ignoreCase = true)) 1 else null
    }

    /** The video spread over a RAR set's parts, given in any order. */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun joined(files: List<Pair<Probe, String?>>, pool: java.util.concurrent.ExecutorService, step: (String) -> Unit): Playable {
        files.firstOrNull { !Rar.isRar(it.first.head) }?.let { throw IOException(L10n.tr(R.string.tc_x_is_not_a_rar_part_several_links, "“%1\$s” is not a RAR part. Several links only work for the parts of one RAR.", it.first.name)) }
        val numbered = files.map { file -> (partNumber(file.first.name) ?: throw IOException(L10n.tr(R.string.tc_cant_tell_which_part_x_is_from_its, "Can't tell which part “%1\$s” is from its name.", file.first.name))) to file.first }.sortedBy { it.first }
        numbered.zipWithNext().firstOrNull { (a, b) -> a.first == b.first }?.let { (a, _) -> throw IOException(L10n.tr(R.string.tc_part_x_is_there_twice_are_these_links, "Part %1\$s is there twice. Are these links from one RAR?", a.first)) }
        val missing = (1..numbered.last().first).filter { number -> numbered.none { it.first == number } }
        if (missing.isNotEmpty()) throw IOException(L10n.tr(R.string.tc_missing_parts_x_paste_the_links_to_all, "Missing parts: %1\$s. Paste the links to all parts.", missing.take(12).joinToString(", ")))
        numbered.firstOrNull { !it.second.ranges || it.second.size <= 0 }?.let { throw IOException(NO_RANGES) }
        step(L10n.tr(R.string.tc_reading_x_rar_parts, "Reading %1\$s RAR parts…", numbered.size))
        val volumes = numbered.map { (number, probe) -> pool.submit(java.util.concurrent.Callable {
            try { RangeSource(probe.url, probe.size).use { Rar.entries(it) } }
            catch (error: UnsupportedSetException) { throw error }
            catch (error: Exception) { throw IOException(L10n.tr(R.string.tc_part_x_could_not_be_read, "Part %1\$s could not be read (%2\$s).", number, error.message.orEmpty()), error) }
        }) }.map { task -> try { task.get() } catch (error: java.util.concurrent.ExecutionException) { throw error.cause as? Exception ?: error } }
        val video = volumes.flatten().filter { VIDEO.containsMatchIn(it.name) }.maxByOrNull { it.unpackedSize } ?: throw UnsupportedSetException(L10n.tr(R.string.tc_there_is_no_video_in_this_rar, "There is no video in this RAR."))
        val pieces = volumes.flatMapIndexed { index, entries -> entries.filter { it.name == video.name }.map { index to it } }
        if (pieces.any { it.second.encrypted }) throw UnsupportedSetException(PASSWORD)
        if (pieces.any { !it.second.stored }) throw UnsupportedSetException(COMPRESSED)
        if (pieces.last().second.splitAfter) throw IOException(L10n.tr(R.string.tc_the_last_part_is_missing_the_video_goes, "The last part is missing: the video goes on after part %1\$s.", numbered.last().first))
        if (pieces.first().second.splitBefore || pieces.sumOf { it.second.packedSize } != video.unpackedSize ||
            pieces.any { (index, piece) -> piece.packedSize <= 0 || piece.dataOffset + piece.packedSize > numbered[index].second.size })
            throw UnsupportedSetException(L10n.tr(R.string.tc_these_parts_dont_fit_together_they_may_be, "These parts don't fit together. They may be damaged or from different RARs."))
        return Playable(RarSlice.mark(pieces.map { (index, piece) -> RarSlice.Piece(numbered[index].second.url, piece.dataOffset, piece.packedSize) }),
            fileName(video), video.unpackedSize, files.firstNotNullOfOrNull { it.second }, true)
    }

    private fun fileName(entry: Rar.Entry) = entry.name.substringAfterLast('/').substringAfterLast('\\')

    private fun realDebrid(store: SecureStore, link: String): Unlocked {
        val headers = mapOf("Authorization" to "Bearer ${store.get(DebridServices.credential("realdebrid"))}")
        val answer = try { JSONObject(Net.form("https://api.real-debrid.com/rest/1.0/unrestrict/link", "POST", headers, listOf("link" to link))) }
        catch (error: ApiException) {
            val key = "${error.errorKey} ${error.message}".lowercase()
            throw IOException(when {
                "hoster_unsupported" in key -> L10n.tr(R.string.tc_does_not_support_this_site, "does not support this site.")
                "hoster_unavailable" in key || "maintenance" in key -> "this site is down on Real-Debrid right now."
                "limit" in key || "traffic" in key -> L10n.tr(R.string.tc_todays_limit_for_this_site_is_used_up, "today's limit for this site is used up.")
                "ip_not_allowed" in key -> "does not allow this internet address."
                "unavailable_file" in key || "file_unavailable" in key -> L10n.tr(R.string.tc_the_file_is_gone_or_not_available, "the file is gone or not available.")
                "infringing" in key -> "refuses this file (copyright filter)."
                error.code == 401 -> L10n.tr(R.string.tc_did_not_accept_your_key_reconnect_it_in, "did not accept your key. Reconnect it in Settings.")
                else -> error.message ?: "error ${error.code}"
            }, error)
        }
        return Unlocked(https(answer.optString("download")), answer.optString("filename"))
    }

    private fun bearer(store: SecureStore, service: String) = mapOf("Authorization" to "Bearer ${store.get(DebridServices.credential(service))}")

    private fun allDebrid(store: SecureStore, link: String, step: (String) -> Unit): Unlocked {
        fun ask(action: String, field: Pair<String, String>): JSONObject {
            val answer = JSONObject(Net.form("https://api.alldebrid.com/v4/link/$action", "POST", bearer(store, "alldebrid"), listOf(field)))
            if (answer.optString("status") != "success") throw IOException(answer.optJSONObject("error").let { error -> when (error?.optString("code")) {
                "LINK_HOST_NOT_SUPPORTED", "LINK_NOT_SUPPORTED" -> L10n.tr(R.string.tc_does_not_support_this_site, "does not support this site.")
                "LINK_DOWN" -> GONE
                "LINK_HOST_UNAVAILABLE", "LINK_HOST_FULL", "LINK_TEMPORARY_UNAVAILABLE", "NO_SERVER" -> L10n.tr(R.string.tc_site_down_on_alldebrid, "this site is not working on AllDebrid right now.")
                "LINK_HOST_LIMIT_REACHED", "LINK_TOO_MANY_DOWNLOADS" -> LIMIT
                "MUST_BE_PREMIUM", "FREE_TRIAL_LIMIT_REACHED" -> L10n.tr(R.string.tc_needs_a_premium_account_for_this, "needs a premium account for this.")
                else -> error?.optString("message")?.takeIf { it.isNotBlank() }?.take(160) ?: L10n.tr(R.string.tc_could_not_unlock_this_link, "could not unlock this link.")
            } })
            return answer.optJSONObject("data") ?: JSONObject()
        }
        val data = ask("unlock", "link" to link); val name = data.optString("filename")
        if (data.optString("link").startsWith("http")) return Unlocked(data.optString("link"), name)
        val delayed = data.optLong("delayed").takeIf { it > 0 } ?: throw IOException("gave no download address.")
        // Some sites take a moment; the service asks for at least five seconds between looks.
        repeat(12) {
            step(L10n.tr(R.string.tc_alldebrid_is_preparing_the_file, "AllDebrid is preparing the file…")); Thread.sleep(5_000)
            val look = ask("delayed", "id" to delayed.toString())
            when (look.optInt("status")) { 2 -> return Unlocked(https(look.optString("link")), name); 3 -> throw IOException("could not prepare this file.") }
        }
        throw IOException(L10n.tr(R.string.tc_is_still_preparing_this_file_try_again_in, "is still preparing this file. Try again in a minute."))
    }

    private fun debridLink(store: SecureStore, link: String): Unlocked {
        val answer = try { JSONObject(Net.form("https://debrid-link.com/api/v2/downloader/add", "POST", bearer(store, "debridlink"), listOf("url" to link))) }
            catch (error: ApiException) { throw IOException(debridLinkProblem(error.errorKey, error.message)) }
        val value = answer.optJSONObject("value") ?: answer.optJSONArray("value")?.optJSONObject(0)
        if (!answer.optBoolean("success") || value == null) throw IOException(debridLinkProblem(answer.optString("error"), answer.optString("error_description")))
        return Unlocked(https(value.optString("downloadUrl")), value.optString("name"))
    }
    private fun debridLinkProblem(key: String, message: String?) = when {
        key == "badToken" -> L10n.tr(R.string.tc_did_not_accept_your_key_reconnect_it_in, "did not accept your key. Reconnect it in Settings.")
        key.startsWith("max") -> LIMIT
        key == "fileNotFound" -> GONE
        else -> message?.takeIf { it.isNotBlank() }?.take(160) ?: key.ifBlank { L10n.tr(R.string.tc_could_not_unlock_this_link, "could not unlock this link.") }
    }

    private fun premiumize(store: SecureStore, link: String): Unlocked {
        val answer = JSONObject(Net.form("https://www.premiumize.me/api/transfer/directdl", "POST", bearer(store, "premiumize"), listOf("src" to link)))
        if (answer.optString("status") != "success") throw IOException(answer.optString("message").ifBlank { L10n.tr(R.string.tc_could_not_unlock_this_link, "could not unlock this link.") }.take(160))
        val file = answer.optJSONArray("content")?.takeIf { it.length() == 1 }?.optJSONObject(0)
        return Unlocked(https(file?.optString("link").orEmpty()), file?.optString("path").orEmpty().substringAfterLast('/'))
    }

    private val GONE get() = L10n.tr(R.string.tc_the_file_is_gone_or_not_available, "the file is gone or not available.")
    private val LIMIT get() = L10n.tr(R.string.tc_todays_limit_for_this_site_is_used_up, "today's limit for this site is used up.")

    private fun https(address: String): String {
        if (!address.startsWith("https://") && !address.startsWith("http://")) throw IOException("gave no download address.")
        return address
    }

    private fun isVideo(probe: Probe): Boolean {
        val b = probe.head
        fun at(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else -1
        val matroska = at(0) == 0x1A && at(1) == 0x45 && at(2) == 0xDF && at(3) == 0xA3
        val mp4 = b.size >= 8 && String(b, 4, 4, Charsets.ISO_8859_1) in setOf("ftyp", "moov", "mdat", "free", "wide")
        val avi = b.size >= 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "AVI "
        val ts = b.size > 188 && at(0) == 0x47 && at(188) == 0x47 || b.size > 196 && at(4) == 0x47 && at(196) == 0x47
        return matroska || mp4 || avi || ts || VIDEO.containsMatchIn(probe.name)
    }

    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    private fun playable(probe: Probe, service: String?, step: (String) -> Unit): Playable {
        if (!Rar.isRar(probe.head)) {
            if (isVideo(probe)) return Playable(probe.url, probe.name, probe.size, service, false)
            val magic = probe.head.take(2).map { it.toInt() and 0xFF }
            throw IOException(when (magic) {
                listOf(0x50, 0x4B) -> L10n.tr(R.string.tc_this_is_a_zip_file_only_videos_and, "This is a ZIP file. Only videos and RAR files can play.")
                listOf(0x37, 0x7A) -> L10n.tr(R.string.tc_this_is_a_7z_file_only_videos_and, "This is a 7z file. Only videos and RAR files can play.")
                else -> L10n.tr(R.string.tc_x_is_not_a_video_or_a_rar, "“%1\$s” is not a video or a RAR file.", probe.name)
            })
        }
        if (!probe.ranges || probe.size <= 0) throw IOException(NO_RANGES)
        step(L10n.tr(R.string.tc_reading_the_rar, "Reading the RAR…"))
        val entries = RangeSource(probe.url, probe.size).use { Rar.entries(it) }
        val video = entries.filter { VIDEO.containsMatchIn(it.name) }.maxByOrNull { it.unpackedSize }
        if (video == null) throw UnsupportedSetException(if (entries.any { it.splitBefore || it.splitAfter }) MULTI_PART else L10n.tr(R.string.tc_there_is_no_video_in_this_rar, "There is no video in this RAR."))
        if (video.encrypted) throw UnsupportedSetException(PASSWORD)
        if (!video.stored) throw UnsupportedSetException(COMPRESSED)
        if (video.splitBefore || video.splitAfter) throw UnsupportedSetException(MULTI_PART)
        if (video.packedSize <= 0 || video.dataOffset + video.packedSize > probe.size) throw UnsupportedSetException(L10n.tr(R.string.tc_this_rar_is_damaged_or_incomplete, "This RAR is damaged or incomplete."))
        return Playable(RarSlice.mark(listOf(RarSlice.Piece(probe.url, video.dataOffset, video.packedSize))), fileName(video), video.packedSize, service, true)
    }

    private val MULTI_PART get() = L10n.tr(R.string.tc_this_is_one_part_of_a_multipart_rar, "This is one part of a multi-part RAR. Paste the links to all its parts together.")
    private val PASSWORD get() = L10n.tr(R.string.tc_this_rar_needs_a_password_which_nabrio_cant, "This RAR needs a password, which Nabrio can't use yet.")
    private val COMPRESSED get() = L10n.tr(R.string.tc_the_video_in_this_rar_is_compressed_so, "The video in this RAR is compressed, so it can't play without extracting it first.")
    private val NO_RANGES get() = L10n.tr(R.string.tc_this_server_cant_jump_inside_the_file_so, "This server can't jump inside the file, so the video in the RAR can't play.")

    private fun connect(address: String, from: Long, to: Long): HttpURLConnection {
        var url = URL(address)
        repeat(8) {
            val connection = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 30_000
                setRequestProperty("Range", "bytes=$from-$to"); setRequestProperty("Accept-Encoding", "identity")
            }
            val code = try { connection.responseCode } catch (error: IOException) { connection.disconnect(); throw error }
            if (code !in 300..399) return connection
            val next = connection.getHeaderField("Location"); connection.disconnect()
            url = URL(url, next ?: throw IOException("Redirect without an address."))
            if (url.protocol != "https" && url.protocol != "http") throw IOException("Unsupported redirect.")
        }
        throw IOException("Too many redirects.")
    }

    private fun probe(address: String, given: String = ""): Probe {
        val connection = connect(address, 0, HEAD - 1L)
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("the server answered $code")
            val head = ByteArray(HEAD); var filled = 0
            connection.inputStream.let { input -> while (filled < HEAD) { val n = input.read(head, filled, HEAD - filled); if (n < 0) break; filled += n } }
            val ranges = code == 206
            val size = if (ranges) connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull() ?: 0L else connection.contentLengthLong.coerceAtLeast(0)
            val raw = given.ifBlank { FILENAME.find(connection.getHeaderField("Content-Disposition").orEmpty())?.groupValues?.get(1)
                ?: connection.url.path.substringAfterLast('/') }
            val name = runCatching { java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw).ifBlank { "Video" }.take(300)
            val html = connection.contentType.orEmpty().contains("html", ignoreCase = true)
            return Probe(address, name, size, head.copyOf(filled), html, ranges)
        } finally { connection.disconnect() }
    }
    private const val HEAD = 512

    /** A file read by range requests, 64 KB at a time: enough for walking a RAR's headers. */
    private class RangeSource(private val address: String, override val size: Long) : ByteSource {
        private var blockAt = -1L
        private var block = ByteArray(0)
        override fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int {
            if (position >= size) return -1
            if (length == 0) return 0
            if (blockAt < 0 || position < blockAt || position >= blockAt + block.size) load(position)
            val at = (position - blockAt).toInt()
            val count = minOf(length, block.size - at)
            System.arraycopy(block, at, target, offset, count)
            return count
        }
        private fun load(position: Long) {
            val want = minOf(BLOCK.toLong(), size - position).toInt()
            val connection = connect(address, position, position + want - 1)
            try {
                if (connection.responseCode != 206) throw IOException(L10n.tr(R.string.tc_this_server_cant_jump_inside_the_file_so, "This server can't jump inside the file, so the video in the RAR can't play."))
                val data = ByteArray(want); var filled = 0
                connection.inputStream.let { input -> while (filled < want) { val n = input.read(data, filled, want - filled); if (n < 0) break; filled += n } }
                if (filled == 0) throw IOException("The server sent nothing.")
                block = data.copyOf(filled); blockAt = position
            } finally { connection.disconnect() }
        }
        override fun close() { block = ByteArray(0); blockAt = -1 }
        private companion object { const val BLOCK = 64 * 1024 }
    }
}
