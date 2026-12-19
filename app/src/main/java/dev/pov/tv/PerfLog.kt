package dev.pov.tv

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Timing lines for preview builds (logcat tag PovPerf, nothing in releases): how long Home takes to show its posters,
 * how pictures load, how long a title page and the app's start take, Play to first picture, and how frames go per
 * page (with a warning when the GPU keeps re-sending pictures, the sign of being over its memory budget).
 */
internal object PerfLog {
    private const val TAG = "PovPerf"
    fun i(message: () -> String) = DiagLog.i(TAG, message)
    val on: Boolean get() = BuildConfig.DIAG_LOGS
    private fun now() = SystemClock.elapsedRealtime()

    // ---- Marks: the time something started, for "X ms after …" lines ----
    private val marks = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun mark(name: String) { if (on) marks[name] = now() }
    fun since(name: String): Long? = marks[name]?.let { now() - it }
    fun clear(name: String) { marks.remove(name) }

    // ---- Start of the app ----
    private val startLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun processAge() = now() - android.os.Process.getStartElapsedRealtime()
    fun firstFrame() { if (on) i { "startup: first frame ${processAge()} ms after the app started" } }
    /** The first Home poster on screen: the app is usable. */
    fun homeUsable() { if (on && startLogged.compareAndSet(false, true)) i { "startup: Home usable (first poster) ${processAge()} ms after the app started" } }

    // ---- Home posters ----
    @Volatile private var homePosters = 0
    fun homeOpened() { if (!on) return; mark("home"); homePosters = 0 }
    fun homePoster() {
        if (!on) return
        val count = ++homePosters
        if (count == 1 || count == 12) since("home")?.let { ms -> i { "home: ${if (count == 1) "first poster" else "12 posters"} on screen $ms ms after Home opened" } }
        if (count == 1) homeUsable()
    }

    // ---- Pictures (posters, logos, art) ----
    private val hits = AtomicInteger(); private val loads = AtomicInteger(); private val failed = AtomicInteger()
    private val waitMs = AtomicLong(); private val waitMax = AtomicLong(); private val fetchMs = AtomicLong(); private val fetchMax = AtomicLong()
    private val decodeMs = AtomicLong(); private val bytes = AtomicLong(); private val pixels = AtomicLong(); private val bigOnes = AtomicInteger()
    fun artHit() { if (on) hits.incrementAndGet() }
    /** Why pictures failed since the last report: "images.metahub.space timeout" → count. */
    private val failReasons = java.util.concurrent.ConcurrentHashMap<String, Int>()
    fun artFailed(host: String = "", reason: String = "") {
        if (!on) return
        failed.incrementAndGet()
        failReasons.merge("${host.ifBlank { "?" }} ${reason.ifBlank { "unknown" }}".take(80), 1, Int::plus)
    }
    private fun reasons(): String = failReasons.entries.sortedByDescending { it.value }.take(4)
        .joinToString(prefix = " (", postfix = ")") { "${it.key} ${it.value}" }.also { failReasons.clear() }
    /** One picture loaded: [wait] queued, [fetch] downloading or reading the disk cache, [decode] making the bitmap. */
    private val bigHosts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    fun artLoaded(wait: Long, fetch: Long, decode: Long, size: Int, bitmapBytes: Int, host: String = "") {
        if (!on) return
        loads.incrementAndGet(); waitMs.addAndGet(wait); waitMax.accumulateAndGet(wait, ::maxOf)
        fetchMs.addAndGet(fetch); fetchMax.accumulateAndGet(fetch, ::maxOf); decodeMs.addAndGet(decode)
        bytes.addAndGet(size.toLong()); pixels.addAndGet(bitmapBytes.toLong())
        // Over 1 MB as a bitmap: large for a card (the backdrop is meant to be), worth a look.
        if (bitmapBytes > 1_048_576) { bigOnes.incrementAndGet(); bigHosts.merge(host.ifBlank { "?" }, 1, Int::plus) }
    }
    /** The pictures since the last report, or null when none loaded. */
    private fun artSummary(): String? {
        val loaded = loads.getAndSet(0); val cached = hits.getAndSet(0); val lost = failed.getAndSet(0)
        val wait = waitMs.getAndSet(0); val waitTop = waitMax.getAndSet(0); val fetch = fetchMs.getAndSet(0); val fetchTop = fetchMax.getAndSet(0)
        val decode = decodeMs.getAndSet(0); val size = bytes.getAndSet(0); val area = pixels.getAndSet(0); val big = bigOnes.getAndSet(0)
        if (loaded == 0 && cached == 0 && lost == 0) return null
        if (loaded == 0) return "pictures: $cached from memory${if (lost > 0) " · $lost failed" + reasons() else ""}"
        return "pictures: $loaded loaded, $cached from memory${if (lost > 0) ", $lost failed" + reasons() else ""} · queued avg ${wait / loaded} ms (max $waitTop)" +
            " · fetch avg ${fetch / loaded} ms (max $fetchTop) · decode avg ${decode / loaded} ms · file avg ${size / loaded / 1024} KB" +
            " · bitmap avg ${area / loaded / 1024} KB${if (big > 0) " · $big over 1 MB (" + bigHosts.entries.joinToString { "${it.key} ${it.value}" }.also { bigHosts.clear() } + ")" else ""}"
    }

