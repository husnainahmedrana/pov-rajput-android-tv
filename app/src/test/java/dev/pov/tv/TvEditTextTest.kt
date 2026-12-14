package dev.pov.tv

import android.app.Activity
import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TvEditTextTest {
    private lateinit var activity: Activity
    private val center = KeyEvent.KEYCODE_DPAD_CENTER
    private val ime get() = shadowOf(activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)

    @Before fun setUp() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    }

    @After fun tearDown() {
        activity.finish()
    }

    @Test fun `blank TV field consumes Center down and repeats and opens the keyboard on release`() {
        val field = field(openOnCenter = true)
        assertFalse(ime.isSoftInputVisible)
        assertTrue(field.dispatchKeyEventPreIme(centerEvent(KeyEvent.ACTION_DOWN)))
        assertTrue(field.dispatchKeyEventPreIme(centerEvent(KeyEvent.ACTION_DOWN, repeat = 1)))
        assertFalse(ime.isSoftInputVisible)

        assertTrue(field.dispatchKeyEventPreIme(centerEvent(KeyEvent.ACTION_UP)))
        assertTrue(ime.isSoftInputVisible)
        assertEquals("", field.text.toString())
        assertFalse(field.dispatchKeyEventPreIme(centerEvent(KeyEvent.ACTION_UP)))
    }

    @Test fun `canceled Center does not open the keyboard`() {
        val field = field(openOnCenter = true)
        assertTrue(field.dispatchKeyEventPreIme(centerEvent(KeyEvent.ACTION_DOWN)))
        val canceled = KeyEvent.changeFlags(centerEvent(KeyEvent.ACTION_UP), KeyEvent.FLAG_CANCELED)
        assertTrue(field.dispatchKeyEventPreIme(canceled))
        assertFalse(ime.isSoftInputVisible)
    }

    @Test fun `other fields and Enter keep normal key dispatch`() {
        val standardField = field(openOnCenter = false)
        assertFalse(standardField.dispatchKeyEventPreIme(centerEvent(KeyEvent.ACTION_DOWN)))
        assertFalse(standardField.dispatchKeyEventPreIme(centerEvent(KeyEvent.ACTION_UP)))

        val tmdbField = field(openOnCenter = true)
        assertFalse(tmdbField.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertFalse(tmdbField.dispatchKeyEventPreIme(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        assertFalse(ime.isSoftInputVisible)
    }

    private fun field(openOnCenter: Boolean) = TvEditText(activity, openOnCenter).apply {
        setSingleLine()
        activity.setContentView(this)
        requestFocus()
    }

    private fun centerEvent(action: Int, repeat: Int = 0) = KeyEvent(100L, 110L, action, center, repeat)
}
