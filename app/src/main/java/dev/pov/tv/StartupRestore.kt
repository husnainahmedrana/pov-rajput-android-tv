package dev.pov.tv

/**
 * What a rebuilt MainActivity (a language change calls recreate()) takes from its saved state.
 * Pure so a unit test can pin it: Settings comes back in Settings, and an update version the
 * viewer dismissed with Later is not offered again in the same session — a newer version is.
 */
internal object StartupRestore {
    const val KEY_DESTINATION = "pov.restore_destination"
    const val KEY_DISMISSED_UPDATE = "pov.dismissed_update_version"

    /** Only Settings is restored; every other page is rebuilt from Home as before. */
    fun destinationToRestore(saved: String?): String = if (saved == "settings") "settings" else "home"

    fun shouldShowUpdate(enabled: Boolean, latestVersion: String?, dismissedVersion: String?): Boolean =
        enabled && !latestVersion.isNullOrBlank() && latestVersion != dismissedVersion
}
