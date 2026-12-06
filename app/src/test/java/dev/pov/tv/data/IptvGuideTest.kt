package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IptvGuideTest {
    private fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    @Test fun `xtream short guide decodes titles and reads epoch seconds`() {
        val json = JSONObject("""{"epg_listings":[
            {"title":"${b64("Bigg Boss 24/7")}","start_timestamp":"1765020000","stop_timestamp":"1765023600"},
            {"title":"Plain Title","start_timestamp":"1765023600","stop_timestamp":"1765027200"},
            {"title":"${b64("Broken")}","start_timestamp":"","stop_timestamp":"1765027200"}]}""")
        val list = IptvGuide.shortEpg(json)
        assertEquals(listOf("Bigg Boss 24/7", "Plain Title"), list.map { it.title })
        assertEquals(1765020000_000L, list[0].start); assertEquals(1765023600_000L, list[0].stop)
        assertEquals(emptyList<IptvProgramme>(), IptvGuide.shortEpg(JSONObject("{}")))
    }

    @Test fun `xmltv times keep their offset, none means UTC`() {
        assertEquals(1765027800_000L, IptvGuide.time("20251206183000 +0500"))
        assertEquals(1765045800_000L, IptvGuide.time("20251206183000"))
        assertNull(IptvGuide.time("2025")); assertNull(IptvGuide.time(null))
    }

    private val xmltv = """<?xml version="1.0" encoding="UTF-8"?>
        <tv>
          <channel id="geo.pk"><display-name>Geo</display-name></channel>
          <programme start="20251206180000 +0000" stop="20251206190000 +0000" channel="geo.pk"><title lang="en">Khabarnaak &amp; More</title><desc>x</desc></programme>
          <programme start="20251206190000 +0000" stop="20251206200000 +0000" channel="geo.pk"><title>Late News</title></programme>
          <programme start="20251206180000 +0000" stop="20251206190000 +0000" channel="other"><title>Skipped</title></programme>
        </tv>"""

    @Test fun `xmltv keeps only wanted channels, plain or gzipped`() {
        val plain = ArrayList<Pair<String, IptvProgramme>>()
        IptvGuide.readXmltv(xmltv.byteInputStream(), setOf("geo.pk")) { id, programme -> plain += id to programme }
        assertEquals(listOf("Khabarnaak & More", "Late News"), plain.map { it.second.title })
        assertTrue(plain.all { it.first == "geo.pk" })
        val zipped = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(xmltv.toByteArray()) } }.toByteArray()
        val fromZip = ArrayList<IptvProgramme>()
        IptvGuide.readXmltv(zipped.inputStream(), setOf("geo.pk")) { _, programme -> fromZip += programme }
        assertEquals(plain.map { it.second }, fromZip)
    }

    @Test fun `playlists name their guide and keep each channel's guide id`() {
        var guide = ""
        val channels = M3u.parse("""
            #EXTM3U x-tvg-url="https://guide.example/epg.xml.gz,https://other.example/x.xml"
            #EXTINF:-1 tvg-id="geo.pk" group-title="News",Geo News
            https://a.example/geo.m3u8
        """.trimIndent().lineSequence(), guide = { guide = it })
        assertEquals("https://guide.example/epg.xml.gz", guide)
        assertEquals("geo.pk", channels.single().epg)
    }

    @Test fun `a kept guide is asked again once it runs out or grows old`() {
        val now = 10_000_000L
        val two = listOf(IptvProgramme("a", now - 1000, now + 1000), IptvProgramme("b", now + 1000, now + 5000))
        assertTrue(IptvGuide.fresh(two, now - 60_000, now))
        assertFalse(IptvGuide.fresh(two, now - 2 * 60 * 60 * 1000L, now))
        assertFalse(IptvGuide.fresh(two.take(1), now - 60_000, now))
        assertTrue(IptvGuide.fresh(emptyList(), now - 60_000, now))
        assertFalse(IptvGuide.fresh(emptyList(), now - 40 * 60 * 1000L, now))
    }
}
