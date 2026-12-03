package com.jarvis.tab

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Standing rules: "when I arrive turn on the lamp", "every night at 11 turn off the lights",
 * "when I say good night ...". Stored as JSON in Settings.routinesJson; run by MainActivity.
 * Before a rule is saved, [clashes] compares it with the others so Sofia can explain and suggest a fix.
 */
object Routines {

    /**
     * One step: switch a device on/off, set brightness (value 1..100), colour (a colour name), white warmth (0 warm .. 100 cool),
     * light mode (white, colour, scene, music) or the device's own auto-off timer (minutes); say something, play music,
     * or give the briefing (value "lights" includes which lights are on; otherwise they are left out).
     */
    class Action(val type: String, val device: String = "", val value: String = "") {
        fun toJson(): JSONObject = JSONObject().put("type", type).put("device", device).put("value", value)
        fun describe(): String = when (type) {
            "on" -> "turn on $device"
            "off" -> "turn off $device"
            "brightness" -> "set $device to $value%"
            "colour" -> "make $device $value"
            "warmth" -> "set $device to " + (value.toIntOrNull()?.let { if (it < 35) "warm white" else if (it > 65) "cool white" else "neutral white" } ?: "white")
            "mode" -> "put $device in $value mode"
            "timer" -> "switch $device over in $value min"
            "wait" -> "wait $value min"
            "notify" -> "send “$value” to your phone"
            "say" -> "say “$value”"
            "music" -> "play $value"
            "privacy" -> if (value == "off") "turn the camera back on" else "turn on privacy mode (camera off)"
            "pc" -> if (value == "wake") "wake your PC" else "lock your PC"
            "briefing" -> if (value == "lights") "give the briefing" else "give the briefing (without the lights)"
            else -> type
        }
        /** The on/off state this step leaves [device] in, or null if it does not switch it. */
        val switchesTo: Boolean? get() = when (type) { "on", "brightness", "colour", "warmth" -> true; "off" -> false; else -> null }
    }

    /** Readings a sensor trigger can watch, with their units. */
    val METRICS = mapOf("temperature" to "°C", "humidity" to "%", "lux" to " lux", "power" to " W", "motion" to "", "state" to "")
    private val METRIC_WORDS = mapOf("temperature" to "temperature", "humidity" to "humidity", "lux" to "light level", "power" to "power use")

