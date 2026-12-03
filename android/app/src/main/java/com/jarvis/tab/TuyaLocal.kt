package com.jarvis.tab

import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Talks to Tuya / Smart Life devices directly on the home Wi-Fi (protocol 3.4 and 3.5), the way the Smart Life
 * app does at home. The cloud only knows what devices tell it, and some changes never reach it (local automations,
 * a stuck cloud link, a wall switch cutting the power); asking the device itself always gives the real state.
 *
 *  - discovery: 3.4 devices announce themselves on UDP 6667, 3.5 devices answer a broadcast request on UDP 7000
 *  - one live TCP connection per device (port 6668): session key negotiated with the device's local key, then
 *    status queries, heartbeats, and pushed state changes as they happen
 *  - [set] switches through that connection and returns only when the device itself confirmed
 *
 * Checked byte for byte against the real devices with tools/tuya_local_reference.py.
 */
class TuyaLocal(private val onChange: (String) -> Unit) {

    /** What the app knows about a device: its id, local key and name. */
    data class Info(val id: String, val key: String, val name: String)

    /** The device's own view: data points by number, when it last answered, whether it can be reached. */
    class State(@Volatile var dps: Map<String, Any?> = emptyMap(), @Volatile var at: Long = 0, @Volatile var connected: Boolean = false)

    private val infos = ConcurrentHashMap<String, Info>()
    private val found = ConcurrentHashMap<String, Pair<String, Double>>()      // id -> (ip, protocol version)
    private val seenAt = ConcurrentHashMap<String, Long>()                     // id -> last discovery answer
    private val links = ConcurrentHashMap<String, Link>()
    val states = ConcurrentHashMap<String, State>()
    @Volatile private var running = false
    private val sockets = ArrayList<DatagramSocket>()

    // ---------------------------------------------------------------- public

    /** The devices to look after (call again when the list or a key changes). */
    fun setDevices(list: List<Info>) {
        val ids = list.map { it.id }.toSet()
        list.forEach { i ->
            val old = infos.put(i.id, i)
            if (old != null && old.key != i.key) links.remove(i.id)?.close()   // key changed: reconnect with the new one
        }
        infos.keys.filter { it !in ids }.forEach { infos.remove(it); links.remove(it)?.close() }
        states.keys.filter { it !in ids }.forEach { states.remove(it) }
    }

    fun start() {
        if (running) return
        running = true
        thread("tuya-discovery") { discoveryLoop() }
        thread("tuya-links") { linkLoop() }
    }

    fun stop() {
        running = false
        synchronized(sockets) { sockets.forEach { runCatching { it.close() } }; sockets.clear() }
        links.values.forEach { it.close() }; links.clear()
    }

    /** IP and protocol version of a device seen on the Wi-Fi, or null. */
    fun address(id: String): Pair<String, Double>? = found[id]

    /** Seen on the Wi-Fi within the last [ms] milliseconds. */
    fun recentlySeen(id: String, ms: Long) = (seenAt[id] ?: 0L) > System.currentTimeMillis() - ms

    fun connected(id: String) = links[id]?.ready == true

    private val startedAt = System.currentTimeMillis()
    /**
     * Discovery has run long enough, and found other devices, that a device which never answered is really absent
     * (no power), not just slow or on another network.
     */
    fun absentFor(id: String, ms: Long): Boolean {
        val now = System.currentTimeMillis()
        // only while discovery works (another device answered lately): with the Tab's own Wi-Fi down every device goes
        // quiet, and that is not a power cut
        val discoveryWorks = seenAt.any { (k, t) -> k != id && now - t < ms }
        val last = seenAt[id]
        if (last != null) return now - last > ms && !connected(id) && discoveryWorks
        return now - startedAt > 90_000 && found.size >= 2 && infos.containsKey(id) && discoveryWorks
    }

    /** Sets data points through the live connection. True only when the device itself confirmed. Blocking (<= 3 s). */
    fun set(id: String, dps: Map<String, Any?>): Boolean = links[id]?.takeIf { it.ready }?.set(dps) ?: false

    /** Sets data points without waiting for confirmation (many times a second is fine). False if there is no live link. */
    fun fire(id: String, dps: Map<String, Any?>): Boolean = links[id]?.takeIf { it.ready }?.fire(dps) ?: false

