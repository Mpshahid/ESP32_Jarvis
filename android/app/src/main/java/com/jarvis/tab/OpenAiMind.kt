package com.jarvis.tab

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sofia's mind on any provider that offers the OpenAI-style "chat completions" API with function
 * calling: OpenAI, Google Gemini (its OpenAI-compatible endpoint), OpenRouter, Groq, Mistral, a local
 * Ollama, and most others. One provider = a base URL, an API key and a model id (Settings > AI).
 *
 * Plain HTTPS + org.json, no extra dependency. Claude itself does not go through here: it uses the
 * official Anthropic SDK in [Brain].
 */
class OpenAiMind(baseUrl: String, private val apiKey: String, override val model: String,
                 override val priceIn: Double, override val priceOut: Double,
                 private val tools: ToolRunner) : Mind {

    private val base = baseUrl.trim().trimEnd('/')
    private val toolsJson = JSONArray(Brain.TOOLS.map { t ->
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", t.name).put("description", t.description)
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", JSONObject(t.props as Map<*, *>))
                .put("required", JSONArray(t.required))))
    })

    private var usedIn = 0L; private var usedOut = 0L; private var usedCalls = 0
    @Synchronized override fun takeUsage(): Usage = Usage(usedIn, usedOut, usedCalls).also { usedIn = 0; usedOut = 0; usedCalls = 0 }

    override fun ask(userText: String, system: String, conversation: Conversation): String {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", system))
        conversation.history(8).forEach { (u, a) ->                  // earlier turns of this conversation (the owner's survive restarts)
            messages.put(JSONObject().put("role", "user").put("content", u))
            messages.put(JSONObject().put("role", "assistant").put("content", a))
        }
        messages.put(JSONObject().put("role", "user").put("content", userText))

        var reply = ""
        var rounds = 8                                   // a task done through the screen (full control) may take up to 16
        var round = 0
        while (round++ < rounds) {
            val response = post("$base/chat/completions", apiKey,
                JSONObject().put("model", model).put("messages", messages).put("tools", toolsJson))
            response.optJSONObject("usage")?.let { u ->
                synchronized(this) { usedIn += u.optLong("prompt_tokens"); usedOut += u.optLong("completion_tokens"); usedCalls++ }
            }
            val message = response.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: throw IllegalStateException("the provider sent no reply")
            val calls = message.optJSONArray("tool_calls")
            if (calls == null || calls.length() == 0) {
                reply = textOf(message.opt("content")).trim()
                break
            }
            messages.put(message)                                   // the assistant turn, tool calls included
            val photos = ArrayList<Pair<ByteArray, String>>()
            for (i in 0 until calls.length()) {
                val call = calls.getJSONObject(i)
                val fn = call.optJSONObject("function") ?: JSONObject()
                val name = fn.optString("name")
                val input = runCatching { toMap(JSONObject(fn.optString("arguments").ifBlank { "{}" })) }.getOrDefault(emptyMap())
                val result = try { tools.run(name, input) }
                catch (e: Exception) { ToolResult("{\"error\":\"${e.message?.replace("\"", "'")}\"}", isError = true) }
                Log.i(TAG, Brain.logLine(name, input, result))
                if (name in Brain.SCREEN_TOOLS) rounds = 16
                result.jpeg?.let { photos += it to result.photoNote }
                messages.put(JSONObject().put("role", "tool").put("tool_call_id", call.optString("id")).put("content", result.text))
            }
            // This API's tool results are text only, so a photo follows as a user message.
            for ((jpeg, note) in photos) {
                messages.put(JSONObject().put("role", "user").put("content", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", note))
                    .put(JSONObject().put("type", "image_url").put("image_url", JSONObject()
                        .put("url", "data:image/jpeg;base64," + Base64.encodeToString(jpeg, Base64.NO_WRAP))))))
            }
        }
        if (reply.isEmpty()) reply = if (round > rounds) "[neutral] I ran out of steps before I could finish that." else "Done."
        conversation.addTurn(userText, reply)
        return reply
    }

    override fun complete(system: String, user: String): String {
        val r = post("$base/chat/completions", apiKey, JSONObject().put("model", model).put("messages", JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", user))))
        r.optJSONObject("usage")?.let { u -> synchronized(this) { usedIn += u.optLong("prompt_tokens"); usedOut += u.optLong("completion_tokens"); usedCalls++ } }
        return textOf(r.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.opt("content")).trim()
    }

    /** "content" is a string on most providers, a list of parts on a few. */
    private fun textOf(content: Any?): String = when (content) {
        is String -> content
        is JSONArray -> (0 until content.length()).joinToString(" ") { content.optJSONObject(it)?.optString("text").orEmpty() }
        else -> ""
    }

    companion object {
        private const val TAG = "OpenAiMind"

        /** A model a provider offers; prices (USD per million tokens) when the provider publishes them, else null. */
        class ModelInfo(val id: String, val priceIn: Double?, val priceOut: Double?, val name: String = "", val context: Int? = null,
                        val tools: Boolean? = null, val vision: Boolean? = null, val created: Long? = null, val chat: Boolean = true)

        /** Ids that are clearly not chat models (embeddings, speech, images, video, moderation). */
        private val NOT_CHAT = Regex("embed|whisper|tts|transcri|speech|audio-preview|dall-e|imagen|image-generation|veo|moderation|aqa|davinci|babbage|rerank|realtime", RegexOption.IGNORE_CASE)

        /**
         * The models a provider offers (GET /models), for the picker in Settings > AI. Gateways such as OpenCode list
         * every model they route, each with the APIs it speaks and its price: only those that speak chat completions
         * (the API this class uses) are kept, and their prices are passed on so the cost estimate fills itself in.
         */
        fun listModels(baseUrl: String, apiKey: String): List<ModelInfo> {
            val data = request("${baseUrl.trim().trimEnd('/')}/models", apiKey, null).optJSONArray("data") ?: return emptyList()
            return (0 until data.length()).mapNotNull { data.optJSONObject(it) }.mapNotNull { m ->
                val id = m.optString("id").removePrefix("models/").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val apis = m.optJSONObject("api")
                if (apis != null && !apis.has("chat-completions")) return@mapNotNull null
                val cost = m.optJSONObject("cost")?.optJSONObject("text")
                // OpenRouter: pricing.prompt / completion in USD per token, as strings
                val pricing = m.optJSONObject("pricing")
                fun perToken(k: String) = pricing?.optString(k)?.toDoubleOrNull()?.let { Math.round(it * 1e6 * 1000) / 1000.0 }
                fun price(side: String) = cost?.optJSONObject(side)?.optDouble("price")?.takeIf { !it.isNaN() }
                    ?: perToken(if (side == "input") "prompt" else "completion")
                val params = m.optJSONArray("supported_parameters")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                val inputs = m.optJSONObject("architecture")?.optJSONArray("input_modalities")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                ModelInfo(id, price("input"), price("output"),
                    name = m.optString("name").takeIf { it.isNotBlank() && it != id } ?: m.optString("display_name"),
                    context = (m.optInt("context_length", 0).takeIf { it > 0 } ?: m.optInt("context_window", 0).takeIf { it > 0 }
                        ?: m.optJSONObject("limit")?.optInt("context", 0)?.takeIf { it > 0 }),
                    tools = params?.contains("tools") ?: m.optJSONObject("capabilities")?.takeIf { it.has("tool_call") }?.optBoolean("tool_call"),
                    vision = inputs?.contains("image"),
                    created = m.optLong("created", 0).takeIf { it > 0 },
                    chat = !NOT_CHAT.containsMatchIn(id))
            }.sortedBy { it.id }
        }

        private fun post(url: String, apiKey: String, body: JSONObject) = request(url, apiKey, body)

        private fun request(url: String, apiKey: String, body: JSONObject?): JSONObject {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 20_000; c.readTimeout = 90_000
                c.setRequestProperty("Accept", "application/json")
                if (apiKey.isNotBlank()) c.setRequestProperty("Authorization", "Bearer $apiKey")
                if (body != null) {
                    c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val detail = runCatching {
                        val e = JSONObject(text.trim().removePrefix("[").removeSuffix("]")).opt("error")
                        if (e is JSONObject) e.optString("message") else e?.toString()
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: text.take(160)
                    throw IllegalStateException("HTTP $code: $detail")
                }
                return JSONObject(text)
            } finally { c.disconnect() }
        }

        private fun toMap(o: JSONObject): Map<String, Any?> = o.keys().asSequence().associateWith { unwrap(o.opt(it)) }
        private fun unwrap(v: Any?): Any? = when (v) {
            is JSONObject -> toMap(v)
            is JSONArray -> (0 until v.length()).map { unwrap(v.opt(it)) }
            JSONObject.NULL -> null
            else -> v
        }
    }
}
