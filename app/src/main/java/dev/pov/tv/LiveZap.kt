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
}
