package com.jarvis.tab

import android.media.audiofx.Visualizer
import android.util.Log
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The music spectrum under the player: the Tab's own sound output (audio session 0, the output mix) cut into
 * [BANDS] log-spaced bands, each 0..1, about 20 times a second. Needs the microphone permission Sofia already has.
 * If the system refuses the visualizer, [start] returns false and the HUD animates the bars by itself.
 */
class Spectrum(private val onBands: (FloatArray) -> Unit) {

    private var viz: Visualizer? = null
    private val smooth = FloatArray(BANDS)
    private var ref = 30.0
    private var nyquist = 24_000.0

    fun start(): Boolean {
        if (viz != null) return true
        return try {
            val v = Visualizer(0)
            v.enabled = false
            v.captureSize = Visualizer.getCaptureSizeRange()[1].coerceAtMost(1024)
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(vz: Visualizer, wave: ByteArray, rate: Int) {}
                override fun onFftDataCapture(vz: Visualizer, fft: ByteArray, rate: Int) {
                    if (rate > 0) nyquist = rate / 2000.0                   // rate is in milliherz
                    onBands(bands(fft))
                }
            }, min(Visualizer.getMaxCaptureRate(), 20_000), false, true)
            v.enabled = true
            viz = v
            true
        } catch (e: Throwable) {
            Log.w("Jarvis", "spectrum: ${e.message}")
            stop(); false
        }
    }

    fun stop() {
        viz?.let { runCatching { it.enabled = false }; runCatching { it.release() } }
        viz = null
        smooth.fill(0f)
    }

    /** FFT bytes (re/im pairs, bin 0 first) -> BANDS levels on a log frequency scale, quick to rise and slow to fall. */
    private fun bands(fft: ByteArray): FloatArray {
        val bins = fft.size / 2
        val out = FloatArray(BANDS)
        val dbs = DoubleArray(BANDS)
        for (b in 0 until BANDS) {
            // 50 Hz .. 12 kHz on a log scale; bin i is i * (sampleRate / 2) / bins Hz
            fun bin(f: Double) = (f / nyquist * bins).toInt()
            val lo = max(1, bin(F_LO * (F_HI / F_LO).pow(b.toDouble() / BANDS)))
            val hi = max(lo + 1, min(bins, bin(F_LO * (F_HI / F_LO).pow((b + 1.0) / BANDS))))
            var peak = 0.0
            for (i in lo until hi) peak = max(peak, hypot(fft[2 * i].toDouble(), fft[2 * i + 1].toDouble()))
            // music is loudest in the bass: tilt the highs up so the whole width moves
            dbs[b] = (if (peak > 0) 20 * ln(peak) / ln(10.0) else 0.0) + b * 0.9
        }
        // automatic gain: the loudest band of the last few seconds is the top of the strip, 30 dB below it the floor
        ref = max(dbs.max(), ref - 0.04)
        val floor = ref - 30
        for (b in 0 until BANDS) {
            val level = ((dbs[b] - floor) / (ref - floor)).coerceIn(0.0, 1.0).pow(1.25).toFloat()
            smooth[b] = if (level > smooth[b]) level else smooth[b] * 0.82f + level * 0.18f
            out[b] = smooth[b]
        }
        return out
    }

    companion object { const val BANDS = 32; const val F_LO = 50.0; const val F_HI = 12_000.0 }
}
