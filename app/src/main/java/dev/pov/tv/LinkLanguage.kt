package dev.pov.tv

import android.content.Context
import dev.pov.tv.data.SourceItem
import dev.pov.tv.data.SourceLanguageOrder
import dev.pov.tv.data.SourceLanguages
import java.util.concurrent.ConcurrentHashMap

/**
 * Settings → Playback → Search & auto-play → Preferred audio language in links, and the flag chosen on the links page: which links
 * are in the viewer's language, and which one comes after a link that failed. One place for the links page, auto-play,
 * Source Fallback and the player, so they never disagree.
 *
 * Only what a link says about itself is known ([Facts]); "MULTi" alone names nothing, so such links come after the ones
 * that name the language, and the player checks their real tracks ([unsure]).
 */
internal object LinkLanguage {
    const val OFF = "off"
    /** The language's links first; the others only when those run out. */
    const val FIRST = "first"
    /** The language's links and nothing else. */
    const val ONLY = "only"
    val MODES = listOf(OFF, FIRST, ONLY)
    private const val KEY = "link_language"
    private const val MAX_FACTS = 6000

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences("pov_playback", Context.MODE_PRIVATE)
    fun mode(context: Context): String = preferences(context).getString(KEY, OFF)?.takeIf { it in MODES } ?: OFF
    fun setMode(context: Context, mode: String) { preferences(context).edit().putString(KEY, mode).apply() }

    /** The language links are wanted in, or empty when the setting is off or no audio language is set. */
    fun code(context: Context): String = if (mode(context) == OFF) "" else AudioPreferences(context).language
    /** Auto-play → First link in the preferred audio language: wanted for playing, while the links page still opens on all. */
    private fun autoplayCode(context: Context): String =
        if (SourceSearchPreferences(context).mode(false) == SourceSearchPreferences.LANGUAGE) AudioPreferences(context).language else ""
    fun name(context: Context): String = AudioPreferences(context).languageLabel

    /** The audio languages a link names, their flags, and whether it says it has several ("MULTi", "Dual Audio"). */
    class Facts(val codes: Set<String>, val multi: Boolean) {
        val flags: Set<String> = codes.mapTo(HashSet(), SourceBadges::languageFlag)
        /** Says nothing about its audio: usually the original version. */
        val silent: Boolean get() = codes.isEmpty() && !multi
    }

    private val facts = ConcurrentHashMap<String, Facts>()
    @Volatile private var order: SourceLanguageOrder? = null
    private fun key(source: SourceItem) = "${source.title} · ${source.detail}"

    /** Takes the languages to look for from Settings; what was read for others is forgotten. Before a batch of [read]s. */
    @Synchronized fun prepare(context: Context) {
        val now = SourceSortPreferences(context).languages ?: SourceLanguageOrder(AudioPreferences(context).language, "")
        if (now != order) { order = now; facts.clear() }
        if (facts.size > MAX_FACTS) facts.clear()
    }
    /** What was read already, or null. */
    fun known(source: SourceItem): Facts? = facts[key(source)]
    /** Slow on a TV (milliseconds a link): whole lists are read on a worker. */
    fun read(source: SourceItem): Facts = facts.getOrPut(key(source)) {
        runCatching { SourceBadges.facts(source, order) }.getOrDefault(Facts(emptySet(), false))
    }

    /** The title's own language, as most of its links tell (those read so far); English when nothing does. */
    fun original(links: List<SourceItem>): String {
        val counts = links.mapNotNull { known(it)?.codes?.singleOrNull() }.groupingBy { it }.eachCount()
        val top = counts.values.maxOrNull() ?: return "en"
        return counts.filterValues { it == top }.keys.let { if ("en" in it) "en" else it.first() }
    }

    /** What one title's links are kept to: a [flag] (null: the viewer asked for all), and the exact language when it is the preferred one. */
    data class Scope(val title: String, val flag: String?, val code: String, val strict: Boolean)
    @Volatile private var chosen: Scope? = null

    /** The links page's choice for [title]: a flag, or all links ([flag] null) after the viewer cleared it. */
    fun choose(context: Context, title: String, flag: String?) {
        val code = code(context)
        chosen = Scope(title, flag, if (flag != null && code.isNotEmpty() && SourceBadges.languageFlag(code) == flag) code else "", mode(context) != FIRST)
    }
    /** No choice made for [title]: Settings decide. */
    fun forget(title: String) { if (chosen?.title == title) chosen = null }

    fun scope(context: Context, title: String): Scope? = (chosen?.takeIf { it.title == title }
        ?: code(context).ifEmpty { autoplayCode(context) }.takeIf { it.isNotEmpty() }?.let { Scope(title, SourceBadges.languageFlag(it), it, mode(context) == ONLY) })?.takeIf { it.flag != null }

