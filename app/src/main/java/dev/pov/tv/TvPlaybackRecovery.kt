package dev.pov.tv

import android.content.Intent
import androidx.media3.common.Player

/** The player is already paused by the time a format failure reaches the mpv switch. */
internal class TvPlaybackRecovery(private var wantsPlay: Boolean) {
    fun changed(playWhenReady: Boolean, background: Boolean, failed: Boolean) {
        if (!background && !failed) wantsPlay = playWhenReady
    }

    fun applyToMpv(intent: Intent) {
        intent.putExtra("playWhenReady", wantsPlay)
    }

    // The renderer is already prepared. Respect a pause or Home during the delayed track restore.
    fun rendererReady(player: Player, inBackground: Boolean, defer: (Boolean) -> Unit) {
        if (inBackground) defer(wantsPlay) else if (wantsPlay) player.play()
    }

    fun retry(player: Player, inBackground: Boolean, atLiveEdge: Boolean = false, defer: (Boolean) -> Unit) {
        // Set the pending position even when prepare must wait for the app to come back.
        if (atLiveEdge) player.seekToDefaultPosition()
        // The app may have left the foreground during the retry delay.
        if (inBackground) {
            defer(wantsPlay)
            return
        }
        player.prepare()
        if (wantsPlay) player.play()
    }
}
