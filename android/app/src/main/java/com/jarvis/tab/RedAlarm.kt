package com.jarvis.tab

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Red alarm lights for an unknown person: the chosen lights go full-bright red and breathe (slowly pulse) until
 * [stop], then every light goes back exactly as it was (on/off, mode, colour).
 *  - bulbs (scene_data_v2): their own breathing scene, two red units fading into each other (full <-> 10 %), sent once
 *    through the cloud, which takes the scene as JSON. The bulb runs it by itself, smoothly.
 *  - RGBIC strips (paint_colour_data): Sofia breathes them over the Wi-Fi, the whole strip red, ~6 frames a second.
 * What each light was doing is read from what it last reported over the Wi-Fi (or the cloud's values).
 */
class RedAlarm(
    private val fire: (id: String, dps: Map<String, Any?>) -> Boolean,          // local, by data point number, unconfirmed
    private val set: (id: String, dps: Map<String, Any?>) -> Boolean,           // local, confirmed by the light (<= 3 s)
    private val cloud: (id: String, codes: Map<String, Any>) -> Boolean,         // cloud, by code
    private val cloudPaint: (id: String, paint: String) -> Boolean,             // cloud, a strip's colours (base64 paint data)
) {
    /** A light to use: [dps] code -> data point number, [was] code -> value now (for putting it back). */
    class Light(val id: String, val name: String, val dps: Map<String, String>, val was: Map<String, Any?>, val sections: Int, val local: Boolean)

    @Volatile var running = false; private set
    private var lights: List<Light> = emptyList()
    private var thread: Thread? = null
    var startedAt = 0L; private set

    @Synchronized
    fun start(list: List<Light>) {
        if (running || list.isEmpty()) return
        running = true; lights = list; startedAt = System.currentTimeMillis()
        Log.i(TAG, "red alarm on: ${list.joinToString { it.name }}")
        val strips = list.filter { "paint_colour_data" in it.dps }
        for (l in list - strips.toSet()) {
            // the device calls it scene_data (or scene_data_v2); the cloud's commands take the standard name, scene_data_v2
            if ("scene_data_v2" !in l.dps && "scene_data" !in l.dps) continue
            // two units of full red and dim red fading into each other: a breath every ~2.4 s
            val unit = { v: Int -> JSONObject().put("unit_change_mode", "gradient").put("unit_switch_duration", 12).put("unit_gradient_duration", 12)
                .put("h", 0).put("s", 1000).put("v", v).put("bright", 0).put("temperature", 0) }
            val scene = JSONObject().put("scene_num", 8).put("scene_units", JSONArray().put(unit(1000)).put(unit(100)))
            val ok = runCatching { cloud(l.id, mapOf("switch_led" to true, "work_mode" to "scene", "scene_data_v2" to scene)) }.getOrDefault(false)
            Log.i(TAG, "${l.name}: breathing scene ${if (ok) "set" else "refused"}")
        }
        if (strips.isNotEmpty()) thread = Thread({
            try {
                for (s in strips) { s.dps["switch_led"]?.let { fire(s.id, mapOf(it to true)) }; s.dps["work_mode"]?.let { fire(s.id, mapOf(it to "colour")) } }
                val t0 = System.currentTimeMillis()
                while (!Thread.currentThread().isInterrupted) {
                    val t = (System.currentTimeMillis() - t0) / 2400.0
                    val v = (100 + 900 * (0.5 - 0.5 * cos(2 * PI * t))).roundToInt()          // 10 % .. 100 %, smooth
                    for (s in strips) fire(s.id, mapOf(s.dps.getValue("paint_colour_data") to
                        android.util.Base64.encodeToString(StripPaint.all(s.sections, 0, 1000, v), android.util.Base64.NO_WRAP)))
                    Thread.sleep(160)
                }
            } catch (_: InterruptedException) {}
        }, "red-alarm").apply { isDaemon = true; start() }
    }

    /** Stops and puts every light back as it was. Blocking for a moment: call off the main thread. */
    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        // the breathing must be over before anything goes back: one more red frame after it would undo it
        thread?.let { it.interrupt(); runCatching { it.join(2000) } }; thread = null
        Thread.sleep(300)
        for (l in lights) {
            // Setting a colour, a brightness or a scene each switches the light into that mode, so only the values of the
            // mode it was in go back, then the mode itself, then on/off last.
            val mode = l.was["work_mode"] as? String
            val values = when (mode) {
                "white" -> listOf("bright_value", "bright_value_v2", "temp_value", "temp_value_v2")
                "scene" -> listOf("scene_data", "scene_data_v2")
                else -> listOf("colour_data", "colour_data_v2", "paint_colour_data")          // colour (and music: its colour)
            }
            val back = linkedMapOf<String, Any>()
            for (code in values + listOf("work_mode", "switch_led"))
                l.was[code]?.let { if (it != JSONObject.NULL) back[code] = it }
            if (back.isEmpty()) continue
            // over the Wi-Fi one at a time, each confirmed by the light (a light still busy with the last frames can miss
            // one: then it is sent again, and everything goes through the cloud as well)
            var confirmed = l.local
            if (l.local) for ((code, v) in back) {
                val dp = l.dps[code] ?: continue
                if (!set(l.id, mapOf(dp to v))) { confirmed = false; fire(l.id, mapOf(dp to v)) }
            }
            if (!confirmed) {
                // a strip's colours go through its device shadow (the alarm painted them over, so they must go back);
                // a bulb's colour was never changed (its alarm was a scene), so its mode is enough. Then on/off and the mode.
                (back["paint_colour_data"] as? String)?.let { p -> runCatching { cloudPaint(l.id, p) } }
                runCatching { cloud(l.id, back.filterKeys { it == "switch_led" || it == "work_mode" }) }
            }
            Log.i(TAG, "${l.name}: back as it was (" + back.keys.joinToString() + if (confirmed) ", confirmed over the Wi-Fi)" else ", through the cloud too)")
        }
        lights = emptyList()
        Log.i(TAG, "red alarm off")
    }

    companion object { private const val TAG = "RedAlarm" }
}
