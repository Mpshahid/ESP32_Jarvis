package com.jarvis.tab

import android.util.Log

/**
 * A running light on an RGBIC strip, drawn by Sofia with section painting: a small lit area ([width] sections) moves one
 * section per step along a dark strip. Each step paints the new front section and clears the one left behind (two small
 * frames), so only what changes is sent. Runs until [stop] (or until another command takes the strip over).
 */
class StripRunner(private val fire: (id: String, dps: Map<String, Any?>) -> Boolean, private val isOn: (id: String) -> Boolean) {

    @Volatile private var thread: Thread? = null
    @Volatile var runningOn: String? = null; private set
    /** The colour while it runs (changeable live); -1 = rainbow. */
    @Volatile var hue = 200
    @Volatile var sat = 1000

    /**
     * [count] sections; [direction] "right_to_left" (last section to first), "left_to_right" or "bounce";
     * [speed] 1 slow .. 10 fast; [hue] 0..360, or -1 for a rainbow that shifts every lap.
     */
    fun start(id: String, modeDp: String?, paintDp: String, count: Int, width: Int, hue: Int, speed: Int, direction: String) {
        stop()
        val w = width.coerceIn(1, maxOf(1, count / 2))
        this.hue = hue; this.sat = 1000
        val stepMs = (700 - speed.coerceIn(1, 10) * 60).toLong()          // 1 -> 640 ms .. 10 -> 100 ms a step
        runningOn = id
        thread = Thread({
            fun send(raw: ByteArray) = fire(id, mapOf(paintDp to android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP)))
            try {
                modeDp?.let { fire(id, mapOf(it to "colour")) }
                Thread.sleep(150)
                send(StripPaint.clear(count, (1..count).toList()))            // a dark strip to run on
                Thread.sleep(150)
                var rainbow = 0
                var forward = direction == "left_to_right"
                var pos = if (forward) 1 else count                           // the front of the lit area
                val lit = ArrayDeque<Int>()
                while (!Thread.currentThread().isInterrupted) {
                    if (!isOn(id)) { Log.i("StripRunner", "strip switched off: stopped"); if (runningOn == id) runningOn = null; break }
                    val h = this.hue
                    send(StripPaint.sections(count, listOf(pos), if (h < 0) rainbow else h, if (h < 0) 1000 else this.sat, 1000))
                    lit.addLast(pos)
                    if (lit.size > w) { Thread.sleep(25); send(StripPaint.clear(count, listOf(lit.removeFirst()))) }
                    Thread.sleep(stepMs)
                    val next = if (forward) pos + 1 else pos - 1
                    if (next in 1..count) pos = next
                    else if (direction == "bounce") { forward = !forward; pos = if (forward) pos + 1 else pos - 1 }
                    else {                                                    // off the end: clear the tail, start again
                        while (lit.isNotEmpty()) send(StripPaint.clear(count, listOf(lit.removeFirst())))
                        rainbow = (rainbow + 50) % 360
                        pos = if (forward) 1 else count
                    }
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) { Log.w("StripRunner", "stopped: ${e.message}") }
        }, "strip-runner").apply { isDaemon = true; start() }
        Log.i("StripRunner", "running light: $count sections, width $w, ${stepMs} ms a step, $direction")
    }

    fun stop() {
        thread?.interrupt(); thread = null; runningOn = null
    }
}
