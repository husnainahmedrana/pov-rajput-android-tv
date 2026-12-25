package dev.pov.tv.data

import dev.pov.tv.L10n
import dev.pov.tv.R

import android.content.Context
import dev.pov.tv.BuildConfig
import org.json.JSONObject
import java.math.BigInteger
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.KeyAgreement

/**
 * The POV account: sign-up with email and password, encrypted backup and restore, password change and reset.
 * Every network call blocks: run them on a worker thread. See [BackupCrypto] for what the server can read.
 */
class CloudAccount(private val context: Context, private val store: Store) {
    constructor(context: Context, secure: SecureStore) : this(context, object : Store {
        override fun get(key: String) = secure.get(key)
        override fun putAll(values: Map<String, String>) { secure.putAll(values) }
        override fun remove(key: String) { secure.remove(key) }
        override fun entries() = secure.entries()
    })

    /** The encrypted account store on a device; plain maps in tests. */
    interface Store {
        fun get(key: String): String
        fun put(key: String, value: String) = putAll(mapOf(key to value))
        fun putAll(values: Map<String, String>)
        fun remove(key: String)
        fun entries(): Map<String, String>
    }

    class Restored(val settings: JSONObject?, val secrets: JSONObject?) {
        val hasData get() = settings != null || secrets != null
    }
    /** After a verified reset code. */
    class ResetSession(val email: String, val token: String, val wrappedRecovery: String, val settingsKey: ByteArray,
                       val settings: String, val secrets: String)
    class ResetResult(val newRecoveryKey: String?, val restored: Restored)
    /** The account's backup as the server holds it now, opened with this device's keys. [updated] is the server's time. */
    class Remote(val updated: Long, val restored: Restored)
    /** Another device saved a newer backup: uploading now would overwrite it. */
    class NewerElsewhere(val remote: Remote) : IllegalStateException(
        L10n.tr(R.string.bk_newer_elsewhere, "Another device saved newer settings to your account. Load them or keep this device's first."))

    val signedIn get() = email.isNotBlank() && store.get(AUTH).isNotBlank()
    val email: String get() = store.get(EMAIL)
    var autoBackup: Boolean
        get() = store.get(AUTO) != "false"
        set(value) = store.put(AUTO, value.toString())
    var welcomeDone: Boolean
        get() = store.get(WELCOME) == "done"
        set(value) { if (value) store.put(WELCOME, "done") else store.remove(WELCOME) }
    val lastBackup: Long get() = store.get(LAST_AT).toLongOrNull() ?: 0L
    var server: String
        get() = store.get(SERVER).ifBlank { BuildConfig.BACKUP_SERVER }.trimEnd('/')
        set(value) { val clean = value.trim().trimEnd('/'); if (clean.isBlank() || clean == BuildConfig.BACKUP_SERVER) store.remove(SERVER) else store.put(SERVER, clean) }

    fun collect() = BackupSnapshot.collect(context, store.entries())

    // ---------- sign up ----------

    fun sendSignupCode(email: String) { post("/v1/signup/code", JSONObject().put("email", BackupCrypto.normalEmail(email))) }

    /** Creates the account with this device's setup and returns the recovery key to show once. */
    fun signUp(email: String, password: String, code: String): String {
        val normal = BackupCrypto.normalEmail(email)
        val login = BackupCrypto.login(normal, password)
        val dataKey = BackupCrypto.newKey(); val settingsKey = BackupCrypto.newKey()
        val recovery = BackupCrypto.newRecoveryKey()
        val layers = collect()
        val result = post("/v1/signup", JSONObject().put("email", normal).put("code", code.trim()).put("auth", login.auth)
            .put("wrapped_pw", BackupCrypto.seal(login.passwordKey, dataKey, BackupCrypto.DK_PASSWORD))
            .put("wrapped_rk", BackupCrypto.seal(BackupCrypto.recoveryKeyBytes(recovery), dataKey, BackupCrypto.DK_RECOVERY))
            .put("settings_key", BackupCrypto.encode(settingsKey))
            .put("settings", sealLayer(settingsKey, layers.settings, BackupCrypto.SETTINGS))
            .put("secrets", sealLayer(dataKey, layers.secrets, BackupCrypto.SECRETS)))
        remember(normal, login.auth, dataKey, settingsKey)
        backedUp(layers.fingerprint(), result.optLong("updated"))
        return recovery
    }

