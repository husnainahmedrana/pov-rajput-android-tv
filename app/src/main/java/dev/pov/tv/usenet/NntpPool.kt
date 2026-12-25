package dev.pov.tv.usenet

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Where articles come from: one news server's connections, or several servers tried in turn. */
interface ArticleSource : Closeable {
    /** How many articles can download at once, which sizes the read-ahead. */
    val connections: Int
    val requestCapacity: Int get() = connections
    /**
     * Connections one server gives a seek's first batch ([UsenetStream.jumpBatch] on a fast line): with several main
     * providers sharing articles, their connections together are many more than a line carries at once, and a batch
     * that size made every article (the awaited one too) share the line 46 ways: 11.5 s to first bytes (7059).
     */
    val jumpConnections: Int get() = connections
    /** Queues an article; [urgent] ones (what the player is waiting on) go ahead of read-ahead. */
    fun fetch(messageId: String, urgent: Boolean = false): Fetch
    /** Moves a queued article to the front: the player has reached it before a connection did. */
    fun hurry(fetch: Fetch)
    /**
     * A second copy of an article the player is waiting on: from another provider when there is one (a slow article
     * is often slow on every connection to the same servers, as they fetch it from slower storage), else as [fetch].
     */
    fun fetchBackup(messageId: String): Fetch = fetch(messageId, urgent = true)
    /** For the log: connections signed in / allowed, idle, and articles waiting for one ("12/20 · 3 idle · 7 queued"). */
    fun stats(): String = ""
    /** The line's recent best download speed in bytes per second, from articles that arrived; 0 before any has. */
    fun lineRate(): Long = 0
    /** The news server's round trip in ms; 0 before it is known. */
    fun pingMs(): Long = 0
    /** The most articles to ask for at once right after a jump. */
    val jumpMost: Int get() = Int.MAX_VALUE
    /** The player jumped (or started): preview builds log which provider brings each of the next articles. */
    fun jumped() {}
}

/** One article being fetched. [await] blocks until it is decoded or has failed. */
class Fetch internal constructor(val messageId: String) {
    private val lock = Object()
    @Volatile private var segment: Segment? = null
    @Volatile private var failure: IOException? = null
    @Volatile internal var cancelled = false
    /** What the player is waiting on (or a backup copy of it): only an idle connection takes it, see [NntpPool.take]. */
    @Volatile internal var urgent = false
    /** The copy came from a backup provider (ProviderChain), not the main one: for the log. */
    @Volatile var fromBackupProvider = false; internal set
    internal var attempts = 0
    /** When a connection took it (nanoTime), 0 while it waits its turn: how long an article is overdue, see [UsenetStream]. */
    @Volatile internal var takenAt = 0L; private set
    /** A chain's article this one fetches for: taken when this is. */
    private var parent: Fetch? = null
    internal fun taken() { takenAt = System.nanoTime(); parent?.takenAt = takenAt }
    internal fun fetchesFor(outer: Fetch) { parent = outer; if (takenAt > 0) outer.takenAt = takenAt }
    /** From taken to here (ms); 0 until it came. */
    @Volatile internal var tookMs = 0L; private set
    /** Diagnostics for urgent fetches (a seek's article): when it was sent, how long its connection had been idle,
     *  and when the answer and its first [NntpPool.FIRST_PIECE] bytes came (ms since sent; 0: not yet). */
    internal var sentAt = 0L
    internal var idleBefore = -1L
    internal var connectionNumber = 0
    internal var answerMs = 0L
    internal var pieceMs = 0L
    private var listener: ((Fetch) -> Unit)? = null
    internal var onCancel: (() -> Unit)? = null

    val done: Boolean get() = segment != null || failure != null
    val result: Segment? get() = segment
    internal val error: IOException? get() = failure

    /**
     * The article while it arrives: its layout over the array being decoded into, of which the first [partialReady]
     * bytes are final. The player reads them at once instead of waiting for the whole article (~3.5 s for 740 KB at
     * the 1.7 Mbit/s one connection got from a far server, 2026-11-29); [result] still ends it, checksum checked.
     * A checksum failure fetches the article again into a new array, which replaces this one.
     */
    @Volatile var partial: Segment? = null; private set
    @Volatile var partialReady = 0; private set
    /** Told of progress ([progress]), for a fetch passing it on (ProviderChain's outer fetch). */
    @Volatile internal var onProgress: ((Fetch) -> Unit)? = null

    /** Progress of an inner fetch (another provider's): its layout and ready count, taken over as they are. */
    internal fun progressFrom(layout: Segment, ready: Int) {
        synchronized(lock) {
            if (done) return
            partial = layout; partialReady = ready
            lock.notifyAll()
        }
        onProgress?.invoke(this)
    }

    internal fun progress(layout: Segment?, ready: Int) {
        synchronized(lock) {
            if (done) return
            if (layout != null) { partial = layout; partialReady = 0 }
            if (partial == null) return
            partialReady = ready
            lock.notifyAll()
        }
        onProgress?.invoke(this)
    }

    /**
     * The whole article, or what has arrived of it once [enough] says it will do (it is given the partial layout and
     * how many bytes of it are ready), or null when [timeoutMs] passes first. Wakes as bytes arrive.
     */
    fun awaitProgress(timeoutMs: Long, enough: (Segment, Int) -> Boolean): Pair<Segment, Int>? {
        synchronized(lock) {
            fun current(): Pair<Segment, Int>? = segment?.let { it to it.size }
                ?: partial?.let { layout -> partialReady.let { ready -> if (enough(layout, ready)) layout to ready else null } }
            if (failure == null && current() == null) lock.wait(timeoutMs)
            failure?.let { throw it }
            return current()
        }
    }

    internal fun complete(value: Segment) { finish { segment = value } }
    internal fun fail(error: IOException) { finish { failure = error } }
    private fun finish(set: () -> Unit) {
        val told = synchronized(lock) { if (done) return; tookMs = if (takenAt == 0L) 1 else ((System.nanoTime() - takenAt) / 1_000_000).coerceAtLeast(1); set(); lock.notifyAll(); listener.also { listener = null } }
        told?.invoke(this)
    }
    /** Calls [block] once when this fetch ends (at once when it already has), on whichever thread ended it. */
    internal fun listen(block: (Fetch) -> Unit) {
        synchronized(lock) { if (!done) { listener = block; return } }
        block(this)
    }
    fun cancel() { cancelled = true; onCancel?.invoke() }

    /** The decoded article, or its failure; null when [timeoutMs] passes first. */
    fun await(timeoutMs: Long): Segment? {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        synchronized(lock) {
            // Bytes arriving wake it too ([progress]): it goes on waiting for the whole article.
            while (segment == null && failure == null) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                lock.wait(left)
            }
            failure?.let { throw it }
            return segment
        }
    }
}

/**
 * Up to [connections] connections to one news server, each a worker thread that takes articles from a shared queue.
 * A worker keeps up to [depth] requests in flight on its connection (pipelining). Connections open when there is work
 * and close after sitting idle, so a paused video doesn't hold the account's connection slots.
 */
