package dev.pov.tv

import com.google.common.util.concurrent.MoreExecutors
import dev.pov.tv.data.AddonCatalog
import dev.pov.tv.data.CatalogAddon
import dev.pov.tv.data.LiveChannel
import dev.pov.tv.data.Net
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SecureStore
import dev.pov.tv.data.SourceItem
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

/**
 * PR #1: channel up/down in the player must step through the source of the channel just opened. Playing a live
 * channel through its Streams list (picking a link by hand) noted nothing, so the previous source's zap list
 * stayed in force and Channel Down jumped to that source's channels.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-xhdpi")
class LiveZapSourceTest {
    private lateinit var activity: MainActivity

    private val runtime = CatalogAddon("runtime", "RuntimeLive", "https://runtime.invalid",
        listOf(AddonCatalog("tv", "channels", "Channels")))
    private val third = CatalogAddon("third", "ThirdLongGuide", "https://third.invalid",
        listOf(AddonCatalog("tv", "channels", "Channels")))

    private val liveA = LiveChannel("a", "tv", "Local Live A", "")
    private val liveBackup = LiveChannel("backup", "tv", "Local Live Backup", "")
    private val liveB = LiveChannel("b", "tv", "Local Live B", "")
    private val ch01 = LiveChannel("ch01", "tv", "Third guide30 Channel 01", "")
    private val ch02 = LiveChannel("ch02", "tv", "Third guide30 Channel 02", "")
    private val ch03 = LiveChannel("ch03", "tv", "Third guide30 Channel 03", "")

    @Before fun openShell() {
        assumeTrue(DeviceLayout.tv)
        Net.localAddon = { JSONObject() }
        LiveZap.enabled = false; LiveZap.next = null; LiveZap.pending = 0
        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        activity.setTheme(R.style.AppTheme)
        ReflectionHelpers.setField(activity, "store", SecureStore(activity))
        ReflectionHelpers.setField(activity, "torbox", dev.pov.tv.data.TorBoxApi(SecureStore(activity)))
        ReflectionHelpers.setField(activity, "publicPreview", true)
        ReflectionHelpers.setField(activity, "history", PlaybackStore(activity))
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "shell")
        ReflectionHelpers.setField(activity, "worker", MoreExecutors.newDirectExecutorService())
    }

    @After fun resetZap() {
        Net.localAddon = null
        LiveZap.enabled = false; LiveZap.next = null; LiveZap.pending = 0
    }

    @Test fun channelDownAfterStreamsStaysInTheOpenedChannelsSource() {
        // RuntimeLive: Local Live A played from the cards, then Backup's link picked in its Streams list.
        listing(runtime, listOf(liveA, liveBackup, liveB))
        noteZap(runtime, liveA)
        playViaStreams(runtime, liveBackup)
        assertEquals(listOf(liveA, liveBackup, liveB), zapChannels().map { it.second })
        assertEquals("Local Live B", channelDown())

        // Switch source: Third Channel 02 opened via Streams. Channel Down must stay in ThirdLongGuide.
        listing(third, listOf(ch01, ch02, ch03))
        playViaStreams(third, ch02)
        assertEquals(listOf("third", "third", "third"), zapChannels().map { it.first.id })
        assertEquals(listOf(ch01, ch02, ch03), zapChannels().map { it.second })
        assertEquals(1, zapIndex())
        assertEquals("Third guide30 Channel 03", channelDown())
    }

    @Test fun playingALiveLinkWithoutNotingItsListDropsThePreviousSourcesZap() {
        listing(runtime, listOf(liveA, liveBackup, liveB))
        noteZap(runtime, liveA)
        assertTrue(LiveZap.enabled)

        // A live link played with its list never noted (no Streams visit): the stale list must not survive.
        val identity = channelTarget(third, ch02)
        resolve(identity)
        assertFalse("Channel change must be off rather than jump to the previous source", LiveZap.enabled)
        assertTrue(zapChannels().isEmpty())
    }

    /** The listing on screen (what channel up/down is meant to step through). */
    private fun listing(addon: CatalogAddon, channels: List<LiveChannel>) {
        val pairs = channels.map { addon to it }
        val current: () -> List<Pair<CatalogAddon, LiveChannel>> = { pairs }
        ReflectionHelpers.setField(activity, "liveListing", current)
    }

    private fun noteZap(addon: CatalogAddon, channel: LiveChannel) =
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "noteZap",
            from(CatalogAddon::class.java, addon), from(LiveChannel::class.java, channel))

    private fun channelTarget(addon: CatalogAddon, channel: LiveChannel): PlaybackIdentity =
        ReflectionHelpers.callInstanceMethod<PlaybackIdentity>(activity, "channelTarget",
            from(CatalogAddon::class.java, addon), from(LiveChannel::class.java, channel))

    /** Opens the channel's Streams list and picks its link, as the source list does. */
    private fun playViaStreams(addon: CatalogAddon, channel: LiveChannel) {
        val identity = channelTarget(addon, channel)
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "showSources",
            from(PlaybackIdentity::class.java, identity),
            from(Boolean::class.javaPrimitiveType, true), from(Boolean::class.javaPrimitiveType, false))
        resolve(identity)
    }

    private fun resolve(identity: PlaybackIdentity) {
        val link = SourceItem(title = "link", provider = identity.title, directUrl = "", detail = "")
        ReflectionHelpers.callInstanceMethod<Unit>(activity, "resolve",
            from(SourceItem::class.java, link), from(PlaybackIdentity::class.java, identity),
            from(String::class.java, null), from(Boolean::class.javaPrimitiveType, true), from(Int::class.javaPrimitiveType, 0), from(Boolean::class.javaPrimitiveType, false))
    }

    /** Channel Down in the player: the name it shows at once for the channel stepped to. */
    private fun channelDown(): String {
        var named = ""
        val asked = LiveZap.next?.find(1, { named = it }, {}) ?: false
        assertTrue("Channel Down must be offered", asked)
        return named
    }

    @Suppress("UNCHECKED_CAST") private fun zapChannels(): List<Pair<CatalogAddon, LiveChannel>> =
        ReflectionHelpers.getField<Any>(activity, "zapChannels") as List<Pair<CatalogAddon, LiveChannel>>

    private fun zapIndex(): Int = (ReflectionHelpers.getField<Any>(activity, "zapIndex") as Number).toInt()
}
