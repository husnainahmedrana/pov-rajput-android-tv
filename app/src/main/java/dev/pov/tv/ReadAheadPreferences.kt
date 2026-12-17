package dev.pov.tv

import android.content.Context
import androidx.media3.exoplayer.DefaultLoadControl

/** How far ahead the player downloads. The byte budget follows the app's memory so long buffers cannot exhaust it. */
internal enum class ReadAhead(private val english: String, val seconds: Int) {
    STANDARD("Standard · 50 seconds", 50),
    LONG("Long · 2 minutes", 120),
    MAXIMUM("Maximum · 5 minutes", 300);
    val label: String get() = UiText.of(english)
}

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class ReadAheadPreferences(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("pov_playback", Context.MODE_PRIVATE)
    var mode: ReadAhead
        get() = ReadAhead.entries.firstOrNull { it.name == preferences.getString("read_ahead", null) } ?: ReadAhead.LONG
        set(value) { preferences.edit().putString("read_ahead", value.name).apply() }

    /** [usenet]: player's share is smaller. [tvProgressiveFile]: eligible TV HTTP file (Media3 fixes back buffer here). */
    fun loadControl(usenet: Boolean = false, tvProgressiveFile: Boolean = false): DefaultLoadControl {
        val read = mode
        val builder = DefaultLoadControl.Builder()
            // Keeping the last few seconds (from a keyframe) lets short skips play from memory. Eligible TV files retain 3 s.
            .setBackBuffer(retainedBackBufferMs(usenet, read, tvProgressiveFile), true)
        // Usenet: restart after a stall with a few seconds more in hand. One slow article is common from far away
        // (700 KB can take 5–10 s on one connection). The first start used to wait for that much too, because with
        // only 2–3 s buffered the picture froze at 0:02–0:03 on nearly every start; the opening articles are now
        // fetched beside the seek index ([dev.pov.tv.usenet.UsenetMedia.warmIndex]), so the start needs less.
        // TRIAL (2026-11-28): if starts freeze again at 0:02–0:03, set USENET_FIRST_START_MS back to USENET_START_MS.
        // Debrid and direct files: the picture starts on 1.5 s of video (Media3's default waits for 2.5 s); the read-ahead
        // keeps filling behind it, and a stall still restarts on the usual 5 s.
        val startMs = if (usenet) USENET_FIRST_START_MS else FILE_START_MS
        val restartMs = if (usenet) USENET_START_MS else DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
        if (read == ReadAhead.STANDARD) {
            if (!usenet) return builder.setBufferDurationsMs(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, startMs, restartMs).build()
            return builder.setBufferDurationsMs(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, startMs, restartMs)
                .setTargetBufferBytes(usenetBudgetBytes(Runtime.getRuntime().maxMemory(), DefaultLoadControl.DEFAULT_MAX_BUFFER_MS / 1000))
                .setPrioritizeTimeOverSizeThresholds(false).build()
        }
        val ms = read.seconds * 1000
        return builder
            // Equal min and max keep the buffer topped up instead of waiting for it to drain to 50 seconds.
            .setBufferDurationsMs(ms, ms, startMs, restartMs)
            .setTargetBufferBytes(if (usenet) usenetBudgetBytes(Runtime.getRuntime().maxMemory(), read.seconds) else budgetBytes(Runtime.getRuntime().maxMemory(), read))
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
    }

    companion object {
        /** Ten seconds covers the keyframe gap of almost every film encode. */
        const val BACK_BUFFER_MS = 10_000
        const val PROGRESSIVE_BACK_BUFFER_MS = 3_000
        /** Video the picture starts on for debrid and direct files. */
        const val FILE_START_MS = 1_500

        /** 3 s only for an eligible TV progressive HTTP file on MAXIMUM, not Usenet; otherwise 10 s, so a skip back plays from memory. */
        internal fun retainedBackBufferMs(usenet: Boolean, read: ReadAhead, tvProgressiveFile: Boolean): Int =
            if (!usenet && tvProgressiveFile && read == ReadAhead.MAXIMUM) PROGRESSIVE_BACK_BUFFER_MS else BACK_BUFFER_MS

        /** Positively verified http/https scheme (an explicit "://" with an http or https scheme). */
        internal fun isHttpUrl(url: String): Boolean {
            val scheme = url.substringBefore("://", "")
            return scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)
        }

        internal fun isAdaptiveStreamingUrl(url: String): Boolean {
            val path = url.substringBefore('?').substringBefore('#')
            return path.endsWith(".m3u8", ignoreCase = true) || path.endsWith(".mpd", ignoreCase = true)
        }
        /** Buffered before a Usenet video carries on after a stall. */
        const val USENET_START_MS = 5_500
        /**
         * Buffered before a Usenet video first starts: 2.5 s (5.5 s in 0.4.18–0.4.20, 3 s in 0.4.21; 1.5 s stalled 4K
         * a second in, 2026-11-29). 0.4.17 used the
         * player's ~1 s and started 9.5 s sooner on the same link (2026-11-29); the opening is now fetched ahead, which
         * the 0:02 freezes of those days lacked.
         */
        const val USENET_FIRST_START_MS = 2_500
        /**
         * Up to half the heap: about 190 MB on the onn 4K's 384 MB, enough for over a minute of a typical 1080p file.
         * A third ([share] 3) while Usenet streams in the app: its read-ahead, the next volume and the NZB need room too.
         */
        /**
         * The player's buffer while Usenet streams in the app: a quarter of the heap (96 MB on the onn 4K's 384 MB),
         * about 25 s of a 4K WEB-DL. The general budget's floor (the player's default, 131 MB) is not kept here: with
         * it a 4K MP4 (its sample tables ~100 MB) and the engine's read-ahead took the heap to 364 of 384 MB (2026-12-13).
         */
        internal fun usenetBudgetBytes(maxMemory: Long, seconds: Int): Int =
            minOf(seconds * 2_500_000L, maxMemory / 4, Int.MAX_VALUE.toLong()).coerceAtLeast(USENET_MIN_BUFFER_BYTES).toInt()
        private const val USENET_MIN_BUFFER_BYTES = 24L * 1024 * 1024

        internal fun budgetBytes(maxMemory: Long, read: ReadAhead, share: Int = 2): Int {
            val ceiling = maxMemory / share
            val wanted = read.seconds * 2_500_000L  // about 20 Mbit/s
            return minOf(wanted, ceiling, Int.MAX_VALUE.toLong()).coerceAtLeast(DefaultLoadControl.DEFAULT_VIDEO_BUFFER_SIZE.toLong()).toInt()
        }
    }
}
