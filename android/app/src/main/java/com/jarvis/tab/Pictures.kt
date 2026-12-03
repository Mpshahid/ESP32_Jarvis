package com.jarvis.tab

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Picture search for "show me pictures of …", without any API key: Openverse (openly licensed images from Flickr,
 * Wikimedia and museums), and Wikimedia Commons when Openverse finds nothing or can't be reached.
 */
object Pictures {
    private const val TAG = "Jarvis"
    private const val UA = "Sofia-wall-panel/1.0 (personal home assistant; Android)"

    class Picture(val url: String, val thumb: String, val title: String, val credit: String, val page: String) {
        fun toJson(): JSONObject = JSONObject().put("url", url).put("thumb", thumb).put("title", title).put("credit", credit).put("page", page)
    }

    /** Up to [limit] pictures for [query]. Blocking: worker thread. */
    fun search(query: String, limit: Int = 18): List<Picture> {
        val q = query.trim().ifEmpty { return emptyList() }
        val open = runCatching { openverse(q, limit) }.onFailure { Log.w(TAG, "openverse: ${it.message}") }.getOrDefault(emptyList())
        if (open.size >= 6) return open
        val commons = runCatching { commons(q, limit) }.onFailure { Log.w(TAG, "commons: ${it.message}") }.getOrDefault(emptyList())
        return (open + commons).distinctBy { it.url }.take(limit)
    }

    private fun openverse(q: String, limit: Int): List<Picture> {
        val o = get("https://api.openverse.org/v1/images/?q=${enc(q)}&page_size=$limit&mature=false")
        val arr = o.optJSONArray("results") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { r ->
            val url = r.optString("url").takeIf { it.startsWith("https://") } ?: return@mapNotNull null
            Picture(url, r.optString("thumbnail").ifBlank { url }, r.optString("title").ifBlank { q },
                listOf(r.optString("creator"), r.optString("source"), r.optString("license").uppercase().let { if (it.isBlank()) "" else "CC $it" })
                    .filter { it.isNotBlank() }.joinToString(" · "), r.optString("foreign_landing_url"))
        }
    }

    private fun commons(q: String, limit: Int): List<Picture> {
        val o = get("https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search&gsrnamespace=6&gsrlimit=$limit" +
            "&gsrsearch=${enc("$q filetype:bitmap")}&prop=imageinfo&iiprop=url|extmetadata&iiurlwidth=640")
        val pages = o.optJSONObject("query")?.optJSONObject("pages") ?: return emptyList()
        return pages.keys().asSequence().mapNotNull { pages.optJSONObject(it) }.sortedBy { it.optInt("index") }.mapNotNull { p ->
            val info = p.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@mapNotNull null
            val meta = info.optJSONObject("extmetadata")
            fun m(k: String) = meta?.optJSONObject(k)?.optString("value").orEmpty().replace(Regex("<[^>]+>"), "").trim()
            Picture(info.optString("url"), info.optString("thumburl").ifBlank { info.optString("url") },
                p.optString("title").removePrefix("File:").substringBeforeLast('.'),
                listOf(m("Artist"), "Wikimedia Commons", m("LicenseShortName")).filter { it.isNotBlank() }.joinToString(" · ").take(120),
                info.optString("descriptionurl"))
        }.filter { it.url.startsWith("https://") }.toList()
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String): JSONObject {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 5_000; c.readTimeout = 6_000           // slow sources give way to the next one
            c.setRequestProperty("User-Agent", UA); c.setRequestProperty("Accept", "application/json")
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            return JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }

    fun toJson(query: String, list: List<Picture>): JSONObject = JSONObject().put("query", query).put("items", JSONArray(list.map { it.toJson() }))
}
