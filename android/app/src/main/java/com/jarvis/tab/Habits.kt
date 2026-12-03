package com.jarvis.tab

import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import kotlin.math.abs

/**
 * Finds the user's habits in what happened over the last weeks: when lights and plugs are switched on and off (by Sofia,
 * the Smart Life app or a wall switch), when they wake up (good morning), go to bed (good night) and come home.
 * A habit is something done on most days (at least 60% of the days Sofia was running, and at least 4 of them, or 3 for
 * weekends) within the same hour. Days run from 4 am, so "off at half past midnight" belongs to the evening before.
 */
object Habits {
    /** One thing that happened: [key] is "on|Lamp light", "off|Lamp light", "wake", "sleep" or "home". */
    class Event(val t: Long, val key: String)

    /** A habit: [minute] is minutes after midnight (may be 1440+ for after midnight), [scope] every day / weekdays / weekends. */
    class Habit(val key: String, val minute: Int, val scope: String, val days: Int, val of: Int) {
        val what get() = key.substringBefore('|')
        val device get() = key.substringAfter('|', "")
        val clock get() = "%02d:%02d".format((minute / 60) % 24, minute % 60)
        val strength get() = days.toDouble() / of
        /** "You usually turn the Lamp light on around 7:10 pm on weekdays (6 of 7 days)". */
        fun describe(): String {
            val t = spoken(minute)
            val s = when (scope) { "weekdays" -> " on weekdays"; "weekends" -> " at weekends"; else -> "" }
            return when (what) {
                "on" -> "turn the $device on around $t$s"
                "off" -> "turn the $device off around $t$s"
                "wake" -> "say good morning around $t$s"
                "sleep" -> "say good night around $t$s"
                "home" -> "come home around $t$s"
                else -> "$key around $t$s"
            } + " ($days of $of days)"
        }
        fun toJson(): JSONObject = JSONObject().put("key", key).put("what", what).put("device", device).put("time", clock)
            .put("scope", scope).put("days", days).put("of", of).put("text", describe())
    }

    fun spoken(minute: Int): String {
        val m = minute % 1440; val h = m / 60; val mm = m % 60
        val h12 = if (h % 12 == 0) 12 else h % 12
        return (if (mm == 0) "$h12" else "$h12:%02d".format(mm)) + if (h < 12) " am" else " pm"
    }

    private const val DAY_START = 240                     // 4 am

    /** (day number, minute of that day from midnight, may be up to 1440+240) for [t], with days starting at 4 am. */
    private fun place(t: Long): Pair<Int, Int> {
        val c = Calendar.getInstance().apply { timeInMillis = t }
        var m = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
        if (m < DAY_START) { c.add(Calendar.DAY_OF_YEAR, -1); m += 1440 }
        return (c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)) to m
    }
    private fun weekend(day: Int): Boolean {
        val c = Calendar.getInstance().apply { set(Calendar.YEAR, day / 1000); set(Calendar.DAY_OF_YEAR, day % 1000) }
        val d = c.get(Calendar.DAY_OF_WEEK); return d == Calendar.SATURDAY || d == Calendar.SUNDAY
    }

    /**
     * Habits in [events]. [activeDays] are the days (as returned by [dayOf]) Sofia was running, so a habit's share is
     * counted against days she could have seen it, not against calendar days.
     */
    fun find(events: List<Event>, activeDays: Set<Int>): List<Habit> {
        val out = ArrayList<Habit>()
        for ((key, evs) in events.groupBy { it.key }) {
            val pts = evs.map { place(it.t) }
            val best = listOf("every day", "weekdays", "weekends").mapNotNull { scope ->
                val days = activeDays.filter { d -> when (scope) { "weekdays" -> !weekend(d); "weekends" -> weekend(d); else -> true } }.toSet()
                val need = if (scope == "weekends") 3 else 4
                if (days.size < need) return@mapNotNull null
                val p = pts.filter { it.first in days }
                if (p.isEmpty()) return@mapNotNull null
                // the hour-long window holding the most days
                var bestDays = 0; var bestCentre = 0
                for (c in p.map { it.second }.distinct()) {
                    val n = p.filter { abs(it.second - c) <= 30 }.map { it.first }.distinct().size
                    if (n > bestDays) { bestDays = n; bestCentre = c }
                }
                if (bestDays < need || bestDays.toDouble() / days.size < 0.6) return@mapNotNull null
                // the typical time: per day the point nearest the centre, then the median, rounded to 5 minutes
                val perDay = p.filter { abs(it.second - bestCentre) <= 30 }.groupBy { it.first }.values.map { l -> l.minByOrNull { abs(it.second - bestCentre) }!!.second }.sorted()
                val median = perDay[perDay.size / 2]
                Habit(key, (median + 2) / 5 * 5, scope, bestDays, days.size)
            }
            // every day wins unless the week splits more cleanly (then weekdays and weekends each keep their own time)
            val all = best.firstOrNull { it.scope == "every day" }
            val split = best.filter { it.scope != "every day" }
            val splitBetter = split.isNotEmpty() && (all == null || split.maxOf { it.strength } - all.strength >= 0.2 ||
                (split.size == 2 && abs(split[0].minute - split[1].minute) >= 60))
            if (splitBetter) out += split else if (all != null) out += all
        }
        return out.sortedBy { it.minute }
    }

    fun dayOf(t: Long) = place(t).first

    fun toJson(list: List<Habit>) = JSONArray(list.map { it.toJson() })
}
