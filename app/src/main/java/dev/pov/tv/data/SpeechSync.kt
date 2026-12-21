package dev.pov.tv.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * When people talk in the playing video, worked out from its decoded sound on the device (no model, nothing sent
 * anywhere). Subtitles can then be lined up with the speech itself when no subtitle made for this exact file exists.
 *
 * Kept in [BIN_MS] bins of the video's own time, so seeking just fills other parts; reset for every new video.
 */
class SpeechTimeline {
    private var frames = ByteArray(0)
    private var speaking = ByteArray(0)

    @Synchronized fun reset() { frames = ByteArray(0); speaking = ByteArray(0) }

    /** One analysed 10 ms frame that starts at [atMs] in the video. */
    @Synchronized fun add(atMs: Long, speech: Boolean) {
        if (atMs < 0 || atMs > MAX_MS) return
        val bin = (atMs / BIN_MS).toInt()
        if (bin >= frames.size) {
            val size = maxOf(bin + 1, frames.size * 2, 4096).coerceAtMost((MAX_MS / BIN_MS).toInt() + 1)
            frames = frames.copyOf(size); speaking = speaking.copyOf(size)
        }
        // A part heard twice (a seek back) keeps its share of speech: both counts are halved before they overflow.
        if (frames[bin] >= 100) { frames[bin] = (frames[bin] / 2).toByte(); speaking[bin] = (speaking[bin] / 2).toByte() }
        frames[bin]++
        if (speech) speaking[bin]++
    }

    /** What was heard so far: per bin, heard at all and mostly speech. */
    @Synchronized fun snapshot(): Snapshot {
        val heard = java.util.BitSet(frames.size); val speech = java.util.BitSet(frames.size)
        for (i in frames.indices) if (frames[i] >= 3) { heard.set(i); if (speaking[i] * 2 > frames[i]) speech.set(i) }
        return Snapshot(heard, speech, frames.size)
    }

    /** Seconds of the video heard so far. */
    @Synchronized fun heardSeconds(): Int { var count = 0; for (f in frames) if (f >= 3) count++; return count * BIN_MS.toInt() / 1000 }

    class Snapshot(val heard: java.util.BitSet, val speech: java.util.BitSet, val bins: Int)

    companion object {
        const val BIN_MS = 50L
        /** Nothing past 6 hours is kept (a few hundred KB at most). */
        private const val MAX_MS = 6 * 3600_000L
    }
}

/**
 * Voice activity detection on decoded PCM: dialogue-band energy (300–3400 Hz) well above the sound's own recent floor,
 * with most of the energy in that band, held briefly so words join into phrases. On 5.1 and 7.1 sound only the centre
 * channel is heard, where films put the dialogue.
 */
class SpeechDetector(private val sampleRate: Int, private val output: (atMs: Long, speech: Boolean) -> Unit) {
    private val frameLength = (sampleRate / 100).coerceAtLeast(1)
    private val highPass = Biquad.highPass(sampleRate, 300.0)
    private val lowPass = Biquad.lowPass(sampleRate, 3400.0)
    private var bandSum = 0.0
    private var totalSum = 0.0
    private var filled = 0
    private var frameStartUs = -1L
    private var floorDb = -60.0
    private var floorKnown = false
    private var hold = 0
    private var run = 0

    /** Mono samples in -1..1, the first of them at [startUs] in the video. A jump in time starts a new frame. */
    fun feed(samples: FloatArray, count: Int, startUs: Long) {
        val expected = if (frameStartUs < 0) -1L else frameStartUs + filled * 1_000_000L / sampleRate
        if (expected < 0 || abs(startUs - expected) > 100_000) { bandSum = 0.0; totalSum = 0.0; filled = 0; frameStartUs = startUs; run = 0; hold = 0 }
        for (i in 0 until count) {
            val x = samples[i].toDouble()
            val y = lowPass.step(highPass.step(x))
            bandSum += y * y; totalSum += x * x; filled++
            if (filled == frameLength) {
                frame()
                frameStartUs += frameLength * 1_000_000L / sampleRate
                bandSum = 0.0; totalSum = 0.0; filled = 0
            }
        }
    }

    private fun frame() {
        val band = bandSum / frameLength; val total = totalSum / frameLength
        val db = 10 * log10(band + 1e-12)
        // The floor follows quiet stretches quickly and loud ones only slowly (about 10 s), so long speech stays speech.
        if (!floorKnown) { floorDb = db; floorKnown = true }
        floorDb += (db - floorDb) * if (db < floorDb) 0.1 else 0.001
        val voiced = db > -50 && db > floorDb + 9 && band > total * 0.45
        // Words: at least 3 frames in a row; held for 200 ms so the gaps between words stay inside the phrase.
        run = if (voiced) run + 1 else 0
        if (run >= 3) hold = 20 else if (hold > 0) hold--
        output(frameStartUs / 1000, run >= 3 || hold > 0)
    }

