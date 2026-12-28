package dev.pov.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.inspector.MediaExtractorCompat
import dev.pov.tv.data.SecureStore

/** Settings → Playback → Built-in seek previews. Seekr previews, when Seekr has the title, are used instead. */
internal class BuiltInPreviewPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("pov_seek_previews", Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = prefs.getBoolean("built_in", false)
        set(value) = prefs.edit().putBoolean("built_in", value).apply()
}

/**
 * Seek previews made on this device from the video itself, only where the viewer looks: nothing is made before
 * playback and nothing in the background. The file's index is read once a film plays ([start]); while the viewer moves
 * along the seek bar ([want]) the keyframes around that spot are fetched, a few at once, nearest first, and decoded on
 * the CPU with what the film leaves over ([PreviewDecoder]). A new spot replaces the wishes for the last one.
 *
 * Bytes come through the same kinds of sources as the player's, so Usenet, Easynews, RARs and links with headers work.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal object BuiltInSeekPreviews {
    internal const val TAG = "PovPreviews"
    private const val WIDTH = 320
    /** Keyframes fetched at once: each read mostly waits on the network. */
    private const val READERS = 3
    /** Pictures are kept per five seconds of film. */
    internal const val SLOT_MS = 5_000L
    /** After this long without a wish the extra connections and the decoder are let go. */
    private const val IDLE_MS = 10_000L
    /** A picture still not here after this long is fetched over another connection too; the first to arrive is used. */
    private const val STUCK_MS = 4_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var job: Job? = null
    /** Told on the main thread when a picture is ready. */
    var onPicture: (() -> Unit)? = null
    /** Told on the main thread when the file is open: from now on pictures can be asked for. */
    var onReady: (() -> Unit)? = null

    /** Opens [address] for previews (once; off the main thread). They are there when [ready] turns true. */
    @Synchronized fun start(context: Context, address: String, headers: Map<String, String>) {
        if (address.isEmpty() || job?.address == address) return
        clear()
        val app = context.applicationContext
        // The same way into the file as the player's: an MKV with an odd index, or a video inside a RAR.
        // A RAR's parts are links of their own, which one shared reader can't tell apart.
        val http = if (RarSlice.marked(address)) null else PreviewHttp(headers)
        val sources = AbortableSources(MkvCueThinning.Factory(MkvChainedIndex.Factory(RarSlice.Factory(
            ExternalPlayer.sources(app, SecureStore(app), headers, http)))))
        job = Job(address, sources, http).also { it.begin() }
    }

    /** Previews can be made for this link. */
    fun ready(address: String): Boolean = job.let { it != null && it.address == address && it.usable }

    /** Still finding out whether they can. */
    fun opening(address: String): Boolean = job.let { it == null || it.address != address || !it.settled }

    /** The spots the viewer sees now, most wanted first; replaces the last ones. */
    fun want(positions: List<Long>) { job?.want(positions.map(::slotOf).distinct()) }

    /** The viewer chose, or left: nothing more is fetched, so the film has the connection to itself. */
    fun rest() { job?.want(emptyList()) }

    /** The picture for [positionMs], or null when it isn't made yet. */
    fun picture(address: String, positionMs: Long): Bitmap? = job?.takeIf { it.address == address }?.picture(slotOf(positionMs))

    /**
     * What to make while the viewer races along at [pace] (film milliseconds per second, negative going back): spots they
     * will be at when the pictures are ready, on whole minutes so the same ones serve again.
     */
    internal fun ahead(positionMs: Long, pace: Float, lengthMs: Long): List<Long> {
        val lead = reach(pace) * if (pace < 0) -1 else 1
        return listOf(lead, lead * 2, lead / 2).map { (positionMs + it + 30_000).coerceAtLeast(0) / 60_000 * 60_000 }.filter { it < lengthMs }.distinct()
    }
    /** How far off a picture may be at that speed: about a second and a half of moving, one to five minutes. */
    internal fun reach(pace: Float): Long = (kotlin.math.abs(pace) * 1.5f).toLong().coerceIn(60_000L, 300_000L)

    /** The closest picture made so far within [rangeMs] (half a minute) of [positionMs]. */
    fun nearest(address: String, positionMs: Long, rangeMs: Long = 30_000L): Bitmap? =
        (0..(rangeMs / SLOT_MS).toInt()).firstNotNullOfOrNull { step -> picture(address, positionMs + step * SLOT_MS) ?: picture(address, positionMs - step * SLOT_MS) }

    /** Forgets everything (another video, or the player closed for good). */
    @Synchronized fun clear() { job?.stop(); job = null }

    internal fun slotOf(positionMs: Long) = (positionMs.coerceAtLeast(0) + SLOT_MS / 2) / SLOT_MS * SLOT_MS

    private class Keyframe(val slot: Long, val bytes: ByteArray, val size: Int)

    /** One link's previews: its readers, its decoder and its pictures. */
    private class Job(val address: String, private val sources: AbortableSources, private val http: PreviewHttp?) {
        private val lock = Object()
        private var wanted: List<Long> = emptyList()
        private var wantedAt = 0L
        private val busy = HashSet<Long>()
        private val failed = HashSet<Long>()
        /** The spots being fetched and since when; those asked for twice. */
        private val since = HashMap<Long, Long>()
        private val twice = HashSet<Long>()
        private var readers = 0
        private var decoding = false
        private val fetched = ArrayDeque<Keyframe>()
        @Volatile private var stopped = false
        @Volatile var usable = false; private set
        /** Whether [usable] is known by now. */
        @Volatile var settled = false; private set
        @Volatile private var video: VideoKind? = null
        /** Small JPEGs (10–20 KB each), up to about 6 MB, and the last few as pictures. */
        private val jpegs = object : LruCache<Long, ByteArray>(6 * 1024 * 1024) { override fun sizeOf(key: Long, value: ByteArray) = value.size }
        private val shown = LruCache<Long, Bitmap>(14)

        fun begin() = reader(first = true)

        fun want(slots: List<Long>) {
            synchronized(lock) {
                wanted = slots; if (slots.isNotEmpty()) wantedAt = SystemClock.elapsedRealtime()
                lock.notifyAll()
                if (!usable || stopped || pending() == 0) return
                // One reader is always there; more join while there is something for them to do.
                repeat(minOf(READERS, pending()) - readers) { reader(first = false) }
                if (!decoding) { decoding = true; thread("preview-decoder") { decode() } }
            }
        }

        fun picture(slot: Long): Bitmap? = shown.get(slot) ?: jpegs.get(slot)
            ?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.also { shown.put(slot, it) }

        fun stop() {
            stopped = true; usable = false
            synchronized(lock) { wanted = emptyList(); fetched.clear(); lock.notifyAll() }
            // Closing a connection can take a moment, which the screen shouldn't wait for.
            thread("preview-stop") { sources.abort() }
        }

        private fun thread(name: String, body: () -> Unit) {
            Thread(body, name).apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
        }
        private fun open(slot: Long) = slot !in busy && slot !in failed && jpegs.get(slot) == null
        private fun pending() = wanted.count(::open)
        private fun resting() = SystemClock.elapsedRealtime() - wantedAt > IDLE_MS

        /** Takes the most wanted spot nobody is fetching; null when this reader isn't needed any more. */
        private fun next(first: Boolean): Long? = synchronized(lock) {
            while (!stopped) {
                // Never far ahead of the decoder: the viewer may have moved on by then.
                if (fetched.size < 2) wanted.firstOrNull(::open)?.let { busy += it; since[it] = SystemClock.elapsedRealtime(); return it }
                val now = SystemClock.elapsedRealtime()
                wanted.firstOrNull { slot -> slot !in twice && since[slot]?.let { now - it > STUCK_MS } == true }?.let { slot ->
                    twice += slot; DiagLog.i(TAG) { "$slot ms: slow, asked again" }; return slot
                }
                if (!first && resting()) return null
                lock.wait(if (first && since.isEmpty()) 0L else 1_000L)
            }
            null
        }

        private fun reader(first: Boolean) {
            readers++                                                       // under [lock], or before anyone else is here
            thread("preview-reader") {
                var file: KeyframeVideo? = null
                var slot = -1L
                var broken = 0
                try {
                    val began = SystemClock.elapsedRealtime()
                    file = KeyframeVideo.open(sources, address)
                    if (first) {
                        http?.fileIsOpen()
                        val kind = file.kind
                        video = kind
                        usable = !stopped && kind.codec != null && (file.durationMs ?: 0) >= 60_000
                        DiagLog.i(TAG) { "ready for previews in ${SystemClock.elapsedRealtime() - began} ms: ${kind.mime}, light ${kind.light}, usable $usable" }
                        settled = true
                        if (!usable) return@thread
                        main.post { if (!stopped) onReady?.invoke() }
                    }
                    while (true) {
                        slot = next(first) ?: break
                        val at = SystemClock.elapsedRealtime()
                        val frame = try { file!!.keyframe(slot) } catch (error: Exception) {
                            if (stopped || ++broken >= 3) throw error
                            // The connection may have died of old age between two looks: one fresh start.
                            DiagLog.i(TAG) { "$slot ms: opened again after ${SystemClock.elapsedRealtime() - at} ms (${error.javaClass.simpleName})" }
                            file?.release(); file = KeyframeVideo.open(sources, address); file!!.keyframe(slot)
                        }
                        synchronized(lock) {
                            // Asked for twice and already here: this one came second.
                            val late = since.remove(slot) == null
                            if (late) broken = 0
                            else if (frame == null) { busy -= slot; failed += slot }
                            else { broken = 0; fetched.addLast(Keyframe(slot, frame.first, frame.first.size)) }
                            lock.notifyAll()
                        }
                        if (frame != null) DiagLog.i(TAG) { "$slot ms: ${frame.first.size / 1024} KB fetched in ${SystemClock.elapsedRealtime() - at} ms" }
                        slot = -1L
                        // A file whose index can't be read lands every seek on the same frame: no previews then.
                        if (file!!.unseekable()) { DiagLog.i(TAG) { "this file can't be seeked by keyframe" }; usable = false; break }
                    }
                } catch (error: Throwable) {
                    if (!stopped) DiagLog.i(TAG) { "preview reader stopped: ${error.javaClass.simpleName} ${error.message}" }
                    if (first) { usable = false; settled = true }
                } finally {
                    file?.release()
                    synchronized(lock) { readers--; if (slot >= 0 && since.remove(slot) != null) { busy -= slot; failed += slot }; lock.notifyAll() }
                }
            }
        }

        private fun decode() {
            var decoder: PreviewDecoder? = null
            val kind = video
            try {
                decoder = kind?.codec?.let(PreviewDecoder::open)
                if (decoder == null || kind == null) { usable = false; return }
                while (true) {
                    val frame = synchronized(lock) {
                        while (!stopped && fetched.isEmpty() && !(resting() && busy.isEmpty())) lock.wait(1_000)
                        if (stopped || fetched.isEmpty()) return
                        // What the viewer looks at now comes first; the rest is still worth keeping.
                        val best = fetched.minByOrNull { one -> wanted.indexOf(one.slot).let { if (it < 0) Int.MAX_VALUE else it } }!!
                        fetched.remove(best); lock.notifyAll(); best
                    }
                    val at = SystemClock.elapsedRealtime()
                    val out = decoder.decode(frame.bytes, frame.size, WIDTH, kind.light, kind.wide, kind.full)
                    val jpeg = out?.let {
                        val picture = Bitmap.createBitmap(it, 2, it[0], it[0], it[1], Bitmap.Config.ARGB_8888)
                        java.io.ByteArrayOutputStream(24 * 1024).also { bytes -> picture.compress(Bitmap.CompressFormat.JPEG, 82, bytes); picture.recycle() }.toByteArray()
                    }
                    if (jpeg != null) jpegs.put(frame.slot, jpeg)
                    synchronized(lock) { busy -= frame.slot; if (jpeg == null) failed += frame.slot; lock.notifyAll() }
                    DiagLog.i(TAG) { "${frame.slot} ms: ${if (jpeg != null) "made" else "not decodable"} in ${SystemClock.elapsedRealtime() - at} ms" }
                    if (jpeg != null) main.post { if (!stopped) onPicture?.invoke() }
                }
            } catch (_: InterruptedException) {
            } finally {
                decoder?.close()
                synchronized(lock) { decoding = false }
            }
        }
    }
}

