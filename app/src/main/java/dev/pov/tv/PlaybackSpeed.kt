package dev.pov.tv

import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.util.concurrent.atomic.AtomicLong

/**
 * How fast the playing video arrives (debrid, Usenet, direct links), for Settings → Playback → Show download speed.
 * Counts the bytes every data source hands the player; P2P shows its engine's own speed instead.
 */
@UnstableApi
internal object PlaybackSpeed : TransferListener {
    /** Settings → Playback: "false" hides the speed beside the controls. On by default. */
    const val SHOW = "settings.show_speed"

    private val bytes = AtomicLong()
    private var lastBytes = 0L
    private var lastAt = 0L
    /** The last few one-second samples (bits per second), averaged so the number doesn't jump. */
    private val samples = ArrayDeque<Long>()
    /** Each news provider's bytes at the last [sample] and its last few one-second samples. */
    private val providerLast = HashMap<String, Long>()
    private val providerSamples = HashMap<String, ArrayDeque<Long>>()

    /** Whether the speed line shows ([SHOW] unless turned off). */
    fun shown(store: dev.pov.tv.data.SecureStore) = store.get(SHOW) != "false"

    /** Usenet with load balancing: each news provider's speed (bits per second) at the last [sample], in chain order. */
    @Volatile var providers: List<Pair<String, Long>> = emptyList()
    private var splitLoggedAt = 0L
        private set

    /** [base] with every data source it makes counted here. */
    fun counting(base: DataSource.Factory) = DataSource.Factory { base.createDataSource().apply { addTransferListener(this@PlaybackSpeed) } }

