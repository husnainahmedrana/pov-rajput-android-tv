package dev.pov.tv.data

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
     * A channel without a guide is asked again after half an hour.
     */
    fun fresh(list: List<IptvProgramme>, at: Long, now: Long): Boolean {
        if (list.isEmpty()) return now - at < HOUR / 2
        return now - at < HOUR && list.count { it.stop > now } >= 2
    }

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