/**
 * The player's sources with an off switch: [abort] closes every read in progress (OK, Back, a time limit), and every
 * read after it fails at once.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class AbortableSources(private val upstream: DataSource.Factory) : DataSource.Factory {
    private val open = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<DataSource, Boolean>())
    /** Threads inside a read right now: closing a source doesn't wake one waiting on a news server, an interrupt does. */
    private val inside = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Thread, Boolean>())
    @Volatile var aborted = false
        private set
    private val children = java.util.concurrent.CopyOnWriteArrayList<AbortableSources>()

    fun abort() {
        aborted = true
        inside.forEach { it.interrupt() }
        open.forEach { runCatching { it.close() } }
        children.forEach { it.abort() }
    }

    /** Sources over [other] that are stopped together with these (OK, Back or a time limit stops both). */
    fun linked(other: DataSource.Factory): AbortableSources =
        (if (other === upstream) this else AbortableSources(other).also { child -> children += child; if (aborted) child.abort() })

    private inline fun <T> guarded(block: () -> T): T {
        if (aborted) throw java.io.InterruptedIOException("previews stopped")
        val thread = Thread.currentThread()
        inside += thread
        try { return block() } finally { inside -= thread }
    }

    override fun createDataSource(): DataSource {
        val inner = upstream.createDataSource()
        return object : DataSource {
            override fun addTransferListener(transferListener: TransferListener) = inner.addTransferListener(transferListener)
            // Marked as reads that needn't run at full speed: on Usenet they are peeks that leave the player's
            // read-ahead alone.
            override fun open(dataSpec: DataSpec): Long = guarded { open += inner
                inner.open(dataSpec.buildUpon().setFlags(dataSpec.flags or DataSpec.FLAG_MIGHT_NOT_USE_FULL_NETWORK_SPEED).build()) }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = guarded { inner.read(buffer, offset, length) }
            override fun getUri(): Uri? = inner.uri
            override fun getResponseHeaders(): Map<String, List<String>> = inner.responseHeaders
            override fun close() { open -= inner; inner.close() }
        }
    }
}

