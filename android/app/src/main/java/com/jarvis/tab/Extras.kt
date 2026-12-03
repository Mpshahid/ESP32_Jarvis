package com.jarvis.tab

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Finding something to play: YouTube's own search page, read like a browser would (no API key). */
object YouTube {
    class Video(val id: String, val title: String)

    private val RESULT = Regex("\"videoRenderer\":\\{\"videoId\":\"([\\w-]{11})\".{0,1500}?\"title\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"\\}",
        RegexOption.DOT_MATCHES_ALL)

    /** Up to eight videos for [query], best match first. Blocking. */
    fun search(query: String): List<Video> {
        val c = URL("https://www.youtube.com/results?hl=en&search_query=" + URLEncoder.encode(query, "UTF-8")).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000; c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36")
            c.setRequestProperty("Accept-Language", "en-GB,en;q=0.9")
            c.setRequestProperty("Cookie", "SOCS=CAI; CONSENT=YES+1")      // skip the cookie-consent interstitial
            val html = c.inputStream.bufferedReader().use { it.readText() }
            val out = LinkedHashMap<String, Video>()
            for (m in RESULT.findAll(html)) {
                val id = m.groupValues[1]
                val title = runCatching { JSONObject("{\"t\":\"${m.groupValues[2]}\"}").getString("t") }.getOrDefault(m.groupValues[2])
                out.putIfAbsent(id, Video(id, title))
                if (out.size >= 8) break
            }
            if (out.isEmpty()) {
                // YouTube sometimes serves a newer page layout: take the video ids in page order, with a title when one is near
                for (m in Regex("\"videoId\":\"([\\w-]{11})\"").findAll(html)) {
                    val id = m.groupValues[1]
                    if (out.containsKey(id)) continue
                    val near = html.substring(m.range.last, minOf(html.length, m.range.last + 3000))
                    val t = Regex("\"(?:content|simpleText|text)\":\"([^\"]{6,120})\"").find(near)?.groupValues?.get(1)
                    out[id] = Video(id, t?.let { runCatching { JSONObject("{\"t\":\"$it\"}").getString("t") }.getOrDefault(it) } ?: query)
                    if (out.size >= 8) break
                }
            }
            return out.values.toList()
        } finally { c.disconnect() }
    }
}

/**
 * Looking things up quietly, the way an agent does: nothing opens on screen. Used by AI providers that have no
 * web search of their own (Claude uses Anthropic's built-in search instead, see Brain) and for reading a page.
 */
