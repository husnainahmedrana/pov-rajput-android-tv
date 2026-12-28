package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.Locale
import javax.net.ssl.SSLException

/** Messages deliberately never contain request URLs, server bodies, or credentials. */
class ApiException(
    val code: Int,
    message: String,
    val errorKey: String = "",
    val retryAfterSeconds: Int = 0
) : IOException(message)

/** Blocking HTTPS client. Call from a worker thread, never the Android main thread. */
object Net {
    /** [ApiException.errorKey] when the service took too long to answer. */
    const val TIMED_OUT = "TIMED_OUT"
    private const val READ_WAIT_MS = 25_000

    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /**
     * Rewrites an API call before it is sent, or returns null to send it as it is: the viewer's MediaFlow Proxy relays
     * calls to the debrid services they ticked, so those services see the server's IP (see MediaFlowProxy.forward).
     * Gets (address, headers, body content type or null) and returns (address, headers).
     */
    @Volatile var apiRoute: ((String, Map<String, String>, String?) -> Pair<String, Map<String, String>>?)? = null

    /**
     * Add-ons that run inside the app (IPTV sources, see Iptv.handle): answers add-on calls on their own addresses, or
     * null for every other address, which goes out as usual.
     */
    @Volatile var localAddon: ((String) -> JSONObject?)? = null