/** How a video's keyframes are to be decoded and brought down to an SDR picture. */
internal class VideoKind(val mime: String, val codec: String?, val light: Int, val wide: Boolean, val full: Boolean) {
    companion object {
        const val SDR = 0; const val PQ = 1; const val HLG = 2; const val DOLBY_5 = 3

        fun of(mime: String, codecs: String?, transfer: Int?, standard: Int?, range: Int?): VideoKind {
            val dolby = mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
            val profile = if (dolby) codecs?.split('.')?.getOrNull(1)?.toIntOrNull() else null
            val real = when {
                !dolby -> mime
                codecs?.startsWith("dav1") == true -> "video/av01"
                codecs?.startsWith("dva") == true -> MediaFormat.MIMETYPE_VIDEO_AVC
                else -> MediaFormat.MIMETYPE_VIDEO_HEVC
            }
            val light = when {
                profile == 5 -> DOLBY_5                                     // no ordinary picture underneath
                transfer == MediaFormat.COLOR_TRANSFER_ST2084 -> PQ
                transfer == MediaFormat.COLOR_TRANSFER_HLG -> HLG
                dolby && transfer == null -> PQ                             // profiles 7 and 8 sit on HDR10
                else -> SDR
            }
            return VideoKind(real, PreviewDecoder.codecFor(real), light,
                standard == MediaFormat.COLOR_STANDARD_BT2020 || light != SDR, range == MediaFormat.COLOR_RANGE_FULL)
        }
    }
}

