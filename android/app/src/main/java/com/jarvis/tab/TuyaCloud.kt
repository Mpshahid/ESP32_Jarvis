package com.jarvis.tab

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Smart Life devices through the Tuya cloud (OpenAPI, HMAC-SHA256 signing).
 * Same request signing as tinytuya, verified against the real account.
 */
class TuyaCloud(private val clientId: String, private val secret: String, region: String) {

    /** How a device can be dimmed: the status/function code and its range. */
    data class Dimmer(val code: String, val min: Int, val max: Int, val viaColour: Boolean)

    data class Device(
        val id: String,
        val name: String,
        val category: String,
        val online: Boolean,
        val switchCodes: List<String>,
        val on: Boolean?,
        val temperature: Double?,
        val humidity: Int?,
        val battery: Int?,
        val powerW: Double?,            // current draw for plugs with energy monitoring
        val brightness: Int?,           // 0..100
        val colourHex: String?,         // current colour for RGB lights in colour mode
        val workMode: String?,
        val motion: Boolean?,           // PIR sensors
        val dimmer: Dimmer?,
        val lux: Int? = null,           // light level from sensors that measure it
        val parentId: String? = null,   // one button of a multi-switch: the real device...
        val gangCode: String? = null,   // ...and which of its switches this is (switch_2)
        val colourTemp: Int? = null,    // white lights: 0 = warmest .. 100 = coolest
        val modes: List<String> = emptyList(),   // work modes the light offers (white, colour, scene, music)
        val timerSec: Int? = null,      // seconds left on the device's own countdown (it flips on/off when it ends)
        val voltage: Double? = null,    // plugs with metering
        val currentMa: Int? = null,
        val pirDelay: String? = null,   // motion sensors: how long "motion" stays on
        val noPower: Boolean = false,   // seen on the Wi-Fi before, gone now: power cut (wall switch)
        val viaWifi: Boolean = false,   // state comes from the device itself over the Wi-Fi
        val options: List<Option> = emptyList(),   // the device's own settings (power-on state, child lock...)
    ) {
        fun kind(): String = when (category) {
            "dj", "dd", "fwd", "dc", "xdd" -> "light"
            "tdq" -> "light"
            "cz", "pc" -> "plug"
            "kg" -> "switch"
            "pir" -> "motion"
            "wsdcg" -> "climate"
            "fs" -> "fan"
            else -> "device"
        }

        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("name", name).put("category", category).put("online", online)
            .put("switchable", switchCodes.isNotEmpty()).put("on", on ?: JSONObject.NULL).put("kind", kind())
            .put("temperature", temperature ?: JSONObject.NULL).put("humidity", humidity ?: JSONObject.NULL)
            .put("battery", battery ?: JSONObject.NULL).put("powerW", powerW ?: JSONObject.NULL)
            .put("brightness", brightness ?: JSONObject.NULL).put("dimmable", dimmer != null)
            .put("colour", colourHex ?: JSONObject.NULL).put("workMode", workMode ?: JSONObject.NULL)
            .put("motion", motion ?: JSONObject.NULL)
            .put("lux", lux ?: JSONObject.NULL).put("parentId", parentId ?: JSONObject.NULL)
            .put("colourTemp", colourTemp ?: JSONObject.NULL).put("modes", JSONArray(modes))
            .put("timerSec", timerSec ?: JSONObject.NULL).put("voltage", voltage ?: JSONObject.NULL)
            .put("currentMa", currentMa ?: JSONObject.NULL).put("pirDelay", pirDelay ?: JSONObject.NULL)
            .put("noPower", noPower).put("viaWifi", viaWifi)
            .put("options", JSONArray(options.map { it.toJson() }))
    }

    /** One of a device's own settings: [choices] for a list, empty for on/off. */
    data class Option(val code: String, val label: String, val value: Any?, val choices: List<Pair<String, String>>) {
        fun toJson(): JSONObject = JSONObject().put("code", code).put("label", label).put("value", value ?: JSONObject.NULL)
            .put("choices", JSONArray(choices.map { JSONObject().put("value", it.first).put("label", it.second) }))
    }

