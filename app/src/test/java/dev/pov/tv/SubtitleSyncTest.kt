package dev.pov.tv

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleSyncTest {
    @After fun reset() = SubtitleSync.reset()

    /** A renderer that only records the positions it is fed. */
    private class RecordingRenderer : androidx.media3.exoplayer.Renderer {
        val positions = mutableListOf<Long>()
        override fun getName() = "recording"
        override fun getTrackType() = androidx.media3.common.C.TRACK_TYPE_TEXT
        override fun getCapabilities() = object : androidx.media3.exoplayer.RendererCapabilities {
            override fun getName() = "recording"
            override fun getTrackType() = androidx.media3.common.C.TRACK_TYPE_TEXT
            override fun supportsFormat(format: androidx.media3.common.Format) = 0
            override fun supportsMixedMimeTypeAdaptation() = 0
        }
        override fun init(index: Int, playerId: androidx.media3.exoplayer.analytics.PlayerId, clock: androidx.media3.common.util.Clock) {}
        override fun getMediaClock(): androidx.media3.exoplayer.MediaClock? = null
        override fun getState() = androidx.media3.exoplayer.Renderer.STATE_STARTED
        override fun enable(configuration: androidx.media3.exoplayer.RendererConfiguration, formats: Array<androidx.media3.common.Format>,
            stream: androidx.media3.exoplayer.source.SampleStream, positionUs: Long, joining: Boolean,
            mayRenderStartOfStream: Boolean, startPositionUs: Long, offsetUs: Long,
            mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId) {}
        override fun start() {}
        override fun replaceStream(formats: Array<androidx.media3.common.Format>, stream: androidx.media3.exoplayer.source.SampleStream,
            startPositionUs: Long, offsetUs: Long, mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId) {}
        override fun getStream(): androidx.media3.exoplayer.source.SampleStream? = null
        override fun hasReadStreamToEnd() = false
        override fun getReadingPositionUs() = 0L
        override fun setCurrentStreamFinal() {}
        override fun isCurrentStreamFinal() = false
        override fun maybeThrowStreamError() {}
        override fun resetPosition(positionUs: Long, sampleStreamIsResetToKeyFrame: Boolean) {}
        override fun setTimeline(timeline: androidx.media3.common.Timeline) {}
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) { positions += positionUs }
        override fun isReady() = true
        override fun isEnded() = false
        override fun stop() {}
        override fun disable() {}
        override fun reset() {}
        override fun handleMessage(messageType: Int, payload: Any?) {}
    }

    @Test fun `mapped positions divide by the factor and subtract the offset`() {
        assertEquals(46_000_000L, SubtitleSync.mappedPositionUs(46_000_000L, 0L, 1.0))
        assertEquals(44_115_839L, SubtitleSync.mappedPositionUs(46_000_000L, 0L, 25.0 / 23.976))
        assertEquals(44_000_000L, SubtitleSync.mappedPositionUs(46_000_000L, 2_000L, 1.0))
        assertEquals(47_000_000L, SubtitleSync.mappedPositionUs(46_000_000L, -1_000L, 1.0))
    }

    @Test fun `a changed correction first renders at the old position so the covering cue is output`() {
        val fake = RecordingRenderer()
        val renderer = SubtitleSyncRenderer(fake)
        val factor = 25.0 / 23.976
        renderer.render(46_000_000L, 0L)
        assertEquals(listOf(46_000_000L), fake.positions)
        // Auto sync applies the frame-rate correction (the reported bug: the cue at 00:46 vanished).
        SubtitleSync.applyAuto(0L, factor)
        renderer.render(46_000_000L, 0L)
        // Priming render at the old (unshifted) position, then the corrected position.
        assertEquals(listOf(46_000_000L, 46_000_000L, 44_115_839L), fake.positions)
        // No change: a single render at the corrected position.
        renderer.render(47_000_000L, 0L)
        assertEquals(listOf(46_000_000L, 46_000_000L, 44_115_839L, 45_074_879L), fake.positions)
        // A later manual step primes at the previously applied correction.
        SubtitleSync.adjust(1_000L)
        renderer.render(47_000_000L, 0L)
        assertEquals(45_074_879L, fake.positions[fake.positions.size - 2])
        assertEquals(44_115_839L, fake.positions.last())
    }

    @Test fun `steps add up, stay within limits and label both directions`() {
        assertEquals("0.0 s", SubtitleSync.label())
        SubtitleSync.adjust(1000); SubtitleSync.adjust(100)
        assertEquals(1100L, SubtitleSync.offsetMs); assertEquals("+1.1 s", SubtitleSync.label())
        SubtitleSync.adjust(-2500)
        assertEquals("−1.4 s", SubtitleSync.label())
        repeat(400) { SubtitleSync.adjust(-1000) }
        assertEquals(-SubtitleSync.LIMIT_MS, SubtitleSync.offsetMs)
        SubtitleSync.reset()
        assertEquals(0L, SubtitleSync.offsetMs)
    }

    @Test fun `an added subtitle correction does not carry over to the embedded track`() {
        // The added subtitle is chosen and auto sync runs for it.
        assertTrue(SubtitleSync.autoTrackChanged("added-en"))
        assertEquals(0L, SubtitleSync.offsetMs); assertEquals(1.0, SubtitleSync.factor, 0.0)
        assertTrue(SubtitleSync.autoResult("added-en", 250L, 1.042709))
        assertEquals(250L, SubtitleSync.offsetMs); assertEquals(1.042709, SubtitleSync.factor, 0.0)
        // Back to the file's own embedded subtitle: its own timing, no correction left applied.
        assertFalse(SubtitleSync.autoTrackChanged(null))
        assertEquals(0L, SubtitleSync.offsetMs); assertEquals(1.0, SubtitleSync.factor, 0.0)
        // Returning to the added subtitle reapplies its stored answer without running sync again.
        assertFalse(SubtitleSync.autoTrackChanged("added-en"))
        assertEquals(250L, SubtitleSync.offsetMs); assertEquals(1.042709, SubtitleSync.factor, 0.0)
    }

    @Test fun `a late or stale auto answer never applies to the track now playing`() {
        assertTrue(SubtitleSync.autoTrackChanged("added-en"))
        // The viewer switches to the embedded track before the answer arrives.
        assertFalse(SubtitleSync.autoTrackChanged(null))
        assertFalse(SubtitleSync.autoResult("added-en", 250L, 1.042709))
        assertEquals(0L, SubtitleSync.offsetMs); assertEquals(1.0, SubtitleSync.factor, 0.0)
        // The stored answer still waits for that subtitle, and only for it.
        assertFalse(SubtitleSync.autoTrackChanged("added-en"))
        assertEquals(1.042709, SubtitleSync.factor, 0.0)
        assertTrue(SubtitleSync.autoTrackChanged("added-es"))
        assertEquals(0L, SubtitleSync.offsetMs); assertEquals(1.0, SubtitleSync.factor, 0.0)
        assertFalse(SubtitleSync.autoResult("added-en", 250L, 1.042709))
        assertEquals(1.0, SubtitleSync.factor, 0.0)
    }

    @Test fun `manual timing blocks automatic sync and reset allows it again`() {
        assertTrue(SubtitleSync.autoTrackChanged("added-en"))
        assertTrue(SubtitleSync.autoResult("added-en", 250L, 1.042709))
        SubtitleSync.adjust(1000L)
        assertEquals(1250L, SubtitleSync.offsetMs)
        assertFalse(SubtitleSync.autoTrackChanged(null))
        assertEquals(1250L, SubtitleSync.offsetMs); assertEquals(1.042709, SubtitleSync.factor, 0.0)
        assertFalse(SubtitleSync.autoResult("added-en", 0L, 1.0))
        SubtitleSync.reset()
        assertTrue(SubtitleSync.autoTrackChanged("added-en"))
        assertEquals(0L, SubtitleSync.offsetMs); assertEquals(1.0, SubtitleSync.factor, 0.0)
    }
}
