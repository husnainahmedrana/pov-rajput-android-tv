package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * How each debrid service did on this device, for Settings → Debrid services → Debrid stats: plays and failed starts
 * (by reason), time from pressing play to the picture, download speed while filling the buffer, hours watched, the
 * share of searched links it had cached, and how fast its API answered cache checks. Summed per service per day.
 * Kept on the device only, in [file]; nothing here leaves it.
 */
object DebridStats {
    enum class Reason { NOT_CACHED, DEAD, SERVICE, SLOW }

    class Summary(
        val service: String, val plays: Int, val failures: IntArray, val startMs: Long, val fastestStartMs: Long,
        val bitsPerSecond: Long, val bestBitsPerSecond: Long, val watchMs: Long, val checked: Long, val cached: Long,
        val apiMs: Long, val apiCalls: Long, val apiFailed: Long,
    ) {
        val name get() = DebridServices.name(service)
        val failed get() = failures.sum()
        val total get() = plays + failed
        /** Share of its starts that showed a picture (0–100). */
        val worked get() = if (total == 0) 0 else plays * 100 / total
        /** Share of the links checked during searches that it had cached (0–100), or -1 when it checked none. */
        val hitRate get() = if (checked == 0L) -1 else (cached * 100 / checked).toInt()
        /** Share of cache checks its API didn't answer (0–100). */
        val apiFailedRate get() = if (apiCalls == 0L) 0 else (apiFailed * 100 / apiCalls).toInt()
    }

    private class Day(
        val day: Long, val service: String, var plays: Int = 0, val failures: IntArray = IntArray(Reason.values().size),
        var startMsSum: Long = 0, var starts: Int = 0, var fastestMs: Long = 0, var speedSum: Long = 0, var speedSamples: Long = 0,
        var bestBits: Long = 0, var watchMs: Long = 0, var checked: Long = 0, var cached: Long = 0,
        var apiMsSum: Long = 0, var apiCalls: Long = 0, var apiFailed: Long = 0,
    )

    /** The start now under way in the player. */
    private class Attempt(val service: String, val startedAt: Long) {
        var pictured = false; var failed = false; var playingSince = 0L
    }

    /** Where the stats are saved; set when the app starts. Null (tests, before start) keeps them in memory only. */
    @Volatile var file: File? = null
    @Volatile var now: () -> Long = System::currentTimeMillis
    /** Time for starts and watching, unaffected by clock changes. */
    @Volatile var clock: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    private val lock = Any()
    private val days = mutableListOf<Day>()
    private var attempt: Attempt? = null
    private var loadedFrom: File? = null
    private var loaded = false
    private var savedAt = 0L

    fun tracked(service: String?) = service != null && service in DebridServices.IDS

    // The player.

    /** A debrid video starts opening ([pressedAt]: when play was pressed, by [clock]; 0 = now). Other links end any start. */
    fun beginPlay(service: String?, pressedAt: Long = 0L) = synchronized(lock) {
        attempt = if (tracked(service)) Attempt(service!!, pressedAt.takeIf { it > 0 && it <= clock() } ?: clock()) else null
    }

    /** The first picture: a play, and how long it took to start. */
    fun picture() = synchronized(lock) {
        val current = attempt ?: return@synchronized
        if (current.pictured || current.failed) return@synchronized
        current.pictured = true
        val ms = (clock() - current.startedAt).coerceIn(0, MAX_START_MS)
        dev.pov.tv.DiagLog.i("PovStart") { "picture ${ms} ms after pressing play (${current.service})" }
        change { today(current.service).apply {
            plays++; startMsSum += ms; starts++
            fastestMs = if (fastestMs == 0L) ms else minOf(fastestMs, ms)
        } }
    }

    /** The player gave up before a picture. */
    fun failedStart(reason: Reason) = synchronized(lock) {
        val current = attempt ?: return@synchronized
        if (current.pictured || current.failed) return@synchronized
        current.failed = true
        change { today(current.service).failures[reason.ordinal]++ }
    }

    /** Playing or paused: the time it plays counts as watched. */
    fun playing(on: Boolean) = synchronized(lock) {
        val current = attempt ?: return@synchronized
        if (on) { if (current.playingSince == 0L) current.playingSince = clock() } else addWatched(current)
    }

