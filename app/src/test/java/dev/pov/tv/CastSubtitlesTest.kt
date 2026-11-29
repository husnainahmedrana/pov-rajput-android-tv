package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CastSubtitlesTest {
    @Test fun `subrip becomes webvtt with dotted, padded times`() {
        val srt = "1\r\n0:00:01,5 --> 00:00:03,250\r\nHello {\\i1}there{\\i0}\r\n\r\n2\r\n00:01:00,000 --> 00:01:02,000\r\nBye\r\n"
        val vtt = CastSubtitles.toVtt(srt)!!
        assertTrue(vtt.startsWith("WEBVTT\n\n"))
        assertTrue(vtt, "00:00:01.500 --> 00:00:03.250" in vtt)
        assertTrue(vtt, "Hello <i>there</i>" in vtt)
        assertTrue(vtt, "00:01:00.000 --> 00:01:02.000" in vtt)
    }

    @Test fun `webvtt passes through and other formats are refused`() {
        assertEquals("WEBVTT\n\n00:00.000 --> 00:01.000\nHi\n", CastSubtitles.toVtt("WEBVTT\n\n00:00.000 --> 00:01.000\nHi"))
        assertNull(CastSubtitles.toVtt("[Script Info]\nTitle: x\n"))
        assertNull(CastSubtitles.toVtt("<html>Not found</html>"))
    }

    @Test fun `utf-8 with a byte order mark and windows-1252 both decode`() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "Café".toByteArray(Charsets.UTF_8)
        assertEquals("Café", CastSubtitles.decode(bom))
        assertEquals("Café", CastSubtitles.decode("Café".toByteArray(charset("windows-1252"))))
    }
}