    // ---------------------------------------------------------------- discovery

    private fun wifiAddress(): InterfaceAddressInfo? {
        for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
            if (!ni.isUp || ni.isLoopback) continue
            if (!ni.name.startsWith("wlan") && !ni.name.startsWith("eth")) continue
            for (ia in ni.interfaceAddresses) {
                val a = ia.address
                if (a is Inet4Address && a.isSiteLocalAddress) return InterfaceAddressInfo(a, ia.broadcast)
            }
        }
        return null
    }

    private class InterfaceAddressInfo(val ip: InetAddress, val broadcast: InetAddress?)

    private fun discoveryLoop() {
        val listeners = listOf(6666, 6667, 7000).mapNotNull { port ->
            runCatching { DatagramSocket(null).apply { reuseAddress = true; broadcast = true; soTimeout = 1000; bind(InetSocketAddress(port)) } }
                .onFailure { Log.w(TAG, "udp $port: ${it.message}") }.getOrNull()
        }
        synchronized(sockets) { sockets += listeners }
        for (s in listeners) thread("tuya-udp-${s.localPort}") {
            val buf = ByteArray(4096)
            while (running) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (e: Exception) { if (!running) break else continue }
                runCatching { parseAnnouncement(buf.copyOf(p.length), p.address.hostAddress ?: "") }
            }
        }
        // 3.5 devices only answer when asked: broadcast the app's request every 15 s
        var sender: DatagramSocket? = null
        while (running) {
            try {
                val w = wifiAddress()
                if (w != null) {
                    if (sender == null) sender = DatagramSocket(InetSocketAddress(w.ip, 0)).apply { broadcast = true }.also { synchronized(sockets) { sockets += it } }
                    val req = Frame.pack(3.5, UDP_KEY, 0, CMD_REQ_DEVINFO, JSONObject().put("from", "app").put("ip", w.ip.hostAddress).toString().toByteArray())
                    val to = w.broadcast ?: InetAddress.getByName("255.255.255.255")
                    sender!!.send(DatagramPacket(req, req.size, to, 7000))
                }
            } catch (e: Exception) { Log.w(TAG, "discovery: ${e.message}"); runCatching { sender?.close() }; sender = null }
            Thread.sleep(15_000)
        }
    }

    private fun parseAnnouncement(data: ByteArray, ip: String) {
        val text = when (ByteBuffer.wrap(data).int) {
            PREFIX_6699 -> Frame.unpack(3.5, UDP_KEY, data)?.payload
            PREFIX_55AA -> {
                val body = data.copyOfRange(20, data.size - 8)
                if (body.isNotEmpty() && body[0] == '{'.code.toByte()) body else Crypto.unpad(Crypto.ecb(UDP_KEY, body, false))
            }
            else -> null
        } ?: return
        val j = JSONObject(String(text, Charsets.UTF_8).trimEnd('\u0000'))
        val id = j.optString("gwId").ifEmpty { return }
        val version = j.optString("version", "3.3").toDoubleOrNull() ?: 3.3
        val ipFromMsg = j.optString("ip").ifEmpty { ip }
        val old = found.put(id, ipFromMsg to version)
        val now = System.currentTimeMillis()
        val quietFor = now - (seenAt.put(id, now) ?: 0L)
        if (old?.first != ipFromMsg) links.remove(id)?.close()                  // moved to a new address: reconnect
        // A battery sensor (motion, temperature) sleeps off the Wi-Fi and wakes for a few seconds when something happens:
        // its announcement is the moment to connect, so skip any back-off and connect straight away.
        if (quietFor > 8_000 && version >= 3.4 && links[id]?.ready != true) {
            val info = infos[id] ?: return
            if (quietFor in 60_001..86_400_000) Log.i(TAG, "${info.name}: woke on the Wi-Fi at $ipFromMsg (quiet ${quietFor / 1000} s), connecting")
            synchronized(links) { val l = links[id]; if (l == null || l.dead) links[id] = Link(info, ipFromMsg, version, 0).also { it.start() } }
        }
    }

    // ---------------------------------------------------------------- connections

    private fun linkLoop() {
        while (running) {
            for (info in infos.values) {
                val addr = found[info.id] ?: continue
                if (addr.second < 3.4) continue                                     // 3.1 / 3.3 not supported (none in this home)
                val l = links[info.id]
                if (l == null || l.dead) {
                    if (l != null && System.currentTimeMillis() - l.closedAt < l.backoff) continue
                    synchronized(links) { if (links[info.id] === l) links[info.id] = Link(info, addr.first, addr.second, l?.backoff ?: 0).also { it.start() } }
                }
            }
            Thread.sleep(2000)
        }
    }

    private inner class Link(val info: Info, val ip: String, val version: Double, previousBackoff: Long) {
        @Volatile var ready = false
        @Volatile var dead = false
        @Volatile var closedAt = 0L
        var backoff = if (previousBackoff == 0L) 3000L else minOf(previousBackoff * 2, 60_000L)
        private var sock: Socket? = null
        private var out: OutputStream? = null
        private var sessionKey = info.key.toByteArray()
        private var seq = 1
        // data points still to be confirmed by the device (it may confirm them in separate messages)
        @Volatile private var waiting: Pair<MutableSet<String>, CountDownLatch>? = null

        fun start() = thread("tuya-${info.name}") { run() }

        fun close() { dead = true; ready = false; closedAt = System.currentTimeMillis(); runCatching { sock?.close() } }

        private fun send(cmd: Int, payload: ByteArray, key: ByteArray = sessionKey) = synchronized(this) {
            out!!.write(Frame.pack(version, key, seq++, cmd, payload)); out!!.flush()
        }

        private fun run() {
            val state = states.getOrPut(info.id) { State() }
            try {
                val s = Socket(); s.connect(InetSocketAddress(ip, 6668), 4000); s.soTimeout = 5000
                sock = s; out = s.getOutputStream()
                val input = s.getInputStream()
                val reader = FrameReader(input)
                negotiate(reader)
                ready = true; backoff = 0
                state.connected = true
                send(CMD_QUERY_NEW, "{}".toByteArray())
                s.soTimeout = 4000
                var lastBeat = System.currentTimeMillis()
                var lastHeard = System.currentTimeMillis()
                while (!dead && running) {
                    val f = try { reader.next(sessionKey) } catch (e: java.net.SocketTimeoutException) { null }
                    if (f != null) { lastHeard = System.currentTimeMillis(); handle(f, state) }
                    if (System.currentTimeMillis() - lastBeat > 8000) { send(CMD_HEARTBEAT, "{}".toByteArray()); lastBeat = System.currentTimeMillis() }
                    // a device that lost its power cannot close the connection; it just goes quiet. Every heartbeat
                    // gets an answer, so 20 s of silence means it is gone.
                    if (System.currentTimeMillis() - lastHeard > 20_000) throw java.io.IOException("no answer for 20 s")
                }
            } catch (e: Exception) {
                if (running && !dead) Log.i(TAG, "${info.name}: ${e.javaClass.simpleName} ${e.message}")
            } finally {
                ready = false; state.connected = false
                if (!dead) { dead = true; closedAt = System.currentTimeMillis(); if (backoff == 0L) backoff = 3000 }
                runCatching { sock?.close() }
                onChange(info.id)
            }
        }

        private fun negotiate(reader: FrameReader) {
            val real = info.key.toByteArray()
            val localNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }.map { (it.toInt() and 0x3f) + 0x30 }.map { it.toByte() }.toByteArray()
            send(CMD_NEG_START, localNonce, real)
            var resp: Frame? = null
            val until = System.currentTimeMillis() + 5000
            while (resp == null && System.currentTimeMillis() < until) resp = reader.next(real)?.takeIf { it.cmd == CMD_NEG_RESP }
            val p = resp?.payload ?: throw IllegalStateException("no session reply")
            if (p.size < 48) throw IllegalStateException("short session reply")
            val remoteNonce = p.copyOfRange(p.size - 48, p.size - 32)
            val mac = p.copyOfRange(p.size - 32, p.size)
            if (!mac.contentEquals(Crypto.hmac(real, localNonce))) throw SecurityException("local key rejected (wrong key?)")
            send(CMD_NEG_FINISH, Crypto.hmac(real, remoteNonce), real)
            val x = ByteArray(16) { (localNonce[it].toInt() xor remoteNonce[it].toInt()).toByte() }
            sessionKey = if (version >= 3.5) Crypto.gcmEncrypt(real, localNonce.copyOf(12), x, null).copyOf(16)
                         else Crypto.ecb(real, x, true)
        }

        private fun handle(f: Frame, state: State) {
            val body = stripVersionHeader(f.payload)
            if (body.isEmpty() || body[0] != '{'.code.toByte()) return
            val j = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return
            val dps = j.optJSONObject("dps") ?: j.optJSONObject("data")?.optJSONObject("dps") ?: return
            val merged = HashMap(state.dps)
            dps.keys().forEach { merged[it] = dps.opt(it) }
            if (state.at > 0) dps.keys().asSequence().filter { state.dps[it] != dps.opt(it) && it != "27" && it != "28" }.toList()
                .takeIf { it.isNotEmpty() }?.let { ch -> Log.i(TAG, "${info.name} changed: " + ch.joinToString { k -> "$k=${dps.opt(k)}" }) }
            state.dps = merged; state.at = System.currentTimeMillis()
            waiting?.let { (left, latch) -> synchronized(left) { dps.keys().forEach { left.remove(it) }; if (left.isEmpty()) latch.countDown() } }
            onChange(info.id)
        }

        fun set(dps: Map<String, Any?>): Boolean {
            val latch = CountDownLatch(1)
            waiting = dps.keys.toMutableSet() to latch
            return try {
                val payload = JSONObject().put("protocol", 5).put("t", System.currentTimeMillis() / 1000)
                    .put("data", JSONObject().put("dps", JSONObject(dps))).toString().toByteArray()
                send(CMD_CONTROL_NEW, String.format(java.util.Locale.ROOT, "%.1f", version).toByteArray() + ByteArray(12) + payload)
                latch.await(3, TimeUnit.SECONDS) && dps.all { (k, v) -> states[info.id]?.dps?.get(k) == v }
            } catch (e: Exception) { Log.i(TAG, "${info.name} set: ${e.message}"); false }
            finally { waiting = null }
        }

        /** Sends without waiting for the device to confirm: for a stream of quick changes (music colours). */
        fun fire(dps: Map<String, Any?>): Boolean = try {
            val payload = JSONObject().put("protocol", 5).put("t", System.currentTimeMillis() / 1000)
                .put("data", JSONObject().put("dps", JSONObject(dps))).toString().toByteArray()
            send(CMD_CONTROL_NEW, String.format(java.util.Locale.ROOT, "%.1f", version).toByteArray() + ByteArray(12) + payload); true
        } catch (e: Exception) { false }
    }

    private fun stripVersionHeader(p: ByteArray) =
        if (p.size >= 15 && p[0] == '3'.code.toByte() && p[1] == '.'.code.toByte()) p.copyOfRange(15, p.size) else p

    // ---------------------------------------------------------------- framing + crypto

    class Frame(val cmd: Int, val payload: ByteArray) {
        companion object {
            fun pack(version: Double, key: ByteArray, seq: Int, cmd: Int, payload: ByteArray): ByteArray {
                if (version >= 3.5) {
                    val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                    val header = ByteBuffer.allocate(18).putInt(PREFIX_6699).putShort(0).putInt(seq).putInt(cmd).putInt(payload.size + 28).array()
                    val ct = Crypto.gcmEncrypt(key, iv, payload, header.copyOfRange(4, 18))
                    return header + iv + ct + ByteBuffer.allocate(4).putInt(SUFFIX_6699).array()
                }
                val enc = Crypto.ecb(key, Crypto.pad(payload), true)
                val header = ByteBuffer.allocate(16).putInt(PREFIX_55AA).putInt(seq).putInt(cmd).putInt(enc.size + 36).array()
                val mac = Crypto.hmac(key, header + enc)
                return header + enc + mac + ByteBuffer.allocate(4).putInt(SUFFIX_55AA).array()
            }

            /** One complete frame from [data] (which must hold exactly one), or null. */
            fun unpack(version: Double, key: ByteArray, data: ByteArray): Frame? {
                val bb = ByteBuffer.wrap(data)
                return when (bb.int) {
                    PREFIX_6699 -> {
                        bb.short; bb.int; val cmd = bb.int; val len = bb.int
                        val iv = data.copyOfRange(18, 30); val body = data.copyOfRange(30, 18 + len)
                        var plain = Crypto.gcmDecrypt(key, iv, body, data.copyOfRange(4, 18))
                        if (plain.size >= 4 && plain[0].toInt() == 0 && plain[1].toInt() == 0 && plain[2].toInt() == 0 &&
                            (plain.size == 4 || plain[4] == '{'.code.toByte() || plain[4] == '3'.code.toByte() || cmd == CMD_NEG_RESP))
                            plain = plain.copyOfRange(4, plain.size)
                        Frame(cmd, plain)
                    }
                    PREFIX_55AA -> {
                        bb.int; val cmd = bb.int; val len = bb.int
                        var body = data.copyOfRange(16, 16 + len - 36)
                        if (body.size % 16 == 4) body = body.copyOfRange(4, body.size)
                        Frame(cmd, if (body.isEmpty()) body else Crypto.unpad(Crypto.ecb(key, body, false)))
                    }
                    else -> null
                }
            }
        }
    }

    /** Reads whole frames off a TCP stream. */
    private inner class FrameReader(private val input: InputStream) {
        private val buf = ByteArrayOutputStream()
        fun next(key: ByteArray): Frame? {
            while (true) {
                val data = buf.toByteArray()
                val total = frameLength(data)
                if (total in 1..data.size) {
                    val frame = data.copyOfRange(0, total)
                    buf.reset(); buf.write(data, total, data.size - total)
                    return runCatching { Frame.unpack(if (ByteBuffer.wrap(frame).int == PREFIX_6699) 3.5 else 3.4, key, frame) }
                        .onFailure { Log.i(TAG, "frame: ${it.message}") }.getOrNull() ?: continue
                }
                val chunk = ByteArray(4096)
                val n = input.read(chunk)
                if (n < 0) throw java.io.EOFException("device closed the connection")
                buf.write(chunk, 0, n)
            }
        }

        private fun frameLength(d: ByteArray): Int {
            if (d.size < 18) return -1
            val bb = ByteBuffer.wrap(d)
            return when (bb.int) {
                PREFIX_6699 -> { bb.short; bb.int; bb.int; 18 + bb.int + 4 }
                PREFIX_55AA -> { bb.int; bb.int; 16 + bb.int }
                else -> { buf.reset(); -1 }                                           // out of step: drop and resync
            }
        }
    }

    object Crypto {
        fun ecb(key: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray =
            Cipher.getInstance("AES/ECB/NoPadding").apply { init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES")) }.doFinal(data)
        fun gcmEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray?): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)); if (aad != null) updateAAD(aad)
            }.doFinal(data)
        fun gcmDecrypt(key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray?): ByteArray =
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)); if (aad != null) updateAAD(aad)
            }.doFinal(data)
        fun hmac(key: ByteArray, data: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)
        fun pad(b: ByteArray): ByteArray { val n = 16 - b.size % 16; return b + ByteArray(n) { n.toByte() } }
        fun unpad(b: ByteArray): ByteArray { val n = b.lastOrNull()?.toInt() ?: 0; return if (n in 1..16 && n <= b.size) b.copyOf(b.size - n) else b }
    }

    companion object {
        private const val TAG = "TuyaLocal"
        val UDP_KEY: ByteArray = MessageDigest.getInstance("MD5").digest("yGAdlopoPVldABfn".toByteArray())
        const val PREFIX_55AA = 0x000055AA; const val SUFFIX_55AA = 0x0000AA55
        const val PREFIX_6699 = 0x00006699; const val SUFFIX_6699 = 0x00009966
        const val CMD_NEG_START = 3; const val CMD_NEG_RESP = 4; const val CMD_NEG_FINISH = 5
        const val CMD_STATUS = 8; const val CMD_HEARTBEAT = 9; const val CMD_CONTROL_NEW = 13; const val CMD_QUERY_NEW = 16
        const val CMD_REQ_DEVINFO = 0x25

        private fun thread(name: String, body: () -> Unit) = Thread(body, name).apply { isDaemon = true; start() }
    }
}
