package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Test

/** The links page's counts: a list without a single instant link once left the page empty. */
class AddAfterFirstTest {
    private fun counts(vararg start: String) = start.toMutableList().also { list -> addAfterFirst(list, listOf("debrid", "usenet")) { it == "instant" } }

    @Test fun `the kinds follow the instant count`() = assertEquals(listOf("instant", "debrid", "usenet", "torbox"), counts("instant", "torbox"))
    @Test fun `without an instant link they come first`() = assertEquals(listOf("debrid", "usenet", "torbox"), counts("torbox"))
    @Test fun `an empty list works too`() = assertEquals(listOf("debrid", "usenet"), counts())
}
