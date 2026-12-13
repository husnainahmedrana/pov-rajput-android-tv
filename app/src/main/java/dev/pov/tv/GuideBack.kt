package dev.pov.tv

/** Where one Back press in the TV Guide goes next. */
internal enum class GuideBackTarget { PLAYING, TOP, EXIT }

/**
 * The next step for Back in the TV Guide, from the row that has focus.
 *
 * Steps run in order: the playing channel's row, then the top row, then out
 * to the source's cards. Focus already on the top row therefore leaves at
 * once. Checking the playing row first there would bounce between the top
 * row and the playing row forever and never leave the guide.
 *
 * [focusedRow] and [playingRow] are row indexes, or -1 when no row has
 * focus (for example a header button) or no row is playing.
 */
internal fun guideBackTarget(focusedRow: Int, playingRow: Int, rowCount: Int): GuideBackTarget {
    if (rowCount <= 0) return GuideBackTarget.EXIT
    if (focusedRow == 0) return GuideBackTarget.EXIT
    val playing = playingRow.takeIf { it in 0 until rowCount }
    if (playing != null && focusedRow != playing) return GuideBackTarget.PLAYING
    return GuideBackTarget.TOP
}