    // ---------- sign in ----------

    /** Signs this device in and returns the backup to restore. */
    fun signIn(email: String, password: String): Restored {
        val normal = BackupCrypto.normalEmail(email)
        val login = BackupCrypto.login(normal, password)
        val result = post("/v1/login", JSONObject().put("email", normal).put("auth", login.auth))
        val dataKey = try { BackupCrypto.open(login.passwordKey, result.getString("wrapped_pw"), BackupCrypto.DK_PASSWORD) }
            catch (_: Exception) { throw IllegalStateException(L10n.tr(R.string.t_your_backup_could_not_be_unlocked, "Your backup could not be unlocked with this password.")) }
        val settingsKey = BackupCrypto.decode(result.getString("settings_key"))
        val restored = Restored(openLayer(settingsKey, result.optString("settings"), BackupCrypto.SETTINGS),
            openLayer(dataKey, result.optString("secrets"), BackupCrypto.SECRETS))
        remember(normal, login.auth, dataKey, settingsKey)
        // The device's next backup should upload whatever it has after the restore; until then the account's
        // backup is the one just restored.
        store.remove(LAST_HASH)
        result.optLong("updated").takeIf { it > 0 }?.let { store.put(LAST_AT, it.toString()) }
        return restored
    }

    fun apply(restored: Restored) {
        BackupSnapshot.apply(context, store, restored.settings)
        BackupSnapshot.apply(context, store, restored.secrets)
    }

    // ---------- backup ----------

    /**
     * Uploads this device's setup when it changed since the last backup (or always, with [force]). A newer backup
     * from another device is never overwritten unless [overwrite]: [NewerElsewhere] is thrown instead, so the viewer
     * can choose which one to keep.
     */
    fun backup(force: Boolean = false, overwrite: Boolean = false): Boolean {
        check(signedIn) { L10n.tr(R.string.t_sign_in_to_your_x_account, "Sign in to your %1\$s account first.", dev.pov.tv.BuildConfig.APP_SHORT) }
        val layers = collect()
        val fingerprint = layers.fingerprint()
        if (!force && fingerprint == store.get(LAST_HASH)) return false
        if (!overwrite) fetch().takeIf(::newerElsewhere)?.let { throw NewerElsewhere(it) }
        val dataKey = BackupCrypto.decode(store.get(DATA_KEY)); val settingsKey = BackupCrypto.decode(store.get(SETTINGS_KEY))
        val result = try {
            post("/v1/backup", JSONObject().put("email", email).put("auth", store.get(AUTH))
                .put("settings", sealLayer(settingsKey, layers.settings, BackupCrypto.SETTINGS))
                .put("secrets", sealLayer(dataKey, layers.secrets, BackupCrypto.SECRETS)))
        } catch (error: ApiException) {
            // The password was changed or reset on another device: this one has to sign in again.
            if (error.code == 401) { forget(); throw ApiException(401, L10n.tr(R.string.t_your_x_account_password_was_changed, "Your %1\$s account password was changed. Sign in again to keep backing up.", dev.pov.tv.BuildConfig.APP_SHORT)) }
            throw error
        }
        backedUp(fingerprint, result.optLong("updated"))
        return true
    }

    // ---------- other devices ----------

    /** Reads the account's backup as it is now (signed-in call, so nothing is changed on the server). */
    fun fetch(): Remote {
        check(signedIn) { L10n.tr(R.string.t_sign_in_to_your_x_account, "Sign in to your %1\$s account first.", dev.pov.tv.BuildConfig.APP_SHORT) }
        val result = try { post("/v1/login", JSONObject().put("email", email).put("auth", store.get(AUTH))) }
        catch (error: ApiException) {
            if (error.code == 401) { forget(); throw ApiException(401, L10n.tr(R.string.t_your_x_account_password_was_changed, "Your %1\$s account password was changed. Sign in again to keep backing up.", dev.pov.tv.BuildConfig.APP_SHORT)) }
            throw error
        }
        val dataKey = BackupCrypto.decode(store.get(DATA_KEY)); val settingsKey = BackupCrypto.decode(store.get(SETTINGS_KEY))
        return Remote(result.optLong("updated"), Restored(openLayer(settingsKey, result.optString("settings"), BackupCrypto.SETTINGS),
            openLayer(dataKey, result.optString("secrets"), BackupCrypto.SECRETS)))
    }

