package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.net.URI
import java.util.Locale
import org.json.JSONObject

/** Stremio sources with combined debrid caches and preference-ordered cloud resolution. */
class SourceResolver internal constructor(
    private val sourceEndpoint: () -> String,
    private val torbox: SourceTorBox,
    private val publicJson: (String) -> JSONObject = { Net.json(it) },
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val pause: (Long) -> Unit = Thread::sleep,
    private val offcloud: () -> OffcloudApi? = { null },
    private val serviceOrder: (() -> List<String>)? = null,
    private val configuredProviders: (() -> List<SourceProvider>)? = null,
    private val links: LinkDebrids? = null,
    /** Easynews when connected and switched on; its results are direct links like an add-on's. */
    private val easynews: () -> EasynewsApi? = { null },
    /** The viewer's Usenet indexers, each with its id, name and search; their results are links like an add-on's. */
    private val indexers: () -> List<IndexerSearch> = { emptyList() },
    /** The master switches (Settings → Sources): links of a kind switched off ([SourceKinds]) are dropped. */
    private val kindOn: (String) -> Boolean = { true },
    /** The kinds of link an add-on gave for a title/episode last time (null: not known yet for it), and where a new answer's kinds are kept. */
    private val seenKinds: (SourceProvider, String) -> Set<String>? = { _, _ -> null },
    private val rememberKinds: (SourceProvider, String, Set<String>) -> Unit = { _, _, _ -> },
    /** P2P streaming when the viewer turned it on (null when off): plays a torrent with the app's own engine. */
    private val p2p: () -> ((SourceItem, PlaybackIdentity) -> PreparedSource)? = { null },
    /** The kinds of link to search one after another (null: all at once), and the kinds an add-on is known to give. */
    private val order: () -> SourceOrder.Plan? = { null },
    private val givenKinds: (SourceProvider) -> Set<String> = { emptySet() },
    /** Turns a file-hoster link into the video's own address; null when no connected service can. */
    private val hoster: () -> ((String) -> String)? = { null },
    /** Torrents Torrentio marks as cached, per service that can't say itself ([TorrentioHints]); empty while that is off. */
    private val cacheHints: (PlaybackIdentity, List<String>) -> Map<String, java.util.concurrent.Future<Set<String>>> = { _, _ -> emptyMap() },
) {
    class IndexerSearch(val id: String, val name: String,
                        /**
                         * The search told how long it has (ms, 0 = no limit), so it can answer with what it has in time, and
                         * handed a callback for the links found so far, shown before it is done; used over [search] when set.
                         */
                        val within: ((PlaybackIdentity, Long, (List<SourceItem>) -> Unit) -> List<SourceItem>)? = null,
                        /** The kind of link it finds ([SourceKinds]), for its turn in the viewer's search order. */
                        val kind: String = SourceKinds.USENET,
                        val search: (PlaybackIdentity) -> List<SourceItem>)

    constructor(store: SecureStore, torbox: TorBoxApi) : this({ store.get("sources.endpoint") }, object : SourceTorBox {
        override fun cached(hashes: List<String>) = torbox.cached(hashes)
        override fun addMagnet(hash: String) = torbox.addMagnet(hash)
        override fun folder(kind: String, id: Long) = torbox.folder(kind, id)
        override fun streamUrl(kind: String, folderId: Long, fileId: Long) = torbox.streamUrl(kind, folderId, fileId)
        override fun prepareCached(source: SourceItem, identity: PlaybackIdentity) = torbox.prepareCached(source, identity)
    }, offcloud = { OffcloudApi(store) },
        // Debrid switched off: no cache checks either, so nothing is asked of the services.
        serviceOrder = { if (SourceKinds.enabled(store, SourceKinds.DEBRID)) DebridServices.connected(store) else emptyList() },
        configuredProviders = { SourceProviders(store).load() },
        links = LinkDebrids(store),
        easynews = { if (Easynews.active(store) && SourceKinds.enabled(store, SourceKinds.USENET)) EasynewsApi(store) else null },
        indexers = { (if (SourceKinds.enabled(store, SourceKinds.USENET)) UsenetSearch.sources(store) else emptyList()) +
            (if (SourceKinds.enabled(store, SourceKinds.DEBRID)) TorznabSearch.sources(store) else emptyList()) },
        kindOn = { SourceKinds.enabled(store, it) },
        seenKinds = { provider, identityId -> SourceKindsStore(store.applicationContext()).seen(provider.id, identityId) },
        rememberKinds = { provider, identityId, kinds ->
            SourceKindsStore(store.applicationContext()).remember(provider.id, identityId, kinds)
            // The per-add-on memory this replaces lived in the encrypted store; drop its orphaned key once.
            val legacy = SourceKinds.SEEN + provider.id
            if (store.has(legacy)) store.remove(legacy)
        },
        p2p = { if (P2p.enabled(store) && SourceKinds.enabled(store, SourceKinds.DEBRID)) { source, identity -> P2pEngine.prepare(source, identity, P2p.cacheMb(store)) } else null },
        order = { SourceOrder.plan(store) },
        givenKinds = { provider -> SourceKindsStore(store.applicationContext()).given(provider.id).ifEmpty { SourceOrder.known(provider.address, provider.name) } },
        hoster = { if (SourceKinds.enabled(store, SourceKinds.DEBRID) && HosterLinks.ready(store)) { link -> HosterLinks.open(store, listOf(link)) {}.url } else null },
        cacheHints = { identity, services -> TorrentioHints.ask(store, identity, services) })
    fun sources(identity: PlaybackIdentity): List<SourceItem> = search(identity).items

    internal data class SearchResult(val items: List<SourceItem>, val unavailableProviders: List<String>, val lateProviders: List<String> = emptyList(),
                                     /** Stop early (enough good links) ended the search, not the time limit. */
                                     val stoppedEarly: Boolean = false,
                                     /** With a search order: the kinds never reached, and links of those kinds found along the way. */
                                     val skippedKinds: List<String> = emptyList(), val heldBack: List<SourceItem> = emptyList())

    /** One step of a search: what has arrived so far, how many add-ons answered, and which are still being waited for. */
    /** An arrival that is not an answer: a search reported the links it found so far. */
    private val PARTIAL = -1
    /** A TorBox download that hasn't moved for this long (no seeds) isn't waited for any more; TorBox keeps it. */
    private val STALLED_NANOS = 5 * 60 * 1_000_000_000L

    internal data class SearchProgress(val items: List<SourceItem>, val answered: Int, val total: Int, val waiting: List<String>,
                                       val unavailable: List<String>, val finished: Boolean,
        /** Which kind of link is being searched ([SourceOrder]), whether others are still to come, and whether the last one's own searches are done (only slow earlier ones left). */
        val turn: Int = 0, val moreTurns: Boolean = false, val settled: Boolean = false)

    /**
     * Fetch all enabled add-ons at the same time (one thread each, no cap). Each add-on's links are cache-checked as
     * they arrive and handed to [progress]; returning true from it stops waiting for the rest (enough good links).
     * [timeLimitMs] > 0 stops waiting after that long: add-ons that have not answered are listed as unavailable.
     * [timing] reports each add-on's answer time (null = no answer in time), for the per-add-on speed in Settings.
     */
    internal fun search(identity: PlaybackIdentity, timeLimitMs: Long = 0, timing: ((SourceProvider, Long?) -> Unit)? = null,
                        /** An add-on's own time limit in ms (by provider id, "easynews" for Easynews), replacing [timeLimitMs]; 0 or null = follow it. */
                        ownLimitMs: (String) -> Long? = { null },
                        /** Of the links found, the ones the viewer would see and could play: only those can make the next kind unnecessary. */
                        usable: (List<SourceItem>) -> List<SourceItem> = { it },
                        /** Replaces Source Fallback's own quality for this search (0: any of the [usable] links will do); null = follow it. */
                        nextQuality: Int? = null,
                        /** How long a kind of link may take before the next one is searched beside it; 0 = until it is done. */
                        turnWaitMs: Long = 0,
                        /** Only what a search in order left out: the searches of these kinds ([SearchResult.skippedKinds]), all at once. */
                        onlyKinds: List<String>? = null,
                        progress: ((SearchProgress) -> Boolean)? = null): SearchResult {
        validateIdentity(identity)
        // A link is about to be chosen: the player's one-time setup runs now instead of after pressing play.
        dev.pov.tv.PlayerPrewarm.run()
        val configured = (configuredProviders?.invoke()
            ?: listOf(SourceProvider("legacy", "Source 1", sourceEndpoint()))).filter { it.enabled }
        val id = if (identity.type == "series") "${identity.imdbId}:${identity.season}:${identity.episode}" else identity.imdbId
        // An add-on whose links for this title were all of kinds now switched off (Settings → Sources → Links to show)
        // isn't asked at all; one not seen for this title yet, or with a kind still on, is. Another title's answer
        // never skips it: the kinds it gives can differ by title.
        // IPTV sources are always asked: they follow the IPTV switch themselves (and once counted as direct, so an old
        // "direct" seen for them mustn't skip them).
        val inOrder = order()
        val askable = configured.filter { provider ->
            IptvAccounts.idOf(provider.address) != null || (seenKinds(provider, id)?.takeIf { it.isNotEmpty() }?.any(kindOn) ?: true)
        }
        // Searches that are not add-ons: Easynews' own search, then each Usenet indexer.
        val searches = listOfNotNull(easynews()?.let { api -> IndexerSearch("easynews", "Easynews", kind = SourceOrder.EASYNEWS, search = api::search) }) + indexers()
        // The rest of a search in order: only what waited for a turn that never came; the others have answered already.
        val firstLeft = if (inOrder == null || onlyKinds == null) 0 else onlyKinds.minOfOrNull(inOrder::turn) ?: 0
        val providers = if (firstLeft == 0) askable else askable.filter { inOrder!!.turn(givenKinds(it)) >= firstLeft }
        val extras = if (firstLeft == 0) searches else searches.filter { inOrder!!.turn(it.kind) >= firstLeft }
        if (firstLeft > 0 && providers.isEmpty() && extras.isEmpty()) return SearchResult(emptyList(), emptyList())
        require(configured.isNotEmpty() || extras.isNotEmpty()) { "Add or enable a source provider in Settings before searching for links." }
        // Sources are on, but every kind of link they give is switched off: nothing is asked, and that isn't a failure to reach them.
        check(providers.isNotEmpty() || extras.isNotEmpty()) {
            L10n.tr(R.string.t_all_link_types_off, "Every kind of link your sources give is switched off. Turn one on in Settings → Sources → Links to show.")
        }
        // Validate before starting any requests; an empty legacy endpoint has the same setup guidance.
        val endpoints = providers.map { SourceProviders.endpoint(it.address) }
        val names = providers.map { it.name } + extras.map { it.name }
        // Dozens of answers are read at the same time: a little below the threads that show the links already found.
        val executor = java.util.concurrent.Executors.newFixedThreadPool(maxOf(1, names.size)) { task ->
            Thread { runCatching { android.os.Process.setThreadPriority(SEARCH_PRIORITY) }; task.run() } }
        // Answers arrive here; a search that reports links before it is done ([IndexerSearch.within]) puts a wake-up
        // here too (index [PARTIAL]), straight into the queue: every pool thread may be busy searching.
        val arrivals = java.util.concurrent.LinkedBlockingQueue<java.util.concurrent.Future<Triple<Int, List<SourceItem>?, Long?>>>()
        val done = java.util.concurrent.ExecutorCompletionService(executor, arrivals)
        val partials = java.util.concurrent.ConcurrentLinkedQueue<Pair<Int, List<SourceItem>>>()
        val failures = mutableListOf<String>()
        var successful = 0
        // Kept per add-on so the combined list stays in the configured add-on order, whatever order they answer in.
        val answers = arrayOfNulls<List<SourceItem>>(names.size)
        val services = activeServices()
        val cachedOn = services.associateWith { mutableSetOf<String>() }
        val failedServices = mutableSetOf<String>()
        val checked = mutableSetOf<String>()
        val started = System.nanoTime()
        val hintTasks = cacheHints(identity, services)
        fun hinted(service: String): Set<String> = hintTasks[service]?.takeIf { it.isDone }?.let { task -> runCatching { task.get() }.getOrNull() }.orEmpty()
        /** Before the search says it is done: the marks still on their way, for a moment, when there are torrents to mark. */
        fun awaitHints() {
            if (hintTasks.isEmpty() || answers.none { found -> found.orEmpty().any { it.infoHash.isNotBlank() && it.directUrl.isBlank() } }) return
            hintTasks.values.forEach { task ->
                val left = TorrentioHints.WAIT_MS - (System.nanoTime() - started) / 1_000_000
                try { if (left > 0) task.get(left, java.util.concurrent.TimeUnit.MILLISECONDS) }
                catch (_: java.util.concurrent.TimeoutException) {}
                catch (_: java.util.concurrent.ExecutionException) {}
            }
        }
        var stoppedEarly = false
        // The searches in turns. In the viewer's order: each kind's together, the next kind only when the ones before
        // fall short. Otherwise all at once.
        val turns: List<List<Int>> = when {
            inOrder == null || onlyKinds != null -> listOf(names.indices.toList())
            else -> { val turnOf = names.indices.map { index -> providers.getOrNull(index)?.let { inOrder.turn(givenKinds(it)) } ?: inOrder.turn(extras[index - providers.size].kind) }
                inOrder.order.indices.map { turn -> names.indices.filter { turnOf[it] == turn } } }
        }
        var turn = 0
        /** An add-on giving several kinds is asked once, with the first of them; its other links wait for their kind's turn. */
        fun waits(index: Int, source: SourceItem) = inOrder != null && onlyKinds == null &&
            extras.getOrNull(index - providers.size)?.kind != SourceOrder.EASYNEWS && inOrder.turn(SourceKinds.of(source)) > turn
        fun results(waiting: Boolean = false): List<SourceItem> = deduplicate(answers.flatMapIndexed { index, found -> found.orEmpty().filter { waits(index, it) == waiting } }).map { source ->
            val on = services.filter { source.infoHash in cachedOn.getValue(it) }
            val unavailable = if (source.infoHash.isNotBlank()) failedServices.map { L10n.tr(R.string.t_x_cache_unavailable, "%1\$s cache unavailable", DebridServices.name(it)) } else emptyList()
            val likely = if (hintTasks.isEmpty() || source.infoHash.isBlank() || source.directUrl.isNotBlank()) emptyList()
                else services.filter { it !in on && source.infoHash in hinted(it) }
            source.copy(cached = on.isNotEmpty(), cachedServices = on, likelyCached = likely,
                detail = (listOf(source.detail) + unavailable).filter { it.isNotBlank() }.joinToString(" · "))
        }.sortedByDescending { it.cached }
        val pending = turns[0].toMutableSet()
        /** The searches started so far: in the viewer's order the later kinds only count once their turn comes. */
        fun asked() = turns.take(turn + 1).sumOf { it.size }
        fun answered() = asked() - pending.size
        /** Whether what was found makes the next turn unnecessary. */
        fun enough(): Boolean {
            if (inOrder == null || turn >= turns.lastIndex) return true
            // A torrent known not to be cached can't play now, so it doesn't count.
            val anyTorrent = p2p() != null || failedServices.isNotEmpty() || services.any { it in LinkDebrids.CHECK_ON_PLAY }
            val playable = results().filter { if (it.directUrl.isNotEmpty()) it.addonCached != false else it.cached || anyTorrent }
            return UsenetSearch.enough(usable(playable), nextQuality ?: inOrder.quality)
        }
        val ids = providers.map { it.id } + extras.map { it.id }
        // Each add-on's deadline: its own limit, else the search time limit, else none.
        val deadlines = ids.map { id -> (ownLimitMs(id)?.takeIf { it > 0 } ?: timeLimitMs.takeIf { it > 0 }) ?: Long.MAX_VALUE }.toMutableList()
        val expired = mutableListOf<Int>()
        fun timedAs(index: Int) = providers.getOrNull(index) ?: SourceProvider(ids[index], names[index], "")
        try {
            fun ask(index: Int) { val provider = providers[index]; done.submit {
                val began = System.nanoTime()
                // A subtitles-only add-on (installed for its subtitles) has no links to give and isn't "unavailable".
                val known = AddonManifests.peek(endpoints[index])
                val items = if (known != null && !known.offers("stream")) emptyList() else try {
                    parseStreams(publicJson("${endpoints[index]}/stream/${identity.type}/$id.json"), provider.name, identity, AddonBadges.of(endpoints[index], provider.name), provider.newsProvider, provider.id) }
                catch (error: InterruptedException) { throw error }
                catch (error: java.util.concurrent.CancellationException) { throw error }
                catch (_: Exception) {
                    dev.pov.tv.DiagLog.i("PovAddonSearch") { "${provider.name}: failed after ${(System.nanoTime() - began) / 1_000_000} ms" }
                    val info = AddonManifests.info(endpoints[index], publicJson)
                    if (info != null && !info.offers("stream") && info.offers("subtitles")) emptyList() else null
                }
                if (items != null) dev.pov.tv.DiagLog.i("PovAddonSearch") { "${provider.name}: ${items.size} links after ${(System.nanoTime() - began) / 1_000_000} ms" }
                // The answer's time travels back with it; only the waiting loop reports timing (see below), so an
                // answer that arrives past its deadline is counted once, as late, and never also as a timing.
                Triple(index, items, if (items == null) null else (System.nanoTime() - began) / 1_000_000)
            } }
            fun launch(offset: Int) { val extra = extras[offset]
                val deadline = deadlines[providers.size + offset]
                val budget = if (deadline == Long.MAX_VALUE) 0L else (deadline - (System.nanoTime() - started) / 1_000_000).coerceAtLeast(1)
                done.submit {
                val began = System.nanoTime()
                val index = providers.size + offset
                val items = try { extra.within?.invoke(identity, budget) { found ->
                    partials += index to found
                    arrivals += java.util.concurrent.FutureTask { Triple(PARTIAL, null as List<SourceItem>?, null as Long?) }.apply { run() }
                } ?: extra.search(identity) }
                catch (error: InterruptedException) { throw error }
                catch (error: java.util.concurrent.CancellationException) { throw error }
                catch (error: Exception) {
                    // Logcat (PovUsenetSearch, kept in previews): why a search outside the add-ons failed, without credentials.
                    Newznab.log("${extra.name}: failed after ${(System.nanoTime() - began) / 1_000_000} ms · ${error.javaClass.simpleName}" +
                        ((error as? ApiException)?.code?.let { " $it" } ?: "") + " · ${error.message.orEmpty().take(160)}")
                    null
                }
                Triple(providers.size + offset, items, if (items == null) null else (System.nanoTime() - began) / 1_000_000)
            } }
            fun start(index: Int) = if (index < providers.size) ask(index) else launch(index - providers.size)
            turns[0].forEach(::start)
            // Named at once: "waiting for NinjaCentral, Usenet indexers…" from the start, not from the first answer.
            fun announce() { progress?.invoke(SearchProgress(results(), answered(), asked(),
                pending.sorted().map { names[it] }.distinct(), failures.toList(), false, turn, turn < turns.lastIndex)) }
            announce()
            var turnEnds = if (turnWaitMs > 0) turnWaitMs else Long.MAX_VALUE
            while (true) {
                // One slow search doesn't hold up the next kind: that starts beside it after [turnWaitMs], and the kinds
                // after it as soon as their own searches are done.
                val beside = turnWaitMs > 0 && turn < turns.lastIndex && pending.isNotEmpty() && !enough() &&
                    ((System.nanoTime() - started) / 1_000_000 >= turnEnds || turn > 0 && turns[turn].none { it in pending })
                if (pending.isEmpty() || beside) {
                    // This turn is done. Not enough found (nothing, or nothing at the quality asked for): the next one now,
                    // each search with its own time.
                    if (enough()) break
                    turn++
                    val now = (System.nanoTime() - started) / 1_000_000
                    turns[turn].forEach { index ->
                        pending += index; if (deadlines[index] != Long.MAX_VALUE) deadlines[index] += now; start(index) }
                    if (turnWaitMs > 0) turnEnds = now + turnWaitMs
                    announce()
                    if (beside) continue
                }
                val elapsed = (System.nanoTime() - started) / 1_000_000
                // Add-ons past their deadline stop being waited for; the rest keep going.
                pending.filter { deadlines[it] <= elapsed }.forEach { index -> pending -= index; expired += index }
                if (pending.isEmpty()) continue                           // done, or time for the next turn
                val nearest = minOf(pending.minOf { deadlines[it] }, if (turn < turns.lastIndex && turnEnds > elapsed) turnEnds else Long.MAX_VALUE)
                val next = (if (nearest == Long.MAX_VALUE) done.take() else done.poll(nearest - elapsed, java.util.concurrent.TimeUnit.MILLISECONDS)) ?: continue
                val (index, found, answerMs) = try { next.get() }
                    catch (error: java.util.concurrent.ExecutionException) { throw (error.cause as? Exception ?: error) }
                // Links a search found so far (each Usenet priority, each indexer as it answers): shown now; its full
                // answer replaces them when it is done, and they stay even if it runs out of time.
                if (index == PARTIAL) {
                    var changed = false
                    while (true) {
                        val (at, so) = partials.poll() ?: break
                        if (at !in pending) continue
                        val shown = so.filter { kindOn(SourceKinds.of(it)) }
                        answers[at] = shown; changed = true
                        val fresh = shown.map { it.infoHash }.filter { it.isNotBlank() && checked.add(it) }.distinct()
                        if (fresh.isNotEmpty()) checkCaches(services, fresh).forEach { result ->
                            cachedOn[result.service]?.addAll(result.hashes); if (result.failed) failedServices += result.service
                        }
                    }
                    if (changed && progress?.invoke(SearchProgress(results(), answered(), asked(),
                            pending.sorted().map { names[it] }.distinct(), failures.toList(), false, turn, turn < turns.lastIndex)) == true) { stoppedEarly = true; break }
                    continue
                }
                if (index !in pending) continue
                pending -= index
                // Reported here, once, only for an answer taken before its deadline; expired add-ons are reported
                // as late below instead. An answer arriving after its deadline lands on the continue above.
                // Indexers (Usenet, Torznab, Easynews search) are timed too, under their own ids, for their Settings rows.
                timing?.invoke(timedAs(index), if (found == null) null else answerMs)
                // What kinds this add-on gives for this title, kept so a later search for the same title can skip it while those kinds are off.
                if (index < providers.size && !found.isNullOrEmpty()) runCatching { rememberKinds(providers[index], id, found.map(SourceKinds::of).toSet()) }
                val items = found?.filter { kindOn(SourceKinds.of(it)) }
                if (items == null) { failures += names[index]; continue }
                successful++; answers[index] = items
                // Only hashes not checked yet: each add-on's links are checked once, as they arrive.
                val fresh = items.map { it.infoHash }.filter { it.isNotBlank() && checked.add(it) }.distinct()
                if (fresh.isNotEmpty()) checkCaches(services, fresh).forEach { result ->
                    cachedOn[result.service]?.addAll(result.hashes); if (result.failed) failedServices += result.service
                }
                if (pending.isEmpty()) awaitHints()
                val stop = progress?.invoke(SearchProgress(results(), answered(), asked(),
                    pending.sorted().map { names[it] }.distinct(), failures.toList(),
                    // Not finished while another turn is still to come because too little was found.
                    pending.isEmpty() && enough(), turn, (turn < turns.lastIndex),
                    turnWaitMs > 0 && turn > 0 && turn == turns.lastIndex && turns[turn].none { it in pending })) == true
                if (stop) { stoppedEarly = true; break }
            }
        } finally { executor.shutdownNow() }
        // Add-ons that ran out of time, then those still being waited for when enough good links ended the search.
        expired.forEach { index -> timing?.invoke(timedAs(index), null) }
        val late = (expired + pending.sorted()).map { names[it] }
        // A search that ran out of time still counts when it had shown links (see PARTIAL).
        check(successful > 0 || answers.any { !it.isNullOrEmpty() }) {
            if (late.isNotEmpty() && failures.isEmpty()) L10n.tr(R.string.t_no_source_provider_answered_in_time, "No source provider answered in time. Try again, or raise the time limits in Settings.")
            else L10n.tr(R.string.t_the_enabled_source_providers_could_not, "The enabled source providers could not be reached. Try again or check source providers in Settings.")
        }
        val results = results()
        // Every kind had its turn: nothing left to offer.
        val skipped = if (inOrder == null || onlyKinds != null) emptyList() else inOrder.order.drop(turn + 1)
        val heldBack = results(waiting = true)
        return SearchResult(results, failures, late, stoppedEarly && pending.isNotEmpty(),
            skipped.filter { kind -> turns[inOrder!!.turn(kind)].isNotEmpty() || heldBack.any { inOrder.turn(SourceKinds.of(it)) == inOrder.turn(kind) } }, heldBack)
    }

    /**
     * Links one add-on gave for an id only it knows (a live channel or an add-on title): its plain web links, parsed
     * like any add-on's (quality, size, language, logo), with copies of the same file (same name and size) shown once.
     */
    internal fun addonLinks(payload: JSONObject, provider: String, address: String): List<SourceItem> =
        parseStreams(payload, provider, PlaybackIdentity("", "movie", ""), AddonBadges.of(address, provider),
            // IPTV sources are known by their provider id ("iptv-…"), as their saved source add-on is (see registerIptv).
            providerId = IptvAccounts.idOf(address)?.let { "iptv-$it" }.orEmpty())
            // These play as they are, so a hoster's web page is no use here.
            .filter { it.directUrl.isNotBlank() && HosterLinks.hosterOf(it.directUrl) == null }
            .distinctBy { if (it.sizeBytes != null) "${it.title.lowercase(Locale.ROOT)}|${it.sizeBytes}" else it.directUrl }

    private fun parseStreams(payload: JSONObject, provider: String, identity: PlaybackIdentity, addon: String? = null, newsProvider: String = "", providerId: String = ""): List<SourceItem> {
        val streams = payload.optJSONArray("streams") ?: return emptyList()
        val unlocks = hoster() != null
        return (0 until minOf(streams.length(), 300)).mapNotNull { index ->
            val stream = streams.optJSONObject(index) ?: return@mapNotNull null
            // AIOStreams' stream data (sent when the instance has PROVIDE_STREAM_DATA on): its statistics, notices and
            // errors are not links. Its nzbUrl holds the viewer's indexer key, so it is never read.
            val data = stream.optJSONObject("streamData")
            if (data?.optString("type") in setOf("statistic", "info", "error")) return@mapNotNull null
            val aio = data != null || stream.optJSONObject("behaviorHints")?.optString("bingeGroup").orEmpty().startsWith("com.aiostreams")
            // The AltMount and StreamNZB add-ons name every link "AltMount …" / "StreamNZB …", whatever the viewer called the add-on.
            val linkAddon = addon ?: AddonBadges.AIOSTREAMS.takeIf { aio } ?: AddonBadges.ALTMOUNT.takeIf { ALTMOUNT_NAME.containsMatchIn(stream.optString("name")) }
                ?: AddonBadges.STREAMNZB.takeIf { STREAMNZB_NAME.containsMatchIn(stream.optString("name")) ||
                    stream.optJSONObject("behaviorHints")?.optString("bingeGroup").orEmpty().startsWith("streamnzb") }
                // Plunder keeps its scraper's name on each link ("Torrentio", "[P2P] Meteor"): its play address gives it away.
                ?: AddonBadges.PLUNDER.takeIf { PLUNDER_LINK.containsMatchIn(stream.optString("url")) }
            val plunder = linkAddon == AddonBadges.PLUNDER
            val hash = stream.optString("infoHash").lowercase(Locale.ROOT).takeIf(HASH::matches).orEmpty()
            // A hoster link comes as the stream's address or as a page to open (externalUrl); other pages are not links.
            val direct = stream.optString("url").takeIf(::isWebLink)
                ?: stream.optString("externalUrl").takeIf { isWebLink(it) && HosterLinks.hosterOf(it) != null }.orEmpty()
            // HubCloud's file page (Moviezz sends it as a 4K video): a web page, which can never play.
            if (hash.isBlank() && HUBCLOUD_PAGE.containsMatchIn(direct)) return@mapNotNull null
            val hosterName = HosterLinks.hosterOf(direct)
            // Nothing connected can unlock it: it could only fail.
            if (hosterName != null && !unlocks && hash.isBlank()) return@mapNotNull null
            // Stremio sends these through its local proxy; the player sends them itself.
            val headers = if (direct.isBlank()) emptyMap() else requestHeaders(stream)
            if (hash.isBlank() && direct.isBlank()) return@mapNotNull null
            val description = stream.optString("description").ifBlank { stream.optString("title") }
            val filename = stream.optJSONObject("behaviorHints")?.optString("filename").orEmpty()
            val title = filename.ifBlank { description.lineSequence().firstOrNull().orEmpty() }
                .ifBlank { stream.optString("name").ifBlank { "Video source" } }.take(500)
            if (identity.type == "series" && EpisodeFilename.isExplicitMismatch(title, identity.season, identity.episode)) return@mapNotNull null
            // Add-ons match short titles loosely: "Dark Angel S01E02" or "Darkness S01E02" (other shows) turn up for "Dark".
            if (identity.type == "series" && EpisodeFilename.namesAnotherShow(title, identity.title)) return@mapNotNull null
            if (identity.type == "series" && EpisodeFilename.namesAMovie(title)) return@mapNotNull null
            // An add-on that holds the viewer's debrid key says which service in the link's name ("[TB+] Torrentio").
            val debridTag = if (direct.isBlank()) null else AddonDebridTag.of(stream.optString("name"))
            val fileIndex = if (stream.has("fileIdx") && !stream.isNull("fileIdx")) stream.optInt("fileIdx", -1).takeIf { it >= 0 } else null
            val attached = stream.optJSONArray("subtitles")?.let { list ->
                (0 until minOf(list.length(), 100)).mapNotNull { list.optJSONObject(it) }
                    .map { StreamSubtitle(it.optString("url"), it.optString("lang"), provider) }
                    .filter { it.url.isNotBlank() && it.language.isNotBlank() }
            }.orEmpty()
            // A torrent of several episodes (S01E01-07) sent without a file name: its size is the whole torrent's, so the
            // size and bitrate shown (and the auto-play limit) use this episode's share of it.
            val streamSize = SourceMetadata.sizeBytes(stream)
            // A film or episode of under 10 MB is a broken or placeholder link (MovieBox through Moviezz: "1080p, 838 KB").
            // Links of unknown size stay; live channels and add-on titles (no IMDb id) are not judged.
            if (identity.imdbId.isNotBlank() && streamSize != null && streamSize in 1 until SMALLEST_VIDEO) return@mapNotNull null
            val span = if (identity.type == "series" && filename.isBlank() && streamSize != null)
                SeasonPacks.episodeSpan(title, identity.season)?.takeIf { identity.episode in it } else null
            SourceItem(title = title, provider = provider, providerId = providerId, subtitles = attached,
                packBytes = span?.let { streamSize },
                torrentName = if (hash.isBlank()) "" else torrentNameOf(stream, title),
                infoHash = hash, fileIndex = fileIndex, directUrl = direct,
                sizeBytes = if (span != null && streamSize != null) streamSize / span.count() else streamSize,
                qualityHeight = SourceMetadata.qualityHeight(stream), headers = headers,
                addon = linkAddon?.takeIf { direct.isNotBlank() },
                tracker = hosterName.orEmpty(),
                scraper = if (plunder) AddonBadges.of("", stream.optString("name")).takeIf { it in AddonBadges.SCRAPERS }
                    else linkAddon?.takeIf { direct.isBlank() && it in AddonBadges.SCRAPERS },
                usenet = AddonBadges.standaloneUsenet(linkAddon) || linkAddon == AddonBadges.AIOSTREAMS && (data?.optString("type")?.let { it == "usenet" || it == "stremio-usenet" }
                    ?: USENET_TITLE.containsMatchIn("${stream.optString("name")} $description")),
                indexer = when (linkAddon) {
                    AddonBadges.AIOSTREAMS -> data?.optString("indexer").orEmpty().take(40)
                    AddonBadges.ALTMOUNT -> altmountIndexer(direct, description)
                    // "🔍 Crawler" on its own line of the description.
                    // "🔍 StreamNZB Library - Crawler" for a kept release: the indexer is still Crawler.
                    AddonBadges.STREAMNZB -> STREAMNZB_INDEXER_LINE.find(description)?.groupValues?.get(1).orEmpty().trim()
                        .replace(STREAMNZB_LIBRARY_PREFIX, "").trim().take(40)
                    else -> ""
                },
                servedBy = data?.optJSONObject("service")?.optString("id")?.takeIf { it in DebridServices.IDS || it == AddonBadges.ALTMOUNT }
                    ?: AddonBadges.ALTMOUNT.takeIf { linkAddon == AddonBadges.AIOSTREAMS && data == null && ALTMOUNT_TITLE.containsMatchIn("${stream.optString("name")} $description") }
                    ?: debridTag?.service?.takeUnless { AddonBadges.usenet(linkAddon) && USENET_TITLE.containsMatchIn("${stream.optString("name")} $description") },
                addonCached = debridTag?.cached?.takeIf { data?.optJSONObject("service") == null },
                newsProvider = if (AddonBadges.usenet(linkAddon)) newsProvider else "",
                // AIOStreams says so in its stream data; StreamNZB names its kept releases "StreamNZB Library" in the
                // indexer line; AltMount labels files it already holds "💾 Local Library".
                inLibrary = data?.optBoolean("library") == true ||
                    linkAddon == AddonBadges.STREAMNZB && STREAMNZB_LIBRARY.containsMatchIn(description) ||
                    linkAddon == AddonBadges.ALTMOUNT && ALTMOUNT_LIBRARY.containsMatchIn("${stream.optString("name")} $description"),
                detail = listOf(stream.optString("name"), description.lineSequence().drop(1).joinToString(" · "))
                    .filter { it.isNotBlank() }.joinToString(" · ").take(800),
                // Plunder's links are torrents too: their seeders still say how fast they will start.
                seeders = if (hash.isBlank() && !plunder) null else stream.optJSONObject("behaviorHints")?.optInt("seeders", -1)?.takeIf { it >= 0 }
                    ?: Seeders.parse("${stream.optString("name")}\n$description"),
                trackers = if (hash.isBlank()) emptyList() else Seeders.trackers(stream))
        }
    }

    // A public AIOStreams instance sends no stream data; its formatted titles usually say "usenet" or show 📰.
    private val USENET_TITLE = Regex("(?i)(?<![a-z])usenet(?![a-z])|📰")
    private val SMALLEST_VIDEO = 10_000_000L
    private val HUBCLOUD_PAGE = Regex("(?i)^https?://(?:www\\.)?hubcloud\\.[a-z]+/drive/")
    private val ALTMOUNT_TITLE = Regex("(?i)(?<![a-z])alt[ ._-]?mount(?![a-z])")
    private val ALTMOUNT_NAME = Regex("(?i)^\\s*altmount(?![a-z])")
    private val ALTMOUNT_INDEXER_LINE = Regex("🌐\\s*([^\\n]+)")
    /** Plunder's play address: /<user token>/play/<info hash>/<file index>/<file name>. */
    private val PLUNDER_LINK = Regex("^https?://[^/?#]+(?:/[^?#]*)?/[0-9a-f]{32}/play/[0-9a-fA-F]{40}/[0-9]+/")
    private val STREAMNZB_NAME = Regex("(?i)^\\s*streamnzb(?![a-z])")
    private val STREAMNZB_INDEXER_LINE = Regex("🔍\\s*([^\\n]+)")
    private val STREAMNZB_LIBRARY = Regex("(?i)🔍\\s*streamnzb\\s+library")
    private val STREAMNZB_LIBRARY_PREFIX = Regex("(?i)^streamnzb\\s+library\\s*[-–:·]?\\s*")
    private val ALTMOUNT_LIBRARY = Regex("(?i)local\\s+library")
    /** The AltMount add-on names the indexer in its play address ("…/play?release=…&indexer=Geek"), and after 🌐 in the title. */
    private fun altmountIndexer(url: String, description: String): String {
        val query = try { URI(url).rawQuery } catch (_: Exception) { null }.orEmpty()
        val fromUrl = query.split('&').firstOrNull { it.startsWith("indexer=") }?.substringAfter('=')
            ?.let { try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { it } }
        return (fromUrl ?: ALTMOUNT_INDEXER_LINE.find(description)?.groupValues?.get(1)).orEmpty().trim().take(40)
    }

    private fun deduplicate(items: List<SourceItem>): List<SourceItem> = LibraryCopies.merge(mergeCopies(withoutBareCopies(items)))

    /**
     * A torrent named only by its hash (a Torznab result) that an add-on also sent with its file (Torrentio's fileIdx)
     * is the same link: the add-on's copy, which says which file plays, is kept.
     */
    internal fun withoutBareCopies(items: List<SourceItem>): List<SourceItem> {
        val withFile = items.filter { it.directUrl.isBlank() && it.infoHash.isNotBlank() && it.fileIndex != null }.map { it.infoHash }.toSet()
        if (withFile.isEmpty()) return items
        return items.filterNot { it.providerId.startsWith("torznab:") && it.directUrl.isBlank() && it.fileIndex == null && it.infoHash in withFile }
    }

    private fun mergeCopies(items: List<SourceItem>): List<SourceItem> {
        // Never compare filenames or strip signed URL query parameters. A file index distinguishes torrent files.
        val groups = items.groupBy { if (it.directUrl.isNotBlank()) Triple("", null, it.directUrl) else Triple(it.infoHash, it.fileIndex, "") }
        return groups.values.map { copies ->
            val first = copies.first()
            first.copy(provider = copies.map { it.provider }.distinct().joinToString(" + "),
                sizeBytes = copies.firstNotNullOfOrNull { it.sizeBytes }, qualityHeight = copies.firstNotNullOfOrNull { it.qualityHeight },
                addon = copies.firstNotNullOfOrNull { it.addon },
                subtitles = copies.flatMap { it.subtitles }.distinctBy { it.url })
        }
    }

    private data class CacheResult(val service: String, val hashes: Set<String>, val failed: Boolean)

    private fun activeServices(): List<String> = (serviceOrder?.invoke()
        ?: if (offcloud() != null) listOf("offcloud") else listOf("torbox"))
        .filter { it in DebridServices.IDS }.distinct()

    /** Independent providers run concurrently; a failed cache API cannot hide another provider's hits. */
    private fun checkCaches(services: List<String>, hashes: List<String>): List<CacheResult> {
        if (hashes.isEmpty()) return services.map { CacheResult(it, emptySet(), false) }
        fun probe(service: String): CacheResult {
            // These services have no up-front cache answer; their links are checked when one is played.
            if (service in LinkDebrids.CHECK_ON_PLAY) return CacheResult(service, emptySet(), false)
            val hits = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            // One Offcloud request answers 100 hashes in about the time it answers 40, and batches run
            // side by side, so a full Torrentio list costs roughly one round trip instead of several.
            val batches = hashes.chunked(when (service) { "offcloud", "torrin" -> 100; "premiumize" -> 50; else -> 40 })
            fun check(batch: List<String>) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException(L10n.tr(R.string.t_source_search_cancelled, "Source search cancelled."))
                val found = when (service) {
                    "offcloud" -> checkNotNull(offcloud()) { L10n.tr(R.string.t_connect_offcloud_in_settings_2, "Connect Offcloud in Settings.") }.cached(batch)
                    "torbox" -> torbox.cached(batch)
                    else -> checkNotNull(links).cached(service, batch)
                }
                hits += found.map { it.lowercase(Locale.ROOT) }.filter { it in batch }
            }
            val began = System.nanoTime()
            val result = try {
                if (batches.size == 1) check(batches.single()) else {
                    val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(batches.size, 4))
                    try {
                        batches.map { batch -> pool.submit(java.util.concurrent.Callable { check(batch) }) }.forEach { task ->
                            try { task.get() } catch (error: java.util.concurrent.ExecutionException) { throw (error.cause as? Exception ?: error) }
                        }
                    } finally { pool.shutdownNow() }
                }
                CacheResult(service, hits.toSet(), false)
            } catch (error: InterruptedException) { throw error }
            catch (_: Exception) { CacheResult(service, hits.toSet(), true) }
            // Debrid stats: the share of links it had cached, and how fast its API answered.
            DebridStats.cacheCheck(service, hashes.size, result.hashes.size, (System.nanoTime() - began) / 1_000_000, result.failed)
            return result
        }
        if (services.size < 2) return services.map(::probe)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(services.size)
        try {
            val tasks = services.map { service -> executor.submit(java.util.concurrent.Callable { probe(service) }) }
            return tasks.map { task ->
                try { task.get() }
                catch (error: java.util.concurrent.ExecutionException) { throw (error.cause as? Exception ?: error) }
            }
        } finally { executor.shutdownNow() }
    }

    /**
     * Cached providers are tried in priority order; only an explicitly chosen uncached source may create a download.
     * [only] plays the link on that one service (picked by holding OK on a link) instead of the preferred one, and
     * never starts a download there.
     */
    /**
     * [waiting]: told how far TorBox is with a torrent it has to download first (its line, and percent or -1); the wait
     * then lasts as long as the download moves. Without it the wait ends after 20 s. Throwing from it ends the wait.
     */
    fun prepare(source: SourceItem, identity: PlaybackIdentity, only: String? = null, waiting: ((String, Int) -> Unit)? = null): PreparedSource {
        validateIdentity(identity)
        require(identity.type != "series" || !EpisodeFilename.isExplicitMismatch(source.title, identity.season, identity.episode)) {
            L10n.tr(R.string.t_this_source_identifies_a_different_episode, "This source identifies a different episode. Choose another source.")
        }
        if (source.directUrl.isNotBlank()) {
            require(isWebLink(source.directUrl)) { "Only HTTP and HTTPS video sources are supported." }
            if (HosterLinks.hosterOf(source.directUrl) != null) {
                val unlock = checkNotNull(hoster()) { L10n.tr(R.string.tc_connect_a_debrid_service_that_unlocks_hoster_links, "Connect a debrid service that unlocks hoster links in Settings first.") }
                return PreparedSource.Direct(unlock(source.directUrl), identity)
            }
            return PreparedSource.Direct(source.directUrl, identity, source.headers)
        }
        val hash = source.infoHash.lowercase(Locale.ROOT)
        require(HASH.matches(hash)) { "The selected source has no valid torrent hash." }
        val p2pPlay = p2p()?.takeIf { P2p.playable(source) }
        // Picked by hand from the hold-OK menu ("Play with P2P").
        if (only == P2p.ID) return checkNotNull(p2pPlay) { "P2P streaming is off or can't play this link." }(source, identity)
        val services = activeServices()
        // No debrid service: P2P, when on, plays every torrent.
        if (services.isEmpty() && p2pPlay != null) return p2pPlay(source, identity)
        check(services.isNotEmpty()) { L10n.tr(R.string.t_connect_a_debrid_service_in_settings_2, "Connect a debrid service in Settings first.") }
        if (only != null) {
            check(only in services) { L10n.tr(R.string.t_connect_x_in_settings_first, "Connect %1\$s in Settings first.", DebridServices.name(only)) }
            // Real-Debrid-style services only know by trying; the others are checked first so nothing is downloaded.
            if (only !in LinkDebrids.CHECK_ON_PLAY) check(hash in checkCaches(listOf(only), listOf(hash)).single().hashes) {
                L10n.tr(R.string.t_this_link_isn_t_cached_on_4, "This link isn't cached on %1\$s. Choose another service.", DebridServices.name(only))
            }
            return prepareWith(only, source.copy(cached = true), identity)
        }
        val availability = checkCaches(services, listOf(hash))
        val cachedOn = availability.filter { hash in it.hashes }.map { it.service }
        var failure: Exception? = null
        val order = DebridServices.playOrder(services, cachedOn) { it == RealDebridFilter.SERVICE && RealDebridFilter.refused(source) }
        for (service in order) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException(L10n.tr(R.string.t_source_preparation_cancelled, "Source preparation cancelled."))
            // About to download there: no try first, it would add the torrent twice.
            if (service in LinkDebrids.CHECK_ON_PLAY && source.downloadService == service) continue
            if (service in LinkDebrids.CHECK_ON_PLAY) {
                // Ranked above a service that has the link: one try here, and any miss, pause or error moves on to that
                // service, so putting Real-Debrid first never costs the play.
                val tried = try { links?.prepare(service, source.copy(cached = true), identity) }
                    catch (error: InterruptedException) { throw error }
                    catch (error: java.util.concurrent.CancellationException) { throw error }
                    catch (_: Exception) { null }
                if (tried != null) return tried
                continue
            }
            try { return prepareWith(service, source.copy(cached = true), identity) }
            catch (error: InterruptedException) { throw error }
            catch (error: java.util.concurrent.CancellationException) { throw error }
            catch (error: Exception) { if (failure == null) failure = error }
        }
        // Not cached on any connected service (or they failed): P2P plays it instead of a cloud download, unless the
        // viewer asked for that download ("Download on …" sets downloadService).
        if (p2pPlay != null && source.downloadService == null) return p2pPlay(source, identity)
        failure?.let { throw it }
        check(!source.cached) { L10n.tr(R.string.t_this_source_is_no_longer_cached_2, "This source is no longer cached on your connected services. Refresh sources before starting a cloud download.") }
        check(availability.none { it.failed }) { L10n.tr(R.string.t_cache_availability_could_not_be_verified, "Cache availability could not be verified. Try again before starting a download.") }
        val downloadService = source.downloadService ?: services.firstOrNull { it in DebridServices.TRANSFERS }
            ?: throw IllegalStateException(L10n.tr(R.string.t_this_link_isn_t_cached_on_3, "This link isn't cached on your connected services. Choose another link."))
        check(downloadService in services) { L10n.tr(R.string.t_the_selected_download_account_changed_refresh, "The selected download account changed. Refresh sources.") }
        return prepareWith(downloadService, source.copy(cached = false), identity, waiting)
    }

    /**
     * The service [source] would play on, when asking it for the link leaves nothing on the account (Offcloud's and
     * Premiumize's cached links); null for the others, which add the torrent first.
     */
    fun aheadService(source: SourceItem): String? =
        if (!source.cached || source.directUrl.isNotBlank() || source.downloadService != null || !HASH.matches(source.infoHash.lowercase(Locale.ROOT))) null
        else DebridServices.playOrder(activeServices(), source.cachedServices).firstOrNull()?.takeIf { it in NO_TRACE }

    /** The top link got ready before it is picked, on [aheadService]. Never starts a download. */
    fun prepareAhead(service: String, source: SourceItem, identity: PlaybackIdentity): PreparedSource {
        validateIdentity(identity)
        require(service in NO_TRACE && source.cached)
        require(identity.type != "series" || !EpisodeFilename.isExplicitMismatch(source.title, identity.season, identity.episode))
        return prepareWith(service, source, identity)
    }

    private fun prepareWith(service: String, source: SourceItem, identity: PlaybackIdentity, waiting: ((String, Int) -> Unit)? = null): PreparedSource = when (service) {
        "offcloud" -> checkNotNull(offcloud()) { L10n.tr(R.string.t_connect_offcloud_in_settings_first, "Connect Offcloud in Settings first.") }.prepare(source, identity, waiting)
        "torbox" -> prepareTorBox(source, identity, waiting)
        in LinkDebrids.WAITS -> if (waiting != null && !source.cached) checkNotNull(links).download(service, source, identity, waiting)
            else checkNotNull(links).prepare(service, source, identity)
                ?: throw IllegalStateException(L10n.tr(R.string.t_this_link_is_no_longer_cached, "This link is no longer cached on %1\$s. Refresh sources.", DebridServices.name(service)))
        else -> checkNotNull(links).prepare(service, source, identity)
            ?: throw IllegalStateException(L10n.tr(R.string.t_this_link_is_no_longer_cached, "This link is no longer cached on %1\$s. Refresh sources.", DebridServices.name(service)))
    }

    /** Connected services that can only tell whether a link is cached by trying it. */
    fun checkOnPlayServices(): List<String> = activeServices().filter { it in LinkDebrids.CHECK_ON_PLAY }

    /**
     * Tries up to [LinkDebrids.CHECK_LIMIT] links in order on the check-on-play services and returns the first
     * one that turns out to be cached, or null. [only] tries them on that service alone (its logo chosen on the links
     * page). [progress] reports each attempt as (number, total, service).
     */
    fun prepareFirstCached(candidates: List<SourceItem>, identity: PlaybackIdentity, only: String? = null,
                           progress: (Int, Int, String) -> Unit = { _, _, _ -> }): PreparedSource.Links? {
        validateIdentity(identity)
        val services = checkOnPlayServices().filter { only == null || it == only }
        if (services.isEmpty()) return null
        val api = checkNotNull(links)
        val tries = candidates.filter { HASH.matches(it.infoHash.lowercase(Locale.ROOT)) &&
            !(identity.type == "series" && EpisodeFilename.isExplicitMismatch(it.title, identity.season, identity.episode)) &&
            // Names Real-Debrid's copyright filter refuses would only use up the tries.
            services.any { service -> service != RealDebridFilter.SERVICE || !RealDebridFilter.refused(it) } }
            .take(LinkDebrids.CHECK_LIMIT)
        tries.forEachIndexed { index, source ->
            // Always in the viewer's own order, also when Torrentio marks the link as cached on a later one.
            for (service in services) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException(L10n.tr(R.string.t_source_preparation_cancelled, "Source preparation cancelled."))
                if (service == RealDebridFilter.SERVICE && RealDebridFilter.refused(source)) continue
                progress(index + 1, tries.size, service)
                val began = System.nanoTime()
                var unanswered = false
                val prepared = try { api.prepare(service, source, identity) }
                    catch (error: InterruptedException) { throw error }
                    // A rejected key fails every link the same way; say so instead of trying the rest.
                    catch (error: ApiException) {
                        // Told to slow down (Debrid-Link locks the account out for an hour): more tries only make it worse.
                        if (error.code == 401 || error.code == 403 || error.errorKey == "floodDetected") throw error
                        unanswered = error.code == 0 || error.code >= 500; null
                    }
                    // Real-Debrid is refusing every add on the account for a while: the other links would only be refused too.
                    catch (error: RealDebridPausedException) { throw error }
                    catch (_: IllegalStateException) { null }
                // Debrid stats: these services only say whether a link is cached by trying it.
                val hit = prepared != null && prepared.files.isNotEmpty()
                DebridStats.cacheCheck(service, 1, if (hit) 1 else 0, (System.nanoTime() - began) / 1_000_000, unanswered)
                if (hit) return prepared
            }
        }
        return null
    }

    fun streamUrl(prepared: PreparedSource.Links, file: DebridFile): String = checkNotNull(links).streamUrl(prepared, file)

    private fun prepareTorBox(source: SourceItem, identity: PlaybackIdentity, waiting: ((String, Int) -> Unit)? = null): PreparedSource.Files {
        val hash = source.infoHash.lowercase(Locale.ROOT)
        require(HASH.matches(hash)) { "The selected source has no valid torrent hash." }
        // A link just found cached goes straight on: prepareCached checks it once more itself.
        if (source.cached || hash in torbox.cached(listOf(hash))) return torbox.prepareCached(source, identity)
        check(!source.cached) { L10n.tr(R.string.t_this_source_is_no_longer_cached_3, "This source is no longer cached. Refresh sources before starting a cloud download.") }
        var line = L10n.tr(R.string.t_waiting_for_torbox, "Waiting for TorBox…"); var percent = -1
        waiting?.invoke(line, percent)
        val transfer = torbox.addMagnet(hash)
        // Cached transfers normally expose files immediately. Uncached transfers stay in TorBox;
        // a bounded wait keeps the UI from spinning indefinitely and never deletes user transfers.
        val began = monotonicNanos()
        var deadline = began + if (waiting == null) 20_000_000_000L else STALLED_NANOS
        var missed = 0
        do {
            if (Thread.currentThread().isInterrupted) throw InterruptedException(L10n.tr(R.string.t_source_preparation_was_cancelled, "Source preparation was cancelled."))
            val folder = try {
                torbox.folder("torrents", transfer)
            } catch (error: ApiException) {
                // A freshly accepted transfer may not have appeared in the library yet.
                if (error.code == 404 || error.errorKey == "ITEM_NOT_FOUND") null
                // One lost answer isn't the end of a long wait.
                else if (waiting != null && error.code != 401 && error.code != 403 && ++missed <= 4) null else throw error
            }
            if (folder != null && folder.ready && folder.files.isNotEmpty()) {
                check(folder.id == transfer && folder.kind == "torrents") { L10n.tr(R.string.t_torbox_returned_a_different_transfer_open, "TorBox returned a different transfer. Open the selected file in your cloud library.") }
                val videos = folder.files.map { VideoCandidate(it.id, it.name, it.size) }
                val eligible = EpisodeFilename.choices(videos, source.title, identity)
                val files = eligible.map { CloudFile(it.id, it.name, it.size) }
                val preferred = EpisodeFilename.preferredId(eligible, source.title) ?: files.singleOrNull()?.id
                return PreparedSource.Files(folder, files, identity, preferred)
            }
            if (folder != null) missed = 0
            if (waiting != null && folder != null && folder.percent > percent) {
                percent = folder.percent; deadline = monotonicNanos() + STALLED_NANOS
                if (percent > 0) line = L10n.tr(R.string.t_torbox_is_fetching_x, "TorBox is fetching this release · %1\$s%%", percent)
            }
            val remaining = deadline - monotonicNanos()
            if (remaining <= 0) break
            if (waiting == null) pause(minOf(1_500, (remaining + 999_999) / 1_000_000))
            // Often at first, then every 10 s as TorBox asks; [waiting] is told each second, so Back ends the wait at once.
            else repeat(if (monotonicNanos() - began < 20_000_000_000L) 2 else 10) { waiting(line, percent); pause(1_000) }
        } while (!Thread.currentThread().isInterrupted)
        throw IllegalStateException(L10n.tr(R.string.t_this_transfer_is_not_ready_to, "This transfer is not ready to play yet. It remains in your TorBox library; try again once TorBox has finished processing it."))
    }

    /** Compatibility for callers that can handle only a single, unambiguous stream. */
    fun resolve(source: SourceItem, identity: PlaybackIdentity): String = when (val prepared = prepare(source, identity)) {
        is PreparedSource.Direct -> prepared.url
        is PreparedSource.OffcloudFiles -> prepared.files.singleOrNull()?.url
            ?: throw IllegalStateException(L10n.tr(R.string.t_choose_a_video_file_before_playing, "Choose a video file before playing."))
        is PreparedSource.Links -> prepared.files.singleOrNull()?.let { streamUrl(prepared, it) }
            ?: throw IllegalStateException(L10n.tr(R.string.t_choose_a_video_file_before_playing, "Choose a video file before playing."))
        is PreparedSource.Files -> {
            val file = prepared.automaticFile ?: throw IllegalStateException(L10n.tr(R.string.t_this_source_contains_multiple_video_versions, "This source contains multiple video versions. Choose a video file before playing."))
            val url = if (prepared.accountTag != null) prepared.resolvedUrls.getValue(file.id)
                else torbox.streamUrl(prepared.folder.kind, prepared.folder.id, file.id)
            require(isHttps(url)) { "TorBox did not return a supported HTTPS playback link." }
            url
        }
    }

    private fun validateIdentity(identity: PlaybackIdentity) {
        // Usenet name-search links have no catalog title: they play under their own "nzb:" id.
        require(IMDB_ID.matches(identity.imdbId) || UsenetSearch.isNameSearch(identity)) { "This title has no supported IMDb identifier." }
        require(identity.type == "movie" || identity.type == "series") { "This media type is not supported." }
        require(identity.type != "series" || (identity.season >= 0 && identity.episode > 0)) {
            L10n.tr(R.string.t_choose_an_episode_before_searching_for, "Choose an episode before searching for sources.")
        }
    }

    private fun requestHeaders(stream: JSONObject): Map<String, String> {
        val request = stream.optJSONObject("behaviorHints")?.optJSONObject("proxyHeaders")?.optJSONObject("request")
            ?: return emptyMap()
        return request.keys().asSequence().mapNotNull { name ->
            val value = request.optString(name)
            // Header names and values must not smuggle extra lines into the request.
            if (name.isBlank() || name.any { it <= ' ' || it == ':' } || value.any { it == '\r' || it == '\n' }) null
            else name to value
        }.take(20).toMap()
    }

    /** Addon direct links may be plain HTTP; debrid links stay HTTPS-only. */
    private fun isWebLink(value: String): Boolean = try {
        val uri = URI(value)
        (uri.scheme.equals("https", true) || uri.scheme.equals("http", true)) && !uri.host.isNullOrBlank() && uri.userInfo == null
    } catch (_: Exception) { false }

    private fun isHttps(value: String): Boolean = try {
        val uri = URI(value)
        uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() && uri.userInfo == null
    } catch (_: Exception) { false }

    private companion object {
        /** Threads reading providers' answers: under the link list's own (Android: higher is lower; 10 is "background"). */
        private const val SEARCH_PRIORITY = 6
        val HASH = Regex("[a-f0-9]{40}")
        /** Services whose cached link can be asked for without adding anything to the account. */
        private val NO_TRACE = setOf("offcloud", "premiumize")
        val IMDB_ID = Regex("tt[0-9]{5,12}")
    }
}