    /**
     * [trigger]: arrive | leave | time | goodnight | goodmorning | phrase | sensor.
     * [time] "HH:mm" for time triggers; for sensor triggers an optional window "HH:mm-HH:mm" (empty = any time).
     * [days] 1 = Monday .. 7 = Sunday, empty = every day. Sensor triggers: [sensor] device name, [metric] one of [METRICS],
     * [op] above | below (numbers), detected | clear (motion), on | off (state), [threshold] the number.
     */
    class Routine(val id: String, val name: String, val trigger: String, val time: String, val days: List<Int>,
                  val actions: List<Action>, val enabled: Boolean, val phrase: String = "",
                  val sensor: String = "", val metric: String = "", val op: String = "", val threshold: String = "",
                  val presence: String = "") {
        fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("trigger", trigger).put("time", time)
            .put("days", JSONArray(days)).put("actions", JSONArray(actions.map { it.toJson() })).put("enabled", enabled).put("phrase", phrase)
            .put("sensor", sensor).put("metric", metric).put("op", op).put("threshold", threshold).put("presence", presence)
        fun copy(enabled: Boolean = this.enabled) = Routine(id, name, trigger, time, days, actions, enabled, phrase, sensor, metric, op, threshold, presence)
        fun withActions(a: List<Action>) = Routine(id, name, trigger, time, days, a, enabled, phrase, sensor, metric, op, threshold, presence)
        /** The "only when you're home / away" condition ([presence] "home" | "away" | empty = always). */
        fun presenceOk(present: Boolean) = when (presence) { "home" -> present; "away" -> !present; else -> true }
        /** Same trigger moment as [o]: same trigger, and for time the same minute on overlapping days, for phrase the same words. */
        fun sameMoment(o: Routine) = o.trigger == trigger && when (trigger) {
            "time" -> o.minutes == minutes && (days.isEmpty() || o.days.isEmpty() || days.any { it in o.days })
            "phrase" -> normalisePhrase(o.phrase) == normalisePhrase(phrase)
            "sensor" -> o.sensor.trim().equals(sensor.trim(), true) && o.metric == metric && o.op == op && o.threshold == threshold
            "sun" -> o.op == op && o.threshold == threshold && (days.isEmpty() || o.days.isEmpty() || days.any { it in o.days })
            else -> true
        }
        val minutes: Int get() = time.split(":").let { (it.getOrNull(0)?.toIntOrNull() ?: 0) * 60 + (it.getOrNull(1)?.toIntOrNull() ?: 0) }
        fun runsOn(day: Int) = days.isEmpty() || day in days
        /** For sensor triggers: whether [minuteOfDay] is inside the optional "HH:mm-HH:mm" window (it may run past midnight). */
        fun inWindow(minuteOfDay: Int): Boolean {
            val m = Regex("(\\d{1,2}):(\\d{2})-(\\d{1,2}):(\\d{2})").find(time) ?: return true
            val a = m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt(); val b = m.groupValues[3].toInt() * 60 + m.groupValues[4].toInt()
            return if (a <= b) minuteOfDay in a until b else minuteOfDay >= a || minuteOfDay < b
        }

        fun whenText(): String = baseWhen() + when (presence) { "home" -> " (only when you're home)"; "away" -> " (only when you're out)"; else -> "" }
        private fun baseWhen(): String = when (trigger) {
            "arrive" -> "When you arrive"
            "leave" -> "When you leave"
            "goodnight" -> "When you say good night"
            "goodmorning" -> "When you say good morning"
            "phrase" -> "When you say “$phrase”"
            "sensor" -> sensorText() + (if (time.contains("-")) " (only ${time.replace("-", "–")})" else "") +
                (if (days.isNotEmpty() && days.size < 7) ", ${daysText().lowercase(Locale.ROOT)}" else "")
            "sun" -> (if (days.isNotEmpty() && days.size < 7) daysText() + ", " else "") + sunText()
            else -> daysText() + " at " + time
        }
        private fun sunText(): String {
            val off = threshold.toIntOrNull() ?: 0; val ev = if (op == "sunrise") "sunrise" else "sunset"
            val t = when { off == 0 -> "At $ev"; off < 0 -> "${-off} min before $ev"; else -> "$off min after $ev" }
            return if (days.isNotEmpty() && days.size < 7) t.replaceFirstChar { it.lowercase() } else t
        }
        private fun sensorText(): String {
            val dev = sensor.trim()
            return when (metric) {
                "motion" -> if (op == "clear") "When $dev stops seeing motion" else "When $dev sees motion"
                "state" -> "When $dev is turned ${if (op == "off") "off" else "on"}"
                else -> "When $dev's ${METRIC_WORDS[metric] ?: metric} goes ${if (op == "below") "below" else "above"} $threshold${METRICS[metric] ?: ""}"
            }
        }
        private fun daysText(): String = when {
            days.isEmpty() || days.size == 7 -> "Every day"
            days.sorted() == listOf(1, 2, 3, 4, 5) -> "Weekdays"
            days.sorted() == listOf(6, 7) -> "Weekends"
            else -> days.sorted().joinToString(", ") { DAY_NAMES[it - 1] }
        }
        fun describe(): String = whenText() + ": " + actions.joinToString("; ") { it.describe() } + if (enabled) "" else " (paused)"
    }

    val DAY_NAMES = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

    fun parse(json: String): MutableList<Routine> {
        val arr = runCatching { JSONArray(json) }.getOrDefault(JSONArray())
        return MutableList(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            val acts = o.optJSONArray("actions") ?: JSONArray()
            val days = o.optJSONArray("days") ?: JSONArray()
            Routine(o.optString("id"), o.optString("name"), o.optString("trigger"), o.optString("time"),
                List(days.length()) { days.optInt(it) },
                List(acts.length()) { acts.getJSONObject(it).let { a -> Action(a.optString("type"), a.optString("device"), a.optString("value")) } },
                o.optBoolean("enabled", true), o.optString("phrase"),
                o.optString("sensor"), o.optString("metric"), o.optString("op"), o.optString("threshold"), o.optString("presence"))
        }
    }

