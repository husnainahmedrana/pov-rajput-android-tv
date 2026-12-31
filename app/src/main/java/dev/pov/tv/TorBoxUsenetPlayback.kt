package dev.pov.tv

import dev.pov.tv.data.ApiException
import dev.pov.tv.data.SecureStore
import dev.pov.tv.data.TorBoxApi
import dev.pov.tv.data.TorBoxUsenet
import dev.pov.tv.data.UsenetLinks
import dev.pov.tv.usenet.Nzb
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * TorBox Usenet (Settings → Sources → Usenet, TorBox Pro): an indexer's link plays from TorBox.
 *
 * On play ([prepare]): the NZB is fetched by Nabrio (device cache first; otherwise one grab, with the viewer's own
 * headers such as SABnzbd's), TorBox is asked whether it has the release, and the NZB file is attached (at once when
 * cached) or uploaded to be fetched. Nabrio then waits, showing TorBox's progress, until the download is ready, and
 * plays the biggest video in it from TorBox's servers.
 *
 * Before play ([checkKnown]): links whose NZB this device already has, and their indexer links, are checked without
 * spending a grab; the cached ones get a CACHED · TORBOX USENET badge.
 */
internal object TorBoxUsenetPlayback {
    /** TorBox Usenet is on and TorBox is connected: Usenet links show TORBOX USENET and play through TorBox. */
    @Volatile var active = false
        private set
    /** Usenet links play through Deepbrid instead (chosen in Settings and Deepbrid connected). */
    @Volatile var deepbrid = false
        private set
    /** Usenet links play through Offcloud (chosen, or connected without any news provider). */
    @Volatile var offcloud = false
        private set
    /** Usenet links play through Premiumize (chosen in Settings), which fetches every release first. */
    @Volatile var premiumize = false
        private set
    private val cached = ConcurrentHashMap.newKeySet<String>()

    fun refresh(store: SecureStore, connected: List<String>) {
        val route = dev.pov.tv.data.UsenetRoute.playsWith(store)
        offcloud = route == dev.pov.tv.data.UsenetRoute.OFFCLOUD
        active = route == dev.pov.tv.data.UsenetRoute.TORBOX && "torbox" in connected
        deepbrid = route == dev.pov.tv.data.UsenetRoute.DEEPBRID && "deepbrid" in connected
        premiumize = route == dev.pov.tv.data.UsenetRoute.PREMIUMIZE
    }

    /**
     * Deepbrid Usenet: the NZB (fetched by Nabrio with the viewer's headers) is uploaded to Deepbrid, which serves the
     * files out of the archive at once; the biggest video plays.
     */
    fun prepareDeepbrid(address: String, name: String, store: SecureStore, cache: File?, progress: (String) -> Unit): String {
        progress(L10n.tr(R.string.t_getting_the_nzb, "Getting the NZB…"))
        val nzb = UsenetPlayback.nzbFor(address, store, cache)
        progress(L10n.tr(R.string.t_sending_it_to_deepbrid, "Sending it to Deepbrid…"))
        val links = dev.pov.tv.data.LinkDebrids(store)
        val files = links.deepbridNzb(nzb.toByteArray(Charsets.UTF_8), name)
        val file = TorBoxUsenet.pickFile(files.map { dev.pov.tv.data.CloudFile(it.id, it.name, it.size) }, UsenetLinks.episode(address))
            ?: throw ApiException(0, L10n.tr(R.string.t_deepbrid_found_no_playable_video, "Deepbrid found no playable video in this release (it may be compressed or incomplete). Choose another link."))
        return links.deepbridFileUrl(files.first { it.id == file.id }.link)
    }

