package dev.pov.tv

import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Native attached views: focus must remain on a visible action across several screens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w960dp-h540dp-land-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class TvFocusControllerTest {
    private lateinit var activity: Activity
    private lateinit var scroll: ScrollView
    private lateinit var body: LinearLayout
    private lateinit var controller: TvFocusController

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
        scroll = ScrollView(activity).apply {
            isFillViewport = true
            isVerticalFadingEdgeEnabled = false
        }
        body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body, android.widget.FrameLayout.LayoutParams(-1, -2))
        activity.setContentView(scroll)
        controller = TvFocusController(body, scroll)
        rebuild()
        shadowOf(Looper.getMainLooper()).idle()
        layout()
    }

    @After fun cleanup() { activity.finish(); shadowOf(Looper.getMainLooper()).idle() }

    @Test fun `scroll containers cannot become invisible remote selections`() {
        assertFalse(scroll.isFocusable)
        assertFalse(scroll.isFocusableInTouchMode)
        assertFalse(body.isFocusable)
        assertEquals(ViewGroup.FOCUS_AFTER_DESCENDANTS, scroll.descendantFocusability)
        assertTrue(controller.first())
        assertSelected(0)
        assertNotSame(scroll, body.findFocus())
        assertNotSame(body, body.findFocus())
    }

    @Test fun `down and up always select an actual visible leaf across thirty episode actions`() {
        controller.reset()
        assertTrue(controller.first())
        assertSelected(0)
        for (index in 1 until 30) {
            assertTrue(controller.move(View.FOCUS_DOWN))
            assertSelected(index)
        }
        assertTrue("Traversal must have moved through several screen heights", scroll.scrollY > scroll.height * 4)
        val bottomScroll = scroll.scrollY
        assertTrue(controller.move(View.FOCUS_DOWN))
        assertSelected(29)
        assertEquals("Down at the last action must not scroll into empty space", bottomScroll, scroll.scrollY)
        for (index in 28 downTo 0) {
            assertTrue(controller.move(View.FOCUS_UP))
            assertSelected(index)
        }
        val topScroll = scroll.scrollY
        assertTrue(controller.move(View.FOCUS_UP))
        assertSelected(0)
        assertEquals(topScroll, scroll.scrollY)
    }

    @Test fun `snapshot restores the selected episode and viewport after rebuilding child views`() {
        controller.reset(); controller.first()
        repeat(18) { controller.move(View.FOCUS_DOWN) }
        val oldSelection = body.findFocus()
        val snapshot = controller.capture()
        assertEquals("episode:18", snapshot.key)
        assertTrue(snapshot.scrollY > 0)
        rebuild(); layout()
        assertTrue(controller.restore(snapshot))
        assertSelected(18)
        assertNotSame("Restoration must identify the rebuilt action by its stable key", oldSelection, body.findFocus())
        assertEquals(snapshot.scrollY, scroll.scrollY)
    }

    @Test fun `a removed action does not masquerade as a successful restored selection`() {
        assertFalse(controller.restore(TvFocusSnapshot("episode:removed", 500)))
        controller.reset()
        assertTrue(controller.first())
        assertSelected(0)
    }

    @Test fun `snapshot restores the second copy when two rows share a title and a card`() {
        body.removeAllViews()
        posterRow("shared")
        val secondRow = posterRow("shared")
        layout()
        assertTrue(secondRow.getChildAt(0).requestFocus())
        val snapshot = controller.capture()
        assertEquals("shared:0", snapshot.key)
        assertEquals(1, snapshot.occurrence)

        // Back to a Home that is still loading: only the first twin row exists, so restore must wait
        // instead of settling on that row's copy of the same card.
        body.removeAllViews()
        val rebuiltFirstRow = posterRow("shared")
        layout()
        assertFalse(controller.restore(snapshot))

        val rebuiltSecondRow = posterRow("shared")
        layout()
        assertTrue(controller.restore(snapshot))
        assertSame("Back must return to the second row, not the first row with the same card", rebuiltSecondRow.getChildAt(0), body.findFocus())
        assertNotSame(rebuiltFirstRow.getChildAt(0), body.findFocus())
    }

    @Test fun `first returns to the second copy of a duplicated card`() {
        body.removeAllViews()
        val firstRow = posterRow("shared")
        val secondRow = posterRow("shared")
        layout(); controller.reset()
        assertTrue(firstRow.getChildAt(0).requestFocus())
        assertTrue(controller.move(View.FOCUS_DOWN))
        assertSame(secondRow.getChildAt(0), body.findFocus())
        assertTrue(controller.first())
        assertSame("first must re-select the copy that was left, not the first copy with that key", secondRow.getChildAt(0), body.findFocus())
    }

    @Test fun `last episode remains reachable and is revealed above an overlapping mini player`() {
        body.setPadding(0, 0, 0, 96)
        val obstruction = Rect()
        controller = TvFocusController(body, scroll) { obstruction }
        layout()
        val viewport = Rect()
        assertTrue(scroll.getGlobalVisibleRect(viewport))
        obstruction.set(viewport.right - 150, viewport.top + 100, viewport.right, viewport.bottom)
        controller.first()
        repeat(29) { controller.move(View.FOCUS_DOWN) }
        assertSelected(29)
        val selectedBounds = Rect()
        assertTrue(body.getChildAt(29).getGlobalVisibleRect(selectedBounds))
        assertTrue("The selected episode must be visible above the mini player", selectedBounds.bottom <= obstruction.top)
    }

    @Test fun `first poster always reaches adjacent headers and headers enter the first poster`() {
        body.removeAllViews()
        body.addView(TextView(activity).apply { text = "Page title" }, LinearLayout.LayoutParams(-1, 90))
        val hero = focusButton("hero")
        body.addView(hero, LinearLayout.LayoutParams(400, 48))
        val firstHeader = focusButton("shelf:one"); body.addView(firstHeader, LinearLayout.LayoutParams(-1, 48))
        val firstRow = posterRow("one")
        val secondHeader = focusButton("shelf:two"); body.addView(secondHeader, LinearLayout.LayoutParams(-1, 48))
        val secondRow = posterRow("two")
        layout(); controller.reset(); controller.first()
        assertSame(hero, body.findFocus())
        controller.move(View.FOCUS_DOWN); assertSame(firstHeader, body.findFocus())
        controller.move(View.FOCUS_DOWN); assertSame(firstRow.getChildAt(0), body.findFocus())
        controller.move(View.FOCUS_DOWN); assertSame(secondHeader, body.findFocus())
        controller.move(View.FOCUS_DOWN); assertSame(secondRow.getChildAt(0), body.findFocus())
        controller.move(View.FOCUS_UP); assertSame(secondHeader, body.findFocus())
        controller.move(View.FOCUS_UP); assertSame(firstRow.getChildAt(0), body.findFocus())
        controller.move(View.FOCUS_UP); assertSame(firstHeader, body.findFocus())
        controller.move(View.FOCUS_UP); assertSame(hero, body.findFocus())
        assertEquals(0, scroll.scrollY)
    }
    @Test fun `every tab reveals its nonfocusable heading when the first control is reached`() {
        for (tab in listOf("Movies", "Shows", "Anime", "Library", "WeTrakr", "Settings")) {
            body.removeAllViews()
            body.addView(TextView(activity).apply { text = tab }, LinearLayout.LayoutParams(-1, 110))
            repeat(12) { body.addView(focusButton("$tab:$it"), LinearLayout.LayoutParams(-1, 48)) }
            layout(); controller.reset(); controller.first()
            repeat(11) { controller.move(View.FOCUS_DOWN) }
            check(scroll.scrollY > 0)
            repeat(11) { controller.move(View.FOCUS_UP) }
            assertSame(body.getChildAt(1), body.findFocus())
            assertEquals("$tab must reveal its heading", 0, scroll.scrollY)
        }
    }
    @Test fun `grid keeps a column while shelf entry never inherits that column`() {
        body.removeAllViews()
        val first = posterRow("grid-one").apply { tag = "media-grid-row" }
        val second = posterRow("grid-two").apply { tag = "media-grid-row" }
        val header = focusButton("shelf:after-grid"); body.addView(header, LinearLayout.LayoutParams(-1, 48))
        val shelf = posterRow("shelf")
        layout(); first.getChildAt(2).requestFocus()
        controller.move(View.FOCUS_DOWN); assertSame(second.getChildAt(2), body.findFocus())
        controller.move(View.FOCUS_DOWN); assertSame(header, body.findFocus())
        controller.move(View.FOCUS_DOWN); assertSame(shelf.getChildAt(0), body.findFocus())
    }
    @Test fun `up from first search result returns above the split instead of the last category`() {
        body.removeAllViews()
        // Above the split: a mic button and the wide field, one horizontal row (Search's top bar).
        val top = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val mic = focusButton("mic"); val field = focusButton("field")
        top.addView(mic, LinearLayout.LayoutParams(60, 46))
        top.addView(field, LinearLayout.LayoutParams(400, 46))
        body.addView(top, LinearLayout.LayoutParams(-1, 46))
        // The split: categories left, results right, each scrolling in its own column (Search).
        val split = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val cats = listOf("cat:popular", "cat:shows", "cat:western").map(::focusButton)
        cats.forEach { list.addView(it, LinearLayout.LayoutParams(180, 40)) }
        val listScroll = ScrollView(activity).apply { isFocusable = false; addView(list) }
        split.addView(listScroll, LinearLayout.LayoutParams(180, -1))
        val grid = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val firstRow = LinearLayout(activity).apply { tag = "media-grid-row" }
        val secondRow = LinearLayout(activity).apply { tag = "media-grid-row" }
        repeat(5) { firstRow.addView(focusButton("result0:$it"), LinearLayout.LayoutParams(130, 110)) }
        repeat(5) { secondRow.addView(focusButton("result1:$it"), LinearLayout.LayoutParams(130, 110)) }
        grid.addView(firstRow); grid.addView(secondRow)
        val gridScroll = ScrollView(activity).apply { isFocusable = false; addView(grid) }
        split.addView(gridScroll, LinearLayout.LayoutParams(-1, -1))
        body.addView(split, LinearLayout.LayoutParams(-1, 320))
        layout(); controller.reset()
        // The reported path: field, Down to Popular Movies, Right to the first result, Up once.
        field.requestFocus(); assertSame(field, body.findFocus())
        controller.move(View.FOCUS_DOWN); assertSame(cats[0], body.findFocus())
        controller.move(View.FOCUS_RIGHT); assertSame(firstRow.getChildAt(0), body.findFocus())
        controller.move(View.FOCUS_RIGHT); controller.move(View.FOCUS_RIGHT)
        assertSame(firstRow.getChildAt(2), body.findFocus())
        // Inside the grid the column is kept both ways.
        controller.move(View.FOCUS_DOWN); assertSame(secondRow.getChildAt(2), body.findFocus())
        controller.move(View.FOCUS_UP); assertSame(firstRow.getChildAt(2), body.findFocus())
        // Up from the first row crosses above the split to the field under it, never to Western.
        controller.move(View.FOCUS_UP); assertSame(field, body.findFocus())
    }

    @Test fun `guide down and up keep the selected time in the neighbouring row`() {
        body.removeAllViews()
        val first = guideRow("guide:0", longArrayOf(0, 30, 60, 90))
        val second = guideRow("guide:1", longArrayOf(0, 45, 90))
        layout()
        // The move MainActivity makes: the controller picks the row, this picks the time within it.
        fun move(direction: Int): Boolean = controller.move(direction) { focused, target ->
            val time = (focused.tag as? String)?.substringAfterLast(':')?.toLongOrNull()
            val cells = target.parent as? ViewGroup
            if (time == null || cells == null) null else guideCellAtTime((0 until cells.childCount).map(cells::getChildAt), time)
        }
        first.getChildAt(2).requestFocus()
        assertTrue(move(View.FOCUS_DOWN))
        assertSame("Down must land on the programme on at 60, not the first or same-index programme", second.getChildAt(1), body.findFocus())
        assertTrue(move(View.FOCUS_UP))
        assertSame("Up must land back on the programme on at 45", first.getChildAt(1), body.findFocus())
        val secondCells = (0 until second.childCount).map(second::getChildAt)
        assertNull(guideCellAtTime(secondCells, -1))
        assertSame(second.getChildAt(2), guideCellAtTime(secondCells, 120))
    }
    private fun guideRow(prefix: String, starts: LongArray): LinearLayout {
        val row = LinearLayout(activity)
        starts.forEach { row.addView(focusButton("$prefix:$it"), LinearLayout.LayoutParams(130, 48)) }
        body.addView(row, LinearLayout.LayoutParams(-1, 48))
        return row
    }

    @Test fun `right past the last hero action stays put instead of landing on the shelf below`() {
        body.removeAllViews()
        val actions = LinearLayout(activity)
        val play = focusButton("hero:play"); val more = focusButton("hero:more"); val myList = focusButton("hero:my-list")
        listOf(play, more, myList).forEach { actions.addView(it, LinearLayout.LayoutParams(110, 38).apply { rightMargin = 12 }) }
        body.addView(actions, LinearLayout.LayoutParams(-1, 38))
        posterRow("shelf")
        layout(); controller.reset(); controller.first()
        assertSame(play, body.findFocus())
        assertSame(more, controller.next(View.FOCUS_RIGHT))
        assertTrue(controller.move(View.FOCUS_RIGHT)); assertSame(more, body.findFocus())
        assertTrue(controller.move(View.FOCUS_RIGHT)); assertSame(myList, body.findFocus())
        assertNull("Right past the last hero action must have no target on its line", controller.next(View.FOCUS_RIGHT))
        assertTrue(controller.move(View.FOCUS_RIGHT)); assertSame(myList, body.findFocus())
        assertTrue(controller.move(View.FOCUS_LEFT)); assertSame(more, body.findFocus())
    }
    private fun focusButton(value: String) = Button(activity).apply {
        text = value; tag = value; isFocusable = true; isFocusableInTouchMode = true
    }
    private fun posterRow(key: String): LinearLayout {
        val row = LinearLayout(activity)
        repeat(4) { row.addView(focusButton("$key:$it"), LinearLayout.LayoutParams(130, 110)) }
        body.addView(android.widget.HorizontalScrollView(activity).apply { isFocusable = false; addView(row) }, LinearLayout.LayoutParams(-1, 110))
        return row
    }

    private fun rebuild() {
        body.removeAllViews()
        repeat(30) { index ->
            body.addView(Button(activity).apply {
                text = "Episode ${index + 1}"
                tag = "episode:$index"
                isFocusable = true; isFocusableInTouchMode = true; isClickable = true
                setOnFocusChangeListener { _, focused ->
                    setBackgroundColor(if (focused) Color.CYAN else Color.DKGRAY)
                    setTextColor(if (focused) Color.BLACK else Color.WHITE)
                }
            }, LinearLayout.LayoutParams(-1, 48))
        }
    }

    private fun layout() {
        scroll.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY))
        scroll.layout(0, 0, 600, 180)
    }

    private fun assertSelected(index: Int) {
        val selected = body.findFocus()
        assertSame("Episode $index should own the visible selection", body.getChildAt(index), selected)
        assertTrue(controller.hasVisibleLeafFocus())
        assertTrue(selected!!.isFocusable)
        val bounds = Rect()
        selected.getDrawingRect(bounds)
        body.offsetDescendantRectToMyCoords(selected, bounds)
        assertTrue("Selected action top must be inside the viewport", bounds.top >= scroll.scrollY)
        assertTrue("Selected action bottom must be inside the viewport", bounds.bottom <= scroll.scrollY + scroll.height)
    }
}