    private class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0
        fun step(x: Double): Double {
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1; x1 = x; y2 = y1; y1 = y
            return y
        }
        companion object {
            // Robert Bristow-Johnson's audio EQ cookbook, Q = 0.707.
            fun highPass(rate: Int, hz: Double) = make(rate, hz, high = true)
            fun lowPass(rate: Int, hz: Double) = make(rate, hz.coerceAtMost(rate * 0.45), high = false)
            private fun make(rate: Int, hz: Double, high: Boolean): Biquad {
                val w = 2 * PI * hz / rate; val alpha = sin(w) / (2 * 0.707); val c = cos(w); val a0 = 1 + alpha
                return if (high) Biquad((1 + c) / 2 / a0, -(1 + c) / a0, (1 + c) / 2 / a0, -2 * c / a0, (1 - alpha) / a0)
                else Biquad((1 - c) / 2 / a0, (1 - c) / a0, (1 - c) / 2 / a0, -2 * c / a0, (1 - alpha) / a0)
            }
        }
    }
}

/**
 * The player's decoded sound, as the audio sink receives it, turned into a [SpeechTimeline]. Called on the playback
 * thread: the work per sample is two small filters on one channel.
 */
class SpeechListener(val timeline: SpeechTimeline = SpeechTimeline()) {
    private var detector: SpeechDetector? = null
    private var channels = 0
    private var encoding = 0
    private var rate = 0
    private var streamOffsetUs = 0L
    private var lastBuffer: ByteBuffer? = null
    private var lastPtsUs = Long.MIN_VALUE
    private var mono = FloatArray(4096)
    /** Off unless subtitles are shown or a sync is listening. */
    @Volatile var enabled = false
    /** Diagnostics for preview logs: buffers and frames fed since the last [takeStats]. */
    @Volatile private var fedBuffers = 0L
    @Volatile private var fedFrames = 0L
    @Volatile private var droppedOff = 0L
    fun describe(): String = "enc=$encoding ch=$channels rate=$rate detector=${detector != null} enabled=$enabled offsetUs=$streamOffsetUs"
    fun takeStats(): String { val r = "fed=$fedBuffers buffers/$fedFrames frames, skipped(disabled)=$droppedOff"; fedBuffers = 0; fedFrames = 0; droppedOff = 0; return r }

    /** The sink's input format; anything but PCM (passthrough) is not heard. */
    fun configure(pcmEncoding: Int, channelCount: Int, sampleRate: Int) {
        encoding = pcmEncoding; channels = channelCount; rate = sampleRate
        detector = if (bytesPerSample(pcmEncoding) > 0 && channelCount > 0 && sampleRate > 0) SpeechDetector(sampleRate, timeline::add) else null
    }

    fun setOutputStreamOffsetUs(offsetUs: Long) { streamOffsetUs = offsetUs }

    fun flush() { lastBuffer = null; lastPtsUs = Long.MIN_VALUE }

    /** A buffer the sink was handed; the sink may hand the same one again until it has taken all of it. */
    fun feed(buffer: ByteBuffer, presentationTimeUs: Long) {
        val detector = detector ?: return
        if (!enabled) { droppedOff++; return }
        if (buffer === lastBuffer && presentationTimeUs == lastPtsUs) return
        lastBuffer = buffer; lastPtsUs = presentationTimeUs
        val width = bytesPerSample(encoding)
        val data = buffer.duplicate().order(ByteOrder.nativeOrder())
        val frames = data.remaining() / (width * channels)
        if (frames <= 0) return
        fedBuffers++; fedFrames += frames
        if (mono.size < frames) mono = FloatArray(frames)
        // Films keep dialogue in the centre (front left, front right, centre, LFE…); stereo is mixed down.
        val centre = channels >= 3
        val start = data.position()
        for (frame in 0 until frames) {
            val base = start + frame * width * channels
            mono[frame] = if (centre) sample(data, base + 2 * width) else {
                var sum = 0f; for (c in 0 until minOf(channels, 2)) sum += sample(data, base + c * width); sum / minOf(channels, 2)
            }
        }
        detector.feed(mono, frames, presentationTimeUs - streamOffsetUs)
    }

