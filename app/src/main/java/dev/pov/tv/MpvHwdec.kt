package dev.pov.tv

/**
 * mpv's hardware decoding mode. Direct `mediacodec` renders through AImageReader, whose frame fences crash the app
 * on Android 16 phones (fdsan abort in Fence::unflatten); `mediacodec-copy` copies frames back and avoids that path.
 * TVs below Android 15 keep the direct path first: it's lighter for 4K HEVC on weak boxes.
 */
internal object MpvHwdec {
    const val DIRECT_FIRST = "mediacodec,mediacodec-copy"
    const val COPY_ONLY = "mediacodec-copy"

    fun choice(tv: Boolean, sdk: Int): String = if (tv && sdk < 35) DIRECT_FIRST else COPY_ONLY
}