class NntpPool(
    private val server: NntpServer,
    override val connections: Int,
    private val depth: Int = 1,
    private val open: (NntpServer) -> Socket = NntpConnection.Companion::openSocket,
    private val idleCloseMs: Long = 45_000,
    private val log: (String) -> Unit = {},
    /** Connections kept open while nothing is downloading (a paused video), instead of closing them all. */
    private val keepOpen: Int = 0
) : ArticleSource {
    /** Workers that have decided to let their connection go but haven't left yet. */
    private var closing = 0
    init { require(connections > 0 && depth in 1..MAX_DEPTH) }
    override val requestCapacity: Int get() = connections * depth
    override val jumpConnections: Int get() = minOf(connections, inUse())
    override val jumpMost: Int get() = if (adaptive) inUse() else Int.MAX_VALUE
    /** Requests out at once with [inUse] connections downloading. */
    internal val requestsInUse: Int get() = minOf(connections, inUse()) * depth

    /** Whether only as many connections download at once as the line needs ([inUse]); set for playback ([adapt]). */
    @Volatile private var adaptive = false
    @Volatile private var settledAt = 0L
    /** Half as many again download: the video was about to run out. */
    @Volatile private var hungry = false
    @Volatile private var lowSince = 0L
    /** What one connection brings when they don't crowd each other: the best middle value of the last [RATE_SAMPLES] articles. */
    @Volatile private var clearRate = 0L
    private val rates = ArrayDeque<Long>()

    fun adapt() { adaptive = true; jumped() }
    override fun jumped() { settledAt = System.nanoTime() + SETTLE_MS * 1_000_000; hungry = false }

    /**
     * How many connections download at once. More than fill the line only share it, and every article takes longer: the
     * same provider and file started in 12.3 s with 20 connections and 7.7 s with 10, seeks took 4–5 s against 2–3 s
     * (55 Mbit/s line, 5–6 Mbit/s a connection; onn, 2026-12-26). So: enough for [PLENTY], never fewer than
     * [LEAST_IN_USE]. A server far away, whose connections bring little each, gets as many as that takes. When the
     * player runs low even so, half as many again. Not by the line's measured speed: a full buffer topping up read as
     * 81 Mbit/s on that line, and all 60 connections let loose when 4 s were left made the next seek take 9 s.
     */
    internal fun inUse(): Int {
        if (!adaptive || connections <= LEAST_IN_USE) return connections
        // Low for a while, not just the moment after a seek: more connections are opened then, and those start slowly.
        val now = System.nanoTime()
        if (now < settledAt || !PlayerBuffer.low(hungry)) { lowSince = 0L; hungry = false }
        else if (lowSince == 0L) lowSince = now
        else if (now - lowSince >= HUNGRY_AFTER_MS * 1_000_000) hungry = true
        // Measured in this play only: what is kept from earlier ones was measured with the line crowded.
        val each = clearRate.takeIf { it > 0 } ?: return LEAST_IN_USE.coerceAtMost(connections)
        val wanted = maxOf((PLENTY + each - 1) / each, LEAST_IN_USE.toLong())
        return (if (hungry) wanted * 3 / 2 else wanted).coerceIn(LEAST_IN_USE.toLong(), connections.toLong()).toInt()
    }
    private val queue = ArrayDeque<Fetch>()
    private val lock = Object()
    /** Questions which articles exist ([missing]), answered by a connection with nothing in flight. */
    private class Check(val ids: List<String>) { val answer = java.util.concurrent.CompletableFuture<List<String>>() }
    private val checks = ArrayDeque<Check>()
    /** What [take] gives a worker when a [Check] waits instead of an article. */
    private val checkTurn = Fetch("")
    @Volatile private var closed = false
    private var workers = 0
    /** How many connections the server has let us have; drops when it refuses one. */
    private var limit = connections
    /**
     * When a connection the server turned away for being one too many (not a wrong login) may be tried again: the
     * slot is often busy only for a moment (the availability check's own connection, a closing one), so the session
     * shouldn't run short of it for good. 0: nothing to win back.
     */
    private var regrowAt = 0L
    private val sockets = java.util.concurrent.ConcurrentHashMap.newKeySet<NntpConnection>()
    private var idle = 0
    private val live = AtomicInteger()
    override fun stats(): String = synchronized(lock) { "${live.get()}/$limit signed in · $idle idle · ${queue.count { !it.cancelled }} queued" }
    /**
     * How fast one connection to this server brings an article now (bytes/s), from how long recent article bodies took
     * to arrive, smoothed so one odd article doesn't swing it; 0 before any has. Providers here slow down and recover
     * at random (evenings, routes), so [ProviderChain] gives more of the work to whichever is quicker at the moment.
     */
    @Volatile var connectionRate = 0L; private set
    /**
     * The same over about the last [USUAL_SMOOTHING] articles, and kept between plays: which provider is usually the
     * quicker one. The last few articles swing too much for that: the leader after a seek changed almost at random, and
     * seeks led by the slower two took 6–9 s against 4–5 s with the quickest (onn, 2026-12-26).
     */
    @Volatile var usualRate = 0L; private set
    private var usualCount = 0L
    /** What an earlier play measured ([usualRate]), as a starting point this play's articles soon outweigh. */
    fun rememberRate(rate: Long) { if (rate > 0) synchronized(arrivals) { usualRate = rate; usualCount = USUAL_SMOOTHING / 2 } }

    private fun noteBodyRate(size: Int, nanos: Long) {
        if (nanos <= 0 || size < MIN_RATE_ARTICLE) return
        val rate = size * 1_000_000_000L / nanos
        connectionRate = if (connectionRate == 0L) rate else (connectionRate * (RATE_SMOOTHING - 1) + rate) / RATE_SMOOTHING
        synchronized(arrivals) {
            // A plain average until enough articles have come, so one odd first article doesn't stick.
            val weight = if (usualRate == 0L) 1L else minOf(usualCount + 1, USUAL_SMOOTHING)
            usualRate = (usualRate * (weight - 1) + rate) / weight; usualCount = weight
            rates.addLast(rate); if (rates.size > RATE_SAMPLES) rates.removeFirst()
            if (rates.size >= 2) clearRate = maxOf(clearRate, rates.sorted()[(rates.size - 1) / 2])
        }
    }

    /** Signed-in connections waiting for work, less the urgent articles already queued for them: how soon an urgent one starts. */
    internal val freeForUrgent: Int get() = synchronized(lock) { idle - queue.count { it.urgent && !it.cancelled } }
    /** Decoded bytes delivered, for speed readouts. */
    val bytes = AtomicLong()
    /** For [UsenetStats]: articles delivered and refused as missing, articles this (backup) provider rescued, decoded bytes, best speed. */
    val statArticles = AtomicLong(); val statMissing = AtomicLong(); val statRescued = AtomicLong(); val statBytes = AtomicLong()
    @Volatile var statBestRate = 0L
    /** Articles that arrived (when, bytes) over the last [RATE_SPAN_MS], for [lineRate]. */
    private val arrivals = ArrayDeque<Pair<Long, Int>>()
    @Volatile private var peakRate = 0L
    @Volatile private var peakAt = 0L

    private fun noteArrival(size: Int) {
        val now = System.nanoTime() / 1_000_000
        synchronized(arrivals) {
            arrivals.addLast(now to size)
            while (arrivals.isNotEmpty() && now - arrivals.first().first > RATE_SPAN_MS) arrivals.removeFirst()
            // Only a span with a few articles in it says how fast the line is (one article alone says one connection).
            if (arrivals.size >= 4) {
                val span = maxOf(1000L, now - arrivals.first().first)
                val rate = arrivals.sumOf { it.second.toLong() } * 1000 / span
                if (rate >= peakRate || now - peakAt > PEAK_HOLD_MS) { peakRate = rate; peakAt = now }
                if (rate > statBestRate) statBestRate = rate
            }
        }
    }

    /**
     * The line's best recent speed (bytes/s): the fastest [RATE_SPAN_MS] stretch seen in the last [PEAK_HOLD_MS], so a
     * quiet moment (paused, buffer full) doesn't make it look slow. 0 until enough articles have arrived.
     */
    override fun lineRate(): Long = peakRate

    /** Recent round trips (request to the server's answer) on an empty pipeline, for [pingMs]. */
    private val pings = ArrayDeque<Long>()

    private fun notePing(ms: Long) {
        if (ms < 0) return
        synchronized(pings) { pings.addLast(ms); while (pings.size > PING_SAMPLES) pings.removeFirst() }
    }

    /**
     * The server's round trip in ms: the quickest of the last [PING_SAMPLES] answers on an empty pipeline (the quickest,
     * as a busy line only ever adds to it). 0 until one has come.
     */
    override fun pingMs(): Long = synchronized(pings) { pings.minOrNull() ?: 0 }
    /** Bytes as they arrive from the server (encoded, about 2% over the decoded size): a live meter. */
    val received = AtomicLong()
    private val count: (Int) -> Unit = { received.addAndGet(it.toLong()) }
    /** Why the server last refused a connection (wrong password, too many connections), if it did. */
    @Volatile var refusal: NntpRefusedException? = null; private set
    /** Connections now signed in. */
    val connected: Int get() = live.get()
    /** When the first connection of this pool was signed in (System.nanoTime), 0 until then: for the start-time readout. */
    @Volatile var firstConnectedAt = 0L; private set

    /**
     * Signs in up to [count] connections now, before any article is asked for: the NZB is still downloading, and the
     * sign-ins (TLS + login, 0.5–3 s each) are then done by the time the first articles are wanted. Each worker signs
     * in and waits for work; unused ones close after the usual idle time.
     */
    fun prestart(count: Int) {
        synchronized(lock) {
            if (closed) return
            val target = minOf(count, mostOpen())
            while (workers < target) {
                workers++
                Thread({ work() }, "nntp-${workers}").apply { isDaemon = true }.start()
            }
        }
    }

    override fun fetch(messageId: String, urgent: Boolean): Fetch {
        val fetch = Fetch(messageId)
        enqueue(fetch, urgent)
        return fetch
    }

    /**
     * Which of [ids] the server doesn't have, asked on one of this pool's own connections between articles: a separate
     * sign-in is one too many for an account whose connections are all streaming (TorBox: 10), so it was refused and
     * the check never got an answer. Throws when none is free within [timeoutMs] or the server can't say.
     */
    fun missing(ids: List<String>, timeoutMs: Long = CHECK_TIMEOUT_MS): List<String> {
        if (ids.isEmpty()) return ids
        val check = Check(ids)
        synchronized(lock) {
            if (closed || limit == 0) throw IOException("No connection for the check.")
            checks.addLast(check)
            if (idle == 0 && workers < mostOpen()) {
                workers++
                Thread({ work() }, "nntp-${workers}").apply { isDaemon = true }.start()
            } else lock.notify()
        }
        try { return check.answer.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
        catch (error: java.util.concurrent.ExecutionException) { throw error.cause as? IOException ?: IOException(error.cause) }
        catch (_: java.util.concurrent.TimeoutException) { throw IOException("No connection was free for the check.") }
        finally { synchronized(lock) { checks.remove(check) } }
    }

    override fun hurry(fetch: Fetch) {
        synchronized(lock) { if (queue.remove(fetch)) { fetch.urgent = true; queue.addFirst(fetch); lock.notify() } }
    }

    private fun enqueue(fetch: Fetch, urgent: Boolean) {
        synchronized(lock) {
            if (closed) { fetch.fail(IOException(L10n.tr(R.string.t_the_news_connection_is_closed, "The news connection is closed."))); return }
            if (limit == 0) { fetch.fail(refusal ?: IOException(L10n.tr(R.string.t_the_news_server_can_t_be, "The news server can't be reached."))); return }
            val now = System.nanoTime() / 1_000_000
            if (regrowAt in 1..now && limit < connections) { limit++; regrowAt = if (limit < connections) now + REGROW_MS else 0 }
            if (urgent) { fetch.urgent = true; queue.addFirst(fetch) } else queue.addLast(fetch)
            // Another connection when none is free, or when only the seek reserve is ([reserve]: read-ahead leaves it).
            if (idle <= (if (urgent) 0 else reserve()) && workers < mostOpen()) {
                workers++
                Thread({ work() }, "nntp-${workers}").apply { isDaemon = true }.start()
            } else lock.notify()
        }
    }

    /**
     * How many connections may be open: no more than are used ([inUse]). With 20 open and 10 downloading the work went
     * round all of them, and one that has rested starts slowly again: 13 % of a seek's articles went out on a connection
     * just used, against 60 % with 10 open, and each took 2.3 s instead of 1.3 s (onn, 2026-12-26).
     */
    private fun mostOpen() = minOf(limit, inUse())

    /** Free connections kept for a seek's articles while streaming (Fix I); none on a small account. */
    private fun reserve() = if (limit >= RESERVE_FROM) SEEK_RESERVE else 0

    /** Waits for work; null when the pool closes or this worker has been idle long enough to let its connection go. */
    private fun take(block: Boolean): Fetch? {
        synchronized(lock) {
            var deadline = System.nanoTime() + idleCloseMs * 1_000_000
            while (true) {
                if (closed) return null
                if (block && checks.isNotEmpty() && queue.none { it.urgent && !it.cancelled }) return checkTurn
                // Every connection is busy: stop topping up, so the first one to finish its articles answers the check.
                if (!block && checks.isNotEmpty() && idle == 0) return null
                while (true) {
                    // Priority lane: what the player waits on goes only to a connection with nothing in flight, so it
                    // never queues behind other articles in a pipeline (5-10 s each on a slow line). Busy connections
                    // stop topping up meanwhile, so the next one free takes it.
                    val front = queue.peekFirst() ?: break
                    if (front.cancelled) { queue.pollFirst(); continue }
                    if (!block && front.urgent) return null
                    // Fix I: read-ahead never takes the last [reserve] free connections. They stay signed in and idle for
                    // what a seek suddenly needs, which then starts at once: in 6769 a seek let go of the busy connections
                    // and waited ~1.2 s for them to sign in again before anything downloaded (2026-11-29).
                    if (block && !front.urgent && idle < reserve()) break
                    // Enough connections downloading for the line: this one waits, ready for what a seek needs.
                    if (block && !front.urgent && workers - idle - closing > inUse()) break
                    return queue.pollFirst()?.also { it.taken() }
                }
                if (!block) return null
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) {
                    // The last [keepOpen] connections stay through a pause, so playing again needs no new sign-in.
                    // The seek reserve stays too while other connections are downloading ([reserve]).
                    val reserving = workers - idle - closing > 1 && idle < reserve()
                    if (workers - closing <= keepOpen || reserving) { deadline = System.nanoTime() + idleCloseMs * 1_000_000; continue }
                    closing++
                    return null
                }
                idle++
                // Looked at again soon while held back: the player may run low ([inUse]).
                try { lock.wait(if (adaptive && queue.isNotEmpty()) minOf(left, HELD_BACK_MS) else left) } finally { idle-- }
            }
        }
    }

    private fun work() {
        var connection: NntpConnection? = null
        // Concurrent: a cancel on another thread (the player seeking) looks at it, see [abandon].
        val flying = java.util.concurrent.ConcurrentLinkedDeque<Fetch>()
        // A request sent on an empty pipeline times the server's round trip ([pingMs]): nothing queued ahead of it.
        var probe: Fetch? = null
        var probeAt = 0L
        // When this connection last had nothing in flight from (signed in, or its last answer done): for the log.
        var quietSince = System.nanoTime()
        var wasBusy = false
        // The signed-in connection, readable from other threads, and whether it is being let go on purpose.
        val signedIn = java.util.concurrent.atomic.AtomicReference<NntpConnection?>()
        val abandoning = java.util.concurrent.atomic.AtomicBoolean(false)
        // Everything this connection is fetching has been called off (a seek, a closed stream, a backup copy that lost):
        // close it now instead of downloading articles nobody wants (5–10 s each on a slow line); it signs in again in
        // about a second and takes the articles that are wanted.
        // Except one past halfway through its only article: finishing that costs less than signing in again, and on a
        // seek every connection was let go at once, so the download crawled for seconds after each jump (2026-11-28).
        val abandon = {
            val busy = signedIn.get()
            val nearlyDone = busy != null && flying.size == 1 && busy.lastBody > 0 && busy.bodyRead * 2 >= busy.lastBody
            if (busy != null && !nearlyDone && !flying.isEmpty() && flying.all { it.cancelled } && abandoning.compareAndSet(false, true)) busy.close()
        }
        var failures = 0
        // Diagnostics: which connection an article was on and how long it took, to tell a slow connection from a slow line.
        val number = serial.incrementAndGet()
        var kind = ""
        var signedInAt = 0L
        try {
            while (!closed) {
                // Sign in BEFORE taking an article. Taking first let a worker stuck in a slow sign-in (a bad route
                // can take 10–15 s for one TLS handshake) hold the very first articles a video needs, while
                // connections that were already signed in sat idle; now whichever connection is ready first gets them.
                if (connection == null) {
                    try {
                        // A connection signed in ahead of time (see WarmConnections) skips the 1–3 s sign-in.
                        val warm = WarmConnections.take(server)
                        val fresh = warm ?: NntpConnection(server, open, count)
                        fresh.received = count
                        sockets += fresh
                        val signInStarted = System.nanoTime()
                        if (warm == null) try { fresh.connect() } catch (error: IOException) { fresh.close(); sockets -= fresh; throw error }
                        if (closed) { fresh.close(); sockets -= fresh; return }
                        connection = fresh
                        signedIn.set(fresh); abandoning.set(false); quietSince = System.nanoTime()
                        signedInAt = System.nanoTime()
                        kind = if (warm != null) "warm (signed in ${WarmConnections.ageSeconds(warm)} s before)" else "fresh"
                        log("connection $number ${if (warm != null) "reused $kind" else "signed in in ${(signedInAt - signInStarted) / 1_000_000} ms"}")
                        if (live.incrementAndGet() == 1 && firstConnectedAt == 0L) firstConnectedAt = System.nanoTime()
                        failures = 0
                    } catch (error: IOException) {
                        if (closed) return
                        if (error is NntpRefusedException) {
                            // Wrong login or the account's connection limit: this worker steps aside for good. The
                            // others carry on; when it was the last one, what is queued fails with the reason.
                            refusal = error
                            log("connection refused: ${error.message}")
                            // Two workers refused at once both see workers > 1: a limit of 0 also means none is left.
                            val last = synchronized(lock) {
                                limit = maxOf(limit - 1, 0)
                                // A wrong login stays refused; "too many connections" is tried again later.
                                if (error.code != 481 && error.code != 482 && limit > 0) regrowAt = System.nanoTime() / 1_000_000 + REGROW_MS
                                workers == 1 || limit == 0
                            }
                            if (last) failAll(error)
                            return
                        }
                        if (++failures >= 4) {
                            // No route to the server just now. With no connection working at all, the article at the
                            // front fails (the player shows why); a later request tries again.
                            log("connection failed: ${error.message}")
                            if (live.get() == 0) synchronized(lock) { queue.pollFirst() }?.fail(error)
                            return
                        }
                        try { Thread.sleep(500L * failures) } catch (_: InterruptedException) { return }
                        continue
                    }
                }
                // Top up the requests in flight; block for work only when nothing is in flight.
                var wrote = false
                var checkBroke: IOException? = null
                if (flying.isEmpty() && wasBusy) { quietSince = System.nanoTime(); wasBusy = false }
                while (flying.size < depth) {
                    val next = take(block = flying.isEmpty()) ?: break
                    if (next === checkTurn) {
                        val check = synchronized(lock) { checks.pollFirst() } ?: continue
                        try { check.answer.complete(checkNotNull(connection).missing(check.ids)) }
                        catch (error: IOException) { check.answer.completeExceptionally(error); if (error !is CheckRefusedException) { checkBroke = error; break } }
                        continue
                    }
                    if (flying.isEmpty()) { probe = next; probeAt = System.nanoTime() } else if (probe != null && probe !in flying) probe = null
                    // A copy of an article this connection is already fetching (a backup request) belongs on another
                    // connection: here it would only wait behind the first one.
                    if (flying.any { it.messageId == next.messageId }) {
                        synchronized(lock) { queue.addFirst(next); lock.notify() }
                        break
                    }
                    checkNotNull(connection).send("BODY <${next.messageId}>")
                    if (next.urgent) {
                        next.sentAt = System.nanoTime(); next.connectionNumber = number; next.answerMs = 0; next.pieceMs = 0
                        next.idleBefore = if (flying.isEmpty()) (next.sentAt - quietSince) / 1_000_000 else -1
                    }
                    flying.addLast(next); wrote = true
                    next.onCancel = abandon
                }
                checkBroke?.let { error ->
                    // The connection was lost during the check: nothing was in flight, so it only signs in again.
                    log("connection $number dropped during the check (${error.message})")
                    connection?.let { it.close(); sockets -= it; live.decrementAndGet() }
                    connection = null; signedIn.set(null)
                }
                if (checkBroke != null) { if (closed || ++failures >= 6) return else continue }
                if (flying.isEmpty()) break                               // idle for long enough, or closed
                wasBusy = true
                val current = checkNotNull(connection)
                try {
                    if (wrote) current.flush()
                    val (code, text) = current.status()
                    val fetch = flying.removeFirst()
                    if (fetch === probe) { notePing((System.nanoTime() - probeAt) / 1_000_000); probe = null }
                    if (fetch.urgent && fetch.sentAt > 0) fetch.answerMs = (System.nanoTime() - fetch.sentAt) / 1_000_000
                    when (code) {
                        222 -> if (fetch.cancelled) {
                            current.skipBody()
                        } else {
                            val bodyAt = System.nanoTime()
                            val segment = try { current.body { layout, ready ->
                                if (fetch.urgent && fetch.sentAt > 0 && fetch.pieceMs == 0L && ready >= FIRST_PIECE) fetch.pieceMs = (System.nanoTime() - fetch.sentAt) / 1_000_000
                                if (!fetch.cancelled) fetch.progress(layout, ready)
                            } }
                                catch (error: BadArticleException) { fetch.fail(error); continue }   // read whole: the connection is fine
                                catch (error: IOException) { flying.addFirst(fetch); throw error }
                            if (!segment.crcOk) {
                                if (fetch.attempts++ < 1) {
                                    log("article failed its checksum; fetching again")
                                    enqueue(fetch, urgent = true)
                                } else fetch.fail(IOException(L10n.tr(R.string.t_the_article_failed_its_checksum_after, "The article failed its checksum after retrying.")))
                            } else {
                                bytes.addAndGet(segment.size.toLong()); noteArrival(segment.size); noteBodyRate(segment.size, System.nanoTime() - bodyAt)
                                statArticles.incrementAndGet(); statBytes.addAndGet(segment.size.toLong())
                                // Diagnostics (2026-11-29): where a seek's article spends its time. idle: how long its
                                // connection had sat with nothing in flight (-1: it was queued behind another article).
                                if (fetch.urgent && fetch.sentAt > 0) log("urgent article on connection ${fetch.connectionNumber} " +
                                    "(idle ${fetch.idleBefore} ms): answer ${fetch.answerMs} ms · 64 KB ${fetch.pieceMs} ms · " +
                                    "whole ${(System.nanoTime() - fetch.sentAt) / 1_000_000} ms (${segment.size / 1024} KB)")
                                fetch.complete(segment)
                            }
                        }
                        430, 423, 420 -> { statMissing.incrementAndGet(); fetch.fail(MissingArticleException(fetch.messageId)) }
                        else -> { flying.addFirst(fetch); throw IOException("The news server answered $code $text") }
                    }
                } catch (error: IOException) {
                    // A dropped or confused connection: reopen it and ask again for everything that was in flight.
                    current.close(); sockets -= current; connection = null; signedIn.set(null); live.decrementAndGet()
                    if (closed) break
                    val deliberate = abandoning.getAndSet(false)
                    if (deliberate) log("connection $number let go: its articles were no longer wanted; signing in again")
                    else log("connection dropped (${error.javaClass.simpleName}: ${error.message}); ${flying.size} to re-request")
                    while (true) {
                        val fetch = flying.pollLast() ?: break
                        if (fetch.cancelled) continue
                        // A connection let go on purpose (a seek) isn't the article's fault: it doesn't use up a retry.
                        if (!deliberate && fetch.attempts++ >= 3) fetch.fail(error) else enqueue(fetch, urgent = true)
                    }
                    if (!deliberate && ++failures >= 6) return
                    // Let go on purpose: give the server a moment to count the old connection as closed before signing in
                    // again, or an account used up to its connection limit is refused one for a while.
                    if (deliberate) try { Thread.sleep(LET_GO_RECONNECT_DELAY_MS) } catch (_: InterruptedException) { return }
                }
            }
        } finally {
            if (connection != null) { connection.close(); sockets -= connection; live.decrementAndGet() }
            while (true) { val fetch = flying.pollFirst() ?: break; if (closed) fetch.fail(IOException(L10n.tr(R.string.t_the_news_connection_is_closed, "The news connection is closed."))) else enqueue(fetch, urgent = true) }
            synchronized(lock) {
                workers--
                if (closing > 0) closing--
                // Work that arrived while this worker was on its way out still needs a connection.
                if (!closed && queue.isNotEmpty() && idle == 0 && workers < mostOpen()) {
                    workers++
                    Thread({ work() }, "nntp-r").apply { isDaemon = true }.start()
                }
            }
        }
    }

    companion object {
        /** Most requests one connection keeps in flight (Settings → Usenet → provider → Pipeline depth). */
        const val MAX_DEPTH = 20
        private const val REGROW_MS = 60_000L
        private const val CHECK_TIMEOUT_MS = 20_000L
        /** Pause between letting a connection go on purpose and signing it in again. */
        private const val LET_GO_RECONNECT_DELAY_MS = 300L
        /** The stretch [lineRate] measures over, and how long its best value is kept. */
        private const val RATE_SPAN_MS = 4_000L
        private const val PEAK_HOLD_MS = 120_000L
        private const val PING_SAMPLES = 20
        /** [connectionRate] moves 1/this of the way to each new article's speed (about the last 4 articles). */
        private const val RATE_SMOOTHING = 4L
        private const val USUAL_SMOOTHING = 40L
        /** [inUse]: the speed always provided for (60 Mbit/s, a big 4K file with room to spare), and the fewest connections. */
        private const val PLENTY = 60_000_000L / 8
        private const val LEAST_IN_USE = 10
        private const val RATE_SAMPLES = 12
        private const val SETTLE_MS = 10_000L
        private const val HELD_BACK_MS = 500L
        private const val HUNGRY_AFTER_MS = 5_000L
        /** Articles smaller than this (a file's last piece) say little about a connection's speed. */
        private const val MIN_RATE_ARTICLE = 100 * 1024
        /** Connections kept free for a seek, and the account size from which they are ([reserve]). */
        private const val SEEK_RESERVE = 2
        /** The first piece a progressive reader can use, for the urgent-article log. */
        internal const val FIRST_PIECE = 64 * 1024
        private const val RESERVE_FROM = 8
        private val serial = AtomicInteger()
    }

    private fun failAll(error: IOException) {
        failChecks(error)
        synchronized(lock) { while (true) { val fetch = queue.pollFirst() ?: break; fetch.fail(error) } }
    }

    private fun failChecks(error: IOException) {
        synchronized(lock) { while (true) { val check = checks.pollFirst() ?: break; check.answer.completeExceptionally(error) } }
    }

    override fun close() {
        failChecks(IOException("The stream was closed."))
        synchronized(lock) {
            closed = true
            while (true) { val fetch = queue.pollFirst() ?: break; fetch.fail(IOException(L10n.tr(R.string.t_the_news_connection_is_closed, "The news connection is closed."))) }
            lock.notifyAll()
        }
        // Workers blocked on a read notice only when their socket goes away.
        sockets.forEach { it.close() }
    }
}