/**
 * A torrent's own name, which Real-Debrid judges, when the add-on sends it apart from the file name (checked against
 * live answers 2026-11-17): `behaviorHints.folderName` (Meteor, MediaFusion, AIOStreams), else the first line of the
 * old `title` field (Torrentio and its forks: TorrentsDB, KnightCrawler). Formatted `description`s (Comet, StremThru
 * Torz) hold tags such as "WEB-DL · HEVC", never the name, so they are not read; Comet's file name already is the
 * torrent's title.
 */
internal fun torrentNameOf(stream: JSONObject, title: String): String {
    val folder = stream.optJSONObject("behaviorHints")?.optString("folderName").orEmpty().trim()
    val legacy = if (stream.optString("description").isBlank()) stream.optString("title").lineSequence().firstOrNull().orEmpty().trim() else ""
    return folder.ifBlank { legacy }.take(500).takeIf { it != title }.orEmpty()
}


internal data class VideoCandidate(val id: Long, val name: String, val size: Long)

/** The adapter never treats a provider's zero-based file index as a TorBox file ID. */
internal interface SourceTorBox {
    fun cached(hashes: List<String>): Set<String>
    fun addMagnet(hash: String): Long
    fun folder(kind: String, id: Long): CloudFolder
    fun streamUrl(kind: String, folderId: Long, fileId: Long): String
    fun prepareCached(source: SourceItem, identity: PlaybackIdentity): PreparedSource.Files =
        error(L10n.tr(R.string.t_cached_torbox_resolution_is_unavailable, "Cached TorBox resolution is unavailable."))
}