    /** One fill's average download speed: all the player downloaded while filling its buffer, over the time it took. */
    fun speed(bitsPerSecond: Long) = synchronized(lock) {
        val current = attempt ?: return@synchronized
        if (bitsPerSecond <= 0) return@synchronized
        change(save = false) { today(current.service).apply { speedSum += bitsPerSecond; speedSamples++; bestBits = maxOf(bestBits, bitsPerSecond) } }
        // Saved about once a minute while it plays, the watched time so far included, so a crash loses little.
        if (now() - savedAt > SAVE_EVERY_MS) {
            val wasPlaying = current.playingSince != 0L
            addWatched(current); if (wasPlaying) current.playingSince = clock()
            save()
        }
    }

    /** The video closed: watching stops; a start left [SLOW_MS] or longer without a picture counts as too slow. */
    fun endPlay() = synchronized(lock) {
        val current = attempt ?: return@synchronized
        attempt = null
        addWatched(current)
        if (!current.pictured && !current.failed && clock() - current.startedAt >= SLOW_MS) change { today(current.service).failures[Reason.SLOW.ordinal]++ }
        else change {}
    }

    private fun addWatched(current: Attempt) {
        val since = current.playingSince
        if (since == 0L) return
        current.playingSince = 0L
        val ms = (clock() - since).coerceIn(0, MAX_WATCH_MS)
        if (ms > 0) change(save = false) { today(current.service).watchMs += ms }
    }

    // Before the player.

    /** A debrid link that failed before the player opened (not cached, the file gone, the service down). */
    fun failedBeforePlay(service: String?, reason: Reason) {
        if (!tracked(service)) return
        synchronized(lock) { change { today(service!!).failures[reason.ordinal]++ } }
    }

    /** One search's cache check on [service]: [checked] links, [cached] of them cached; its API took [ms], or [failed]. */
    fun cacheCheck(service: String, checked: Int, cached: Int, ms: Long, failed: Boolean) {
        if (!tracked(service) || checked == 0) return
        synchronized(lock) { change { today(service).apply {
            apiCalls++; if (failed) apiFailed++ else { apiMsSum += ms.coerceAtLeast(0); this.checked += checked; this.cached += cached }
        } } }
    }

