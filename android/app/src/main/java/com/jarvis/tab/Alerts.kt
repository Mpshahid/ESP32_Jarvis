package com.jarvis.tab

import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/**
 * Push alerts to the user's phone through ntfy (https://ntfy.sh): the phone's ntfy app
 * subscribes to a private random topic; the tablet publishes to it. The topic name is
 * the only secret, so it is long and random. Photos go as attachments.
 */
class Alerts(private val topicProvider: () -> String, private val serverProvider: () -> String) {

    private val lastSent = HashMap<String, Long>()

    /** Sends unless the same [key] fired within [minGapMs]. Returns true when sent. */
    fun send(key: String, title: String, message: String, jpeg: ByteArray? = null,
             priority: Int = 3, tags: String = "robot", minGapMs: Long = 0): Boolean {
        val topic = topicProvider().trim()
        if (topic.isEmpty()) return false
        val now = System.currentTimeMillis()
        if (minGapMs > 0 && now - (lastSent[key] ?: 0L) < minGapMs) return false
        lastSent[key] = now
        return try {
            val server = serverProvider().trim().ifEmpty { "https://ntfy.sh" }.trimEnd('/')
            val conn = URL("$server/$topic").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000; conn.readTimeout = 15000
            conn.requestMethod = if (jpeg != null) "PUT" else "POST"
            conn.doOutput = true
            conn.setRequestProperty("Title", title)
            conn.setRequestProperty("Priority", priority.toString())
            conn.setRequestProperty("Tags", tags)
            if (jpeg != null) {
                conn.setRequestProperty("Filename", "jarvis.jpg")
                conn.setRequestProperty("Message", message)
                conn.setRequestProperty("Content-Type", "image/jpeg")
                conn.outputStream.use { it.write(jpeg) }
            } else {
                conn.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                conn.outputStream.use { it.write(message.toByteArray(Charsets.UTF_8)) }
            }
            val ok = conn.responseCode in 200..299
            if (!ok) Log.w(TAG, "ntfy ${conn.responseCode}: ${conn.errorStream?.bufferedReader()?.readText()}")
            conn.disconnect()
            ok
        } catch (e: Exception) {
            Log.w(TAG, "ntfy failed: ${e.message}")
            false
        }
    }

    companion object {
        private const val TAG = "Alerts"
        fun newTopic(): String {
            val alphabet = "abcdefghijkmnpqrstuvwxyz23456789"
            val r = java.security.SecureRandom()
            return "jarvis-" + (1..14).map { alphabet[r.nextInt(alphabet.length)] }.joinToString("")
        }
    }
}
