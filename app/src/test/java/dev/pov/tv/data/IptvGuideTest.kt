package dev.pov.tv.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IptvGuideTest {
    @get:Rule val folder = TemporaryFolder()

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

    @Test fun `a card left on screen moves to the next programme when the current one ends`() {
        val now = 10_000_000L
        val current = IptvProgramme("Current", now - 10_000, now + 50_000)
        val next = IptvProgramme("Next", now + 50_000, now + 110_000)
        val list = listOf(current, next)
        assertEquals(current, IptvGuide.onNow(list, now))
        // The first refresh lands before the end (the 30 s cap), so progress has moved but the title has not.
        assertEquals(30_000L, IptvGuide.nextRefresh(list, now))
        assertTrue(IptvGuide.progress(current, now + 30_000) > IptvGuide.progress(current, now))
        assertEquals(current, IptvGuide.onNow(list, now + 30_000))
        // From there the refresh is set for the end itself, and at the boundary the next programme is on.
        assertEquals(20_000L, IptvGuide.nextRefresh(list, now + 30_000))
        assertEquals(next, IptvGuide.onNow(list, now + 50_000))
        assertEquals(next, IptvGuide.onNow(list, now + 30_000 + IptvGuide.nextRefresh(list, now + 30_000)))
    }

    @Test fun `refresh waits for the next start across a gap and stays capped with nothing ahead`() {
        val now = 10_000_000L
        val later = IptvProgramme("Later", now + 10_000, now + 70_000)
        assertNull(IptvGuide.onNow(listOf(later), now))
        assertEquals(10_000L, IptvGuide.nextRefresh(listOf(later), now))
        assertEquals(later, IptvGuide.onNow(listOf(later), now + 10_000))
        val ended = IptvProgramme("Ended", now - 70_000, now - 10_000)
        assertNull(IptvGuide.onNow(listOf(ended), now))
        assertEquals(30_000L, IptvGuide.nextRefresh(listOf(ended), now))
        assertEquals(30_000L, IptvGuide.nextRefresh(emptyList(), now))
        // A programme ending sooner than the cap is refreshed at its end, never long after it.
        val ending = IptvProgramme("Ending", now - 55_000, now + 5_000)
        val after = IptvProgramme("After", now + 5_000, now + 65_000)
        assertEquals(5_000L, IptvGuide.nextRefresh(listOf(ending, after), now))
        assertEquals(after, IptvGuide.onNow(listOf(ending, after), now + IptvGuide.nextRefresh(listOf(ending, after), now)))
        // Progress: a sliver at the start, full at the end, never frozen between refreshes.
        assertEquals(0.02f, IptvGuide.progress(ending, ending.start), 0.001f)
        assertEquals(1f, IptvGuide.progress(ending, ending.stop), 0.001f)
        assertTrue(IptvGuide.progress(ending, ending.start + 30_000) > IptvGuide.progress(ending, ending.start))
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

    @Test fun `a guide holding one future programme is kept for the next opening`() {
        val now = 10_000_000L
        val future = listOf(IptvProgramme("later", now + 60_000, now + 3_600_000))
        // Reopened about 18 seconds after the first opening: no programme has expired, so it is reused.
        assertTrue(IptvGuide.fresh(future, now - 18_000, now))
        // Once that programme is the one on now, its next is looked for again.
        assertFalse(IptvGuide.fresh(future, now - 18_000, now + 60_000))
        // And a future-only guide still grows old.
        assertFalse(IptvGuide.fresh(future, now - 2 * 60 * 60 * 1000L, now))
    }

    @Test fun `four channels asking at once download the playlist guide once`() {
        // The first Live TV page builds one card per channel and each card asks for that channel's guide on a
        // shared pool, so four cards ask at the same instant. The guide opener holds its download open until
        // released, so a second download starting is visible as a second count while the first is held.
        val guideDownloads = AtomicInteger(0)
        val guideStarted = CountDownLatch(1)
        val releaseGuide = CountDownLatch(1)
        val format = SimpleDateFormat("yyyyMMddHHmmss +0000", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val from = System.currentTimeMillis() - 60_000
        val programmes = (1..4).joinToString("") { n ->
            """<programme start="${format.format(Date(from))}" stop="${format.format(Date(from + 3_600_000))}" channel="ch$n"><title>Show $n</title></programme>"""
        }
        val xmltv = """<?xml version="1.0" encoding="UTF-8"?><tv>$programmes</tv>"""
        val playlist = """
            #EXTM3U
            #EXTINF:-1 tvg-id="ch1" group-title="News",Channel 1
            https://a.example/1.m3u8
            #EXTINF:-1 tvg-id="ch2" group-title="News",Channel 2
            https://a.example/2.m3u8
            #EXTINF:-1 tvg-id="ch3" group-title="News",Channel 3
            https://a.example/3.m3u8
            #EXTINF:-1 tvg-id="ch4" group-title="News",Channel 4
            https://a.example/4.m3u8
        """.trimIndent()
        val account = IptvAccount("acc1", "My TV", IptvAccount.M3U, "https://lists.example/channels.m3u8",
            guide = "https://guide.example/xmltv.xml")
        val iptv = Iptv({ listOf(account) }, folder.root, open = { url, _ ->
            if (url == account.guide) {
                guideDownloads.incrementAndGet()
                guideStarted.countDown()
                check(releaseGuide.await(30, TimeUnit.SECONDS)) { "guide download was never released" }
                xmltv.byteInputStream()
            } else playlist.byteInputStream()
        })
        // The channel list is already loaded when the cards are built; only the guide downloads race.
        val channels = iptv.channels(account)
        assertEquals(4, channels.size)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val asked = channels.map { pool.submit(Callable { iptv.guide(account.id, it.id) }) }
            assertTrue(guideStarted.await(30, TimeUnit.SECONDS))
            // Give the other three every chance to start a download of their own before letting go.
            val deadline = System.currentTimeMillis() + 750
            while (System.currentTimeMillis() < deadline && guideDownloads.get() < 4) Thread.sleep(10)
            releaseGuide.countDown()
            val lists = asked.map { it.get(30, TimeUnit.SECONDS) }
            assertEquals(1, guideDownloads.get())
            assertEquals(listOf("Show 1", "Show 2", "Show 3", "Show 4"), lists.map { it.single().title })
        } finally {
            releaseGuide.countDown()
            pool.shutdownNow()
        }
    }
}
