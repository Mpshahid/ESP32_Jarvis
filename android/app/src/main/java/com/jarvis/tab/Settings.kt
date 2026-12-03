package com.jarvis.tab

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * App settings. Secrets (Claude API key, Tuya secret, alert topic) are encrypted with an
 * AES-256-GCM key that lives in the Android Keystore and never leaves it.
 */
class Settings(context: Context) {
    private val secure = context.getSharedPreferences("jarvis_secure", Context.MODE_PRIVATE)
    private val plain = context.getSharedPreferences("jarvis_settings", Context.MODE_PRIVATE)

    // ---- secrets -------------------------------------------------------------
    var claudeKey: String
        get() = getSecret("claude_key")
        set(v) = putSecret("claude_key", v)
    var tuyaId: String
        get() = getSecret("tuya_id")
        set(v) = putSecret("tuya_id", v)
    var tuyaSecret: String
        get() = getSecret("tuya_secret")
        set(v) = putSecret("tuya_secret", v)
    /** Needed to teach Sofia a face (or forget one), and to prove who you are when she doesn't recognise you. Empty = no passcode. */
    var facePass: String
        get() = getSecret("face_pass")
        set(v) = putSecret("face_pass", v)
    /** Gmail app password (16 letters) for the read-only inbox list; see Inbox. */
    var mailPass: String
        get() = getSecret("mail_pass")
        set(v) = putSecret("mail_pass", v)
    /** Local keys typed in Settings > Smart home, by device id; they override the account's key for that device. */
    var localKeyOverrides: Map<String, String>
        get() = runCatching { JSONObject(getSecret("local_keys").ifEmpty { "{}" }).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } }.getOrDefault(emptyMap())
        set(v) = putSecret("local_keys", if (v.isEmpty()) "" else JSONObject(v as Map<*, *>).toString())
    var ntfyTopic: String
        get() = getSecret("ntfy_topic").ifEmpty { Alerts.newTopic().also { putSecret("ntfy_topic", it) } }
        set(v) = putSecret("ntfy_topic", v)

    // ---- AI providers ----------------------------------------------------------
    /** An extra AI provider with an OpenAI-style API (see OpenAiMind). Its key is stored encrypted, separately. */
    class Provider(val id: String, val name: String, val baseUrl: String, val model: String, val priceIn: Double, val priceOut: Double)

    /** "anthropic" (Claude, key above) or the id of one of [providers]. */
    var aiProvider: String get() = plain.getString("ai_provider", "anthropic")!!; set(v) = plain.edit().putString("ai_provider", v).apply()
    var claudeModel: String get() = plain.getString("claude_model", Brain.DEFAULT_MODEL)!!; set(v) = plain.edit().putString("claude_model", v).apply()
    private var providersJson: String get() = plain.getString("ai_providers", "[]")!!; set(v) = plain.edit().putString("ai_providers", v).apply()

    fun providers(): List<Provider> {
        val arr = runCatching { JSONArray(providersJson) }.getOrDefault(JSONArray())
        return List(arr.length()) { arr.getJSONObject(it) }.map {
            Provider(it.getString("id"), it.optString("name"), it.optString("baseUrl"), it.optString("model"), it.optDouble("priceIn", 0.0), it.optDouble("priceOut", 0.0))
        }
    }
    fun providerKey(id: String): String = getSecret("provider_key_$id")

    // ---- plain settings --------------------------------------------------------
    private fun str(key: String, default: String) = plain.getString(key, default)!!
    private fun bool(key: String, default: Boolean) = plain.getBoolean(key, default)
    private fun int(key: String, default: Int) = plain.getInt(key, default)

    /** Light strips follow the music Sofia plays. */
    /** "Follow me" strip light runs the other way round from the camera's view. */
    /** "Follow me" colour (hue 0..360, saturation 0..1000; 0 = white) and area size in percent (the panel's Area - / +). */
    var followHue: Int get() = int("follow_hue", 40); set(v) = plain.edit().putInt("follow_hue", v).apply()
    var followSat: Int get() = int("follow_sat", 1000); set(v) = plain.edit().putInt("follow_sat", v).apply()
    var followScale: Int get() = int("follow_scale", 100); set(v) = plain.edit().putInt("follow_scale", v).apply()
    var followFlip: Boolean get() = bool("follow_flip", false); set(v) = plain.edit().putBoolean("follow_flip", v).apply()
    /** How bright the lights are while they follow the music, 10..100 %. */
    /** Red breathing alarm lights when an unknown person is seen while nobody known is home, and which lights. */
    var redAlarm: Boolean get() = bool("red_alarm", true); set(v) = plain.edit().putBoolean("red_alarm", v).apply()
    var alarmLights: String get() = str("alarm_lights", "Smart RGB, Lamp light, Room light"); set(v) = plain.edit().putString("alarm_lights", v).apply()
    var musicBrightness: Int get() = int("music_brightness", 100); set(v) = plain.edit().putInt("music_brightness", v).apply()
    var musicLights: Boolean get() = bool("music_lights", true); set(v) = plain.edit().putBoolean("music_lights", v).apply()
    var tuyaRegion: String get() = str("tuya_region", "eu"); set(v) = plain.edit().putString("tuya_region", v).apply()
    var userTitle: String get() = str("user_title", ""); set(v) = plain.edit().putString("user_title", v).apply()
    var speechLang: String get() = str("speech_lang", "en-IN"); set(v) = plain.edit().putString("speech_lang", v).apply()
    /** On-device AI: off | small (small questions on the Tab, the rest online) | all (everything on the Tab). */
    var localAi: String get() = str("local_ai", "small"); set(v) = plain.edit().putString("local_ai", v).apply()
    /** Where routes start: an address or postcode the user typed (empty = the tablet's own location). */
    var homeAddress: String get() = str("home_address", ""); set(v) = plain.edit().putString("home_address", v).apply()
    var ntfyServer: String get() = str("ntfy_server", "https://ntfy.sh"); set(v) = plain.edit().putString("ntfy_server", v).apply()
    var wakeEnabled: Boolean get() = bool("wake_enabled", true); set(v) = plain.edit().putBoolean("wake_enabled", v).apply()
    /** She keeps listening for her wake word while another app is on screen (a notification shows it). */
    var listenInBackground: Boolean get() = bool("listen_background", true); set(v) = plain.edit().putBoolean("listen_background", v).apply()
    /** PC link (Settings > Camera & presence): Sofia PC Link locks the owner's PC when they leave and wakes it when they're back. */
    var pcLink: Boolean get() = bool("pc_link", false); set(v) = plain.edit().putBoolean("pc_link", v).apply()
    /** The PC link's code, shared with the PC program (a secret: it proves requests and answers are genuine). */
    var pcCode: String
        get() = getSecret("pc_code").ifEmpty { PcLink.newCode().also { putSecret("pc_code", it) } }
        set(v) = putSecret("pc_code", v)
    /** "Stand by": she doesn't listen for her name until she is tapped (kept across restarts). */
    var standby: Boolean get() = bool("standby", false); set(v) = plain.edit().putBoolean("standby", v).apply()
    /** Tab control: she may use the Tab's other apps and its settings for the owner (Settings > Tab control). Off until they turn it on. */
    var tabControl: Boolean get() = bool("tab_control", false); set(v) = plain.edit().putBoolean("tab_control", v).apply()
    var wakeThreshold: Float get() = plain.getFloat("wake_threshold", 0.35f); set(v) = plain.edit().putFloat("wake_threshold", v).apply()
    /** After the wake word the microphone stays open this long (sliding, from the last thing heard). 0 = one question per wake. */
    var conversationMinutes: Int get() = int("conversation_minutes", 30); set(v) = plain.edit().putInt("conversation_minutes", v).apply()
    /** Sofia asks how you feel every this many hours while you are at the panel. 0 = never. */
    var moodCheckHours: Int get() = int("mood_check_every_hours", 1); set(v) = plain.edit().putInt("mood_check_every_hours", v).apply()
    var lastMoodCheckAt: Long get() = plain.getLong("last_mood_check", 0); set(v) = plain.edit().putLong("last_mood_check", v).apply()
    /** The day (yyyy-MM-dd) on which the user asked not to be asked again. */
    var moodOffDay: String get() = str("mood_off_day", ""); set(v) = plain.edit().putString("mood_off_day", v).apply()
    var mailUser: String get() = str("mail_user", ""); set(v) = plain.edit().putString("mail_user", v).apply()
    val hasMail get() = mailUser.isNotBlank() && mailPass.isNotBlank()
    /** Save key points from conversations automatically (Settings > Memory). */
    var memoryAuto: Boolean get() = bool("memory_auto", true); set(v) = plain.edit().putBoolean("memory_auto", v).apply()
    /** Sofia suggests routines from your habits and reminds you when a usual "off" is missed. */
    var habitTips: Boolean get() = bool("habit_tips", true); set(v) = plain.edit().putBoolean("habit_tips", v).apply()
    /** Habit suggestions the user turned down (ids), and when each was last offered out loud (id -> ms). */
    var habitDismissed: String get() = plain.getString("habit_dismissed", "[]") ?: "[]"; set(v) = plain.edit().putString("habit_dismissed", v).apply()
    var habitOffered: String get() = plain.getString("habit_offered", "{}") ?: "{}"; set(v) = plain.edit().putString("habit_offered", v).apply()
    /** "HH:mm" for the spoken / phone summary of the day; empty = off. */
    var summaryTime: String get() = str("summary_time", "21:30"); set(v) = plain.edit().putString("summary_time", v).apply()
    var lastSummaryDay: String get() = str("last_summary_day", ""); set(v) = plain.edit().putString("last_summary_day", v).apply()
    /** Privacy mode: the camera is switched off until the owner turns it back on (kept across restarts). */
    var privacyMode: Boolean get() = bool("privacy_mode", false); set(v) = plain.edit().putBoolean("privacy_mode", v).apply()
    // ---- personality (Settings > Personality) ----
    var persona: String get() = str("persona", "british"); set(v) = plain.edit().putString("persona", v).apply()
    var replyLength: String get() = str("reply_length", "normal"); set(v) = plain.edit().putString("reply_length", v).apply()
    var humour: String get() = str("humour", "some"); set(v) = plain.edit().putString("humour", v).apply()
    var customPersona: String get() = str("custom_persona", ""); set(v) = plain.edit().putString("custom_persona", v).apply()
    /** Text-to-speech voice name; empty = her default British female voice. */
    var voiceName: String get() = str("voice_name", ""); set(v) = plain.edit().putString("voice_name", v).apply()
    var speechRate: Float get() = plain.getFloat("speech_rate", 1.02f); set(v) = plain.edit().putFloat("speech_rate", v).apply()
    var speechPitch: Float get() = plain.getFloat("speech_pitch", 1.0f); set(v) = plain.edit().putFloat("speech_pitch", v).apply()
    var presenceEnabled: Boolean get() = bool("presence_enabled", true); set(v) = plain.edit().putBoolean("presence_enabled", v).apply()
    var previewEnabled: Boolean get() = bool("preview_enabled", true); set(v) = plain.edit().putBoolean("preview_enabled", v).apply()
    var awaySeconds: Int get() = int("away_seconds", 120); set(v) = plain.edit().putInt("away_seconds", v).apply()
    var alertsEnabled: Boolean get() = bool("alerts_enabled", true); set(v) = plain.edit().putBoolean("alerts_enabled", v).apply()
    /** While nobody she knows is home: ask an unknown visitor who they are, and keep the answer for the owner. */
    var visitorAsk: Boolean get() = bool("visitor_ask", true); set(v) = plain.edit().putBoolean("visitor_ask", v).apply()
    /** Off (default): with a stranger in view and nobody known home, Sofia takes no requests and the device tiles are locked. */
    var visitorsMayUse: Boolean get() = bool("visitors_may_use", false); set(v) = plain.edit().putBoolean("visitors_may_use", v).apply()
    /** [{"t": millis, "said": "..." | null}] - unknown people who came while the owner was away. */
    var visitorsJson: String get() = str("visitors", "[]"); set(v) = plain.edit().putString("visitors", v).apply()
    /** Say "New email from ..." aloud when one arrives and the owner is at the panel. */
    var mailAnnounce: Boolean get() = bool("mail_announce", true); set(v) = plain.edit().putBoolean("mail_announce", v).apply()
    var alertUnknown: Boolean get() = bool("alert_unknown", true); set(v) = plain.edit().putBoolean("alert_unknown", v).apply()
    var alertArrive: Boolean get() = bool("alert_arrive", false); set(v) = plain.edit().putBoolean("alert_arrive", v).apply()
    var alertHeater: Boolean get() = bool("alert_heater", true); set(v) = plain.edit().putBoolean("alert_heater", v).apply()
    var alertBattery: Boolean get() = bool("alert_battery", true); set(v) = plain.edit().putBoolean("alert_battery", v).apply()
    var alertReminders: Boolean get() = bool("alert_reminders", true); set(v) = plain.edit().putBoolean("alert_reminders", v).apply()
    var heaterMaxMinutes: Int get() = int("heater_max_minutes", 120); set(v) = plain.edit().putInt("heater_max_minutes", v).apply()
    /** JSON {heater id: since when it has been on}, so a restart doesn't give a heater that is on a fresh full limit. */
    var heaterOnSince: String get() = str("heater_on_since", "{}"); set(v) = plain.edit().putString("heater_on_since", v).apply()
    var facesJson: String get() = str("faces", ""); set(v) = plain.edit().putString("faces", v).apply()
    var usageDay: String get() = str("usage_day", ""); set(v) = plain.edit().putString("usage_day", v).apply()
    var usageDayIn: Long get() = plain.getLong("usage_day_in", 0); set(v) = plain.edit().putLong("usage_day_in", v).apply()
    var usageDayOut: Long get() = plain.getLong("usage_day_out", 0); set(v) = plain.edit().putLong("usage_day_out", v).apply()
    /** {"yyyy-MM-dd": [tokensIn, tokensOut, calls]} for the last two months (the usage monitor). */
    var usageHistoryJson: String get() = str("usage_history", "{}"); set(v) = plain.edit().putString("usage_history", v).apply()
    var remindersJson: String get() = str("reminders", "[]"); set(v) = plain.edit().putString("reminders", v).apply()
    /** All routines (see Routines). The first time, the old arrive / leave lists become two routines. */
    var routinesJson: String
        get() = plain.getString("routines", null) ?: Routines.toJson(listOf(
            Routines.Routine("arrive", "When I arrive", "arrive", "", emptyList(), onArrive.map { Routines.Action("on", it.trim()) }, true),
            Routines.Routine("leave", "When I leave", "leave", "", emptyList(), onLeave.map { Routines.Action("off", it.trim()) }, true)))
        set(v) = plain.edit().putString("routines", v).apply()
    var onArrive: List<String>
        get() = readList("on_arrive", listOf("Room light"))
        set(v) = plain.edit().putString("on_arrive", JSONArray(v).toString()).apply()
    var onLeave: List<String>
        get() = readList("on_leave", listOf("Room light", "Lamp light", "Smart RGB", "Mirror light", "Bed heater"))
        set(v) = plain.edit().putString("on_leave", JSONArray(v).toString()).apply()

    val hasClaude get() = claudeKey.isNotBlank()
    val hasTuya get() = tuyaId.isNotBlank() && tuyaSecret.isNotBlank()

    /** What the settings screen may see: never the API secrets themselves. */
    fun toPublicJson(faceNames: List<String> = emptyList()): JSONObject = JSONObject()
        .put("hasClaudeKey", hasClaude).put("hasTuya", hasTuya).put("tuyaRegion", tuyaRegion)
        .put("userTitle", userTitle).put("speechLang", speechLang).put("homeAddress", homeAddress).put("localAi", localAi)
        .put("wakeEnabled", wakeEnabled).put("listenBackground", listenInBackground).put("tabControl", tabControl).put("pcLink", pcLink).put("wakeThreshold", wakeThreshold.toDouble()).put("conversationMinutes", conversationMinutes).put("moodCheckHours", moodCheckHours)
        .put("persona", persona).put("replyLength", replyLength).put("humour", humour).put("customPersona", customPersona)
        .put("voiceName", voiceName).put("speechRate", speechRate.toDouble()).put("speechPitch", speechPitch.toDouble())
        .put("privacyMode", privacyMode).put("presenceEnabled", presenceEnabled).put("previewEnabled", previewEnabled).put("awaySeconds", awaySeconds)
        .put("ntfyTopic", ntfyTopic).put("ntfyServer", ntfyServer)
        .put("memoryAuto", memoryAuto).put("habitTips", habitTips).put("summaryTime", summaryTime).put("mailAnnounce", mailAnnounce).put("mailUser", mailUser).put("hasMailPass", mailPass.isNotBlank()).put("visitorAsk", visitorAsk).put("visitorsMayUse", visitorsMayUse)
        .put("alertsEnabled", alertsEnabled).put("alertUnknown", alertUnknown).put("alertArrive", alertArrive)
        .put("alertHeater", alertHeater).put("alertBattery", alertBattery).put("alertReminders", alertReminders)
        .put("heaterMaxMinutes", heaterMaxMinutes)
        .put("onArrive", JSONArray(onArrive)).put("onLeave", JSONArray(onLeave))
        .put("faces", JSONArray(faceNames)).put("hasFacePass", facePass.isNotBlank())
        .put("aiProvider", aiProvider).put("claudeModel", claudeModel)
        .put("providers", JSONArray(providers().map {
            JSONObject().put("id", it.id).put("name", it.name).put("baseUrl", it.baseUrl).put("model", it.model)
                .put("priceIn", it.priceIn).put("priceOut", it.priceOut).put("hasKey", providerKey(it.id).isNotBlank())
        }))

    /** Apply what the settings screen sent. Empty secret fields keep the stored value. */
    fun update(json: JSONObject) {
        json.optString("claudeKey").trim().takeIf { it.isNotEmpty() }?.let { claudeKey = it }
        json.optString("tuyaId").trim().takeIf { it.isNotEmpty() }?.let { tuyaId = it }
        json.optString("tuyaSecret").trim().takeIf { it.isNotEmpty() }?.let { tuyaSecret = it }
        json.optString("ntfyTopic").trim().takeIf { it.isNotEmpty() }?.let { ntfyTopic = it }
        if (json.has("ntfyServer")) ntfyServer = json.getString("ntfyServer").trim().ifEmpty { "https://ntfy.sh" }
        if (json.has("tuyaRegion")) tuyaRegion = json.getString("tuyaRegion")
        if (json.has("userTitle")) userTitle = json.getString("userTitle").trim()
        if (json.has("speechLang")) speechLang = json.getString("speechLang")
        if (json.has("localAi")) localAi = json.getString("localAi").takeIf { it in setOf("off", "small", "all") } ?: "small"
        if (json.has("homeAddress")) homeAddress = json.getString("homeAddress").trim()
        if (json.has("wakeEnabled")) wakeEnabled = json.getBoolean("wakeEnabled")
        if (json.has("listenBackground")) listenInBackground = json.getBoolean("listenBackground")
        if (json.has("tabControl")) tabControl = json.getBoolean("tabControl")
        if (json.has("pcLink")) pcLink = json.getBoolean("pcLink")
        if (json.has("wakeThreshold")) wakeThreshold = json.getDouble("wakeThreshold").toFloat()
        if (json.has("conversationMinutes")) conversationMinutes = json.getInt("conversationMinutes").coerceIn(0, 120)
        if (json.has("moodCheckHours")) moodCheckHours = json.getInt("moodCheckHours").coerceIn(0, 24)
        if (json.has("persona")) persona = json.getString("persona")
        if (json.has("replyLength")) replyLength = json.getString("replyLength")
        if (json.has("humour")) humour = json.getString("humour")
        if (json.has("customPersona")) customPersona = json.getString("customPersona").trim().take(600)
        if (json.has("voiceName")) voiceName = json.getString("voiceName")
        if (json.has("speechRate")) speechRate = json.getDouble("speechRate").toFloat().coerceIn(0.6f, 1.6f)
        if (json.has("speechPitch")) speechPitch = json.getDouble("speechPitch").toFloat().coerceIn(0.7f, 1.4f)
        if (json.has("privacyMode")) privacyMode = json.getBoolean("privacyMode")
        if (json.has("presenceEnabled")) presenceEnabled = json.getBoolean("presenceEnabled")
        if (json.has("previewEnabled")) previewEnabled = json.getBoolean("previewEnabled")
        if (json.has("awaySeconds")) awaySeconds = json.getInt("awaySeconds").coerceIn(30, 3600)
        if (json.has("alertsEnabled")) alertsEnabled = json.getBoolean("alertsEnabled")
        json.optJSONObject("localKeys")?.let { o ->
            val m = HashMap(localKeyOverrides)
            o.keys().forEach { id -> val k = o.optString(id).trim(); if (k.isEmpty()) m.remove(id) else m[id] = k }
            localKeyOverrides = m
        }
        if (json.has("mailUser")) mailUser = json.getString("mailUser").trim()
        json.optString("mailPass").trim().takeIf { it.isNotEmpty() }?.let { mailPass = it }
        if (json.has("memoryAuto")) memoryAuto = json.getBoolean("memoryAuto")
        if (json.has("habitTips")) habitTips = json.getBoolean("habitTips")
        if (json.has("summaryTime")) summaryTime = json.getString("summaryTime").trim().let { if (Regex("^\\d{1,2}:\\d{2}$").matches(it)) it else "" }
        if (json.has("mailAnnounce")) mailAnnounce = json.getBoolean("mailAnnounce")
        if (json.has("visitorAsk")) visitorAsk = json.getBoolean("visitorAsk")
        if (json.has("visitorsMayUse")) visitorsMayUse = json.getBoolean("visitorsMayUse")
        if (json.has("alertUnknown")) alertUnknown = json.getBoolean("alertUnknown")
        if (json.has("alertArrive")) alertArrive = json.getBoolean("alertArrive")
        if (json.has("alertHeater")) alertHeater = json.getBoolean("alertHeater")
        if (json.has("alertBattery")) alertBattery = json.getBoolean("alertBattery")
        if (json.has("alertReminders")) alertReminders = json.getBoolean("alertReminders")
        if (json.has("heaterMaxMinutes")) heaterMaxMinutes = json.getInt("heaterMaxMinutes").coerceIn(10, 720)
        if (json.has("aiProvider")) aiProvider = json.getString("aiProvider")
        if (json.has("claudeModel")) claudeModel = json.getString("claudeModel").takeIf { it in Brain.CLAUDE_MODELS } ?: Brain.DEFAULT_MODEL
        json.optJSONArray("providers")?.let { arr ->
            val keep = HashSet<String>(); val out = JSONArray()
            fun price(o: JSONObject, k: String) = o.optDouble(k, 0.0).let { if (it.isNaN() || it < 0) 0.0 else it }
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val id = o.optString("id").ifBlank { "p" + System.currentTimeMillis().toString(36) + i }
                keep += id
                o.optString("key").trim().takeIf { it.isNotEmpty() }?.let { putSecret("provider_key_$id", it) }   // empty keeps the saved key
                out.put(JSONObject().put("id", id).put("name", o.optString("name").trim().ifEmpty { "Provider ${i + 1}" })
                    .put("baseUrl", o.optString("baseUrl").trim()).put("model", o.optString("model").trim())
                    .put("priceIn", price(o, "priceIn")).put("priceOut", price(o, "priceOut")))
            }
            providers().filter { it.id !in keep }.forEach { putSecret("provider_key_${it.id}", "") }               // removed: forget its key
            providersJson = out.toString()
            if (aiProvider != "anthropic" && aiProvider !in keep) aiProvider = "anthropic"
        }
        if (json.optBoolean("forgetSecrets")) secure.edit().clear().apply()
    }

    private fun readList(key: String, default: List<String>): List<String> {
        val raw = plain.getString(key, null) ?: return default
        val arr = JSONArray(raw)
        return List(arr.length()) { arr.getString(it) }
    }

    // ---- AES-GCM with a Keystore key ------------------------------------------------
    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun putSecret(name: String, value: String) {
        if (value.isEmpty()) { secure.edit().remove(name).apply(); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val blob = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        secure.edit().putString(name, Base64.encodeToString(blob, Base64.NO_WRAP)).apply()
    }

    private fun getSecret(name: String): String {
        val stored = secure.getString(name, null) ?: return ""
        return try {
            val blob = Base64.decode(stored, Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, blob, 0, 12))
            String(cipher.doFinal(blob, 12, blob.size - 12), Charsets.UTF_8)
        } catch (e: Exception) { "" }
    }

    companion object { private const val KEY_ALIAS = "jarvis_settings_key" }
}
