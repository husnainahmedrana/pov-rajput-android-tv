package dev.pov.tv

/**
 * mpv's hardware decoding mode. Direct `mediacodec` renders through AImageReader, whose frame fences crash the app
 * on Android 16 phones (fdsan abort in Fence::unflatten); `mediacodec-copy` copies frames back and avoids that path.
 * TVs below Android 15 keep the direct path first: it's lighter for 4K HEVC on weak boxes.
 */
internal object MpvHwdec {
    const val DIRECT_FIRST = "mediacodec,mediacodec-copy"
    const val COPY_ONLY = "mediacodec-copy"
    const val SOFTWARE = "no"

    fun choice(tv: Boolean, sdk: Int): String = if (tv && sdk < 35) DIRECT_FIRST else COPY_ONLY

    /**
     * The mode once the video's size is known. Some TVs decode a small video into a much larger buffer, and the direct
     * path draws all of it: a tiny picture on a green screen (an old 480p anime, 2026-12-28). mpv decodes those itself,
     * which is light work up to 576p. Copying them from the device's decoder drew them right too, but that decoder can stop
     * answering when the picture moves to another view (mini player), and mpv waits for it for ever (report #28). Copying
     * 1080p took a whole core of an onn 4K (Cortex-A35), the picture fell behind the sound (2026-12-29), and changing
     * over makes the picture start twice. Larger videos keep [choice].
     */
    fun forSize(tv: Boolean, sdk: Int, width: Int, height: Int): String =
        if (width in 1..1024 && height in 1..576) SOFTWARE else choice(tv, sdk)
}
