package dev.pov.tv

import dev.pov.tv.data.IptvProgramme

/**
 * Time decisions for the open TV Guide, kept pure so they can be tested without a screen.
 * The guide window opens on the half hour at or before now and can be paged through the
 * next day; while the guide stays open these say how the window, the focused cell and
 * the fetched programmes should follow the passing time.
 */
internal object GuideClock {
    const val HALF_HOUR = 30 * 60_000L
    const val DAY = 24 * 60 * 60_000L
    private const val EMPTY_REFETCH = 30 * 60_000L
    private const val FETCH_REFRESH = 60 * 60_000L
    private const val SPARSE_REFETCH = 5 * 60_000L

    /** The half hour at or before [now]: the earliest the guide window may start. */
    fun earliest(now: Long): Long = now - Math.floorMod(now, HALF_HOUR)

    fun latest(earliest: Long): Long = earliest + DAY

    /**
     * The window start after time passes: a window left behind by the half hour slides
     * forward to it, and one paged beyond the last day restarts at the earliest. A window
     * paged into the future is left where the viewer put it.
     */
    fun slide(windowStart: Long, earliest: Long, latest: Long): Long =
        if (windowStart < earliest || windowStart > latest) earliest else windowStart

    fun slide(windowStart: Long, now: Long): Long {
        val earliest = earliest(now)
        return slide(windowStart, earliest, latest(earliest))
    }

    /** The programme on at [at], or null in a gap (or when the channel has no guide). */
    fun programmeAt(list: List<IptvProgramme>, at: Long): IptvProgramme? =
        list.firstOrNull { at >= it.start && at < it.stop }

    /** Whether the programme on now changed between [from] and [to] (a programme ended). */
    fun currentChanged(list: List<IptvProgramme>, from: Long, to: Long): Boolean =
        programmeAt(list, from) != programmeAt(list, to)

    /**
     * Where focus should sit after a refresh. A focus left in the future stays put, and so
     * does one still inside its programme; a focus whose programme has ended follows to
     * now, so the guide never rests on a finished programme.
     */
    fun followNow(focusTime: Long, now: Long, spans: List<Pair<Long, Long>>): Long {
        if (focusTime <= 0L || focusTime > now || spans.isEmpty()) return focusTime
        val span = spans.firstOrNull { focusTime >= it.first && focusTime < it.second } ?: return now
        return if (span.second > now) focusTime else now
    }

    /**
     * Whether a channel's kept programmes should be asked again: a channel with none is
     * retried after half an hour; one fetched over an hour ago is asked now. A list with
     * fewer than now and next (a sparse guide) is also asked now, but only once it was
     * fetched at least [SPARSE_REFETCH] ago — a provider guide that only ever lists the
     * current programme must not be re-asked on every refresh tick.
     */
    fun needsFetch(list: List<IptvProgramme>, now: Long, fetchedAt: Long): Boolean {
        if (fetchedAt <= 0L) return true
        if (list.isEmpty()) return now - fetchedAt >= EMPTY_REFETCH
        if (now - fetchedAt >= FETCH_REFRESH) return true
        return list.count { it.stop > now } < 2 && now - fetchedAt >= SPARSE_REFETCH
    }
}