    private val host = when (region) {
        "us" -> "openapi.tuyaus.com"
        "eus" -> "openapi-ueaz.tuyaus.com"
        "weu" -> "openapi-weaz.tuyaeu.com"
        "in" -> "openapi.tuyain.com"
        "cn" -> "openapi.tuyacn.com"
        "sg" -> "openapi-sg.iotbing.com"
        else -> "openapi.tuyaeu.com"
    }

    @Volatile private var token: String? = null
    @Volatile private var tokenExpiresAt = 0L
    private val specCache = HashMap<String, JSONObject>()   // device id -> {code: values json}
    private val gangNames = HashMap<String, Map<String, String>>()   // multi-switch id -> {switch_1: "Moon light", ...}
    private val lastValues = HashMap<String, Map<String, Any?>>()   // raw status of the last read, per device
    private val paint = HashMap<String, ByteArray>()                   // RGBIC strips: their last paint colour
    private val localKeys = HashMap<String, String>()                  // device id -> local key (for direct Wi-Fi control)
    private val dpMaps = HashMap<String, Map<String, String>>()        // device id -> {code: data point number}

    /** Real devices (not the buttons of a multi-switch) with their local key from the account. */
    fun localKeys(): Map<String, String> = synchronized(this) { HashMap(localKeys) }

    /** {code: dp number}, fetched once per device from its shadow. Network on first call. */
    @Synchronized
    fun dpMap(id: String): Map<String, String> = dpMaps.getOrPut(id) {
        runCatching {
            val props = call("GET", "/v2.0/cloud/thing/$id/shadow/properties").getJSONObject("result").optJSONArray("properties") ?: JSONArray()
            (0 until props.length()).associate { props.getJSONObject(it).let { p -> p.optString("code") to p.optInt("dp_id").toString() } }
        }.getOrDefault(emptyMap())
    }
    /** Cached map only (never touches the network). */
    fun dpMapCached(id: String): Map<String, String>? = synchronized(this) { dpMaps[id] }

    /** Sets one of the device's own settings ([Option.code]) through the cloud. */
    @Synchronized
    fun setOption(device: Device, code: String, value: Any): Boolean =
        send(device.parentId ?: device.id, JSONArray().put(JSONObject().put("code", code).put("value", value)))

    /** Several of a device's codes at once through the cloud (code -> value; JSON objects allowed). */
    @Synchronized
    fun sendCodes(id: String, codes: Map<String, Any>): Boolean =
        send(id, JSONArray().apply { codes.forEach { (c, v) -> put(JSONObject().put("code", c).put("value", v)) } })

    // ---- public API ------------------------------------------------------------------

    /** Names of the devices the last [devices] call left out because they have been offline for over a week. */
    val hidden = mutableListOf<String>()
    private val STALE_MS = 7L * 24 * 3600 * 1000