object Web {
    private val RESULT = Regex("class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>.*?class=\"result__snippet\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL)
    private val TAGS = Regex("<[^>]+>")

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000; c.readTimeout = 20_000; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36")
            c.setRequestProperty("Accept-Language", "en-GB,en;q=0.9")
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            val charset = Regex("charset=([\\w-]+)").find(c.contentType.orEmpty())?.groupValues?.get(1)
                ?.let { runCatching { java.nio.charset.Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
            val buf = java.io.ByteArrayOutputStream(); val chunk = ByteArray(16_384)
            c.inputStream.use { ins -> while (buf.size() < 700_000) { val n = ins.read(chunk); if (n <= 0) break; buf.write(chunk, 0, n) } }
            return String(buf.toByteArray(), charset)
        } finally { c.disconnect() }
    }

    private fun plain(html: String): String =
        android.text.Html.fromHtml(TAGS.replace(html, " "), android.text.Html.FROM_HTML_MODE_LEGACY).toString().replace(Regex("\\s+"), " ").trim()

    /** Up to eight results for [query]: title, address and snippet of each, as text. Blocking. */
    fun search(query: String): String {
        val page = get("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(query, "UTF-8"))
        return RESULT.findAll(page).take(8).joinToString("\n\n") { m ->
            val href = m.groupValues[1]
            val url = Regex("uddg=([^&]+)").find(href)?.let { java.net.URLDecoder.decode(it.groupValues[1], "UTF-8") } ?: href
            plain(m.groupValues[2]) + "\n" + url + "\n" + plain(m.groupValues[3])
        }
    }

    /** The readable text of a page (about 6000 characters): the article or main part when the page marks one. Blocking. */
    fun read(url: String): String {
        var page = get(url)
        page = Regex("(?is)<(script|style|noscript|svg|head|nav|footer|header|form)\\b.*?</\\1>").replace(page, " ")
        page = Regex("(?s)<!--.*?-->").replace(page, " ")
        val part = (Regex("(?is)<article\\b.*</article>").find(page) ?: Regex("(?is)<main\\b.*</main>").find(page))?.value
        var body = if (part != null && part.length > 1500) part else page
        body = Regex("(?i)</(p|div|li|h[1-6]|tr)>|<br\\s*/?>").replace(body, "\n")
        val text = body.lines().map { plain(it) }.filter { it.isNotEmpty() }.joinToString("\n")
        return text.take(6000)
    }
}

/** The calendars synced on the tablet (the device's own Google / Samsung account). Needs the calendar permissions. */
object Cal {
    private val stamp get() = SimpleDateFormat("EEE d MMM HH:mm", Locale.UK)

    /** Events from now until [days] days ahead, soonest first. */
    fun events(context: Context, days: Int): JSONArray {
        val begin = System.currentTimeMillis()
        return between(context, begin, begin + days.coerceIn(1, 31) * 86_400_000L, 40)
    }

    /** Every event of the current calendar month (for the month grid on the HUD). */
    fun thisMonth(context: Context): JSONArray {
        val c = java.util.Calendar.getInstance().apply { set(java.util.Calendar.DAY_OF_MONTH, 1); set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0); set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0) }
        val begin = c.timeInMillis
        c.add(java.util.Calendar.MONTH, 1)
        return between(context, begin, c.timeInMillis - 1, 120)
    }

    private fun between(context: Context, begin: Long, end: Long, limit: Int): JSONArray {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also { ContentUris.appendId(it, begin); ContentUris.appendId(it, end) }.build()
        val cols = arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION, CalendarContract.Instances.CALENDAR_DISPLAY_NAME)
        val out = JSONArray()
        context.contentResolver.query(uri, cols, null, null, CalendarContract.Instances.BEGIN + " ASC")?.use { c ->
            while (c.moveToNext() && out.length() < limit) {
                val allDay = c.getInt(3) != 0
                out.put(JSONObject().put("title", c.getString(0) ?: "(no title)").put("ms", c.getLong(1)).put("allDay", allDay)
                    .put("start", if (allDay) SimpleDateFormat("EEE d MMM", Locale.UK).format(Date(c.getLong(1))) + " (all day)" else stamp.format(Date(c.getLong(1))))
                    .put("end", stamp.format(Date(c.getLong(2))))
                    .put("location", c.getString(4)?.takeIf { it.isNotBlank() } ?: JSONObject.NULL)
                    .put("calendar", c.getString(5) ?: ""))
            }
        }
        return out
    }

    /** Adds an event to the tablet's main writable calendar; returns that calendar's name, or null if there is none. */
    fun add(context: Context, title: String, startMs: Long, endMs: Long, location: String?): String? {
        var id = -1L; var name = ""
        context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI,
            arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME),
            "${CalendarContract.Calendars.VISIBLE} = 1 AND ${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR}",
            null, "${CalendarContract.Calendars.IS_PRIMARY} DESC")?.use { c ->
            if (c.moveToFirst()) { id = c.getLong(0); name = c.getString(1) ?: "calendar" }
        }
        if (id < 0) return null
        context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, id)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, startMs)
            put(CalendarContract.Events.DTEND, endMs)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            if (!location.isNullOrBlank()) put(CalendarContract.Events.EVENT_LOCATION, location)
        }) ?: return null
        return name
    }
}
