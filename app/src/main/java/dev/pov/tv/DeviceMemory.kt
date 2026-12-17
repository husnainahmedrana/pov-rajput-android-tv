package dev.pov.tv

import android.app.ActivityManager
import android.content.Context

/**
 * Devices where memory-hungry extras (Seekr's preview sheets, built-in previews) are off by default.
 *
 * A 32-bit app has about 3 GB of address space whatever the RAM: the TCL (and the Shield, whose Android is 32-bit only)
 * closed mid-film with Seekr's sheets (~150–200 MB native) on top of the read-ahead (2026-12-17). Android's own
 * low-RAM flag covers the smallest devices.
 */
internal object DeviceMemory {
    fun lowEnd(context: Context): Boolean = !is64Bit() ||
        runCatching { (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice }.getOrDefault(false)

    private fun is64Bit(): Boolean = runCatching { android.os.Process.is64Bit() }.getOrDefault(true)
}