    /** [remote] was saved by another device after this one last backed up or loaded the account's backup. */
    fun newerElsewhere(remote: Remote) = remote.restored.hasData && remote.updated > lastBackup

    /** This device has changes it hasn't backed up yet. */
    fun changedHere() = collect().fingerprint() != store.get(LAST_HASH)

    /** When this device's changes that aren't backed up yet were first found (device clock), 0 when there are none. */
    val changedHereAt: Long get() = store.get(DIRTY_AT).toLongOrNull() ?: 0L

    /** Notes the time of this device's not-yet-backed-up changes, once (the first time they are seen). */
    fun markChangedHere() { if (changedHereAt == 0L && changedHere()) store.put(DIRTY_AT, System.currentTimeMillis().toString()) }

    /**
     * Automatic sync, the last change wins: [remote] (saved by another device after this one last synced) replaces
     * this device's setup unless this device changed something later. Changes here seen only now (not stamped yet)
     * were made in this session, so they are the newer ones.
     */
    fun remoteWins(remote: Remote): Boolean {
        if (!newerElsewhere(remote)) return false
        if (!changedHere()) return true
        val at = changedHereAt
        return at > 0 && remote.updated > at
    }

    /** Loads another device's newer backup over this device's setup; the next backup then starts from it. */
    fun load(remote: Remote) {
        apply(remote.restored)
        backedUp(collect().fingerprint(), remote.updated)
    }

    // ---------- password ----------

    fun changePassword(current: String, next: String) {
        val old = BackupCrypto.login(email, current)
        if (old.auth != store.get(AUTH)) throw IllegalArgumentException(L10n.tr(R.string.t_your_current_password_is_not_right, "Your current password is not right."))
        val fresh = BackupCrypto.login(email, next)
        val dataKey = BackupCrypto.decode(store.get(DATA_KEY))
        post("/v1/password", JSONObject().put("email", email).put("auth", old.auth).put("new_auth", fresh.auth)
            .put("wrapped_pw", BackupCrypto.seal(fresh.passwordKey, dataKey, BackupCrypto.DK_PASSWORD)))
        store.put(AUTH, fresh.auth)
    }

    fun sendResetCode(email: String) { post("/v1/reset/code", JSONObject().put("email", BackupCrypto.normalEmail(email))) }

    fun verifyReset(email: String, code: String): ResetSession {
        val normal = BackupCrypto.normalEmail(email)
        val result = post("/v1/reset/verify", JSONObject().put("email", normal).put("code", code.trim()))
        return ResetSession(normal, result.getString("reset_token"), result.getString("wrapped_rk"),
            BackupCrypto.decode(result.getString("settings_key")), result.optString("settings"), result.optString("secrets"))
    }

    /**
     * Sets the new password. With the recovery key the same data key is kept, so everything comes back; without it
     * a new data key and recovery key are made and the old secrets are dropped (no one can open them any more).
     */
    fun finishReset(session: ResetSession, password: String, recoveryKey: String?): ResetResult {
        val oldDataKey = recoveryKey?.takeIf { it.isNotBlank() }?.let {
            try { BackupCrypto.open(BackupCrypto.recoveryKeyBytes(it), session.wrappedRecovery, BackupCrypto.DK_RECOVERY) }
            catch (_: Exception) { throw IllegalArgumentException(L10n.tr(R.string.t_that_recovery_key_is_not_right, "That recovery key is not right. Check it, or leave it empty.")) }
        }
        val dataKey = oldDataKey ?: BackupCrypto.newKey()
        val newRecovery = if (oldDataKey == null) BackupCrypto.newRecoveryKey() else null
        val wrappedRecovery = newRecovery?.let { BackupCrypto.seal(BackupCrypto.recoveryKeyBytes(it), dataKey, BackupCrypto.DK_RECOVERY) } ?: session.wrappedRecovery
        val login = BackupCrypto.login(session.email, password)
        post("/v1/reset", JSONObject().put("email", session.email).put("reset_token", session.token).put("auth", login.auth)
            .put("wrapped_pw", BackupCrypto.seal(login.passwordKey, dataKey, BackupCrypto.DK_PASSWORD))
            .put("wrapped_rk", wrappedRecovery).put("secrets", if (oldDataKey != null) session.secrets else ""))
        val restored = Restored(openLayer(session.settingsKey, session.settings, BackupCrypto.SETTINGS),
            oldDataKey?.let { openLayer(it, session.secrets, BackupCrypto.SECRETS) })
        remember(session.email, login.auth, dataKey, session.settingsKey)
        store.remove(LAST_HASH); store.put(LAST_AT, System.currentTimeMillis().toString())
        return ResetResult(newRecovery, restored)
    }

