package dev.pov.tv

import dev.pov.tv.data.EpisodeData
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.PlaybackIdentity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.time.LocalDate

/**
 * PR #46: with Season 4 remembered and every episode still ahead, reopening the show must still give
 * Play (and Streams beside it) a target instead of dropping both buttons.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
class PlayTargetFutureSeasonTest {
    private fun show(vararg episodes: EpisodeData) =
        MediaItemData("tt10418830", "series", "Silo", episodes = episodes.toList())

    private fun playTarget(show: MediaItemData, rememberedSeason: Int?): Pair<PlaybackIdentity, Boolean>? {
        val activity = Robolectric.buildActivity(MainActivity::class.java).get()
        try {
            // Public preview leaves saved progress and watched state out, so only the season branch decides.
            ReflectionHelpers.setField(activity, "publicPreview", true)
            if (rememberedSeason != null) {
                val selected = ReflectionHelpers.getField<MutableMap<String, Int>>(activity, "selectedSeasons")
                selected[show.imdbId] = rememberedSeason
            }
            return ReflectionHelpers.callInstanceMethod<Pair<PlaybackIdentity, Boolean>?>(activity, "playTarget",
                ClassParameter.from(MediaItemData::class.java, show))
        } finally {
            activity.finish()
        }
    }

    @Test fun `remembered future-only season still gives Play its first episode`() {
        val future = LocalDate.now().plusYears(2).toString()
        val show = show(
            EpisodeData(1, 1, "Episode 1", released = "2023-05-05"),
            EpisodeData(4, 2, "Episode 2", released = future),
            EpisodeData(4, 1, "Episode 1", released = future))
        val target = playTarget(show, rememberedSeason = 4)
        assertNotNull("Play target on a remembered future-only season", target)
        assertEquals(4, target!!.first.season)
        assertEquals(1, target.first.episode)
    }

    @Test fun `released remembered season still opens on its first released episode`() {
        val show = show(
            EpisodeData(1, 1, "Episode 1", released = "2023-05-05"),
            EpisodeData(2, 1, "Episode 1", released = "2023-06-05"))
        val target = playTarget(show, rememberedSeason = 2)
        assertNotNull(target)
        assertEquals(2, target!!.first.season)
        assertEquals(1, target.first.episode)
    }
}
