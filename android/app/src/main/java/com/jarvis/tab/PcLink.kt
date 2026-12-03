package com.jarvis.tab

import android.util.Log
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The PC link (Settings > Camera & presence): a tiny web service on the home Wi-Fi that Sofia PC Link, on the owner's
 * PC, asks every few seconds whether the owner is in the room; the PC locks itself when they have left and wakes its
 * screen when they are back (Windows Hello then signs them in). Sofia never sees the PC's password.
 *
 * Both sides know the link code. The PC proves it on every request (an HMAC over the time and its own random nonce, so
 * an old request can't be replayed), and Sofia signs every answer over that nonce, so nothing else on the network can
 * learn who is home or pretend to be Sofia and lock the PC. Runs only while the PC link is on.
 */
class PcLink(private val now: () -> State, private val code: () -> String) {
    /** What the PC is told: the owner is in the room, asleep (after "good night"), and since when (ms). */
    class State(val present: Boolean, val asleep: Boolean, val since: Long)

    /** When a PC last asked (with the right code), and from where: for Settings. */
    @Volatile var lastPcAt = 0L; private set
    @Volatile var lastPcFrom = ""; private set

    /** A lock or wake for the PC (a routine step, or the owner asking), handed over with every answer for 30 s. */
    private class Command(val action: String, val id: Long, val until: Long)
    @Volatile private var command: Command? = null

    /**
     * Asks the PC to "lock" or "wake" (it does it once, however many answers carry it). True when a PC asked in the
     * last 10 s, so it will get it at once; otherwise it gets it only if it asks within 30 s (it may be asleep or off).
     */
    fun send(action: String): Boolean {
        val now = System.currentTimeMillis()
        command = Command(action, now, now + 30_000)
        return running && now - lastPcAt < 10_000
    }

    private var server: ServerSocket? = null
    private val seen = LinkedHashSet<String>()                 // nonces already answered (no replays)

    val running get() = server != null

    @Synchronized fun start() {
        if (server != null) return
        val s = runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT), 8) } }
            .onFailure { Log.w(TAG, "PC link: can't listen on port $PORT: ${it.message}") }.getOrNull() ?: return
        server = s
        Thread({ serve(s) }, "pc-link").apply { isDaemon = true; start() }
        Log.i(TAG, "PC link on, port $PORT")
    }

    @Synchronized fun stop() {
        val s = server ?: return
        server = null
        runCatching { s.close() }
        Log.i(TAG, "PC link off")
    }

    private fun serve(s: ServerSocket) {
        while (!s.isClosed) {
            val c = try { s.accept() } catch (e: Exception) { break }
            try { c.soTimeout = 3000; answer(c) } catch (_: Exception) {} finally { runCatching { c.close() } }
        }
    }

    /** One request: "GET /sofia/pc?t=<ms>&n=<nonce hex>&a=<hmac hex> HTTP/1.1". Anything else gets a bare error. */
    private fun answer(c: Socket) {
        val line = c.getInputStream().bufferedReader().readLine().orEmpty()
        val m = REQUEST.find(line)
        val out = c.getOutputStream()
        fun reply(status: String, body: String = "") {
            val b = body.toByteArray(Charsets.UTF_8)
            out.write(("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
            out.write(b); out.flush()
        }
        if (m == null) { reply("404 Not Found"); return }
        val (t, n, a) = m.destructured
        val key = code().toByteArray(Charsets.UTF_8)
        // the PC knows the code, and the request is fresh (its clock and ours are both set from the internet)
        val ok = MessageDigest.isEqual(hex(hmac(key, "pc|$t|$n")).toByteArray(), a.toByteArray()) &&
            Math.abs(System.currentTimeMillis() - (t.toLongOrNull() ?: 0L)) < 120_000 && synchronized(seen) {
                seen.add(n).also { while (seen.size > 500) seen.remove(seen.first()) } }
        if (!ok) { reply("403 Forbidden"); return }
        val st = now()
        lastPcAt = System.currentTimeMillis(); lastPcFrom = c.inetAddress?.hostAddress.orEmpty()
        // a lock or wake waiting for the PC: signed with the rest, so only Sofia can ask for one
        val cmd = command?.takeIf { lastPcAt < it.until }
        val action = cmd?.action.orEmpty(); val cid = cmd?.id ?: 0L
        val sig = hex(hmac(key, "sofia|$n|${st.present}|${st.asleep}|${st.since}|$action|$cid"))
        reply("200 OK", JSONObject().put("v", 2).put("present", st.present).put("asleep", st.asleep).put("since", st.since)
            .put("cmd", action).put("cid", cid).put("sig", sig).toString())
    }

    companion object {
        private const val TAG = "Jarvis"
        /** The port Sofia PC Link asks on. */
        const val PORT = 47321
        private val REQUEST = Regex("^GET /sofia/pc\\?t=(\\d{10,15})&n=([0-9a-f]{32,64})&a=([0-9a-f]{64}) HTTP/1\\.[01]$")
        private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"     // no 0/O or 1/I to mix up

        /** A new link code: 16 letters and digits (about 80 bits), shown as XXXX-XXXX-XXXX-XXXX. */
        fun newCode(): String { val r = SecureRandom(); return (1..16).map { LETTERS[r.nextInt(LETTERS.length)] }.joinToString("") }

        fun show(code: String) = code.chunked(4).joinToString("-")

        /** This Tab's address on the home Wi-Fi (what the PC program connects to), or "" if it has none. */
        fun myAddress(): String = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
                .flatMap { it.inetAddresses.toList() }.firstOrNull { it is java.net.Inet4Address && it.isSiteLocalAddress }?.hostAddress
        }.getOrNull().orEmpty()

        private fun hmac(key: ByteArray, text: String): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(text.toByteArray(Charsets.UTF_8))

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }
}