    fun deleteAccount() {
        post("/v1/delete", JSONObject().put("email", email).put("auth", store.get(AUTH)))
        forget()
    }

    /** Signs this device out. Its settings stay; nothing is removed from the account. */
    fun forget() = listOf(EMAIL, AUTH, DATA_KEY, SETTINGS_KEY, LAST_HASH, LAST_AT, DIRTY_AT).forEach(store::remove)

    // ---------- phone sign-in ----------

    /** The TV's side of typing the email and password on a phone. */
    inner class PhoneLink {
        private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        private var id = ""
        /** For phones that type instead of scan: the short code ("K7M4-QX9P"), blank if the server gave none. */
        var code = ""; private set
        /** The 4-digit check number the phone page shows after a typed code (from this TV's public key). */
        var check = ""; private set
        /** Where a phone types the code: the server's host + /link, without https://. */
        val typeAt: String get() = server.removePrefix("https://").trimEnd('/') + "/link"

        /**
         * Returns the address for the QR code. Its #fragment holds the TV's public key and never reaches the server
         * that way. [mode] picks what the phone page asks for: sign-in (blank), "addon", "vpn" or "hoster". The public key is
         * also sent to the server for the typed code; the check number shows if it were ever swapped.
         */
        fun start(mode: String = ""): String {
            val pub = pair.public as ECPublicKey
            val raw = byteArrayOf(4) + fixed(pub.w.affineX) + fixed(pub.w.affineY)
            val answer = post("/v1/link", JSONObject().put("key", BackupCrypto.encode(raw)).put("mode", mode))
            id = answer.getString("id")
            code = answer.optString("code").takeIf { it.length == 8 }?.let { it.take(4) + "-" + it.drop(4) }.orEmpty()
            check = checkNumber(raw)
            return "$server/l/$id${if (mode.isBlank()) "" else "?m=$mode"}#${BackupCrypto.encode(raw)}"
        }

        /** Null while the phone has not sent anything yet. */
        fun poll(): Pair<String, String>? = pollJson()?.let { json -> json.optString("email") to json.optString("password") }

        /** What the phone sent, decrypted; null while it has not sent anything yet. */
        fun pollJson(): JSONObject? {
            val result = request("GET", "/v1/link/$id", null)
            val payload = result.optString("payload").ifBlank { return null }
            val parts = payload.split('.')
            require(parts.size == 3) { "The phone sent something unreadable. Try again." }
            val point = BackupCrypto.decode(parts[0])
            require(point.size == 65 && point[0] == 4.toByte()) { "The phone sent something unreadable. Try again." }
            val params = (pair.public as ECPublicKey).params
            val phoneKey = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(
                ECPoint(BigInteger(1, point.copyOfRange(1, 33)), BigInteger(1, point.copyOfRange(33, 65))), params))
            val agreement = KeyAgreement.getInstance("ECDH").apply { init(pair.private); doPhase(phoneKey, true) }
            val key = BackupCrypto.hkdf(agreement.generateSecret(), "pov-link:v1")
            val plain = try {
                val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"),
                    javax.crypto.spec.GCMParameterSpec(128, BackupCrypto.decode(parts[1])))
                cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
                cipher.doFinal(BackupCrypto.decode(parts[2]))
            } catch (_: Exception) { throw IllegalStateException(L10n.tr(R.string.t_the_phone_sent_something_unreadable_try, "The phone sent something unreadable. Try again.")) }
            return JSONObject(String(plain, Charsets.UTF_8))
        }

        private fun fixed(value: BigInteger): ByteArray {
            val bytes = value.toByteArray()
            return when {
                bytes.size == 32 -> bytes
                bytes.size > 32 -> bytes.copyOfRange(bytes.size - 32, bytes.size)
                else -> ByteArray(32 - bytes.size) + bytes
            }
        }
    }

    // ---------- internals ----------

    private fun remember(email: String, auth: String, dataKey: ByteArray, settingsKey: ByteArray) = store.putAll(mapOf(
        EMAIL to email, AUTH to auth, DATA_KEY to BackupCrypto.encode(dataKey), SETTINGS_KEY to BackupCrypto.encode(settingsKey)))

    private fun backedUp(fingerprint: String, updated: Long) {
        store.putAll(mapOf(LAST_HASH to fingerprint, LAST_AT to (if (updated > 0) updated else System.currentTimeMillis()).toString()))
        store.remove(DIRTY_AT)
    }

    private fun sealLayer(key: ByteArray, layer: JSONObject, label: String) =
        BackupCrypto.seal(key, deflate(layer.toString().toByteArray(Charsets.UTF_8)), label)

    private fun openLayer(key: ByteArray, sealed: String, label: String): JSONObject? {
        if (sealed.isBlank()) return null
        val bytes = try { BackupCrypto.open(key, sealed, label) } catch (_: Exception) { throw IllegalStateException(L10n.tr(R.string.t_your_backup_could_not_be_opened, "Your backup could not be opened.")) }
        return JSONObject(String(inflate(bytes), Charsets.UTF_8))
    }

    private fun deflate(bytes: ByteArray): ByteArray {
        val deflater = java.util.zip.Deflater(9)
        try {
            val out = java.io.ByteArrayOutputStream()
            java.util.zip.DeflaterOutputStream(out, deflater).use { it.write(bytes) }
            return out.toByteArray()
        } finally { deflater.end() }
    }

    private fun inflate(bytes: ByteArray): ByteArray = java.util.zip.InflaterInputStream(bytes.inputStream()).use { it.readBytes() }

    private fun post(path: String, body: JSONObject) = request("POST", path, body)

    private fun request(method: String, path: String, body: JSONObject?): JSONObject {
        val target = URL(server + path)
        if (target.protocol != "https") throw ApiException(0, L10n.tr(R.string.t_the_backup_server_must_use_https, "The backup server must use HTTPS."))
        val connection = target.openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method; connection.connectTimeout = 15_000; connection.readTimeout = 25_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "${BuildConfig.APP_NAME}/${BuildConfig.VERSION_NAME}")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
            val json = try { if (text.isBlank()) JSONObject() else JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (code !in 200..299) throw ApiException(code, json.optString("error").ifBlank { L10n.tr(R.string.t_the_backup_server_could_not_be, "The backup server could not be reached (HTTP %1\$s).", code) })
            return json
        } catch (error: ApiException) { throw error }
        catch (error: java.io.IOException) { throw ApiException(0, L10n.tr(R.string.t_the_backup_server_could_not_be_2, "The backup server could not be reached. Check your connection and try again.")) }
        finally { connection.disconnect() }
    }

    companion object {
        private const val EMAIL = "account.email"
        private const val AUTH = "account.auth"
        private const val DATA_KEY = "account.data_key"
        private const val SETTINGS_KEY = "account.settings_key"
        private const val LAST_HASH = "account.last_hash"
        private const val LAST_AT = "account.last_at"
        private const val DIRTY_AT = "account.dirty_at"
        private const val AUTO = "account.auto"
        private const val WELCOME = "account.welcome"
        private const val SERVER = "account.server"

        private val COMMON = setOf("password", "password1", "12345678", "123456789", "1234567890", "qwertyui", "qwerty123",
            "11111111", "00000000", "iloveyou", "abcd1234", "admin123", "pakistan", "pakistan123", "letmein1", "welcome1")

        /** Null when the password is acceptable, otherwise why not. */
        fun passwordProblem(password: String): String? = when {
            password.length < 8 -> "Use at least 8 characters."
            password.lowercase() in COMMON || password.toSet().size < 3 -> "That password is too easy to guess. Pick another."
            else -> null
        }

        fun validEmail(email: String) = Regex("^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$").matches(email.trim())
    }
}

/** First 4 bytes of SHA-256 of the TV's public key, as a number below 10000: the phone page computes the same. */
internal fun checkNumber(raw: ByteArray): String {
    val h = java.security.MessageDigest.getInstance("SHA-256").digest(raw)
    val n = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
    return (n % 10_000).toString().padStart(4, '0')
}
