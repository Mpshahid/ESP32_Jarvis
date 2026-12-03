package com.jarvis.tab

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.PhoneNumberUtils
import org.json.JSONObject
import java.util.Locale
import java.util.TimeZone
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Tab control's direct actions (Settings > Tab control): other apps opened at the right place, with what to write already
 * filled in, and the Tab's own settings. Nothing here sends anything: pressing Send is TabControl's, after the owner's yes.
 */
object TabApps {
    const val YOUTUBE = "com.google.android.youtube"
    const val WHATSAPP = "com.whatsapp"
    const val GMAIL = "com.google.android.gm"
    const val MAPS = "com.google.android.apps.maps"
    const val SAMSUNG_NOTES = "com.samsung.android.app.notes"
    const val KEEP = "com.google.android.keep"
    /** Samsung Notes' "new note from shared text" (its other share target adds to an existing note). */
    private const val NOTES_NEW = "com.samsung.android.app.notes.nativecomposer.NativeComposerActionNewActivity"

    fun installed(c: Context, pkg: String) = runCatching { c.packageManager.getPackageInfo(pkg, 0) }.isSuccess

    // ------------------------------------------------------------ other apps

    /** A video in the YouTube app. */
    fun youtube(videoId: String): Intent = Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$videoId")).setPackage(YOUTUBE)

