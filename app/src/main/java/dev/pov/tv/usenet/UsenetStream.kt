package dev.pov.tv.usenet

import dev.pov.tv.L10n
import dev.pov.tv.R

import java.io.Closeable
import java.io.IOException

/** Bytes that can be read at any position: one posted file, or a video stored across a set of RAR volumes. */
interface ByteSource : Closeable {
    val size: Long
    /** Copies up to [length] bytes from [position]; -1 at the end. Blocks while the data downloads. */
    fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int
    /**
     * Starts downloading [length] bytes at [position] without waiting: the player is known to want them soon. They are
     * kept until read. [urgent] puts them ahead of everything queued (what the player is about to block on); otherwise
     * they wait their turn behind it (the video's opening, fetched while the seek index loads).
     */
    fun prefetch(position: Long, length: Long, urgent: Boolean = true) {}
}

/**
 * How much of a video's end is fetched as soon as it opens, when its seek index can't be located exactly (MP4's moov,
 * 7z entries). An MKV's Cues are found from its SeekHead instead ([MkvIndex]), so only those articles are fetched.
 */
const val VIDEO_TAIL_BYTES = 5L * 1024 * 1024

/**
 * One posted file read as if it were a local file: [read] at any position fetches the article that holds it and keeps
 * a window of the following articles downloading ahead over the pool's connections.
 *
 * An NZB lists article sizes as posted (encoded), so positions come from the articles themselves: the first one states
 * the file's size and the part size, later ones state where they begin. Parts are nearly always the same size, so the
 * article for a position is guessed by division and corrected from what the fetched article says.
 */
