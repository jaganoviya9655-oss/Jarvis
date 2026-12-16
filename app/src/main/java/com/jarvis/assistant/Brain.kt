package com.jarvis.assistant

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date

/** Turns an utterance into phone actions via Gemini function calling, with an offline rule-based fallback. */
class Brain(private val ctx: Context, private val actions: Actions) {

    private val history = JSONArray()

    fun newConversation() {
        while (history.length() > 0) history.remove(0)
    }

    suspend fun handle(utterance: String): String = withContext(Dispatchers.IO) {
        quickRules(utterance)?.let { return@withContext it }
        val key = Prefs.apiKey(ctx)
        if (key.isBlank()) return@withContext "Please add your Gemini API key in the Jarvis app."
        try {
            gemini(utterance, key)
        } catch (e: Exception) {
            Log.w(TAG, "Gemini failed", e)
            "Sorry, I couldn't reach Gemini. ${e.message?.take(120).orEmpty()}"
        }
    }

    /** Tools whose success needs no spoken confirmation. */
    private fun speakable(tool: String, result: String): String {
        val failed = listOf("Failed", "Permission", "No ", "Unknown", "Give").any { result.startsWith(it) }
        return if (tool in SILENT_TOOLS && !failed) "" else result
    }

    // ---------- Gemini ----------

