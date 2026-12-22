package dev.pov.tv

import android.content.Context
import android.graphics.drawable.Drawable
import android.widget.ImageView

/**
 * Artwork slots have a fixed size, so a newly decoded image never needs to re-measure the page.
 * Without this, every poster arriving on a long Home page triggers a full layout pass mid-scroll.
 */
internal class FixedSizeImageView(context: Context) : ImageView(context) {
    private var swapping = false

    /**
     * Shown while there is no picture, or under one that is see-through. A solid picture covers it, so it isn't painted
     * then: a box behind every poster was painted twice on each frame of a slide, and the TV's GPU is the slow part.
     */
    var emptyColor = 0
        set(value) { field = value; invalidate() }

    override fun onDraw(canvas: android.graphics.Canvas) {
        if (emptyColor != 0 && !covered()) canvas.drawColor(emptyColor)
        super.onDraw(canvas)
    }

    private fun covered(): Boolean {
        val picture = drawable as? android.graphics.drawable.BitmapDrawable ?: return false
        return scaleType == ScaleType.CENTER_CROP && picture.alpha == 255 && imageAlpha == 255 && picture.bitmap?.hasAlpha() == false
    }

    override fun setImageDrawable(drawable: Drawable?) {
        swapping = true
        try { super.setImageDrawable(drawable) } finally { swapping = false }
    }

    override fun requestLayout() {
        if (!swapping) super.requestLayout()
    }
}