    @Synchronized
    fun devices(): List<Device> {
        val out = ArrayList<Device>()
        hidden.clear()
        var lastRowKey: String? = null
        do {
            val query = if (lastRowKey == null) "size=50" else "last_row_key=${enc(lastRowKey)}&size=50"
            val result = call("GET", "/v1.0/iot-01/associated-users/devices?$query").getJSONObject("result")
            val list = result.optJSONArray("devices") ?: JSONArray()
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                // A device that has been offline for over a week is gone (unplugged, replaced or dead): leave it
                // off the panel. It comes back by itself the moment it reports again.
                val lastSeen = o.optLong("update_time", 0) * 1000
                if (!o.optBoolean("online") && lastSeen > 0 && System.currentTimeMillis() - lastSeen > STALE_MS) {
                    hidden += o.optString("name", o.optString("id")).trim()
                    continue
                }
                out += expand(parseDevice(o))
            }
            lastRowKey = result.optString("last_row_key").takeIf { result.optBoolean("has_more") && it.isNotEmpty() }
        } while (lastRowKey != null)
        return out.sortedWith(compareBy({ it.switchCodes.isEmpty() }, { !it.online }, { it.name.lowercase() }))
    }

    /**
     * Extra detail the standard device list leaves out: a sensor's humidity and light level (only in the device's full
     * "shadow"), and each button of a multi-switch as a device of its own, named as in the Smart Life app.
     */
    private fun expand(d: Device): List<Device> {
        var dev = d
        if (d.category in SENSOR_CATEGORIES && d.online) runCatching {
            val props = call("GET", "/v2.0/cloud/thing/${d.id}/shadow/properties").getJSONObject("result").optJSONArray("properties") ?: JSONArray()
            val v = HashMap<String, Any?>()
            for (i in 0 until props.length()) props.getJSONObject(i).let { v[it.optString("code")] = it.opt("value") }
            dev = dev.copy(
                humidity = (v["humidity_value"] as? Number)?.toInt() ?: dev.humidity,
                lux = (v["illuminance_value"] as? Number)?.toInt() ?: dev.lux,
                temperature = (v["temp_current"] as? Number)?.let { it.toDouble() / 10.0.pow(scale(d.id, "temp_current", 1)) } ?: dev.temperature,
                motion = (v["pir_state"] as? String)?.let { it == "pir" } ?: dev.motion,
            )
        }
        if (d.category in STRIP_CATEGORIES && d.online) runCatching {
            val props = call("GET", "/v2.0/cloud/thing/${d.id}/shadow/properties").getJSONObject("result").optJSONArray("properties") ?: JSONArray()
            for (i in 0 until props.length()) {
                val p = props.getJSONObject(i)
                if (p.optString("code") != "paint_colour_data") continue
                val raw = android.util.Base64.decode(p.optString("value"), android.util.Base64.DEFAULT)
                if (raw.size >= 11) {
                    paint[d.id] = raw
                    val h = ((raw[5].toInt() and 255) shl 8) or (raw[6].toInt() and 255)
                    val sat = ((raw[7].toInt() and 255) shl 8) or (raw[8].toInt() and 255)
                    val v = ((raw[9].toInt() and 255) shl 8) or (raw[10].toInt() and 255)
                    dev = dev.copy(colourHex = hsvHex(h, sat / 1000f, v / 1000f), brightness = (v / 10).coerceIn(0, 100))
                }
            }
        }
        val gangs = d.switchCodes.filter { it.startsWith("switch_") && it != "switch_led" }
        if (gangs.size < 2) return listOf(dev)
        val names = gangNames.getOrPut(d.id) {
            runCatching {
                val arr = call("GET", "/v1.0/devices/${d.id}/multiple-names").optJSONArray("result") ?: JSONArray()
                (0 until arr.length()).associate { arr.getJSONObject(it).let { o -> o.optString("identifier") to o.optString("name") } }
            }.getOrDefault(emptyMap())
        }
        val raw = lastValues[d.id].orEmpty()
        val parts = gangs.mapIndexed { i, code ->
            Device(id = "${d.id}#$code", name = names[code]?.takeIf { it.isNotBlank() } ?: "${d.name} ${i + 1}", category = d.category,
                online = d.online, switchCodes = listOf(code), on = raw[code] as? Boolean, temperature = null, humidity = null,
                battery = null, powerW = null, brightness = null, colourHex = null, workMode = null, motion = null, dimmer = null,
                parentId = d.id, gangCode = code, timerSec = (raw["countdown_" + code.removePrefix("switch_")] as? Number)?.toInt()?.takeIf { it > 0 })
        }
        return listOf(dev) + parts
    }

    @Synchronized
    fun setPower(device: Device, on: Boolean): Boolean {
        if (device.parentId != null && device.gangCode != null)       // one button of a multi-switch
            return send(device.parentId, JSONArray().put(JSONObject().put("code", device.gangCode).put("value", on)))
        if (device.switchCodes.isEmpty()) return false
        val commands = JSONArray()
        device.switchCodes.forEach { commands.put(JSONObject().put("code", it).put("value", on)) }
        return send(device.id, commands)
    }

    /** Brightness 1..100 %. Switches the light on as well. */
    @Synchronized
    fun setBrightness(device: Device, percent: Int): Boolean {
        paint[device.id]?.let { raw ->                     // RGBIC strip: keep its colour, change the brightness
            val h = ((raw[5].toInt() and 255) shl 8) or (raw[6].toInt() and 255)
            val sat = ((raw[7].toInt() and 255) shl 8) or (raw[8].toInt() and 255)
            return sendPaint(device, h, sat, percent.coerceIn(1, 100) * 10)
        }
        val d = device.dimmer ?: return false
        val p = percent.coerceIn(1, 100)
        val value = d.min + ((d.max - d.min) * p / 100.0).roundToInt()
        val commands = JSONArray()
        device.switchCodes.firstOrNull()?.let { commands.put(JSONObject().put("code", it).put("value", true)) }
        if (d.viaColour) {
            commands.put(JSONObject().put("code", "work_mode").put("value", "colour"))
            // keep the light's current colour; change only its brightness
            val now = (lastValues[device.id]?.get(d.code) as? String)?.let { runCatching { JSONObject(it) }.getOrNull() }
            val hsv = JSONObject().put("h", now?.optInt("h") ?: 40).put("s", now?.optInt("s") ?: (hsvMax(device.id, d.code, "s") * 8 / 10)).put("v", value)
            commands.put(JSONObject().put("code", d.code).put("value", hsv.toString()))
        } else {
            commands.put(JSONObject().put("code", "work_mode").put("value", "white"))
            commands.put(JSONObject().put("code", d.code).put("value", value))
        }
        return send(device.id, commands)
    }

    /** Colour for RGB lights: hue 0..360, saturation and value in percent. */
    @Synchronized
    fun setColour(device: Device, hue: Int, satPct: Int, valPct: Int): Boolean {
        if (paint.containsKey(device.id)) return sendPaint(device, hue.coerceIn(0, 360), satPct.coerceIn(0, 100) * 10, valPct.coerceIn(1, 100) * 10)
        val code = specCode(device.id, "colour_data_v2") ?: specCode(device.id, "colour_data") ?: return false
        // the saturation / value scale differs between lights (0..255 on some, 0..1000 on others): use the device's own
        val sMax = hsvMax(device.id, code, "s"); val vMax = hsvMax(device.id, code, "v")
        val hsv = JSONObject().put("h", hue.coerceIn(0, 360))
            .put("s", satPct.coerceIn(0, 100) * sMax / 100).put("v", (valPct.coerceIn(1, 100) * vMax / 100).coerceAtLeast(vMax / 100))
        val commands = JSONArray()
        device.switchCodes.firstOrNull()?.let { commands.put(JSONObject().put("code", it).put("value", true)) }
        commands.put(JSONObject().put("code", "work_mode").put("value", "colour"))
        commands.put(JSONObject().put("code", code).put("value", hsv.toString()))
        return send(device.id, commands)
    }

    /**
     * Did the device itself report [device]'s switch state since [sinceMs]? The cloud updates its own record the moment a
     * command is accepted, even if the device never acts on it; the shadow's per-property time is the device's own report.
     * Returns the state the device reported, or null when it has not reported since the command.
     */
    @Synchronized
    fun confirmedState(device: Device, sinceMs: Long): Boolean? {
        val id = device.parentId ?: device.id
        val code = device.gangCode ?: device.switchCodes.firstOrNull() ?: return null
        val props = call("GET", "/v2.0/cloud/thing/$id/shadow/properties?codes=$code").getJSONObject("result").optJSONArray("properties") ?: return null
        for (i in 0 until props.length()) {
            val p = props.getJSONObject(i)
            if (p.optString("code") == code && p.optLong("time") >= sinceMs - 2000) return p.opt("value") as? Boolean
        }
        return null
    }

    /** White lights: 0 = warmest .. 100 = coolest. Switches the light on and to white mode. */
    @Synchronized
    fun setColourTemp(device: Device, percent: Int): Boolean {
        val code = specCode(device.id, "temp_value_v2") ?: specCode(device.id, "temp_value") ?: return false
        val value = specMin(device.id, code, 0) + ((specMax(device.id, code, 1000) - specMin(device.id, code, 0)) * percent.coerceIn(0, 100) / 100.0).roundToInt()
        val commands = JSONArray()
        device.switchCodes.firstOrNull()?.let { commands.put(JSONObject().put("code", it).put("value", true)) }
        commands.put(JSONObject().put("code", "work_mode").put("value", "white"))
        commands.put(JSONObject().put("code", code).put("value", value))
        return send(device.id, commands)
    }

    /** Light mode: white, colour, scene or music (whatever the light offers). */
    @Synchronized
    fun setMode(device: Device, mode: String): Boolean {
        if (mode !in device.modes) return false
        val commands = JSONArray()
        device.switchCodes.firstOrNull()?.let { commands.put(JSONObject().put("code", it).put("value", true)) }
        commands.put(JSONObject().put("code", "work_mode").put("value", mode))
        return send(device.id, commands)
    }

    /** The device's own countdown: after [seconds] it flips on/off by itself (0 cancels). Works for each button of a multi-switch. */
    @Synchronized
    fun setTimer(device: Device, seconds: Int): Boolean {
        val target = device.parentId ?: device.id
        val code = device.gangCode?.let { "countdown_" + it.removePrefix("switch_") }
            ?: specCode(device.id, "countdown_1") ?: specCode(device.id, "countdown") ?: return false
        return send(target, JSONArray().put(JSONObject().put("code", code).put("value", seconds.coerceIn(0, 86400))))
    }

    /**
     * RGBIC strips (e.g. Outsmart) draw their LEDs from "paint_colour_data", not colour_data: raw bytes
     * [version, mode=1 colour, two bytes, one byte, H hi, H lo, S hi, S lo, V hi, V lo] with S and V 0..1000.
     * The header is kept as the strip last reported it. Sent through the device shadow, as it is not a standard command.
     */
    private fun sendPaint(device: Device, h: Int, s: Int, v: Int): Boolean {
        val head = paint[device.id]?.copyOfRange(0, 5) ?: byteArrayOf(0, 1, 0, 0x14, 0)
        head[1] = 1
        val raw = head + byteArrayOf((h shr 8).toByte(), h.toByte(), (s shr 8).toByte(), s.toByte(), (v shr 8).toByte(), v.toByte())
        val props = JSONObject().put("switch_led", true).put("work_mode", "colour")
            .put("paint_colour_data", android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP))
        val res = call("POST", "/v2.0/cloud/thing/${device.id}/shadow/properties/issue", JSONObject().put("properties", props.toString()).toString())
        if (res.optBoolean("success")) paint[device.id] = raw
        return res.optBoolean("success")
    }

    /**
     * An RGBIC strip's colours (raw paint data) as its device shadow holds them now, else as they were when the devices were
     * last listed; null if neither is known. Blocking (one request).
     */
    fun paintNow(id: String): ByteArray? = runCatching {
        val props = call("GET", "/v2.0/cloud/thing/$id/shadow/properties").getJSONObject("result").optJSONArray("properties") ?: JSONArray()
        (0 until props.length()).map { props.getJSONObject(it) }.firstOrNull { it.optString("code") == "paint_colour_data" }
            ?.let { android.util.Base64.decode(it.optString("value"), android.util.Base64.DEFAULT) }?.takeIf { it.size >= 11 }
    }.getOrNull() ?: paint[id]

    /** RGBIC strip: sends raw paint data (see [StripPaint]) through the cloud, with the light in colour mode. */
    fun sendPaintRaw(id: String, raw: ByteArray): Boolean {
        val props = JSONObject().put("work_mode", "colour")
            .put("paint_colour_data", android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP))
        val res = call("POST", "/v2.0/cloud/thing/$id/shadow/properties/issue", JSONObject().put("properties", props.toString()).toString())
        return res.optBoolean("success")
    }

    // ---- internals -----------------------------------------------------------------

    private fun send(id: String, commands: JSONArray): Boolean {
        val res = call("POST", "/v1.0/iot-03/devices/$id/commands", JSONObject().put("commands", commands).toString())
        return res.optBoolean("success") && res.optBoolean("result", true)
    }

    /** [d] with fresh values the cloud pushed for it ([v]: code -> value) laid on top. */
    fun withPushed(d: Device, v: Map<String, Any?>): Device {
        if (v.isEmpty()) return d
        val base = d.parentId ?: d.id
        var x = d
        val sw = d.gangCode ?: d.switchCodes.firstOrNull()
        (sw?.let { v[it] } as? Boolean)?.let { x = x.copy(on = it) }
        if (d.parentId != null) return x
        (v["temp_current"] as? Number)?.let { x = x.copy(temperature = it.toDouble() / 10.0.pow(scale(base, "temp_current", 1))) }
        (v["humidity_value"] as? Number)?.let { x = x.copy(humidity = (it.toDouble() / 10.0.pow(scale(base, "humidity_value", 0))).roundToInt()) }
        (v["illuminance_value"] as? Number)?.let { x = x.copy(lux = it.toInt()) }
        ((v["pir_state"] ?: v["pir"]) as? String)?.let { x = x.copy(motion = it == "pir") }
        (v["battery_percentage"] as? Number)?.let { x = x.copy(battery = it.toInt()) }
        (v["cur_power"] as? Number)?.let { x = x.copy(powerW = it.toDouble() / 10.0) }
        return x
    }

    private fun parseDevice(o: JSONObject): Device {
        val status = o.optJSONArray("status") ?: JSONArray()
        val values = HashMap<String, Any?>()
        for (i in 0 until status.length()) {
            val s = status.getJSONObject(i)
            values[s.getString("code")] = s.opt("value")
        }
        val id = o.getString("id")
        lastValues[id] = values
        o.optString("local_key").takeIf { it.isNotBlank() }?.let { localKeys[id] = it }
        val switchCodes = SWITCH_CODES.filter { values[it] is Boolean }
        val main = switchCodes.firstOrNull()?.let { values[it] as Boolean }
        val rawTemp = (values["temp_current"] ?: values["va_temperature"]) as? Number
        val temperature = rawTemp?.let { it.toDouble() / 10.0.pow(scale(id, if (values.containsKey("temp_current")) "temp_current" else "va_temperature", 1)) }
        val rawHum = (values["humidity_value"] ?: values["va_humidity"] ?: values["humidity"]) as? Number
        val humidity = rawHum?.let { (it.toDouble() / 10.0.pow(scale(id, "humidity_value", 0))).roundToInt() }
        val battery = (values["battery_percentage"] as? Number)?.toInt()
            ?: (values["battery_state"] as? String)?.let { mapOf("low" to 15, "middle" to 50, "high" to 90)[it] }
        val power = (values["cur_power"] as? Number)?.let { it.toDouble() / 10.0 }
        val workMode = values["work_mode"] as? String

        val dimmer = when {
            values["bright_value_v2"] is Number -> Dimmer("bright_value_v2", specMin(id, "bright_value_v2", 10), specMax(id, "bright_value_v2", 1000), false)
            values["bright_value"] is Number -> Dimmer("bright_value", specMin(id, "bright_value", 25), specMax(id, "bright_value", 255), false)
            values["colour_data_v2"] is String -> Dimmer("colour_data_v2", 1, 1000, true)
            values["colour_data"] is String -> Dimmer("colour_data", 1, hsvMax(id, "colour_data", "v"), true)
            else -> null
        }
        var brightness: Int? = null
        var colourHex: String? = null
        if (dimmer != null) {
            val raw: Int? = if (dimmer.viaColour || workMode == "colour") {
                val cd = (values["colour_data_v2"] ?: values["colour_data"]) as? String
                cd?.let { runCatching { JSONObject(it) }.getOrNull() }?.let { hsv ->
                    val c = if (values.containsKey("colour_data_v2")) "colour_data_v2" else "colour_data"
                    val h = hsv.optInt("h"); val s = hsv.optInt("s"); val v = hsv.optInt("v")
                    colourHex = hsvHex(h, s.toFloat() / hsvMax(id, c, "s"), v.toFloat() / hsvMax(id, c, "v"))
                    if (dimmer.viaColour) v else null
                }
            } else null
            val value = raw ?: (values[dimmer.code] as? Number)?.toInt()
            if (value != null) brightness = ((value - dimmer.min) * 100.0 / (dimmer.max - dimmer.min)).roundToInt().coerceIn(0, 100)
        }
        return Device(
            id = id, name = o.optString("name", id), category = o.optString("category"), online = o.optBoolean("online"),
            switchCodes = switchCodes, on = main, temperature = temperature, humidity = humidity, battery = battery,
            powerW = power, brightness = brightness, colourHex = colourHex, workMode = workMode,
            motion = (values["pir"] as? String)?.let { it == "pir" }, dimmer = dimmer,
            colourTemp = ((values["temp_value_v2"] ?: values["temp_value"]) as? Number)?.let { raw ->
                val c = if (values.containsKey("temp_value_v2")) "temp_value_v2" else "temp_value"
                val lo = specMin(id, c, 0); val hi = specMax(id, c, 1000)
                ((raw.toInt() - lo) * 100.0 / (hi - lo).coerceAtLeast(1)).roundToInt().coerceIn(0, 100)
            },
            modes = spec(id).optJSONObject("work_mode")?.optJSONArray("range")?.let { r -> List(r.length()) { r.optString(it) } }.orEmpty(),
            timerSec = ((values["countdown_1"] ?: values["countdown"]) as? Number)?.toInt()?.takeIf { it > 0 && switchCodes.size < 2 },
            voltage = (values["cur_voltage"] as? Number)?.let { it.toDouble() / 10.0.pow(scale(id, "cur_voltage", 1)) },
            currentMa = (values["cur_current"] as? Number)?.toInt(),
            pirDelay = values["pir_time"] as? String,
            options = OPTIONS.mapNotNull { (code, label, names) ->
                val sp = spec(id).optJSONObject(code) ?: return@mapNotNull null
                if (!values.containsKey(code)) return@mapNotNull null
                val range = sp.optJSONArray("range")
                val choices = if (range == null) emptyList() else List(range.length()) { range.optString(it) }.map { it to (names[it] ?: it.replaceFirstChar { c -> c.uppercase() }) }
                Option(code, label, values[code], choices)
            },
        )
    }

    private fun hsvHex(h: Int, s: Float, v: Float): String {
        val c = android.graphics.Color.HSVToColor(floatArrayOf(h.toFloat(), s.coerceIn(0f, 1f), v.coerceIn(0f, 1f)))
        return "#%06X".format(c and 0xFFFFFF)
    }

    /** Device specification (status ranges), cached per device. */
    private fun spec(id: String): JSONObject = specCache.getOrPut(id) {
        val out = JSONObject()
        try {
            val r = call("GET", "/v1.0/iot-03/devices/$id/specification").getJSONObject("result")
            for (key in listOf("status", "functions")) {
                val arr = r.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    val code = e.optString("code")
                    if (!out.has(code)) out.put(code, runCatching { JSONObject(e.optString("values", "{}")) }.getOrDefault(JSONObject()))
                }
            }
        } catch (e: Exception) { /* keep defaults */ }
        out
    }

    /** Max of the s / v part of a colour code (colour_data is 0..255 on old lights, 0..1000 on newer ones). */
    private fun hsvMax(id: String, code: String, part: String) =
        spec(id).optJSONObject(code)?.optJSONObject(part)?.optInt("max", 0)?.takeIf { it > 0 } ?: if (code.endsWith("v2")) 1000 else 255

    private fun scale(id: String, code: String, default: Int) = spec(id).optJSONObject(code)?.optInt("scale", default) ?: default
    private fun specMin(id: String, code: String, default: Int) = spec(id).optJSONObject(code)?.optInt("min", default) ?: default
    private fun specMax(id: String, code: String, default: Int) = spec(id).optJSONObject(code)?.optInt("max", default) ?: default
    private fun specCode(id: String, code: String): String? = if (spec(id).has(code)) code else null

    private fun ensureToken() {
        if (token != null && System.currentTimeMillis() < tokenExpiresAt - 60_000) return
        token = null
        val r = call("GET", "/v1.0/token?grant_type=1", authenticated = false).getJSONObject("result")
        token = r.getString("access_token")
        tokenExpiresAt = System.currentTimeMillis() + r.optLong("expire_time", 3600) * 1000
    }

    private fun call(method: String, pathAndQuery: String, body: String = "", authenticated: Boolean = true,
                     retry: Boolean = true): JSONObject {
        if (authenticated) ensureToken()
        val tok = if (authenticated) token else null
        val t = System.currentTimeMillis().toString()
        val stringToSign = "$method\n${sha256Hex(body)}\n\n$pathAndQuery"
        val sign = hmacSha256(secret, clientId + (tok ?: "") + t + stringToSign)

        val conn = URL("https://$host$pathAndQuery").openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 8000; conn.readTimeout = 10000
        conn.setRequestProperty("client_id", clientId)
        conn.setRequestProperty("sign", sign)
        conn.setRequestProperty("t", t)
        conn.setRequestProperty("sign_method", "HMAC-SHA256")
        if (tok != null) conn.setRequestProperty("access_token", tok)
        if (body.isNotEmpty()) {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val text = (if (conn.responseCode < 400) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() } ?: "{}"
        val json = JSONObject(text)
        if (!json.optBoolean("success")) {
            val code = json.optInt("code")
            if (authenticated && retry && code in setOf(1010, 1011)) {
                token = null
                return call(method, pathAndQuery, body, authenticated, retry = false)
            }
            throw TuyaException("Tuya: ${json.optString("msg", "error")} ($code)")
        }
        return json
    }

    class TuyaException(msg: String) : Exception(msg)

    companion object {
        /** Sensors whose full readings (humidity, light level) are only in the device shadow. */
        /** Device settings worth showing: code, label, names for the values. */
        private val OPTIONS = listOf(
            Triple("relay_status", "After a power cut", mapOf("off" to "Stay off", "on" to "Turn on", "memory" to "As before", "last" to "As before", "0" to "Stay off", "1" to "Turn on", "2" to "As before")),
            Triple("light_mode", "Indicator light", mapOf("relay" to "Shows on/off", "pos" to "Locator", "none" to "Off", "on" to "Always on", "off" to "Off")),
            Triple("child_lock", "Child lock (button disabled)", emptyMap()),
            Triple("overcharge_switch", "Overload protection", emptyMap()),
            Triple("do_not_disturb", "Do not disturb (no flash after power cuts)", emptyMap()),
            Triple("pir_time", "Motion stays on for", emptyMap()),
        )

        /** Light strips: some (RGBIC) only follow paint_colour_data, read from the shadow. */
        private val STRIP_CATEGORIES = setOf("dd", "fwd", "fwl")
        private val SENSOR_CATEGORIES = setOf("pir", "wsdcg", "ldcg", "zd", "hjjcy")
        private val SWITCH_CODES = listOf("switch_led", "switch_1", "switch", "switch_2", "switch_3", "switch_4")
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun sha256Hex(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        private fun hmacSha256(key: String, msg: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(msg.toByteArray(Charsets.UTF_8)).joinToString("") { "%02X".format(it) }
        }
    }
}