/**
 * Several news servers in the viewer's order: the first [mains] are main providers, the rest backups.
 *
 * With one main provider every article is asked of it first. With several, the articles are shared among them: each
 * goes to the main provider with the least work waiting for the requests it can carry ([NntpPool.requestCapacity]),
 * so a provider with more connections takes more, and one that answers slower holds its articles longer and is given
 * fewer. When the chosen one doesn't have an article (or can't be reached), the other main providers are asked, then
 * the backups, so a backup still fills the holes in all of them.
 */
/**
 * [totalLimit]: with several main providers, the most articles asked of them at once; 0 = automatic ([limit]). Each
 * provider's own connection number stays its ceiling; within the limit the quicker ones get more ([pickMain]).
 */
class ProviderChain(internal val pools: List<NntpPool>, mains: Int = 1, private val totalLimit: Int = 0) : ArticleSource {
    init { require(pools.isNotEmpty()) { "Add a news provider first." } }
    /** How many of [pools] are main providers (at least one: the first is main even when all were marked backup). */
    val mains: Int = mains.coerceIn(1, pools.size)
    private val mainPools = pools.subList(0, this.mains)
    /** Preview builds: the first articles of a start and after each jump, one line each (provider, wait, size). */
    @Volatile var trace: ((String) -> Unit)? = null
    @Volatile var names: List<String> = emptyList()
    private val traced = AtomicInteger()
    @Volatile private var tracedFrom = System.nanoTime()
    private fun nameOf(index: Int) = names.getOrNull(index) ?: "provider ${index + 1}"
    /**
     * How long one main provider leads after a start or a seek, 0 = never. All of them at once were slower than one alone:
     * the same 4K file seeked in 8–10 s with two or three providers and in 3–4 s with one (onn 4K, 2026-12-26). 40 articles
     * on 52 connections shared the line and came in any order, the ones the player needed next up to 8.6 s later. So for
     * the first seconds the quickest one brings everything, as if it were the only one; then the others join in.
     */
    @Volatile var leadMs = 0L
    @Volatile private var leader = -1
    @Volatile private var leadUntil = 0L
    /** The others joined because the video was about to run out ([PlayerBuffer]); they step back once it is well ahead. */
    @Volatile private var joined = false
    /**
     * The main provider leading now, -1 when they share. After [leadMs] it carries on alone while the player has enough
     * loaded: the others joining in brought no more on a line one provider fills, and the next seek then took 7–8 s
     * instead of 4 with all of them in the way (onn, 2026-12-26). A player that doesn't say how much it has: they join.
     */
    internal fun leading(): Int {
        val current = leader
        if (current < 0) return -1
        if (System.nanoTime() < leadUntil) return current
        val ahead = PlayerBuffer.aheadMs()
        val before = joined
        joined = PlayerBuffer.low(joined)
        if (joined != before) trace?.invoke(if (joined) "the others join: ${ahead / 1000} s loaded" else "${nameOf(current)} leads alone again: ${ahead / 1000} s loaded")
        return if (joined) -1 else current
    }

