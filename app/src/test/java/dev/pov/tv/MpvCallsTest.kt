package dev.pov.tv

import java.util.Collections
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MpvCallsTest {
    @Test fun aBusyMpvNeverHoldsUpTheCallerAndTheOrderStays() {
        val calls = MpvCalls {}
        val free = CountDownLatch(1)
        val done = Collections.synchronizedList(ArrayList<Int>())
        calls.run { free.await(); done += 1 }
        calls.run { done += 2 }
        calls.run { done += 3 }
        assertFalse(calls.await(50))
        assertTrue(calls.heldMs >= 40)
        assertTrue(done.isEmpty())
        free.countDown()
        assertTrue(calls.await(5_000))
        assertEquals(listOf(1, 2, 3), done)
    }

    @Test fun aFailedCallDoesNotStopTheNext() {
        val failures = Collections.synchronizedList(ArrayList<Throwable>())
        val calls = MpvCalls { failures += it }
        var ran = false
        calls.run { error("no") }
        calls.run { ran = true }
        assertTrue(calls.await(5_000))
        assertTrue(ran)
        assertEquals(1, failures.size)
    }
}
