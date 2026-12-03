package com.jarvis.tab

import android.content.Context
import android.util.Log
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.google.mediapipe.tasks.genai.llminference.LlmInferenceSession
import com.google.mediapipe.tasks.genai.llminference.PromptTemplates
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sofia's on-device AI: a small language model that runs on the Tab itself (no internet, no tokens to pay for).
 * Good for chat, quick facts and answering from what the panel already knows (time, weather, room, devices);
 * anything that needs tools or the internet goes to the online AI. Model: Qwen 2.5 1.5B Instruct (8-bit,
 * about 1.6 GB) from Google's LiteRT community collection, run by MediaPipe on the GPU.
 */
class LocalMind(private val context: Context) {

    enum class State { NONE, DOWNLOADING, LOADING, READY, ERROR }

    @Volatile var state = State.NONE
        private set
    @Volatile var progress = 0          // download percent
        private set
    @Volatile var error = ""
        private set
    var onChange: (() -> Unit)? = null

    private var engine: LlmInference? = null
    private val lock = Any()
    @Volatile private var cancel = false

    val file: File get() = File(context.getExternalFilesDir("models"), MODEL_FILE)
    val present get() = file.exists() && file.length() == MODEL_BYTES
    val sizeText get() = "%.1f GB".format(MODEL_BYTES / 1e9)

    init { if (present) state = State.LOADING }

    /** Loads the model if it is on the Tab (a few seconds). Blocking: worker thread. */
    fun load() {
        if (!present) { state = State.NONE; changed(); return }
        synchronized(lock) {
            if (engine != null) { state = State.READY; changed(); return }
            state = State.LOADING; changed()
            val t0 = System.currentTimeMillis()
            engine = listOf(LlmInference.Backend.GPU, LlmInference.Backend.CPU).firstNotNullOfOrNull { backend ->
                runCatching {
                    LlmInference.createFromOptions(context, LlmInference.LlmInferenceOptions.builder()
                        .setModelPath(file.absolutePath).setMaxTokens(2048).setMaxTopK(40).setPreferredBackend(backend).build())
                }.onFailure { Log.w(TAG, "local AI on $backend failed: ${it.message}") }.getOrNull()
                    ?.also { Log.i(TAG, "local AI loaded on $backend in ${System.currentTimeMillis() - t0} ms") }
            }
            if (engine == null) { state = State.ERROR; error = "the model would not load" } else state = State.READY
        }
        changed()
    }

    fun unload() = synchronized(lock) { runCatching { engine?.close() }; engine = null; if (state == State.READY) state = State.LOADING }

    /**
     * One reply for [user], with [system] instructions and [history] (earlier turns, oldest first). Blocking.
     * Null if the model isn't ready.
     */
    fun reply(system: String, history: List<Pair<String, String>>, user: String, maxWords: Int = 80): String? {
        synchronized(lock) {
            val e = engine ?: return null
            val prompt = StringBuilder()
            prompt.append("<|im_start|>system\n").append(system).append("<|im_end|>\n")
            history.takeLast(4).forEach { (u, a) ->
                prompt.append("<|im_start|>user\n").append(u).append("<|im_end|>\n<|im_start|>assistant\n").append(a).append("<|im_end|>\n")
            }
            prompt.append("<|im_start|>user\n").append(user).append("<|im_end|>\n<|im_start|>assistant\n")
            val opts = LlmInferenceSession.LlmInferenceSessionOptions.builder().setTopK(40).setTopP(0.9f).setTemperature(0.6f)
                .setPromptTemplates(PromptTemplates.builder().setUserPrefix("").setUserSuffix("").setModelPrefix("").setModelSuffix("")
                    .setSystemPrefix("").setSystemSuffix("").build())
                .build()
            val t0 = System.currentTimeMillis()
            val out = LlmInferenceSession.createFromOptions(e, opts).use { s ->
                s.addQueryChunk(prompt.toString())
                s.generateResponse()
            }
            Log.i(TAG, "local AI: ${System.currentTimeMillis() - t0} ms, ${out.length} chars")
            return out.substringBefore("<|im_end|>").substringBefore("<|im_start|>").trim()
                .split(Regex("\\s+")).let { w -> if (w.size > maxWords * 2) w.take(maxWords * 2).joinToString(" ") + "…" else w.joinToString(" ") }
        }
    }

    // ---------------------------------------------------------------- download

    /** Downloads the model (resumes a partial download). Blocking: worker thread. */
    fun download() {
        if (present) { load(); return }
        cancel = false
        state = State.DOWNLOADING; progress = 0; error = ""; changed()
        val part = File(file.parentFile, "$MODEL_FILE.part")
        try {
            file.parentFile?.mkdirs()
            var have = if (part.exists()) part.length() else 0L
            val c = URL(MODEL_URL).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 30_000; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "Sofia-wall-panel/1.0")
            if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
            if (c.responseCode == 200) have = 0L                         // server ignored the range: start over
            else if (c.responseCode != 206) throw IllegalStateException("download answered ${c.responseCode}")
            RandomAccessFile(part, "rw").use { out ->
                out.setLength(have); out.seek(have)
                c.inputStream.use { inp ->
                    val buf = ByteArray(256 * 1024); var lastPct = -1
                    while (true) {
                        if (cancel) throw InterruptedException("cancelled")
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); have += n
                        val pct = (have * 100 / MODEL_BYTES).toInt()
                        if (pct != lastPct) { lastPct = pct; progress = pct; changed() }
                    }
                }
            }
            c.disconnect()
            if (part.length() != MODEL_BYTES) throw IllegalStateException("download incomplete (${part.length() / 1_000_000} MB)")
            if (!part.renameTo(file)) throw IllegalStateException("could not save the model")
            load()
        } catch (e: Exception) {
            Log.w(TAG, "local AI download: ${e.message}")
            state = if (present) State.LOADING else State.ERROR
            error = if (e is InterruptedException) "download stopped" else (e.message ?: "download failed")
            changed()
        }
    }

    fun stopDownload() { cancel = true }

    fun delete() {
        unload()
        file.delete(); File(file.parentFile, "$MODEL_FILE.part").delete()
        // the GPU engine leaves a compiled copy in the cache on every load (about 140 MB each): those go too
        context.cacheDir.listFiles()?.filter { it.name.startsWith(MODEL_FILE.substringBefore(".task")) }?.forEach { it.delete() }
        state = State.NONE; progress = 0; error = ""; changed()
    }

    private fun changed() = onChange?.invoke()

    companion object {
        private const val TAG = "Jarvis"
        const val NAME = "Qwen 2.5 1.5B"
        private const val MODEL_FILE = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv4096.task"
        private const val MODEL_BYTES = 1_598_556_720L
        private const val MODEL_URL = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/$MODEL_FILE"
    }
}
