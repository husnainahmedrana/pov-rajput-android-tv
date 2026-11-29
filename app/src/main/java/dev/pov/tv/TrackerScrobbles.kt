package dev.pov.tv

import android.content.Context
import dev.pov.tv.data.PlaybackIdentity
import dev.pov.tv.data.SecureStore
import dev.pov.tv.data.Tracker
import dev.pov.tv.data.Trackers

/**
 * Scrobbles for a video played outside the built-in player (another app, a Cast device): the main tracker and every
 * other signed-in one that also keeps watch history, each with its own offline queue. Call from a background thread.
 */
internal class TrackerScrobbles(context: Context) {
    private val store = SecureStore(context)
    private val history = PlaybackStore(context)
    private val trackers: List<Pair<Tracker, PlaybackStore>> by lazy {
        Trackers.historyTargets(store).map { id -> Trackers.create(store, id) to PlaybackStore(context, Trackers.outboxKey(id)) }
    }

    /** A deliberate new play lifts a Continue Watching removal on every tracker that gets it. */
    fun allow(identity: PlaybackIdentity) { trackers.forEach { (tracker, _) -> runCatching { tracker.allowPlayback(identity) } } }

    /** The same calls as the built-in player's scrobbles, through each tracker's offline queue. */
    fun send(media: PlaybackIdentity, action: String, percent: Double, where: String) {
        if (dev.pov.tv.data.UsenetSearch.isNameSearch(media) || history.isHidden(identity = media)) return
        for ((tracker, outbox) in trackers) try {
            if (!tracker.scrobblingEnabled() || !tracker.connected()) continue
            val account = tracker.accountRevision()
            val scrobbleRevision = tracker.scrobbleRevision()
            val revision = if (action != "start") runCatching { outbox.queue(media, percent, action, account, scrobbleRevision = scrobbleRevision) }.getOrNull() else null
            if (tracker.progressForAccount(media, percent, action, account, scrobbleRevision) && revision != null) outbox.acknowledge(media, revision)
        } catch (error: Exception) {
            // The queue retries a final state later; preview builds log why this one didn't go through.
            Trackers.logFailure("${tracker.name} $action ($where)", error)
        }
    }
}