    fun json(
        url: String, method: String = "GET", headers: Map<String, String> = emptyMap(),
        body: JSONObject? = null, /** How long the service may take before it answers. */ waitMs: Int = READ_WAIT_MS
    ): JSONObject {
        if (method == "GET" && body == null) localAddon?.invoke(url)?.let { return it }
        return parseObject(request(url, method, headers, body?.toString()?.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8", waitMs = waitMs))
    }

    /** Public Cinemeta metadata only: there is no API for supplying headers, tokens, or a body. */
    fun publicJson(url: String): JSONObject {
        publicMetadataTarget(url)
        return parseObject(request(url, "GET", emptyMap(), null, "application/json", publicMetadata = true))
    }

    fun raw(
        url: String, method: String = "GET", headers: Map<String, String> = emptyMap(),
        body: JSONObject? = null
    ): String = request(url, method, headers, body?.toString()?.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")

    /** URL-encoded form bodies, for APIs (Real-Debrid, Premiumize) that do not accept JSON. */
    fun form(url: String, method: String, headers: Map<String, String>, fields: List<Pair<String, String>>): String =
        request(url, method, headers, fields.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }.toByteArray(Charsets.UTF_8),
            "application/x-www-form-urlencoded")

    /** A form post; [files] are uploaded as file parts (field name to file name and bytes), such as an NZB for TorBox. */
    internal fun multipart(
        url: String, fields: Map<String, String>, headers: Map<String, String>,
        files: Map<String, Pair<String, ByteArray>> = emptyMap(),
    ): JSONObject {
        val boundary = "pov-${UUID.randomUUID()}"
        val out = java.io.ByteArrayOutputStream()
        fun text(value: String) = out.write(value.toByteArray(Charsets.UTF_8))
        fields.forEach { (key, value) ->
            require(key.matches(Regex("[a-z_]+")))
            text("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"\r\n\r\n$value\r\n")
        }
        files.forEach { (key, file) ->
            require(key.matches(Regex("[a-z_]+")))
            val name = file.first.replace(Regex("[^A-Za-z0-9._ -]"), "_").take(180).ifBlank { "file" }
            val type = if (name.endsWith(".torrent", true)) "application/x-bittorrent" else "application/x-nzb"
            text("--$boundary\r\nContent-Disposition: form-data; name=\"$key\"; filename=\"$name\"\r\nContent-Type: $type\r\n\r\n")
            out.write(file.second); text("\r\n")
        }
        text("--$boundary--\r\n")
        return parseObject(request(url, "POST", headers, out.toByteArray(), "multipart/form-data; boundary=$boundary"))
    }

    private fun parseObject(text: String): JSONObject = try {
        if (text.isBlank()) JSONObject() else JSONObject(text)
    } catch (_: Exception) {
        throw ApiException(0, L10n.tr(R.string.t_the_service_returned_an_unreadable_response, "The service returned an unreadable response."))
    }

    /** Ends the requests made under it from another thread: a search nobody waits for any more frees its server. */
    internal class Cut {
        private val open = HashSet<HttpURLConnection>()
        @Volatile var done = false; private set
        fun cut() {
            val now = synchronized(open) { done = true; open.toList() }
            if (now.isNotEmpty()) Thread({ now.forEach { runCatching { it.disconnect() } } }, "net-cut").apply { isDaemon = true }.start()
        }
        fun add(connection: HttpURLConnection) = synchronized(open) { if (done) throw IOException("Cut off."); open += connection }
        fun remove(connection: HttpURLConnection) { synchronized(open) { open -= connection } }
    }
    private val cutting = ThreadLocal<Cut?>()
    internal fun <T> under(cut: Cut, work: () -> T): T { cutting.set(cut); try { return work() } finally { cutting.remove() } }

    /** The X-Pagination-Next cursor of this thread's last answer (WeTrakr compact pages are walked with it), else null. */
    private val paginationNext = ThreadLocal<String?>()
    fun lastPaginationNext(): String? = paginationNext.get()

    private fun request(
        address: String, method: String, headers: Map<String, String>, bytes: ByteArray?, contentType: String,
        publicMetadata: Boolean = false, redirectsLeft: Int = 5, relayed: Boolean = false, waitMs: Int = READ_WAIT_MS
    ): String {
        paginationNext.set(null)
        val routed = if (publicMetadata || relayed) null else apiRoute?.invoke(address, headers, contentType.takeIf { bytes != null })
        if (routed != null) return request(routed.first, method, routed.second, bytes, contentType, redirectsLeft = 0, relayed = true, waitMs = waitMs)
        val target = try { URL(address) } catch (_: Exception) {
            throw ApiException(0, L10n.tr(R.string.t_the_service_address_is_invalid, "The service address is invalid."))
        }
        // Plain HTTP only for self-hosted services on the viewer's own network (a LAN add-on without a certificate).
        val secure = target.protocol == "https" || (target.protocol == "http" && !publicMetadata && LocalAddress.isLocal(target.host))
        if (!secure || target.host.isNullOrBlank() || target.userInfo != null) {
            throw ApiException(0, L10n.tr(R.string.t_a_secure_https_service_address_is, "A secure HTTPS service address is required."))
        }
        if (publicMetadata) {
            publicMetadataTarget(address)
            check(method == "GET" && headers.isEmpty() && bytes == null) { L10n.tr(R.string.t_public_metadata_requests_cannot_carry_credentials, "Public metadata requests cannot carry credentials.") }
        }
        var connection: HttpURLConnection? = null
        try {
            connection = target.openConnection() as HttpURLConnection
            cutting.get()?.add(connection)
            connection.connectTimeout = 15_000
            connection.readTimeout = waitMs
            // Do not forward authorization or a token query to an unexpected redirect target.
            connection.instanceFollowRedirects = false
            // Account and catalog answers always come fresh; only artwork uses the disk cache.
            connection.useCaches = false
            connection.requestMethod = method.uppercase()
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "POV-Standalone-AndroidTV/0.1")
            headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
            if (bytes != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", contentType)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status = connection.responseCode
            if (publicMetadata && status in setOf(301, 302, 303, 307, 308)) {
                val next = publicMetadataRedirect(target, connection.getHeaderField("Location"), redirectsLeft)
                connection.disconnect()
                // Construct a fresh credential-free GET for every approved hop. Account/provider
                // requests never opt in, and redirect query strings are rejected before any request.
                return request(next.toExternalForm(), "GET", emptyMap(), null, "application/json",
                    publicMetadata = true, redirectsLeft = redirectsLeft - 1)
            }
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (out.size() + count > 16 * 1024 * 1024) {
                        throw ApiException(0, L10n.tr(R.string.t_the_service_response_is_too_large, "The service response is too large."))
                    }
                    out.write(buffer, 0, count)
                }
                out.toString("UTF-8")
            }.orEmpty()
            if (status !in 200..299) {
                val serverError = try {
                    JSONObject(text).optString("error").takeIf { it.matches(Regex("[A-Za-z0-9_]{1,80}")) }.orEmpty()
                } catch (_: Exception) { "" }
                val retry = retrySeconds(connection.getHeaderField("Retry-After"))
                val message = when (status) {
                    400, 422 -> "The service could not accept this request."
                    401, 403 -> "Account authorization is required or has expired."
                    404 -> "The requested item is unavailable."
                    409 -> "The service has already received this update."
                    410 -> "The authorization code has expired."
                    418 -> "Authorization was declined."
                    429 -> "The service is busy. Please wait before trying again."
                    in 500..599 -> "The service is temporarily unavailable."
                    in 300..399 -> "The service redirected this request unexpectedly."
                    else -> "The service request failed (HTTP $status)."
                }
                throw ApiException(status, message, serverError, retry)
            }
            paginationNext.set(connection.getHeaderField("X-Pagination-Next")?.takeIf { it.isNotBlank() })
            return text
        } catch (e: ApiException) {
            throw e
        } catch (_: SocketTimeoutException) {
            throw ApiException(0, L10n.tr(R.string.t_the_service_request_timed_out_please, "The service request timed out. Please try again."), TIMED_OUT)
        } catch (_: SSLException) {
            throw ApiException(0, L10n.tr(R.string.t_a_secure_connection_to_the_service, "A secure connection to the service could not be established."))
        } catch (_: IOException) {
            throw ApiException(0, L10n.tr(R.string.t_the_service_could_not_be_reached, "The service could not be reached. Check your connection."))
        } finally {
            connection?.let { cutting.get()?.remove(it); it.disconnect() }
        }
    }

    internal fun publicMetadataTarget(address: String): URL {
        val target = try { URL(address) } catch (_: Exception) {
            throw ApiException(0, L10n.tr(R.string.t_the_public_catalog_address_is_invalid, "The public catalog address is invalid."))
        }
        if (target.protocol != "https" || target.host.lowercase(Locale.ROOT) !in PUBLIC_METADATA_HOSTS ||
            target.userInfo != null || target.query != null || target.ref != null || target.port !in setOf(-1, 443)) {
            throw ApiException(0, L10n.tr(R.string.t_the_public_catalog_returned_an_unsupported, "The public catalog returned an unsupported address."))
        }
        return target
    }

    internal fun publicMetadataRedirect(current: URL, location: String?, redirectsLeft: Int): URL {
        if (redirectsLeft <= 0) throw ApiException(0, L10n.tr(R.string.t_the_public_catalog_redirected_too_many, "The public catalog redirected too many times."))
        if (location.isNullOrBlank()) throw ApiException(0, L10n.tr(R.string.t_the_public_catalog_returned_an_incomplete, "The public catalog returned an incomplete redirect."))
        publicMetadataTarget(current.toExternalForm())
        val next = try { URL(current, location) } catch (_: Exception) {
            throw ApiException(0, L10n.tr(R.string.t_the_public_catalog_returned_an_invalid, "The public catalog returned an invalid redirect."))
        }
        return publicMetadataTarget(next.toExternalForm())
    }

    private fun retrySeconds(header: String?): Int {
        if (header.isNullOrBlank()) return 0
        header.toLongOrNull()?.let { return it.coerceIn(0, 86400).toInt() }
        return try {
            ((ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond() -
                System.currentTimeMillis() / 1000).coerceIn(0, 86400)).toInt()
        } catch (_: Exception) { 0 }
    }

    private val PUBLIC_METADATA_HOSTS = setOf("v3-cinemeta.strem.io", "cinemeta-catalogs.strem.io", "cinemeta-live.strem.io", "queued-up.app")
}
