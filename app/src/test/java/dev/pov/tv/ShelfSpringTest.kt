package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfSpringTest {
    private val end = ShelfSpring.TIME_MS / 1000f

    @Test fun `it goes from rest to its place without passing it`() {
        val spring = ShelfSpring(0f, 318f)
        assertEquals(0f, spring.at(0f), 0f); assertEquals(0f, spring.speedAt(0f), 0.01f)
        val places = (0..60).map { spring.at(it / 100f) }
        assertEquals(places.sorted(), places)
        assertTrue(places.last() in 317f..318f)
    }

    @Test fun `a second press carries on at the same place and speed`() {
        val first = ShelfSpring(0f, 318f)
        val second = ShelfSpring(first.at(0.1f), 636f, first.speedAt(0.1f))
        assertEquals(first.at(0.1f), second.at(0f), 0.01f)
        assertEquals(first.speedAt(0.1f), second.speedAt(0f), 0.5f)
        assertEquals(636f, second.at(end), 3f)
    }
}
