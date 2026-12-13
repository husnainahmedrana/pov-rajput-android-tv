package dev.pov.tv

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartOverTest {
    private val siloE7 = "tt14688458:2:7"
    private val siloE8 = "tt14688458:2:8"

    @Test fun `armed Start over applies only to the title it was picked for`() {
        val startOver = StartOver()
        startOver.arm(siloE7)
        assertTrue(startOver.appliesTo(siloE7))
        assertFalse(startOver.appliesTo(siloE8))
        assertFalse(startOver.appliesTo(null))
    }

    @Test fun `leaving the link list without picking cancels Start over`() {
        val startOver = StartOver()
        startOver.arm(siloE7)
        startOver.cancel()
        assertFalse(startOver.appliesTo(siloE7))
    }

    @Test fun `cancelling with nothing armed is harmless and Start over can be armed again`() {
        val startOver = StartOver()
        startOver.cancel()
        assertFalse(startOver.appliesTo(siloE7))
        startOver.arm(siloE7)
        assertTrue(startOver.appliesTo(siloE7))
    }

    @Test fun `arming another title replaces the previous one`() {
        val startOver = StartOver()
        startOver.arm(siloE7)
        startOver.arm(siloE8)
        assertFalse(startOver.appliesTo(siloE7))
        assertTrue(startOver.appliesTo(siloE8))
    }
}
