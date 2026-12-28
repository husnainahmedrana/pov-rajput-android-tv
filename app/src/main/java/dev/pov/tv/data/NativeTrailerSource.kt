package dev.pov.tv.data

import android.media.MediaCodecList
import android.os.Build
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

/** Public YouTube player lookup, inspired by NuvioTV's GPL-3.0 native trailer approach.
 * https://github.com/NuvioMedia/NuvioTV
 * No user cookies, login tokens, hardcoded API keys, deciphering or restricted videos.
 */
internal class NativeTrailerSource {
    data class Audio(val url: String, val length: Long)
    data class Source(val url: String, val length: Long, val userAgent: String, val audio: Audio? = null,
        /** The same trailer as a playlist of short pieces, when YouTube offers one: it keeps playing where the file is cut off. */
        val playlist: String? = null, val vp9: Boolean = false)
    private val http = OkHttpClient.Builder().connectTimeout(10,TimeUnit.SECONDS)
        .readTimeout(8,TimeUnit.SECONDS).callTimeout(10,TimeUnit.SECONDS).build()
    private var key: String? = null
    private var visitor: String? = null
    private var keyAt = 0L
    @Volatile private var blockedUntil = 0L
    private val cache = linkedMapOf<String, Pair<Long,Source>>()
    /** VP9 is usually cleaner than AVC at the same 720p size; only used with a hardware decoder. */
    private val vp9 by lazy { hardwareVp9() }
    /** [language] (as es-ES, or empty): on a video with several audio tracks, the track in that language. */
    @Synchronized fun resolve(id: String, highQuality: Boolean = true, language: String = ""): Source? {
        if (!id.matches(Regex("[A-Za-z0-9_-]{11}"))) return null
        val now = System.currentTimeMillis()
        val useVp9 = highQuality && vp9
        val cacheKey = "$id:$useVp9:$language"
        cache[cacheKey]?.takeIf { now - it.first in 0..10_800_000L }?.let { return it.second }
        if (now < blockedUntil) return null
        if (!sessionFresh(now) && !openSession(now)) {
            val html = request(Request.Builder().url("https://www.youtube.com/watch?v=$id&hl=en").build()) ?: return null
            key = Regex("\"INNERTUBE_API_KEY\":\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            visitor = Regex("\"VISITOR_DATA\":\"([^\"]+)\"").find(html)?.groupValues?.get(1)
            keyAt = now
        }
        val apiKey = key ?: return null
        // visionOS first: since late 2026 YouTube cuts the Android and iOS clients' stream links off after ~5 MB (a 403
        // partway into the trailer) unless a proof-of-origin token is sent; the visionOS client's links play to the end.
        // The Android client stays as the fallback.
        val source = CLIENTS.firstNotNullOfOrNull { client -> if (System.currentTimeMillis() < blockedUntil) null else player(apiKey, id, client)?.let { parse(it, useVp9, language, client.userAgent) } } ?: return null
        cache[cacheKey] = now to source
        while (cache.size > 40) cache.remove(cache.keys.first())
        return source
    }
    private fun sessionFresh(now: Long) = key != null && now - keyAt in 0..10_800_000L
    /** The logged-out key and visitor id from YouTube's own 1 KB start file, instead of a whole video page (0.4 s, not 1.2). */
    private fun openSession(now: Long): Boolean {
        val answer = runCatching { request(Request.Builder().url("https://www.youtube.com/sw.js_data?hl=en").header("Referer", "https://www.youtube.com/sw.js").build()) }.getOrNull()
        val (found, guest) = answer?.let(::parseSession) ?: return false
        key = found; visitor = guest; keyAt = now
        return true
    }
    /** Gets the session ready while the trailer is still being looked up. */
    @Synchronized fun warm() { val now = System.currentTimeMillis(); if (now >= blockedUntil && !sessionFresh(now)) runCatching { openSession(now) } }
    private fun player(apiKey: String, id: String, client: Client): JSONObject? {
        val body = JSONObject().put("videoId",id).put("contentCheckOk",true).put("racyCheckOk",true)
            .put("context",JSONObject().put("client",client.context()))
            .put("playbackContext",JSONObject().put("contentPlaybackContext",JSONObject().put("html5Preference","HTML5_PREF_WANTS")))
        val builder = Request.Builder().url("https://www.youtube.com/youtubei/v1/player?key=${Net.encode(apiKey)}")
            .header("User-Agent",client.userAgent).header("X-Youtube-Client-Name",client.id)
            .header("X-Youtube-Client-Version",client.version).header("Origin","https://www.youtube.com")
            .header("Accept-Language","en-US,en;q=0.9")
        visitor?.let { builder.header("X-Goog-Visitor-Id", it) }
        val response = request(builder.post(body.toString().toRequestBody("application/json".toMediaType())).build()) ?: return null
        val answer = runCatching { JSONObject(response) }.getOrNull() ?: return null
        // "Sign in to confirm you're not a bot": YouTube wants fewer requests, so it is left alone for a while.
        answer.optJSONObject("playabilityStatus")?.takeIf { it.optString("status") != "OK" }?.let {
            dev.pov.tv.DiagLog.i("TrailerLanguage", "YouTube refused $id: ${it.optString("status")}, ${it.optString("reason").take(80)}")
        }
        if (botCheck(answer)) { blockedUntil = System.currentTimeMillis() + 300_000; return null }
        return answer.takeIf { it.optJSONObject("playabilityStatus")?.optString("status") == "OK" }
    }
    private fun request(request: Request): String? = http.newCall(request).execute().use {
        if (!it.isSuccessful) dev.pov.tv.DiagLog.i("TrailerLanguage", "YouTube answered HTTP ${it.code}")
        if (it.code == 429) blockedUntil = System.currentTimeMillis()+600_000
        if (it.isSuccessful) it.body?.string() else null
    }
    internal class Client(val id: String, val version: String, val userAgent: String, private val fields: Map<String, Any>) {
        fun context() = JSONObject(fields + mapOf("clientVersion" to version, "hl" to "en", "gl" to "US"))
    }
    companion object {
        internal val CLIENTS = listOf(
            Client("101", "1.02", "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
                mapOf("clientName" to "VISIONOS", "deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1", "osName" to "visionOS", "osVersion" to "26.5.23O471")),
            Client("3", "20.10.35", "com.google.android.youtube/20.10.35 (Linux; U; Android 14; en_US) gzip",
                mapOf("clientName" to "ANDROID", "osName" to "Android", "osVersion" to "14", "androidSdkVersion" to 34, "platform" to "MOBILE")))
        private const val UA = "com.google.android.youtube/20.10.35 (Linux; U; Android 14; en_US) gzip"
        /** The start file: )]}' and then nested lists, the key at [0][2][1] and the visitor id at [0][2][0][0][13]. */
        internal fun parseSession(answer: String): Pair<String, String>? = runCatching {
            val config = org.json.JSONArray(answer.trimStart().removePrefix(")]}'")).getJSONArray(0).getJSONArray(2)
            val key = config.get(1) as String; val visitor = config.getJSONArray(0).getJSONArray(0).get(13) as String
            (key to visitor).takeIf { key.isNotBlank() && visitor.isNotBlank() }
        }.getOrNull()
        internal fun botCheck(answer: JSONObject): Boolean = answer.optJSONObject("playabilityStatus")
            ?.let { it.optString("status") == "LOGIN_REQUIRED" && it.optString("reason").contains("bot", ignoreCase = true) } == true
        private const val VP9 = "video/x-vnd.on2.vp9"
        private val VP9_MIME = Regex("""^video/webm;\s*codecs="?vp9"?$""")
        private fun hardwareVp9(): Boolean = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                !info.isEncoder && info.supportedTypes.any { it.equals(VP9, true) } &&
                    (if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
                     else !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")) &&
                    info.getCapabilitiesForType(VP9).videoCapabilities?.isSizeSupported(1280, 720) == true
            }
        }.getOrDefault(false)
        /** Picks the tallest video up to 720p; at equal height VP9 wins when [vp9] is allowed. */
        /**
         * The best AVC (or VP9) video up to 720p and its AAC audio. A video can carry several audio tracks (its own and
         * dubs, YouTube's automatic ones among them), and the default one follows the viewer YouTube was told of
         * (English here): with a [language], that language's track is taken when there is one.
         */
        fun parse(response: JSONObject, vp9: Boolean = false, language: String = "", userAgent: String = UA): Source? {
            if (response.optJSONObject("playabilityStatus")?.optString("status") != "OK") return null
            val streaming = response.optJSONObject("streamingData") ?: return null
            val candidates = mutableListOf<Pair<Int,Source>>()
            val audio = mutableListOf<Pair<Int,Audio>>()
            val wanted = language.substringBefore('-').lowercase()
            val inLanguage = mutableListOf<Pair<Int,Audio>>()
            for (name in listOf("adaptiveFormats","formats")) {
                val formats = streaming.optJSONArray(name) ?: continue
                for (i in 0 until formats.length()) {
                    val f = formats.optJSONObject(i) ?: continue
                    val address = f.optString("url")
                    val uri = runCatching { URI(address) }.getOrNull() ?: continue
                    if (uri.scheme != "https" || uri.userInfo != null || uri.host?.endsWith(".googlevideo.com") != true) continue
                    val length = f.optLong("contentLength",-1)
                    if (length <= 0) continue
                    val mime = f.optString("mimeType")
                    val height = f.optInt("height")
                    // AAC and AVC work on a broad range of Android TVs without software decoding.
                    if (mime.startsWith("audio/mp4") && mime.contains("mp4a")) {
                        val track = f.optJSONObject("audioTrack")
                        if (track == null || track.optBoolean("audioIsDefault",true))
                            audio += f.optInt("bitrate") to Audio(address,length)
                        // Track ids are language-REGION.n ("es-US.4"); the region is often not the viewer's.
                        val trackLanguage = track?.optString("id").orEmpty().substringBefore('.').substringBefore('-').lowercase()
                        if (wanted.isNotEmpty() && trackLanguage == wanted) inLanguage += f.optInt("bitrate") to Audio(address,length)
                    } else if (height in 144..720 && mime.contains("avc1")) {
                        candidates += height * 2 to Source(address,length,userAgent)
                    } else if (vp9 && height in 144..720 && VP9_MIME.matches(mime)) {
                        candidates += height * 2 + 1 to Source(address,length,userAgent)
                    }
                }
            }
            val chosen = inLanguage.maxByOrNull { it.first } ?: audio.maxByOrNull { it.first }
            val playlist = streaming.optString("hlsManifestUrl").takeIf { address ->
                runCatching { URI(address) }.getOrNull()?.let { it.scheme == "https" && it.userInfo == null && it.host?.endsWith(".googlevideo.com") == true } == true
            }
            return candidates.maxByOrNull { it.first }?.second?.copy(audio = chosen?.second, playlist = playlist, vp9 = vp9)
                ?: playlist?.let { Source("", 0, userAgent, playlist = it, vp9 = vp9) }
        }
    }
}