    /** Why a debrid link failed, from the error it gave. */
    @androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
    fun reasonOf(error: Throwable?): Reason {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is java.net.SocketTimeoutException || cause is java.io.InterruptedIOException) return Reason.SLOW
            if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                return if (cause.responseCode in setOf(403, 404, 410, 451)) Reason.DEAD else Reason.SERVICE
            if (cause is ApiException && cause.code in setOf(404, 410, 451)) return Reason.DEAD
            val text = cause.message.orEmpty().lowercase()
            if ("not cached" in text || "isn't cached" in text || "is not cached" in text) return Reason.NOT_CACHED
            if (Regex("removed|not found|no longer|dead|no eligible|no video|infringing|dmca").containsMatchIn(text)) return Reason.DEAD
            if (cause.cause === cause) break
            cause = cause.cause
        }
        return Reason.SERVICE
    }

    // The page.

    /** First day counted for a period of [periodDays] days ending today (1 = today only); null = all time. */
    private fun firstDay(periodDays: Long?) = if (periodDays == null) Long.MIN_VALUE else now() / DAY_MS - (periodDays - 1)

    /** Each service over the last [periodDays] days (today included), or since the stats began when null. */
    fun services(periodDays: Long? = DAYS): List<Summary> = synchronized(lock) {
        load(); trim()
        val first = firstDay(periodDays)
        days.filter { it.day >= first }.groupBy { it.service }.map { (service, list) ->
            val starts = list.sumOf { it.starts }
            val samples = list.sumOf { it.speedSamples }
            val calls = list.sumOf { it.apiCalls }
            val answered = calls - list.sumOf { it.apiFailed }
            Summary(service, list.sumOf { it.plays }, IntArray(Reason.values().size) { reason -> list.sumOf { it.failures[reason] } },
                if (starts == 0) 0 else list.sumOf { it.startMsSum } / starts, list.filter { it.fastestMs > 0 }.minOfOrNull { it.fastestMs } ?: 0,
                if (samples == 0L) 0 else list.sumOf { it.speedSum } / samples, list.maxOf { it.bestBits }, list.sumOf { it.watchMs },
                list.sumOf { it.checked }, list.sumOf { it.cached }, if (answered <= 0) 0 else list.sumOf { it.apiMsSum } / answered,
                calls, list.sumOf { it.apiFailed })
        }.sortedByDescending { it.total * 1000L + it.checked }
    }

    fun reset() = synchronized(lock) { change { days.clear() } }

    /** Preview builds only: made-up services so the page can be looked at before any playback. */
    fun fillSample() = synchronized(lock) {
        val random = java.util.Random(11)
        val today = now() / DAY_MS
        change {
            listOf(Triple("torbox", 0.92, 70L), Triple("realdebrid", 0.85, 55L), Triple("alldebrid", 0.7, 35L)).forEach { (service, works, mbits) ->
                for (back in 0 until DAYS) {
                    if (random.nextInt(3) == 0) continue
                    val day = Day(today - back, service)
                    val tries = 1 + random.nextInt(4)
                    repeat(tries) {
                        if (random.nextDouble() < works) {
                            val ms = 1_500L + random.nextInt(6_000)
                            day.plays++; day.startMsSum += ms; day.starts++
                            day.fastestMs = if (day.fastestMs == 0L) ms else minOf(day.fastestMs, ms)
                        } else day.failures[random.nextInt(Reason.values().size)]++
                    }
                    repeat(20) { val bits = mbits * 1_000_000 * (60 + random.nextInt(60)) / 100; day.speedSum += bits; day.speedSamples++; day.bestBits = maxOf(day.bestBits, bits) }
                    day.watchMs = day.plays * (20L + random.nextInt(60)) * 60_000
                    day.checked = 40L + random.nextInt(200); day.cached = (day.checked * works * 0.6).toLong()
                    day.apiCalls = 1L + random.nextInt(6); day.apiMsSum = day.apiCalls * (200L + random.nextInt(900)); day.apiFailed = if (random.nextInt(8) == 0) 1 else 0
                    days += day
                }
            }
        }
    }

    private fun today(service: String): Day {
        val today = now() / DAY_MS
        return days.firstOrNull { it.day == today && it.service == service } ?: Day(today, service).also { days += it }
    }

    private fun change(save: Boolean = true, block: () -> Unit) {
        load(); block(); trim(); if (save) save()
    }

    private fun trim() { days.removeAll { it.day < now() / DAY_MS - KEEP_DAYS } }

    private fun load() {
        val target = file
        if (loaded && loadedFrom == target) return
        loaded = true; loadedFrom = target
        days.clear()
        val text = target?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() } ?: return
        runCatching {
            val list = JSONObject(text).optJSONArray("days") ?: JSONArray()
            for (i in 0 until list.length()) {
                val item = list.getJSONObject(i)
                val failures = item.optJSONArray("failures")
                days += Day(item.getLong("day"), item.getString("service"), item.optInt("plays"),
                    IntArray(Reason.values().size) { failures?.optInt(it) ?: 0 }, item.optLong("startMsSum"), item.optInt("starts"),
                    item.optLong("fastestMs"), item.optLong("speedSum"), item.optLong("speedSamples"), item.optLong("bestBits"),
                    item.optLong("watchMs"), item.optLong("checked"), item.optLong("cached"), item.optLong("apiMsSum"),
                    item.optLong("apiCalls"), item.optLong("apiFailed"))
            }
        }
    }

    private fun save() {
        savedAt = now()
        val target = file ?: return
        val json = JSONObject().put("days", JSONArray().apply {
            days.forEach { day ->
                put(JSONObject().put("day", day.day).put("service", day.service).put("plays", day.plays)
                    .put("failures", JSONArray().apply { day.failures.forEach { put(it) } })
                    .put("startMsSum", day.startMsSum).put("starts", day.starts).put("fastestMs", day.fastestMs)
                    .put("speedSum", day.speedSum).put("speedSamples", day.speedSamples).put("bestBits", day.bestBits)
                    .put("watchMs", day.watchMs).put("checked", day.checked).put("cached", day.cached)
                    .put("apiMsSum", day.apiMsSum).put("apiCalls", day.apiCalls).put("apiFailed", day.apiFailed))
            }
        })
        runCatching {
            val temporary = File(target.parentFile, target.name + ".tmp")
            temporary.writeText(json.toString())
            if (!temporary.renameTo(target)) { target.delete(); temporary.renameTo(target) }
        }
    }

    const val DAYS = 30L
    private const val DAY_MS = 24L * 60 * 60 * 1000
    /** A start this long without a picture, then closed, counts as too slow. */
    const val SLOW_MS = 15_000L
    private const val MAX_START_MS = 10 * 60_000L
    private const val MAX_WATCH_MS = 6 * 60 * 60_000L
    private const val SAVE_EVERY_MS = 60_000L
    /** How long each day's figures are kept (about three years). */
    private const val KEEP_DAYS = 1_100L
}