    /** "Wake up, Sofia!" -> "wake up": lower case, letters and digits only, without her name or please. */
    fun normalisePhrase(s: String): String = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\b(hey|ok|okay|sofia|please)\\b"), " ").replace(Regex(" +"), " ").trim()

    fun toJson(list: List<Routine>): String = JSONArray(list.map { it.toJson() }).toString()

    /** "weekdays", ["mon","fri"], "every day" ... -> 1..7 (empty = every day). */
    fun parseDays(input: Any?): List<Int> {
        val words = when (input) {
            is List<*> -> input.map { it.toString() }
            null -> emptyList()
            else -> input.toString().split(Regex("[ ,]+"))
        }.map { it.lowercase(Locale.ROOT).trim() }.filter { it.isNotEmpty() }
        val out = sortedSetOf<Int>()
        for (w in words) when {
            w.startsWith("weekday") -> out += 1..5
            w.startsWith("weekend") -> out += 6..7
            w == "every" || w == "day" || w == "daily" || w == "everyday" -> {}
            else -> DAY_NAMES.indexOfFirst { w.startsWith(it.lowercase()) }.takeIf { it >= 0 }?.let { out += it + 1 }
        }
        return if (out.size == 7) emptyList() else out.toList()
    }

    private fun sameDevice(a: String, b: String) = a.trim().equals(b.trim(), ignoreCase = true)
    private fun daysOverlap(a: Routine, b: Routine) = a.days.isEmpty() || b.days.isEmpty() || a.days.any { it in b.days }

    /**
     * Problems [new] would cause next to [others] (the one it replaces left out). Each line is meant to be said to the
     * user. Heaters switched on by a rule are always flagged: the user must agree to that explicitly.
     */
    fun clashes(new: Routine, others: List<Routine>): List<String> {
        val out = ArrayList<String>()
        for (a in new.actions) if (a.switchesTo == true && a.device.contains("heater", true))
            out += "It switches the ${a.device} on automatically. Heaters left on can be a fire risk, so I need you to confirm that."
        for (o in others.filter { it.enabled && it.id != new.id }) {
            // the same rule twice
            if (new.sameMoment(o) &&
                o.actions.map { it.describe() }.toSet() == new.actions.map { it.describe() }.toSet())
                out += "It is the same as your existing routine “${o.describe()}”."
            for (a in new.actions) {
                val to = a.switchesTo ?: continue
                for (b in o.actions) {
                    if (!sameDevice(a.device, b.device)) continue
                    val other = b.switchesTo ?: continue
                    if (other == to) continue
                    val state = if (to) "on" else "off"; val otherState = if (other) "on" else "off"
                    when {
                        new.sameMoment(o) && new.trigger != "time" ->
                            out += "“${o.name}” turns the ${a.device} $otherState at the same moment this turns it $state."
                        o.trigger == "time" && new.trigger == "time" && daysOverlap(o, new) && kotlin.math.abs(o.minutes - new.minutes) <= 10 ->
                            out += "“${o.name}” turns the ${a.device} $otherState at ${o.time}, only minutes from this turning it $state at ${new.time}."
                        o.trigger == "arrive" && new.trigger == "time" && !to ->
                            out += "This turns the ${a.device} off at ${new.time}, but your arrive routine turns it on again if you come in after that."
                        new.trigger == "arrive" && o.trigger == "time" && !other ->
                            out += "Your routine at ${o.time} turns the ${a.device} off, but this turns it back on if you come in after ${o.time}."
                        o.trigger == "leave" && new.trigger == "time" && to && new.presence != "home" ->
                            out += "This turns the ${a.device} on at ${new.time} even if you are out (your leave routine switched it off)."
                        new.trigger == "leave" && o.trigger == "time" && other ->
                            out += "Your routine at ${o.time} turns the ${a.device} on, even while you are out, after this switched it off."
                    }
                }
            }
        }
        return out.distinct()
    }
}
