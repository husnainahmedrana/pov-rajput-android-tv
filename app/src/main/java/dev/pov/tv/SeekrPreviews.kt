package dev.pov.tv

import android.content.Context

/** Seek-bar thumbnails from Seekr (seekr.tv): ready-made previews for many movies and shows, with the viewer's own API key. */
internal class SeekrPreferences(private val context: Context) {
    private val prefs = context.getSharedPreferences("pov_seek_previews", Context.MODE_PRIVATE)
    /**
     * On by default, except on 32-bit and low-RAM devices ([DeviceMemory.lowEnd]). There it is also switched off once
     * (0.4.40) for viewers who had it on, as it could make Nabrio close mid-film; turning it on again afterwards stays.
     */
    var enabled: Boolean
        get() {
            if (DeviceMemory.lowEnd(context) && !prefs.getBoolean(LOW_END_RESET, false))
                prefs.edit().putBoolean("seekr", false).putBoolean(LOW_END_RESET, true).apply()
            return prefs.getBoolean("seekr", !DeviceMemory.lowEnd(context))
        }
        set(value) = prefs.edit().putBoolean("seekr", value).apply()

    companion object {
        /** Set once Seekr was switched off on a low-end device (see [enabled]). */
        private const val LOW_END_RESET = "seekr_low_end_off_0440"
        /** SecureStore key for the viewer's Seekr API key. */
        const val KEY = "seek_previews.seekr_key"
        const val TAG = "Seekr"
    }
}
