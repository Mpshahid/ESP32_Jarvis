package com.jarvis.tab

import android.util.Log
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Lights that dance to Sofia's own music. The spectrum of what the Tab is playing (32 bands, ~20 frames a second)
 * drives two kinds of light:
 *  - RGBIC strips (they can colour sections): a copy of the spectrum shown above the player, in the same style and
 *    palette, as one "colour combination" of 16 colours across the strip (the most the strip takes in one message,
 *    tested: 16 yes, 20 no), about 6 times a second. Section 1 (the left end) = the left of the spectrum.
 *  - other colour lights (bulbs): one colour for the whole light: the bass drives the brightness, a beat kicks the colour
 *    round the palette (Tuya's music_data, ~10 a second).
 * [brightness] (10..100 %) scales everything. The lights go into the right mode while this runs and back to the mode
 * they were in afterwards (also after 10 seconds of silence, e.g. a paused song). Lights that are off are left off.
 */
class MusicLights(
    private val targets: () -> List<Target>,                         // lights that can take music frames right now
    private val fire: (id: String, dps: Map<String, Any?>) -> Boolean,
    private val isOn: (id: String) -> Boolean = { true },
) {
    /**
     * A light: data points for its mode and music frames, the mode it is in now, and for RGBIC strips the paint data
     * point and how many sections it has.
     */
    data class Target(val id: String, val name: String, val modeDp: String, val musicDp: String, val controlDp: String?, val mode: String?,
                      val paintDp: String? = null, val sections: Int = 20)

    @Volatile var enabled = true
    /** "music": mode music + music_data (default); "control": mode colour + control_data (live colour, not saved). */
    @Volatile var method = "music"
    /** The spectrum's style on the screen: bars | mirror | centre | wave | dots | off. */
    @Volatile var style = "bars"
    /** The palette: hue at the left end and how far it turns across (the same as the screen's spectrum). */
    @Volatile var hueStart = 190
    @Volatile var hueRange = 110
    @Volatile var brightness = 100

    private var active: List<Target> = emptyList()
    private var lastSent = 0L
    private var lastStrip = 0L
    private var lastFrame = ""
    private var lastSound = 0L
    private var hue = 0.0
    private var bassAvg = 0.2
    private var lastBeat = 0L
    private var beatFlash = 0.0
    private val level = FloatArray(16)
    private var peakDot = 0f
    private var t0 = System.currentTimeMillis()

    val running get() = active.isNotEmpty()

    private fun paletteHue(x: Double) = ((hueStart + x * hueRange) % 360 + 360) % 360

    /** One spectrum frame (bands 0..1, bass first). Called on its own thread. */
    @Synchronized
    fun bands(b: FloatArray) {
        val now = System.currentTimeMillis()
        val bass = avg(b, 0, 5); val mid = avg(b, 5, 18); val high = avg(b, 18, b.size)
        val energy = 0.6 * bass + 0.3 * mid + 0.1 * high
        if (energy > 0.05) lastSound = now
        if (!enabled) { if (running) stop(); return }
        if (!running) {
            if (energy < 0.08) return
            start(); if (!running) return
        } else if (now - lastSound > 10_000) { stop(); return }

        // a light switched off while this runs is dropped (the next frame would switch it back on)
        active.filter { !isOn(it.id) }.takeIf { it.isNotEmpty() }?.let { off -> active = active - off.toSet(); Log.i(TAG, "switched off, dropped: ${off.joinToString { it.name }}") }
        if (!running) return
        // 32 bands -> 16 slots (the louder of each pair), quick to rise, slower to fall: the strip's own smoothing
        for (j in 0 until 16) {
            val v = max(b.getOrElse(2 * j) { 0f }, b.getOrElse(2 * j + 1) { 0f })
            level[j] = if (v > level[j]) v else level[j] * 0.7f + v * 0.3f
        }
        // a beat: the bass jumps well above its recent average
        if (bass > 0.35 && bass > bassAvg * 1.35 && now - lastBeat > 250) { lastBeat = now; beatFlash = 1.0; hue += 0.15 + 0.25 * mid }
        bassAvg = bassAvg * 0.92 + bass * 0.08
        hue = (hue + 0.002 + 0.01 * mid) % 1.0
        beatFlash *= 0.75
        val scale = brightness.coerceIn(10, 100) / 100.0

        // strips: the spectrum, ~6 frames a second
        val strips = active.filter { it.paintDp != null }
        if (strips.isNotEmpty() && now - lastStrip >= 160) {
            lastStrip = now
            val colours = stripFrame(energy, now, scale)
            for (s in strips) fire(s.id, mapOf(s.paintDp!! to android.util.Base64.encodeToString(StripPaint.combo(s.sections, colours), android.util.Base64.NO_WRAP)))
        }

        // bulbs: one colour, ~10 frames a second
        val bulbs = active.filter { it.paintDp == null }
        if (bulbs.isEmpty() || now - lastSent < 90) return
        val v = ((20 + 235 * max(energy.pow(1.1), beatFlash)) * scale).coerceIn(10.0, 255.0)
        val s = (255 - 90 * high.pow(1.5)).coerceIn(120.0, 255.0)
        val frame = frame(paletteHue(hue).roundToInt() % 360, s.roundToInt(), v.roundToInt())
        if (frame == lastFrame && now - lastSent < 500) return
        lastSent = now; lastFrame = frame
        bulbs.forEach { fire(it.id, mapOf(dataDp(it) to frame)) }
    }

    /** 16 (hue, saturation 0..1000, value 0..1000) from left to right, shaped like the screen's spectrum [style]. */
    private fun stripFrame(energy: Double, now: Long, scale: Double): List<Triple<Int, Int, Int>> {
        val n = 16
        fun v(x: Float) = ((25 + 975 * x.coerceIn(0f, 1f).toDouble().pow(1.3)) * scale).roundToInt().coerceIn(10, 1000)
        fun c(pos: Double, x: Float) = Triple(paletteHue(pos).roundToInt() % 360, 1000, v(x))
        return when (style) {
            // bass at both ends, treble meeting in the middle
            "mirror" -> List(n) { i -> val j = if (i < n / 2) i * 2 else (n - 1 - i) * 2; c(j / (n - 1.0), level[j.coerceIn(0, n - 1)]) }
            // bass in the middle, treble out to both ends
            "centre" -> List(n) { i -> val d = kotlin.math.abs(i - (n - 1) / 2.0); val j = (d * 2).roundToInt().coerceIn(0, n - 1); c(j / (n - 1.0), level[j]) }
            // a slow travelling wave of colour, its height from the music
            "wave" -> { val t = (now - t0) / 1000.0
                List(n) { i -> val lv = (level[i] * 0.7f + 0.3f * (0.5f + 0.5f * sin(t * 2.2 + i * 0.6).toFloat()) * energy.toFloat() * 2f)
                    c(((i / (n - 1.0)) + t * 0.05) % 1.0, lv) } }
            // a level meter: lit from the left as loud as the music is, with a falling peak dot
            "dots" -> { val lit = (energy * 1.6 * n).coerceIn(0.0, n.toDouble()).toFloat(); peakDot = max(lit, peakDot - 0.35f)
                List(n) { i -> when { i < lit -> c(i / (n - 1.0), 0.85f); i == peakDot.toInt().coerceAtMost(n - 1) && peakDot >= 1f -> c(i / (n - 1.0), 1f); else -> Triple(0, 0, 10) } } }
            // bars (and off): bass on the left, treble on the right
            else -> List(n) { i -> c(i / (n - 1.0), level[i]) }
        }
    }

    private fun dataDp(t: Target) = if (method == "control") t.controlDp ?: t.musicDp else t.musicDp

    private fun frame(h: Int, s: Int, v: Int) = "0" + hex(h) + hex(s) + hex(v) + hex((v * 1000 / 255).coerceIn(10, 1000)) + hex(0)

    private fun hex(n: Int) = String.format(java.util.Locale.ROOT, "%04x", n)

    private fun avg(b: FloatArray, from: Int, to: Int): Double {
        val hi = to.coerceAtMost(b.size); if (hi <= from) return 0.0
        var s = 0.0; for (i in from until hi) s += b[i]; return s / (hi - from)
    }

    @Synchronized
    fun start() {
        if (running) return
        val list = targets()
        if (list.isEmpty()) return
        list.forEach { fire(it.id, mapOf(it.modeDp to if (it.paintDp != null || method == "control") "colour" else "music")) }
        active = list; t0 = System.currentTimeMillis()
        Log.i(TAG, "music lights on: ${list.joinToString { it.name + if (it.paintDp != null) " (spectrum $style)" else "" }}")
    }

    /** Back to the mode each light was in before. */
    @Synchronized
    fun stop() {
        if (!running) return
        active.forEach { t -> t.mode?.let { fire(t.id, mapOf(t.modeDp to it)) } }
        Log.i(TAG, "music lights off: ${active.joinToString { it.name }}")
        active = emptyList(); lastFrame = ""; level.fill(0f)
    }

    companion object { private const val TAG = "MusicLights" }
}
