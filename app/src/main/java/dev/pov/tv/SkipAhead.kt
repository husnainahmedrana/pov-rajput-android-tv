package dev.pov.tv

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.text.SubtitleParser

/**
 * Skip intro without a loading ring: while the intro (or recap) plays, the start of what follows it is fetched into
 * memory, once the film has enough of its own loaded. [StartBytes] hands those bytes to the player when it lands there.
 */
@UnstableApi
internal object SkipAhead {
    private const val TAG = "PovSkip"
    /** Seconds of film to have ready, within the memory limit. */
    private const val SECONDS = 8
    private const val MIN_BYTES = 2L * 1024 * 1024
    private const val MAX_BYTES = 24L * 1024 * 1024

    /** The fetched bytes from [start]; [count] grows while they arrive. */
    internal class Piece(val key: String, val start: Long, size: Int) {
        val bytes = ByteArray(size)
        @Volatile var count = 0
        @Volatile var total = C.LENGTH_UNSET.toLong()
        @Volatile var stopped = false
    }

    /** What the player reads through, below the memory layer; the index of the file now playing. */
    @Volatile private var sources: DataSource.Factory? = null
    @Volatile private var address = ""
    @Volatile private var index: SeekMap? = null
    @Volatile internal var piece: Piece? = null; private set

    /** The film's own loading comes first: nothing is fetched here while it has too little ready. */
    @Volatile private var held = false
    @Volatile private var toldAt = 0L

    /** How much of the film is loaded ahead of the playhead, told every moment while it plays. */
    fun reserve(aheadMs: Long) {
        toldAt = android.os.SystemClock.elapsedRealtime()
        val hold = holds(held, aheadMs)
        if (hold != held && piece?.let { !it.stopped && it.count < it.bytes.size } == true)
            DiagLog.i(TAG) { "loading ahead ${if (hold) "paused" else "goes on"}: the film has ${aheadMs / 1000} s ready" }
        held = hold
    }

    /** Paused under [LOW_MS] of film ready, on again from [ENOUGH_MS]. */
    internal fun holds(was: Boolean, aheadMs: Long) = if (was) aheadMs < ENOUGH_MS else aheadMs < LOW_MS

    /** Held, or not told for a while (previews or a menu are open): the film may need the connection. */
    private fun mustWait() = held || android.os.SystemClock.elapsedRealtime() - toldAt > SILENT_MS

    /** A new video (an empty [uri]: one nothing is fetched ahead for). */
    fun reset(uri: String, through: DataSource.Factory?) { piece?.stopped = true; piece = null; index = null; address = uri; sources = through }
    fun learn(map: SeekMap) { if (map.isSeekable) index = map }

    /** Where a skip to [endMs] lands: the keyframe beside it when one is close, as decoding up to the exact spot takes time. */
    fun landing(endMs: Long): Long = index?.let { landing(it, endMs) } ?: endMs

    internal fun landing(map: SeekMap, endMs: Long): Long {
        val points = map.getSeekPoints(endMs * 1000)
        // Rounded up: a hair before the keyframe would mean starting from the one before it.
        val before = (points.first.timeUs + 999) / 1000; val after = (points.second.timeUs + 999) / 1000
        return when {
            endMs - before in 0..BEFORE_MS -> before
            after - endMs in 0..AFTER_MS -> after
            else -> endMs
        }
    }

