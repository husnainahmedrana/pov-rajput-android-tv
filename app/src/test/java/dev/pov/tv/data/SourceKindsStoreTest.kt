package dev.pov.tv.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SourceKindsStoreTest {

    @Test fun `kinds are remembered per provider and title, and only kinds with a switch`() {
        val store = SourceKindsStore(RuntimeEnvironment.getApplication())
        store.remember("roundtrip-p", "tt1111111:2:8", setOf(SourceKinds.USENET))
        store.remember("roundtrip-p", "tt2222222", setOf(SourceKinds.USENET, SourceKinds.DIRECT, SourceKinds.IPTV))
        assertEquals(setOf(SourceKinds.USENET), store.seen("roundtrip-p", "tt1111111:2:8"))
        assertEquals(setOf(SourceKinds.USENET, SourceKinds.DIRECT), store.seen("roundtrip-p", "tt2222222"))
        assertNull(store.seen("roundtrip-p", "tt3333333"))
        assertNull(store.seen("roundtrip-q", "tt1111111:2:8"))
        // A later answer for the same title replaces what it gave before.
        store.remember("roundtrip-p", "tt1111111:2:8", setOf(SourceKinds.DEBRID))
        assertEquals(setOf(SourceKinds.DEBRID), store.seen("roundtrip-p", "tt1111111:2:8"))
    }

    @Test fun `a title that only gave kinds without a switch remembers nothing`() {
        val store = SourceKindsStore(RuntimeEnvironment.getApplication())
        store.remember("iptvonly-p", "tt1111111", setOf(SourceKinds.IPTV))
        assertNull(store.seen("iptvonly-p", "tt1111111"))
    }

    @Test fun `only the newest max provider and title pairs are kept`() {
        val store = SourceKindsStore(RuntimeEnvironment.getApplication(), max = 3)
        (1..5).forEach { store.remember("capped-p", "tt000000$it", setOf(SourceKinds.DEBRID)) }
        assertNull(store.seen("capped-p", "tt0000001"))
        assertNull(store.seen("capped-p", "tt0000002"))
        assertEquals(setOf(SourceKinds.DEBRID), store.seen("capped-p", "tt0000003"))
        assertEquals(setOf(SourceKinds.DEBRID), store.seen("capped-p", "tt0000004"))
        assertEquals(setOf(SourceKinds.DEBRID), store.seen("capped-p", "tt0000005"))
    }
}
