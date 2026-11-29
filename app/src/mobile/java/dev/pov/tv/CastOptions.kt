package dev.pov.tv

import android.content.Context
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.framework.CastOptions as GoogleCastOptions
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.NotificationOptions

/** Google Cast setup: the standard media receiver every Chromecast and Google TV has, with notification controls. */
class CastOptions : OptionsProvider {
    override fun getCastOptions(context: Context): GoogleCastOptions {
        val notification = NotificationOptions.Builder().setTargetActivityClassName(MainActivity::class.java.name).build()
        val media = CastMediaOptions.Builder().setNotificationOptions(notification).build()
        return GoogleCastOptions.Builder()
            .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
            .setCastMediaOptions(media)
            .setStopReceiverApplicationWhenEndingSession(true)
            .build()
    }

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}
