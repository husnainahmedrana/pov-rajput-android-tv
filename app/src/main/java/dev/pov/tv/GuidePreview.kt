package dev.pov.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * The TV Guide's small live picture (top right): the focused channel plays there once focus has rested on it for a
 * moment, so scrolling past channels does not open a stream for each. Only one stream at a time: IPTV logins often
 * allow a single connection, so it is let go before the full-screen player starts.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class GuidePreview(private val context: Context, private val host: FrameLayout,
                            /** The channel's link (url, headers), looked up off the main thread; null when it has none. */
                            private val resolve: (String) -> Pair<String, Map<String, String>>?,
                            private val background: (Runnable) -> Unit,
                            private val stateChanged: (State) -> Unit) {
    enum class State { IDLE, WAITING, LOADING, PLAYING, FAILED }

    private val handler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var video: TextureView? = null
    private var serial = 0
    private var key = ""

    /** Plays the channel named [channelKey] after [delayMs] unless another is picked first (same channel: nothing). */
    fun select(channelKey: String, delayMs: Long = REST_MS) {
        if (channelKey == key) return
        // The picture playing now stays until focus rests: letting a player go takes a moment on the main thread,
        // and doing it for every channel passed made moving through the cards stutter.
        serial++; handler.removeCallbacksAndMessages(null); key = channelKey
        val ticket = serial
        if (player == null) stateChanged(State.WAITING)
        handler.postDelayed({
            if (ticket != serial) return@postDelayed
            release()
            stateChanged(State.LOADING)
            background(Runnable {
                val link = runCatching { resolve(channelKey) }.getOrNull()
                handler.post {
                    if (ticket != serial) return@post
                    if (link == null) stateChanged(State.FAILED) else play(link.first, link.second, ticket)
                }
            })
        }, delayMs)
    }

    private fun play(url: String, headers: Map<String, String>, ticket: Int) {
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000).setReadTimeoutMs(30_000).setDefaultRequestProperties(headers)
        headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.let { http.setUserAgent(it.value) }
        // The full-screen player's audio decoders too: many channels carry AC-3 or MP2 sound the device can't decode
        // itself, and without FFmpeg the picture played silent.
        val renderers = DefaultRenderersFactory(context).setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        val exo = ExoPlayer.Builder(context, renderers).setMediaSourceFactory(DefaultMediaSourceFactory(http)).build()
        val surface = TextureView(context)
        host.addView(surface, 0, FrameLayout.LayoutParams(-1, -1))
        exo.setVideoTextureView(surface)
        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (ticket != serial) return
                if (state == Player.STATE_READY) stateChanged(State.PLAYING)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (ticket != serial) return
                stop(); stateChanged(State.FAILED)
            }
        })
        exo.setMediaItem(MediaItem.fromUri(url)); exo.playWhenReady = true; exo.prepare()
        player = exo; video = surface
    }

    /** Lets the stream go (leaving the guide, or before the full-screen player takes the connection). */
    fun stop() {
        serial++; handler.removeCallbacksAndMessages(null)
        release()
        key = ""
        stateChanged(State.IDLE)
    }

    private fun release() {
        player?.release(); player = null
        video?.let { host.removeView(it) }; video = null
    }

    val active: Boolean get() = player != null
    /** The channel picked for the picture (playing, or about to): "" when none. */
    val playing: String get() = key
    val view: View get() = host

    companion object { const val REST_MS = 1_200L }
}