class UsenetStream(
    private val pool: ArticleSource,
    private val segments: List<NzbSegment>,
    /** Memory the read-ahead window may hold. */
    private val windowBytes: Long = 32L * 1024 * 1024,
    /** Keep the file's first and last articles in memory: players return to a video's two ends. */
    private val pinEnds: Boolean = true,
    private val log: (String) -> Unit = {}
) : ByteSource {
    override var size = -1L; private set
    var name = ""; private set
    var partSize = 0L; private set
    private var window = 4
    private val slots = HashMap<Int, Fetch>()
    /** Articles asked for by [prefetch] (the player's seek index): read-ahead elsewhere doesn't cancel them until read. */
    private val pinned = LinkedHashSet<Int>()
    private val lock = Any()
    private var scheduled = -1
    /**
     * Since the player last jumped here: whether it has really read on (so the whole read-ahead window is wanted), and
     * how much it has read. A seek makes the player hop 4–5 times (seek index, then nearer and nearer the spot) reading
     * almost nothing at each; a full window per hop sent ~18 MB nobody read and the final spot's article waited ~10 s
     * behind them (2026-11-29, Easynews, 7z). So a jump gets a small window, and the full one once reading goes on.
     */
    private var widened = false
    private var readSinceJump = 0L
    /** After a far jump: the article the player waits on; once it has come, the read-ahead opens ([read]). */
    private var firstPending = -1
    /** Where the last far jump landed, and whether the line was fast then ([FAST_LINE]): the next few articles get early backup copies. */
    private var jumpedAt = -1
    private var jumpedFast = false
    /** Second copies of the articles right after the last jump, asked at once ([schedule]); [await] takes them. */
    private val early = HashMap<Int, Fetch>()
    /** Diagnostics: the last far jump (article, when), to log how soon the articles after it arrive. */
    private var jumpIndex = -1
    private var jumpAt = 0L
    /** The size was taken from a sibling file, not read from this one: every article must agree with it. */
    private var assumed = false
    @Volatile private var closed = false
    private val last = segments.size - 1
    /** Set once the video is open (never while opening reads headers): may fill articles lost everywhere ([HolePolicy]). */
    @Volatile var holes: HolePolicy? = null
    /** Articles filled with zeros, by index: later reads of them get the same zeros at once. */
    private val filled = HashMap<Int, Segment>()
    val prepared: Boolean get() = size >= 0

    /** Fetches the first article to learn the file's size and part size. */
    fun prepare() = prepare(hedgeMs = 0)

    /**
     * The first [count] bytes, from the first article alone (no read-ahead), asked on one connection with the usual
     * delay before a backup copy: for telling many files apart cheaply ([Par2Names]).
     */
    fun head(count: Int): ByteArray {
        prepare(hedgeMs = HEDGE_MS)
        val first = synchronized(lock) { slots[0]?.result } ?: await(0, hedgeMs = HEDGE_MS).first
        return first.data.copyOf(minOf(count, first.size))
    }

    private fun prepare(hedgeMs: Long) {
        if (prepared) return
        require(segments.isNotEmpty()) { "The NZB lists no articles." }
        // The first article on two connections at once: whichever arrives first is used. Nothing plays before it,
        // and the connection that takes it is often one signed in ahead of time, whose first answer after sitting
        // idle comes 1.7–2.3 s late (fresh ones answer in 0.2 s); one extra article is cheap next to that.
        // Whole, checksum checked: a provider sending broken articles is found here, before anything plays.
        val first = await(0, hedgeMs = hedgeMs).first
        synchronized(lock) {
            if (prepared) return
            if (first.begin != 0L || first.fileSize <= 0 || first.size <= 0) throw IOException(L10n.tr(R.string.t_the_first_article_doesn_t_describe, "The first article doesn't describe the file."))
            partSize = first.size.toLong(); name = first.name
            window = windowFor(partSize)
            size = first.fileSize
        }
        log("stream ready: $size bytes in ${segments.size} articles of $partSize, read-ahead $window articles")
        askPending()
    }

    /**
     * Takes the size and part size from [sibling], a file of the same set already known to be the same size (RAR
     * volumes), so this one needs no article fetched before it can be read from the middle.
     */
    fun assumeLike(sibling: UsenetStream) {
        synchronized(lock) {
            if (prepared) return
            partSize = sibling.partSize; window = windowFor(partSize); assumed = true
            size = sibling.size
        }
        askPending()
    }

    private fun windowFor(part: Long) = minOf((pool.requestCapacity + 2).toLong(), windowBytes / part).toInt().coerceAtLeast(4)

    /** Asks for the first article without waiting for it, so several files can be prepared side by side. */
    fun begin() {
        synchronized(lock) { if (!closed && 0 !in slots) slots[0] = pool.fetch(segments[0].messageId) }
    }

    /** Asks for the file's last [count] articles without waiting (an archive keeps its directory at the end). */
    fun beginTail(count: Int) {
        synchronized(lock) { if (!closed) for (index in maxOf(0, last - count + 1)..last) if (index !in slots) slots[index] = pool.fetch(segments[index].messageId) }
    }

    override fun prefetch(position: Long, length: Long, urgent: Boolean) {
        synchronized(lock) {
            if (closed || length <= 0) return
            // Not prepared yet (the last RAR volume, whose first article is still coming): asked for once it is.
            if (!prepared || partSize <= 0) { pending += Triple(position, length, urgent); return }
            val from = (position / partSize).toInt().coerceIn(0, last)
            val to = ((position + length - 1) / partSize + 1).toInt().coerceIn(0, last)
            // Urgent: ahead of read-ahead in the queue, these few articles are what the player is about to block on.
            for (index in from..to) {
                if (index !in slots) slots[index] = pool.fetch(segments[index].messageId, urgent = urgent)
                pinned += index
            }
            while (pinned.size > MAX_PINNED) pinned.remove(pinned.first())
        }
    }

    /** Prefetches asked for before the stream was prepared. */
    private val pending = ArrayList<Triple<Long, Long, Boolean>>()

    private fun askPending() {
        val waiting = synchronized(lock) { pending.toList().also { pending.clear() } }
        for ((position, length, urgent) in waiting) prefetch(position, length, urgent)
    }

    /**
     * [prepare] on a thread of its own, for a volume needed only later (the last RAR volume, where an MKV keeps its seek
     * index): opening doesn't wait for its first article, and prefetches asked for meanwhile go out when it comes. A
     * failure here is left for the reader, whose own [prepare] then reports it.
     */
    fun prepareInBackground() {
        if (prepared) return
        begin()
        Thread({ try { prepare() } catch (_: Exception) {} }, "usenet-volume-prepare").apply { isDaemon = true; start() }
    }

    /** Starts the first articles downloading without waiting for them: the reader is about to arrive here. */
    fun warm() {
        synchronized(lock) {
            if (closed || scheduled >= 0) return
            for (next in 0..minOf(last, if (prepared) window else 3)) if (next !in slots) slots[next] = pool.fetch(segments[next].messageId)
        }
    }

    /** Lets go of everything downloaded or queued; the stream can still be read again later. */
    fun release() {
        synchronized(lock) {
            slots.values.forEach { it.cancel() }; slots.clear(); pinned.clear(); scheduled = -1
            early.values.forEach { it.cancel() }; early.clear(); firstPending = -1
        }
    }

    override fun read(position: Long, target: ByteArray, offset: Int, length: Int): Int {
        prepare()
        if (position >= size) return -1
        if (length == 0) return 0
        var index = (position / partSize).toInt().coerceIn(0, last)
        // A jump: the read-ahead (and the early second copies) go out now, beside the article the player waits on,
        // not after it arrives. Asked only once it had, a seek waited for the first article and then again for the
        // next ones (3–5 s + 6–7 s, 2026-11-29); together they cost about one article's time.
        if (!PeekReads.active && synchronized(lock) { index != scheduled && index != scheduled + 1 }) schedule(index)
        repeat(24) {
            // An article nobody asked for yet (a seek's target) is asked on two connections at once, as the first one
            // is: the player waits on it, and one slow connection made a jump take 4 s (2026-11-28). Read-ahead hits
            // and seek-preview peeks keep the usual delay before a backup copy.
            val cold = !PeekReads.active && synchronized(lock) { slots[index]?.cancelled ?: true }
            val (segment, ready) = synchronized(lock) { filled[index] }?.let { it to it.size }
                ?: try { await(index, hedgeMs = if (cold) 0 else jumpHedge(index), position = position, length = length) }
                    catch (error: MissingArticleException) { fillHole(index, error) }
            // The jump's first article is here: now the rest of the read-ahead goes out ([schedule], JUMP_FIRST).
            if (synchronized(lock) { (firstPending == index).also { if (it) firstPending = -1 } }) schedule(index, force = true)
            if (assumed && segment.fileSize != size) throw IOException(L10n.tr(R.string.t_this_part_of_the_set_is, "This part of the set is not the size the others are."))
            val end = segment.begin + segment.size
            when {
                position < segment.begin -> index = (index - maxOf(1L, (segment.begin - position + partSize - 1) / partSize).toInt()).coerceAtLeast(0)
                position >= end -> {
                    if (index == last) return -1
                    index = (index + maxOf(1L, (position - end) / partSize + 1).toInt()).coerceAtMost(last)
                }
                else -> {
                    // Diagnostics: when the first articles after a jump reached the player.
                    if (!PeekReads.active && jumpIndex >= 0 && index - jumpIndex in 0..5) {
                        val since = (System.nanoTime() - jumpAt) / 1_000_000
                        if (index - jumpIndex == 5) log("  article +5 after the jump read at $since ms · ${pool.stats()}") .also { jumpIndex = -1 }
                        else if (position == segment.begin) log("  article +${index - jumpIndex} read at $since ms")
                    }
                    if (PeekReads.active) peekAhead(index) else schedule(index)
                    synchronized(lock) { if (pinned.isNotEmpty()) pinned.remove(index) }
                    // [ready]: what of the article has arrived (all of it once it has come whole, see [await]).
                    val count = minOf(length.toLong(), segment.begin + ready - position).toInt()
                    if (!PeekReads.active) readOn(index, count)
                    System.arraycopy(segment.data, (position - segment.begin).toInt(), target, offset, count)
                    return count
                }
            }
        }
        throw IOException(L10n.tr(R.string.t_the_file_s_articles_don_t, "The file's articles don't line up; position %1\$s can't be found.", position))
    }

    /**
     * Article [index] is gone from every provider: zeros of its size, when [holes] allows (else [error] goes on). Its place
     * is the part size times its number, checked against the next article, which states where it begins.
     */
    private fun fillHole(index: Int, error: MissingArticleException): Pair<Segment, Int> {
        val policy = holes ?: throw error
        if (index == 0 || index >= last - 1 || partSize <= 0) throw error
        val begin = index * partSize
        val length = minOf(partSize, size - begin).toInt()
        if (length <= 0) throw error
        // The next article must begin where this one ends; one that is missing too is a hole of its own (the run limit).
        val next = try { await(index + 1).first } catch (_: MissingArticleException) { null }
        if (next != null && next.begin != begin + length) throw error
        if (!policy.accept(this, index)) throw error
        val segment = Segment(ByteArray(length), length, begin, size, name, crcOk = true)
        synchronized(lock) { filled[index] = segment }
        return segment to length
    }

    /** A peek at [index]: the next couple of articles too, leaving the player's read-ahead as it is. */
    private fun peekAhead(index: Int) {
        synchronized(lock) {
            if (closed) return
            for (next in index + 1..minOf(last, index + START_WINDOW)) if (next !in slots) slots[next] = pool.fetch(segments[next].messageId)
        }
    }

    /** The player read [count] more bytes at [index]: past [WIDEN_BYTES] since its last jump, the full window opens. */
    private fun readOn(index: Int, count: Int) {
        val widen = synchronized(lock) {
            readSinceJump += count
            if (!widened && readSinceJump >= WIDEN_BYTES) { widened = true; true } else false
        }
        if (widen) schedule(index, force = true)
    }

    /**
     * Backup-copy delay for an article the player waits on. On a fast line the few articles right after a far jump
     * get their copy after FAST_JUMP_HEDGE_MS: one slow connection (700 KB in 4.4 s, 6871 logs) held a 4K seek's
     * next five articles until 5.2 s while the line had room for a second copy.
     */
    private fun jumpHedge(index: Int): Long = synchronized(lock) {
        if (jumpedFast && jumpedAt >= 0 && index - jumpedAt in 1..JUMP_BATCH_MIN) FAST_JUMP_HEDGE_MS else HEDGE_MS
    }

    /** Keeps the articles after [index] downloading and lets go of those far from it. */
    private fun schedule(index: Int, force: Boolean = false) {
        synchronized(lock) {
            if ((index == scheduled && !force) || closed) return
            // How much to read ahead from here:
            //  - reading straight on (the next article) is playback: the whole window;
            //  - a re-open within the read-ahead (a retry a few bytes back after a stall) keeps what it had: dropping to
            //    2 articles starved a 4K video into stalling again and again (6758, 2026-11-29);
            //  - a jump far away starts small (JUMP_WINDOW) until the player reads on there (readOn): a seek makes the
            //    player hop 4–5 times reading almost nothing, and a full window per hop sent ~18 MB nobody read;
            //  - except where the player said it seeks or resumes (seekPending): the first jump that isn't the
            //    prefetched seek index or the file's opening peek is where playback goes on, so it gets the whole
            //    window at once (6 articles filled a 4K buffer at only 1–5 Mbit/s from a far provider);
            //  - the file's very first read (its header) is only a peek: START_WINDOW.
            val near = scheduled >= 0 && index >= scheduled - 2 && index <= scheduled + window
            if (scheduled >= 0 && index == scheduled + 1) widened = true
            else if (!near) { widened = false; readSinceJump = 0 }
            // Never on an article at a file's or volume's start (headers the opening reads, the player's first peek).
            if (!near && seekPending && index !in pinned && index > 1) { seekPending = false; widened = true }
            //  - and right after a far jump only as many articles as the line can bring in about JUMP_BATCH_MS plus
            //    the server's round trip ([jumpBatch]), until the one the player waits on has come: the line is shared by everything in flight,
            //    and with 40 read-ahead articles out on a 30 Mbit/s line the awaited one took 5–9 s; with 3 the next
            //    ones came too late (6765). A fast line asks the whole window at once. Then the window opens ([read]).
            val ahead = when {
                !near && index > 1 && !force -> {
                    firstPending = index; jumpedAt = index; jumpedFast = pool.lineRate() >= FAST_LINE
                    jumpBatch(pool.lineRate(), pool.pingMs(), partSize, window, pool.connections)
                }
                widened -> window
                else -> minOf(window, if (scheduled < 0 && index == 0) START_WINDOW else JUMP_WINDOW)
            }
            if (!near && index > 1) {
                // The articles right after a jump are what playing there waits on next: each is asked on a second
                // connection at once, and the first copy to arrive is used. One slow connection held a seek 7–10 s
                // while the articles after it had long arrived (6762, 2026-11-29).
                early.values.forEach { it.cancel() }; early.clear()
                if (!PeekReads.active) for (next in index + 1..minOf(last, index + EARLY_COPIES)) early[next] = pool.fetchBackup(segments[next].messageId)
                jumpIndex = index; jumpAt = System.nanoTime()
                log("jump to article ${index + 1} of ${segments.size}${if (name.isNotEmpty()) " ($name)" else ""}: asking $ahead ahead" +
                    " (${if (firstPending == index) "first batch, line ${pool.lineRate() * 8 / 1_000_000} Mbit/s, ping ${pool.pingMs()} ms" else if (widened) "full window" else "small"}) · ${pool.stats()}")
            }
            scheduled = index
            val keep = (index - 1)..(index + window)
            val stale = slots.keys.filter { it !in keep && it !in pinned && !(pinEnds && (it <= 1 || it >= last - 2)) }
            for (key in stale) slots.remove(key)?.cancel()
            if (firstPending == index) {
                // Fix G: the first batch after a jump is what the player waits on next, so it goes on the priority lane
                // ([NntpPool.take]: only a connection with nothing in flight takes it, never behind another article; in
                // 6768 +2…+4 came 6 s after +1, queued behind downloads). Asked last to first: each goes to the front.
                for (next in minOf(last, index + ahead) downTo index + 1) if (next !in slots) slots[next] = pool.fetch(segments[next].messageId, urgent = true)
            } else for (next in index + 1..minOf(last, index + ahead)) if (next !in slots) slots[next] = pool.fetch(segments[next].messageId)
        }
    }

    /** [hedgeMs]: how long the reader waits before a backup request goes out (0: at once, for the first article). */
    /**
     * The article at [index], or as much of it as the read at [position] of [length] bytes can use already (Fix H): a
     * piece of [PROGRESSIVE_BYTES] (or the rest the read wants) past [position], before the whole article has come.
     * Returns the article's layout and how many bytes from its start are ready to copy.
     */
    private fun await(index: Int, hedgeMs: Long = HEDGE_MS, position: Long = -1, length: Int = 0): Pair<Segment, Int> {
        val wanted = minOf(length, PROGRESSIVE_BYTES).coerceAtLeast(1)
        val enough = { layout: Segment, ready: Int ->
            val at = position - layout.begin
            when {
                position < 0 -> false                                     // the opening: whole articles only
                // Not in this article (a set's articles not lining up): the layout alone finds the right one.
                at < 0 || at >= layout.size -> true
                // An article's last bytes only once it has come whole and its checksum passed:
                // a broken article then still fails its read, and a backup copy or provider is asked. Only the early
                // part of an article ever reaches the player before its checksum.
                else -> at + wanted < layout.size && ready >= at + wanted
            }
        }
        val started = System.nanoTime()
        val deadline = started + AWAIT_MS * 1_000_000
        var asked = started
        // A second request for the same article on another connection, made when the reader has waited [hedgeMs]:
        // one connection on a lossy line can crawl (700 KB in 11 s while its neighbours take 2 s), and whichever
        // copy arrives first is used. The first request is kept, not cancelled: it may be nearly done.
        // An early second copy asked at the jump ([schedule]) is the backup already.
        var backup: Fetch? = synchronized(lock) { early.remove(index) }
        var hedged = backup != null
        while (true) {
            if (closed) throw IOException(L10n.tr(R.string.t_the_stream_is_closed, "The stream is closed."))
            backup?.let { spare ->
                spare.result?.let { segment ->
                    synchronized(lock) { slots[index]?.takeIf { it !== spare && !it.done }?.cancel(); slots[index] = spare }
                    log("article ${index + 1} came first from the backup request" + if (spare.fromBackupProvider) " (backup provider)" else "")
                    return segment to segment.size
                }
                if (spare.done) backup = null                      // the backup failed: carry on with the first
            }
            // An article that hasn't come for a while is usually stuck on one slow or half-dead connection: ask for
            // it again at the front of the queue, so a free connection fetches it, instead of waiting out the timeout.
            if (System.nanoTime() - asked > STALL_MS * 1_000_000) {
                asked = System.nanoTime()
                synchronized(lock) { slots.remove(index)?.takeIf { !it.done }?.let { stale ->
                    log("article ${index + 1} of ${segments.size}${if (name.isNotEmpty()) " ($name)" else ""} stalled for ${STALL_MS / 1000} s; asking again"); stale.cancel() } }
            }
            val fetch = synchronized(lock) {
                val known = slots[index]
                if (known != null && !known.cancelled) { if (!known.done) pool.hurry(known); known }
                else pool.fetch(segments[index].messageId, urgent = true).also { slots[index] = it }
            }
            if (!hedged && !fetch.done && System.nanoTime() - started >= hedgeMs * 1_000_000) {
                hedged = true                                      // one backup per wait
                backup = pool.fetchBackup(segments[index].messageId)
            }
            val got = try { fetch.awaitProgress(400, enough) } catch (error: IOException) {
                synchronized(lock) { if (slots[index] === fetch) slots.remove(index) }
                throw error
            }
            if (got != null) {
                // A partial piece leaves the backup running: the first copy may still crawl for the rest.
                if (fetch.done) backup?.takeIf { !it.done }?.cancel()
                return got
            }
            if (System.nanoTime() > deadline) { backup?.cancel(); throw SlowArticleException() }
        }
    }

    override fun close() {
        synchronized(lock) { closed = true; slots.values.forEach { it.cancel() }; slots.clear(); pinned.clear(); pending.clear(); early.values.forEach { it.cancel() }; early.clear() }
    }

    // MAX_PINNED: the seek index's few articles plus the video's opening (UsenetMedia.START_BYTES: 8 MB, 22 articles
    // of the common 384,000-byte part size).
    companion object {
        /** Set by the player on a seek; the next far jump (not the seek index) gets the full window ([schedule]). */
        @Volatile var seekPending = false
        private const val AWAIT_MS = 60_000L; private const val STALL_MS = 12_000L; private const val HEDGE_MS = 3_500L
        private const val MAX_PINNED = 40; private const val START_WINDOW = 2
        /** Read at a spot after a jump before the whole read-ahead window goes out there. */
        private const val WIDEN_BYTES = 512L * 1024
        /** Read-ahead after a jump until the player reads on (2 was slow to fill a 4K buffer, 26 wasted ~18 MB per hop). */
        private const val JUMP_WINDOW = 6
        /** Articles after a jump asked twice at once. */
        // None: second copies at a jump take their share of the line like any article, and slowed the ones the player
        // waits on (6767). The awaited article still gets its copy at once ([read], cold) and the rest after HEDGE_MS.
        private const val EARLY_COPIES = 0
        /** The smallest piece of an arriving article handed to a read that wants more (the rest comes on later reads). */
        private const val PROGRESSIVE_BYTES = 64 * 1024
        /** How long the first batch after a jump may take to arrive, on the line's measured speed. */
        // 1 s, not 2.5: every article in flight shares the line, so 22 out at a jump (a 2.5 s batch plus copies) made
        // the awaited one take 3.7–4.8 s on a 38 Mbit/s line (6767, 2026-11-29); the player waits on about six.
        private const val JUMP_BATCH_MS = 1_000L
        /** A line this fast (bytes/s, 50 Mbit/s) is held back by each far server connection, not by its own speed. */
        internal const val FAST_LINE = 50_000_000L / 8
        /** Backup-copy delay for the articles right after a jump on a [FAST_LINE]. */
        private const val FAST_JUMP_HEDGE_MS = 1_500L
        /** The first batch before the line's speed is known (the first seek of a session). */
        private const val JUMP_BATCH_UNKNOWN = 8
        /** About what the player reads after a jump before it plays (+0…+5 in the logs). */
        private const val JUMP_BATCH_MIN = 6
        /** A round trip past this is a stalled answer, not the server's distance. */
        private const val MAX_PING_MS = 2_000L

        /**
         * Articles to ask right after a jump: what a line of [rateBytesPerSecond] brings in [JUMP_BATCH_MS] plus one
         * round trip to the server ([pingMs]: on a far server the line would otherwise sit idle while the requests
         * travel, and again when the window opens), at least [JUMP_BATCH_MIN], at most the whole [window] (a fast line
         * gets everything at once). Measured speeds and pings, so it fits any line, not one person's.
         */
        internal fun jumpBatch(rateBytesPerSecond: Long, pingMs: Long, partSize: Long, window: Int, connections: Int = 0): Int {
            if (window <= JUMP_BATCH_MIN) return window
            if (rateBytesPerSecond <= 0 || partSize <= 0) return minOf(window, JUMP_BATCH_UNKNOWN)
            val fits = rateBytesPerSecond * (JUMP_BATCH_MS + pingMs.coerceIn(0, MAX_PING_MS)) / 1000 / partSize
            // A fast line: each connection to a far server brings only 1–5 Mbit/s (a 4K seek got 28 Mbit/s of a
            // 64 Mbit/s line with 13 of 20 connections busy, 2026-12-04), so every connection gets an article.
            val floor = if (rateBytesPerSecond >= FAST_LINE) maxOf(JUMP_BATCH_MIN, connections) else JUMP_BATCH_MIN
            return fits.coerceIn(floor.toLong(), maxOf(floor, window).toLong()).toInt().coerceAtMost(window)
        }
    }
}

