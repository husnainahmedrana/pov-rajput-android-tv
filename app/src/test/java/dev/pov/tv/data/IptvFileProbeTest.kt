package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IptvFileProbeTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun ascii(text: String) = text.toByteArray(Charsets.ISO_8859_1)
    private fun int32(value: Long) = bytes(((value shr 24) and 0xFF).toInt(), ((value shr 16) and 0xFF).toInt(), ((value shr 8) and 0xFF).toInt(), (value and 0xFF).toInt())

    /** EBML header, a Segment of unknown size, an Info element, then Tracks → TrackEntry → Video 1920×1080. */
    private val mkv = bytes(0x1A, 0x45, 0xDF, 0xA3, 0x84, 0x42, 0x86, 0x81, 0x01) +
        bytes(0x18, 0x53, 0x80, 0x67, 0x01, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF) +
        bytes(0x15, 0x49, 0xA9, 0x66, 0x82, 0x00, 0x00) +
        bytes(0x16, 0x54, 0xAE, 0x6B, 0x8F, 0xAE, 0x8D, 0xD7, 0x81, 0x01, 0xE0, 0x88, 0xB0, 0x82, 0x07, 0x80, 0xBA, 0x82, 0x04, 0x38)

    private fun tkhd(width: Int, height: Int): ByteArray {
        val content = ByteArray(84)
        int32(width.toLong() shl 16).copyInto(content, 76); int32(height.toLong() shl 16).copyInto(content, 80)
        return int32(92) + ascii("tkhd") + content
    }
    private fun moov(width: Int, height: Int): ByteArray {
        val trak = int32(100) + ascii("trak") + tkhd(width, height)
        return int32(108) + ascii("moov") + trak
    }
    private val ftyp = int32(16) + ascii("ftypisom") + bytes(0, 0, 2, 0)

    @Test fun `an mkv's picture size comes from its track list`() {
        assertEquals(1920 to 1080, IptvFileProbe.mkvSize(mkv))
        assertNull(IptvFileProbe.mkvSize(ftyp))
    }

    @Test fun `an mp4 saved for streaming has its picture size up front`() {
        val found = IptvFileProbe.mp4(ftyp + moov(1280, 720))
        assertEquals(1280 to 720, (found as IptvFileProbe.Mp4.Found).size)
    }

    @Test fun `an mp4 with its description at the end is read from there, and the size comes from the server`() {
        val head = ftyp + int32(1000) + ascii("mdat") + ByteArray(100)
        val after = IptvFileProbe.mp4(head)
        assertEquals(1016L, (after as IptvFileProbe.Mp4.After).offset)
        val asked = mutableListOf<Long>()
        val probe = IptvFileProbe.probe(IptvLink("http://iptv.example/movie/u/p/1.mp4")) { from, _, _ ->
            asked += from
            if (from == 0L) IptvFileProbe.Part(head, 2_500_000_000L) else IptvFileProbe.Part(moov(3840, 2160), 2_500_000_000L)
        }
        assertEquals(listOf(0L, 1016L), asked)
        assertEquals(IptvProbe(2160, 2_500_000_000L), probe)
    }

    @Test fun `a file that says nothing still gives its size, and nothing at all gives nothing`() {
        val unknown = ByteArray(64)
        assertEquals(IptvProbe(null, 1_000_000_000L), IptvFileProbe.probe(IptvLink("http://iptv.example/a.ts")) { _, _, _ -> IptvFileProbe.Part(unknown, 1_000_000_000L) })
        assertNull(IptvFileProbe.probe(IptvLink("http://iptv.example/a.ts")) { _, _, _ -> IptvFileProbe.Part(unknown, null) })
        assertNull(IptvFileProbe.probe(IptvLink("http://iptv.example/a.ts")) { _, _, _ -> null })
    }
}
