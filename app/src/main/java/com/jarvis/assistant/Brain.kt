package com.jarvis.assistant

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.util.Date

/**
 * Turns an utterance into phone actions. Order: instant rules, then the on-device LLM, then Gemini (optional, used
 * for live facts and as a fallback).
 */
class Brain(private val ctx: Context, private val actions: Actions, private val local: LocalBrain) {

    private val history = JSONArray()

    /** Set when Jarvis asked "which one?"; the next utterance answers it. */
    private var pending: ((String) -> String)? = null

    fun newConversation() {
        while (history.length() > 0) history.remove(0)
        pending = null
    }

    suspend fun warmUp() = local.warmUp()

    suspend fun unloadIfIdle(idleMs: Long) = local.unloadIfIdle(idleMs)

    fun shutdown() = local.shutdown()

    suspend fun handle(utterance: String): String = withContext(Dispatchers.IO) {
        pending?.let { answer ->
            pending = null
            return@withContext speakable("make_call", answer(utterance))
        }
        quickRules(utterance)?.let { return@withContext it }

        if (local.available()) {
            try {
                local.interpret(utterance)?.let { raw -> interpretLocal(utterance, raw)?.let { return@withContext it } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "On-device model failed", e)
            }
        }

        val key = Prefs.apiKey(ctx)
        if (key.isNotBlank()) {
            return@withContext try {
                gemini(utterance, key)
            } catch (e: Exception) {
                Log.w(TAG, "Gemini failed", e)
                "Sorry, I couldn't reach Gemini. ${e.message?.take(120).orEmpty()}"
            }
        }
        if (local.available()) "Sorry, I didn't get that."
        else "Open the Jarvis app and download the on-device model, or add a Gemini key."
    }

    /** Tools whose success needs no spoken confirmation. */
    private fun speakable(tool: String, result: String): String {
        val failed = listOf("Failed", "Permission", "No ", "Unknown", "Give").any { result.startsWith(it) }
        return if (tool in SILENT_TOOLS && !failed) "" else result
    }

    /** Runs one tool; live-fact questions go to Gemini when a key exists, otherwise to a browser search. */
    private fun exec(tool: String, args: JSONObject): String {
        val result = if (tool == "search_and_answer") answer(args.optString("query")) else actions.execute(tool, args)
        if (result.startsWith("Which one:") && (tool == "make_call" || tool == "send_sms")) {
            val options = result.removePrefix("Which one:").trim().trimEnd('?').split(",").map { it.trim() }
            pending = { reply ->
                val best = options.maxBy { Fuzzy.score(reply, it) }
                val chosen = if (Fuzzy.score(reply, best) >= 0.5) best else reply
                pending = null
                actions.execute(tool, JSONObject(args.toString()).put("contact_name", chosen))
            }
        }
        return result
    }

    private fun answer(query: String): String {
        val key = Prefs.apiKey(ctx)
        if (key.isNotBlank()) {
            try {
                return searchAndAnswer(query, key)
            } catch (e: Exception) {
                Log.w(TAG, "Gemini search failed", e)
            }
        }
        return actions.execute("web_search", JSONObject().put("query", query))
    }

    // ---------- on-device model output ----------

    private fun interpretLocal(utterance: String, raw: String): String? {
        val text = raw.replace(Regex("(?s)<think>.*?</think>"), "").trim()
        val line = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val parts = line.split("|").map { it.trim() }
        val name = TOOL_ALIASES[parts[0].lowercase().replace(' ', '_')]
        if (name == "say") return parts.drop(1).joinToString(" ").ifBlank { null }
        if (name != null) {
            val args = buildArgs(name, parts.drop(1)) ?: return null
            return speakable(name, exec(name, args))
        }
        // Not a tool line: small models answer in prose, or refuse live-information questions.
        if (REFUSAL.containsMatchIn(text)) return speakable("search_and_answer", exec("search_and_answer", JSONObject().put("query", utterance)))
        return text.replace('\n', ' ').take(400)
    }