    private fun sample(data: ByteBuffer, at: Int): Float = when (encoding) {
        PCM_16 -> data.getShort(at) / 32768f
        PCM_FLOAT -> data.getFloat(at)
        PCM_24 -> ((data.get(at).toInt() and 0xFF) or ((data.get(at + 1).toInt() and 0xFF) shl 8) or (data.get(at + 2).toInt() shl 16)) / 8388608f
        PCM_32 -> data.getInt(at) / 2147483648f
        else -> 0f
    }

    companion object {
        // android.media.AudioFormat / media3 C.ENCODING_PCM_* values (kept here so this file needs no Android classes).
        const val PCM_16 = 2
        const val PCM_FLOAT = 4
        const val PCM_24 = 0x15
        const val PCM_32 = 0x16
        fun bytesPerSample(encoding: Int) = when (encoding) { PCM_16 -> 2; PCM_FLOAT -> 4; PCM_24 -> 3; PCM_32 -> 4; else -> 0 }
    }
}

/** Lines a subtitle up with the speech heard in the video ([SpeechTimeline]). */
object SpeechAligner {
    /**
     * 1.0 and the PAL speed-up mix-ups (25 against 23.976 or 24 fps, about 4%). The 0.1% of 24 against 23.976 is left
     * out: a few minutes of sound can't tell it apart, and a wrong guess would drift by seconds an hour later.
     */
    private val FACTORS = listOf(1.0, 25.0 / 23.976, 23.976 / 25.0, 25.0 / 24.0, 24.0 / 25.0)
    const val RANGE_MS = 60_000L
    /** At least this much heard sound, and this many subtitle lines inside it, before an answer is trusted. */
    const val MIN_HEARD_MS = 90_000L
    const val MIN_LINES = 15
    /** Answers that place the heard part's lines within this of each other are one answer. */
    private const val SAME_MS = 2_000L

    /** Why the last [align] answered as it did (preview diagnostics). */
    @Volatile var lastDetail = ""
    /**
     * The answer of the last [align] that fell short of the bar but still stood out a little (strength ≥ 2, margin ≥ 0.15),
     * else null. The same answer several tries running is trusted (noisy stereo mixes rarely clear the bar alone).
     */
    @Volatile var lastCandidate: Result? = null
    /** The leading answer of the last [align], accepted or not: an answer is only taken when the next try agrees. */
    @Volatile var lastTop: Result? = null

    data class Result(val offsetMs: Long, val factor: Double, val strength: Double, val lines: Int)

