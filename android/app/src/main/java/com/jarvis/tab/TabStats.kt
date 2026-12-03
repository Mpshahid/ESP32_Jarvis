package com.jarvis.tab

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * How the Tab itself is doing, for the small TAB panel on the HUD: Sofia's CPU use and core clocks, memory, battery,
 * temperature and thermal state, storage, network and internet latency, uptime. Call [snapshot] on a worker
 * thread every few seconds. Android does not let apps read the whole system's CPU load, so CPU is Sofia's own
 * share of the 8 cores plus how fast the cores are clocked right now.
 */
class TabStats(private val ctx: Context) {

    private val startedMs = SystemClock.elapsedRealtime()
    private var lastCpuMs = Process.getElapsedCpuTime()
    private var lastWallMs = SystemClock.elapsedRealtime()
    private var lastFrames = 0L
    private var lastFramesAt = 0L
    private var pssMb = 0
    private var pssAt = 0L
    @Volatile private var pingMs = -1
    @Volatile private var pingOk = true
    @Volatile private var pinging = false
    private var pingAt = 0L
    private val cores = Runtime.getRuntime().availableProcessors()
    private val maxFreqs: List<Long> = (0 until cores).map { readLong("/sys/devices/system/cpu/cpu$it/cpufreq/cpuinfo_max_freq") ?: 0L }

    /** One reading. [cameraFrames] is Vision's running frame count. Blocking (a few ms). */
    fun snapshot(cameraFrames: Long): JSONObject {
        val o = JSONObject()
        val now = SystemClock.elapsedRealtime()

        // CPU: Sofia's own share, and the cores' current clock as a share of their top speed
        val cpuMs = Process.getElapsedCpuTime()
        val wall = (now - lastWallMs).coerceAtLeast(1)
        o.put("appCpu", ((cpuMs - lastCpuMs) * 100.0 / wall / cores).coerceIn(0.0, 100.0).roundToInt())
        lastCpuMs = cpuMs; lastWallMs = now
        val freqs = (0 until cores).map { readLong("/sys/devices/system/cpu/cpu$it/cpufreq/scaling_cur_freq") ?: 0L }
        if (freqs.any { it > 0 } && maxFreqs.any { it > 0 }) {
            o.put("clock", (freqs.sum() * 100.0 / maxFreqs.sum()).coerceIn(0.0, 100.0).roundToInt())
            o.put("ghz", "%.1f".format(freqs.max() / 1e6))
        }
        o.put("cores", cores)

        // memory
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        o.put("ramTotalMb", mi.totalMem / 1_048_576).put("ramFreeMb", mi.availMem / 1_048_576).put("ramLow", mi.lowMemory)
        if (now - pssAt > 30_000) { pssMb = (Debug.getPss() / 1024).toInt(); pssAt = now }   // slow-ish, so every 30 s
        o.put("appMb", pssMb)

        // battery and heat
        val b = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        o.put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
        if (b != null) {
            val plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            o.put("plugged", when (plugged) { BatteryManager.BATTERY_PLUGGED_AC -> "mains"; BatteryManager.BATTERY_PLUGGED_USB -> "USB"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"; 0 -> ""; else -> "dock" })
            o.put("charging", b.getIntExtra(BatteryManager.EXTRA_STATUS, 0).let { it == BatteryManager.BATTERY_STATUS_CHARGING || it == BatteryManager.BATTERY_STATUS_FULL })
            o.put("full", b.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_FULL)
            o.put("battTemp", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
            o.put("health", when (b.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) { BatteryManager.BATTERY_HEALTH_GOOD -> "good"
                BatteryManager.BATTERY_HEALTH_OVERHEAT -> "overheating"; BatteryManager.BATTERY_HEALTH_DEAD -> "worn out"
                BatteryManager.BATTERY_HEALTH_COLD -> "cold"; BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "over voltage"; else -> "unknown" })
            val volts = b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) / 1000.0
            var cur = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW).toDouble()
            if (cur != Int.MIN_VALUE.toDouble() && cur != 0.0) {
                if (abs(cur) > 20_000) cur /= 1000.0                              // microamps on most phones, milliamps on some
                o.put("currentMa", cur.roundToInt()).put("watts", "%.1f".format(abs(cur) / 1000.0 * volts))
            }
        }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (Build.VERSION.SDK_INT >= 29) o.put("thermal", when (pm.currentThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> "cool"; PowerManager.THERMAL_STATUS_LIGHT -> "warm"; PowerManager.THERMAL_STATUS_MODERATE -> "hot"
            PowerManager.THERMAL_STATUS_SEVERE -> "very hot"; else -> "critical" })
        if (Build.VERSION.SDK_INT >= 30) pm.getThermalHeadroom(0).takeIf { !it.isNaN() && it > 0 }?.let { o.put("headroom", (it * 100).roundToInt()) }
        o.put("saver", pm.isPowerSaveMode)

        // storage
        StatFs(Environment.getDataDirectory().path).let { s -> o.put("diskTotalGb", s.totalBytes / 1e9).put("diskFreeGb", s.availableBytes / 1e9) }
        o.put("modelGb", File(ctx.getExternalFilesDir("models"), "").listFiles()?.sumOf { it.length() }?.div(1e9) ?: 0.0)

        // network
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        o.put("net", when {
            caps == null -> "offline"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "other" })
        if (caps != null) {
            o.put("internet", caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            if (Build.VERSION.SDK_INT >= 29) caps.signalStrength.takeIf { it != NetworkCapabilities.SIGNAL_STRENGTH_UNSPECIFIED && it < 0 }?.let { o.put("rssi", it) }
            if (Build.VERSION.SDK_INT >= 31) (caps.transportInfo as? WifiInfo)?.let { w ->
                if (w.linkSpeed > 0) o.put("linkMbps", w.linkSpeed)
                o.put("band", when { w.frequency >= 5925 -> "6 GHz"; w.frequency >= 4900 -> "5 GHz"; w.frequency > 0 -> "2.4 GHz"; else -> "" })
            }
        }
        if (now - pingAt > 30_000 && !pinging && caps != null) { pingAt = now; ping() }
        o.put("pingMs", if (caps == null) -1 else pingMs).put("pingOk", caps != null && pingOk)

        // camera analysis rate
        if (lastFramesAt > 0) o.put("camFps", "%.1f".format((cameraFrames - lastFrames) * 1000.0 / (now - lastFramesAt).coerceAtLeast(1)))
        lastFrames = cameraFrames; lastFramesAt = now

        // uptime and system
        o.put("appUpMin", (now - startedMs) / 60_000).put("tabUpMin", now / 60_000)
        o.put("android", Build.VERSION.RELEASE).put("model", Build.MODEL)
        return o
    }

    /** Round trip to Google's tiny "connection check" page (no data about you is sent). */
    private fun ping() {
        pinging = true
        thread(name = "tab-ping", isDaemon = true) {
            try {
                val t0 = SystemClock.elapsedRealtime()
                val c = URL("https://connectivitycheck.gstatic.com/generate_204").openConnection() as HttpURLConnection
                c.connectTimeout = 4000; c.readTimeout = 4000; c.useCaches = false
                val code = c.responseCode; c.disconnect()
                pingMs = (SystemClock.elapsedRealtime() - t0).toInt(); pingOk = code in 200..399
            } catch (e: Exception) { pingOk = false; pingMs = -1 }
            pinging = false
        }
    }

    private fun readLong(path: String): Long? = runCatching { File(path).readText().trim().toLong() }.getOrNull()
}