    override fun jumped() {
        pools.forEach { it.jumped() }
        if (mains > 1 && leadMs > 0) {
            // The quickest by what its connections bring (a few more or fewer connections don't matter past [LEAD_CONNECTIONS]);
            // none measured yet: the viewer's first.
            leader = (0 until mains).maxByOrNull { mainPools[it].usualRate * minOf(mainPools[it].connections, LEAD_CONNECTIONS) } ?: 0
            leadUntil = System.nanoTime() + leadMs * 1_000_000; joined = false
        }
        val log = trace ?: return
        traced.set(0); tracedFrom = System.nanoTime()
        log("connections downloading at once: " + (0 until mains).joinToString(" | ") { "${nameOf(it)} ${pools[it].inUse()} of ${pools[it].connections}" })
        if (leading() >= 0) log("${nameOf(leading())} leads")
        if (mains > 1) log("providers: " + (0 until mains).joinToString(" | ") {
            "${nameOf(it)} ${shares[it].get()} asked, %.1f Mbit/s each (usually %.1f), ping ${pools[it].pingMs()} ms".format(java.util.Locale.ROOT, pools[it].connectionRate * 8 / 1e6, pools[it].usualRate * 8 / 1e6) } + " · ${limitText()}")
    }

    /** Articles each pool is fetching for this chain now, for picking the least busy main provider. */
    private val load = Array(pools.size) { AtomicInteger() }
    override fun stats(): String = if (mains == 1) pools[0].stats()
        else mainPools.joinToString(" | ") { pool -> pool.stats() + pool.connectionRate.takeIf { it > 0 }?.let { " · %.1f Mbit/s each".format(java.util.Locale.ROOT, it * 8 / 1e6) }.orEmpty() }
    /** Main providers download side by side, so their speeds add up. */
    override fun lineRate(): Long = leading().takeIf { it >= 0 }?.let { mainPools[it].lineRate() } ?: maxOf(mainPools.sumOf { it.lineRate() }, pools.maxOf { it.lineRate() })
    override fun pingMs(): Long = mainPools.map { it.pingMs() }.filter { it > 0 }.minOrNull() ?: 0
    override val connections: Int get() = mainPools.sumOf { it.connections }
    override val jumpConnections: Int get() = leading().takeIf { it >= 0 }?.let { mainPools[it].jumpConnections } ?: mainPools.maxOf { it.jumpConnections }
    override val jumpMost: Int get() = leading().takeIf { it >= 0 }?.let { mainPools[it].jumpMost } ?: mainPools.maxOf { it.jumpMost }
    override val requestCapacity: Int get() = if (mains == 1) maxOf(mainPools.sumOf { it.requestCapacity }, pools.maxOf { it.requestCapacity }) else limit()

