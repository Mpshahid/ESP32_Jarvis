package com.jarvis.tab

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Places and routes from OpenStreetMap, no key needed:
 *  - finding a place or what is nearby: Nominatim (one request at a time, as its rules ask)
 *  - routes on foot, by bike or by car: the OSRM servers at routing.openstreetmap.de
 * All calls block: run them on a worker thread.
 */
object Places {
    data class Point(val lat: Double, val lon: Double)
    data class Place(val name: String, val address: String, val lat: Double, val lon: Double, val kind: String, val metres: Int?, val importance: Double = 0.0) {
        fun toJson(): JSONObject = JSONObject().put("name", name).put("address", address).put("lat", lat).put("lon", lon)
            .put("kind", kind).apply { if (metres != null) put("distance", distanceText(metres)).put("metres", metres) }
    }
    data class Route(val metres: Int, val seconds: Int, val steps: List<String>, val path: List<Point>)

    private const val UA = "Sofia-wall-panel/1.0 (personal home assistant; Android)"
    private var lastNominatim = 0L

    /** Up to [limit] places for [query]. With [near], within about [radiusKm] of it first, nearest first; anywhere if nothing is close. */
    fun find(query: String, near: Point?, limit: Int = 8, radiusKm: Double = 8.0): List<Place> {
        // "coffee shops near the British Museum": look for the kind of place around the named one
        var what = query.trim()
        var around = near
        Regex("^(.+?)\\s+(?:near|around|close to|next to|by|in)\\s+(.+)$", RegexOption.IGNORE_CASE).find(what)?.let { m ->
            val anchor = m.groupValues[2].trim().removePrefix("the ")
            if (!Regex("^(me|here|home|my (place|house|home|flat))$", RegexOption.IGNORE_CASE).matches(anchor)) {
                search(anchor, near?.let { "&viewbox=${box(it, 40.0)}" } ?: "", 1, near).firstOrNull()?.let { around = Point(it.lat, it.lon) }
            }
            what = m.groupValues[1]
        }
        val asked = what
        what = kind(what)
        val at = around ?: return search(what, "", limit, null)
        for (km in listOf(1.2, 4.0, radiusKm.coerceAtLeast(10.0), 30.0)) {       // nearest first: widen only if nothing is close
            val close = search(what, "&viewbox=${box(at, km)}&bounded=1", limit * 2, at)
                .filter { it.name.isNotBlank() }.sortedBy { it.metres ?: Int.MAX_VALUE }.take(limit)
            if (close.isNotEmpty()) return close
        }
        val anywhere = search(what, "&viewbox=${box(at, radiusKm)}", limit, at)
        // a kind of place ("gym", "gym and swimming pool") a country away is no answer; a name ("British Museum") can be far
        val isKind = what != asked.trim() || Regex("\\b(and|with|or|plus)\\b", RegexOption.IGNORE_CASE).containsMatchIn(asked)
        return if (isKind) anywhere.filter { (it.metres ?: 0) <= 80_000 } else anywhere
    }

    private fun box(c: Point, km: Double): String {
        val dLat = km / 111.0; val dLon = km / (111.0 * cos(Math.toRadians(c.lat))).coerceAtLeast(0.01)
        return "${c.lon - dLon},${c.lat + dLat},${c.lon + dLon},${c.lat - dLat}"
    }

