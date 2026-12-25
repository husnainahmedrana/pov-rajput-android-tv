package dev.pov.tv

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TrailerLanguageTest {
    private fun choice(code: String) = TrailerLanguage.CHOICES.first { it.code == code }
    private fun r(id: String, title: String, seconds: Int = 150) = TrailerLanguage.Result(id.padEnd(11, 'x'), title, seconds)

    @Test fun `castilian keeps Spain's dub and skips English, Latin American, subtitled and reaction videos`() {
        val results = listOf(
            r("en", "Gladiator II | Official Trailer (2024 Movie)"),
            r("lat", "ROBOT SALVAJE Tráiler Español Latino (2024)"),
            r("sub", "Breaking Bad Trailer primera temporada Sub- Español"),
            r("react", "Reacción al tráiler en español"),
            r("short", "GLADIATOR 2 Tráiler Español", seconds = 20),
            r("es1", "GLADIATOR 2 Tráiler 2 Español (2024) Denzel Washington"),
            r("es2", "El robot salvaje | Tráiler oficial en castellano"),
        )
        assertEquals(listOf("es1", "es2").map { it.padEnd(11, 'x') }, TrailerLanguage.pick(results, choice("es-ES")))
        assertEquals(listOf("lat").map { it.padEnd(11, 'x') }, TrailerLanguage.pick(results.take(2), choice("es-MX")))
    }

    @Test fun `castilian puts Spain's studio channel first and skips Mexico's`() {
        val results = listOf(
            TrailerLanguage.Result("aggregator1", "LA ODISEA Tráiler Oficial Español (2026)", 129, "Trailers In Spanish"),
            TrailerLanguage.Result("mexico00000", "La Odisea | Tráiler Oficial (Universal Pictures)", 145, "Universal Pictures México"),
            TrailerLanguage.Result("spain000000", "LA ODISEA - Tráiler Oficial (Universal Pictures) HD", 145, "Universal Spain"),
            TrailerLanguage.Result("english0000", "The Odyssey | Official New Trailer", 152, "Universal Pictures"),
        )
        assertEquals(listOf("spain000000", "aggregator1"), TrailerLanguage.pick(results, choice("es-ES")))
        assertEquals(listOf("mexico00000", "aggregator1"), TrailerLanguage.pick(results, choice("es-MX")))
    }

    @Test fun `a TMDB video named as another country's dub or a subtitled copy doesn't fit`() {
        val spain = choice("es-ES")
        assertEquals(false, TrailerLanguage.fits("Casino Royale Tráiler Español Latino", spain))
        assertEquals(false, TrailerLanguage.fits("Breaking Bad Trailer Sub- Español", spain))
        assertEquals(true, TrailerLanguage.fits("Casino Royale Trailer Español HD", spain))
    }

    @Test fun `a studio channel's trailer for another title far down the results is not taken`() {
        val results = listOf(
            TrailerLanguage.Result("english0000", "How I Met Your Mother | Trailer", 114, "Henry Page"),
            TrailerLanguage.Result("subtitled00", "How I Met Your Mother - trailer (sub español)", 114, "EdGedeon64"),
            TrailerLanguage.Result("other000000", "Cómo conocí a tu madre trailer HD", 61, "Muviteca"),
            TrailerLanguage.Result("spain000000", "Cómo conocí a vuestra madre (2005 - 2014) [Tráiler ESPAÑOL ESPAÑA]", 54, "Susana López"),
            TrailerLanguage.Result("latam000000", "HIMYM: La película | Tráiler Oficial", 114, "How I Met Your Mother Latinoamérica"),
            TrailerLanguage.Result("spinoff0000", "Trailer Como Conocí a Vuestro Padre en Español", 99, "somosseries"),
            TrailerLanguage.Result("netflix0000", "Hermanastras (EN ESPAÑOL) | Tráiler oficial | Netflix España", 157, "Netflix España"),
            TrailerLanguage.Result("named000000", "How I Met Your Mother: tráiler en castellano", 90, "Someone"),
        )
        assertEquals(listOf("spain000000", "named000000"), TrailerLanguage.pick(results, choice("es-ES"), "How I Met Your Mother"))
    }

    @Test fun `a trailer with YouTube's English dub as default plays its Spanish track`() {
        fun format(itag: Int, id: String?, default: Boolean, bitrate: Int) = org.json.JSONObject()
            .put("url", "https://rr1.googlevideo.com/$itag").put("contentLength", 1000).put("bitrate", bitrate)
            .put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
            .apply { if (id != null) put("audioTrack", org.json.JSONObject().put("id", id).put("audioIsDefault", default)) }
        val video = org.json.JSONObject().put("url", "https://rr1.googlevideo.com/v").put("contentLength", 5000)
            .put("mimeType", "video/mp4; codecs=\"avc1.4d401f\"").put("height", 720)
        val response = org.json.JSONObject().put("playabilityStatus", org.json.JSONObject().put("status", "OK"))
            .put("streamingData", org.json.JSONObject().put("adaptiveFormats", org.json.JSONArray()
                .put(video).put(format(140, "en-US.10", true, 130_000)).put(format(141, "es-US.4", false, 128_000))))
        assertEquals("https://rr1.googlevideo.com/141", dev.pov.tv.data.NativeTrailerSource.parse(response, language = "es-ES")?.audio?.url)
        assertEquals("https://rr1.googlevideo.com/140", dev.pov.tv.data.NativeTrailerSource.parse(response)?.audio?.url)
    }

    @Test fun `a one-word title takes only trailers that name it, not similar names YouTube ranks first`() {
        val results = listOf(
            TrailerLanguage.Result("digger00000", "DIGGER | Tráiler Oficial", 150, "Warner Bros. Pictures España"),
            TrailerLanguage.Result("digger11111", "DIGGER Tráiler Oficial Español (2026) Tom Cruise", 150, "Trailers In Spanish"),
            TrailerLanguage.Result("dig00000000", "DIG | Tráiler oficial en español", 120, "Someone"),
        )
        assertEquals(listOf("dig00000000"), TrailerLanguage.pick(results, choice("es-ES"), "DIG"))
        // Two words or more: YouTube's first places are trusted (a Spanish title can differ completely).
        val odyssey = listOf(TrailerLanguage.Result("spain000000", "LA ODISEA - Tráiler Oficial (Universal Pictures) HD", 145, "Universal Spain"))
        assertEquals(listOf("spain000000"), TrailerLanguage.pick(odyssey, choice("es-ES"), "The Odyssey"))
    }

    @Test fun `a title of a similar name is another title, even among YouTube's first places`() {
        val results = listOf(
            TrailerLanguage.Result("english0000", "Hansel & Gretel's Halloween Exclusive Trailer (2026)", 118, "Fandango"),
            TrailerLanguage.Result("subtitled00", "Hansel & Gretel's Halloween (2026) HD Trailer Teaser Subtitulado Español", 31, "Medianoche Macabra"),
            TrailerLanguage.Result("sleeping000", "Hansel y Gretel: Misión Bella Durmiente - Trailer español", 84, "Trailers y Estrenos"),
            TrailerLanguage.Result("witchhunter", "HANSEL Y GRETEL: CAZADORES DE BRUJAS - Primer Trailer", 131, "Paramount Pictures Spain"),
            TrailerLanguage.Result("named000000", "HANSEL AND GRETEL'S HALLOWEEN Tráiler Español (2026)", 127, "Someone"),
        )
        assertEquals(listOf("named000000"), TrailerLanguage.pick(results, choice("es-ES"), "Hansel & Gretel's Halloween"))
    }

    @Test fun `a one-word title must open the video's title`() {
        val results = listOf(
            TrailerLanguage.Result("chirp000000", "CHIRP, EL INVESTIGATOR DE HONEY HILLS Tráiler Español (2026)", 150, "ONE Media Español"),
            TrailerLanguage.Result("honey000000", "HONEY | Tráiler oficial en español", 120, "Someone"),
        )
        assertEquals(listOf("honey000000"), TrailerLanguage.pick(results, choice("es-ES"), "Honey"))
    }

    @Test fun `a results page is read from its initial data, not from every video id on it`() {
        val html = """<script>var ytInitialData = {"contents":{"a":[
            {"adSlotRenderer":{"videoId":"adadadadada"}},
            {"reelShelfRenderer":{"items":[{"videoRenderer":{"videoId":"shortshorts","title":{"runs":[{"text":"x"}]}}}]}},
            {"videoRenderer":{"videoId":"abcdefghijk","title":{"runs":[{"text":"Tráiler "},{"text":"castellano"}]},"lengthText":{"simpleText":"2:05"}}}
            ]}};</script>"""
        assertEquals(listOf(TrailerLanguage.Result("abcdefghijk", "Tráiler castellano", 125)), TrailerLanguage.results(html))
    }

    @Test fun `a searched trailer must plainly be this title's`() {
        val dhoom = listOf(r("two", "DHOOM:2 | Official Trailer | Hrithik Roshan"), r("fan", "Dhoom 2004 Movie Trailer"), r("yrf", "Dhoom | Official Trailer | John Abraham"),
            r("four", "DHOOM 4 Trailer | Concept Trailer"), r("full", "Dhoom | Trailer", seconds = 5800), r("tease", "DHOOM - Teaser"))
        assertEquals(listOf("fan", "yrf").map { it.padEnd(11, 'x') }, TrailerLanguage.pickNamed(dhoom, "Dhoom", "2004"))
        val honey = listOf(r("two", "Honey 2 Official Trailer (HD)"), r("boy", "Honey Boy Official Trailer"), r("moon", "Honeymoon Official Trailer"),
            r("old", "Honey (2010) Official Trailer"), r("ok", "Honey (2003) Official Trailer | Screen Bites"), r("spot", "Honey Movie Trailer 2003 - TV Spot"))
        assertEquals(listOf("ok".padEnd(11, 'x')), TrailerLanguage.pickNamed(honey, "Honey", "2003"))
        assertEquals(emptyList<String>(), TrailerLanguage.pickNamed(listOf(r("part", "Dune: Part Two | Official Trailer")), "Dune", "2021"))
        assertEquals(1, TrailerLanguage.pickNamed(listOf(r("war", "1917 - Official Trailer [HD]")), "1917", "2019").size)
    }
}
