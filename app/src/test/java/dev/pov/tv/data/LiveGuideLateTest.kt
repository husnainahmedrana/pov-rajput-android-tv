package dev.pov.tv.data

import android.os.Bundle
import dev.pov.tv.InAppPlaybackSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

/**
 * Regression for the first-open live guide: a channel played before its (slow) guide answer landed opened in the
 * player with an empty guide, and the player never learned the guide when it arrived, so Now/Next stayed missing
 * until a zap away and back. The player now asks again ([Iptv.guideJson]) and shows the guide when it lands.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LiveGuideLateTest {
    @get:Rule val folder = TemporaryFolder()

    private val account = IptvAccount("acc1", "My TV", IptvAccount.XTREAM, "http://tv.example:8080", "me", "secret")

    private fun b64(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())

    /** An Xtream account whose short guide answers at once here (the bug's fixture held it back 12 seconds). */
    private fun xtream(asked: MutableList<String>): Iptv {
        val now = System.currentTimeMillis() / 1000
        val listings = listOf(
            Triple("Absolute a programme 2", now - 1800, now + 1800),
            Triple("Absolute next programme", now + 1800, now + 5400),
        )
        val body = listings.joinToString(",") { (title, start, stop) ->
            """{"title":"${b64(title)}","start_timestamp":"$start","stop_timestamp":"$stop"}"""
        }
        return Iptv({ listOf(account) }, folder.root, open = { url, _ ->
            asked += url
            when (Iptv.query(url.substringAfter('?'))["action"]) {
                "get_short_epg" -> """{"epg_listings":[$body]}"""
                else -> """{"user_info":{"auth":1,"status":"Active"}}"""
            }.byteInputStream()
        })
    }

    @Test fun `a player opened before the guide landed gets Now and Next when it lands`() {
        val asked = mutableListOf<String>()
        val iptv = xtream(asked)
        // The opening moment: nothing kept yet, so the handover to the first player carried an empty guide.
        assertTrue(iptv.guideKept("acc1", "x:11").isEmpty())
        assertEquals("", IptvGuide.toJson(iptv.guideKept("acc1", "x:11")))
        assertEquals(emptyList<Triple<String, Long, Long>>(), IptvGuide.fromJson(""))

        // The guide lands (the card's or the player's own ask): the same player now receives Now and Next.
        val guide = IptvGuide.fromJson(iptv.guideJson("acc1", "x:11"))
        val time = System.currentTimeMillis()
        val on = guide.indexOfFirst { it.second <= time && it.third > time }
        assertEquals(0, on)
        assertEquals("Absolute a programme 2", guide[on].first)
        assertEquals("Absolute next programme", guide[on + 1].first)

        // Landed means kept: asking again serves the kept guide without going back to the provider.
        assertTrue(iptv.guideKept("acc1", "x:11").isNotEmpty())
        iptv.guideJson("acc1", "x:11")
        assertEquals(1, asked.count { it.contains("get_short_epg") })
    }

    @Test fun `guide JSON round trip keeps titles and times, and blank or junk means none`() {
        val list = listOf(IptvProgramme("Now programme", 1000, 2000), IptvProgramme("Next programme", 2000, 3000))
        assertEquals(listOf(Triple("Now programme", 1000L, 2000L), Triple("Next programme", 2000L, 3000L)),
            IptvGuide.fromJson(IptvGuide.toJson(list)))
        assertEquals("", IptvGuide.toJson(emptyList()))
        assertEquals(emptyList<Triple<String, Long, Long>>(), IptvGuide.fromJson(""))
        assertEquals(emptyList<Triple<String, Long, Long>>(), IptvGuide.fromJson("not json"))
    }

    @Test fun `a channel with no guide stays blank`() {
        val iptv = xtream(mutableListOf())
        assertEquals("", iptv.guideJson("no-such-account", "x:11"))
    }

    @Test fun `a reopened live player keeps the guide channel to ask again`() {
        // Left full screen before the guide landed: blank guide, but the channel to ask about must survive the
        // intent rebuild (miniplayer tap), or the reopened player can never show Now/Next.
        val saved = Bundle().apply {
            putBoolean("live", true)
            putString("epg", "")
            putString("epg_account", "acc1")
            putString("epg_channel", "x:11")
            putString("channel_logo", "https://l.example/a.png")
            putString("url", "https://a.example/a.m3u8")
            putString("title", "Absolute Live A")
        }
        val copied = InAppPlaybackSession.liveExtrasCopy(saved)
        assertEquals("acc1", copied.getString("epg_account"))
        assertEquals("x:11", copied.getString("epg_channel"))
        assertEquals("", copied.getString("epg"))
        assertTrue(copied.getBoolean("live"))
        assertFalse(copied.containsKey("url"))
        assertFalse(copied.containsKey("title"))
    }
}