    /** Everyday words -> the words OpenStreetMap's search knows ("coffee shops" -> "cafe"). Names pass through unchanged. */
    private fun kind(text: String): String {
        val t = text.lowercase().replace(Regex("\\b(some|any|a|the|good|nice|best|nearby|near me|close by|local|places?|to eat|to go)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
        // a gym with a pool is a leisure / sports centre on the map ("gym and swimming pool", "swimming and gym", "leisure centre")
        if (Regex("\\b(leisure|sports?) (centre|center|complex)\\b").containsMatchIn(t) ||
            (Regex("\\b(gym|fitness)").containsMatchIn(t) && Regex("\\b(swim|pool)").containsMatchIn(t))) return "sports centre"
        val words = mapOf(
            "coffee shop" to "cafe", "coffee" to "cafe", "cafe" to "cafe", "café" to "cafe", "tea room" to "cafe",
            "restaurant" to "restaurant", "food" to "restaurant", "eat" to "restaurant", "takeaway" to "fast food", "fast food" to "fast food",
            "pub" to "pub", "bar" to "bar", "park" to "park", "gym" to "gym", "fitness" to "gym", "supermarket" to "supermarket",
            "grocery" to "supermarket", "shop" to "shop", "chemist" to "pharmacy", "pharmacy" to "pharmacy", "hospital" to "hospital",
            "doctor" to "doctors", "gp" to "doctors", "dentist" to "dentist", "petrol" to "fuel", "fuel" to "fuel", "gas station" to "fuel",
            "atm" to "atm", "cash machine" to "atm", "bank" to "bank", "post office" to "post office", "library" to "library",
            "cinema" to "cinema", "museum" to "museum", "hotel" to "hotel", "train station" to "station", "station" to "station",
            "bus stop" to "bus stop", "parking" to "parking", "car park" to "parking", "mosque" to "mosque", "church" to "church",
            "temple" to "temple", "playground" to "playground", "swimming pool" to "swimming pool", "barber" to "hairdresser",
            "hairdresser" to "hairdresser", "bakery" to "bakery", "indian restaurant" to "indian restaurant",
        )
        val single = t.replace(Regex("(?<=[a-z])(ies)$"), "y").replace(Regex("(?<=[a-z]{3})s$"), "")
        return words[t] ?: words[single] ?: text.trim()           // whole phrases only: "British Museum" stays a name
    }

    /** One address or place name -> where it is (best match), or null. */
    fun locate(text: String, near: Point? = null): Place? {
        Regex("^\\s*(-?\\d+(?:\\.\\d+)?)\\s*,\\s*(-?\\d+(?:\\.\\d+)?)\\s*$").find(text)?.let { m ->
            val p = Point(m.groupValues[1].toDouble(), m.groupValues[2].toDouble())
            return Place(text.trim(), "", p.lat, p.lon, "point", near?.let { metres(it, p) })
        }
        if (near == null) return search(text, "", 1, null).firstOrNull()
        // A named place: the well-known one ("British Museum" in London) beats a small namesake nearby, unless the
        // nearby one is about as notable ("Tesco" -> the nearest Tesco). Score = how notable - a little per tenfold distance.
        val local = search(text, "&viewbox=${box(near, 15.0)}&bounded=1", 5, near)
        val wide = search(text, "&viewbox=${box(near, 60.0)}", 5, near)
        return (local + wide).maxByOrNull { it.importance - 0.12 * kotlin.math.log10(1 + (it.metres ?: 0) / 1000.0) }
    }

    private fun search(query: String, extra: String, limit: Int, from: Point?): List<Place> {
        synchronized(this) {
            val wait = 1100 - (System.currentTimeMillis() - lastNominatim)
            if (wait > 0) Thread.sleep(wait)
            lastNominatim = System.currentTimeMillis()
        }
        val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&addressdetails=1&accept-language=en&limit=$limit" +
            "&q=" + URLEncoder.encode(query, "UTF-8") + extra
        val arr = JSONArray(get(url))
        return List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val lat = o.getString("lat").toDouble(); val lon = o.getString("lon").toDouble()
            val full = o.optString("display_name")
            val name = o.optString("name").ifBlank { full.substringBefore(",") }
            Place(name, shortAddress(o.optJSONObject("address"), full), lat, lon,
                o.optString("type").replace('_', ' '), from?.let { metres(it, Point(lat, lon)) }, o.optDouble("importance", 0.0))
        }
    }

    private fun shortAddress(a: JSONObject?, full: String): String {
        if (a == null) return full.split(",").drop(1).take(3).joinToString(",").trim()
        val street = listOf(a.optString("house_number"), a.optString("road")).filter { it.isNotBlank() }.joinToString(" ")
        val area = a.optString("suburb").ifBlank { a.optString("neighbourhood") }
        val town = a.optString("city").ifBlank { a.optString("town").ifBlank { a.optString("village") } }
        return listOf(street, area, town, a.optString("postcode")).filter { it.isNotBlank() }.distinct().joinToString(", ")
    }

    /** [mode] walk | cycle | drive. */
    fun route(from: Point, to: Point, mode: String): Route {
        val profile = when (mode) { "walk" -> "routed-foot"; "cycle" -> "routed-bike"; else -> "routed-car" }
        val url = "https://routing.openstreetmap.de/$profile/route/v1/driving/${from.lon},${from.lat};${to.lon},${to.lat}" +
            "?overview=full&geometries=geojson&steps=true"
        val j = JSONObject(get(url))
        if (j.optString("code") != "Ok") throw IllegalStateException(j.optString("message", "no route found"))
        val r = j.getJSONArray("routes").getJSONObject(0)
        val coords = r.getJSONObject("geometry").getJSONArray("coordinates")
        val path = List(coords.length()) { val c = coords.getJSONArray(it); Point(c.getDouble(1), c.getDouble(0)) }
        val steps = ArrayList<String>()
        val legs = r.getJSONArray("legs")
        for (l in 0 until legs.length()) {
            val st = legs.getJSONObject(l).getJSONArray("steps")
            for (i in 0 until st.length()) {
                val s = st.getJSONObject(i)
                val m = s.getJSONObject("maneuver")
                val type = m.optString("type"); val mod = m.optString("modifier").replace("uturn", "U-turn")
                val road = s.optString("name").ifBlank { s.optString("ref") }
                val dist = s.optDouble("distance", 0.0).roundToInt()
                val text = when (type) {
                    "depart" -> "Head off" + (if (road.isNotBlank()) " along $road" else "")
                    "arrive" -> "Arrive at the destination"
                    "roundabout", "rotary" -> "At the roundabout take exit ${m.optInt("exit", 1)}" + (if (road.isNotBlank()) " onto $road" else "")
                    "continue", "new name" -> "Continue" + (if (road.isNotBlank()) " on $road" else "")
                    else -> (if (mod.isNotBlank()) "Turn $mod" else type.replaceFirstChar { it.uppercase() }) + (if (road.isNotBlank()) " onto $road" else "")
                }
                steps += if (type == "arrive" || dist < 1) text else "$text, ${distanceText(dist)}"
            }
        }
        return Route(r.getDouble("distance").roundToInt(), r.getDouble("duration").roundToInt(), steps, path)
    }

    fun metres(a: Point, b: Point): Int {
        val r = 6_371_000.0
        val dLat = Math.toRadians(b.lat - a.lat); val dLon = Math.toRadians(b.lon - a.lon)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2) * sin(dLon / 2)
        return (2 * r * atan2(sqrt(h), sqrt(1 - h))).roundToInt()
    }

    /** UK style: yards / miles, with km alongside. */
    fun distanceText(m: Int): String = when {
        m < 400 -> "${(m * 1.0936 / 10).roundToInt() * 10} yards"
        else -> "%.1f miles (%.1f km)".format(m / 1609.34, m / 1000.0)
    }

    fun durationText(s: Int): String {
        val min = (s + 30) / 60
        return if (min < 60) "$min min" else "${min / 60} h ${min % 60} min"
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 10_000; c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", UA); c.setRequestProperty("Accept-Language", "en-GB,en")
            if (c.responseCode !in 200..299) throw IllegalStateException("map service answered ${c.responseCode}")
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
}
