package com.jarvis.tab

import java.util.Locale
import kotlin.math.roundToInt

/**
 * The settings Sofia's AI may read and change by voice (the get_settings and change_setting tools): an explicit allowlist.
 * API keys, passwords, the face passcode, accounts, the phone-alert topic and server, the AI provider and model and the
 * Smart Life region stay on the Settings screen only: a wrong value there could lock her out or leak something.
 *
 * Every value travels as a short word or number ("on", "short", "1.1", "21:30"), so the tools look the same to every AI
 * provider. [Item.needsYes] gives the reason the owner must say yes first (anything that lowers security or safety, or a
 * standing instruction), or null when the change can just be made.
 */
object VoiceSettings {
    /** What some values need from the app: the installed voices (name, label) and whether a name is a colour light. */
    interface Ctx {
        fun voices(): List<Pair<String, String>>
        /** The light's proper name if [name] is a light that can turn red, else null. */
        fun colourLight(name: String): String?
    }

    /** The HUD settings form field that shows a setting, and the value to put in it. */
    class Field(val id: String, val value: (Settings) -> Any)

    class Item(
        val key: String,
        val label: String,
        /** What it is and which values it takes, for the AI. */
        val about: String,
        /** The value now, in the same form [parse] returns. */
        val read: (Settings) -> String,
        /** Words from the AI -> the canonical value; throws IllegalArgumentException with a message the AI can pass on. */
        val parse: (raw: String, now: String, ctx: Ctx) -> String,
        val write: (Settings, String) -> Unit,
        val field: Field? = null,
        val needsYes: (old: String, new: String) -> String? = { _, _ -> null },
        /** When it starts to apply, if not at once. */
        val note: String = "",
    )

    private val UP_ANY = setOf("up", "more", "higher", "increase", "raise", "plus")
    private val DOWN_ANY = setOf("down", "less", "lower", "decrease", "reduce", "minus")
    private val UP = UP_ANY + setOf("longer", "bigger", "larger", "faster", "quicker", "quickly", "quick", "louder", "brighter")
    private val DOWN = DOWN_ANY + setOf("shorter", "smaller", "slower", "slowly", "slow", "quieter", "dimmer")
    private val RESET = setOf("default", "reset", "usual", "standard", "original")
    private val NUM = Regex("-?\\d+(?:\\.\\d+)?")

    /** "no more jokes", "not so fast", "too long": the step words point the wrong way, so the AI is asked for the value itself. */
    private val NEGATED = Regex("(^| )(no|not|never|don t|dont|stop|too)( |$)")
    private val TIMES = Regex("\\d\\s*(x|times)( |$)")