    /** Hold OK on a Usenet link → Offcloud: the NZB file is uploaded and the biggest video plays once Offcloud has it. */
    fun prepareOffcloud(address: String, name: String, store: SecureStore, cache: File?, progress: (String) -> Unit): String {
        val api = dev.pov.tv.data.OffcloudApi(store)
        progress(L10n.tr(R.string.tc_checking_offcloud, "Checking Offcloud…"))
        // Uploaded before and ready: no NZB, no upload.
        val files = api.readyFiles(linkKey(address), name) ?: run {
            progress(L10n.tr(R.string.t_getting_the_nzb, "Getting the NZB…"))
            val nzb = UsenetPlayback.nzbFor(address, store, cache)
            progress(L10n.tr(R.string.tc_checking_offcloud, "Checking Offcloud…"))
            api.nzbFiles(nzb.toByteArray(Charsets.UTF_8), name, hashesOf(nzb, address).first(), linkKey(address), WAIT_MS,
                sending = { progress(L10n.tr(R.string.tc_sending_the_nzb_to_offcloud, "Sending the NZB to Offcloud…")) }) { passed ->
                val seconds = passed / 1000
                progress(L10n.tr(R.string.tc_waiting_for_offcloud_to_cache_this_file, "Waiting for Offcloud to cache this file") + " · " + if (seconds < 60) "$seconds s" else "${seconds / 60} min ${seconds % 60} s") }
        }
        dev.pov.tv.data.Newznab.log("Offcloud NZB: ${files.size} files (${files.map { it.name.substringAfterLast('.', "").take(5) }.distinct().take(8)})")
        val playable = files.filterNot { NOT_VIDEO.containsMatchIn(it.name) }
        val file = TorBoxUsenet.pickFile(playable.map { dev.pov.tv.data.CloudFile(it.id, it.name, it.size) }, UsenetLinks.episode(address))
            ?: throw ApiException(0, L10n.tr(R.string.tc_offcloud_found_no_playable_video_in_this_release, "Offcloud found no playable video in this release. Choose another link."))
        ready += address
        return playable.first { it.id == file.id }.url
    }
    /** Premiumize Usenet: the NZB file is uploaded and the biggest video plays once Premiumize has fetched it. */
    fun preparePremiumize(address: String, name: String, store: SecureStore, cache: File?, progress: (String) -> Unit, fetching: (String, Int) -> Unit): String {
        val links = dev.pov.tv.data.LinkDebrids(store)
        val id = premiumizeAdd(address, name, store, links, cache, progress)
        val files = try { links.premiumizeNzbFiles(id, WAIT_MS, fetching) }
            // Gone or failed: the next try sends it again.
            catch (error: ApiException) { if (error.code == 404) forgetJob(address, store, PM_JOBS); throw error }
        dev.pov.tv.data.Newznab.log("Premiumize NZB: ${files.size} files (${files.map { it.name.substringAfterLast('.', "").take(5) }.distinct().take(8)})")
        val playable = files.filterNot { NOT_VIDEO.containsMatchIn(it.name) }
        val file = TorBoxUsenet.pickFile(playable.map { dev.pov.tv.data.CloudFile(it.id, it.name, it.size) }, UsenetLinks.episode(address))
            ?: throw ApiException(0, L10n.tr(R.string.tc_premiumize_found_no_playable_video_in_this_release, "Premiumize found no playable video in this release. Choose another link."))
        readyPremiumize += address
        return playable.first { it.id == file.id }.link
    }

    /** The transfer of this release: the one sent before while it is still there, else the NZB is fetched and sent. */
    private fun premiumizeAdd(address: String, name: String, store: SecureStore, links: dev.pov.tv.data.LinkDebrids, cache: File?, progress: (String) -> Unit): String {
        jobs(store, PM_JOBS).optString(linkKey(address)).takeIf { it.isNotBlank() }?.let { known -> if (links.premiumizeTransfers()[known] != null) return known }
        progress(L10n.tr(R.string.t_getting_the_nzb, "Getting the NZB…"))
        val nzb = UsenetPlayback.nzbFor(address, store, cache)
        progress(L10n.tr(R.string.tc_sending_the_nzb_to_premiumize, "Sending the NZB to Premiumize…"))
        return links.premiumizeAddNzb(nzb.toByteArray(Charsets.UTF_8), name).also { rememberJob(address, it, store, PM_JOBS) }
    }

    /** Hold OK → "Download on Premiumize": fetched there while the viewer goes on. */
    fun keepOnPremiumize(address: String, name: String, store: SecureStore, cache: File?) {
        premiumizeAdd(address, name, store, dev.pov.tv.data.LinkDebrids(store), cache) {}
    }

    /** Links whose release Nabrio sent to Premiumize before and that is ready there. */
    private val readyPremiumize = ConcurrentHashMap.newKeySet<String>()
    fun inPremiumize(address: String) = address in readyPremiumize

