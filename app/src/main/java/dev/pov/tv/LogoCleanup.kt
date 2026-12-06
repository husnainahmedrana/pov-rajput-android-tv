package dev.pov.tv

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Channel logos often come as a picture on a flat white or black square. This makes that square see-through: the
 * background is erased from the edges inwards (a paint-bucket fill), so white or black parts inside the logo stay, and
 * the logo's soft edge fades out instead of leaving a light or dark halo. A logo whose border is not one flat colour
 * (a photo, a gradient, an already transparent logo) comes back unchanged.
 */
internal object LogoCleanup {
    /** How far (largest channel difference) a pixel may be from the background colour and still count as background. */
    private const val TOLERANCE = 40
    /** Pixels up to this far from the background are faded in proportion (the logo's anti-aliased edge). */
    private const val FEATHER = 90
    private const val MAX_SIDE = 640

    fun clean(source: Bitmap): Bitmap {
        val bitmap = if (maxOf(source.width, source.height) > MAX_SIDE) {
            val scale = MAX_SIDE.toFloat() / maxOf(source.width, source.height)
            Bitmap.createScaledBitmap(source, (source.width * scale).toInt().coerceAtLeast(1), (source.height * scale).toInt().coerceAtLeast(1), true)
        } else source
        val width = bitmap.width; val height = bitmap.height
        if (width < 8 || height < 8) return source
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val background = background(pixels, width, height) ?: return source
        val cleaned = erase(pixels, width, height, background) ?: return source
        return Bitmap.createBitmap(cleaned, width, height, Bitmap.Config.ARGB_8888)
    }

    /** The border's colour when nearly all of it is one opaque, near-white or near-black colour; else null. */
    internal fun background(pixels: IntArray, width: Int, height: Int): Int? {
        val border = ArrayList<Int>(2 * (width + height))
        for (x in 0 until width) { border += pixels[x]; border += pixels[(height - 1) * width + x] }
        for (y in 1 until height - 1) { border += pixels[y * width]; border += pixels[y * width + width - 1] }
        // Already see-through at the edge: nothing to do.
        if (border.count { Color.alpha(it) < 250 } > border.size / 10) return null
        val r = border.map(Color::red).sorted()[border.size / 2]
        val g = border.map(Color::green).sorted()[border.size / 2]
        val b = border.map(Color::blue).sorted()[border.size / 2]
        val white = minOf(r, g, b) >= 220; val black = maxOf(r, g, b) <= 35
        if (!white && !black) return null
        val candidate = Color.rgb(r, g, b)
        val matching = border.count { distance(it, candidate) <= TOLERANCE }
        return candidate.takeIf { matching >= border.size * 9 / 10 }
    }

    /**
     * Erases [background] reachable from the edges; returns the new pixels, or null when the result would be odd (almost
     * nothing removed, or nearly everything: a white logo on white, say), so the original is kept.
     */
    internal fun erase(pixels: IntArray, width: Int, height: Int, background: Int): IntArray? {
        val out = pixels.copyOf()
        val seen = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size)
        var head = 0; var tail = 0
        fun push(index: Int) {
            if (seen[index]) return
            seen[index] = true
            if (distance(pixels[index], background) <= FEATHER) queue[tail++] = index
        }
        for (x in 0 until width) { push(x); push((height - 1) * width + x) }
        for (y in 0 until height) { push(y * width); push(y * width + width - 1) }
        var removed = 0
        while (head < tail) {
            val index = queue[head++]
            val distance = distance(pixels[index], background)
            if (distance <= TOLERANCE) {
                out[index] = 0; removed++
                // Only fully background pixels carry the fill on; the soft edge is faded but not crossed.
                val x = index % width; val y = index / width
                if (x > 0) push(index - 1); if (x < width - 1) push(index + 1)
                if (y > 0) push(index - width); if (y < height - 1) push(index + width)
            } else {
                // The logo's anti-aliased edge: fade it by how close it is to the background.
                val alpha = (255 * (distance - TOLERANCE) / (FEATHER - TOLERANCE)).coerceIn(0, 255)
                out[index] = (pixels[index] and 0x00FFFFFF) or (alpha shl 24)
            }
        }
        val share = removed.toFloat() / pixels.size
        return out.takeIf { share in 0.03f..0.92f }
    }

    private fun distance(a: Int, b: Int): Int =
        maxOf(kotlin.math.abs(Color.red(a) - Color.red(b)), kotlin.math.abs(Color.green(a) - Color.green(b)), kotlin.math.abs(Color.blue(a) - Color.blue(b)))
}
