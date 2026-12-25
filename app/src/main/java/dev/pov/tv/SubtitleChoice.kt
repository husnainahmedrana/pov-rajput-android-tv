package dev.pov.tv

import androidx.media3.common.C
import androidx.media3.common.Format
import dev.pov.tv.data.ExternalSubtitles

/** Track choices that depend only on the tracks' own tags, kept apart from the player so they can be tested. */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
internal object SubtitleChoice {
    /** "Forced" in a track name, in the app's languages: Forzados, Forcés, Erzwungen, Forzati, Geforceerd, Forçadas… */
    private val FORCED_NAME = Regex("(?i)forced|forza[dt]|forc[eé]s?(?![a-z])|for[cç]ad|erzwungen|geforceerd|(?<![a-z])signs?(?![a-z])")
    /** A name that says the track is the whole dialogue: such a track is never the forced one, whatever its flag says. */
    private val FULL_NAME = Regex("(?i)(?<![a-z])(full|complet[aeos]*|sdh|cc|hi|todo|vollst[aä]ndig|volledig|integral[ei]?s?)(?![a-z])")

    private fun forcedName(format: Format) = format.label?.let { FORCED_NAME.containsMatchIn(it) } == true
    private fun fullName(format: Format) = format.label?.let { FULL_NAME.containsMatchIn(it) && !FORCED_NAME.containsMatchIn(it) } == true

    /**
     * How surely a track is the forced one: 2 named so ("Sub Forzados"), 1 only flagged, 0 not forced. Files get the
     * flag wrong (a Dune release flags its full "Sub Español" and leaves "Sub Forzados" unflagged), so the name wins.
     */
    fun forcedScore(format: Format): Int = when {
        forcedName(format) -> 2
        fullName(format) -> 0
        format.selectionFlags and C.SELECTION_FLAG_FORCED != 0 -> 1
        else -> 0
    }

    /** A "Forced" track: named so, or flagged so unless its name says it is the full one. */
    fun forced(format: Format): Boolean = forcedScore(format) > 0

    /**
     * Automatic subtitles: the full track in the device's language when the file has one. Files made for another country
     * mark their own language (often its forced track) as the default. Else a forced default stays only when it belongs to
     * the audio; [OFF] when it doesn't. Null: the file's own default is right.
     */
    fun automatic(formats: List<Format>, chosen: Int, deviceLanguage: String, audioLanguage: String?): Int? {
        val device = iso3(deviceLanguage)
        val full = if (device.isEmpty()) emptyList() else formats.indices.filter { iso3(formats[it].language) == device && !forced(formats[it]) }
        if (chosen in full) return null
        full.firstOrNull()?.let { return it }
        val language = iso3(formats[chosen].language); val audio = iso3(audioLanguage)
        return if (forced(formats[chosen]) && language.isNotEmpty() && audio.isNotEmpty() && language != audio) OFF else null
    }
    const val OFF = -1

    private val LATIN = Regex("(?i)latin|latam|(?<![a-z])lat(?![a-z])|m[eé]xico|es-419|es-mx")
    private val CASTILIAN = Regex("(?i)castell?ano|castilian|espa[nñ]a|spain|(?<![a-z])cast(?![a-z])|(?<![a-z])esp(?![a-z])|es-es|european")

    private fun text(format: Format) = "${format.label.orEmpty()} ${format.language.orEmpty()}"
    fun latin(format: Format) = LATIN.containsMatchIn(text(format))
    fun castilian(format: Format) = !latin(format) && CASTILIAN.containsMatchIn(text(format))
    fun spanish(format: Format) = format.language?.lowercase()?.let { it.startsWith("es") || it == "spa" } == true

    /** The first Portuguese track that is ([brazil]) or isn't Brazilian by its tag or name; null when they can't be told apart. */
    fun portugueseVariant(formats: List<Format>, brazil: Boolean): Int? {
        val tracks = formats.indices.filter { iso3(formats[it].language) == "por" }
        fun brazilian(index: Int) = ExternalSubtitles.brazilian(formats[index].language.orEmpty()) || ExternalSubtitles.brazilian(formats[index].label.orEmpty())
        if (tracks.none(::brazilian) || tracks.all(::brazilian)) return null
        return tracks.firstOrNull { brazilian(it) == brazil }
    }

    private fun iso3(code: String?) = ExternalSubtitles.iso3(code.orEmpty()).takeUnless { it == "und" }.orEmpty()

    /**
     * Among [formats], the forced track for audio in [audioLanguage]: same language (es, spa and es-ES are one), or,
     * when the audio's language is unknown or no track carries a language, the only forced track there is. With two
     * Spanish forced tracks, [audioFormat]'s variant (Latino or Castilian) decides. Null: none fits.
     */
    fun forcedFor(formats: List<Format>, audioLanguage: String?, audioFormat: Format? = null): Int? {
        // Tracks named forced first: when a name and a flag disagree, the name is right.
        val forced = formats.indices.filter { forced(formats[it]) }.sortedByDescending { forcedScore(formats[it]) }
        if (forced.isEmpty()) return null
        val wanted = iso3(audioLanguage)
        val same = if (wanted.isEmpty()) emptyList() else forced.filter { iso3(formats[it].language) == wanted }
        // A name that says forced beats a bare flag in the same language.
        val best = same.maxOfOrNull { forcedScore(formats[it]) } ?: 0
        val sure = same.filter { forcedScore(formats[it]) == best }
        if (sure.size == 1) return sure[0]
        if (sure.size > 1 && wanted == "spa") {
            val latinAudio = audioFormat?.let(::latin) ?: (audioLanguage?.lowercase()?.let { it == "es-419" || it == "es-mx" } == true)
            return sure.firstOrNull { latin(formats[it]) == latinAudio } ?: sure.first()
        }
        sure.firstOrNull()?.let { return it }
        // No language to compare: a single forced track can only belong to this video's audio.
        if (forced.size == 1 && (wanted.isEmpty() || iso3(formats[forced[0]].language).isEmpty())) return forced[0]
        return null
    }

    /**
     * Several Spanish audio tracks tagged alike (es / spa): the one for the viewer's choice. [latinAmerica] picks the one
     * named Latino / Latin / LAT / México / es-419; otherwise (plain Spanish = Spain) the one named Castellano / España /
     * Spain / es-ES, else the first one that isn't Latino. Null: fewer than two Spanish tracks or nothing to tell apart.
     */
    fun spanishVariant(formats: List<Format>, latinAmerica: Boolean): Int? {
        val spanish = formats.indices.filter { spanish(formats[it]) }
        if (spanish.size < 2) return null
        return if (latinAmerica) spanish.firstOrNull { latin(formats[it]) }
        else spanish.firstOrNull { castilian(formats[it]) } ?: spanish.firstOrNull { !latin(formats[it]) }?.takeIf { spanish.any { i -> latin(formats[i]) } }
    }
}
