package dev.pov.tv

import android.content.Context
import dev.pov.tv.data.LastPick
import dev.pov.tv.data.LinkRules
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SourceItem
import dev.pov.tv.data.SourceMetadata

/** The link last played per title ([LastPick]), kept on the device for the newest 400 titles. */
internal class LastPickStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, 0)

    fun get(imdbId: String): LastPick.Pick? = imdbId.takeIf { it.isNotBlank() }?.let { prefs.getString(it, null) }?.let(LastPick::decode)

    /** A link picked on the link list: its full name, group, source and quality. */
    fun remember(identity: PlaybackIdentity, source: SourceItem) = save(identity, link(source))

    /**
     * What actually started playing ([mediaName]: the release or file name the player shows), however it was opened:
     * Continue Watching, the player's Streams panel, a link checked when played. A pick for this episode of the same
     * release is kept as it is (it knows its source); anything else is replaced.
     */
    fun played(identity: PlaybackIdentity, mediaName: String) {
        // The player's name is the file name, the link's title lines and its details joined with " · ": the release
        // name is the first part naming both a quality and a group (not the longest, which is often the details).
        val parts = mediaName.lines().flatMap { it.split(" · ") }.map(String::trim).filter(String::isNotBlank)
        val name = parts.firstOrNull { LinkRules.releaseGroup(it) != null && SourceMetadata.qualityHeight(it) != null } ?: return
        val group = LinkRules.releaseGroup(name) ?: return
        val height = SourceMetadata.qualityHeight(name)
        val saved = get(identity.imdbId)
        if (saved != null && saved.season == identity.season && saved.episode == identity.episode &&
            saved.group.equals(group, ignoreCase = true) && (height == null || saved.height == height)) return
        val origin = saved?.takeIf { it.group.equals(group, ignoreCase = true) }?.origin.orEmpty()
        save(identity, LastPick.Link(name, group, origin, height ?: saved?.takeIf { it.group.equals(group, ignoreCase = true) }?.height))
    }

    private fun save(identity: PlaybackIdentity, link: LastPick.Link) {
        if (identity.imdbId.isBlank()) return
        val editor = prefs.edit().putString(identity.imdbId, LastPick.encode(LastPick.Pick(
            identity.season, identity.episode, link.name, link.group, link.origin, link.height, System.currentTimeMillis())))
        val all = prefs.all
        if (all.size > MAX) all.entries.sortedBy { (it.value as? String)?.let(LastPick::decode)?.at ?: 0L }.take(all.size - MAX).forEach { editor.remove(it.key) }
        editor.apply()
    }

    companion object {
        private const val FILE = "pov_last_pick"
        private const val MAX = 400

        /** What [LastPick] compares for a link: its release name, group, source and quality. */
        fun link(source: SourceItem): LastPick.Link {
            val name = SourceBadges.name(source).ifBlank { source.title.lineSequence().firstOrNull().orEmpty() }
            return LastPick.Link(name, LinkRules.releaseGroup(name) ?: LinkRules.releaseGroup(source.title), SourceBadges.origin(source), source.qualityHeight)
        }
    }
}