    private fun words(raw: String) = raw.trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9.:%+ -]"), " ").replace(Regex(" +"), " ").trim()
    /** +1 / -1 for words like "more", "slower" (a specific word like "slowly" beats a bare "more"); 0 with a number or no direction. */
    private fun direction(w: String): Int = if (NUM.containsMatchIn(w)) 0 else stepSign(w)
    /** The direction of the step words alone, numbers or not ("10% faster" = +1). */
    private fun stepSign(w: String): Int {
        val ws = w.split(" ").toSet()
        return when {
            ws.any { it in UP && it !in UP_ANY } -> 1
            ws.any { it in DOWN && it !in DOWN_ANY } -> -1
            ws.any { it in UP_ANY } -> 1
            ws.any { it in DOWN_ANY } -> -1
            else -> 0
        }
    }

    private val DURATION = Regex("(\\d+(?:\\.\\d+)?)\\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)?\\b")
    private fun secondsIn(unit: String): Double? = when {
        unit.startsWith("h") -> 3600.0; unit.startsWith("m") -> 60.0; unit.startsWith("s") -> 1.0; else -> null
    }
    /** The amount in [w] counted in [unit] ("" = a plain number; "h", "min", "s" add up every part: "1 hour 30 minutes"). */
    private fun amount(w: String, unit: String): Double? {
        val per = secondsIn(unit) ?: return NUM.find(w)?.value?.toDoubleOrNull()?.let { kotlin.math.abs(it) }
        val parts = DURATION.findAll(w).toList().ifEmpty { return null }
        return parts.sumOf { m -> m.groupValues[1].toDouble() * (secondsIn(m.groupValues[2]) ?: per) } / per
    }

    private fun fmt(v: Double, decimals: Int): String =
        if (decimals == 0) v.roundToInt().toString()
        else String.format(Locale.ROOT, "%.${decimals}f", v).trimEnd('0').trimEnd('.')

    private fun onOff(raw: String, now: String): String {
        val w = words(raw)
        if (w in setOf("toggle", "switch", "flip", "the other way")) return if (now == "on") "off" else "on"
        return when (w) {
            "on", "true", "yes", "1", "enable", "enabled", "start", "allow", "allowed", "turn on", "switch on" -> "on"
            "off", "false", "no", "0", "disable", "disabled", "stop", "block", "blocked", "turn off", "switch off" -> "off"
            else -> throw IllegalArgumentException("say on or off")
        }
    }

    /**
     * A number in min..max, measured in [unit] ("" plain, "h", "min", "s"): "up"/"down"/"faster" step from now; "+0.1" / "-20",
     * "30 minutes longer", "10% faster" change it by that much ("up to 3 hours", "increase it to 150" are the new value);
     * "default"; durations in any unit ("1 hour 30 minutes"); "90%" / "90 percent" for factors; on percent settings "2x",
     * "1.5 times" or a bare 0.5 is that many times the usual 100.
     */
    private fun number(min: Double, max: Double, step: Double, def: Double, decimals: Int, unit: String = ""): (String, String, Ctx) -> String = { raw, now, _ ->
        val w = words(raw.replace(Regex("\\([^)]*\\)"), " ")).replace(Regex("\\bper ?cent\\b"), "%")     // "(slower)": a note
        val cur = now.toDoubleOrNull() ?: def
        val range = "a number from ${fmt(min, decimals)} to ${fmt(max, decimals)}, or up / down"
        if (NEGATED.containsMatchIn(w)) throw IllegalArgumentException("say the new value: $range")
        val num = NUM.find(w)
        // with a number, step words make it a change only when they go with it: "10% faster", "30 minutes longer", "slower by
        // 0.1", "plus 20"; "slower, 0.9", "up to 3 hours", "increase it to 150" give the new value itself
        val sign = when {
            num == null -> stepSign(w)
            Regex("(^| )to( |$)").containsMatchIn(w) -> 0
            stepSign(w.substring(num.range.last + 1)) != 0 -> stepSign(w)
            w.substring(0, num.range.first).trim().split(" ").last().let { it == "by" || it in UP_ANY || it in DOWN_ANY } -> stepSign(w)
            else -> 0
        }
        val v = when {
            w in RESET || w == "normal" -> def
            num == null && sign != 0 -> cur + sign * step
            else -> {
                val n = amount(w, unit)?.let { if (w.contains("%") && max <= 2.0) it / 100 else it }       // "90%" speed = 0.9
                    ?: throw IllegalArgumentException("say $range")
                // percent settings: "2x", "1.5 times", or a bare 2 or 0.5 (too small to be a percent) = that many times the usual 100
                val factor = max > 2.0 && unit.isEmpty() && (TIMES.containsMatchIn(w) ||
                    (sign == 0 && !w.contains("%") && !w.startsWith("+") && !w.startsWith("-") && n <= max / 100))
                when {
                    factor -> n * 100
                    w.startsWith("+") -> cur + n
                    w.startsWith("-") -> cur - n
                    sign != 0 && w.contains("%") && max <= 2.0 -> cur * (1 + sign * n)          // "10% faster": 10% more than now
                    sign != 0 -> cur + sign * n                                                 // "30 minutes longer", "20 brighter"
                    else -> n
                }
            }
        }
        fmt(v.coerceIn(min, max), decimals)
    }

    /** Every N hours (0 = never): "more often" means fewer hours, "less often" more; a step never turns it off. */
    private fun moodHours(raw: String, now: String): String {
        val w = words(raw)
        val cur = now.toIntOrNull() ?: 1
        if (w in setOf("never", "off", "stop", "none", "no", "disable", "disabled", "0")) return "0"
        if (w in RESET || w == "normal") return "1"
        val d = direction(w.replace(Regex("\\b(often|frequently|frequent)\\b"), "").trim())
        if (d != 0) return (if (cur == 0) (if (d > 0) 1 else 0) else (cur - d).coerceIn(1, 24)).toString()   // more often = -1 h
        val h = amount(w, "h") ?: throw IllegalArgumentException("say every how many hours (1..24), or never")
        return (if (h == 0.0) 0 else h.roundToInt().coerceIn(1, 24)).toString()
    }

    /** One of [values] (also matched by [alias] words); for [ordered] values "more"/"less"/"shorter" step along them from now. */
    private fun choice(values: List<String>, alias: Map<String, String> = emptyMap(), ordered: Boolean = false): (String, String, Ctx) -> String = { raw, now, _ ->
        val w = words(raw)
        fun whole(k: String) = Regex("(^| )" + Regex.escape(k) + "( |$)").containsMatchIn(w)
        values.firstOrNull { it.lowercase(Locale.ROOT) == w }
            ?: alias[w]
            ?: (if (NEGATED.containsMatchIn(w)) throw IllegalArgumentException("say the new value: one of ${values.joinToString()}") else null)
            // a step word decides before any keyword in the phrase: "less funny" = less, "less detail" = shorter
            ?: (if (ordered && direction(w) != 0) {
                    val i = values.indexOf(now).coerceAtLeast(0)
                    values[(i + direction(w)).coerceIn(0, values.size - 1)]
                } else null)
            ?: values.firstOrNull { whole(it.lowercase(Locale.ROOT)) }
            ?: alias.entries.firstOrNull { whole(it.key) }?.value
            ?: throw IllegalArgumentException("one of: ${values.joinToString()}")
    }

    private val CLEAR = setOf("clear", "none", "nothing", "empty", "remove", "delete", "off", "no name")

    private fun text(max: Int): (String, String, Ctx) -> String = { raw, _, _ ->
        val t = raw.trim().replace(Regex("\\s+"), " ")
        if (words(t) in CLEAR) "" else t.take(max)
    }

    /** Just a name (it goes into every answer's instructions, so nothing that reads like an instruction). */
    private fun name(raw: String): String {
        val t = raw.trim().replace(Regex("\\s+"), " ").trim('"', '\'', '.', ' ')
        if (words(t) in CLEAR) return ""
        if (!Regex("^[\\p{L}][\\p{L} .'-]{0,39}$").matches(t) || t.split(" ").size > 3)
            throw IllegalArgumentException("say just the name, at most three words (anything else goes in custom_instructions)")
        return t
    }

    private fun time(raw: String): String {
        val w = words(raw).replace(Regex("\\b([ap])\\.?\\s*m\\b\\.?"), "$1m").replace(" o clock", "").trim()
        if (w in setOf("off", "never", "none", "no", "clear", "disable", "disabled", "stop")) return "off"
        val m = Regex("^(\\d{1,2})(?:[:.](\\d{2}))?\\s*(am|pm)?$").find(w)
            ?: throw IllegalArgumentException("a time like 21:30 or 9:30 pm, or off")
        var h = m.groupValues[1].toInt(); val min = m.groupValues[2].ifEmpty { "0" }.toInt()
        // "9" or "9:30" without am / pm could be morning or evening: ask ("09:30", with its zero, is 24-hour)
        if (m.groupValues[3].isEmpty() && h in 1..11 && !m.groupValues[1].startsWith("0"))
            throw IllegalArgumentException("say 9 pm or 9 am, or a 24-hour time like 21:00")
        when (m.groupValues[3]) { "pm" -> if (h < 12) h += 12; "am" -> if (h == 12) h = 0 }
        if (h !in 0..23 || min !in 0..59) throw IllegalArgumentException("a time like 21:30 or 9:30 pm, or off")
        return String.format(Locale.ROOT, "%02d:%02d", h, min)
    }

    private val COLOURS = linkedMapOf("red" to 0, "orange" to 30, "warm yellow" to 40, "yellow" to 55, "green" to 120, "teal" to 170,
        "cyan" to 180, "blue" to 240, "violet" to 270, "purple" to 280, "magenta" to 300, "pink" to 320)

    private fun colourName(s: Settings) = if (s.followSat == 0) "white"
        else COLOURS.entries.firstOrNull { it.value == s.followHue }?.key ?: "hue ${s.followHue}"

    private fun colour(raw: String): String {
        val w = words(raw)
        if (w in RESET) return "warm yellow"
        if (Regex("(^| )(white|warm white)( |$)").containsMatchIn(w)) return "white"
        COLOURS.keys.sortedByDescending { it.length }.firstOrNull { Regex("(^| )" + it + "( |$)").containsMatchIn(w) }?.let { return it }
        NUM.find(w)?.value?.toDoubleOrNull()?.let { n -> val h = n.roundToInt(); if (h in 0..360) return COLOURS.entries.firstOrNull { it.value == h }?.key ?: "hue $h" }
        throw IllegalArgumentException("a colour (${COLOURS.keys.joinToString()}, white) or a hue 0..360")
    }

    private fun voice(raw: String, ctx: Ctx): String {
        val w = words(raw)
        if (w.isEmpty() || w in RESET || w.contains("sofia") || w == "her own" || w == "your own") return "default"
        val list = ctx.voices()
        val bare = w.removeSuffix(" online").trim()
        list.firstOrNull { it.first == raw.trim() || words(it.first) == w }?.let { return it.first }
        list.firstOrNull { words(it.second).removeSuffix(" online").trim() == bare }?.let { return it.first }
        list.firstOrNull { words(it.second).startsWith("$bare ") }?.let { return it.first }          // "american" = the first American voice
        throw IllegalArgumentException("default, or one of the installed voices: call get_settings with key voice for the list")
    }

    private fun lights(raw: String, ctx: Ctx): String {
        if (words(raw) in setOf("on", "off", "true", "false", "enable", "disable", "enabled", "disabled"))
            throw IllegalArgumentException("this is which lights turn red; to switch the red alarm itself on or off, use key red_alarm")
        val names = raw.split(Regex(",| and |&|;")).map { it.trim() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) throw IllegalArgumentException("name at least one light (to stop the red lights, turn red_alarm off)")
        val found = names.map { n -> ctx.colourLight(n) ?: throw IllegalArgumentException("\"$n\" is not a light that can turn red (list_home_devices shows the names)") }
        return found.distinct().joinToString(", ")
    }

    private fun lightSet(s: String) = s.split(",").map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.toSet()

    private fun bool(v: String) = v == "on"
    private fun onOffOf(b: Boolean) = if (b) "on" else "off"

    private val NONE = object : Ctx {
        override fun voices() = emptyList<Pair<String, String>>()
        override fun colourLight(name: String): String? = null
    }

    val ITEMS: List<Item> = listOf(
        // ---- how she talks
        Item("personality", "Personality",
            "british = friendly British (warm, witty, calm), cheerful = upbeat and playful, calm = polite and to the point, " +
                "sassy = witty and teasing, caring = gentle and supportive, desi = Indian warmth with a little Hindi",
            { it.persona }, choice(listOf("british", "cheerful", "calm", "sassy", "caring", "desi"), mapOf(
                "friendly" to "british", "warm" to "british", "normal" to "british", "default" to "british", "upbeat" to "cheerful",
                "playful" to "cheerful", "happy" to "cheerful", "professional" to "calm", "polite" to "calm", "serious" to "calm",
                "teasing" to "sassy", "sarcastic" to "sassy", "cheeky" to "sassy", "gentle" to "caring", "supportive" to "caring",
                "kind" to "caring", "indian" to "desi", "hindi" to "desi")),
            { s, v -> s.persona = v }, Field("f-persona") { it.persona }, note = "applies from her next answer"),
        Item("reply_length", "Reply length", "short, normal or detailed (or shorter / longer)",
            { it.replyLength }, choice(listOf("short", "normal", "detailed"), mapOf("brief" to "short", "medium" to "normal",
                "default" to "normal", "long" to "detailed", "detail" to "detailed", "more detail" to "detailed"), ordered = true),
            { s, v -> s.replyLength = v }, Field("f-length") { it.replyLength }, note = "applies from her next answer"),
        Item("humour", "Humour", "none, some or lots (or more / less)",
            { it.humour }, choice(listOf("none", "some", "lots"), mapOf("no" to "none", "off" to "none", "zero" to "none",
                "no jokes" to "none", "no jokes please" to "none", "no humour" to "none", "no humor" to "none", "a little" to "some", "little" to "some", "bit" to "some", "default" to "some",
                "normal" to "some", "funny" to "lots", "a lot" to "lots"), ordered = true),
            { s, v -> s.humour = v }, Field("f-humour") { it.humour }, note = "applies from her next answer"),
        Item("custom_instructions", "Your own instructions",
            "standing wishes for how she behaves, in the user's words (e.g. \"call me boss\", \"keep me focused on studying\"), " +
                "up to 600 characters; clear = none",
            { it.customPersona }, text(600), { s, v -> s.customPersona = v.take(600) }, Field("f-custom-persona") { it.customPersona },
            needsYes = { _, new -> if (new.isNotEmpty()) "I'd follow that in every answer from now on." else null },
            note = "applies from her next answer"),
        Item("your_name", "Your name", "the user's name, used now and then in greetings: just the name, at most three words (clear = no name)",
            { it.userTitle }, { raw, _, _ -> name(raw) }, { s, v -> s.userTitle = v }, Field("f-title") { it.userTitle }),
        // ---- her voice and listening
        Item("voice", "Voice", "default (her own British voice) or an installed voice; get_settings with key voice lists them",
            { it.voiceName.ifEmpty { "default" } }, { raw, _, ctx -> voice(raw, ctx) },
            { s, v -> s.voiceName = if (v == "default") "" else v }, Field("f-voice") { it.voiceName }),
        Item("speech_speed", "Speaking speed", "0.7 (slow) to 1.4 (fast), normal 1.02; or faster / slower",
            { fmt(it.speechRate.toDouble(), 2) }, number(0.7, 1.4, 0.08, 1.02, 2),
            { s, v -> s.speechRate = v.toFloat() }, Field("f-rate") { it.speechRate.toDouble() }),
        Item("speech_pitch", "Voice pitch", "0.8 (deep) to 1.3 (high), normal 1.0; or higher / lower",
            { fmt(it.speechPitch.toDouble(), 2) }, number(0.8, 1.3, 0.06, 1.0, 2),
            { s, v -> s.speechPitch = v.toFloat() }, Field("f-pitch") { it.speechPitch.toDouble() }),
        Item("listen_language", "Speech language", "the English she listens for: en-IN (India), en-GB (UK) or en-US (US)",
            { it.speechLang }, choice(listOf("en-IN", "en-GB", "en-US"), mapOf("india" to "en-IN", "indian" to "en-IN",
                "uk" to "en-GB", "british" to "en-GB", "england" to "en-GB", "us" to "en-US", "usa" to "en-US", "american" to "en-US")),
            { s, v -> s.speechLang = v }, Field("f-lang") { it.speechLang }),
        Item("wake_word", "Wake word", "on = she listens for her wake word all the time; off = tap her screen to talk",
            { onOffOf(it.wakeEnabled) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.wakeEnabled = bool(v) },
            Field("f-wake") { it.wakeEnabled },
            needsYes = { _, new -> if (new == "off") "Without my wake word you'd have to tap my screen to talk to me, and turn it back on there or in Settings." else null }),
        Item("listen_in_other_apps", "Listen in other apps", "on = she keeps listening for her wake word while another app is on the Tab's screen, and answers by voice (Android shows a notification)",
            { onOffOf(it.listenInBackground) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.listenInBackground = bool(v) },
            Field("f-listen-bg") { it.listenInBackground }),
        Item("tab_control", "Tab control", "on = she may use the Tab's other apps and its settings for you: play in the YouTube app, " +
            "write notes, type WhatsApp messages and emails, open Google Maps, change volume, brightness, Do Not Disturb and " +
            "Bluetooth, and (with full control on in Android's Accessibility settings) tap and type in any app; off = she stays on " +
            "her own screen and doesn't open or use other apps",
            { onOffOf(it.tabControl) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.tabControl = bool(v) },
            Field("f-tab-control") { it.tabControl },
            needsYes = { _, new -> if (new == "on") "I could then open and use your other apps, and type messages and emails for you. " +
                "I'd still ask before sending anything." else null }),
        Item("wake_sensitivity", "Wake sensitivity", "low, normal or high (high wakes more easily but may wake by mistake)",
            { val t = it.wakeThreshold; if (t <= 0.3f) "high" else if (t >= 0.45f) "low" else "normal" },
            choice(listOf("low", "normal", "high"), mapOf("default" to "normal", "medium" to "normal"), ordered = true),
            { s, v -> s.wakeThreshold = when (v) { "high" -> 0.25f; "low" -> 0.5f; else -> 0.35f } },
            Field("f-thr") { val t = it.wakeThreshold; if (t <= 0.3f) "0.25" else if (t >= 0.45f) "0.5" else "0.35" }),
        Item("listen_minutes", "Keep listening for", "minutes she keeps listening after you call her, 0..120 (0 = one question each time)",
            { it.conversationMinutes.toString() }, number(0.0, 120.0, 5.0, 30.0, 0, "min"),
            { s, v -> s.conversationMinutes = v.toInt() }, Field("f-conv") { it.conversationMinutes }),
        // ---- her day
        Item("mood_check_hours", "Mood check-ins", "ask how the user feels every N hours, 1..24, or 0 = never (more often = fewer hours; or say more often / less often)",
            { it.moodCheckHours.toString() }, { raw, now, _ -> moodHours(raw, now) },
            { s, v -> s.moodCheckHours = v.toInt() }, Field("f-mood") { it.moodCheckHours }),
        Item("day_summary_time", "Day summary", "the time of her evening summary of the day, like 21:30, or off",
            { it.summaryTime.ifEmpty { "off" } }, { raw, _, _ -> time(raw) },
            { s, v -> s.summaryTime = if (v == "off") "" else v }, Field("f-summary") { it.summaryTime }),
        Item("remember_automatically", "Remember key points", "on = she saves key points from conversations by herself",
            { onOffOf(it.memoryAuto) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.memoryAuto = bool(v) },
            Field("f-mem-auto") { it.memoryAuto }),
        Item("habit_tips", "Habit suggestions", "on = she suggests routines from the user's habits",
            { onOffOf(it.habitTips) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.habitTips = bool(v) },
            Field("f-habit-tips") { it.habitTips }),
        Item("read_mail_aloud", "Read new email aloud", "on = she says when new email arrives",
            { onOffOf(it.mailAnnounce) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.mailAnnounce = bool(v) },
            Field("f-al-mail") { it.mailAnnounce }),
        // ---- the camera
        Item("camera_preview", "Show the camera on screen", "on = the live picture in the vision panel (the camera itself keeps working)",
            { onOffOf(it.previewEnabled) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.previewEnabled = bool(v) },
            Field("f-preview") { it.previewEnabled }),
        Item("camera_presence", "Use the camera", "on = she sees when the user comes and goes, recognises people and watches the room while they are out",
            { onOffOf(it.presenceEnabled) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.presenceEnabled = bool(v) },
            Field("f-presence") { it.presenceEnabled },
            needsYes = { _, new -> if (new == "off") "I'd stop watching the room: no arrivals or departures, no face recognition, no stranger alerts and no red alarm, and I couldn't tell who is talking to me." else null }),
        Item("away_time", "Away after", "seconds without seeing the user before they count as gone, 30..3600",
            { it.awaySeconds.toString() }, number(30.0, 3600.0, 30.0, 120.0, 0, "s"),
            { s, v -> s.awaySeconds = v.toInt() }, Field("f-away") { it.awaySeconds },
            needsYes = { old, new -> val n = new.toIntOrNull() ?: 0
                if (n > (old.toIntOrNull() ?: 0) && n > 300) "After you leave I'd wait up to ${(n + 59) / 60} minutes before I start watching the room for strangers." else null }),
        // ---- phone alerts
        Item("phone_alerts", "Phone alerts", "master switch for every phone alert below",
            { onOffOf(it.alertsEnabled) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.alertsEnabled = bool(v) },
            Field("f-alerts") { it.alertsEnabled },
            needsYes = { _, new -> if (new == "off") "You'd get no phone alerts at all, not even for a stranger in the room." else null }),
        Item("alert_stranger", "Alert: a stranger is in the room", "phone alert with a photo when a stranger is in the room while the user is out " +
                "(also the wrong-passcode alert and what a visitor said)",
            { onOffOf(it.alertUnknown) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.alertUnknown = bool(v) },
            Field("f-al-unknown") { it.alertUnknown },
            needsYes = { _, new -> if (new == "off") "You wouldn't get a photo alert when a stranger is in the room while you're out, " +
                "or when someone gets my passcode wrong, or hear what a visitor told me." else null }),
        Item("alert_arrival", "Alert: someone arrives", "phone alert each time the user or someone else gets back",
            { onOffOf(it.alertArrive) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.alertArrive = bool(v) },
            Field("f-al-arrive") { it.alertArrive }),
        Item("alert_heater", "Alert: heater switched off", "phone alert when she switches off a heater left on too long (the switch-off itself always happens)",
            { onOffOf(it.alertHeater) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.alertHeater = bool(v) },
            Field("f-al-heater") { it.alertHeater }),
        Item("alert_battery", "Alert: tablet battery low", "phone alert when the tablet's battery is low",
            { onOffOf(it.alertBattery) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.alertBattery = bool(v) },
            Field("f-al-battery") { it.alertBattery }),
        Item("alert_reminders", "Alert: reminder due", "phone alert when a reminder is due (she still says it aloud)",
            { onOffOf(it.alertReminders) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.alertReminders = bool(v) },
            Field("f-al-rem") { it.alertReminders }),
        Item("heater_limit", "Heater auto-off after", "minutes a heater may stay on before she switches it off, 10..720",
            { it.heaterMaxMinutes.toString() }, number(10.0, 720.0, 30.0, 120.0, 0, "min"),
            { s, v -> s.heaterMaxMinutes = v.toInt() }, Field("f-heater") { it.heaterMaxMinutes },
            needsYes = { old, new -> if ((new.toIntOrNull() ?: 0) > (old.toIntOrNull() ?: 0)) "A heater could then stay on for up to $new minutes before I switch it off." else null }),
        // ---- visitors
        Item("ask_visitors", "Ask visitors who they are", "on = she asks an unknown person their name and reason while the user is out, and tells them",
            { onOffOf(it.visitorAsk) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.visitorAsk = bool(v) },
            Field("f-visitor-ask") { it.visitorAsk },
            needsYes = { _, new -> if (new == "off") "I wouldn't ask strangers who they are, so you wouldn't hear what they said." else null }),
        Item("visitors_may_use", "Let visitors use Sofia", "on = strangers can talk to her and switch devices while the user is out",
            { onOffOf(it.visitorsMayUse) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.visitorsMayUse = bool(v) },
            Field("f-visitor-use") { it.visitorsMayUse },
            needsYes = { _, new -> if (new == "on") "Strangers could then talk to me and switch your devices while you're out." else null }),
        // ---- lights
        Item("red_alarm", "Red alarm lights", "on = the alarm lights breathe red when a stranger is in the room",
            { onOffOf(it.redAlarm) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.redAlarm = bool(v) },
            needsYes = { _, new -> if (new == "off") "The lights wouldn't turn red when a stranger is in the room." else null }),
        Item("alarm_lights", "Lights that turn red", "which lights the red alarm uses, comma separated device names (red_alarm switches it on or off)",
            { it.alarmLights }, { raw, _, ctx -> lights(raw, ctx) }, { s, v -> s.alarmLights = v },
            needsYes = { old, new -> if ((lightSet(old) - lightSet(new)).isNotEmpty()) "Only $new would turn red when a stranger is in the room." else null }),
        Item("music_lights", "Music sync", "on = colour lights follow the music she plays",
            { onOffOf(it.musicLights) }, { raw, now, _ -> onOff(raw, now) }, { s, v -> s.musicLights = bool(v) }),
        Item("music_brightness", "Music light brightness", "10..100 percent; or brighter / dimmer",
            { it.musicBrightness.toString() }, number(10.0, 100.0, 15.0, 100.0, 0), { s, v -> s.musicBrightness = v.toInt() }),
        Item("follow_colour", "Follow-me colour", "a colour (red, orange, warm yellow, yellow, green, teal, cyan, blue, violet, purple, magenta, pink, white) or hue 0..360",
            { colourName(it) }, { raw, _, _ -> colour(raw) },
            { s, v -> if (v == "white") s.followSat = 0 else { s.followHue = COLOURS[v] ?: v.removePrefix("hue ").toInt(); s.followSat = 1000 } }),
        Item("follow_size", "Follow-me size", "25..250 percent of the usual glow; or bigger / smaller",
            { it.followScale.toString() }, number(25.0, 250.0, 25.0, 100.0, 0), { s, v -> s.followScale = v.toInt() }),
        Item("follow_direction", "Follow-me direction", "normal or reversed (reversed when it moves the wrong way)",
            { if (it.followFlip) "reversed" else "normal" },
            { raw, now, _ -> val w = words(raw)
                val target = Regex("(^| )(normal|default|reversed|backwards)( |$)").containsMatchIn(w)     // "switch to normal" = normal
                if (!target && Regex("(^| )(flip|swap|switch|other|opposite|wrong|toggle|change)( |$)").containsMatchIn(w)) (if (now == "reversed") "normal" else "reversed")
                else choice(listOf("normal", "reversed"), mapOf("reverse" to "reversed", "backwards" to "reversed", "default" to "normal"))(raw, now, NONE) },
            { s, v -> s.followFlip = v == "reversed" }),
    )

    val KEYS: List<String> = ITEMS.map { it.key }

    fun find(key: String): Item? = ITEMS.firstOrNull { it.key == key.trim().lowercase(Locale.ROOT) }

    /** How a value reads aloud ("" = none). */
    fun show(v: String) = v.ifEmpty { "none" }

    /** [old] instructions with [add] as one more sentence; [old] itself when that sentence is there already. */
    fun addInstruction(old: String, add: String): String {
        val a = add.trim()
        require(a.isNotEmpty()) { "say what to add (to clear them, send clear without add)" }
        val o = old.trim()
        if (o.isEmpty()) return a
        fun norm(s: String) = s.trim().trimEnd('.', '!', '?').trim().lowercase(Locale.ROOT)
        if (o.split(Regex("(?<=[.!?])\\s+")).any { norm(it) == norm(a) }) return old
        val joined = o + (if (o.last() in ".!?") " " else ". ") + a
        require(joined.length <= 600) { "they would be over 600 characters: shorten them first (send the whole new text without add)" }
        return joined
    }

    /** A statement claiming something was changed (a question isn't a claim). Apostrophes as ' (map ’ first). */
    val CLAIMS_DONE = Regex("\\b(done|i(?:'| ha)ve (?:turned|switched|changed|set|updated|made|disabled|enabled|stopped)|" +
        // "it's off now." ends the sentence; "the meeting is on Monday" isn't a claim
        "(?:is|are|'s|'re) (?:now )?(?:off|on|disabled|enabled|changed)(?: now)?(?=[.!]?$)|(?:is|are) now (?:off|on|disabled|enabled|set|changed)\\b|" +
        "has been (?:turned|switched|changed|set)|(?:turned|switched) (?:it |them )?(?:off|on))\\b")
    /** A sentence saying a device was switched ("I've turned on the bed heater", "the lamp is on now."). */
    private val SWITCHED = Regex("\\b(?:turned|switched) (?:it |them )?(?:on|off)\\b|\\b(?:is|are|'s|'re) (?:now )?(?:on|off)(?: now)?(?=[.!]?$)")

    private val COMMON = setOf("alert", "when", "while", "from", "with", "your", "room", "mode", "time", "minutes", "hours", "word",
        "lights", "light", "used", "setting", "settings", "them", "they", "that", "this", "turn", "have", "after", "auto", "sofia")

    private fun plain(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex(" +"), " ").trim()
    private val FILLER = setOf("that", "this", "with", "would", "wouldn", "your", "will", "have", "from", "they", "them", "what", "when",
        "while", "were", "here", "there", "then", "than", "also", "just", "into", "about", "like", "been", "could", "should", "shall",
        "mean", "means", "some", "only", "sure", "okay", "anymore")
    /** The words of a sentence that carry its meaning (4+ letters, not fillers). */
    private fun contentWords(s: String) = plain(s.replace('’', '\'')).split(" ").filter { it.length >= 4 && it !in FILLER }

    /** Words that name a setting in a reply, from its key and label: red_alarm -> alarm, alert_stranger -> stranger. */
    fun wordsFor(item: Item): Set<String> = (item.key.split("_") + item.label.lowercase(Locale.ROOT).split(Regex("[^a-z]+")))
        .filter { it.length >= 4 && it !in COMMON }.toSet()

    /** Words that name the user's devices in a reply ("Lamp light" -> lamp, light), so a claim about one of them is kept. */
    fun deviceWords(names: List<String>): Set<String> = names.flatMap { it.lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+")) }
        .filter { it.length >= 3 && it !in setOf("the", "and", "plug", "socket", "switch", "power") }.toSet()

    /**
     * What to say while changes wait for the owner's yes: the AI's own statements that aren't about them (a claim that
     * something was done stays only when it names a device), then the tablet's [questions], so the yes always answers the
     * question that names exactly what it applies. [about]: words naming the waiting settings ([wordsFor]).
     */
    fun replyWhileAsking(answer: String, questions: List<String>, about: Set<String>, devices: Set<String>, done: List<String> = emptyList()): String {
        val asked = questions.map { plain(it.replace('’', '\'')) }
        val askedTokens = asked.flatMap { it.split(" ") }.toSet()
        val askedWords = questions.flatMap { contentWords(it) }.toSet()
        // names a device as a whole word that the questions don't use (so not the lights the question is about)
        fun namesDevice(s: String) = plain(s).split(" ").any { it in devices && it !in askedTokens }
        // the warning again in other words: most of its words, and at least three, are the question's
        fun echoes(s: String): Boolean {
            val c = contentWords(s).filter { it !in devices }
            val m = c.count { w -> askedWords.any { q -> q.startsWith(w) || w.startsWith(q) } }
            return c.size >= 3 && m >= 3 && m * 2 >= c.size
        }
        val body = answer.replace('’', '\'').replace('‘', '\'').replace(Regex("^\\s*\\[\\w+\\]\\s*"), "")
        val kept = body.split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { s ->
            val l = s.lowercase(Locale.ROOT)
            val otherDevice = namesDevice(s)
            s.isNotEmpty() && !s.endsWith("?") &&
                (about.none { l.contains(it) } || (SWITCHED.containsMatchIn(l) && otherDevice)) &&      // "I've turned on the bed heater"
                asked.none { q -> plain(s).let { it.isNotEmpty() && q.contains(it) } } && !echoes(s) &&     // the warning, copied or reworded
                (!CLAIMS_DONE.containsMatchIn(l) || otherDevice)
        }
        return "[neutral] " + (done + kept + questions).joinToString(" ")
    }

    const val NOT_BY_VOICE = "Only on the Settings screen, never by voice: API keys, AI providers and models, the Smart Life account and " +
        "region, the Gmail login, the face passcode, and the phone-alert topic and server. Camera on/off is set_privacy_mode; " +
        "the home address is set_home_address."
}