    /** 0: in the language; 1: a language that shares its flag (Tamil for Hindi) or its other Spanish; 2: several, not named; 3: another. */
    fun tier(facts: Facts, scope: Scope, original: String): Int = when {
        scope.code.isEmpty() -> if (scope.flag in facts.flags) 0 else if (facts.codes.isEmpty() && facts.multi) 2 else 3
        scope.code in facts.codes || facts.silent && original == scope.code -> 0
        scope.flag in facts.flags || SPANISH.containsAll(listOf(scope.code)) && facts.codes.any { it in SPANISH } -> 1
        facts.codes.isEmpty() && facts.multi -> 2
        else -> 3
    }
    private val SPANISH = setOf("es", SourceLanguages.LATIN_SPANISH)

    /**
     * The links to try after [links]' number [at] (-1: none played), in order: the rest in its language, then the next
     * best kind, up to where the viewer wants it to stop. After an auto-play with a quality to play first, each language
     * goes by quality ([AutoplayQuality]). Lazy: only as many are read as are looked at.
     */
    fun after(context: Context, title: String, links: List<SourceItem>, at: Int): Sequence<SourceItem> {
        val rest = links.asSequence().drop(at + 1)
        val scope = scope(context, title)
        val auto = AutoplayQuality.playing?.takeIf { it.title == title && it.quality > 0 }
        if (scope == null && auto == null) return rest
        prepare(context)
        val original = original(links)
        // Language first, then links within the auto-play limit, then quality.
        fun group(source: SourceItem): Int = (if (scope == null) 0 else tier(read(source), scope, original)) * 100 +
            if (auto == null) 0 else (if (auto.over(source)) 10 else 0) + AutoplayQuality.rank(source, auto.quality)
        val from = links.getOrNull(at)?.let(::group) ?: 0
        // One of another language is playing: the viewer picked it, so the list goes on as it is.
        if (auto == null && from >= 300) return rest
        val last = if (scope == null) 0 else if (scope.strict) 2 else 3
        val groups = (0..last).flatMap { tier -> if (auto == null) listOf(tier * 100) else (0..1).flatMap { over -> (0..3).map { tier * 100 + over * 10 + it } } }
        return groups.asSequence().filter { it >= from }.flatMap { group -> (if (group == from) rest else links.asSequence()).filter { group(it) == group } }
    }

    /** Auto-play's links: only the best kind there is among [links]; anything but the language itself waits until the search is [done]. */
    fun best(context: Context, title: String, links: List<SourceItem>, all: List<SourceItem>, done: Boolean): List<SourceItem> {
        val scope = scope(context, title) ?: return links
        val original = original(all)
        val tiers = links.groupBy { tier(read(it), scope, original) }
        return (0..if (!done) 0 else if (scope.strict) 2 else 3).firstNotNullOfOrNull { tiers[it] }.orEmpty()
    }
    /** The same for links checked one by one: every kind allowed, the best first. */
    fun inOrder(context: Context, title: String, links: List<SourceItem>, all: List<SourceItem>): List<SourceItem> {
        val scope = scope(context, title) ?: return links
        val original = original(all)
        return links.map { it to tier(read(it), scope, original) }.filter { it.second < 3 || !scope.strict }.sortedBy { it.second }.map { it.first }
    }

    /** The links that count as found while the setting is on (Source Fallback, Search goal): those in the language. On a worker. */
    fun wanted(context: Context, links: List<SourceItem>): List<SourceItem> {
        val code = code(context).ifEmpty { autoplayCode(context) }.ifEmpty { return links }
        prepare(context)
        links.forEach(::read)
        val scope = Scope("", SourceBadges.languageFlag(code), code, false); val original = original(links)
        return links.filter { tier(read(it), scope, original) == 0 }
    }

    /** Reads a list ahead for the player, on a worker, when it will ask. */
    fun readAhead(context: Context, title: String, links: List<SourceItem>) { if (scope(context, title) != null) { prepare(context); links.forEach(::read) } }

    /** The language an automatically chosen "MULTi" link should have; the player looks at its tracks and moves on without it. */
    @Volatile var unsure: String? = null
    fun picked(context: Context, title: String, source: SourceItem) {
        unsure = scope(context, title)?.code?.takeIf { it.isNotEmpty() && read(source).let { facts -> facts.multi && facts.codes.isEmpty() } }
    }

    /** Whether tracks tagged [tags] surely lack [code]: an untagged one could be it. */
    fun missing(code: String, tags: List<String>): Boolean {
        fun iso3(tag: String) = runCatching { java.util.Locale.forLanguageTag(tag).isO3Language }.getOrNull().orEmpty().ifEmpty { tag.lowercase() }
        return tags.isNotEmpty() && tags.none { it.isBlank() || it == "und" || it == "mul" || iso3(it) == iso3(code) }
    }
}
