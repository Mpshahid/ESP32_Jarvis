package com.jarvis.tab

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Current weather and a short forecast from wttr.in (no key; located by the tablet's internet address). */
object Weather {
    data class Hour(val hour: Int, val tempC: Int, val description: String, val rainChance: Int, val code: Int)
    data class Day(val date: String, val maxC: Int, val minC: Int, val description: String)
    data class Now(
        val tempC: Int, val feelsC: Int, val description: String, val place: String,
        val humidity: Int, val windKmh: Int, val windDir: String, val uv: Int, val code: Int,
        val sunrise: String, val sunset: String, val hours: List<Hour>, val days: List<Day>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("temp", tempC).put("feels", feelsC).put("desc", description).put("place", place)
            .put("humidity", humidity).put("wind", windKmh).put("windDir", windDir).put("uv", uv).put("code", code)
            .put("sunrise", sunrise).put("sunset", sunset)
            .put("hours", JSONArray(hours.map { JSONObject().put("h", it.hour).put("t", it.tempC).put("d", it.description).put("rain", it.rainChance).put("code", it.code) }))
            .put("days", JSONArray(days.map { JSONObject().put("date", it.date).put("max", it.maxC).put("min", it.minC).put("d", it.description) }))

        fun summary(): String = "$tempC°C, ${description.lowercase()}, feels like $feelsC, humidity $humidity%, " +
            "wind $windKmh km/h $windDir. Sunrise $sunrise, sunset $sunset. " +
            days.take(3).joinToString(" ") { "${it.date}: ${it.minC} to ${it.maxC}°C, ${it.description.lowercase()}." }
    }

    fun fetch(): Now {
        val conn = URL("https://wttr.in/?format=j1").openConnection() as HttpURLConnection
        conn.connectTimeout = 10000; conn.readTimeout = 25000
        conn.setRequestProperty("User-Agent", "jarvis-tablet")
        val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        val cur = j.getJSONArray("current_condition").getJSONObject(0)
        val place = j.optJSONArray("nearest_area")?.optJSONObject(0)?.optJSONArray("areaName")?.optJSONObject(0)?.optString("value") ?: ""
        val weather = j.getJSONArray("weather")
        val today = weather.getJSONObject(0)
        val astro = today.getJSONArray("astronomy").getJSONObject(0)
        val hours = ArrayList<Hour>()
        val hourly = today.getJSONArray("hourly")
        for (i in 0 until hourly.length()) {
            val h = hourly.getJSONObject(i)
            hours += Hour(h.getString("time").toInt() / 100, h.getString("tempC").toInt(),
                h.getJSONArray("weatherDesc").getJSONObject(0).getString("value").trim(),
                h.optString("chanceofrain", "0").toIntOrNull() ?: 0, h.optString("weatherCode", "0").toIntOrNull() ?: 0)
        }
        val days = ArrayList<Day>()
        for (i in 0 until weather.length()) {
            val d = weather.getJSONObject(i)
            val noon = d.getJSONArray("hourly").let { arr -> (0 until arr.length()).map { arr.getJSONObject(it) }.minByOrNull { kotlin.math.abs(it.getString("time").toInt() - 1200) } }
            days += Day(d.getString("date"), d.getString("maxtempC").toInt(), d.getString("mintempC").toInt(),
                noon?.getJSONArray("weatherDesc")?.getJSONObject(0)?.getString("value")?.trim() ?: "")
        }
        return Now(
            tempC = cur.getString("temp_C").toInt(), feelsC = cur.getString("FeelsLikeC").toInt(),
            description = cur.getJSONArray("weatherDesc").getJSONObject(0).getString("value").trim(), place = place,
            humidity = cur.optString("humidity", "0").toIntOrNull() ?: 0,
            windKmh = cur.optString("windspeedKmph", "0").toIntOrNull() ?: 0, windDir = cur.optString("winddir16Point", ""),
            uv = cur.optString("uvIndex", "0").toIntOrNull() ?: 0, code = cur.optString("weatherCode", "0").toIntOrNull() ?: 0,
            sunrise = astro.optString("sunrise", ""), sunset = astro.optString("sunset", ""), hours = hours, days = days,
        )
    }
}