/** File selection intentionally does not equate a provider's zero-based fileIdx with a TorBox file id. */
internal object EpisodeFilename {
    private val videoExtension = Regex("(?i)\\.(mkv|mp4|m4v|avi|mov|ts|m2ts|mts|webm|mpg|mpeg|wmv|flv)$")
    private val sample = Regex("(?i)(?:^|[/\\\\ ._-])(?:sample|featurette|proof)(?:[/\\\\ ._-]|$)|(?:^|[/\\\\])(?:extras|trailers)[/\\\\]|[ ._-]trailer\\.[a-z0-9]+$")
    private val seasonEpisode = Regex("(?i)(?:^|[^a-z0-9])s(\\d{1,2})[ ._-]*e(\\d{1,3})((?:(?:[ ._-]*(?:-|to)[ ._-]*e?\\d{1,3})|(?:[ ._-]*e\\d{1,3}))*)")
    private val crossEpisode = Regex("(?i)(?:^|[^a-z0-9])(\\d{1,2})x(\\d{1,3})(?:[ ._-]*-[ ._-]*(\\d{1,3}))?(?=$|[^0-9])")
    private val tailEpisode = Regex("(?i)(?:[ ._-]*(?:-|to)[ ._-]*e?(\\d{1,3}))|(?:[ ._-]*e(\\d{1,3}))")

