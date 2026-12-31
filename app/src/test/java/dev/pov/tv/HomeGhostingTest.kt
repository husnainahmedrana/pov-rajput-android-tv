package dev.pov.tv

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.TransitionDrawable
import android.os.Looper
import android.util.LruCache
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import dev.pov.tv.data.MediaItemData
import dev.pov.tv.data.SecureStore
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class HomeGhostingTest {
    private lateinit var activity: MainActivity
    private lateinit var host: Activity
    private lateinit var body: CullingLinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var hero: LayoutBoundaryFrame
    private lateinit var art: ImageView
    private val featureJobs = QueuedExecutor()
    private val neighbourJobs = QueuedExecutor()
    private val ratingsJobs = QueuedExecutor()
    private val fetches = mutableListOf<String>()
    private val mainLooper get() = shadowOf(Looper.getMainLooper())
    private val artworkClient = ArtworkClient::class.java.getDeclaredField("client").apply { isAccessible = true }
    private var originalClient: Any? = null
    private var originalPosterSize = ""

    @Before fun setUp() {
        assumeTrue(DeviceLayout.tv)
        originalPosterSize = ThemeSpec.posterSize
        ThemeSpec.posterSize = ""
        originalClient = artworkClient.get(ArtworkClient)
        val png = ByteArrayOutputStream().apply { bitmap().compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
        artworkClient.set(ArtworkClient, OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            fetches += request.url.toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(png.toResponseBody()).build()
        }.build())

        activity = Robolectric.buildActivity(MainActivity::class.java).get()
        host = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        body = CullingLinearLayout(activity, 0).apply { orientation = LinearLayout.VERTICAL }
        scroll = ScrollView(activity).apply { addView(body) }
        host.setContentView(scroll)
        hero = LayoutBoundaryFrame(activity).apply {
            tag = "featured-hero"
            addView(LinearLayout(activity).apply {
                tag = "feature-copy"
                orientation = LinearLayout.VERTICAL
                addView(ImageView(activity))
                for (name in listOf("feature-title", "feature-meta", "feature-description"))
                    addView(TextView(activity).apply { tag = name })
            }, FrameLayout.LayoutParams(-1, -2))
        }
        body.addView(hero, LinearLayout.LayoutParams(-1, 260))
        art = ImageView(activity)
        set("body", body)
        set("scroller", scroll)
        set("focusController", TvFocusController(body, scroll))
        set("theme", ThemeSpec.FLIX)
        set("isHome", true)
        set("featurePage", true)
        set("publicPreview", true)
        set("backdropArt", art)
        set("heroBackdrop", FrameLayout(activity).apply { layoutParams = FrameLayout.LayoutParams(320, 180) })
        set("featureImages", featureJobs)
        set("neighbourImages", neighbourJobs)
        set("imdbWorker", ratingsJobs)
    }

    @After fun tearDown() {
        if (!DeviceLayout.tv) return
        artworkClient.set(ArtworkClient, originalClient)
        ThemeSpec.posterSize = originalPosterSize
        if (::host.isInitialized) host.finish()
    }

    @Test fun shelfMovesBeforeColdBackdropIsReady() {
        shelf(item("above"))
        val selected = item("9", imdb = true)
        val row = shelf(selected)
        shelf(item("below"))
        layout()
        val card = row.getChildAt(0)
        assertTrue(card.requestFocus())
        call("scheduleFeature", selected, card)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(420))
        assertNull(art.drawable)
        assertEquals(2, featureJobs.jobs.size)

        assertEquals(true, call("placeFlixRow", card))
        assertTrue((get("flixScrollTarget") as Int) > 0)
        assertTrue((get("homeScroll") as ValueAnimator).isStarted)
        assertNull(art.drawable)
        assertTrue(fetches.isEmpty())
    }

    @Test fun shelfScrollsInTheFocusCallWhenAnimationsAreOff() {
        shelf(item("above"))
        val row = shelf(item("selected"))
        shelf(item("below"))
        layout()
        val card = row.getChildAt(0)
        assertTrue(card.requestFocus())
        withoutAnimations {
            assertEquals(true, call("placeFlixRow", card))
            val target = get("flixScrollTarget") as Int
            assertTrue(target > 0)
            assertEquals(target, scroll.scrollY)
            assertNull(get("homeScroll"))
        }
    }

    @Test fun myWeTrakrRowRevealsBothEdgesWithoutGlidingWhenAnimationsAreOff() {
        set("isHome", false)
        set("featurePage", false)
        val row = call("horizontalRow", body) as LinearLayout
        val strip = row.parent as TvHorizontalScrollView
        repeat(8) {
            row.addView(View(activity).apply { isFocusableInTouchMode = true }, LinearLayout.LayoutParams(220, 140))
        }
        withoutAnimations {
            layout()
            assertTrue(row.getChildAt(0).requestFocus())
            mainLooper.idle()
            val room = row.paddingLeft
            assertTrue(room > 0)
            assertEquals(0, strip.scrollX)

            fun move(index: Int, right: Boolean, expected: Int) {
                val key = if (right) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                val direction = if (right) View.FOCUS_RIGHT else View.FOCUS_LEFT
                assertFalse(strip.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
                // Complete window navigation for the unhandled arrow.
                val card = row.getChildAt(index)
                assertSame(card, row.findFocus()?.focusSearch(direction))
                assertTrue(card.requestFocus(direction))
                mainLooper.idle()
                assertSame(card, row.findFocus())
                assertEquals(expected, strip.scrollX)
                assertTrue(card.left - room >= strip.scrollX)
                assertTrue(card.right + room <= strip.scrollX + strip.width)
                mainLooper.idleFor(Duration.ofMillis(100))
                strip.computeScroll()
                assertEquals(expected, strip.scrollX)
            }

            for (index in 1..3) move(index, true, 0)
            val forward = row.getChildAt(4).right + room - strip.width
            assertTrue(forward in 1..219)
            move(4, true, forward)
            val next = row.getChildAt(5).right + room - strip.width
            move(5, true, next)
            for (index in 4 downTo 2) move(index, false, next)
            move(1, false, row.getChildAt(1).left - room)
            move(0, false, 0)
        }
    }

    @Test fun horizontalFocusSnapsTheRowAndChangesTheHeroWithAnimationsOff() {
        ThemeSpec.posterSize = "medium"
        val row = call("horizontalRow", body) as LinearLayout
        val strip = row.parent as TvHorizontalScrollView
        val first = MediaItemData("first", "movie", "First")
        val second = MediaItemData("second", "movie", "Second")
        val open: () -> Unit = {}
        for (item in listOf(first, second)) {
            val card = call("resumeCard", item, 0.5, "", "", open) as View
            row.addView(card, LinearLayout.LayoutParams(600, 150))
        }
        val focus = TvFocusController(body, scroll, { call("placeFlixRow", it) == true })
        val observer = android.view.ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> focus.revealCurrent() }
        body.viewTreeObserver.addOnGlobalFocusChangeListener(observer)
        try {
            layout()
            val firstCard = row.getChildAt(0)
            val secondCard = row.getChildAt(1)
            assertTrue(firstCard.requestFocus())

            call("glideRow", strip, 300)
            val running = (get("rowGlides") as Map<*, *>)[strip] as ValueAnimator
            assertTrue(running.isStarted)

            withoutAnimations {
                fun move(key: Int, direction: Int, card: View, selected: MediaItemData, x: Int) {
                    val before = strip.scrollX
                    assertFalse(strip.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)))
                    assertEquals(before, strip.scrollX)
                    // Apply the same focus search the window performs for the unhandled key.
                    val target = requireNotNull(row.findFocus()?.focusSearch(direction))
                    assertSame(card, target)
                    assertTrue(target.requestFocus(direction))
                    assertSame(selected, hero.getTag(R.id.pov_feature_item))
                    assertEquals(x, strip.scrollX)
                    assertNull((get("rowGlides") as Map<*, *>)[strip])
                }
                move(KeyEvent.KEYCODE_DPAD_RIGHT, View.FOCUS_RIGHT, secondCard, second, 600)
                move(KeyEvent.KEYCODE_DPAD_LEFT, View.FOCUS_LEFT, firstCard, first, 0)
                assertFalse(running.isStarted)
            }
        } finally {
            body.viewTreeObserver.removeOnGlobalFocusChangeListener(observer)
        }
    }

    @Test fun heldExpandedStepClearsExistingTranslationsWithAnimationsOff() {
        ThemeSpec.posterSize = "expanded"
        val row = call("horizontalRow", body) as LinearLayout
        val strip = row.parent as TvHorizontalScrollView
        repeat(3) {
            row.addView(View(activity).apply { setTag(R.id.pov_expands, true); setTag(R.id.pov_expand_base, 160) },
                LinearLayout.LayoutParams(160, 150))
        }
        layout()
        call("slideShelf", row, 0, 160)
        val running = (get("shelfSlides") as Map<*, *>)[row] as ValueAnimator
        assertEquals(160f, row.getChildAt(2).translationX, 0f)
        row.setTag(R.id.pov_row_index, 0)
        set("sideHeld", true)

        withoutAnimations {
            assertEquals(true, call("placeFlixRow", row.getChildAt(1)))
            assertEquals(160, strip.scrollX)
            assertFalse(running.isStarted)
            assertNull((get("shelfSlides") as Map<*, *>)[row])
            repeat(row.childCount) { assertEquals(0f, row.getChildAt(it).translationX, 0f) }
        }
    }

    @Test fun expandedTileSetsWidthAndOpacityInTheFocusCallWithAnimationsOff() {
        ThemeSpec.posterSize = "expanded"
        val poster = call("dp", ThemeSpec.FLIX.layout.cardWidthDp) as Int
        val wide = call("expandedWidth") as Int
        val tile = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(poster, 150)
            addView(View(activity))
        }
        val selected = MediaItemData("selected", "movie", "Selected")
        withoutAnimations {
            call("expandTile", tile, selected, true, tile, poster)
            val layer = tile.findViewWithTag<View>("expand-layer")
            assertEquals(wide, tile.layoutParams.width)
            assertEquals(1f, layer.alpha, 0f)
            assertNull(tile.getTag(R.id.pov_expand_anim))

            call("expandTile", tile, selected, false, tile, poster)
            assertEquals(poster, tile.layoutParams.width)
            assertEquals(0f, layer.alpha, 0f)
        }
    }

    @Test fun titleAndHeroTagChangeTogetherAfterTheSlide() {
        val selected = item("new")
        val card = View(activity)
        val title = hero.findViewWithTag<TextView>("feature-title").apply { text = "Old" }
        call("scheduleFeature", selected, card)
        assertEquals("the shelf slides first", "Old", title.text.toString())
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(420))
        assertEquals(selected.title, title.text.toString())
        assertEquals(View.VISIBLE, title.visibility)
        assertSame(selected, hero.getTag(R.id.pov_feature_item))
        assertSame(card, get("homeTrailerFocus"))
    }

    @Test fun cachedBackdropCrossFadesFromTheLastTitleAtFullOpacity() {
        val selected = item("cached")
        call("showFeature", item("old"))
        val old = bitmap()
        art.setImageBitmap(old)
        val cached = bitmap()
        cache().put(key(selected), cached)

        call("showFeature", selected)
        val fade = art.drawable as android.graphics.drawable.TransitionDrawable
        assertSame(old, (fade.getDrawable(0) as BitmapDrawable).bitmap)
        assertSame(cached, (fade.getDrawable(1) as BitmapDrawable).bitmap)
        assertEquals(1f, art.alpha, 0f)
        assertEquals(1, featureJobs.jobs.size)
    }

    @Test fun evictedHomeBackdropReturnsAtFullOpacityWithoutAnotherFetch() {
        val selected = item("cached")
        val cached = bitmap()
        cache().resize(cached.byteCount)
        cache().put(key(selected), cached)
        call("showFeature", selected)
        assertSame(cached, (art.drawable as BitmapDrawable).bitmap)

        cache().put("poster", bitmap())
        assertFalse(cache().snapshot().containsKey(key(selected)))
        call("showFeature", item("other"))
        assertNull(art.drawable)
        val queuedJobs = featureJobs.jobs.size

        call("showFeature", selected)
        assertSame(cached, (art.drawable as BitmapDrawable).bitmap)
        assertEquals(1f, art.alpha, 0f)
        assertEquals(queuedJobs, featureJobs.jobs.size)
    }

    @Test fun uncachedBackdropClearsAndStartsItsFadeWhenTheDecodeArrives() {
        ShadowChoreographer.setPaused(true)
        val old = item("old")
        cache().put(key(old), bitmap())
        call("showFeature", old)
        val selected = item("new")
        call("showFeature", selected)
        assertNull(art.drawable)

        featureJobs.runNext()
        mainLooper.idle()
        assertEquals(listOf(selected.background), fetches)
        assertSame(cache().get(key(selected)), (art.drawable as BitmapDrawable).bitmap)
        assertEquals(0f, art.alpha, 0f)
        assertEquals(400L, art.animate().duration)
        assertTrue(art.hasTransientState())
        val frame = ShadowChoreographer.getFrameDelay()
        repeat(8) { mainLooper.idleFor(frame) }
        assertTrue("Mid-fade alpha was ${art.alpha}", art.alpha > 0f && art.alpha < 1f)
        repeat(20) { mainLooper.idleFor(frame) }
        assertEquals(1f, art.alpha, 0f)
    }

    @Test fun detailsBackdropKeepsItsFadeFromDimmedHomeArt() {
        ShadowChoreographer.setPaused(true)
        val selected = item("details")
        val homeArt = bitmap()
        cache().put(key(selected), homeArt)
        call("showFeature", selected)

        set("isHome", false)
        set("featurePage", false)
        body.removeView(hero)
        call("streamingHero", selected, false, emptyList<MediaItemData>(), false, 0, -1, null)
        assertSame(homeArt, (art.drawable as BitmapDrawable).bitmap)
        assertEquals(0.4f, art.alpha, 0f)

        featureJobs.runNext()
        mainLooper.idle()
        val transition = art.drawable as TransitionDrawable
        assertSame(homeArt, (transition.getDrawable(0) as BitmapDrawable).bitmap)
        assertEquals("backdrop:${selected.background}", art.getTag(R.id.pov_backdrop_key))
        assertEquals(0.4f, art.alpha, 0f)
        assertEquals(300L, art.animate().duration)
        assertTrue(art.hasTransientState())
        val frame = ShadowChoreographer.getFrameDelay()
        repeat(8) { mainLooper.idleFor(frame) }
        assertTrue("Mid-fade alpha was ${art.alpha}", art.alpha > 0.4f && art.alpha < 1f)
        repeat(16) { mainLooper.idleFor(frame) }
        assertEquals(1f, art.alpha, 0f)
    }

    @Test fun lateDecodeCannotReplaceTheNewTitle() {
        val old = item("old")
        call("showFeature", old)
        featureJobs.runNext()
        assertNull(art.drawable)
        val selected = item("new")
        val cached = bitmap()
        cache().put(key(selected), cached)
        call("showFeature", selected)
        mainLooper.idle()
        assertEquals(listOf(old.background), fetches)
        assertSame(cached, (art.drawable as BitmapDrawable).bitmap)
        assertEquals(key(selected), art.getTag(R.id.pov_backdrop_key))
    }

    @Test fun shelfClipAppliesAboveTheCopyAndExemptsTheHero() {
        val layout = CullingLinearLayout(activity, 0).apply { clipChildren = false; shelfClipTop = 12 }
        val shelf = View(activity).apply { setBackgroundColor(Color.RED) }
        val pinned = View(activity).apply { tag = "featured-hero"; setBackgroundColor(Color.BLUE) }
        layout.addView(shelf, LinearLayout.LayoutParams(32, 30))
        layout.addView(pinned, LinearLayout.LayoutParams(12, 12))
        layout.layout(0, 0, 60, 40)
        shelf.layout(0, 0, 32, 30)
        pinned.layout(35, 0, 47, 12)
        val pixels = Bitmap.createBitmap(60, 40, Bitmap.Config.ARGB_8888)
        layout.draw(Canvas(pixels))
        assertEquals(Color.TRANSPARENT, pixels.getPixel(10, 10))
        assertEquals(Color.RED, pixels.getPixel(10, 18))
        assertEquals(Color.BLUE, pixels.getPixel(40, 10))
    }

    @Test fun anEmptyCardShowsItsColourAndASolidPictureHidesIt() {
        val view = FixedSizeImageView(activity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; emptyColor = Color.RED }
        view.layout(0, 0, 20, 30)
        fun pixel(): Int = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }.getPixel(10, 15)
        assertEquals(Color.RED, pixel())
        view.setImageBitmap(Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888))
        assertEquals("a see-through picture keeps the colour under it", Color.RED, pixel())
        view.setImageBitmap(Bitmap.createBitmap(20, 30, Bitmap.Config.RGB_565).apply { eraseColor(Color.BLUE) })
        assertEquals(Color.BLUE, pixel())
        view.setImageDrawable(null)
        assertEquals(Color.RED, pixel())
    }

    /** Wide cards: the last shelf stood alone at the screen's foot, under an empty band. */
    private fun lastShelf(height: Int): List<View> {
        for (name in listOf("first", "above")) shelf(item(name))
        val row = shelf(item("last"))
        body.setPadding(0, 0, 0, 60)
        for (index in 2..3) body.getChildAt(index).layoutParams.height = height
        layout()
        val card = row.getChildAt(0)
        assertTrue(card.requestFocus())
        withoutAnimations { call("placeFlixRow", card) }
        return (1..3).map(body::getChildAt)
    }

    @Test fun lastShelfSharesTheScreenWithTheOneAbove() {
        val (first, above, last) = lastShelf(140)
        val line = 236
        assertEquals(above.top - line, scroll.scrollY)   // where it stood with the shelf above selected
        assertTrue(last.bottom - scroll.scrollY <= 540)
        assertEquals(listOf(0f, 1f, 1f), listOf(first.alpha, above.alpha, last.alpha))
    }

    @Test fun lastShelfStandsAloneWhenBothDontFit() {
        val (first, above, last) = lastShelf(200)
        assertEquals(body.height - 540, scroll.scrollY)
        assertEquals(listOf(0f, 0f, 1f), listOf(first.alpha, above.alpha, last.alpha))
    }

    @Test fun visibleShelfIsOpaqueImmediatelyAndHiddenShelvesStayHidden() {
        shelf(item("above"))
        shelf(item("selected"))
        shelf(item("below"))
        layout()
        val above = body.getChildAt(1)
        val visible = body.getChildAt(2).apply { alpha = 0f }
        val below = body.getChildAt(3).apply { animate().alpha(0.5f).setDuration(160).start() }
        call("fadeShelvesAbove", visible.top, below.top)
        fun checkOpacity() {
            assertEquals(0f, above.alpha, 0f)
            assertEquals(1f, visible.alpha, 0f)
            assertEquals(0f, below.alpha, 0f)
        }
        checkOpacity()
        mainLooper.idleFor(Duration.ofMillis(250))
        checkOpacity()
    }

    @Test fun lookaheadHasBothVerticalAndThreeHorizontalTargetsWithinTheCacheLimit() {
        val above = item("1", imdb = true)
        val below = item("2", imdb = true)
        val previous = item("3", imdb = true)
        val next = item("4", imdb = true)
        val second = item("5", imdb = true)
        shelf(above, item("not-first"))
        val row = shelf(previous, item("selected"), next, second, item("too-far"))
        shelf(below, item("not-first-either"))
        layout()
        val card = row.getChildAt(1)
        assertTrue(card.requestFocus())
        cache().resize(64 * 1024 * 1024)
        call("placeFlixRow", card)
        // The shelf's own titles at once; the rows above and below only when the slide is over (finding them is slow).
        assertEquals(previewKeys(previous, next, second), get("neighbourKeys"))
        mainLooper.idleFor(Duration.ofMillis(750))
        assertEquals(previewKeys(above, below, previous, next, second), get("neighbourKeys"))
        assertEquals(10, neighbourJobs.jobs.size)
        call("placeFlixRow", card)
        assertEquals(10, neighbourJobs.jobs.size)

        // A small memory budget keeps the next two titles in the direction of travel (▶ here) before the rows above and below.
        cache().resize(18 * 1024 * 1024)
        call("placeFlixRow", card)
        assertEquals(previewKeys(next, second), get("neighbourKeys"))
        while (neighbourJobs.jobs.isNotEmpty()) neighbourJobs.runNext()
        assertEquals(setOf(next.background, second.background, logo(next), logo(second)), fetches.toSet())
        assertEquals(4, fetches.size)
    }

    @Test fun eachHomeCardShapeSuppliesIdsToTheExistingRatingsBatch() {
        set("store", SecureStore(activity))
        val selected = item("6", imdb = true)
        val ranked = item("7", imdb = true)
        val resume = item("8", imdb = true)
        val action: () -> Unit = {}
        for (shape in listOf("", "small", "medium", "large", "expanded")) {
            ThemeSpec.posterSize = shape
            val row = LinearLayout(activity)
            val regular = call("tile", selected, null, "", false, null, action) as View
            val rank = call("rankTile", ranked, 1) as View
            val resumeCard = call("resumeCard", resume, 50.0, "", "", action) as View
            for ((card, item) in listOf(regular to selected, rank to ranked, resumeCard to resume)) {
                assertSame("Card shape $shape", item, card.getTag(R.id.pov_tile_item))
                row.addView(card)
            }
            set("activeScores", emptySet<String>())
            set("publicPreview", false)
            call("warmRowScores", row, regular)
            assertEquals("Card shape $shape", setOf(selected.imdbId, ranked.imdbId, resume.imdbId), get("activeScores"))
            set("publicPreview", true)
        }
        assertEquals(5, ratingsJobs.jobs.size)
    }

    @Test fun pendingHeroLayoutCanBeFlushedBeforeItsPostedCallback() {
        layout()
        val copy = hero.findViewWithTag<View>("feature-copy")
        copy.layoutParams = copy.layoutParams.apply { height = 90 }
        hero.flushPendingLayout()
        assertEquals(90, copy.height)
    }

    private fun withoutAnimations(check: () -> Unit) {
        val setDurationScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        setDurationScale.invoke(null, 0f)
        try {
            assertFalse(ValueAnimator.areAnimatorsEnabled())
            check()
        } finally {
            setDurationScale.invoke(null, 1f)
        }
    }

    private fun layout() {
        mainLooper.idle()
        scroll.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.EXACTLY))
        scroll.layout(0, 0, 960, 540)
    }

    private fun shelf(vararg items: MediaItemData): LinearLayout {
        val row = LinearLayout(activity)
        for (item in items) row.addView(View(activity).apply {
            isFocusableInTouchMode = true
            setTag(R.id.pov_tile_item, item)
        }, LinearLayout.LayoutParams(160, -1))
        val strip = HorizontalScrollView(activity).apply {
            isFocusable = false
            isFocusableInTouchMode = false
            addView(row)
        }
        body.addView(strip, LinearLayout.LayoutParams(-1, 200))
        return row
    }

    private fun item(name: String, imdb: Boolean = false) =
        MediaItemData(if (imdb) "tt00000$name" else name, "movie", "Title $name", background = "https://example.invalid/$name")

    private fun bitmap() = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
    private fun key(item: MediaItemData) = "backdrop-corner:${item.background}"
    private fun logo(item: MediaItemData) = "https://images.metahub.space/logo/medium/${item.imdbId}/img"
    private fun previewKeys(vararg items: MediaItemData) = items.flatMap { listOf(key(it), logo(it)) }.toSet()

    @Suppress("UNCHECKED_CAST")
    private fun cache() = get("bitmapCache") as LruCache<String, Bitmap>
    private fun field(name: String) = activity.javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun get(name: String): Any? = field(name).get(activity)
    private fun set(name: String, value: Any) = field(name).set(activity, value)
    private fun call(name: String, vararg args: Any?): Any? = activity.javaClass.declaredMethods
        .single { it.name == name }.apply { isAccessible = true }.invoke(activity, *args)

    private class QueuedExecutor : AbstractExecutorService() {
        val jobs = ArrayDeque<Runnable>()
        private var closed = false

        override fun execute(command: Runnable) { check(!closed); jobs.addLast(command) }
        override fun shutdown() { closed = true }
        override fun shutdownNow(): MutableList<Runnable> {
            shutdown()
            return jobs.toMutableList().also { jobs.clear() }
        }
        override fun isShutdown() = closed
        override fun isTerminated() = closed && jobs.isEmpty()
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = isTerminated

        fun runNext() {
            val job = FutureTask(jobs.removeFirst(), Unit)
            Thread(job).start()
            job.get(5, TimeUnit.SECONDS)
        }
    }
}
