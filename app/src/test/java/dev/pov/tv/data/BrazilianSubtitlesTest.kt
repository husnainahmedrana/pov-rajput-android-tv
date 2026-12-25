package dev.pov.tv.data

import androidx.media3.common.Format
import dev.pov.tv.AudioPreferences
import dev.pov.tv.SubtitleChoice
import dev.pov.tv.SubtitlePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BrazilianSubtitlesTest {
    private val movie = PlaybackIdentity("tt1234567", "movie", "Movie")
    private fun answer(vararg langs: String) = langs.withIndex().joinToString(",", "{\"subtitles\":[", "]}") { (i, lang) -> """{"url":"https://subs.example/$i.srt","lang":"$lang"}""" }
    private fun find(language: String, vararg langs: String) = ExternalSubtitles(fetch = { answer(*langs) }).find(movie, language, "Movie.mkv").map { it.url.substringAfterLast('/')[0].digitToInt() to it.language }

    @Test fun tagsAreToldApart() {
        listOf("pob", "pb", "pt-BR", "pt_br", "Portuguese (BR)", "Brazilian Portuguese", "Português (Brasil)", "portuguese-br").forEach { assertTrue(it, ExternalSubtitles.brazilian(it)) }
        listOf("por", "pt", "pt-PT", "Portuguese", "Português (Portugal)", "bre", "English").forEach { assertFalse(it, ExternalSubtitles.brazilian(it)) }
    }

    @Test fun eachChoiceComesFirstAndTheOtherIsKept() {
        assertEquals(listOf(1 to "pt-BR", 0 to "pt"), find("pt-BR", "por", "pob"))
        assertEquals(listOf(1 to "pt", 0 to "pt-BR"), find("pt", "pob", "por"))
        assertEquals(listOf(0 to "pt"), find("pt-BR", "por", "eng"))
        assertEquals(listOf(0 to "pt-BR"), find("pt", "pob"))
        assertEquals(listOf(1 to "en"), find("en", "pob", "eng"))
    }

    @Test fun onlyTheSubtitleListOffersIt() {
        assertTrue(SubtitlePreferences.LANGUAGES.any { it.first == "pt-BR" && it.second != SubtitlePreferences.LANGUAGES.first { p -> p.first == "pt" }.second })
        SubtitlePreferences.COMMON_LANGUAGES.forEach { code -> assertTrue(code, SubtitlePreferences.LANGUAGES.any { it.first == code }) }
        assertTrue((AudioPreferences.LANGUAGES.map { it.first } + AudioPreferences.COMMON_LANGUAGES).none { it == "pt-BR" })
        assertEquals("pt", SubtitlePreferences.forLinks("pt-BR")); assertEquals("", SubtitlePreferences.forLinks("off")); assertEquals("en", SubtitlePreferences.forLinks("en"))
    }

    @Test fun builtInTracksWithTheSameTagAreToldApartByName() {
        fun track(language: String, label: String?) = Format.Builder().setLanguage(language).setLabel(label).build()
        val both = listOf(track("en", null), track("por", "European"), track("por", "Brazilian"))
        assertEquals(2, SubtitleChoice.portugueseVariant(both, true)); assertEquals(1, SubtitleChoice.portugueseVariant(both, false))
        assertNull(SubtitleChoice.portugueseVariant(both.take(2), true))
    }

    @Test fun automaticTakesTheDevicesLanguageOverAForeignForcedDefault() {
        fun track(language: String, forced: Boolean = false) = androidx.media3.common.Format.Builder().setLanguage(language)
            .setLabel(if (forced) "FORCED" else null).setSelectionFlags(if (forced) 3 else 0).build()
        val italian = listOf(track("en"), track("it", true), track("it"))
        org.junit.Assert.assertEquals(0, dev.pov.tv.SubtitleChoice.automatic(italian, 1, "en", "it"))
        // Not in the file: the forced track only with its own audio.
        org.junit.Assert.assertNull(dev.pov.tv.SubtitleChoice.automatic(italian, 1, "de", "it"))
        org.junit.Assert.assertEquals(dev.pov.tv.SubtitleChoice.OFF, dev.pov.tv.SubtitleChoice.automatic(italian, 1, "de", "en"))
        org.junit.Assert.assertNull(dev.pov.tv.SubtitleChoice.automatic(italian, 0, "en", "en"))
    }
}
