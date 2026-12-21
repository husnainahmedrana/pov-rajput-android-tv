package dev.pov.tv

import android.content.Intent

/**
 * Channel up/down in the player. The browser knows the list the channel was picked from (the guide's rows or the
 * category's cards). The player asks it for the channel [Next] steps away: the browser names it at once, finds its link
 * in the background and hands back the player's intent for it, and the player switches to it in place.
 */
internal object LiveZap {
    /** The playing channel has neighbours to switch to. */
    @Volatile var enabled = false
    /** Older path: +1 / -1 asked for by a player that closed; 0 when nothing is asked. */
    @Volatile var pending = 0

    fun interface Next {
        /** Starts finding the channel [step] away; false when there is none. [named] runs at once, [ready] once found (null: no link). */
        fun find(step: Int, named: (String) -> Unit, ready: (Intent?) -> Unit): Boolean
    }

    @Volatile var next: Next? = null

    /** The channel id switched to last in the player (Live TV's page may be rebuilt meanwhile and take it back). */
    @Volatile var playingChannel = ""

    /**
     * Finds the next channel's link. Its own thread, not the Live TV page's: on a low-memory box Android closes that
     * page behind the full-screen player (its workers stop with it), and channel up/down must still work (Bug #24).
     */
    val worker: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "pov-live-zap").apply { isDaemon = true }
    }
}