    /**
     * True when an episode release ("<name> S01E02 …") is clearly another show that add-ons matched loosely on a short
     * title. For the show "Dark": "The Dark", "Dark Angel 2016", "Darkness" and "Web of Darkness" are other shows;
     * "Dark", "Dark 2017" and "DARK" are this one. Words before the title are allowed ("Marvel's Daredevil"), as are a
     * year or a country code after it ("The Office US"), and a leading "The" only when the show has one. Names that
     * share nothing with the title (other languages, other scripts) and season packs are never hidden.
     */
    fun namesAnotherShow(name: String, showTitle: String): Boolean {
        fun plain(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD).replace(Patterns.of("\\p{M}+"), "")
            .lowercase(Locale.ROOT).replace("&", " and ").replace(Patterns.of("['’]"), "").replace(Patterns.of("[^a-z0-9]+"), " ").trim()
        val title = plain(showTitle).split(' ').filter { it.isNotBlank() }
        if (title.isEmpty()) return false
        val release = plain(name)
        val marker = Patterns.of("(?:^| )s\\d{1,2} ?e\\d{1,3}(?!\\d)").find(release) ?: return false
        val lead = release.substring(0, marker.range.first).trim().split(' ').filter { it.isNotBlank() }
            .dropLastWhile { it.matches(Patterns.of("(?:19|20)\\d\\d")) || it in REGIONS }
        if (lead.isEmpty() || lead == title) return false
        val titleHasThe = title.first() == "the"
        if (!titleHasThe && lead == listOf("the") + title) return true
        if (titleHasThe && lead == title.drop(1)) return false
        // Extra words before the title name the same show ("Marvel's Daredevil").
        if (lead.size > title.size && lead.takeLast(title.size) == title && !(lead.size == title.size + 1 && lead.first() == "the")) return false
        // The title followed by more words is another show ("Dark Angel").
        if (lead.size > title.size && lead.take(title.size) == title) return true
        // A word that merely contains the title is another show ("Darkness", "Web of Darkness").
        val joined = title.joinToString("")
        return lead.any { word -> word != joined && word.contains(joined) } && !lead.windowed(title.size).contains(title)
    }