/**
 * Reads on this thread are only peeks (seek-preview keyframes): they fetch what they need and a couple of articles
 * after it, but never move or cancel the player's own read-ahead. Set by the data source for each read.
 */
object PeekReads {
    private val local = ThreadLocal<Boolean>()
    var active: Boolean
        get() = local.get() == true
        set(value) = local.set(value)
}

/** The availability check found articles of this release gone from every provider: choose another link. */
class ReleaseIncompleteException(message: String) : IOException(message)

/** No article arrived in time: the connection or server was slow just then. Worth trying again; not a broken release. */
class SlowArticleException : IOException(L10n.tr(R.string.t_the_news_server_took_too_long, "The news server took too long to send the video."))

/**
 * Whether [error] was the network's moment (a timeout, a dropped connection) rather than the release itself (missing
 * articles, an archive the app can't play, a refused login). Passing failures are retried; lasting ones are remembered.
 */
fun isPassingFailure(error: Throwable): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        when (cause) {
            is MissingArticleException, is ReleaseIncompleteException, is UnsupportedSetException, is NntpRefusedException -> return false
            is SlowArticleException, is java.net.SocketTimeoutException, is java.net.SocketException,
            is java.net.UnknownHostException, is javax.net.ssl.SSLException, is java.io.EOFException -> return true
            // The indexer unreachable (code 0), busy (429) or failing (5xx) while fetching the NZB: try again later.
            is dev.pov.tv.data.ApiException -> return cause.code == 0 || cause.code == 429 || cause.code >= 500
        }
        if (cause.message?.startsWith("The news server answered") == true) return true
        cause = cause.cause
    }
    return false
}