    private fun gemini(utterance: String, key: String): String {
        history.put(content("user", JSONArray().put(JSONObject().put("text", utterance))))
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt()))))
            .put("contents", history)
            .put("tools", JSONArray().put(JSONObject().put("function_declarations", JSONArray(TOOLS))))
        val resp = post(Prefs.model(ctx), key, body)
        val message = resp.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
            ?: return "I didn't get an answer."
        val parts = message.optJSONArray("parts") ?: return "I didn't get an answer."
        history.put(message)

        val calls = (0 until parts.length()).map { parts.getJSONObject(it) }.filter { it.has("functionCall") }
        if (calls.isEmpty()) {
            return (0 until parts.length()).mapNotNull { parts.getJSONObject(it).optString("text").ifBlank { null } }
                .joinToString(" ").trim().ifBlank { "Done." }
        }

        // Single round trip: the tool results are spoken directly instead of being sent back to Gemini.
        val results = JSONArray()
        val spoken = mutableListOf<String>()
        for (c in calls) {
            val call = c.getJSONObject("functionCall")
            val name = call.getString("name")
            val args = call.optJSONObject("args") ?: JSONObject()
            val result = if (name == "search_and_answer") searchAndAnswer(args.optString("query"), key)
            else actions.execute(name, args)
            Log.d(TAG, "tool $name $args -> $result")
            spoken += speakable(name, result)
            results.put(
                JSONObject().put(
                    "functionResponse",
                    JSONObject().put("name", name).put("response", JSONObject().put("result", result))
                )
            )
        }
        history.put(content("user", results))
        val reply = spoken.filter { it.isNotBlank() }.joinToString(" ")
        history.put(content("model", JSONArray().put(JSONObject().put("text", reply.ifBlank { "Done." }))))
        return reply
    }

    private fun searchAndAnswer(query: String, key: String): String {
        val body = JSONObject()
            .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text",
                "Answer concisely in at most three plain-text sentences suitable for being read aloud. No markdown."))))
            .put("contents", JSONArray().put(content("user", JSONArray().put(JSONObject().put("text", query)))))
            .put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
        val resp = post(Prefs.model(ctx), key, body)
        val parts = resp.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
            ?: return "No answer found."
        return (0 until parts.length()).joinToString(" ") { parts.getJSONObject(it).optString("text") }.trim()
    }

    private fun content(role: String, parts: JSONArray) = JSONObject().put("role", role).put("parts", parts)

    private fun post(model: String, key: String, body: JSONObject): JSONObject {
        if (!model.contains("2.5")) return send(model, key, body)
        // Thinking is slow and pointless for voice commands; some models refuse to disable it.
        val fast = JSONObject(body.toString()).put(
            "generationConfig",
            JSONObject().put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        )
        return try {
            send(model, key, fast)
        } catch (e: RuntimeException) {
            if (e.message?.startsWith("HTTP 400") == true) send(model, key, body) else throw e
        }
    }

    private fun send(model: String, key: String, body: JSONObject): JSONObject {
        val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
            .openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-goog-api-key", key)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }.getOrDefault(text)
                throw RuntimeException("HTTP $code: $msg")
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun systemPrompt(): String {
        val now = DateFormat.getDateTimeInstance(DateFormat.FULL, DateFormat.MEDIUM).format(Date())
        return """
            You are Jarvis, a voice assistant running on the user's Android phone. Current date and time: $now.
            Use the provided tools to perform phone actions (open apps, call, message, play/pause music, navigate, search, alarms, volume, etc.).
            Use search_and_answer for anything needing current or real-world facts (news, weather, scores, prices); answer general knowledge directly.
            Your reply is spoken aloud: keep it to one or two short sentences, plain text only, no markdown, lists or emoji.
            After performing an action, just confirm it briefly. If required information is missing or ambiguous, ask one short question.
            The user may mix Hindi and English; reply in the language they used.
        """.trimIndent()
    }

    // ---------- offline fallback ----------

    /** Instant, offline handling of simple commands; anything else returns null and goes to Gemini. */
    private fun quickRules(raw: String): String? {
        val t = raw.lowercase().trim().trimEnd('.', '!', '?')
            .replace(Regex("^(?:(?:hey|ok|okay) )?jarvis[, ]*"), "")
            .replace(Regex("^(?:please|can you|could you|will you|would you) "), "")
            .replace(Regex(" please$"), "")
            .trim()
        fun run(tool: String, vararg kv: Pair<String, Any>): String =
            speakable(tool, actions.execute(tool, JSONObject().also { o -> kv.forEach { (k, v) -> o.put(k, v) } }))

        Regex("^(?:please )?(pause|stop|resume|play|next|skip|previous)(?: the)?(?: music| song| track| video)?(?: please)?$")
            .matchEntire(t)?.let {
                val action = when (val a = it.groupValues[1]) { "skip" -> "next"; else -> a }
                return run("media_control", "action" to action)
            }
        Regex("^play (.+?)(?: on (.+))?$").matchEntire(t)?.let {
            return run("play_media", "query" to it.groupValues[1], "app" to it.groupValues[2])
        }
        Regex("^(?:open|launch|start) (.+)$").matchEntire(t)?.let { return run("open_app", "app_name" to it.groupValues[1]) }
        Regex("^(?:call|dial|phone) (.+)$").matchEntire(t)?.let { return run("make_call", "contact_name" to it.groupValues[1]) }
        Regex("^(?:navigate to|directions to|take me to|navigate) (.+)$").matchEntire(t)?.let {
            return run("navigate", "destination" to it.groupValues[1])
        }
        Regex("^(?:search for|search|google|look up) (.+)$").matchEntire(t)?.let { return run("web_search", "query" to it.groupValues[1]) }
        Regex("^turn (on|off) (?:the )?(?:flashlight|torch)$").matchEntire(t)?.let {
            return run("flashlight", "on" to (it.groupValues[1] == "on"))
        }
        Regex("^volume (up|down)$").matchEntire(t)?.let { return run("volume", "action" to it.groupValues[1]) }
        return null
    }

    companion object {
        private const val TAG = "JarvisBrain"
        private val SILENT_TOOLS = setOf("media_control", "volume", "flashlight")

        private val TOOLS = """
        [
          {"name":"open_app","description":"Open an installed app by its name.",
           "parameters":{"type":"object","properties":{"app_name":{"type":"string"}},"required":["app_name"]}},
          {"name":"make_call","description":"Call a person from the user's contacts, or a phone number.",
           "parameters":{"type":"object","properties":{"contact_name":{"type":"string"},"phone_number":{"type":"string"}}}},
          {"name":"send_sms","description":"Open a text message to a contact or number with the message prefilled.",
           "parameters":{"type":"object","properties":{"contact_name":{"type":"string"},"phone_number":{"type":"string"},"message":{"type":"string"}},"required":["message"]}},
          {"name":"media_control","description":"Control the currently playing media in any app.",
           "parameters":{"type":"object","properties":{"action":{"type":"string","enum":["play","pause","toggle","next","previous","stop","forward","rewind"]}},"required":["action"]}},
          {"name":"play_media","description":"Search for and play a song, artist, playlist or video in a media app. Defaults to YouTube Music.",
           "parameters":{"type":"object","properties":{"query":{"type":"string"},"app":{"type":"string","description":"e.g. YouTube Music, YouTube, Spotify. Empty for YouTube Music."}},"required":["query"]}},
          {"name":"navigate","description":"Start turn-by-turn navigation in Google Maps.",
           "parameters":{"type":"object","properties":{"destination":{"type":"string"},"mode":{"type":"string","enum":["driving","walking","bicycling","two_wheeler"]}},"required":["destination"]}},
          {"name":"web_search","description":"Show Google search results in the browser for the user to read.",
           "parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}},
          {"name":"search_and_answer","description":"Look up current or factual information on the web and return a short answer to speak.",
           "parameters":{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}},
          {"name":"open_url","description":"Open a website address in the browser.",
           "parameters":{"type":"object","properties":{"url":{"type":"string"}},"required":["url"]}},
          {"name":"set_alarm","description":"Set an alarm at a 24-hour time.",
           "parameters":{"type":"object","properties":{"hour":{"type":"integer"},"minute":{"type":"integer"},"label":{"type":"string"}},"required":["hour"]}},
          {"name":"set_timer","description":"Start a countdown timer.",
           "parameters":{"type":"object","properties":{"seconds":{"type":"integer"},"label":{"type":"string"}},"required":["seconds"]}},
          {"name":"volume","description":"Change media volume.",
           "parameters":{"type":"object","properties":{"action":{"type":"string","enum":["up","down","mute","unmute","set"]},"level":{"type":"integer","description":"0-100, only for set"}},"required":["action"]}},
          {"name":"flashlight","description":"Turn the flashlight on or off.",
           "parameters":{"type":"object","properties":{"on":{"type":"boolean"}},"required":["on"]}},
          {"name":"open_settings","description":"Open a system settings screen.",
           "parameters":{"type":"object","properties":{"page":{"type":"string","enum":["wifi","bluetooth","display","sound","battery","location","airplane","nfc","apps","date","general"]}},"required":["page"]}},
          {"name":"device_info","description":"Get battery level and the current date and time."}
        ]
        """.trimIndent()
    }
}