    private val REGIONS = setOf("us", "uk", "au", "nz", "ca")

    /**
     * A film offered for an episode: add-ons match "Dark" to "Dark (2026) 1080p HDRip [Telugu + Hindi]". Episode links
     * name the episode or the season ("S01E02", "1x02", "Season 1", "Complete"); a name with none of that but a year
     * is a movie. Daily shows (dated "2026.11.14") and absolute numbering ("Show - 02") are never hidden.
     */
    fun namesAMovie(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        if (DATED.containsMatchIn(lower) || SEASON_OR_EPISODE.containsMatchIn(lower) || ABSOLUTE.containsMatchIn(lower)) return false
        return YEAR.containsMatchIn(lower)
    }
    private val DATED = Regex("(?:19|20)\\d\\d[ ._-]\\d{1,2}[ ._-]\\d{1,2}(?!\\d)")
    private val SEASON_OR_EPISODE = Regex("(?<![a-z0-9])(?:s\\d{1,2}|e\\d{1,4}|ep ?\\d{1,4}|\\d{1,2}x\\d{1,3}|seasons?|series|episodes?|complete|saison|staffel|temporada|stagione)(?![a-z])")
    private val ABSOLUTE = Regex(" - \\d{1,4}(?![0-9a-z])")
    private val YEAR = Regex("(?<!\\d)(?:19|20)\\d\\d(?!\\d)")

