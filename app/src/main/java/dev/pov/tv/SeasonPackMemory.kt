package dev.pov.tv

import android.content.Context
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SourceItem
import dev.pov.tv.data.UsenetLinks
import org.json.JSONObject

/**
 * The Usenet season pack being watched, per show and season: played once, it is offered first ("Continue pack") on
 * every other episode of that season, so the episode plays from the same pack with no indexer search and no new NZB
 * download (its NZB stays cached as long as this is kept). Auto-next takes it too, at the same quality.
 */
internal class SeasonPackMemory(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("pov_season_packs", Context.MODE_PRIVATE)

    /** Keeps [source] (a season pack just picked) for [identity]'s season. */
    fun remember(identity: PlaybackIdentity, source: SourceItem) {
        if (!source.seasonPack || identity.type != "series" || !UsenetLinks.isNzb(source.directUrl)) return
        val json = JSONObject().put("link", UsenetLinks.nzbAddress(source.directUrl)).put("title", source.title)
            .put("share", source.sizeBytes ?: -1L).put("pack", source.packBytes ?: -1L).put("quality", source.qualityHeight ?: -1)
            .put("indexer", source.indexer).put("provider", source.provider).put("newsProvider", source.newsProvider)
            .put("saved", System.currentTimeMillis())
        val edit = preferences.edit().putString(key(identity), json.toString())
        // Old seasons go once they expire, so the list never grows without end.
        preferences.all.forEach { (name, value) -> if (expired(value as? String)) edit.remove(name) }
        edit.apply()
    }

    /** The remembered pack as a link for this episode of the season, or null. */
    fun forEpisode(identity: PlaybackIdentity): SourceItem? {
        if (identity.type != "series" || identity.episode <= 0) return null
        val text = preferences.getString(key(identity), null) ?: return null
        if (expired(text)) { preferences.edit().remove(key(identity)).apply(); return null }
        return runCatching {
            val json = JSONObject(text)
            SourceItem(title = json.getString("title"), provider = json.optString("provider"),
                directUrl = UsenetLinks.mark(json.getString("link"), identity.season to identity.episode),
                sizeBytes = json.optLong("share", -1L).takeIf { it > 0 }, qualityHeight = json.optInt("quality", -1).takeIf { it > 0 },
                usenet = true, indexer = json.optString("indexer"), newsProvider = json.optString("newsProvider"),
                detail = listOf("Usenet", json.optString("indexer")).filter { it.isNotBlank() }.joinToString(" · "),
                seasonPack = true, packBytes = json.optLong("pack", -1L).takeIf { it > 0 }, continuePack = true)
        }.getOrNull()
    }

    private fun key(identity: PlaybackIdentity) = "${identity.imdbId}|${identity.season}"
    private fun expired(text: String?): Boolean = text == null ||
        runCatching { System.currentTimeMillis() - JSONObject(text).getLong("saved") > KEEP_MS }.getOrDefault(true)

    private companion object {
        /** As long as the pack's NZB stays cached (UsenetDataSource keeps NZBs 14 days). */
        const val KEEP_MS = 14L * 24 * 60 * 60 * 1000
    }
}