    // ---- Play to first picture ----
    @Volatile private var playPressed = 0L
    @Volatile private var playKind = ""
    fun playStarted(pressedAt: Long, kind: String) { if (!on) return; playPressed = if (pressedAt > 0) pressedAt else now(); playKind = kind }
    fun firstPicture() {
        if (!on || playPressed == 0L) return
        val ms = now() - playPressed; val kind = playKind; playPressed = 0L
        i { "play: first picture $ms ms after Play ($kind)" }
    }

    // ---- Frames, per page ----
    @Volatile var page = "start"
    private val frames = ArrayList<Long>(); private var slow = 0; private var uploads = 0
    private var worst = 0L; private var worstUi = 0L; private var worstGpu = 0L; private var worstParts = ""; private var lastReport = 0L; private var framesPage = ""

    /** One frame drawn (FrameMetrics, nanoseconds): [ui] the app's own work, [gpu] handing it to the GPU, [sync] picture uploads. */
    @Synchronized fun frame(total: Long, ui: Long, gpu: Long, sync: Long, layout: Long = 0, draw: Long = 0, animation: Long = 0) {
        if (framesPage != page) { report(); framesPage = page }
        val ms = total / 1_000_000
        frames += ms
        if (ms > 17) slow++
        // Over 12 ms handing the frame to the GPU. On the onn this step takes ~5 ms on every frame (it walks every view),
        // so only far longer means pictures being sent again (new ones, or ones dropped for GPU memory).
        if (sync / 1_000_000 > 12) uploads++
        if (ms > worst) { worst = ms; worstUi = ui / 1_000_000; worstGpu = gpu / 1_000_000
            worstParts = "layout ${layout / 1_000_000}, draw ${draw / 1_000_000}, animation ${animation / 1_000_000}, hand-over ${sync / 1_000_000}" }
        if (now() - lastReport > 10_000 && frames.size >= 30) report()
    }

    @Synchronized private fun report() {
        lastReport = now()
        val art = artSummary()
        if (frames.size >= 10) {
            val sorted = frames.sorted()
            fun at(share: Double) = sorted[((sorted.size - 1) * share).toInt()]
            val count = frames.size; val late = slow; val sent = uploads; val top = worst; val topUi = worstUi; val topGpu = worstGpu; val where = framesPage; val parts = worstParts
            i { "frames [$where]: $count · typical ${at(0.5)} ms · 1 in 10 ${at(0.9)} ms · worst $top ms (app $topUi, GPU $topGpu: $parts) · $late over 17 ms" }
            if (sent * 5 > count) i { "frames [$where]: slow hand-over to the GPU on $sent of $count frames: pictures re-sent (GPU memory) or a very large page" }
        }
        art?.let { line -> i { line } }
        frames.clear(); slow = 0; uploads = 0; worst = 0; worstUi = 0; worstGpu = 0
    }
}
