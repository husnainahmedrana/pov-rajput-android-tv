package dev.pov.tv

/**
 * What a rebuilt MainActivity (a language change calls recreate()) takes from its saved state.
 * Pure so a unit test can pin it: Settings comes back in Settings, and an update version the
 * viewer dismissed with Later is not offered again in the same session — a newer version is.
 */
internal object StartupRestore {
    const val KEY_DESTINATION = "pov.restore_destination"
    const val KEY_DISMISSED_UPDATE = "pov.dismissed_update_version"

    const val KEY_LIVE_SOURCE = "pov.restore_live_source"
    const val KEY_LIVE_CHANNEL = "pov.restore_live_channel"

    /**
     * Settings and Live TV are restored; every other page is rebuilt from Home as before. Live TV: Android may close
     * the page behind a full-screen channel on a low-memory box, and Back must find Live TV with the channel playing on.
     */
    fun destinationToRestore(saved: String?): String = when (saved) { "settings", "live" -> saved; else -> "home" }

    fun shouldShowUpdate(enabled: Boolean, latestVersion: String?, dismissedVersion: String?): Boolean =
        enabled && !latestVersion.isNullOrBlank() && latestVersion != dismissedVersion
}
