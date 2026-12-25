package dev.pov.tv.data

import org.json.JSONObject

/**
 * The catalog artwork found for a library's downloads, kept between visits and app starts so the cards show at once.
 * A title without artwork is looked up again after a day (it may have been added to the catalog since).
 */
internal class CloudArtwork(
    private val get: (String) -> String?, private val put: (String, String) -> Unit, private val size: () -> Int, private val clear: () -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(preferences: android.content.SharedPreferences) : this({ preferences.getString(it, null) },
        { key, value -> preferences.edit().putString(key, value).apply() }, { preferences.all.size }, { preferences.edit().clear().apply() })

    data class Art(val poster: String, val background: String) { val found get() = poster.isNotBlank() || background.isNotBlank() }

    /** One look-up per title at a time: the same show downloaded five times is searched once. */
    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun known(query: CloudMetadata.Query): Art? = runCatching {
        val saved = JSONObject(get(key(query)) ?: return null)
        val art = Art(saved.optString("p"), saved.optString("b"))
        art.takeIf { now() - saved.getLong("t") in 0 until if (art.found) KEEP_FOUND else KEEP_MISSING }
    }.getOrNull()

    /** The known artwork, or what [search] finds. A failed search (offline) is not remembered. */
    fun find(query: CloudMetadata.Query, search: () -> MediaItemData?): Art? = synchronized(locks.computeIfAbsent(key(query)) { Any() }) {
        known(query) ?: runCatching(search).map { Art(it?.poster.orEmpty(), it?.background.orEmpty()) }.getOrNull()?.also {
            if (size() >= MAX) clear()
            put(key(query), JSONObject().put("p", it.poster).put("b", it.background).put("t", now()).toString())
        }
    }

    private fun key(query: CloudMetadata.Query) = "${query.type}:${query.title.lowercase(java.util.Locale.ROOT)}:${query.year}"

    companion object {
        const val KEEP_FOUND = 30L * 24 * 60 * 60 * 1000; const val KEEP_MISSING = 24L * 60 * 60 * 1000
        const val MAX = 1_500
    }
}
