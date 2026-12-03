package com.jarvis.tab

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale

/** Listening: Android's speech recognizer (main thread only). */
class Ears(private val context: Context) {
    private var recognizer: SpeechRecognizer? = null

    val available get() = SpeechRecognizer.isRecognitionAvailable(context)

    /**
     * Listens for one utterance. [onLevel] gets 0..1 mic levels for the HUD,
     * [onPartial] the words so far, [onDone] the final text (null = nothing heard).
     */
    fun listen(language: String, onLevel: (Float) -> Unit, onPartial: (String) -> Unit, onDone: (String?) -> Unit) {
        cancel()
        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = sr
        var finished = false
        fun finish(text: String?) {
            if (finished) return
            finished = true
            sr.destroy()
            if (recognizer === sr) recognizer = null
            onDone(text?.trim()?.takeIf { it.isNotEmpty() })
        }
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) = onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onError(error: Int) = finish(null)
            override fun onResults(results: Bundle?) =
                finish(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            override fun onPartialResults(partial: Bundle?) {
                partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    ?.takeIf { it.isNotBlank() }?.let(onPartial)
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        sr.startListening(intent)
    }

    fun cancel() {
        recognizer?.let { it.cancel(); it.destroy() }
        recognizer = null
    }
}

/** Speaking: Android text-to-speech, preferring an offline British English voice. */
class Mouth(context: Context, private val onStart: () -> Unit, private val onDone: () -> Unit,
            private val onWord: (Int) -> Unit = {}) : TextToSpeech.OnInitListener {

    private val main = Handler(Looper.getMainLooper())
    private val tts = TextToSpeech(context, this)
    @Volatile private var current = ""
    @Volatile var ready = false
        private set
    var voiceName = ""
        private set

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        tts.language = Locale.UK
        // Sofia: a female British voice when the engine offers one (Google: "gba"/"gbc" are female).
        val gb = tts.voices?.filter { it.locale.language == "en" && it.locale.country == "GB" && !it.isNetworkConnectionRequired }.orEmpty()
        val best: Voice? = gb.filter { v -> listOf("gba", "gbc", "female", "sofia").any { v.name.lowercase().contains(it) } }.maxByOrNull { it.quality }
            ?: gb.maxByOrNull { it.quality }
        if (best != null) tts.voice = best
        defaultVoice = tts.voice
        applyVoice()
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            // an aside ("Opening WhatsApp") is spoken in passing: it doesn't make her "speaking", end her turn or move her lips
            override fun onStart(utteranceId: String?) { if (!isAside(utteranceId)) main.post(onStart) }
            override fun onDone(utteranceId: String?) { if (isAside(utteranceId)) asideEnded() else if (utteranceId == current) main.post(onDone) }
            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) { if (!isAside(utteranceId)) main.post { onWord(start) } }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { if (isAside(utteranceId)) asideEnded() else if (utteranceId == current) main.post(onDone) }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { if (isAside(utteranceId)) asideEnded() }
        })
        ready = true
    }

    private var defaultVoice: Voice? = null
    private var wantVoice = ""; private var rate = 1.02f; private var pitch = 1.0f

    /** Voice by name (empty = her default British voice), speed and pitch. Takes effect from the next sentence. */
    fun configure(voice: String, speechRate: Float, speechPitch: Float) {
        wantVoice = voice; rate = speechRate; pitch = speechPitch
        if (ready) applyVoice()
    }

    private fun applyVoice() {
        val v = if (wantVoice.isBlank()) defaultVoice else tts.voices?.firstOrNull { it.name == wantVoice } ?: defaultVoice
        if (v != null && v != tts.voice) tts.voice = v
        voiceName = tts.voice?.name ?: ""
        tts.setSpeechRate(rate); tts.setPitch(pitch)
    }

    /** English voices the engine offers (for the picker): name, accent, whether it needs the internet. */
    fun englishVoices(): List<Voice> = if (!ready) emptyList()
        else tts.voices.orEmpty().filter { it.locale.language == "en" && !it.features.contains("notInstalled") }
            .sortedWith(compareBy({ it.locale.country }, { it.isNetworkConnectionRequired }, { it.name }))

    fun say(text: String) {
        if (!ready) { main.post(onDone); return }
        current = "sofia-${System.nanoTime()}"
        asides.set(0)                                    // (her reply cuts off any asides still waiting)
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, current)
    }

    private val asides = java.util.concurrent.atomic.AtomicInteger(0)
    private fun isAside(id: String?) = id?.startsWith("aside-") == true
    private fun asideEnded() { if (asides.decrementAndGet() < 0) asides.set(0) }

    /**
     * Says a few words in passing while she works ("Opening WhatsApp"), after whatever she is saying, without changing her
     * mode (she isn't "speaking", so she doesn't start listening after it). Dropped when two are already waiting, so she
     * never falls behind what she is doing; her next reply cuts off any that are left.
     */
    fun aside(text: String) {
        if (!ready || text.isBlank() || asides.get() >= 2) return
        asides.incrementAndGet()
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, "aside-${System.nanoTime()}")
    }

    fun stop() { asides.set(0); tts.stop() }
    fun shutdown() = tts.shutdown()
}