    /**
     * With several main providers, the most articles asked of them at once. All of them at once crowded the line: with
     * three providers' 60 connections (120 requests) on a 100 Mbit/s line the article a seek waited on took 4–5 s,
     * with one provider's 20 it took 1.2 s, and starts and seeks were faster on one alone (2026-12-13). Automatic:
     * what the line brings in about [AUTO_TARGET_MS], never fewer than the biggest single provider carries (so never
     * worse than using that one alone), never more than all of them together. The viewer can set a number instead.
     */
    internal fun limit(): Int {
        val all = mainPools.sumOf { it.requestCapacity }
        val single = mainPools.maxOf { it.requestsInUse }
        if (totalLimit > 0) return totalLimit.coerceIn(1, all)
        val rate = mainPools.sumOf { it.lineRate() }
        val fits = if (rate > 0) (rate * AUTO_TARGET_MS / 1000 / ARTICLE_BYTES).toInt() else 0
        return maxOf(single, fits).coerceAtMost(all)
    }

    /** Read-ahead articles out at once now: [limit], or while one provider leads what its line brings in soon, at least [LEAD_ARTICLES]. */
    private fun room(): Int {
        val pool = mainPools[leading().takeIf { it >= 0 } ?: return limit()]
        val fits = (pool.lineRate() * AUTO_TARGET_MS / 1000 / ARTICLE_BYTES).toInt()
        return minOf(maxOf(LEAD_ARTICLES, fits), pool.requestsInUse, limit())
    }

