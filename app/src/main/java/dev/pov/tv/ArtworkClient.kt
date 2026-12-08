package dev.pov.tv

import android.content.Context
import android.util.Log
import okhttp3.Cache
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Posters, backdrops and logos. HTTP/2 multiplexes every image to one server over a single connection, so a
 * screen of cards waits for the server once instead of once per card, and the disk cache serves repeat visits.
 * Account and catalog requests keep using [dev.pov.tv.data.Net]; nothing with credentials goes through here.
 */
internal object ArtworkClient {
    private const val CACHE_BYTES = 150L * 1024 * 1024
    @Volatile private var client: OkHttpClient? = null
    @Volatile private var logTimings = false
    // A 404/410 from the public title-logo service settles the text fallback for a short revisit.
    private val missingLogos = android.util.LruCache<String, Long>(100)
    fun missingPublicLogo(address: String) =
        (missingLogos.get(address) ?: 0L) > android.os.SystemClock.elapsedRealtime()

    fun init(context: Context) {
        if (client != null) return
        synchronized(this) {
            if (client != null) return
            // The previous HttpURLConnection cache is no longer read; free its space on small TV storage.
            File(context.cacheDir, "artwork").takeIf { it.exists() }?.deleteRecursively()
            logTimings = context.packageName.endsWith(".preview")
            client = OkHttpClient.Builder()
                .cache(Cache(File(context.cacheDir, "artwork-http"), CACHE_BYTES))
                .dispatcher(Dispatcher().apply { maxRequests = 16; maxRequestsPerHost = 8 })
                .connectTimeout(12, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }

    fun bytes(address: String): ByteArray {
        val http = checkNotNull(client) { L10n.tr(R.string.t_artwork_client_is_not_ready, "Artwork client is not ready.") }
        // Plain http is allowed for pictures only (IPTV channel logos are mostly http, often redirecting to https);
        // nothing with credentials comes through here.
        require(address.startsWith("https://") || address.startsWith("http://")) { "Artwork must be a web address." }
        val started = System.nanoTime()
        // Wikimedia's image servers refuse a library's default User-Agent (403 "Please set a user-agent"): cast photos
        // from Wikimedia Commons name the app, as its robot policy asks. Other image hosts get the usual request.
        val request = Request.Builder().url(address).apply {
            if (Regex("^https://[a-z0-9.-]*wikimedia\\.org/").containsMatchIn(address)) header("User-Agent", dev.pov.tv.data.FreeCast.USER_AGENT)
        }.build()
        http.newCall(request).execute().use { response ->
            if ((response.code == 404 || response.code == 410) && address.startsWith("https://images.metahub.space/logo/medium/tt"))
                missingLogos.put(address, android.os.SystemClock.elapsedRealtime() + 30_000)
            if (!response.isSuccessful) throw IOException(L10n.tr(R.string.t_artwork_request_failed_x, "Artwork request failed (%1\$s).", response.code))
            val bytes = response.body?.bytes() ?: throw IOException(L10n.tr(R.string.t_artwork_response_was_empty, "Artwork response was empty."))
            if (logTimings) Log.d("PovArtwork", "${(System.nanoTime() - started) / 1_000_000}ms " +
                "${response.protocol} ${if (response.cacheResponse != null && response.networkResponse == null) "disk" else "net"} ${bytes.size / 1024}KB " +
                "${response.request.url.host} ${response.request.url.pathSegments.take(3).joinToString("/")}")
            return bytes
        }
    }
}