    /** Fetches the start of what follows [endMs] (once). [fileBytes] over [durationMs] tells how much a few seconds are. */
    fun prepare(endMs: Long, fileBytes: Long?, durationMs: Long) {
        val map = index ?: return
        val factory = sources ?: return
        if (address.isEmpty()) return
        val start = map.getSeekPoints(landing(map, endMs) * 1000).first.position
        val now = piece
        if (now != null && now.key == address && now.start == start) return
        val perSecond = if (fileBytes != null && durationMs > 0) fileBytes * 1000 / durationMs else MIN_BYTES
        // At most a sixteenth of the app's memory, so a TV with little of it is left alone.
        val size = (perSecond * SECONDS).coerceIn(MIN_BYTES, minOf(MAX_BYTES, Runtime.getRuntime().maxMemory() / 16).coerceAtLeast(MIN_BYTES)).toInt()
        now?.stopped = true
        val made = try { Piece(address, start, size) } catch (_: OutOfMemoryError) { return }
        piece = made
        Thread({
            val source = factory.createDataSource()
            val began = android.os.SystemClock.elapsedRealtime()
            try {
                // Marked as a read that needn't run at full speed: on Usenet it leaves the player's read-ahead alone.
                val length = source.open(DataSpec.Builder().setUri(Uri.parse(made.key)).setPosition(start).setFlags(DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED).build())
                if (length != C.LENGTH_UNSET.toLong()) made.total = start + length
                while (!made.stopped && made.count < size) {
                    if (mustWait()) { Thread.sleep(100); continue }
                    val n = source.read(made.bytes, made.count, minOf(64 * 1024, size - made.count))
                    if (n < 0) break
                    made.count += n
                }
                DiagLog.i(TAG) { "ready after the skip: ${made.count / 1024} KB at $endMs ms in ${android.os.SystemClock.elapsedRealtime() - began} ms" }
            } catch (error: Exception) { DiagLog.i(TAG) { "not fetched ahead of the skip: ${error.message}" } }
            finally { runCatching { source.close() } }
        }, "skip-ahead").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    /** The piece when it holds [position] of [uri]; the fetch stops there, as the player reads on by itself. */
    internal fun find(uri: Uri, position: Long): Piece? = piece?.takeIf {
        it.total > 0 && position >= it.start && position < it.start + it.count && it.key == uri.toString() }?.also { it.stopped = true }

    /** The film has moved past the skip: the memory is free again. */
    fun done() { piece?.stopped = true; piece = null }

    private const val LOW_MS = 6_000L
    private const val ENOUGH_MS = 10_000L
    private const val SILENT_MS = 3_000L
    private const val BEFORE_MS = 2_500L
    private const val AFTER_MS = 1_000L
}

/** The usual readers, telling [SkipAhead] where the file's index says each moment is. */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class, androidx.media3.common.util.ExperimentalApi::class])
@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
internal class IndexWatchingExtractors(private val usual: ExtractorsFactory) : ExtractorsFactory {
    private class Watched(private val one: Extractor) : Extractor {
        override fun sniff(input: ExtractorInput) = one.sniff(input)
        override fun getSniffFailureDetails() = one.sniffFailureDetails
        override fun getUnderlyingImplementation(): Extractor = one.underlyingImplementation
        override fun read(input: ExtractorInput, seekPosition: PositionHolder) = one.read(input, seekPosition)
        override fun seek(position: Long, timeUs: Long) = one.seek(position, timeUs)
        override fun release() = one.release()
        override fun init(output: ExtractorOutput) = one.init(object : ExtractorOutput {
            override fun track(id: Int, type: Int) = output.track(id, type)
            override fun endTracks() = output.endTracks()
            override fun seekMap(seekMap: SeekMap) { SkipAhead.learn(seekMap); output.seekMap(seekMap) }
        })
    }
    private fun wrap(all: Array<Extractor>): Array<Extractor> = Array(all.size) { Watched(all[it]) }

    override fun createExtractors() = wrap(usual.createExtractors())
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>) = wrap(usual.createExtractors(uri, responseHeaders))
    override fun setSubtitleParserFactory(factory: SubtitleParser.Factory): ExtractorsFactory { usual.setSubtitleParserFactory(factory); return this }
    override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory { usual.experimentalSetTextTrackTranscodingEnabled(enabled); return this }
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): ExtractorsFactory { usual.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs); return this }
    override fun setParseHagcMetadata(parse: Boolean): ExtractorsFactory { usual.setParseHagcMetadata(parse); return this }
}
