package dev.pov.tv.data

import android.content.Context

/**
 * The kinds each add-on gave per title/episode ([seen]), kept on the device for the newest [MAX] provider/title
 * pairs so a search can skip an add-on on a title whose kinds are all switched off. Kept in its own plain
 * preference file, like LastPickStore and SeasonPackMemory: these values hold no secret, and the encrypted
 * account store is decrypted in full at startup, so per-title keys must not grow there without bound.
 */
internal class SourceKindsStore(context: Context, private val max: Int = MAX) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val overall = context.applicationContext.getSharedPreferences(OVERALL, Context.MODE_PRIVATE)

    init { require(max > 0) }

    /** The kinds [providerId] gave for [identityId] last time (null: none remembered for that pair yet). */
    fun seen(providerId: String, identityId: String): Set<String>? =
        prefs.getString(key(providerId, identityId), null)?.substringBefore('@')
            ?.split(',')?.filter { it in SourceKinds.ALL }?.toSet()?.takeIf { it.isNotEmpty() }

    /** Every kind [providerId] has given for any title (empty: none yet): decides its turn in [SourceOrder]. One value per add-on. */
    fun given(providerId: String): Set<String> = overall.getStringSet(providerId, null)?.filter { it in SourceKinds.ALL }?.toSet().orEmpty()

    /** Keeps what [providerId] gave for [identityId]; beyond [max] pairs the oldest are forgotten. */
    fun remember(providerId: String, identityId: String, kinds: Set<String>) {
        val value = SourceKinds.ALL.filter { it in kinds }.joinToString(",")
        if (value.isEmpty()) return
        val before = given(providerId)
        if (!before.containsAll(value.split(','))) overall.edit().putStringSet(providerId, before + value.split(',')).apply()
        val name = key(providerId, identityId)
        val editor = prefs.edit().putString(name, "$value@${System.currentTimeMillis()}")
        val all = prefs.all
        val excess = all.size - max + if (name in all) 0 else 1
        if (excess > 0) all.entries.map { Stamp(at(it.value), it.key) }
            .sortedWith(compareBy<Stamp>({ it.at }, { it.name })).take(excess)
            .forEach { editor.remove(it.name) }
        editor.apply()
    }

    private fun at(value: Any?): Long = (value as? String)?.substringAfterLast('@')?.toLongOrNull() ?: 0L
    private fun key(providerId: String, identityId: String) = "$providerId@$identityId"

    private data class Stamp(val at: Long, val name: String)

    companion object {
        private const val FILE = "pov_source_kinds"
        private const val OVERALL = "pov_addon_kinds"
        const val MAX = 400
    }
}
