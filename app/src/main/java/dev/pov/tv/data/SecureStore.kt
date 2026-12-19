package dev.pov.tv.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** All account values are encrypted with a non-exportable Android Keystore AES key. */
class SecureStore(context: Context) {
    private val appContext = context.applicationContext
    private val preferences = appContext.getSharedPreferences("pov_accounts_encrypted", Context.MODE_PRIVATE)

    /** The application context, for plain per-device stores kept beside this encrypted store. */
    fun applicationContext(): Context = appContext

    fun has(key: String): Boolean = get(key).isNotBlank()

    fun get(key: String, default: String = ""): String {
        val value = synchronized(lock) {
            val stored = preferences.getString(key, null) ?: return default
            // A Keystore decrypt costs ~20 ms on TV hardware; a value is decrypted once and reused while its stored
            // ciphertext is unchanged, so a write from any instance (or a cleared store) is always seen.
            decrypted[key]?.takeIf { it.first == stored }?.let { return it.second }
            stored
        }
        // Decrypted outside the lock: the lock is shared by the whole app, and the UI thread must never wait for
        // another thread's Keystore work (a synced backup restores dozens of values).
        val plain = try {
            val parts = value.split(':')
            check(parts.size == 3 && parts[0] == "v1")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey(), GCMParameterSpec(128, Base64.decode(parts[1], Base64.NO_WRAP)))
            cipher.updateAAD(key.toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(Base64.decode(parts[2], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            // Never silently replace unreadable credentials, including after device restore.
            throw IllegalStateException("Saved account data could not be decrypted. Disconnect this account and link it again.")
        }
        synchronized(lock) { if (preferences.getString(key, null) == value) decrypted[key] = value to plain }
        return plain
    }

    /** Every stored value that can be read, for the account backup. Unreadable values are left out, never replaced. */
    fun entries(): Map<String, String> = preferences.all.keys.sorted().mapNotNull { key ->
        try { key to get(key) } catch (_: Exception) { null }
    }.toMap()

    fun put(key: String, value: String) = putAll(mapOf(key to value))

    /** Persist rotating OAuth tokens in one transaction before making another request. */
    fun putAll(values: Map<String, String>) {
        // Encrypted before taking the lock (~20 ms a value on TV hardware): a restore of many values used to hold the
        // app-wide lock for seconds, and Home, reading its settings on the UI thread, froze until the sync finished.
        val encrypted = values.mapValues { (name, value) ->
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
                cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
                "v1:${Base64.encodeToString(cipher.iv, Base64.NO_WRAP)}:${Base64.encodeToString(cipher.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)}"
            } catch (_: Exception) {
                throw IllegalStateException("Account data could not be encrypted on this device.")
            }
        }
        synchronized(lock) {
            val editor = preferences.edit()
            encrypted.forEach { (name, value) -> editor.putString(name, value) }
            check(editor.commit()) { "Account data could not be saved. Please check device storage." }
            encrypted.forEach { (name, value) -> decrypted[name] = value to values.getValue(name) }
        }
    }

    /**
     * After the device's Keystore lost its key (an OTA or a restore on some boxes) the saved values can never be read
     * again, and every read throws, so the app crashed at launch with no way to reach "disconnect". Called at start:
     * values that can't be read are removed only when that is certain to be permanent (the key is gone, or the key
     * works but those values don't decrypt with it). A Keystore that is merely failing right now removes nothing.
     * Returns how many values were removed.
     *
     * Every value is decrypted (~20 ms each on TV hardware), which also fills the decrypt cache: run it in the
     * background, after [looksReadable]. Decrypting happens outside [lock], so screens reading values never wait.
     */
    fun recoverUnreadable(): Int {
        val seen = synchronized(lock) { preferences.all.mapNotNull { (name, value) -> (value as? String)?.let { name to it } }.toMap() }
        val unreadable = seen.keys.filter { name -> runCatching { get(name) }.isFailure }
        if (unreadable.isEmpty()) return 0
        val hasKey = runCatching { KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(ALIAS) }.getOrNull()
            ?: return 0                                                       // the Keystore isn't answering: keep everything
        if (hasKey && !runCatching { keyWorks() }.getOrDefault(false)) return 0
        return synchronized(lock) {
            // Only values still as they were when found unreadable: one saved again meanwhile is readable now.
            val stale = unreadable.filter { preferences.getString(it, null) == seen[it] }
            if (stale.isEmpty()) return@synchronized 0
            val editor = preferences.edit()
            stale.forEach { editor.remove(it); decrypted.remove(it) }
            if (!editor.commit()) return@synchronized 0
            if (!hasKey) key = null                                          // a new key is made on the next save
            stale.size
        }
    }

    /**
     * The launch check, one decrypt instead of one per value: every value is sealed with the same Keystore key, so
     * when one opens the key is there and works. False (a lost or replaced key) calls for [recoverUnreadable] at once.
     */
    fun looksReadable(): Boolean {
        val sample = synchronized(lock) { preferences.all.keys.firstOrNull() } ?: return true
        return runCatching { get(sample) }.isSuccess
    }

    /** How many values are stored (for the start-up timing log). */
    fun size(): Int = synchronized(lock) { preferences.all.size }

    /** Encrypts and decrypts a test value with the account key: whether the Keystore key itself is usable. */
    private fun keyWorks(): Boolean {
        val sample = byteArrayOf(1, 2, 3, 4)
        val encrypt = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, encryptionKey()) }
        val sealed = encrypt.doFinal(sample)
        val decrypt = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, encryptionKey(), GCMParameterSpec(128, encrypt.iv)) }
        return decrypt.doFinal(sealed).contentEquals(sample)
    }

    fun remove(key: String) = synchronized(lock) {
        check(preferences.edit().remove(key).commit()) { "Account data could not be removed." }
        decrypted.remove(key)
    }

    private fun encryptionKey(): SecretKey = synchronized(keyLock) {
        key?.let { return it }
        loadKey().also { key = it }
    }

    private fun loadKey(): SecretKey {
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keystore.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        // A missing key with existing encrypted preferences is a restore/key-loss error.
        check(preferences.all.isEmpty()) { "Account encryption key is unavailable." }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }

    companion object {
        private const val ALIAS = "dev.pov.tv.account.v1"
        private val lock = Any()
        /** Guards only loading or creating the key, so encrypting and decrypting never wait on [lock]. */
        private val keyLock = Any()
        /** Stored ciphertext and its plaintext, per key; guarded by [lock]. */
        private val decrypted = HashMap<String, Pair<String, String>>()
        @Volatile private var key: SecretKey? = null
    }
}
