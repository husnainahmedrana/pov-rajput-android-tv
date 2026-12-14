package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RebufferGuardTest {
    // One hour: 100 Mbit/s is 45 GB, 80 is 36 GB, a common 25 Mbit/s title is 11.25 GB.
    private val hourUs = 3_600_000_000L
    private val highSize = 45_000_000_000L
    private val commonSize = 11_250_000_000L

    @Test fun `average bitrate comes from size and timeline duration`() {
        assertEquals(100_000_000L, RebufferGuard.averageBitrateBps(highSize, hourUs))
        assertEquals(80_000_000L, RebufferGuard.averageBitrateBps(36_000_000_000L, hourUs))
        assertEquals(25_000_000L, RebufferGuard.averageBitrateBps(commonSize, hourUs))
    }

    @Test fun `unknown size or length has no measured bitrate`() {
        assertNull(RebufferGuard.averageBitrateBps(null, hourUs))
        assertNull(RebufferGuard.averageBitrateBps(0L, hourUs))
        assertNull(RebufferGuard.averageBitrateBps(highSize, 0L))
        assertNull(RebufferGuard.averageBitrateBps(highSize, -1L))
        assertEquals(Long.MAX_VALUE, RebufferGuard.averageBitrateBps(Long.MAX_VALUE, hourUs))
    }

    @Test fun `eighty megabits is the high-bitrate threshold`() {
        assertTrue(RebufferGuard.isHighBitrate(36_000_000_000L, hourUs))
        assertFalse(RebufferGuard.isHighBitrate(commonSize, hourUs))
        assertFalse(RebufferGuard.isHighBitrate(null, hourUs))
    }

    @Test fun `high bitrate starts at six seconds only on a long high-bitrate file`() {
        assertEquals(6_000L, RebufferGuard.highBitrateStartTargetMs(highSize, hourUs, RebufferGuard.HIGH_BITRATE_START_MS))
        // Common 25 Mbit/s title, unknown size/length, a file too short for the target, and disabled: delegate decides.
        assertEquals(0L, RebufferGuard.highBitrateStartTargetMs(commonSize, hourUs, 6_000L))
        assertEquals(0L, RebufferGuard.highBitrateStartTargetMs(null, hourUs, 6_000L))
        assertEquals(0L, RebufferGuard.highBitrateStartTargetMs(highSize, 0L, 6_000L))
        assertEquals(0L, RebufferGuard.highBitrateStartTargetMs(62_500_000L, 5_000_000L, 6_000L))
        assertEquals(0L, RebufferGuard.highBitrateStartTargetMs(highSize, hourUs, 0L))
    }

    @Test fun `high bitrate rebuilds a ten to twelve second cushion`() {
        assertEquals(10_000L, RebufferGuard.effectiveCushionMs(1, highSize, hourUs))
        assertEquals(12_000L, RebufferGuard.effectiveCushionMs(2, highSize, hourUs))
        assertEquals(12_000L, RebufferGuard.effectiveCushionMs(5, highSize, hourUs))
        // The cushion never exceeds a short file's length (8 s at 100 Mbit/s here).
        assertEquals(8_000L, RebufferGuard.effectiveCushionMs(3, 100_000_000L, 8_000_000L))
    }

    @Test fun `ordinary files keep the usual cushion`() {
        assertEquals(4_000L, RebufferGuard.cushionMs(0))
        assertEquals(6_000L, RebufferGuard.cushionMs(1))
        assertEquals(8_000L, RebufferGuard.cushionMs(2))
        assertEquals(10_000L, RebufferGuard.cushionMs(3))
        assertEquals(6_000L, RebufferGuard.effectiveCushionMs(1, commonSize, hourUs))
        assertEquals(8_000L, RebufferGuard.effectiveCushionMs(2, null, hourUs))
        assertEquals(6_000L, RebufferGuard.effectiveCushionMs(1, highSize, 0L))
    }
}