    /** For the log: the limit and how it was chosen. */
    fun limitText(): String = "${limit()} of ${mainPools.sumOf { it.requestCapacity }} requests at once (${if (totalLimit > 0) "set" else "auto"})"
    /** One provider's attempt at an article; [release] gives back its place in [load] exactly once. */
    private inner class Attempt(val index: Int, val inner: Fetch) {
        private val released = java.util.concurrent.atomic.AtomicBoolean()
        fun release() { if (released.compareAndSet(false, true)) { load[index].decrementAndGet(); if (index < mains) drain() } }
    }
    private val current = java.util.concurrent.ConcurrentHashMap<Fetch, Attempt>()
    /** The main provider each article was first asked of, so its second copy ([fetchBackup]) comes from another. */
    private val firstAsked = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** Articles a later provider supplied after an earlier one didn't have them. */
    val rescued = AtomicLong()
    /** Articles first asked of each main provider: for the log and tests. */
    val shares = Array(this.mains) { AtomicLong() }

    /**
     * How quick main provider [index] is now compared with the quickest one (0.15–1): its [NntpPool.connectionRate]
     * over the best. 1 while either isn't known yet, so a new session starts by sharing evenly and learns as articles come.
     */
    private fun speedShare(index: Int): Double {
        val rate = mainPools[index].connectionRate
        val best = mainPools.maxOf { it.connectionRate }
        if (rate <= 0 || best <= 0) return 1.0
        return (rate.toDouble() / best).coerceIn(MIN_SPEED_SHARE, 1.0)
    }