/** The video track of one link, read with Media3's extractors, and each keyframe as it is asked for. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal class KeyframeVideo private constructor(private val extractor: MediaExtractorCompat, format: MediaFormat) {
    private fun MediaFormat.int(key: String): Int? = if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null
    val kind = VideoKind.of(format.getString(MediaFormat.KEY_MIME)!!, format.getString(MediaFormat.KEY_CODECS_STRING),
        format.int(MediaFormat.KEY_COLOR_TRANSFER), format.int(MediaFormat.KEY_COLOR_STANDARD), format.int(MediaFormat.KEY_COLOR_RANGE))
    val durationMs: Long? = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else null
    /** The parameter sets, sent ahead of each keyframe (AV1 and VP9 keyframes carry their own). */
    private val header: ByteArray = if (kind.mime == "video/av01" || kind.mime == MediaFormat.MIMETYPE_VIDEO_VP9) ByteArray(0)
        else listOf("csd-0", "csd-1").mapNotNull { runCatching { format.getByteBuffer(it) }.getOrNull() }
            .map { source -> source.duplicate().let { part -> part.rewind(); ByteArray(part.remaining()).also(part::get) } }.fold(ByteArray(0), ByteArray::plus)
    private val landed = ArrayList<Pair<Long, Long>>()

    /** The keyframe at or before [positionMs]: its bytes and time, or null when there is none. */
    fun keyframe(positionMs: Long): Pair<ByteArray, Long>? {
        extractor.seekTo(positionMs * 1000, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
        val size = extractor.sampleSize.toInt()
        if (size <= 0 || size > MAX_KEYFRAME) return null
        val bytes = header.copyOf(header.size + size)
        val into = java.nio.ByteBuffer.wrap(bytes, header.size, size).slice()
        val read = extractor.readSampleData(into, 0)
        if (read <= 0) return null
        val time = extractor.sampleTime
        if (landed.size < 8) landed += positionMs to time
        return (if (read == size) bytes else bytes.copyOf(header.size + read)) to time
    }

    /** Seeks to spots minutes apart that all landed on the same frame: the file's index wasn't readable. */
    fun unseekable(): Boolean = landed.size >= 3 && landed.map { it.second }.distinct().size == 1 &&
        landed.maxOf { it.first } - landed.minOf { it.first } > 60_000

    fun release() { runCatching { extractor.release() } }

    companion object {
        private const val MAX_KEYFRAME = 16 shl 20

        fun open(sources: DataSource.Factory, address: String): KeyframeVideo {
            val extractor = MediaExtractorCompat(DefaultExtractorsFactory(), sources)
            try {
                extractor.setDataSource(Uri.parse(address), 0)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
                } ?: error("no video track")
                extractor.selectTrack(track)
                return KeyframeVideo(extractor, extractor.getTrackFormat(track))
            } catch (error: Exception) { extractor.release(); throw error }
        }
    }
}