    fun isExplicitMismatch(name: String, season: Int, episode: Int): Boolean {
        val markers = episodes(name)
        return markers.isNotEmpty() && (season to episode) !in markers
    }

    /** Preserve every eligible edition, in service order; choice belongs to the user. */
    /** The playable video files (no samples) among [files]. */
    fun videos(files: List<VideoCandidate>) = files.filter { it.id >= 0 && videoExtension.containsMatchIn(it.name) && !sample.containsMatchIn(it.name) }

    fun choices(files: List<VideoCandidate>, sourceTitle: String, identity: PlaybackIdentity): List<VideoCandidate> {
        val videos = files.filter { it.id >= 0 && videoExtension.containsMatchIn(it.name) && !sample.containsMatchIn(it.name) }
        if (videos.isEmpty()) throw IllegalStateException(L10n.tr(R.string.t_this_transfer_does_not_contain_a, "This transfer does not contain a playable video file yet."))
        if (videos.groupBy { it.id }.any { (_, entries) -> entries.distinct().size > 1 }) {
            throw IllegalStateException(L10n.tr(R.string.t_torbox_returned_conflicting_video_file_identifiers, "TorBox returned conflicting video file identifiers. Refresh the cloud folder before selecting a file."))
        }
        val unique = videos.distinctBy { it.id }
        if (identity.type == "movie") return unique
        val matches = unique.filter { (identity.season to identity.episode) in episodes(it.name) }
        if (matches.isNotEmpty()) return matches
        val exact = unique.filter { filenameKey(it.name) == filenameKey(sourceTitle) && !isExplicitMismatch(it.name, identity.season, identity.episode) }
        if (exact.size == 1) return exact
        if (unique.size == 1 && !isExplicitMismatch(unique[0].name, identity.season, identity.episode)) return unique
        if (unique.all { isExplicitMismatch(it.name, identity.season, identity.episode) }) {
            throw IllegalStateException(L10n.tr(R.string.t_this_source_contains_a_different_episode, "This source contains a different episode. Choose another source."))
        }
        throw IllegalStateException(L10n.tr(R.string.t_this_pack_s_episode_files_could, "This pack's episode files could not be matched safely. Select the correct file and identify its episode from TorBox Cloud."))
    }