    /**
     * The main provider to ask first. Read-ahead: the least work waiting per request it can carry, scaled by how quick
     * it is now ([speedShare]), so one that has slowed down gets fewer articles and the others take them; ties go to
     * the earlier one. An [urgent] article (what the player waits on, a seek's first ones): the quickest provider that
     * has a connection free for it, as there it starts at once and arrives soonest; when none has, as read-ahead.
     */
    private fun pickMain(urgent: Boolean): Int {
        if (mains == 1) return 0
        leading().let { if (it >= 0) return it }
        if (urgent) {
            var best = -1; var bestRate = -1.0
            for (index in 0 until mains) {
                if (mainPools[index].freeForUrgent <= 0) continue
                val rate = speedShare(index)
                if (rate > bestRate) { best = index; bestRate = rate }
            }
            if (best >= 0) return best
        }
        var best = 0
        var bestScore = Double.MAX_VALUE
        for (index in 0 until mains) {
            val score = (load[index].get() + 1).toDouble() / (mainPools[index].requestCapacity * speedShare(index))
            if (score < bestScore) { best = index; bestScore = score }
        }
        return best
    }

    /** The order providers are asked in: [first], the other main providers, then the backups. */
    private fun order(first: Int): IntArray = IntArray(pools.size) { position ->
        when {
            position == 0 -> first
            position <= first -> position - 1
            else -> position
        }
    }

    /** Read-ahead articles waiting for room under [limit], oldest first. */
    private val waiting = ArrayDeque<Pair<Fetch, Boolean>>()
    private fun mainLoad(): Int { var sum = 0; for (index in 0 until mains) sum += load[index].get(); return sum }

    override fun fetch(messageId: String, urgent: Boolean): Fetch {
        val outer = Fetch(messageId)
        // Room checked, provider picked and counted in one step: two threads checking at once both saw room and the
        // limit was passed (a test saw 5 at once under a limit of 3). An urgent article (what the player waits on)
        // never waits for room: the cap is for read-ahead.
        val first = synchronized(load) {
            if (mains > 1 && !urgent && (waiting.isNotEmpty() || mainLoad() >= room())) { waiting.addLast(outer to urgent); -1 }
            else pickMain(urgent).also { load[it].incrementAndGet() }
        }
        if (first < 0) {
            outer.onCancel = { synchronized(load) { waiting.removeAll { it.first === outer } }; current.remove(outer)?.let { it.inner.cancel(); it.release() } }
            return outer
        }
        dispatch(outer, urgent, first)
        return outer
    }

    /** Sends [outer] to main provider [first], already picked and counted in [load]. */
    private fun dispatch(outer: Fetch, urgent: Boolean, first: Int) {
        val messageId = outer.messageId
        shares[first].incrementAndGet()
        if (mains > 1) firstAsked[messageId] = first
        outer.onCancel = { current.remove(outer)?.let { it.inner.cancel(); it.release() }; if (mains > 1) firstAsked.remove(messageId, first) }
        ask(outer, order(first), 0, urgent, counted = true, first = first)
    }

    /** Sends waiting read-ahead articles while there's room under [limit]. */
    private fun drain() {
        if (mains == 1) return
        while (true) {
            var picked = -1
            val next = synchronized(load) {
                while (waiting.isNotEmpty() && waiting.first().first.cancelled) waiting.removeFirst()
                if (waiting.isNotEmpty() && mainLoad() < room()) waiting.removeFirst().also { picked = pickMain(it.second); load[picked].incrementAndGet() } else null
            } ?: return
            dispatch(next.first, next.second, picked)
        }
    }

    /**
     * Asks the provider at [position] of [order]; when it hasn't the article, the next. [first] is the main provider a
     * first copy was asked of (its [firstAsked] entry goes when the fetch ends), -1 for a second copy.
     */
    private fun ask(outer: Fetch, order: IntArray, position: Int, urgent: Boolean, counted: Boolean = false, first: Int = -1) {
        val index = order[position]
        if (!counted) load[index].incrementAndGet()
        val pool = pools[index]
        val attempt = Attempt(index, pool.fetch(outer.messageId, urgent))
        val inner = attempt.inner
        if (first >= 0) inner.fetchesFor(outer)
        inner.onProgress = { it.partial?.let { layout -> outer.progressFrom(layout, it.partialReady) } }
        current[outer] = attempt
        // Cancelled while this was being set up: the cancel may have missed this attempt.
        if (outer.cancelled) { current.remove(outer); inner.cancel(); attempt.release(); return }
        val log = trace
        val number = if (log == null) 0 else traced.incrementAndGet()
        val asked = System.nanoTime()
        inner.listen { ended ->
            attempt.release()
            val segment = ended.result
            if (log != null && number in 1..TRACED) {
                val now = System.nanoTime()
                log("  piece $number ${if (urgent) "WAITED ON" else "ahead"}${if (first < 0) " (second copy)" else ""}: ${nameOf(index)} · asked at +${(asked - tracedFrom) / 1_000_000} ms, " +
                    (if (segment != null) "here after ${(now - asked) / 1_000_000} ms, ${segment.size / 1024} KB" else if (outer.cancelled || inner.cancelled) "not needed any more after ${(now - asked) / 1_000_000} ms"
                        else "failed after ${(now - asked) / 1_000_000} ms: ${ended.error?.javaClass?.simpleName}"))
            }
            fun end() { current.remove(outer, attempt); if (first >= 0 && mains > 1) firstAsked.remove(outer.messageId, first) }
            when {
                segment != null -> {
                    end()
                    if (position > 0) { rescued.incrementAndGet(); pool.statRescued.incrementAndGet(); outer.fromBackupProvider = true }
                    outer.complete(segment)
                }
                position + 1 < order.size && !outer.cancelled -> ask(outer, order, position + 1, urgent = true, first = first)
                else -> { end(); outer.fail(ended.error ?: IOException(L10n.tr(R.string.t_the_article_couldn_t_be_fetched, "The article couldn't be fetched."))) }
            }
        }
    }

