package dev.pov.tv.data

import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.BufferedInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPInputStream

/** Reading IPTV TV guides: Xtream's short guide for one channel, and XMLTV files named by playlists. */
internal object IptvGuide {
    private const val HOUR = 60 * 60 * 1000L
    private const val DESCRIPTION = 400

    /**
     * Whether a kept guide can still be shown: it was asked within the hour and still holds what is on now and next.
     * One programme on now still needs its next looked for, but a single programme still to come is all a channel
     * may offer, so that is kept too. A channel without a guide is asked again after half an hour.
     */
    fun fresh(list: List<IptvProgramme>, at: Long, now: Long): Boolean {
        if (list.isEmpty()) return now - at < HOUR / 2
        if (now - at >= HOUR) return false
        val ahead = list.filter { it.stop > now }
        return ahead.size >= 2 || (ahead.size == 1 && ahead[0].start > now)
    }

    /** The programme on at [now]: started, and not yet stopped (a programme starting now wins over one ending now). */
    fun onNow(list: List<IptvProgramme>, now: Long): IptvProgramme? =
        list.firstOrNull { it.start <= now && it.stop > now }

    /** How far through [programme] [now] is, as a share for a progress bar (a sliver at the very start). */
    fun progress(programme: IptvProgramme, now: Long): Float =
        if (programme.stop <= programme.start) 1f
        else ((now - programme.start).toFloat() / (programme.stop - programme.start)).coerceIn(0.02f, 1f)

    /** Longest a channel card waits before it looks at its guide again, so its progress bar keeps moving. */
    private const val REFRESH_MAX_MS = 30_000L
    private const val REFRESH_MIN_MS = 1_000L

    /**
     * When a channel card should look at its guide again: when the programme on now ends (or the next one
     * starts, across a gap), and at most [REFRESH_MAX_MS] from now so progress advances between programmes.
     * With nothing ahead left, the card asks for a fresh guide on this cadence instead.
     */
    fun nextRefresh(list: List<IptvProgramme>, now: Long): Long {
        val until = onNow(list, now)?.let { it.stop - now }
            ?: list.firstOrNull { it.start > now }?.let { it.start - now }
            ?: REFRESH_MAX_MS
        return until.coerceIn(REFRESH_MIN_MS, REFRESH_MAX_MS)
    }

    /** A channel's programmes as the player carries them: a JSON array of title/start/stop ("t"/"s"/"e"); "" for none. */
    fun toJson(list: List<IptvProgramme>): String = if (list.isEmpty()) "" else JSONArray().apply {
        list.forEach { put(JSONObject().put("t", it.title).put("s", it.start).put("e", it.stop)) }
    }.toString()

    /** The player's programmes back from [toJson]'s JSON (blank or unreadable means none). */
    fun fromJson(epg: String): List<Triple<String, Long, Long>> = runCatching {
        val array = JSONArray(epg.ifBlank { "[]" })
        (0 until array.length()).mapNotNull { array.optJSONObject(it) }.map { Triple(it.optString("t"), it.optLong("s"), it.optLong("e")) }
    }.getOrDefault(emptyList())

    /** Xtream "get_short_epg": titles come base64-encoded, times as epoch seconds. */
    fun shortEpg(json: JSONObject): List<IptvProgramme> {
        val listings = json.optJSONArray("epg_listings") ?: return emptyList()
        return (0 until listings.length()).mapNotNull { listings.optJSONObject(it) }.mapNotNull { item ->
            val start = item.optString("start_timestamp").toLongOrNull()?.times(1000) ?: return@mapNotNull null
            val stop = (item.optString("stop_timestamp").ifBlank { item.optString("end_timestamp") }).toLongOrNull()?.times(1000) ?: return@mapNotNull null
            val title = text(item.optString("title")).ifBlank { return@mapNotNull null }
            if (stop > start) IptvProgramme(title.take(200), start, stop, text(item.optString("description")).take(DESCRIPTION)) else null
        }.sortedBy { it.start }
    }

    /** A base64 title decoded; a plain one (some panels send it so) kept as it is. */
    internal fun text(value: String): String {
        val raw = value.trim()
        if (raw.isEmpty()) return ""
        val decoded = runCatching { String(Base64.getDecoder().decode(raw), Charsets.UTF_8) }.getOrNull()
        return (if (decoded != null && decoded.none { it == '�' || (it.isISOControl() && it != '\n') }) decoded else raw)
            .replace('\n', ' ').replace('\t', ' ').trim()
    }

    /**
     * Streams an XMLTV file (gzipped or not) and hands over each programme of a channel in [wanted]; the rest is
     * skipped as it is read, so a guide of 100 MB never sits in memory.
     */
    fun readXmltv(input: InputStream, wanted: Set<String>, each: (String, IptvProgramme) -> Unit) {
        val buffered = BufferedInputStream(input)
        buffered.mark(2)
        val gzip = buffered.read() == 0x1f && buffered.read() == 0x8b
        buffered.reset()
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(if (gzip) GZIPInputStream(buffered) else buffered, null)
        var channel: String? = null; var start = 0L; var stop = 0L; var title = ""; var description = ""; var inTitle = false; var inDescription = false
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "programme" -> {
                        val id = parser.getAttributeValue(null, "channel")
                        channel = id?.takeIf { it in wanted }
                        start = channel?.let { time(parser.getAttributeValue(null, "start")) } ?: 0L
                        stop = channel?.let { time(parser.getAttributeValue(null, "stop")) } ?: 0L
                        title = ""; description = ""
                    }
                    "title" -> inTitle = channel != null && title.isEmpty()
                    "desc" -> inDescription = channel != null && description.isEmpty()
                }
                XmlPullParser.TEXT -> if (inTitle) title += parser.text else if (inDescription) description += parser.text
                XmlPullParser.END_TAG -> when (parser.name) {
                    "title" -> inTitle = false
                    "desc" -> inDescription = false
                    "programme" -> {
                        val id = channel
                        if (id != null && start > 0 && stop > start && title.isNotBlank()) each(id, IptvProgramme(title.trim().take(200), start, stop, description.trim().take(DESCRIPTION)))
                        channel = null
                    }
                }
            }
            event = parser.next()
        }
    }

    /** XMLTV time: "20261206183000 +0500" (no offset means UTC). */
    internal fun time(value: String?): Long? {
        val text = value?.trim().orEmpty()
        if (text.length < 14) return null
        return runCatching {
            val digits = text.substring(0, 14)
            val offset = text.substring(14).trim()
            val format = SimpleDateFormat(if (offset.isEmpty()) "yyyyMMddHHmmss" else "yyyyMMddHHmmss Z", Locale.US)
            if (offset.isEmpty()) format.timeZone = TimeZone.getTimeZone("UTC")
            format.parse(if (offset.isEmpty()) digits else "$digits $offset")?.time
        }.getOrNull()
    }
}
