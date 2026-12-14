package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupRestoreTest {
    @Test fun `a rebuild from Settings restores Settings, everything else starts at Home`() {
        assertEquals("settings", StartupRestore.destinationToRestore("settings"))
        assertEquals("home", StartupRestore.destinationToRestore(null))
        assertEquals("home", StartupRestore.destinationToRestore(""))
        assertEquals("home", StartupRestore.destinationToRestore("home"))
        assertEquals("home", StartupRestore.destinationToRestore("live"))
    }

    @Test fun `the dismissed version is not offered again, a newer one still is`() {
        assertTrue(StartupRestore.shouldShowUpdate(true, "0.4.36", null))
        assertTrue(StartupRestore.shouldShowUpdate(true, "0.4.36", ""))
        assertFalse(StartupRestore.shouldShowUpdate(true, "0.4.36", "0.4.36"))
        // Later on 0.4.36 must not silence a later release: the check itself is not disabled.
        assertTrue(StartupRestore.shouldShowUpdate(true, "0.4.37", "0.4.36"))
    }

    @Test fun `no version, a blank version or updates turned off never shows`() {
        assertFalse(StartupRestore.shouldShowUpdate(true, null, null))
        assertFalse(StartupRestore.shouldShowUpdate(true, "", null))
        assertFalse(StartupRestore.shouldShowUpdate(false, "0.4.36", null))
    }

    @Test fun `the version is compared as offered, suffix included`() {
        assertFalse(StartupRestore.shouldShowUpdate(true, "0.4.36-rajput", "0.4.36-rajput"))
        assertTrue(StartupRestore.shouldShowUpdate(true, "0.4.36", "0.4.36-rajput"))
    }
}