    override fun hurry(fetch: Fetch) {
        // Still waiting for room under the limit while the player now waits on it: sent at once, as urgent.
        val held = mains > 1 && synchronized(load) { waiting.removeAll { it.first === fetch } }
        if (held) { fetch.urgent = true; dispatch(fetch, urgent = true, synchronized(load) { pickMain(true).also { load[it].incrementAndGet() } }); return }
        current[fetch]?.let { pools[it.index].hurry(it.inner) }
    }
    override fun close() { synchronized(load) { waiting.clear() }; pools.forEach { it.close() } }

    /**
     * A second copy of an article the player is waiting on, from every provider but the one its first copy was asked
     * of (other main providers first, then the backups); that one is still fetching the first copy.
     */
    override fun fetchBackup(messageId: String): Fetch {
        if (pools.size < 2) return fetch(messageId, urgent = true)
        val outer = Fetch(messageId)
        outer.onCancel = { current.remove(outer)?.let { it.inner.cancel(); it.release() } }
        val skip = firstAsked[messageId] ?: 0
        // The other main providers, quickest with a free connection first, then the backups in order.
        val others = (0 until mains).filter { it != skip }
            .sortedWith(compareByDescending<Int> { pools[it].freeForUrgent > 0 }.thenByDescending { speedShare(it) }) + (mains until pools.size).filter { it != skip }
        ask(outer, others.toIntArray(), 0, urgent = true)
        return outer
    }

    /**
     * Signs in [count] connections to the first main provider now (see [NntpPool.prestart]) and each other main
     * provider's own number, and a couple to the first backup provider, so a backup request for a slow article doesn't
     * wait for a sign-in. With one main provider and no backup, the second copy comes from the same one.
     */
    fun prestart(count: Int) {
        pools[0].prestart(count)
        for (index in 1 until mains) pools[index].prestart(pools[index].connections)
        if (pools.size > mains) pools[mains].prestart(minOf(BACKUP_PRESTART, pools[mains].connections))
    }
    companion object {
        /** [leadMs] while playing: starts and seeks took 3–8 s, so playback is under way before the others join. */
        const val LEAD_MS = 10_000L
        private const val LEAD_CONNECTIONS = 12
        /** What 12 connections with two requests each carried in the quick seeks (2026-12-26). */
        private const val LEAD_ARTICLES = 24
        private const val BACKUP_PRESTART = 2
        /** Articles logged per start or jump ([trace]). */
        private const val TRACED = 30
        /** Automatic [limit]: what the line brings in about this long, so the article asked last still comes soon. */
        private const val AUTO_TARGET_MS = 2_000L
        /** A typical article (700 KB) for turning the line's speed into a number of articles. */
        private const val ARTICLE_BYTES = 716_800L
        /** The smallest share a slow main provider keeps, so its speed is still measured and it's used again once it recovers. */
        private const val MIN_SPEED_SHARE = 0.15
    }
    /** When the first main provider connection was signed in, 0 until then. */
    val firstConnectedAt: Long get() = mainPools.map { it.firstConnectedAt }.filter { it > 0 }.minOrNull() ?: 0L
}

/** How much video the player has loaded past the picture, told by its loading control as it loads. */
object PlayerBuffer {
    @Volatile private var ahead = -1L
    @Volatile private var at = 0L
    fun tell(aheadMs: Long) { ahead = aheadMs; at = System.nanoTime() }
    /** Less than this loaded is low; it stays low until [WELL_AHEAD_MS]. */
    private const val LOW_MS = 3_000L
    private const val WELL_AHEAD_MS = 10_000L
    /** Whether the video may run out ([was]: the last answer). Yes when no player says how much it has. */
    internal fun low(was: Boolean): Boolean = aheadMs().let { it < if (was) WELL_AHEAD_MS else LOW_MS }
    /** -1 when no player has said so lately (mpv, nothing playing). */
    internal fun aheadMs(): Long = if (ahead >= 0 && System.nanoTime() - at < 30_000_000_000L) ahead else -1
}

/**
 * News connections signed in before they are needed: when a link list with Usenet links appears, a couple of
 * connections to the main provider are opened, so pressing play skips the sign-in (TLS + login, 1–3 s from far away).
 * Unused ones are closed after [KEEP_MS] so they don't hold the account's connection slots.
 */
object WarmConnections {
    private class Held(val key: String, val connection: NntpConnection, val since: Long)
    private val held = ArrayList<Held>()
    private val opening = HashMap<String, Int>()
    private const val KEEP_MS = 120_000L
    private fun key(server: NntpServer) = "${server.host}:${server.port}:${server.tls}:${server.user}"
    private fun now() = System.nanoTime() / 1_000_000

    fun warm(server: NntpServer, count: Int, log: (String) -> Unit = {}) {
        if (count <= 0) return
        val key = key(server)
        val need = synchronized(this) {
            expire()
            (count - held.count { it.key == key } - (opening[key] ?: 0)).coerceAtLeast(0).also { if (it > 0) opening[key] = (opening[key] ?: 0) + it }
        }
        if (need == 0) return
        log("warming $need connection${if (need == 1) "" else "s"} to ${server.host}")
        repeat(need) {
            Thread({
                try {
                    val connection = NntpConnection(server)
                    try { connection.connect() } catch (error: IOException) { connection.close(); throw error }
                    synchronized(this) { held += Held(key, connection, now()); signedIn[connection] = now() }
                } catch (_: Exception) {
                    // No warm connection then: the pool signs in as usual.
                } finally { synchronized(this) { opening[key] = ((opening[key] ?: 1) - 1).coerceAtLeast(0) } }
            }, "nntp-warm").apply { isDaemon = true }.start()
        }
        // Let unused ones go after a while even if nothing else touches this.
        Thread({ try { Thread.sleep(KEEP_MS + 1_000) } catch (_: InterruptedException) {}; synchronized(this) { expire() } }, "nntp-warm-expiry")
            .apply { isDaemon = true }.start()
    }

    /** How long ago [connection] was signed in, for the log; 0 when it isn't (or no longer) known here. */
    private val signedIn = java.util.WeakHashMap<NntpConnection, Long>()
    internal fun ageSeconds(connection: NntpConnection): Long = synchronized(this) { signedIn[connection]?.let { (now() - it) / 1000 } ?: 0 }

    internal fun take(server: NntpServer): NntpConnection? = synchronized(this) {
        expire()
        val key = key(server)
        val index = held.indexOfFirst { it.key == key }
        if (index < 0) null else held.removeAt(index).connection
    }

    private fun expire() {
        val now = now()
        held.removeAll { (now - it.since > KEEP_MS).also { old -> if (old) it.connection.close() } }
    }
}
