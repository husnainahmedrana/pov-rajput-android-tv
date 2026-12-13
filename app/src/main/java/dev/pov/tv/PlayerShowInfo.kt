package dev.pov.tv

import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.TmdbCatalog

/**
 * What the player's Info and Episodes panels need from Home: the title's details (episode list, synopsis, runtime) and
 * a TMDB client for episode cast and runtimes. Home fills these in onCreate and clears them in onDestroy; both run on a
 * worker. [pickedEpisode] is an episode chosen in the Episodes panel: Home searches its links and plays it once the
 * player closes, like Next episode. [liveGuide] is a live channel's guide JSON for the player, asked by the player
 * itself when it opened before the guide had landed ("" or null when the channel has none).
 */
internal object PlayerShowInfo {
    @Volatile var details: ((PlaybackIdentity) -> MediaItemData?)? = null
    @Volatile var tmdb: (() -> TmdbCatalog?)? = null
    @Volatile var liveGuide: ((account: String, channel: String) -> String?)? = null
    @Volatile var pickedEpisode: PlaybackIdentity? = null
}
