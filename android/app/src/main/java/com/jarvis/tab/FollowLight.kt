package com.jarvis.tab

import android.util.Log
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * "Follow me" on an RGBIC strip: a glow sits where the person is, left to right, as the camera sees them.
 * [where] gives (position across the camera frame 0 = left .. 1 = right as seen on the screen, i.e. the person's own left
 * and right; face width 0..1 of the frame), or null when nobody is in view.
 * Smooth, not section by section: the whole strip is drawn in one message ("combination", 16 colour blocks) about 6
 * times a second, the glow has a bright core and soft fading edges, and its position glides towards the person instead
 * of jumping, so moving one block brightens the next while the last fades.
 * How close the person is (the face's size) sets:
 *  - the size: far away a small glow, right in front about 60 % of the strip, times [scale] (the panel's Area - / +)
 *  - the brightness: far away full, coming closer dimmer, right in front low but still clearly on (15 %)
 * Nobody in view for 4 s: the glow fades out. [hue], [sat] and [scale] can change while it runs.
 */
class FollowLight(private val fire: (id: String, dps: Map<String, Any?>) -> Boolean, private val isOn: (id: String) -> Boolean,
                  private val where: () -> Pair<Float, Float>?) {

    @Volatile private var thread: Thread? = null
    @Volatile var runningOn: String? = null; private set
    @Volatile var hue = 40
    @Volatile var sat = 1000                                         // 0 = white
    @Volatile var scale = 1.0f
    /** The strip runs the other way round from the camera's view (can change while it runs). */
    @Volatile var flip = false

    /** [flip] when the strip runs the other way round from the camera's view; [fixedWidth] > 0 = always that many sections. */
    fun start(id: String, modeDp: String?, paintDp: String, count: Int, fixedWidth: Int, hue: Int, sat: Int, scale: Float, flip: Boolean) {
        stop()
        this.hue = hue; this.sat = sat; this.scale = scale; this.flip = flip
        runningOn = id
        thread = Thread({
            val slots = 16
            fun send(raw: ByteArray) = fire(id, mapOf(paintDp to android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP)))
            try {
                modeDp?.let { fire(id, mapOf(it to "colour")) }
                Thread.sleep(150)
                var pos = -1f                                               // glow centre, 0..1 along the strip (smoothed)
                var size = -1f                                              // glow width in strip fractions (smoothed)
                var near = -1f                                              // 0 far .. 1 right in front (smoothed)
                var fade = 0f                                               // 0 dark .. 1 fully on
                var lastSeen = 0L
                var sent: IntArray? = null; var sentHue = -1; var sentSat = -1
                while (!Thread.currentThread().isInterrupted) {
                    // switched off (panel, voice, Smart Life): stop, or the next frame would switch it back on
                    if (!isOn(id)) { Log.i("FollowLight", "strip switched off: stopped"); if (runningOn == id) runningOn = null; break }
                    val now = System.currentTimeMillis()
                    val seen = where()
                    if (seen != null) {
                        lastSeen = now
                        val (p, face) = seen
                        val x = (if (this@FollowLight.flip) 1f - p else p).coerceIn(0f, 1f)
                        // face 6 % of the frame wide (across the room) .. 35 % (right in front)
                        val closeness = ((face - 0.06f) / 0.29f).coerceIn(0f, 1f)
                        near = if (near < 0) closeness else near + (closeness - near) * 0.35f
                        val span = if (fixedWidth > 0) fixedWidth.toFloat() / count
                                   else ((1.5f + near * (count * 0.6f - 1.5f)) * scale / count).coerceIn(0.05f, 1f)
                        size = if (size < 0) span else size + (span - size) * 0.35f
                        // glide: a third of the way each step, faster for a big jump (walked across quickly)
                        pos = if (pos < 0) x else pos + (x - pos) * (if (abs(x - pos) > 0.3f) 0.6f else 0.35f)
                        fade = (fade + 0.35f).coerceAtMost(1f)
                    } else if (now - lastSeen > 4_000) fade = (fade - 0.25f).coerceAtLeast(0f)
                    // the glow: full in the core, a soft edge of about two blocks fading to dark
                    val vMax = (1000 - near.coerceAtLeast(0f) * 850) * fade
                    val values = IntArray(slots) { i ->
                        if (pos < 0 || fade <= 0f) 0 else {
                            val d = abs((i + 0.5f) / slots - pos)
                            val core = size / 2; val edge = 2f / slots
                            val k = when { d <= core -> 1f; d >= core + edge -> 0f; else -> 1f - (d - core) / edge }
                            (vMax * k * k).roundToInt()
                        }
                    }
                    val h = hue; val sa = sat
                    // send only when something visibly changed
                    val prev = sent
                    if (prev == null || h != sentHue || sa != sentSat || values.indices.any { abs(values[it] - prev[it]) >= 40 }) {
                        // dark = the glow's own colour at zero, not dim white
                        send(StripPaint.combo(count, values.map { v -> Triple(h, sa, if (v < 15) 0 else v) }))
                        sent = values; sentHue = h; sentSat = sa
                    }
                    Thread.sleep(160)
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) { Log.w("FollowLight", "stopped: ${e.message}") }
        }, "follow-light").apply { isDaemon = true; start() }
        Log.i("FollowLight", "following (smooth): $count sections, ${if (fixedWidth > 0) "width $fixedWidth" else "size by distance x$scale"}, hue $hue, flip $flip")
    }

    fun stop() { thread?.interrupt(); thread = null; runningOn = null }
}
