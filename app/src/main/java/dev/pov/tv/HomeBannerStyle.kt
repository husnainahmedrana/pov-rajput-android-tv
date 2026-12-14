package dev.pov.tv

/**
 * Appearance rules for the TV Home banner and its menu (TV-001..TV-003).
 * Colours are raw ARGB ints so the rules stay testable without Android views.
 */
internal object HomeBannerStyle {

    /** U+2028/U+2029 render as a stray box on TV; read them as ordinary whitespace. */
    fun cleanSynopsis(value: String): String =
        value.replace('\u2028', ' ').replace('\u2029', ' ').trim()

    /** The unfocused TV primary button: the same translucent grey as a secondary button. */
    val UNFOCUSED_PRIMARY_BACKGROUND: Int = 0x966D6D6E.toInt()

    fun primaryBackground(focused: Boolean, tv: Boolean): Int =
        if (!tv || focused) 0xFFFFFFFF.toInt() else UNFOCUSED_PRIMARY_BACKGROUND

    fun primaryText(focused: Boolean, tv: Boolean, focusedText: Int, unfocusedText: Int): Int =
        if (!tv || focused) focusedText else unfocusedText

    /**
     * Expanded rail gradient stops, left to right: solid black under the labels
     * (the first three quarters of the rail), feathering out only at the far edge.
     */
    fun expandedRailColors(): IntArray = intArrayOf(
        0xFF000000.toInt(), 0xFF000000.toInt(), 0xFF000000.toInt(), 0xFF000000.toInt(), 0x00000000,
    )
}
