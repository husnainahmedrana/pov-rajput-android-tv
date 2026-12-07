package dev.pov.tv.usenet

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What Usenet playback showed about each indexer and news provider over the last [DAYS] days, for Settings → Usenet →
 * Usenet stats. Indexers: each release counts once, by how its latest play went (a resume doesn't count it twice).
 * Providers: pieces fetched and missing, rescued by a backup, data and best speed, summed per day.
 * Kept on the device only, in [file]; nothing here leaves it.
 */
object UsenetStats {
    enum class Outcome { PLAYED, MISSING, BROKE, GRAB_FAILED, OTHER }

    class IndexerSummary(val id: String, val name: String, val played: Int, val missing: Int, val broke: Int, val grabFailed: Int, val other: Int) {
        val total get() = played + missing + broke + grabFailed + other
        /** Share of its releases that played through (0–100). */
        val worked get() = if (total == 0) 0 else played * 100 / total
    }

    class ProviderSummary(val name: String, val articles: Long, val missing: Long, val rescued: Long, val bytes: Long, val bestRate: Long) {
        /** Missing pieces per 1000 asked, so 0.4 % shows as 4. */
        val missingPerMille get() = if (articles + missing == 0L) 0L else missing * 1000 / (articles + missing)
    }

    private class Release(val indexerId: String, val indexer: String, val outcome: Outcome, val at: Long)
    /** An indexer's releases from before the last [DAYS] days, kept as counts per outcome for All time. */
    private class Totals(var indexer: String, val counts: IntArray = IntArray(Outcome.values().size))
    private class Day(val day: Long, val provider: String, var articles: Long = 0, var missing: Long = 0, var rescued: Long = 0,
                      var bytes: Long = 0, var bestRate: Long = 0)

    /** Where the stats are saved; set when the app starts. Null (tests, before start) keeps them in memory only. */
    @Volatile var file: File? = null
    @Volatile var now: () -> Long = System::currentTimeMillis

    private val lock = Any()
    private val releases = LinkedHashMap<String, Release>()
    private val days = mutableListOf<Day>()
    private val history = LinkedHashMap<String, Totals>()
    private var loadedFrom: File? = null
    private var loaded = false

    /** How the release behind link [key] went the last time it was played, from [indexerId] (named [indexer]). */
    fun release(key: String, indexerId: String, indexer: String, outcome: Outcome) = change {
        releases.remove(key)
        releases[key] = Release(indexerId, indexer, outcome, now())
    }

    /** A release that had played then failed partway (a piece no provider had): it no longer counts as played. */
    fun brokeDuringPlay(key: String) = change {
        val earlier = releases[key] ?: return@change
        releases.remove(key)
        releases[key] = Release(earlier.indexerId, earlier.indexer, Outcome.BROKE, now())
    }

    /** One stream's figures for [provider], added to today's. */
    fun provider(provider: String, articles: Long, missing: Long, rescued: Long, bytes: Long, bestRate: Long) {
        if (articles == 0L && missing == 0L && rescued == 0L) return
        change {
            val today = now() / DAY_MS
            val day = days.firstOrNull { it.day == today && it.provider == provider } ?: Day(today, provider).also { days += it }
            day.articles += articles; day.missing += missing; day.rescued += rescued; day.bytes += bytes
            day.bestRate = maxOf(day.bestRate, bestRate)
        }
    }

    /** First day counted for a period of [periodDays] days ending today (1 = today only); null = all time. */
    private fun firstDay(periodDays: Long?) = if (periodDays == null) Long.MIN_VALUE else now() / DAY_MS - (periodDays - 1)

    /** Indexers over the last [periodDays] days (today included), or since the stats began when null. */
    fun indexers(periodDays: Long? = DAYS): List<IndexerSummary> = read {
        val first = firstDay(periodDays)
        val counts = LinkedHashMap<String, Pair<String, IntArray>>()
        if (periodDays == null) history.forEach { (id, totals) -> counts[id] = totals.indexer to totals.counts.copyOf() }
        releases.values.filter { it.at / DAY_MS >= first }.sortedBy { it.at }.forEach { release ->
            val entry = counts.getOrPut(release.indexerId) { release.indexer to IntArray(Outcome.values().size) }
            entry.second[release.outcome.ordinal]++
            counts[release.indexerId] = release.indexer to entry.second
        }
        counts.map { (id, entry) ->
            val c = entry.second
            IndexerSummary(id, entry.first, c[Outcome.PLAYED.ordinal], c[Outcome.MISSING.ordinal], c[Outcome.BROKE.ordinal],
                c[Outcome.GRAB_FAILED.ordinal], c[Outcome.OTHER.ordinal])
        }.filter { it.total > 0 }.sortedByDescending { it.total }
    }

    /** Providers over the last [periodDays] days (today included), or since the stats began when null. */
    fun providers(periodDays: Long? = DAYS): List<ProviderSummary> = read {
        val first = firstDay(periodDays)
        days.filter { it.day >= first }.groupBy { it.provider }.map { (name, list) ->
            ProviderSummary(name, list.sumOf { it.articles }, list.sumOf { it.missing }, list.sumOf { it.rescued },
                list.sumOf { it.bytes }, list.maxOf { it.bestRate })
        }.sortedByDescending { it.articles + it.missing }
    }

    /** One day's figures for a provider (all zero on a day nothing played). */
    class DaySummary(val articles: Long, val missing: Long, val bytes: Long) {
        /** Missing share of the pieces asked that day, in percent. */
        val missingPercent get() = if (articles + missing == 0L) 0f else missing * 100f / (articles + missing)
    }

    /** [provider]'s figures for each of the last [DAYS] days, oldest first and today last, for the stats graphs. */
    fun daily(provider: String): List<DaySummary> = read {
        val today = now() / DAY_MS
        val mine = days.filter { it.provider == provider }.associateBy { it.day }
        (today - DAYS + 1..today).map { day -> mine[day]?.let { DaySummary(it.articles, it.missing, it.bytes) } ?: DaySummary(0, 0, 0) }
    }

    fun reset() = change { releases.clear(); days.clear(); history.clear() }

    /** Preview builds only: made-up indexers and providers so the stats page can be looked at before any playback. */
    fun fillSample(indexers: Boolean = true, providers: Boolean = true) = change {
        val random = java.util.Random(7)
        val today = now() / DAY_MS
        if (indexers) listOf(Triple("sample-a", "Indexer Alpha", intArrayOf(18, 2, 1, 1, 0)), Triple("sample-b", "Indexer Beta", intArrayOf(9, 3, 2, 0, 1)),
            Triple("sample-c", "Indexer Gamma", intArrayOf(4, 4, 1, 2, 1)), Triple("easynews", "Easynews", intArrayOf(12, 0, 1, 0, 0))
        ).forEach { (id, name, counts) ->
            counts.forEachIndexed { outcome, count ->
                repeat(count) { index -> releases["sample:$id:$outcome:$index"] = Release(id, name, Outcome.values()[outcome], now() - random.nextInt(20) * DAY_MS) }
            }
        }
        if (providers) listOf(Triple("Provider One", 0.004, 60L), Triple("Provider Two", 0.012, 45L), Triple("Easynews", 0.03, 30L)).forEach { (provider, share, mbits) ->
            for (back in 0 until DAYS) {
                if (random.nextInt(3) == 0) continue
                val asked = 2_000L + random.nextInt(20_000)
                val missing = (asked * share * (0.3 + random.nextDouble() * 1.4)).toLong()
                days += Day(today - back, provider, asked - missing, missing, if (provider == "Provider Two") random.nextInt(40).toLong() else 0,
                    (asked - missing) * 700_000L, mbits * 1_000_000 / 8 * (80 + random.nextInt(40)) / 100)
            }
        }
    }

    private fun <T> read(block: () -> T): T = synchronized(lock) { load(); trim(); block() }

    private fun change(block: () -> Unit) = synchronized(lock) {
        load(); block(); trim(); save()
    }

    private fun trim() {
        // Releases leave the per-release list after [DAYS] days (or past [MAX_RELEASES]) but stay counted for All time.
        fun fold(release: Release) {
            val totals = history.getOrPut(release.indexerId) { Totals(release.indexer) }
            totals.indexer = release.indexer; totals.counts[release.outcome.ordinal]++
        }
        val oldest = now() - DAYS * DAY_MS
        releases.entries.removeAll { (_, release) -> (release.at < oldest).also { if (it) fold(release) } }
        while (releases.size > MAX_RELEASES) releases.remove(releases.keys.first())?.let(::fold)
        // A provider's days are kept much longer (a few numbers a day) for 7 days, 30 days and All time.
        days.removeAll { it.day < now() / DAY_MS - KEEP_DAYS }
    }

    private fun load() {
        val target = file
        if (loaded && loadedFrom == target) return
        loaded = true; loadedFrom = target
        releases.clear(); days.clear(); history.clear()
        val text = target?.takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() } ?: return
        runCatching {
            val json = JSONObject(text)
            val list = json.optJSONArray("releases") ?: JSONArray()
            for (i in 0 until list.length()) {
                val item = list.getJSONObject(i)
                val outcome = runCatching { Outcome.valueOf(item.getString("outcome")) }.getOrNull() ?: continue
                releases[item.getString("key")] = Release(item.getString("indexerId"), item.getString("indexer"), outcome, item.getLong("at"))
            }
            val older = json.optJSONArray("history") ?: JSONArray()
            for (i in 0 until older.length()) {
                val item = older.getJSONObject(i)
                val counts = item.optJSONArray("counts") ?: continue
                history[item.getString("id")] = Totals(item.getString("indexer"), IntArray(Outcome.values().size) { counts.optInt(it) })
            }
            val saved = json.optJSONArray("providers") ?: JSONArray()
            for (i in 0 until saved.length()) {
                val item = saved.getJSONObject(i)
                days += Day(item.getLong("day"), item.getString("provider"), item.optLong("articles"), item.optLong("missing"),
                    item.optLong("rescued"), item.optLong("bytes"), item.optLong("bestRate"))
            }
        }
    }

    private fun save() {
        val target = file ?: return
        val json = JSONObject()
            .put("releases", JSONArray().apply {
                releases.forEach { (key, release) ->
                    put(JSONObject().put("key", key).put("indexerId", release.indexerId).put("indexer", release.indexer)
                        .put("outcome", release.outcome.name).put("at", release.at))
                }
            })
            .put("history", JSONArray().apply {
                history.forEach { (id, totals) ->
                    put(JSONObject().put("id", id).put("indexer", totals.indexer).put("counts", JSONArray().apply { totals.counts.forEach { put(it) } }))
                }
            })
            .put("providers", JSONArray().apply {
                days.forEach { day ->
                    put(JSONObject().put("day", day.day).put("provider", day.provider).put("articles", day.articles).put("missing", day.missing)
                        .put("rescued", day.rescued).put("bytes", day.bytes).put("bestRate", day.bestRate))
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
    private const val MAX_RELEASES = 2000
    /** How long a provider's daily figures are kept (about three years). */
    private const val KEEP_DAYS = 1_100L
}