    override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) { count(bytesTransferred.toLong()) }

    /** [n] more bytes handed to the player. */
    internal fun count(n: Long) { bytes.addAndGet(n) }
    override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

    /** A new video: the average starts over. */
    fun reset() { synchronized(this) { samples.clear(); lastAt = 0L; lastBytes = bytes.get(); latest = null
        filling = false; filledAt = 0L; mostLoadedMs = 0L; grewFrom = bytes.get(); grewAt = 0L
        providerLast.clear(); providerSamples.clear(); providers = emptyList() } }

    /** The last [sample]'s average, for the speed line (null before the second reading). */
    @Volatile var latest: Long? = null
        private set

    /** Bits per second over the last few seconds; call about once a second (null until there are two readings). */
    fun sample(nowMs: Long): Long? = synchronized(this) {
        val total = bytes.get()
        val at = lastAt; val before = lastBytes
        lastAt = nowMs; lastBytes = total
        val counts = UsenetSessions.providerBytes()
        providers = counts.mapNotNull { (name, bytes) ->
            val earlier = providerLast.put(name, bytes)
            if (earlier == null || at == 0L || nowMs <= at || bytes < earlier) return@mapNotNull null
            val recent = providerSamples.getOrPut(name) { ArrayDeque() }
            recent.addLast((bytes - earlier) * 8_000 / (nowMs - at))
            while (recent.size > 3) recent.removeFirst()
            name to recent.average().toLong()
        }
        if (counts.isEmpty()) { providerLast.clear(); providerSamples.clear() }
        // Diagnostics (2026-12-17): each news provider's share every 5 s, to see why the speed line names them or not.
        if (counts.size > 1 && nowMs - splitLoggedAt >= 5_000) {
            splitLoggedAt = nowMs
            DiagLog.i("PovSpeed") { "split: " + counts.joinToString(" · ") { (name, _) ->
                "${shortName(name)} ${providers.firstOrNull { it.first == name }?.second?.let(::label) ?: "–"}" } }
        }
        if (at == 0L || nowMs <= at) return null.also { latest = null }
        val second = (total - before) * 8_000 / (nowMs - at)
        samples.addLast(second)
        while (samples.size > 3) samples.removeFirst()
        samples.average().toLong().also { latest = it }
    }


    // A fill: the player downloading non-stop because little is loaded (a start, a seek, a stall). Only then is the
    // speed the line's real speed; once full it only tops up as fast as the video plays, at the video's own bitrate.
    private var filling = false
    private var fillBytes = 0L
    private var fillAt = 0L
    /** When the byte count last grew (a fill ends at its last bytes, not at the tick that noticed it). */
    private var grewAt = 0L
    private var grewFrom = 0L
    private var mostLoadedMs = 0L
    /** The last finished fill's average speed (bits per second), 0 before one. */
    private var filledAt = 0L

    /**
     * Once a second, with the player's state ([loadedMs]: how far it has loaded past the picture, null when not known).
     * Returns a fill's average speed when one has just finished (all it downloaded over the time it took).
     */
    fun track(nowMs: Long, loading: Boolean, loadedMs: Long?): Long? = synchronized(this) {
        val total = bytes.get()
        if (total != grewFrom) { grewFrom = total; grewAt = nowMs }
        if (loadedMs != null) mostLoadedMs = maxOf(mostLoadedMs, loadedMs)
        if (!filling) {
            // Little loaded: below half of the most it has had (nothing yet at a start).
            val low = loadedMs == null || mostLoadedMs == 0L || loadedMs < mostLoadedMs / 2
            if (loading && low) { filling = true; fillBytes = total; fillAt = nowMs; grewAt = nowMs }
            return null
        }
        if (loading) return null
        filling = false
        val took = grewAt - fillAt
        val got = total - fillBytes
        if (took < 1_500 || got < 1_000_000) return null
        filledAt = got * 8_000 / took
        filledAt
    }

    /**
     * The speed line. Filling: "↓ 48 Mbps · 32 s loaded", the live speed; with two or more news providers sending,
     * "↓ 85 Mbps · 32 s · EW 52 · NH 33" (Mbps; short names, at most three named, the rest summed). Otherwise:
     * "✓ 121 s loaded · filled at 34 Mbps", the last fill's average, since topping up runs at the video's bitrate.
     * [loaded]: the seconds loaded ("32"), null when not known; [words]: "%1$s s loaded" and "filled at %1$s" texts.
     */
    fun line(bitsPerSecond: Long?, loaded: Long?, loadedText: (Long) -> String, filledText: (String) -> String): String? = synchronized(this) {
        if (!filling) {
            val parts = listOfNotNull(loaded?.let(loadedText), filledAt.takeIf { it > 0 }?.let { filledText(label(it)) })
            return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ", prefix = "\u2713 ")
        }
        val bits = bitsPerSecond ?: return null
        val sending = providers.filter { it.second >= 500_000 }
        if (sending.size < 2) return "\u2193 ${label(bits)}" + (loaded?.let { " · ${loadedText(it)}" } ?: "")
        fun mbps(rate: Long) = (rate + 500_000) / 1_000_000
        val shown = sending.take(3).joinToString(" · ") { (name, rate) -> "${shortName(name)} ${mbps(rate)}" }
        val rest = sending.drop(3).takeIf { it.isNotEmpty() }?.let { others -> " · +${others.size} ${mbps(others.sumOf { it.second })}" } ?: ""
        return "\u2193 ${label(bits)}" + (loaded?.let { " · $it s" } ?: "") + " · " + shown + rest
    }

    /** News providers' usual short names, by their name without spaces or dashes, lower case. */
    private val SHORT = mapOf("newshosting" to "NH", "eweka" to "EW", "easynews" to "EN", "frugalusenet" to "FU", "frugal" to "FU",
        "usenetexpress" to "UE", "giganews" to "GN", "tweaknews" to "TN", "newsgroupninja" to "NN", "newsdemon" to "ND",
        "usenetserver" to "US", "pureusenet" to "PU", "viper" to "VP", "vipernews" to "VP", "thundernews" to "TH", "supernews" to "SN", "cheapnews" to "CN",
        "newsgroupdirect" to "NG", "sunnyusenet" to "SU", "xsnews" to "XS", "astraweb" to "AW", "fastusenet" to "FA", "usenetnow" to "UN",
        "usenetprime" to "UP", "easyusenet" to "EU", "bulknews" to "BN", "xlned" to "XL", "123usenet" to "123", "hitnews" to "HN", "premiumize" to "PM")

    /**
     * A news provider's short name for the speed line: the usual one for known providers ("Newshosting" → "NH"), else
     * the initials of its words or capitalised parts ("Viper News", "BulkNews" → "VN", "BN"), else its first three letters.
     */
    internal fun shortName(name: String): String {
        val trimmed = name.trim()
        val key = trimmed.lowercase().filter { it.isLetterOrDigit() }
        SHORT[key]?.let { return it }
        SHORT.entries.firstOrNull { key.startsWith(it.key) }?.let { return it.value }
        val parts = trimmed.split(Regex("[\\s._-]+")).filter { it.isNotEmpty() }
            .flatMap { word -> Regex("[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])").findAll(word).map { it.value }.toList().ifEmpty { listOf(word) } }
        return if (parts.size >= 2) parts.take(3).joinToString("") { it.first().uppercase() }
            else trimmed.take(3).replaceFirstChar { it.uppercase() }
    }

    /** "48 Mbps", "850 kbps". */
    fun label(bitsPerSecond: Long): String = when {
        bitsPerSecond >= 10_000_000 -> "${bitsPerSecond / 1_000_000} Mbps"
        bitsPerSecond >= 1_000_000 -> "%.1f Mbps".format(java.util.Locale.ROOT, bitsPerSecond / 1_000_000.0)
        else -> "${bitsPerSecond / 1_000} kbps"
    }
}
