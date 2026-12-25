package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * Which TorBox file a playback link opens. TorBox can only convert a file it is asked for by number (the player's
 * Quality), and a link says nothing about that. The links themselves are not kept, only their fingerprints.
 */
internal class TorBoxFiles(private val store: TorBoxCredentials) {
    /** [hash]: the torrent, when it was only in the library while its link was made and has to be added again. */
    data class Entry(val kind: String, val id: Long, val fileId: Long, val hash: String, val name: String, val size: Long)

    fun remember(link: String, entry: Entry) = synchronized(lock) {
        val mark = mark(link); val old = all(); val kept = JSONArray()
        kept.put(JSONObject().put("link", mark).put("kind", entry.kind).put("id", entry.id).put("file", entry.fileId)
            .put("hash", entry.hash).put("name", entry.name.take(500)).put("size", entry.size))
        (0 until old.length()).map(old::getJSONObject).filter { it.optString("link") != mark }.take(MAX - 1).forEach(kept::put)
        store.put(KEY, kept.toString())
    }

    fun find(link: String): Entry? = synchronized(lock) {
        if (link.isBlank()) return null
        val mark = mark(link); val all = all()
        (0 until all.length()).map(all::getJSONObject).firstOrNull { it.optString("link") == mark }?.let {
            Entry(it.getString("kind"), it.getLong("id"), it.getLong("file"), it.optString("hash"), it.optString("name"), it.optLong("size"))
        }
    }

    /** Which of a file's sound tracks was right for [language] last time, so TorBox is asked once; null when not known. */
    fun sound(entry: Entry, language: String): Int? = synchronized(lock) { sounds().optInt(soundKey(entry, language), -1).takeIf { it >= 0 } }

    fun rememberSound(entry: Entry, language: String, track: Int) = synchronized(lock) {
        val key = soundKey(entry, language); val old = sounds(); val kept = JSONObject().put(key, track)
        old.keys().asSequence().filter { it != key }.take(MAX - 1).toList().forEach { kept.put(it, old.optInt(it)) }
        store.put(SOUNDS, kept.toString())
    }

    private fun sounds(): JSONObject = runCatching { JSONObject(store.get(SOUNDS).ifBlank { "{}" }) }.getOrDefault(JSONObject())
    private fun soundKey(entry: Entry, language: String) =
        mark(if (entry.name.isBlank()) "${entry.kind}|${entry.id}|${entry.fileId}|$language" else "${entry.name}|${entry.size}|$language").take(24)

    private fun all(): JSONArray = runCatching { JSONArray(store.get(KEY).ifBlank { "[]" }) }.getOrDefault(JSONArray())
    private fun mark(link: String) = java.security.MessageDigest.getInstance("SHA-256").digest(link.toByteArray())
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    companion object {
        private const val KEY = "torbox.files"
        private const val SOUNDS = "torbox.sounds"
        private const val MAX = 60
        private val lock = Any()
    }
}
