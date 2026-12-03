package com.jarvis.tab

import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Tuya's message service ("Pulsar" over a websocket): the cloud tells us the moment a device reports, instead of us
 * asking every few seconds. Needed for battery sensors (the Wi-Fi motion sensor), which only ever talk to the cloud.
 * Protocol as in Tuya's own client (tuya-connector-python, openpulsar.py): header login with the project's Access ID
 * and md5(id + md5(secret))[8..24], one message per frame, each acknowledged by its messageId; the data is AES with
 * secret[8..24] as the key, GCM (12-byte nonce first, 16-byte tag last) when the message says em=aes_gcm, else ECB.
 * The Message Service must be switched on for the project in the Tuya IoT console.
 */
class TuyaPush(private val accessId: String, private val secret: String, region: String,
               private val onReport: (devId: String) -> Unit) {

    /** code -> (value, when it arrived), per device id. */
    val values = ConcurrentHashMap<String, ConcurrentHashMap<String, Pair<Any?, Long>>>()
    private val open = ConcurrentHashMap<String, Boolean>()          // topic -> connected
    val connected get() = open.values.any { it }
    @Volatile var lastMessageAt = 0L; private set
    @Volatile var lastError = ""; private set

    private val endpoint = when (region) {
        "us", "eus" -> "wss://mqe.tuyaus.com:8285/"
        "in" -> "wss://mqe.tuyain.com:8285/"
        "cn" -> "wss://mqe.tuyacn.com:8285/"
        else -> "wss://mqe.tuyaeu.com:8285/"            // Central / Western Europe
    }
    private val client = OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
    private val sockets = ConcurrentHashMap<String, WebSocket>()
    @Volatile private var running = false
    private val backoff = ConcurrentHashMap<String, Long>()
    // a project's messages go to "event" once it is live and to "event-test" while Tuya counts it as in development
    private val topics = listOf("event", "event-test")
    private val retry = android.os.Handler(android.os.Looper.getMainLooper())

    fun start() { if (running) return; running = true; topics.forEach { connect(it) } }

    fun stop() { running = false; retry.removeCallbacksAndMessages(null); sockets.values.forEach { it.close(1000, "bye") }; sockets.clear(); open.clear() }

    private fun connect(topic: String) {
        if (!running) return
        val url = "${endpoint}ws/v2/consumer/persistent/$accessId/out/$topic/$accessId-sub?ackTimeoutMillis=3000&subscriptionType=Failover"
        val req = Request.Builder().url(url).header("username", accessId).header("password", md5(accessId + md5(secret)).substring(8, 24)).build()
        sockets[topic] = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                open[topic] = true; backoff[topic] = 5_000L; lastError = ""
                Log.i(TAG, "connected to Tuya push messages ($topic)")
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                m.optString("messageId").takeIf { it.isNotEmpty() }?.let { webSocket.send(JSONObject().put("messageId", it).toString()) }
                runCatching { handle(m, topic) }.onFailure { Log.w(TAG, "message: ${it.message}") }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lastError = response?.let { "HTTP ${it.code}" } ?: (t.message ?: t.javaClass.simpleName)
                Log.i(TAG, "push messages ($topic): $lastError (retry in ${(backoff[topic] ?: 5_000L) / 1000} s)")
                closed(topic)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { Log.i(TAG, "push ($topic) closed: $code $reason"); closed(topic) }
        })
    }

    private fun closed(topic: String) {
        open[topic] = false
        if (!running) return
        val wait = backoff[topic] ?: 5_000L
        retry.postDelayed({ connect(topic) }, wait)
        backoff[topic] = minOf(wait * 2, 5 * 60_000L)
    }

    private fun handle(m: JSONObject, topic: String) {
        val payload = JSONObject(String(Base64.decode(m.getString("payload"), Base64.DEFAULT), Charsets.UTF_8))
        val em = m.optJSONObject("properties")?.optString("em").orEmpty()
        val data = JSONObject(decrypt(payload.getString("data"), em))
        lastMessageAt = System.currentTimeMillis()
        if (data.has("bizCode")) Log.i(TAG, "($topic) ${data.optString("bizCode")} for ${data.optString("devId")}")
        // a status report: {"devId": .., "status": [{"code": "pir_state", "value": "pir", "t": ..}, ..]}
        // (other messages - online / offline, name changes - carry "bizCode" and are left to the regular read)
        val devId = data.optString("devId").ifEmpty { data.optJSONObject("bizData")?.optString("devId").orEmpty() }
        val status = data.optJSONArray("status") ?: return
        if (devId.isEmpty()) return
        val now = System.currentTimeMillis()
        val map = values.getOrPut(devId) { ConcurrentHashMap() }
        for (i in 0 until status.length()) {
            val s = status.optJSONObject(i) ?: continue
            val code = s.optString("code")
            if (code.isEmpty()) continue
            map[code] = s.opt("value") to now
        }
        Log.i(TAG, "($topic) report from $devId: ${(0 until status.length()).joinToString { status.optJSONObject(it)?.optString("code").orEmpty() }}")
        onReport(devId)
    }

    /** The values pushed for [id] within the last [ms] milliseconds. */
    fun recent(id: String, ms: Long): Map<String, Any?> {
        val cut = System.currentTimeMillis() - ms
        return values[id]?.filterValues { it.second >= cut }?.mapValues { it.value.first }.orEmpty()
    }

    private fun decrypt(b64: String, em: String): String {
        val raw = Base64.decode(b64, Base64.DEFAULT)
        val key = SecretKeySpec(secret.substring(8, 24).toByteArray(), "AES")
        return if (em == "aes_gcm") {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, raw, 0, 12))
            String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
        } else {
            val c = Cipher.getInstance("AES/ECB/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key)
            val out = c.doFinal(raw)
            val n = out.lastOrNull()?.toInt() ?: 0
            String(if (n in 1..16) out.copyOf(out.size - n) else out, Charsets.UTF_8).trimEnd('\u0000')
        }
    }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    companion object { private const val TAG = "TuyaPush" }
}
