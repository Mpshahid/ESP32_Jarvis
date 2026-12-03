package com.jarvis.tab

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * "Hey Jarvis" detector: openWakeWord's streaming pipeline on ONNX Runtime.
 *
 *   80 ms of 16 kHz audio -> melspectrogram (8 frames x 32) -> /10 + 2
 *   last 76 mel frames     -> embedding (96)
 *   last 16 embeddings     -> hey_jarvis score (0..1)
 *
 * A wake needs [patience] consecutive scores above [threshold]: real
 * "hey jarvis" holds for 7-9 frames, sound-alikes ("hey Travis") for <= 2.
 * Mirrors android/tools/wakeword_reference.py exactly.
 */
class WakeWord(private val context: Context, private val onWake: () -> Unit) {

    @Volatile var threshold = 0.5f
    var patience = 3

    private val env = OrtEnvironment.getEnvironment()
    private val mel = session("wakeword/melspectrogram.onnx")
    private val emb = session("wakeword/embedding_model.onnx")
    /** "Hey Sofia" (trained in android/tools/wakeword_train) with the stock "hey jarvis" as a fallback. */
    val phrase: String
    private val ww: OrtSession = if (context.assets.list("wakeword")?.contains("hey_sofia.onnx") == true) {
        phrase = "Hey Sofia"; session("wakeword/hey_sofia.onnx")
    } else {
        phrase = "Hey Jarvis"; session("wakeword/hey_jarvis_v0.1.onnx")
    }
    private val melIn = mel.inputNames.first()
    private val embIn = emb.inputNames.first()
    private val wwIn = ww.inputNames.first()

    private val audio = ShortArray(CHUNK + CONTEXT)
    private var filled = 0
    private val melFrames = ArrayDeque<FloatArray>()
    private val features = ArrayDeque<FloatArray>()
    private var chunks = 0
    private var consecutive = 0

    @Volatile private var running = false
    private var thread: Thread? = null
    /** True while listening for an interruption during Sofia's own speech (echo-cancelled microphone). */
    @Volatile var bargeIn = false
        private set

    init { reset() }

