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
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import dev.pov.tv.data.AddonTrailers
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.NativeTrailerSource
import java.util.concurrent.Executor

/** Native trailer video and optional audio; navigation and copy remain above the backdrop. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class HeroTrailerPreview(private val activity: Activity, private val host: FrameLayout,
    private val fetch: (MediaItemData) -> List<String>,
    private val bounds: () -> Rect?, private val permitted: () -> Boolean, private val backdropColor: Int,
    private val soundEnabled: () -> Boolean, private val playingChanged: (Boolean) -> Unit, private val fillScreen: () -> Boolean,
    private val highQuality: () -> Boolean = { true },
    /** More trailers found after [fetch] answered (no network), tried before the rest when one can't play. */
    private val later: (MediaItemData) -> List<String> = { emptyList() },
    /** The trailer language chosen in Settings (empty: the video's default audio). */
    private val audioLanguage: () -> String = { "" },
    /** Trailers to look up only once none of [fetch]'s could play (network, off the main thread). */
    private val fallback: (MediaItemData) -> List<String> = { emptyList() },
    /** The largest height an add-on's trailer may play at (0: any). */
    private val addonHeight: () -> Int = { 1080 },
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
    private var fellBack = false
    /** When the trailer may show (elapsedRealtime): it is looked up and made ready before that. */
    private var showAt = 0L
    private var chosenAt = 0L
    private var revealLater: (() -> Unit)? = null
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
        chosenAt = android.os.SystemClock.elapsedRealtime(); showAt = chosenAt + SHOW_AFTER_MS
        handler.postDelayed({
            if (ticket != serial) return@postDelayed
            if (!permitted() || bounds() == null) { stop(); return@postDelayed }
            status = "metadata"
            val asked = android.os.SystemClock.elapsedRealtime()
            LOOKUPS.execute { resolver.warm() }
            // Not on the page's own workers: its details and pictures would hold the trailer up.
            LOOKUPS.execute {
                val found = runCatching { fetch(item) }.getOrDefault(emptyList())
                dev.pov.tv.DiagLog.i("TrailerLanguage", "trailers of ${item.imdbId}: ${found.size} found in ${android.os.SystemClock.elapsedRealtime() - asked} ms")
                handler.post {
                    if (ticket != serial || !permitted()) return@post
                    ids = found; index = 0; fellBack = false
                    if (ids.isEmpty()) lastResort(ticket) else load(ticket)
                }
            }
        }, LOOK_UP_AFTER_MS)
    }
    private fun load(ticket: Int) {
        if (ticket != serial || !permitted()) return
        disposePlayer(); status = "loading"; playingId = ids[index]
        val id = playingId
        // An add-on's own video file or playlist: nothing to look up.
        if (AddonTrailers.isDirect(id)) { play(NativeTrailerSource.Source(id, 0, "Nabrio"), ticket, direct = true); return }
        LOOKUPS.execute {
            if (ticket != serial) return@execute
            val source = runCatching { resolver.resolve(id, highQuality(), audioLanguage()) }.getOrNull()
            handler.post {
                if (ticket != serial || id != playingId || !permitted()) return@post
                if (source == null) { dev.pov.tv.DiagLog.i("TrailerLanguage", "trailer $id: no stream found, next"); next(ticket) } else play(source, ticket)
            }
        }
    }
    private fun play(source: NativeTrailerSource.Source, ticket: Int, direct: Boolean = false) {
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
            .setLoadControl(DefaultLoadControl.Builder().apply {
                // Add-on files can be several times larger than YouTube's: more is kept ready before and while playing.
                if (direct) setBufferDurationsMs(15_000, 30_000, 1_500, 4_000).setTargetBufferBytes(48 * 1024 * 1024)
                else setBufferDurationsMs(2_000, 8_000, 500, 1_000)
            }.build())
            .apply {
                // Trailers are short, so an add-on's playlist starts near its best size instead of climbing to it from a
                // blurry one, and goes by its usual bitrate (its listed peak is about a third higher). A slow line
                // still moves it down.
                if (direct) {
                    setBandwidthMeter(DefaultBandwidthMeter.Builder(activity).setInitialBitrateEstimate(8_500_000).build())
                    setTrackSelector(DefaultTrackSelector(activity, AdaptiveTrackSelection.Factory(5_000, 25_000, 25_000, 1.1f)))
                }
            }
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
        val playlist = source.playlist
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, !sound)
            .apply {
                // A playlist can go up to 4K: the size and codec the trailer files are picked by apply here too.
                if (direct || playlist != null) {
                    val height = if (direct) addonHeight() else 720
                    if (height > 0) setMaxVideoSize(height * 16 / 9, height)
                    setPreferredVideoMimeType(if (source.vp9) MimeTypes.VIDEO_VP9 else MimeTypes.VIDEO_H264)
                    audioLanguage().takeIf { it.isNotEmpty() }?.let { setPreferredAudioLanguage(it) }
                }
            }.build()
        fun reveal() {
            status = "playing"
            dev.pov.tv.DiagLog.i("TrailerLanguage", "trailer on screen ${android.os.SystemClock.elapsedRealtime() - chosenAt} ms after the title was chosen")
            container.animate().alpha(1f).setDuration(450).start()
            playingChanged(true)
        }
        exo.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (direct && status == "playing" && videoSize.height > 0) dev.pov.tv.DiagLog.i("TrailerLanguage", "trailer size now ${videoSize.width}x${videoSize.height}")
                crop(videoSize); fullscreenVideo?.let(::fit)
            }
            override fun onRenderedFirstFrame() {
                if (ticket != serial || player !== exo) return
                if (!permitted()) { stop(); return }
                crop(exo.videoSize)
                dev.pov.tv.DiagLog.i("TrailerLanguage", "trailer playing: ${if (direct) "add-on, " + android.net.Uri.parse(source.url).let { "${it.host} ${it.lastPathSegment?.substringAfterLast('.')}" } else "YouTube " + if (playlist != null) "playlist" else "file"}, ${exo.videoSize.width}x${exo.videoSize.height}")
                handler.removeCallbacks(timeout)
                // Ready early: its first frame waits, paused, until the title has been rested on long enough.
                if (android.os.SystemClock.elapsedRealtime() < showAt) revealLater = ::reveal else reveal()
            }
            override fun onPlayerError(error: PlaybackException) {
                if (ticket != serial || player !== exo) return
                // Which trailer failed and why (a 403 is YouTube refusing the stream link, a connect error the network).
                val cause = generateSequence(error as Throwable) { it.cause }.last()
                dev.pov.tv.DiagLog.i("TrailerLanguage", "trailer $playingId failed: ${error.errorCodeName}, ${cause.javaClass.simpleName}: ${cause.message?.take(120)}; next")
                // A playlist YouTube won't serve: the same trailer as a file, before the next one.
                if (playlist != null && source.length > 0) { handler.removeCallbacks(timeout); disposePlayer(); play(source.copy(playlist = null), ticket) }
                else next(ticket)
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (ticket == serial && player === exo && state == Player.STATE_ENDED) { fail("ended"); finished() }
            }
        })
        exo.setVideoTextureView(video)
        pageVideo = video
        if (direct || playlist != null) {
            val http = DefaultHttpDataSource.Factory().setUserAgent(source.userAgent).setConnectTimeoutMs(10_000).setReadTimeoutMs(12_000)
                .setAllowCrossProtocolRedirects(false)
            val media = MediaItem.Builder().setUri(playlist ?: source.url).apply { if (playlist != null) setMimeType(MimeTypes.APPLICATION_M3U8) }.build()
            exo.setMediaSource(DefaultMediaSourceFactory(http).createMediaSource(media))
            begin(exo); return
        }
        val videoSource = DefaultMediaSourceFactory(TrailerDataSourceFactory(source)).createMediaSource(MediaItem.fromUri(source.url))
        val audio = source.audio
        if (sound && audio != null) {
            val audioFile = source.copy(url = audio.url, length = audio.length, audio = null)
            val audioSource = DefaultMediaSourceFactory(TrailerDataSourceFactory(audioFile)).createMediaSource(MediaItem.fromUri(audio.url))
            exo.setMediaSource(MergingMediaSource(true, videoSource, audioSource))
        } else exo.setMediaSource(videoSource)
        begin(exo)
    }
    private fun begin(exo: ExoPlayer) {
        exo.prepare()
        val wait = showAt - android.os.SystemClock.elapsedRealtime()
        if (wait <= 0) exo.play() else handler.postDelayed({
            if (player !== exo) return@postDelayed
            exo.play(); revealLater?.invoke(); revealLater = null
        }, wait)
        handler.removeCallbacks(timeout); handler.postDelayed(timeout, 20_000)
        handler.removeCallbacks(visibilityCheck); handler.postDelayed(visibilityCheck, 250)
    }
    private fun next(ticket: Int) {
        handler.removeCallbacks(timeout); disposePlayer()
        item?.let { current -> runCatching { later(current) }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { extra ->
            ids = (ids.take(index + 1) + extra + ids.drop(index + 1)).distinct() } }
        if (index + 1 < ids.size && permitted()) { index++; load(ticket) } else lastResort(ticket)
    }
    /** Every trailer found so far is used up: [fallback]'s, once. */
    private fun lastResort(ticket: Int) {
        val current = item
        if (fellBack || current == null || !permitted()) { fail("unavailable"); return }
        fellBack = true; status = "metadata"
        LOOKUPS.execute {
            val more = runCatching { fallback(current) }.getOrDefault(emptyList())
            handler.post {
                if (ticket != serial || !permitted()) return@post
                val fresh = more.filterNot { it in ids }
                if (fresh.isEmpty()) fail("unavailable") else { index = ids.size; ids = ids + fresh; load(ticket) }
            }
        }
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
        fullscreenVideo = null; pageVideo = null; revealLater = null
        playingChanged(false)
        player?.release(); player = null; refreshFraming = null
        layer?.let { it.animate().cancel(); (it.parent as? ViewGroup)?.removeView(it) }; layer = null
    }
    fun stop() {
        fullscreen = false
        serial++; handler.removeCallbacksAndMessages(null); disposePlayer()
        key = ""; ids = emptyList(); playingId = ""; status = "idle"
    }
    private companion object {
        /** Passing a title quickly asks for nothing; resting on it looks its trailer up well before it shows. */
        const val LOOK_UP_AFTER_MS = 400L
        const val SHOW_AFTER_MS = 1_200L
        val LOOKUPS: Executor = java.util.concurrent.Executors.newFixedThreadPool(3) { Thread(it, "trailer-lookup").apply { isDaemon = true } }
    }
}
