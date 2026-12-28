package dev.pov.tv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Settings → Playback → Automatic fallback: when a link fails (or, with a start timeout, takes too long to show its
 * first picture) the next link in the list plays by itself, in the viewer's own order. Links that failed are
 * remembered until the app closes, so they aren't tried again.
 */
internal object PlaybackFallback {
    /** Start timeout choices in seconds; 0 = Off (the default). */
    val TIMEOUTS = listOf(0, 5, 10, 15, 30)
    private const val AUTO = "auto_fallback"
    private const val TIMEOUT = "start_timeout_s"

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("pov_playback", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = preferences(context).getBoolean(AUTO, true)
    fun setEnabled(context: Context, on: Boolean) { preferences(context).edit().putBoolean(AUTO, on).apply() }

    fun timeoutSeconds(context: Context): Int = preferences(context).getInt(TIMEOUT, 0).takeIf { it in TIMEOUTS } ?: 0
    fun setTimeoutSeconds(context: Context, seconds: Int) { preferences(context).edit().putInt(TIMEOUT, seconds).apply() }

    fun timeoutLabel(context: Context, seconds: Int = timeoutSeconds(context)): String =
        if (seconds <= 0) context.getString(R.string.t_off) else context.getString(R.string.t_x_seconds, seconds.toString())

    /** Links (TvChoiceKeys.source) that failed this app session. */
    val failed: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    /** Whether another link could play after [error]: not without internet, a login, or while the service refuses requests. */
    fun nextMayHelp(error: Throwable): Boolean = generateSequence(error) { it.cause?.takeIf { cause -> cause !== it } }.take(8).none { cause ->
        cause is InterruptedException || cause is java.net.UnknownHostException || cause is dev.pov.tv.data.RealDebridPausedException ||
            cause is dev.pov.tv.data.ApiException && cause.code in setOf(401, 429)
    }

    fun encodeBackups(links: List<BackupLink>): String =
        JSONArray().apply { links.forEach { put(it.toJson()) } }.toString()

    fun decodeBackups(json: String?): List<BackupLink> = if (json.isNullOrBlank()) emptyList() else runCatching {
        val array = JSONArray(json)
        (0 until array.length()).map { BackupLink.fromJson(array.getJSONObject(it)) }
    }.getOrDefault(emptyList())

    /** The first spare link that is neither the one playing nor already found dead in this player. */
    fun nextBackup(backups: List<BackupLink>, playingUrl: String, failedUrls: Set<String>): BackupLink? =
        backups.firstOrNull { it.url.isNotBlank() && it.url != playingUrl && it.url !in failedUrls }
}

/** One spare link for the same live channel, handed to the player so a dead first link can fall back by itself. */
internal data class BackupLink(val url: String, val headers: Map<String, String> = emptyMap(),
                               val name: String = "", val sizeBytes: Long = 0L) {
    fun toJson(): JSONObject = JSONObject().put("u", url).put("n", name).put("s", sizeBytes)
        .put("h", JSONObject(headers))

    companion object {
        fun fromJson(json: JSONObject): BackupLink {
            val headers = json.optJSONObject("h")
            return BackupLink(json.optString("u"),
                if (headers == null) emptyMap() else headers.keys().asSequence().associateWith { headers.optString(it) },
                json.optString("n"), json.optLong("s"))
        }
    }
}