    /**
     * The shift (and speed) that puts the subtitle's lines where people speak: every shift within ±30 s (in 50 ms steps) and
     * each frame-rate ratio is scored over the heard parts: time a line is shown during speech, less what chance alone
     * would give (the share of all heard time that is speech), so a noisy mix that hears speech in music still works.
     * Null when too little was heard or no answer clearly stands out.
     */
    fun align(lines: List<SubtitleAligner.Line>, heard: SpeechTimeline.Snapshot): Result? {
        lastCandidate = null; lastTop = null
        val bin = SpeechTimeline.BIN_MS
        val n = heard.bins
        val heardCount = heard.heard.cardinality()
        if (heardCount * bin < MIN_HEARD_MS) { lastDetail = "too little heard: ${heardCount * bin / 1000} s"; return null }
        val prefixHeard = IntArray(n + 1); val prefixSpeech = IntArray(n + 1)
        for (i in 0 until n) {
            prefixHeard[i + 1] = prefixHeard[i] + if (heard.heard[i]) 1 else 0
            prefixSpeech[i + 1] = prefixSpeech[i] + if (heard.heard[i] && heard.speech[i]) 1 else 0
        }
        val chance = prefixSpeech[n].toDouble() / prefixHeard[n].coerceAtLeast(1)
        val firstHeard = heard.heard.nextSetBit(0).toLong() * bin
        val lastHeard = (heard.heard.previousSetBit(n - 1) + 1).toLong() * bin
        val middle = (firstHeard + lastHeard) / 2.0
        val sorted = lines.filter { it.endMs > it.startMs }.sortedBy { it.startMs }
        data class Try(val factor: Double, val offset: Long, val score: Double, val lines: Int)
        val tries = ArrayList<Try>()
        for (factor in FACTORS) {
            // Shifts are tried around where the heard part's middle line lands at this speed, so 25 fps subtitles
            // an hour in are still within reach.
            val centre = Math.round((middle - middle * factor) / bin) * bin
            val near = sorted.filter { it.endMs * factor + centre + RANGE_MS >= firstHeard && it.startMs * factor + centre - RANGE_MS <= lastHeard }
            var offset = centre - RANGE_MS
            while (offset <= centre + RANGE_MS) {
                var both = 0; var shown = 0; var counted = 0
                for (line in near) {
                    val from = ((line.startMs * factor + offset) / bin).toInt().coerceIn(0, n)
                    val to = Math.ceil((line.endMs * factor + offset) / bin).toInt().coerceIn(0, n)
                    if (to <= from) continue
                    val h = prefixHeard[to] - prefixHeard[from]
                    if (h * 2 < to - from) continue
                    shown += h; both += prefixSpeech[to] - prefixSpeech[from]; counted++
                }
                // Shown during speech counts for; the speech chance alone would find counts against.
                tries += Try(factor, offset, both - chance * shown, counted)
                offset += bin
            }
        }
        // Another speed only once 3 minutes are heard and it beats the best normal-speed answer by half again: with
        // little speech one of the many sped-up shifts can win by luck, and a wrong speed drifts further every minute.
        val plainBest = tries.filter { it.factor == 1.0 }.maxByOrNull { it.score }
        val anyBest = tries.maxByOrNull { it.score }
        if (anyBest != null && plainBest != null && anyBest.factor != 1.0 &&
            !(heardCount * bin >= 180_000L && anyBest.score >= 1.5 * plainBest.score)) tries.removeAll { it.factor != 1.0 }
        val top = tries.maxByOrNull { it.score } ?: run { lastDetail = "no tries (lines=${sorted.size})"; return null }
        val base = "heard=${heardCount * bin / 1000}s span=${firstHeard / 1000}-${lastHeard / 1000}s speechShare=${"%.2f".format(chance)} lines=${sorted.size} " +
            "top=${top.offset}ms x${"%.4f".format(top.factor)} score=${"%.1f".format(top.score)} topLines=${top.lines}"
        if (top.lines < MIN_LINES || top.score <= 0) { lastDetail = "$base -> rejected: lines<$MIN_LINES or score<=0"; return null }
        val scores = tries.map { it.score }
        val mean = scores.average()
        val spread = sqrt(scores.sumOf { (it - mean) * (it - mean) } / scores.size).coerceAtLeast(1e-9)
        // Rivals are answers that put the heard part's lines somewhere else: another speed with nearly the same shift
        // (24 vs 23.976 fps over a few minutes) is the same answer.
        // A few minutes can't tell speeds apart: another speed is the same answer when it puts the middle of the heard part
        // within 3 s of where this one does.
        fun sameAnswer(t: Try) = if (t.factor == top.factor) abs(t.offset - top.offset) <= SAME_MS
            else abs(middle * t.factor + t.offset - (middle * top.factor + top.offset)) <= 5_000L
        // Of the same answer, normal speed wins unless another speed is clearly better: a 0.1% speed taken from a few
        // minutes would drift by seconds an hour later.
        val plain = tries.filter { it.factor == 1.0 && sameAnswer(it) }.maxByOrNull { it.score }
        val best = if (plain != null && top.score - plain.score <= 0.25 * (top.score - mean)) plain else top
        val runnerUp = tries.filterNot(::sameAnswer).maxOfOrNull { it.score } ?: mean
        val strength = (top.score - mean) / spread
        val margin = (top.score - runnerUp) / (top.score - mean)
        // The answer must stand clear of the typical shift and well clear of any answer that puts the lines elsewhere.
        val rival = tries.filterNot(::sameAnswer).maxByOrNull { it.score }
        val top5 = tries.filter { it.factor == 1.0 }.sortedByDescending { it.score }.fold(ArrayList<Try>()) { acc, t -> if (acc.size < 5 && acc.none { abs(it.offset - t.offset) < 1000 }) acc += t; acc }
            .joinToString { "${it.offset}ms:${"%.1f".format(it.score)}" }
        val ok = strength >= 4.0 && margin >= 0.15 || strength >= 2.5 && margin >= 0.25
        lastTop = Result(best.offset, best.factor, strength, best.lines)
        lastDetail = "$base mean=${"%.1f".format(mean)} spread=${"%.1f".format(spread)} strength=${"%.2f".format(strength)} margin=${"%.2f".format(margin)} " +
            "rival=${rival?.let { "${it.offset}ms x${"%.4f".format(it.factor)} ${"%.1f".format(it.score)}" }} best=${best.offset}ms top1x=[$top5] -> ${if (ok) "ACCEPT" else "reject"}"
        if (!ok) {
            lastCandidate = if (strength >= 2.0 && margin >= 0.15) Result(best.offset, best.factor, strength, best.lines) else null
            return null
        }
        return Result(best.offset, best.factor, strength, best.lines)
    }
}