    private fun buildArgs(tool: String, values: List<String>): JSONObject? {
        val names = TOOL_PARAMS[tool] ?: return null
        val o = JSONObject()
        names.forEachIndexed { i, n ->
            val v = values.getOrNull(i)?.takeIf { it.isNotBlank() } ?: return@forEachIndexed
            when (n) {
                "hour", "minute", "seconds", "level" -> o.put(n, v.filter { it.isDigit() }.toIntOrNull() ?: return null)
                "on" -> o.put(n, v.lowercase() in setOf("true", "on", "yes", "1"))
                else -> o.put(n, v)
            }
        }
        val required = when (tool) {
            "send_sms" -> listOf("contact_name", "message")
            "set_alarm" -> listOf("hour")
            "volume" -> listOf("action")
            else -> names.take(if (names.isEmpty()) 0 else 1)
        }
        return if (required.all { o.has(it) }) o else null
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
            val result = exec(name, args)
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
            speakable(tool, exec(tool, JSONObject().also { o -> kv.forEach { (k, v) -> o.put(k, v) } }))

        Regex("^(?:what(?:'s| is)? (?:the )?(?:time|date|day)(?: today| now)?|what time is it|(?:what(?:'s| is) )?(?:the )?(?:battery|charge)(?: level| percentage| left)?(?: is left)?|how much battery(?: is left| do i have)?)$")
            .matchEntire(t)?.let { return run("device_info") }
        Regex("^(?:go back to |play )?(?:the )?(?:previous|last)(?: song| track)?$").matchEntire(t)?.let {
            return run("media_control", "action" to "previous")
        }
        Regex("^(?:next|skip)(?: the)?(?: this| current)?(?: song| track)?$").matchEntire(t)?.let {
            return run("media_control", "action" to "next")
        }
        Regex("^mute(?: the)?(?: phone| volume| sound)?$").matchEntire(t)?.let { return run("volume", "action" to "mute") }
        Regex("^unmute(?: the)?(?: phone| volume| sound)?$").matchEntire(t)?.let { return run("volume", "action" to "unmute") }
        Regex("^(?:turn |switch )(on|off) (?:the )?(?:flashlight|torch|light)$|^(?:flashlight|torch) (on|off)$")
            .matchEntire(t)?.let {
                val state = it.groupValues[1].ifBlank { it.groupValues[2] }
                return run("flashlight", "on" to (state == "on"))
            }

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

        private val REFUSAL = Regex("(?i)(i'm sorry|i am sorry|as an ai|real-time|i can't|i cannot|\\[)")

        private val TOOL_PARAMS = mapOf(
            "open_app" to listOf("app_name"),
            "make_call" to listOf("contact_name"),
            "send_sms" to listOf("contact_name", "message"),
            "media_control" to listOf("action"),
            "play_media" to listOf("query", "app"),
            "navigate" to listOf("destination"),
            "web_search" to listOf("query"),
            "search_and_answer" to listOf("query"),
            "set_alarm" to listOf("hour", "minute"),
            "set_timer" to listOf("seconds"),
            "volume" to listOf("action", "level"),
            "flashlight" to listOf("on"),
            "open_settings" to listOf("page"),
            "device_info" to emptyList()
        )

        /** Small models sometimes shorten tool names; accept the common variants. */
        private val TOOL_ALIASES: Map<String, String> = buildMap {
            TOOL_PARAMS.keys.forEach { put(it, it) }
            put("say", "say")
            put("call", "make_call"); put("phone", "make_call"); put("dial", "make_call")
            put("open", "open_app"); put("launch", "open_app")
            put("sms", "send_sms"); put("text", "send_sms"); put("message", "send_sms")
            put("play", "play_media"); put("media", "media_control")
            put("search", "web_search"); put("google", "web_search")
            put("alarm", "set_alarm"); put("timer", "set_timer")
            put("torch", "flashlight"); put("settings", "open_settings")
            put("battery", "device_info"); put("time", "device_info")
        }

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
