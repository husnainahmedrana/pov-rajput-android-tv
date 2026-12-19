package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class SpeechSyncTest {
    /** 60 lines over five minutes, 1.5–4 s each, with gaps between them. */
    private fun lines(seed: Long = 1): List<SubtitleAligner.Line> {
        val random = Random(seed); var at = 5_000L
        return List(60) { at += 1_000 + random.nextInt(3_000); val line = SubtitleAligner.Line(at, at + 1_500 + random.nextInt(2_500)); at = line.endMs; line }
    }

    /** What the detector would hear: speech where [spoken] lines are, with some misses and some music taken for speech. */
    private fun heard(spoken: List<SubtitleAligner.Line>, fromMs: Long, toMs: Long, seed: Long = 2): SpeechTimeline {
        val timeline = SpeechTimeline(); val random = Random(seed)
        var at = fromMs
        while (at < toMs) {
            val talking = spoken.any { at >= it.startMs && at < it.endMs }
            timeline.add(at, if (talking) random.nextDouble() < 0.7 else random.nextDouble() < 0.08)
            at += 10
        }
        return timeline
    }

    @Test fun findsTheShiftOfSubtitlesShownTooLate() {
        val spoken = lines()
        val late = spoken.map { it.copy(startMs = it.startMs + 2_400, endMs = it.endMs + 2_400) }
        val result = SpeechAligner.align(late, heard(spoken, 0, 300_000).snapshot())
        assertNotNull(result)
        assertEquals(1.0, result!!.factor, 0.0)
        assertTrue("offset ${result.offsetMs}", abs(result.offsetMs + 2_400) <= 100)
    }

    @Test fun findsAPalSpeedUpFromAFewMinutesInTheMiddle() {
        // Subtitles timed for 25 fps on a 23.976 fps video, heard from minute 2 to minute 5 only.
        val spoken = lines(3)
        val fast = spoken.map { it.copy(startMs = (it.startMs * 23.976 / 25).toLong(), endMs = (it.endMs * 23.976 / 25).toLong()) }
        val result = SpeechAligner.align(fast, heard(spoken, 60_000, 300_000).snapshot())
        assertNotNull(result)
        assertEquals(25.0 / 23.976, result!!.factor, 1e-9)
        // Placed right where it was heard: a line at 3 minutes lands within 0.2 s of its speech.
        val line = fast[30]; val target = spoken[30]
        assertTrue(abs(line.startMs * result.factor + result.offsetMs - target.startMs) <= 200)
    }

    @Test fun answersNothingForSpeechThatDoesNotMatch() {
        // Another film's subtitle (other lines) against this speech.
        assertNull(SpeechAligner.align(lines(9), heard(lines(1), 0, 300_000).snapshot()))
    }

    @Test fun waitsForEnoughSound() {
        val spoken = lines()
        assertNull(SpeechAligner.align(spoken, heard(spoken, 0, 60_000).snapshot()))
    }

    /** 16 kHz mono: syllables (a 1 kHz tone rising and falling 4 times a second) between [talkFromMs] and [talkToMs], quiet hiss around them. */
    private fun detect(seconds: Int, talkFromMs: Long, talkToMs: Long, hum: Boolean = false): SpeechTimeline {
        val timeline = SpeechTimeline(); val detector = SpeechDetector(16_000, timeline::add); val random = Random(4)
        val samples = FloatArray(seconds * 16_000) { i ->
            val t = i / 16_000.0; val ms = (t * 1000).toLong()
            val hiss = (random.nextFloat() - 0.5f) * 0.002f
            val voice = if (ms in talkFromMs until talkToMs) 0.3 * sin(2 * PI * 1_000 * t) * maxOf(0.0, sin(2 * PI * 4 * t)) else 0.0
            val low = if (hum) 0.5 * sin(2 * PI * 60 * t) else 0.0
            (hiss + voice + low).toFloat()
        }
        var at = 0
        while (at < samples.size) { val count = minOf(1_600, samples.size - at); detector.feed(samples.copyOfRange(at, at + count), count, at * 1_000_000L / 16_000); at += count }
        return timeline
    }

    private fun speechShare(timeline: SpeechTimeline, fromMs: Long, toMs: Long): Double {
        val snap = timeline.snapshot()
        val bins = (fromMs / 50).toInt() until (toMs / 50).toInt()
        return bins.count { snap.speech[it] }.toDouble() / bins.count()
    }

    @Test fun detectorHearsSyllablesAndNotQuietOrHum() {
        val talk = detect(12, 4_000, 8_000)
        assertTrue(speechShare(talk, 4_500, 7_500) > 0.6)
        assertTrue(speechShare(talk, 9_000, 12_000) < 0.1)
        // A loud 60 Hz hum alone is no speech.
        assertTrue(speechShare(detect(12, 0, 0, hum = true), 2_000, 12_000) < 0.1)
    }

    @Test fun listenerHearsTheCentreChannelOfSurroundAndTakesEachBufferOnce() {
        val listener = SpeechListener().apply { enabled = true; configure(SpeechListener.PCM_16, 6, 16_000) }
        // 2 s of 5.1 PCM: syllables in the centre channel only.
        val frames = 32_000
        val buffer = ByteBuffer.allocate(frames * 6 * 2).order(ByteOrder.nativeOrder())
        for (i in 0 until frames) {
            val t = i / 16_000.0
            val voice = (0.3 * sin(2 * PI * 1_000 * t) * maxOf(0.0, sin(2 * PI * 4 * t)) * 32767).toInt().toShort()
            for (channel in 0 until 6) buffer.putShort(if (channel == 2) voice else 0)
        }
        buffer.flip()
        listener.setOutputStreamOffsetUs(1_000_000_000_000L)
        listener.feed(buffer, 1_000_000_000_000L + 10_000_000L)
        listener.feed(buffer, 1_000_000_000_000L + 10_000_000L)   // handed again, not yet all taken
        assertTrue(speechShare(listener.timeline, 10_300, 11_800) > 0.6)
        assertEquals(2, listener.timeline.heardSeconds())
    }
}