    private fun session(asset: String): OrtSession {
        val bytes = context.assets.open(asset).use { it.readBytes() }
        // Tiny models: one thread, and no spin-waiting worker pool (that alone cost ~1.5 cores).
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(1); setInterOpNumThreads(1)
            addConfigEntry("session.intra_op.allow_spinning", "0")
            addConfigEntry("session.inter_op.allow_spinning", "0")
        }
        return env.createSession(bytes, opts)
    }

    fun reset() {
        filled = 0; chunks = 0; consecutive = 0; secMax = 0f; secChunks = 0
        melFrames.clear(); repeat(76) { melFrames.addLast(FloatArray(32) { 1f }) }
        features.clear(); repeat(16) { features.addLast(FloatArray(96)) }
    }

    /** Feed exactly 1280 samples; returns this chunk's score. */
    fun process(chunk: ShortArray): Float {
        System.arraycopy(audio, CHUNK, audio, 0, CONTEXT)
        System.arraycopy(chunk, 0, audio, CONTEXT, CHUNK)
        filled = minOf(filled + CHUNK, CHUNK + CONTEXT)
        if (filled < CHUNK + CONTEXT) { chunks++; return 0f }

        // 1) mel spectrogram of the last 1760 samples -> 8 new frames
        val samples = FloatArray(CHUNK + CONTEXT) { audio[it].toFloat() }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(samples), longArrayOf(1, samples.size.toLong())).use { t ->
            mel.run(mapOf(melIn to t)).use { r ->
                @Suppress("UNCHECKED_CAST")
                val out = r[0].value as Array<Array<Array<FloatArray>>>   // [1][1][frames][32]
                for (frame in out[0][0]) {
                    melFrames.addLast(FloatArray(32) { frame[it] / 10f + 2f })
                }
            }
        }
        while (melFrames.size > 120) melFrames.removeFirst()

        // 2) embedding of the last 76 mel frames
        val window = FloatArray(76 * 32)
        val start = melFrames.size - 76
        for (i in 0 until 76) System.arraycopy(melFrames[start + i], 0, window, i * 32, 32)
        val embedding = OnnxTensor.createTensor(env, FloatBuffer.wrap(window), longArrayOf(1, 76, 32, 1)).use { t ->
            emb.run(mapOf(embIn to t)).use { r ->
                @Suppress("UNCHECKED_CAST")
                (r[0].value as Array<Array<Array<FloatArray>>>)[0][0][0].copyOf()  // [1][1][1][96]
            }
        }
        features.addLast(embedding)
        while (features.size > 16) features.removeFirst()
        chunks++
        if (chunks < 16) return 0f     // score only once all 16 embeddings are real (not the zero start state)

        // 3) wake word score from the last 16 embeddings
        val feat = FloatArray(16 * 96)
        features.forEachIndexed { i, f -> System.arraycopy(f, 0, feat, i * 96, 96) }
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(feat), longArrayOf(1, 16, 96)).use { t ->
            ww.run(mapOf(wwIn to t)).use { r ->
                @Suppress("UNCHECKED_CAST")
                (r[0].value as Array<FloatArray>)[0][0]
            }
        }
    }

    private var secMax = 0f
    private var secChunks = 0
    private var envelope = 0f          // slow peak tracker for the automatic gain

    /**
     * Automatic gain: tablet microphones deliver a distant voice at a few percent of full scale,
     * while the model was trained on clips at 25-100 %. Lifts the last second's peak towards
     * ~50 % with up to 16x gain, decaying slowly so silence isn't amplified into noise bursts.
     */
    private fun autoGain(chunk: ShortArray) {
        var peak = 0
        for (v in chunk) { val a = Math.abs(v.toInt()); if (a > peak) peak = a }
        envelope = maxOf(peak.toFloat(), envelope * 0.94f)
        if (envelope < 150f) return                         // silence: leave as is
        val gain = (16000f / envelope).coerceIn(1f, 16f)
        if (gain <= 1.05f) return
        for (i in chunk.indices) chunk[i] = (chunk[i] * gain).coerceIn(-32768f, 32767f).toInt().toShort()
    }

    /** Returns true when the wake word fired for this chunk. */
    private fun step(chunk: ShortArray): Boolean {
        autoGain(chunk)
        val score = process(chunk)
        if (score > secMax) secMax = score
        if (++secChunks >= 12) {            // ~1 s: one debug line with the peak score, to tune on a real voice
            if (secMax > 0.05f) Log.d(TAG, "peak %.2f".format(secMax))
            secMax = 0f; secChunks = 0
        }
        // While she is talking her own voice leaks into the microphone: ask for a firmer match.
        val needed = if (bargeIn) maxOf(threshold, BARGE_IN_THRESHOLD) else threshold
        consecutive = if (score > needed) consecutive + 1 else 0
        if (consecutive >= patience) {
            reset()
            return true
        }
        return false
    }

    // ---- microphone loop -------------------------------------------------------------

    /**
     * Starts listening. With [interrupting] the microphone is opened through the voice-call path with
     * echo cancellation, so "Hey Sofia" can be heard over Sofia's own voice from the speakers.
     */
    @SuppressLint("MissingPermission")
    fun start(interrupting: Boolean = false) {
        if (running && bargeIn == interrupting) return
        if (running) stop()
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        running = true
        bargeIn = interrupting
        thread = Thread({
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val source = if (interrupting) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION
            val rec = AudioRecord(source, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, CHUNK * 2 * 4))
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "microphone unavailable"); running = false; return@Thread
            }
            val effects = ArrayList<android.media.audiofx.AudioEffect>()
            if (interrupting) runCatching {
                if (android.media.audiofx.AcousticEchoCanceler.isAvailable())
                    android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true; effects += it }
                if (android.media.audiofx.NoiseSuppressor.isAvailable())
                    android.media.audiofx.NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = true; effects += it }
                Log.d(TAG, "interrupt listening: ${effects.size} audio effect(s)")
            }
            reset()
            rec.startRecording()
            val buf = ShortArray(CHUNK)
            try {
                while (running) {
                    var n = 0
                    while (n < CHUNK && running) {
                        val r = rec.read(buf, n, CHUNK - n)
                        if (r <= 0) break
                        n += r
                    }
                    if (n == CHUNK && running && step(buf)) {
                        running = false
                        onWake()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "wake loop failed", e)
            } finally {
                effects.forEach { runCatching { it.release() } }
                rec.stop(); rec.release()
            }
        }, "wakeword")
        thread!!.start()
    }

    /**
     * Debug: records [seconds] from the same microphone path (16 kHz mono) into [out] as WAV,
     * so a real voice can be checked against the detector offline. Blocks; call off the main thread.
     */
    @SuppressLint("MissingPermission")
    fun recordTo(out: java.io.File, seconds: Int, source: Int = MediaRecorder.AudioSource.VOICE_RECOGNITION, echoCancel: Boolean = false) {
        val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(source, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, CHUNK * 2 * 4))
        if (rec.state != AudioRecord.STATE_INITIALIZED) { Log.w(TAG, "record source $source unavailable"); return }
        if (echoCancel) runCatching {
            if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true
        }
        val total = RATE * seconds
        val pcm = ShortArray(total)
        rec.startRecording()
        var n = 0
        while (n < total) { val r = rec.read(pcm, n, minOf(CHUNK, total - n)); if (r <= 0) break; n += r }
        rec.stop(); rec.release()
        val bytes = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + n * 2).put("WAVE".toByteArray()).put("fmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(n * 2)
        for (i in 0 until n) bytes.putShort(pcm[i])
        out.writeBytes(bytes.array())
        Log.i(TAG, "recorded ${n / RATE}s to ${out.name}")
    }

    /** Stops listening and waits until the microphone is released. */
    fun stop() {
        running = false
        val t = thread
        if (t != null && t != Thread.currentThread()) t.join(1500)
        thread = null
    }

    val isRunning get() = running

    // ---- self-test on a bundled recording ---------------------------------------------

    /** Runs a recorded "Hey Jarvis" through the detector: returns frames above threshold in a row. */
    fun selfTest(): Int {
        val clip = if (phrase == "Hey Sofia") "wakeword/selftest_sofia.wav" else "wakeword/selftest.wav"
        val bytes = context.assets.open(clip).use { it.readBytes() }
        val pcm = wavPcm16(bytes)
        reset()
        val padded = ShortArray(RATE) + pcm + ShortArray(RATE)
        var best = 0; var run = 0
        var i = 0
        while (i + CHUNK <= padded.size) {
            val s = process(padded.copyOfRange(i, i + CHUNK))
            run = if (s > threshold) run + 1 else 0
            best = maxOf(best, run)
            i += CHUNK
        }
        reset()
        return best
    }

    private fun wavPcm16(bytes: ByteArray): ShortArray {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12
        while (p + 8 <= bytes.size) {
            val id = String(bytes, p, 4, Charsets.US_ASCII)
            val size = bb.getInt(p + 4)
            if (id == "data") {
                val n = minOf(size, bytes.size - p - 8) / 2
                return ShortArray(n) { bb.getShort(p + 8 + it * 2) }
            }
            p += 8 + size + (size and 1)
        }
        return ShortArray(0)
    }

    companion object {
        private const val TAG = "WakeWord"
        const val RATE = 16000
        const val CHUNK = 1280
        const val CONTEXT = 480
        const val BARGE_IN_THRESHOLD = 0.5f
    }
}
