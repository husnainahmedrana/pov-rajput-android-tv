package dev.pov.tv

import androidx.media3.common.C
import androidx.media3.common.Format
import dev.pov.tv.data.SourceItem
import dev.pov.tv.data.SourceLanguageOrder
import dev.pov.tv.data.SourceLanguages
import dev.pov.tv.data.SourceSortOrder
import dev.pov.tv.usenet.HolePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Bug #15 (forced subtitles only), Bug #16 (Spanish = Spain), hole filling budget. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class Batch20261203Test {
    private fun text(language: String?, label: String? = null, forced: Boolean = false) = Format.Builder()
        .setSampleMimeType("application/x-subrip").setLanguage(language).setLabel(label)
        .setSelectionFlags(if (forced) C.SELECTION_FLAG_FORCED else 0).build()
    private fun audio(language: String?, label: String? = null) = Format.Builder()
        .setSampleMimeType("audio/ac3").setLanguage(language).setLabel(label).build()

    @Test fun `forced only picks the forced track in the audio's language and never a full one`() {
        val tracks = listOf(text("spa", "Spanish"), text("spa", "Spanish (Forced)"), text("eng", "English"), text("eng", "English Forced", forced = true))
        assertEquals(1, SubtitleChoice.forcedFor(tracks, "es"))
        assertEquals(1, SubtitleChoice.forcedFor(tracks, "spa"))
        assertEquals(3, SubtitleChoice.forcedFor(tracks, "en"))
        // No forced track in the audio's language: none, not a full one and not another language's forced one.
        assertNull(SubtitleChoice.forcedFor(tracks, "fr"))
        assertNull(SubtitleChoice.forcedFor(listOf(text("spa", "Spanish"), text("eng", "English")), "es"))
    }

    @Test fun `forced only takes a lone forced track when no language says otherwise`() {
        assertEquals(1, SubtitleChoice.forcedFor(listOf(text("eng"), text(null, "Forced")), "es"))
        assertEquals(0, SubtitleChoice.forcedFor(listOf(text("spa", forced = true)), null))
        // Two forced tracks in other languages and none in the audio's: nothing.
        assertNull(SubtitleChoice.forcedFor(listOf(text("eng", forced = true), text("fre", forced = true)), "es"))
    }

    @Test fun `two Spanish forced tracks follow the audio's variant`() {
        val tracks = listOf(text("spa", "Forced (Latino)", forced = true), text("spa", "Forced (Castellano)", forced = true))
        assertEquals(1, SubtitleChoice.forcedFor(tracks, "es", audio("spa", "Castellano")))
        assertEquals(0, SubtitleChoice.forcedFor(tracks, "es", audio("spa", "Latino")))
        assertEquals(0, SubtitleChoice.forcedFor(tracks, "es-419"))
    }

    @Test fun `plain Spanish picks the Castilian audio track and Latin America the Latino one`() {
        val tracks = listOf(audio("eng", "English"), audio("spa", "Spanish (Latino)"), audio("spa", "Spanish (Castellano)"))
        assertEquals(2, SubtitleChoice.spanishVariant(tracks, latinAmerica = false))
        assertEquals(1, SubtitleChoice.spanishVariant(tracks, latinAmerica = true))
        // Nothing names Spain: the Spanish track that isn't Latino.
        assertEquals(1, SubtitleChoice.spanishVariant(listOf(audio("spa", "LAT"), audio("spa", "Spanish")), latinAmerica = false))
        assertEquals(1, SubtitleChoice.spanishVariant(listOf(audio("es-419"), audio("es-ES")), latinAmerica = false))
        // One Spanish track, or two that can't be told apart: left to the player.
        assertNull(SubtitleChoice.spanishVariant(listOf(audio("eng"), audio("spa")), latinAmerica = false))
        assertNull(SubtitleChoice.spanishVariant(listOf(audio("spa", "Spanish"), audio("spa", "Spanish 2")), latinAmerica = false))
    }

    @Test fun `Spanish Latino and Espanol Latino are one Latin American claim`() {
        val latino = SourceLanguages.detect("Film.2024.1080p.WEB-DL.Spanish.Latino.mkv")
        assertTrue(latino.latinOnlyAudio)
        assertTrue("es" in latino.audio)
        assertTrue(SourceLanguages.detect("Film 2024 [Español Latino] 1080p").latinOnlyAudio)
        val dual = SourceLanguages.detect("Film.2024.1080p.Castellano.Latino.Ingles.mkv")
        assertFalse(dual.latinOnlyAudio)
        assertFalse(SourceLanguages.detect("Film 2024 [Castellano] 1080p").latinOnlyAudio)
    }

    @Test fun `plain Spanish sorts Castilian links before Latino-only ones, but not multi-audio with both`() {
        fun item(title: String) = SourceItem(title, "fixture", qualityHeight = 1080)
        val items = listOf(item("Film 2024 1080p Latino"), item("Film 2024 1080p English"), item("Film 2024 1080p Castellano"),
            item("Film 2024 1080p Castellano Latino Dual"))
        val spain = SourceLanguageOrder("es", "").sorted(items, SourceSortOrder()).map { it.title }
        assertEquals(listOf("Film 2024 1080p Castellano", "Film 2024 1080p Castellano Latino Dual"), spain.take(2).sorted())
        assertEquals("Film 2024 1080p Latino", spain[2])
        // Latino is still Spanish: above English.
        assertTrue(spain.indexOf("Film 2024 1080p Latino") < spain.indexOf("Film 2024 1080p English"))
        // Spanish (Latin America) keeps Latino first.
        val latin = SourceLanguageOrder(SourceLanguages.LATIN_SPANISH, "").sorted(items, SourceSortOrder()).map { it.title }
        assertTrue(latin.indexOf("Film 2024 1080p Latino") < latin.indexOf("Film 2024 1080p Castellano"))
    }

    @Test fun `the hole budget counts all files together and limits holes in a row`() {
        val policy = HolePolicy(maxTotal = 3, maxRun = 2)
        val a = Any(); val b = Any()
        assertTrue(policy.accept(a, 10))
        assertTrue(policy.accept(a, 11))
        assertFalse("three in a row", policy.accept(a, 12))
        assertFalse("three in a row, from the other side", policy.accept(a, 9))
        assertTrue(policy.accept(a, 10))                 // already filled: no new cost
        assertTrue(policy.accept(b, 5))
        assertFalse("over the total", policy.accept(b, 40))
        assertEquals(3, policy.filledCount)
    }

    @Test fun `forced only never asks for full subtitles`() {
        assertTrue(SubtitlePreferences.noFullSubtitles("off"))
        assertTrue(SubtitlePreferences.noFullSubtitles(SubtitlePreferences.FORCED_ONLY))
        assertFalse(SubtitlePreferences.noFullSubtitles("es"))
        assertFalse(SubtitlePreferences.noFullSubtitles(""))
    }

    @Test fun `forced only is a subtitle choice, not an audio language`() {
        assertTrue(SubtitlePreferences.LANGUAGES.any { it.first == SubtitlePreferences.FORCED_ONLY })
        assertFalse(AudioPreferences.LANGUAGES.any { it.first == SubtitlePreferences.FORCED_ONLY || it.first == "off" })
        assertFalse(SubtitlePreferences.FORCED_ONLY in AudioPreferences.COMMON_LANGUAGES)
    }

    @Test fun `a track named forced beats a full track wrongly flagged forced`() {
        // Dune (Spanish release, 2026-12-03 on the onn): "Sub Español" flags 3 (default + forced), "Sub Forzados" flags 1.
        val full = Format.Builder().setSampleMimeType("application/x-subrip").setLanguage("es").setLabel("Sub Español")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED).build()
        val forzados = Format.Builder().setSampleMimeType("application/x-subrip").setLanguage("es").setLabel("Sub Forzados")
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()
        assertEquals(1, SubtitleChoice.forcedFor(listOf(full, forzados), "es"))
        assertEquals(0, SubtitleChoice.forcedFor(listOf(forzados, full), "es"))
        // Names in the app's other languages, and a "Full"/"SDH" name cancelling a wrong flag.
        listOf("Forcés", "Erzwungen", "Forzati", "Geforceerd", "Forçadas", "Signs & Songs", "English [Forced]").forEach {
            assertTrue(it, SubtitleChoice.forced(text("xx", it)))
        }
        assertFalse(SubtitleChoice.forced(text("es", "Español Completo", forced = true)))
        assertFalse(SubtitleChoice.forced(text("en", "English SDH", forced = true)))
        assertFalse(SubtitleChoice.forced(text("fr", "Français")))
    }

    @Test fun `languages named before Subs or HC Subs are subtitles, not audio`() {
        val ts = SourceLanguages.detect("The.Odyssey.2026.INTERNAL.1080p.WEB-DL.AAC.x264-LUCY.Not.a.Web-Dl.TS.with.Spanish.and.Dutch.HC.Subs")
        assertFalse(ts.audio.toString(), "es" in ts.audio)
        assertTrue(ts.subtitles.toString(), "es" in ts.subtitles && "nl" in ts.subtitles)
        assertTrue("es" in SourceLanguages.detect("Film.2024.1080p.WEB.Spanish.Hardcoded.Subs").subtitles)
        // Real Spanish audio stays audio.
        assertTrue("es" in SourceLanguages.detect("Film.2024.1080p.SPANiSH.WEB-DL.x264").audio)
        assertTrue("es" in SourceLanguages.detect("Film.2024.MULTi.Spanish.English.Subs.1080p").audio)
    }
}
