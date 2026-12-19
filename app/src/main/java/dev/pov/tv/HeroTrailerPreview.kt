package dev.pov.tv

import android.app.Activity
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.NativeTrailerSource
import java.util.concurrent.Executor

/** Native trailer video and optional audio; navigation and copy remain above the backdrop. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class HeroTrailerPreview(private val activity: Activity, private val host: FrameLayout,
    private val worker: Executor, private val fetch: (MediaItemData) -> List<String>,
    private val bounds: () -> Rect?, private val permitted: () -> Boolean, private val backdropColor: Int,
    private val soundEnabled: () -> Boolean, private val playingChanged: (Boolean) -> Unit, private val fillScreen: () -> Boolean,
    private val highQuality: () -> Boolean = { true },
    /** More trailers found after [fetch] answered (no network), tried before the rest when one can't play. */
    private val later: (MediaItemData) -> List<String> = { emptyList() },
    /** The trailer language chosen in Settings (empty: the video's default audio). */
    private val audioLanguage: () -> String = { "" },
    /** A trailer played to its end. */
    private val finished: () -> Unit = {}) {
    private var item: MediaItemData? = null
    private val handler = Handler(Looper.getMainLooper())
    private val resolver = NativeTrailerSource()
    private var serial = 0
    private var key = ""
    private var player: ExoPlayer? = null
    private var layer: FrameLayout? = null
    private var refreshFraming: (() -> Unit)? = null
    private var pageVideo: TextureView? = null
    private var fullscreenVideo: TextureView? = null
    private var ids = emptyList<String>()
    private var index = 0
    var status = "idle"; private set
    /** Shown full screen (phone title page): fitted whole instead of cropped, and never stopped for being off screen. */
    var fullscreen = false; private set
    var playingId = ""; private set
    val frame: Rect? get() = layer?.let { Rect(it.left, it.top, it.right, it.bottom) }
    fun select(item: MediaItemData) {
        val selected = "${item.type}:${item.imdbId}"
        if (selected == key && status != "idle") return
        stop(); key = selected; status = "waiting"; this.item = item
        val ticket = serial
        handler.postDelayed({
            if (ticket != serial) return@postDelayed
            if (!permitted() || bounds() == null) { stop(); return@postDelayed }
            status = "metadata"
            worker.execute {
                val found = runCatching { fetch(item) }.getOrDefault(emptyList())
                handler.post {
                    if (ticket != serial || !permitted()) return@post
                    ids = found; index = 0
                    if (ids.isEmpty()) status = "unavailable" else load(ticket)
                }
            }
        }, 1_800)
    }
    private fun load(ticket: Int) {
        if (ticket != serial || !permitted()) return
        disposePlayer(); status = "loading"; playingId = ids[index]
        val id = playingId
        worker.execute {
            val source = runCatching { resolver.resolve(id, highQuality(), audioLanguage()) }.getOrNull()
            handler.post {
                if (ticket != serial || id != playingId || !permitted()) return@post
                if (source == null) { dev.pov.tv.DiagLog.i("TrailerLanguage", "trailer $id: no stream found, next"); next(ticket) } else play(source, ticket)
            }
        }
    }
    private fun play(source: NativeTrailerSource.Source, ticket: Int) {
        val area = bounds() ?: run { stop(); return }
        val corner = area.width() < host.width || area.height() < host.height
        val video = TextureView(activity).apply { isFocusable = false; isClickable = false; isOpaque = false }
        val container = BlendedTrailerFrame(activity, corner).apply {
            tag = "hero-trailer-player"; alpha = 0f
            isFocusable = false; isClickable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            addView(video, FrameLayout.LayoutParams(-1, -1))
            if (!corner) addView(View(activity).apply { tag = "hero-trailer-shade"; background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(backdropColor, (backdropColor and 0x00FFFFFF) or (180 shl 24), Color.TRANSPARENT)) }, FrameLayout.LayoutParams(-1,-1))
            if (!corner) addView(View(activity).apply { tag = "hero-trailer-shade"; background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(backdropColor, Color.TRANSPARENT, Color.TRANSPARENT)) }, FrameLayout.LayoutParams(-1,-1))
        }
        layer = container
        host.addView(container, FrameLayout.LayoutParams(area.width(), area.height()).apply { leftMargin = area.left; topMargin = area.top })
        val exo = ExoPlayer.Builder(activity)
            .setMediaSourceFactory(DefaultMediaSourceFactory(TrailerDataSourceFactory(source)))
            .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(2_000, 8_000, 500, 1_000).build())
            .build()
        player = exo
        fun crop(size: VideoSize) {
            if (video.width == 0 || video.height == 0 || size.height == 0) return
            val aspect = size.width * size.pixelWidthHeightRatio / size.height
            val viewAspect = video.width.toFloat() / video.height
            // The wide Home viewport already crops cinematic letterboxing; avoid a second zoom.
            val fill = fillScreen()
            val zoom = if (fill && !corner) 1.35f else 1f
            video.setTransform(Matrix().apply {
                if (corner && !fill) setScale(minOf(1f, aspect / viewAspect), minOf(1f, viewAspect / aspect), video.width.toFloat(), video.height / 2f)
                else setScale(maxOf(1f, aspect / viewAspect), maxOf(1f, viewAspect / aspect), video.width / 2f, video.height / 2f)
            })
            video.scaleX = zoom; video.scaleY = zoom
            video.invalidate()
        }
        refreshFraming = { crop(exo.videoSize) }
        val sound = soundEnabled()
        exo.volume = if (sound) 1f else 0f
        exo.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), sound)
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !sound).build()
        exo.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) { crop(videoSize); fullscreenVideo?.let(::fit) }
            override fun onRenderedFirstFrame() {
                if (ticket != serial || player !== exo) return
                if (!permitted()) { stop(); return }
                crop(exo.videoSize); status = "playing"
                handler.removeCallbacks(timeout)
                container.animate().alpha(1f).setDuration(450).start()
                playingChanged(true)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (ticket != serial || player !== exo) return
                // Which trailer failed and why (a 403 is YouTube refusing the stream link, a connect error the network).
                val cause = generateSequence(error as Throwable) { it.cause }.last()
                dev.pov.tv.DiagLog.i("TrailerLanguage", "trailer $playingId failed: ${error.errorCodeName}, ${cause.javaClass.simpleName}: ${cause.message?.take(120)}; next")
                next(ticket)
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (ticket == serial && player === exo && state == Player.STATE_ENDED) { fail("ended"); finished() }
            }
        })
        exo.setVideoTextureView(video)
        pageVideo = video
        val videoSource = DefaultMediaSourceFactory(TrailerDataSourceFactory(source)).createMediaSource(MediaItem.fromUri(source.url))
        val audio = source.audio
        if (sound && audio != null) {
            val audioFile = source.copy(url = audio.url, length = audio.length, audio = null)
            val audioSource = DefaultMediaSourceFactory(TrailerDataSourceFactory(audioFile)).createMediaSource(MediaItem.fromUri(audio.url))
            exo.setMediaSource(MergingMediaSource(true, videoSource, audioSource))
        } else exo.setMediaSource(videoSource)
        exo.prepare(); exo.play()
        handler.removeCallbacks(timeout); handler.postDelayed(timeout, 20_000)
        handler.removeCallbacks(visibilityCheck); handler.postDelayed(visibilityCheck, 250)
    }
    private fun next(ticket: Int) {
        handler.removeCallbacks(timeout); disposePlayer()
        item?.let { current -> runCatching { later(current) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { extra ->
            ids = (ids.take(index + 1) + extra + ids.drop(index + 1)).distinct() } }
        if (index + 1 < ids.size && permitted()) { index++; load(ticket) } else fail("unavailable")
    }
    private val timeout = Runnable { dev.pov.tv.DiagLog.i("TrailerLanguage", "trailer $playingId didn't start in time, next"); next(serial) }
    private val visibilityCheck = object : Runnable {
        override fun run() {
            if (!fullscreen && (!permitted() || bounds() == null)) { stop(); return }
            handler.postDelayed(this, 250)
        }
    }
    private fun fail(reason: String) {
        handler.removeCallbacks(timeout); handler.removeCallbacks(visibilityCheck)
        disposePlayer(); playingId = ""; status = reason
    }
    fun updateFraming() { refreshFraming?.invoke() }

    /** Moves the playing trailer into [target] (full screen). False when nothing is playing. */
    fun enterFullscreen(target: FrameLayout): Boolean {
        val exo = player ?: return false
        if (status != "playing") return false
        val view = TextureView(activity).apply { isFocusable = false; isClickable = false }
        target.addView(view, 0, FrameLayout.LayoutParams(-1, -1))
        fullscreen = true
        fullscreenVideo = view
        exo.setVideoTextureView(view)
        view.addOnLayoutChangeListener(fitFullscreen)
        return true
    }

    /** Gives the picture back to the trailer on the page. */
    fun exitFullscreen() {
        if (!fullscreen) return
        fullscreen = false
        val view = fullscreenVideo; fullscreenVideo = null
        view?.removeOnLayoutChangeListener(fitFullscreen)
        player?.let { exo -> pageVideo?.let(exo::setVideoTextureView) }
        (view?.parent as? ViewGroup)?.removeView(view)
        handler.post { refreshFraming?.invoke() }
    }

    /** The whole picture, letterboxed, in the full-screen view. */
    private val fitFullscreen = android.view.View.OnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> handler.post { fit(view as TextureView) } }
    private fun fit(view: TextureView) {
        val size = player?.videoSize ?: return
        if (view.width == 0 || view.height == 0 || size.height == 0) return
        val aspect = size.width * size.pixelWidthHeightRatio / size.height
        val viewAspect = view.width.toFloat() / view.height
        view.setTransform(Matrix().apply { setScale(minOf(1f, aspect / viewAspect), minOf(1f, viewAspect / aspect), view.width / 2f, view.height / 2f) })
        view.invalidate()
    }
    fun setUnobstructed(clear: Boolean) {
        val current = layer ?: return
        for (i in 0 until current.childCount) {
            val view = current.getChildAt(i)
            if (view.tag == "hero-trailer-shade") {
                view.animate().cancel(); view.animate().alpha(if (clear) 0f else 1f).setDuration(if (clear) 350 else 180).start()
            }
        }
    }
    private fun disposePlayer() {
        fullscreenVideo?.let { view -> view.removeOnLayoutChangeListener(fitFullscreen); (view.parent as? ViewGroup)?.removeView(view) }
        fullscreenVideo = null; pageVideo = null
        playingChanged(false)
        player?.release(); player = null; refreshFraming = null
        layer?.let { it.animate().cancel(); (it.parent as? ViewGroup)?.removeView(it) }; layer = null
    }
    fun stop() {
        fullscreen = false
        serial++; handler.removeCallbacksAndMessages(null); disposePlayer()
        key = ""; ids = emptyList(); playingId = ""; status = "idle"
    }
}
