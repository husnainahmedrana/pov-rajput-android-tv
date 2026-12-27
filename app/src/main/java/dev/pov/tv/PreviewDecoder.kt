package dev.pov.tv

/**
 * One keyframe in, one small SDR picture out, on the CPU only (preview-decoder/thumbs.c over the libavcodec that ships
 * with mpv): the film keeps the hardware decoder to itself. Open, use and close it on one thread; that thread, and the
 * decoder's own, run only when nothing else wants the processor.
 */
internal class PreviewDecoder private constructor(codec: String) {
    private var handle = 0L

    init { handle = nbOpen(codec, 2); check(handle != 0L) { "no $codec decoder" } }

    /** [light]: 0 SDR, 1 PQ, 2 HLG, 3 Dolby Vision profile 5. The result is width, height, then the pixels. */
    fun decode(keyframe: ByteArray, size: Int, width: Int, light: Int, wide: Boolean, full: Boolean): IntArray? =
        if (handle == 0L) null else nbDecode(handle, keyframe, size, width, light, wide, full)

    fun close() { val open = handle; handle = 0L; if (open != 0L) nbClose(open) }

    private external fun nbOpen(codec: String, threads: Int): Long
    private external fun nbDecode(handle: Long, data: ByteArray, size: Int, width: Int, light: Int, wide: Boolean, full: Boolean): IntArray?
    private external fun nbClose(handle: Long)

    companion object {
        private val loaded by lazy { runCatching { listOf("avutil", "avcodec", "nabriothumbs").forEach(System::loadLibrary) }.isSuccess }
        /** FFmpeg's name for a video [mime]; null when no preview can be made from it. */
        fun codecFor(mime: String): String? = when (mime) {
            "video/hevc" -> "hevc"
            "video/avc" -> "h264"
            "video/av01" -> "libdav1d"
            "video/x-vnd.on2.vp9" -> "vp9"
            "video/mpeg2" -> "mpeg2video"
            "video/mp4v-es" -> "mpeg4"
            else -> null
        }
        fun open(codec: String): PreviewDecoder? = if (!loaded) null else runCatching { PreviewDecoder(codec) }.getOrNull()
    }
}
