package dev.pov.tv

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerStreamInfoTest {
    @Test fun `video facts read like the screen shows them`() {
        val dv = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs("dvh1.08.06").setWidth(3840).setHeight(1600)
            .setFrameRate(24f).setColorInfo(ColorInfo.Builder().setColorTransfer(C.COLOR_TRANSFER_ST2084).build()).build()
        assertEquals("HEVC", PlayerStreamInfo.videoCodec(dv.sampleMimeType, dv.codecs))
        assertEquals("Profile 8 · HDR10 base", PlayerStreamInfo.dolbyVision(dv))
        assertEquals("24.000 fps", PlayerStreamInfo.frameRate(dv.frameRate))
        assertEquals("3840 × 1600 (4K)", PlayerStreamInfo.resolution(3840, 1600))
        assertEquals("Profile 5", PlayerStreamInfo.dolbyVision(Format.Builder().setCodecs("dvhe.05.06").build()))
        assertNull(PlayerStreamInfo.dolbyVision(Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs("hvc1.2.4.L153").build()))
        assertEquals("VC-1", PlayerStreamInfo.videoCodec(MimeTypes.VIDEO_VC1, null))
    }

    @Test fun `bitrate falls back to the file average`() {
        assertEquals("19.6 Mbps", PlayerStreamInfo.bitrate(19_600_000, null, C.TIME_UNSET))
        // 22.9 GB over 2 h 36 min ≈ 21 Mbps.
        assertEquals("21.0 Mbps (file)", PlayerStreamInfo.bitrate(Format.NO_VALUE, 24_570_000_000, 9_360_000))
        assertNull(PlayerStreamInfo.bitrate(Format.NO_VALUE, null, C.TIME_UNSET))
    }

    @Test fun `audio and subtitle facts`() {
        assertEquals("E-AC-3", PlayerStreamInfo.audioCodec(MimeTypes.AUDIO_E_AC3, null))
        assertEquals("TrueHD", PlayerStreamInfo.audioCodec(MimeTypes.AUDIO_TRUEHD, null))
        assertEquals("5.1", PlayerStreamInfo.channels(6))
        assertEquals("Stereo", PlayerStreamInfo.channels(2))
        assertEquals("48 kHz", PlayerStreamInfo.sampleRate(48_000))
        assertEquals("44.1 kHz", PlayerStreamInfo.sampleRate(44_100))
        assertNull(PlayerStreamInfo.language("und"))
        assertEquals("PGS", PlayerStreamInfo.subtitleCodec(MimeTypes.APPLICATION_MEDIA3_CUES, MimeTypes.APPLICATION_PGS))
        assertEquals("22.9 GB", PlayerStreamInfo.size(24_589_000_000))
    }

    @Test fun `tiles lead with the headline and the file tile keeps only the file's name`() {
        val info = PlayerStreamInfo(fileName = "Show.S01E01.1080p.mkv · Some add-on 1080p · WEB-DL", sizeBytes = 1_500_000_000)
        assertEquals("Show.S01E01.1080p.mkv", info.cleanName)
        assertEquals("Show.S01E01.1080p.mkv", info.fileTile()?.details)
        assertNull(info.videoTile()); assertNull(info.audioTile())
        assertEquals(PlayerStreamInfo.Tile("Off", ""), info.subtitleTile("Off", "Added", "In file"))
        assertNull(PlayerStreamInfo().fileTile())
    }

    @Test fun `the file name is found wherever the add-on put it, and left out when there is none`() {
        assertEquals("Movie.2025.2160p.WEB-DL.mkv", PlayerStreamInfo(fileName = "4K · WEB-DL\nMovie.2025.2160p.WEB-DL.mkv · 10 GB").cleanName)
        assertEquals("Movie.2025.2160p.WEB-DL.DDP5.1", PlayerStreamInfo(fileName = "WEB-DL · Movie.2025.2160p.WEB-DL.DDP5.1").cleanName)
        assertEquals("", PlayerStreamInfo(fileName = "WEB-DL · English / 4kHDHub.com").cleanName)
    }

    @Test fun `source names read properly`() {
        assertEquals("Usenet · Newshosting · AltHUB", PlayerStreamInfo.sourceLabel(listOf("usenet", "newshosting,althub")))
        assertEquals("Torrentio · Real-Debrid", PlayerStreamInfo.sourceLabel(listOf("Torrentio", "Real-Debrid", "torrentio")))
        assertEquals("PlavioHD", PlayerStreamInfo.sourceLabel(listOf("PlavioHD")))
    }

    @Test fun `decoder names read as vendor and codec`() {
        assertEquals("Amlogic · HEVC", PlayerStreamInfo.decoderLabel("c2.amlogic.hevc.decoder"))
        assertEquals("Android · AAC", PlayerStreamInfo.decoderLabel("c2.android.aac.decoder"))
        assertEquals("Amlogic · VC-1", PlayerStreamInfo.decoderLabel("c2.amlogic.vc1.decoder.sw"))
        assertEquals("FFmpeg", PlayerStreamInfo.decoderLabel("FfmpegVideoRenderer"))
        assertEquals("mystery", PlayerStreamInfo.decoderLabel("mystery"))
    }

    @Test fun `software decoders are told apart from hardware ones`() {
        assertTrue(PlayerStreamInfo.software("c2.android.aac.decoder"))
        assertTrue(PlayerStreamInfo.software("OMX.google.h264.decoder"))
        assertTrue(PlayerStreamInfo.software("c2.amlogic.vc1.decoder.sw"))
        assertTrue(PlayerStreamInfo.software("FfmpegAudioRenderer"))
        assertFalse(PlayerStreamInfo.software("c2.amlogic.hevc.decoder"))
        assertFalse(PlayerStreamInfo.software("OMX.amlogic.avc.decoder.awesome2"))
    }
}