    /** YouTube's search results for [query], in its app. */
    fun youtubeResults(query: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))).setPackage(YOUTUBE)

    /** A new note with [text] in Samsung Notes (or Google Keep); null when neither is installed. */
    fun note(c: Context, title: String, text: String): Intent? {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        if (title.isNotBlank()) send.putExtra(Intent.EXTRA_SUBJECT, title).putExtra(Intent.EXTRA_TITLE, title)
        return when {
            installed(c, SAMSUNG_NOTES) -> {
                val exact = Intent(send).setComponent(ComponentName(SAMSUNG_NOTES, NOTES_NEW))
                if (c.packageManager.resolveActivity(exact, 0) != null) exact else send.setPackage(SAMSUNG_NOTES)
            }
            installed(c, KEEP) -> send.setPackage(KEEP)
            else -> null
        }
    }

    /** The WhatsApp chat with [number] (digits, with the country code) with [text] typed in, not sent. */
    fun whatsapp(number: String, text: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number?text=" + Uri.encode(text))).setPackage(WHATSAPP)

    /** A Gmail email to [to] with the subject and text filled in, not sent. */
    fun email(to: String, subject: String, body: String): Intent =
        Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(to, "@.+") + "?subject=" + Uri.encode(subject) + "&body=" + Uri.encode(body)))
            .putExtra(Intent.EXTRA_EMAIL, arrayOf(to)).putExtra(Intent.EXTRA_SUBJECT, subject).putExtra(Intent.EXTRA_TEXT, body)
            .setPackage(GMAIL)

    private val TRAVEL = setOf("driving", "walking", "cycling", "transit")

    /** Google Maps at [place]: the place, the directions to it (from [from] if known), or navigation. */
    fun maps(place: String, show: String, travel: String, from: String?): Intent {
        val q = Uri.encode(place)
        val mode = if (travel in TRAVEL) travel else "driving"
        val uri = if (show == "navigate" && mode != "transit")       // (Maps navigates by car, on foot or by bike)
            "google.navigation:q=$q&mode=" + when (mode) { "walking" -> "w"; "cycling" -> "b"; else -> "d" }
        else if (show == "directions" || show == "navigate")
            "https://www.google.com/maps/dir/?api=1&destination=$q&travelmode=$mode" + (from?.takeIf { it.isNotBlank() }?.let { "&origin=" + Uri.encode(it) } ?: "")
        else "geo:0,0?q=$q"
        return Intent(Intent.ACTION_VIEW, Uri.parse(uri)).setPackage(MAPS)
    }

    // ------------------------------------------------------------ contacts

    class Person(val name: String, val phones: List<String>, val emails: List<String>)

    fun contactsAllowed(c: Context) = c.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /**
     * The contacts [name] means: the same name, else every word of it starting a word of theirs ("ali" -> "Ali Khan"),
     * else names containing it. People saved twice under one name count once. Mobiles first. Needs READ_CONTACTS.
     */
    fun contacts(c: Context, name: String): List<Person> {
        val want = plain(name)
        if (want.isEmpty()) return emptyList()
        class Acc(val name: String) { val phones = ArrayList<String>(); val emails = ArrayList<String>(); val mobiles = HashSet<String>() }
        val byName = LinkedHashMap<String, Acc>()
        c.contentResolver.query(ContactsContract.Data.CONTENT_URI,
            arrayOf(ContactsContract.Data.DISPLAY_NAME, ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1, ContactsContract.Data.DATA2),
            "${ContactsContract.Data.MIMETYPE} IN (?, ?)",
            arrayOf(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE, ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE), null)?.use { cur ->
            while (cur.moveToNext()) {
                val dn = cur.getString(0)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val data = cur.getString(2)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                val a = byName.getOrPut(plain(dn)) { Acc(dn) }
                if (cur.getString(1) == ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE) {
                    if (data !in a.phones) a.phones += data
                    if (cur.getInt(3) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE) a.mobiles += data
                } else if (data !in a.emails) a.emails += data
            }
        }
        val all = byName.values.map { a -> Person(a.name, a.phones.sortedBy { if (it in a.mobiles) 0 else 1 }, a.emails) }
        all.filter { plain(it.name) == want }.takeIf { it.isNotEmpty() }?.let { return it }
        val words = want.split(" ")
        all.filter { p -> val theirs = plain(p.name).split(" "); words.all { w -> theirs.any { it.startsWith(w) } } }.takeIf { it.isNotEmpty() }?.let { return it }
        return all.filter { plain(it.name).contains(want) }
    }

    /** A phone number as WhatsApp wants it (country code and digits, no +), or null if it isn't a whole number. */
    fun international(number: String): String? {
        val raw = number.filter { it.isDigit() || it == '+' }
        val digits = when {
            raw.startsWith("+") -> raw.drop(1).filter { it.isDigit() }
            raw.startsWith("00") -> raw.drop(2)
            else -> PhoneNumberUtils.formatNumberToE164(raw, country())?.drop(1)
        }
        return digits?.takeIf { it.length in 8..15 }
    }

    /** The country local numbers belong to: from the Tab's time zone (its language can be another country's English). */
    private fun country(): String = when (TimeZone.getDefault().id) {
        "Europe/London", "Europe/Belfast", "Europe/Jersey", "Europe/Guernsey", "Europe/Isle_of_Man" -> "GB"
        "Europe/Dublin" -> "IE"
        "Asia/Kolkata", "Asia/Calcutta" -> "IN"
        else -> Locale.getDefault().country.ifBlank { "GB" }
    }

    private fun plain(s: String) = s.lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    // ------------------------------------------------------------ the Tab's own settings

    private fun audio(c: Context) = c.getSystemService(AudioManager::class.java)
    private fun notifications(c: Context) = c.getSystemService(NotificationManager::class.java)

    fun stream(setting: String) = when (setting) {
        "alarm_volume" -> AudioManager.STREAM_ALARM
        "notification_volume" -> AudioManager.STREAM_NOTIFICATION
        else -> AudioManager.STREAM_MUSIC
    }

    fun volume(c: Context, stream: Int): Int = audio(c).let { it.getStreamVolume(stream) * 100 / it.getStreamMaxVolume(stream).coerceAtLeast(1) }

    fun setVolume(c: Context, stream: Int, pct: Int): Int {
        val a = audio(c)
        val max = a.getStreamMaxVolume(stream)
        a.setStreamVolume(stream, (pct.coerceIn(0, 100) * max + 50) / 100, 0)
        return volume(c, stream)
    }

    /** May change the Tab's brightness ("Modify system settings" allowed for Sofia). */
    fun canWrite(c: Context) = Settings.System.canWrite(c)

    fun autoBrightness(c: Context) = runCatching {
        Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
    }.getOrDefault(false)

    // Android's brightness slider isn't linear: its position maps to brightness by an HLG curve (BrightnessUtils)
    private const val R = 0.5f; private const val A = 0.17883277f; private const val B = 0.28466892f; private const val C = 0.55991073f

    /** The Tab's brightness, as a percent of its own brightness slider. */
    fun brightness(c: Context): Int {
        val v = runCatching { Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS) }.getOrDefault(128)
        val lin = (v - 1).coerceIn(0, 254) / 254f * 12f
        val pos = if (lin <= 1f) R * sqrt(lin) else A * ln(lin - B) + C
        return (pos * 100).roundToInt().coerceIn(0, 100)
    }

    /** Sets the Tab's brightness (a percent of its slider) for every app; auto brightness goes off. */
    fun setBrightness(c: Context, pct: Int) {
        val pos = pct.coerceIn(1, 100) / 100f
        val lin = if (pos <= R) (pos / R).pow(2) else exp((pos - C) / A) + B
        val value = (1 + 254 * (lin / 12f).coerceIn(0f, 1f)).roundToInt()
        Settings.System.putInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
    }

    fun setAutoBrightness(c: Context, on: Boolean) {
        Settings.System.putInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
            if (on) Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC else Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
    }

    /** May turn Do Not Disturb on and off (Sofia's notification access, used for new-mail notices, also allows it). */
    fun dndAllowed(c: Context) = notifications(c).isNotificationPolicyAccessGranted

    fun dndOn(c: Context) = notifications(c).currentInterruptionFilter.let {
        it != NotificationManager.INTERRUPTION_FILTER_ALL && it != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    /** Do Not Disturb on (priority only: alarms still ring) or off. */
    fun setDnd(c: Context, on: Boolean) = notifications(c).setInterruptionFilter(
        if (on) NotificationManager.INTERRUPTION_FILTER_PRIORITY else NotificationManager.INTERRUPTION_FILTER_ALL)

    /** The torch (the flash on the back); false when there is none. */
    fun torch(c: Context, on: Boolean): Boolean {
        val cm = c.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { id ->
            runCatching { cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) }.getOrNull() == true
        } ?: return false
        cm.setTorchMode(id, on)
        return true
    }

    /** A page of the Settings app, by name. */
    fun settingsPage(page: String): Intent? = when (page) {
        "wifi" -> Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
        "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        "display" -> Intent(Settings.ACTION_DISPLAY_SETTINGS)
        "sound" -> Intent(Settings.ACTION_SOUND_SETTINGS)
        "battery" -> Intent(Intent.ACTION_POWER_USAGE_SUMMARY)
        "apps" -> Intent(Settings.ACTION_APPLICATION_SETTINGS)
        "storage" -> Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)
        "date_time" -> Intent(Settings.ACTION_DATE_SETTINGS)
        "about" -> Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)
        "settings" -> Intent(Settings.ACTION_SETTINGS)
        else -> null
    }

    // ------------------------------------------------------------ what Android lets her do (Settings > Tab control)

    /** Which of Tab control's Android permissions are on. */
    fun status(c: Context): JSONObject = JSONObject()
        .put("accessibility", TabControl.enabled(c)).put("connected", TabControl.instance != null)
        .put("contacts", contactsAllowed(c)).put("writeSettings", canWrite(c)).put("dnd", dndAllowed(c))
        .put("overlay", Settings.canDrawOverlays(c))

    /** The Android page where the owner turns one of them on (contacts is a question instead: see MainActivity). */
    fun permissionPage(c: Context, which: String): List<Intent> = when (which) {
        // straight to Sofia's own switch where Android allows it, else the Accessibility list
        "accessibility" -> listOf(Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(c, TabControl::class.java).flattenToString()),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        "writeSettings" -> listOf(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + c.packageName)))
        "dnd" -> listOf(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
        "overlay" -> listOf(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + c.packageName)))
        else -> emptyList()
    }
}