    fun preferredId(files: List<VideoCandidate>, sourceTitle: String): Long? =
        files.filter { filenameKey(it.name) == filenameKey(sourceTitle) }.singleOrNull()?.id

    fun select(files: List<VideoCandidate>, sourceTitle: String, identity: PlaybackIdentity): VideoCandidate {
        val videos = files.filter { videoExtension.containsMatchIn(it.name) && !sample.containsMatchIn(it.name) }
        if (videos.isEmpty()) throw IllegalStateException(L10n.tr(R.string.t_this_transfer_does_not_contain_a, "This transfer does not contain a playable video file yet."))
        val exact = videos.filter { filenameKey(it.name) == filenameKey(sourceTitle) }
        if (exact.size == 1 && (identity.type != "series" || !isExplicitMismatch(exact[0].name, identity.season, identity.episode))) {
            return exact[0]
        }
        if (identity.type == "series") {
            val matched = videos.filter { (identity.season to identity.episode) in episodes(it.name) }
            if (matched.size == 1) return matched[0]
            if (matched.size > 1) throw IllegalStateException(L10n.tr(R.string.t_this_pack_has_multiple_files_for, "This pack has multiple files for the selected episode. Choose another source or select the file from TorBox Cloud."))
        }
        if (videos.size == 1) {
            val only = videos[0]
            if (identity.type == "series" && isExplicitMismatch(only.name, identity.season, identity.episode)) {
                throw IllegalStateException(L10n.tr(R.string.t_this_source_contains_a_different_episode, "This source contains a different episode. Choose another source."))
            }
            return only
        }
        throw IllegalStateException(L10n.tr(R.string.t_this_pack_contains_multiple_videos_and, "This pack contains multiple videos and the correct file could not be identified safely. Choose another source or select a file from TorBox Cloud."))
    }

