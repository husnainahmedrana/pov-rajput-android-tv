package dev.pov.tv

import android.graphics.Rect
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ImageView
import java.util.WeakHashMap

/**
 * Keeps card artwork only near the screen, the way lazy lists do (Nuvio's LazyRow, a browser's image decoding).
 *
 * Every Home row is built up front, so without this each card kept its decoded poster alive: 20+ rows of large
 * posters held ~400-800 MB of native memory on a 2 GB TV, and Android then killed the app during Usenet playback.
 * Now a card's picture is loaded when it comes within about half a screen of view (1.5 screens ahead sideways) and dropped once it is well
 * outside (the gap between the two zones stops pictures flickering at the edge). A dropped picture comes back from
 * the in-memory cache or, failing that, from the disk cache at card size, which takes a few milliseconds.
 *
 * While another activity (the player) covers the app, only what was on screen is kept.
 */
internal class ArtworkTrimmer(
    private val root: View,
    private val deferSweepStarts: () -> Boolean = { false },
    private val speculativeShelfPage: () -> View? = { null },
) {
    /** Tracked cards; weak so a card that is gone for good is forgotten without being removed. */
    private val views = WeakHashMap<ImageView, Unit>()
    /** The player (or another app) is in front: keep only the visible pictures. */
    var stopped = false
        set(value) { field = value; if (value) pass() else passBeforeDraw() }
    private var scheduled = false
    private var preDrawPending = false
    private val location = IntArray(2)
    private val delayedPass = Runnable { scheduled = false; pass() }
    private val preDraw = object : ViewTreeObserver.OnPreDrawListener {
        override fun onPreDraw(): Boolean {
            root.viewTreeObserver.removeOnPreDrawListener(this); preDrawPending = false; pass(); return true
        }
    }

    init {
        // Scrolling a row or the page, and pages being swapped or laid out, move cards in and out of the zones.
        root.viewTreeObserver.addOnScrollChangedListener { schedule() }
        root.viewTreeObserver.addOnGlobalLayoutListener { schedule() }
    }

    /** [start] loads [view]'s picture (from the cache when it has it); it runs once the card is near the screen. */
    fun track(view: ImageView, start: Runnable) {
        view.setTag(R.id.pov_art_start, start)
        view.setTag(R.id.pov_art_state, PENDING)
        views[view] = Unit
        passBeforeDraw()
    }

    fun forget(view: ImageView) {
        views.remove(view)
        view.setTag(R.id.pov_art_start, null)
        view.setTag(R.id.pov_art_state, RELEASED)
    }

    /** A decode, including a definitive failure, has finished for the currently tracked address. */
    fun finished(view: ImageView) {
        if (view.getTag(R.id.pov_art_state) == LOADING) view.setTag(R.id.pov_art_state, LOADED)
    }

    // A caption logo starts invisible while its text fallback is shown. Its visible parent
    // participates in the first frame and needs that image prepared too.
    private fun hasSlot(view: ImageView) = view.isAttachedToWindow && view.width > 0 &&
        view.visibility != View.GONE && (view.parent as? View)?.isShown == true

    // Only check ancestors inside the page. The page can be covered by the rail
    // while visibleReady prepares its first complete frame.
    private fun inVisibleShelf(view: ImageView, page: View): Boolean {
        var ancestor = view.parent as? View
        while (ancestor != null && ancestor !== page && ancestor.alpha > 0f) {
            ancestor = ancestor.parent as? View
        }
        return ancestor === page
    }

    /** Called after the selected shelf has been placed and laid out. Its first frame includes
     * every visible poster, including the slice of the last card and the next row if it fits. */
    fun visibleReady(page: View): Boolean {
        val bounds = Rect()
        var ready = true
        for (view in views.keys.toList()) {
            if (view.getTag(R.id.pov_art_state) == LOADED || !hasSlot(view)) continue
            if (!inVisibleShelf(view, page) || !view.getGlobalVisibleRect(bounds)) continue
            start(view)
            if (view.getTag(R.id.pov_art_state) != LOADED) ready = false
        }
        return ready
    }

    /** A focus destination can request its posters while the last complete frame is still visible. */
    fun prepare(tile: View) {
        if (tile.visibility == View.GONE) return
        when (tile) {
            is ImageView -> if (tile.getTag(R.id.pov_art_start) != null) start(tile)
            is android.view.ViewGroup -> for (index in 0 until tile.childCount) prepare(tile.getChildAt(index))
        }
    }

    private fun start(view: ImageView) {
        val state = view.getTag(R.id.pov_art_state)
        if (state == LOADING || state == LOADED) return
        val load = view.getTag(R.id.pov_art_start) as? Runnable ?: return
        view.setTag(R.id.pov_art_state, LOADING)
        load.run()
    }

    /** False once [view]'s picture was dropped: a load still finishing then doesn't put it back. */
    fun wanted(view: ImageView) = view.getTag(R.id.pov_art_state) != RELEASED

    /** Throttled pass while scrolling: at most one every [THROTTLE_MS]. */
    fun schedule() {
        if (scheduled) return
        scheduled = true
        root.postDelayed(delayedPass, THROTTLE_MS)
    }

    /** A pass right after the next layout, so new cards know where they are before their first frame. */
    fun passBeforeDraw() {
        if (preDrawPending) return
        preDrawPending = true
        root.viewTreeObserver.addOnPreDrawListener(preDraw)
        root.invalidate()
    }

    fun pass() {
        val width = root.width; val height = root.height
        if (width <= 0 || height <= 0) return
        val page = speculativeShelfPage()
        val deferStarts = deferSweepStarts()
        for (view in views.keys.toList()) {
            val state = view.getTag(R.id.pov_art_state)
            val onScreen = hasSlot(view)
            if (onScreen) view.getLocationInWindow(location)
            fun within(left: Float, top: Float, right: Float, bottom: Float) = onScreen &&
                location[0] + view.width > width * left && location[0] < width * right &&
                location[1] + view.height > height * top && location[1] < height * bottom
            if (stopped) {
                if ((state == LOADED || state == LOADING) && !within(0f, 0f, 1f, 1f)) release(view)
                continue
            }
            // Sideways a held ◀/▶ moves a poster every ~140 ms, so posters decode well ahead (3 screens to the right)
            // and arrive ready instead of popping in as they slide on screen.
            if (state == LOADED || state == LOADING) {
                if (!within(-2f, -1.25f, 5f, 2.25f)) release(view)
            } else if (!deferStarts && within(-1f, -0.5f, 4f, 1.5f) && (page == null || inVisibleShelf(view, page))) {
                start(view)
            }
        }
    }

    private fun release(view: ImageView) {
        view.setTag(R.id.pov_art_state, RELEASED)
        view.setImageDrawable(null)
    }

    private companion object {
        const val THROTTLE_MS = 120L
        const val PENDING = 0
        const val LOADED = 1
        const val RELEASED = 2
        const val LOADING = 3
    }
}