/**
 * Whether [error] proves the release itself can't play (taken down, incomplete, a set the app can't stream): the only
 * failures remembered for the session even when the device may be offline. Anything else could be the connection.
 */
fun isReleaseFault(error: Throwable): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is MissingArticleException || cause is ReleaseIncompleteException || cause is UnsupportedSetException) return true
        cause = cause.cause
    }
    return false
}

/**
 * Whether a failed opening of a link is remembered as unplayable for the rest of the session: never a cancellation or
 * a passing network fault, always a release fault, and any other error only while the device has a working connection
 * (with the internet down, an odd error says nothing about the link).
 */
fun rememberOpeningFailure(error: Throwable, online: Boolean): Boolean =
    !isCancellation(error) && !isPassingFailure(error) && (isReleaseFault(error) || online)

/**
 * Whether [error] only means the work was called off: the player interrupts its loader thread on Stop, on a seek and
 * when another link is picked. That is no reason to give up on a link. A socket timeout is an InterruptedIOException
 * too, but a real failure, so it doesn't count.
 */
fun isCancellation(error: Throwable): Boolean {
    var cause: Throwable? = error
    while (cause != null) {
        if (cause is InterruptedException || cause is java.nio.channels.ClosedByInterruptException ||
            (cause is java.io.InterruptedIOException && cause !is java.net.SocketTimeoutException)) return true
        cause = cause.cause
    }
    return Thread.currentThread().isInterrupted
}

/** A link already found unplayable this session: thrown again on every reopen, but never worth a retry. */
class UsenetRefusedException(message: String) : java.io.IOException(message)