    /** Asks Premiumize once about all links sent before (it can't say whether it could get any other release). */
    fun checkPremiumize(addresses: List<String>, store: SecureStore) {
        if ("premiumize" !in dev.pov.tv.data.DebridServices.connected(store)) { readyPremiumize.clear(); return }
        val jobs = jobs(store, PM_JOBS)
        if (jobs.length() == 0) return
        val asked = addresses.filter(UsenetLinks::isNzb).distinct().mapNotNull { address -> jobs.optString(linkKey(address)).takeIf { it.isNotBlank() }?.let { address to it } }
        if (asked.isEmpty()) return
        // Never longer than this: the link list waits for it to finish. No answer in time changes nothing.
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "premiumize-check").apply { isDaemon = true } }
        try {
            val there = pool.submit(java.util.concurrent.Callable { dev.pov.tv.data.LinkDebrids(store).premiumizeTransfers() }).get(CHECK_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            asked.forEach { (address, id) -> if (there[id] == true) readyPremiumize += address else readyPremiumize -= address }
        } finally { pool.shutdownNow() }
    }
    private const val PM_JOBS = "premiumize.usenet.jobs"

    private val NOT_VIDEO = Regex("(?i)\\.(rar|r\\d{2,3}|7z|zip|\\d{3}|par2|nfo|nzb|sfv|srr|srt|sub|idx|txt|jpe?g|png|exe|url)$")
    fun isCached(address: String) = active && address in cached
    /** TorBox is known to have it, whichever way Usenet links play. */
    fun inTorBox(address: String) = address in cached

    /** Links whose release Nabrio uploaded before and that is ready in the viewer's Offcloud. */
    private val ready = ConcurrentHashMap.newKeySet<String>()
    fun inOffcloud(address: String) = address in ready
    private fun linkKey(address: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(UsenetLinks.nzbKey(address).toByteArray(Charsets.UTF_8)).take(16).joinToString("") { "%02x".format(it) }

    /** Asks Offcloud about the links uploaded before (Offcloud can't say whether it has any other release). */
    fun checkOffcloud(addresses: List<String>, store: SecureStore, cache: File?) {
        if ("offcloud" !in dev.pov.tv.data.DebridServices.connected(store)) { ready.clear(); return }
        val api = dev.pov.tv.data.OffcloudApi(store)
        if (!api.hasNzbTransfers()) return
        val asked = addresses.filter(UsenetLinks::isNzb).distinct().mapNotNull { address ->
            val id = api.nzbTransfer(linkKey(address), null)
                ?: UsenetPlayback.cachedNzb(address, cache)?.let { api.nzbTransfer(linkKey(address), hashesOf(it, address).first()) }
            id?.let { address to it }
        }.take(MAX_CHECKS)
        if (asked.isEmpty()) return
        // All at once and never longer than this: the link list waits for it to finish. No answer in time changes nothing.
        val pool = java.util.concurrent.Executors.newFixedThreadPool(asked.size) { Thread(it, "offcloud-check").apply { isDaemon = true } }
        try {
            pool.invokeAll(asked.map { (_, id) -> java.util.concurrent.Callable { api.transferReady(id) } }, CHECK_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
                .forEachIndexed { index, answer ->
                    if (!answer.isCancelled) runCatching { answer.get() }.onSuccess { if (it) ready += asked[index].first else ready -= asked[index].first } }
        } finally { pool.shutdownNow() }
    }
    private const val MAX_CHECKS = 8
    private const val CHECK_MS = 1_500L

    /** Checks the links TorBox can be asked about for free (no grab); returns true when any badge changed. */
    fun checkKnown(addresses: List<String>, torbox: TorBoxApi, cache: File?): Boolean {
        if (!active) return false
        val byHash = HashMap<String, MutableList<String>>()
        addresses.filter(UsenetLinks::isNzb).distinct().take(60).forEach { address ->
            val nzb = UsenetPlayback.cachedNzb(address, cache)
            val hashes = if (nzb != null) hashesOf(nzb, address).take(4) else TorBoxUsenet.hashes(ByteArray(0), emptyList(), UsenetLinks.nzbAddress(address)).takeLast(1)
            hashes.forEach { byHash.getOrPut(it) { mutableListOf() } += address }
        }
        if (byHash.isEmpty()) return false
        val found = runCatching { torbox.usenetCached(byHash.keys.toList()) }.getOrDefault(emptySet())
        val links = found.flatMap { byHash[it].orEmpty() }.toSet()
        return links.isNotEmpty() && cached.addAll(links)
    }

    private fun hashesOf(nzb: String, address: String): List<String> {
        val ids = runCatching { Nzb.parse(nzb).files.mapNotNull { it.segments.firstOrNull()?.messageId } }.getOrDefault(emptyList())
        return TorBoxUsenet.hashes(nzb.toByteArray(Charsets.UTF_8), ids, UsenetLinks.nzbAddress(address))
    }

    /**
     * The TorBox stream address for an indexer link, waiting (up to [WAIT_MS]) while TorBox fetches the release.
     * [progress] gets short status lines for the screen, [fetching] those with how much TorBox has (0–100); an
     * interrupted thread (Back, another link) stops the wait.
     */
    fun prepare(address: String, name: String, store: SecureStore, torbox: TorBoxApi, cache: File?, progress: (String) -> Unit,
                fetching: (String, Int) -> Unit = { line, _ -> progress(line) }): String {
        playedBefore(address, store, torbox)?.let { return it }
        // Sent there earlier with "Download on TorBox" and still coming in: waited for, not sent again.
        val id = knownJob(address, store) ?: add(address, name, store, torbox, cache, progress)
        val started = System.currentTimeMillis()
        var polls = 0; var missed = 0; var lastState = ""
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException("cancelled")
            // One lost answer, or a download TorBox doesn't list yet, isn't the end of it.
            val job = try { torbox.usenetJob(id) }
                catch (error: ApiException) { if (error.code == 401 || error.code == 403 || missed >= MAX_MISSED) throw error; null }
            if (job == null) {
                if (++missed > MAX_MISSED) throw ApiException(404, L10n.tr(R.string.t_torbox_removed_this_usenet_download, "TorBox removed this Usenet download."))
                Thread.sleep(POLL_MS); continue
            }
            missed = 0
            val state = job.optString("download_state").lowercase()
            if (FAILED.containsMatchIn(state)) {
                val detail = listOf("error_message", "error", "detail").firstNotNullOfOrNull { job.optString(it).takeIf(String::isNotBlank) }
                throw ApiException(0, L10n.tr(R.string.t_torbox_couldn_t_fetch_this_release, "TorBox couldn't fetch this release (%1\$s). Choose another link.",
                    (detail ?: state).take(120)))
            }
            val ready = job.optBoolean("download_finished") && job.optBoolean("download_present", true)
            if (state != lastState) {
                lastState = state
                DiagLog.i("TorBoxUsenet", "$state · ${(job.optDouble("progress", 0.0) * 100).toInt()}% · ${(System.currentTimeMillis() - started) / 1000} s · ready $ready")
            }
            if (ready) {
                cached += address
                val folder = torbox.parseFolder(job, "usenet")
                val file = TorBoxUsenet.pickFile(folder.files, UsenetLinks.episode(address))
                    ?: throw ApiException(0, L10n.tr(R.string.t_torbox_found_no_video_in_this_release, "TorBox found no video in this release."))
                rememberJob(address, id, store)
                return torbox.streamUrl("usenet", id, file.id)
            }
            val percent = (job.optDouble("progress", 0.0) * 100).toInt().coerceIn(0, 100)
            when {
                // Downloaded, not playable yet: TorBox still checks, unpacks and stores it.
                percent >= 100 || UNPACKING.containsMatchIn(state) ->
                    fetching(L10n.tr(R.string.tc_torbox_is_unpacking, "Almost ready · TorBox is unpacking the video…"), 100)
                percent > 0 -> fetching(L10n.tr(R.string.t_torbox_is_fetching_x, "TorBox is fetching this release · %1\$s%%", percent), percent)
                else -> progress(L10n.tr(R.string.t_waiting_for_torbox, "Waiting for TorBox…"))
            }
            if (System.currentTimeMillis() - started > WAIT_MS) throw ApiException(0,
                L10n.tr(R.string.t_torbox_is_still_fetching, "TorBox is still fetching this release. It will be in your TorBox library when it's done."))
            // A cached one is ready in the first seconds; after that TorBox asks apps to look every 10 s or slower.
            Thread.sleep(if (++polls < QUICK_POLLS) POLL_MS else SLOW_POLL_MS)
        }
    }

    /** Fetches the NZB and gives it to TorBox (at once when TorBox has the release already); returns its download id. */
    private fun add(address: String, name: String, store: SecureStore, torbox: TorBoxApi, cache: File?, progress: (String) -> Unit): Long {
        progress(L10n.tr(R.string.t_getting_the_nzb, "Getting the NZB…"))
        val nzb = UsenetPlayback.nzbFor(address, store, cache)
        val bytes = nzb.toByteArray(Charsets.UTF_8)
        progress(L10n.tr(R.string.t_checking_torbox, "Checking TorBox…"))
        // A link already showing CACHED was asked about moments ago; if that turns out old, the refusal below handles it.
        val isCached = address in cached || torbox.usenetCached(hashesOf(nzb, address)).isNotEmpty()
        val password = runCatching { Nzb.parse(nzb).password }.getOrNull()
        return if (isCached) {
            try { torbox.addNzb(bytes, name, onlyIfCached = true, password = password).also { cached += address } }
            catch (error: ApiException) {
                // Its cache answer can be an hour old. Any other refusal (a limit, the plan) would only be repeated.
                if (error.errorKey != TorBoxApi.NOT_CACHED) throw error
                torbox.addNzb(bytes, name, password = password)
            }
        } else torbox.addNzb(bytes, name, password = password)
    }

    /** Hold OK → "Download on TorBox": TorBox fetches the release while the viewer goes on; once is enough. */
    fun keep(address: String, name: String, store: SecureStore, torbox: TorBoxApi, cache: File?) {
        if (playedBefore(address, store, torbox) != null || knownJob(address, store) != null) return
        rememberJob(address, add(address, name, store, torbox, cache) {}, store)
    }

    private fun knownJob(address: String, store: SecureStore): Long? = jobs(store).optLong(linkKey(address), -1L).takeIf { it >= 0 }

    /** A download TorBox is still working on (not finished, not failed). */
    internal fun stillFetching(job: org.json.JSONObject): Boolean =
        !job.optBoolean("download_finished") && !FAILED.containsMatchIn(job.optString("download_state").lowercase())
    private val FAILED = Regex("fail|error|expir|missing|abort|corrupt")

    /** The video of a release this device already had TorBox add, still there: no NZB, cache question or upload. */
    internal fun playedBefore(address: String, store: SecureStore, torbox: TorBoxApi): String? {
        val key = linkKey(address)
        val id = jobs(store).optLong(key, -1L).takeIf { it >= 0 } ?: return null
        return try {
            val job = torbox.usenetJob(id)
            val file = job?.takeIf { it.optBoolean("download_finished") && it.optBoolean("download_present", true) }
                ?.let { TorBoxUsenet.pickFile(torbox.parseFolder(it, "usenet").files, UsenetLinks.episode(address)) }
            if (job != null && stillFetching(job)) null
            else if (file == null) { synchronized(JOBS) { store.put(JOBS, jobs(store).apply { remove(key) }.toString()) }; null }
            else { DiagLog.i("TorBoxUsenet", "added before, playing it from there"); cached += address; torbox.streamUrl("usenet", id, file.id) }
        } catch (error: ApiException) {
            // No answer about it: treated as unknown, so the release is sent again as if it was never added.
            synchronized(JOBS) { store.put(JOBS, jobs(store).apply { remove(key) }.toString()) }; null
        }
    }

    private fun forgetJob(address: String, store: SecureStore, list: String) = synchronized(JOBS) {
        store.put(list, jobs(store, list).apply { remove(linkKey(address)) }.toString()) }

    private fun rememberJob(address: String, id: Any, store: SecureStore, list: String = JOBS) = synchronized(JOBS) {
        val all = jobs(store, list); val key = linkKey(address)
        all.remove(key); all.put(key, id)
        while (all.length() > MAX_JOBS) all.remove(all.keys().next())
        store.put(list, all.toString())
    }
    private fun jobs(store: SecureStore, list: String = JOBS) = runCatching { org.json.JSONObject(store.get(list)) }.getOrDefault(org.json.JSONObject())
    private const val JOBS = "torbox.usenet.jobs"
    private const val MAX_JOBS = 100

    private const val POLL_MS = 2_000L
    private const val SLOW_POLL_MS = 10_000L
    private val UNPACKING = Regex("extract|verif|repair|process|upload")
    private const val QUICK_POLLS = 5
    private const val MAX_MISSED = 4
    private const val WAIT_MS = 15L * 60 * 1000
}