    private fun filenameKey(value: String): String = value.substringAfterLast('/').substringAfterLast('\\')
        .replace(videoExtension, "").lowercase(Locale.ROOT).replace(Patterns.of("[^\\p{L}\\p{N}]+"), " ").trim()

    private fun episodes(name: String): Set<Pair<Int, Int>> {
        val found = mutableSetOf<Pair<Int, Int>>()
        seasonEpisode.findAll(name).forEach { match ->
            val season = match.groupValues[1].toInt()
            var previous = match.groupValues[2].toInt()
            found += season to previous
            tailEpisode.findAll(match.groupValues[3]).forEach { tail ->
                val rangeEnd = tail.groupValues[1].toIntOrNull()
                if (rangeEnd != null) {
                    // Bound ranges to avoid accepting malformed huge packs as every possible episode.
                    if (rangeEnd >= previous && rangeEnd - previous <= 100) {
                        for (episode in previous..rangeEnd) found += season to episode
                    }
                    previous = rangeEnd
                } else {
                    previous = tail.groupValues[2].toInt()
                    found += season to previous
                }
            }
        }
        crossEpisode.findAll(name).forEach { match ->
            val season = match.groupValues[1].toInt()
            val start = match.groupValues[2].toInt()
            val end = match.groupValues[3].toIntOrNull() ?: start
            if (end >= start && end - start <= 100) for (episode in start..end) found += season to episode
        }
        return found
    }
}

/**
 * AIOStreams can list a file in the viewer's library twice: as an indexer result and as the library copy, with a
 * slightly different name and play address. Same add-on, both in the library and the same size to the byte: one file,
 * so only one stays, the copy that names its indexer.
 */
internal object LibraryCopies {
    fun merge(items: List<SourceItem>): List<SourceItem> {
        fun key(item: SourceItem) = item.sizeBytes?.takeIf { item.inLibrary && item.addon == AddonBadges.AIOSTREAMS && it > 0 }?.let { "${item.provider}|$it" }
        val keep = items.filter { key(it) != null }.groupBy(::key).mapValues { (_, copies) -> copies.firstOrNull { it.indexer.isNotBlank() } ?: copies.first() }
        return items.filter { item -> key(item)?.let { keep[it] === item } ?: true }
    }
}
