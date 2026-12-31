package com.jarvis.assistant

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class JarvisReply(
    val reply: String,
    val action: String = "none",
    val target: String = ""
)

class GeminiClient(private val prefs: Prefs) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val history = ArrayDeque<Pair<String, String>>()

    fun ask(userText: String): JarvisReply {
        val key = prefs.apiKey
        if (key.isEmpty()) {
            return JarvisReply("Please long press the orb to enter your Gemini API key, Sir.")
        }

        val systemPrompt = """
You are J.A.R.V.I.S., Iron Man's personal AI assistant on Android.
STRICT RULES:
- Reply ONLY in calm, concise English (1 to 2 short sentences). Always address the user as Sir.
- Never use markdown, asterisks, bullet symbols, or emojis.
- Return ONLY valid JSON: {"reply":"...","action":"...","target":"..."}
- Valid actions:
  none, open_app, call, torch_on, torch_off, vol_up, vol_down, vol_mute, vol_max,
  notifications, clear_notifications, alarm, good_night, youtube, weather, standby.
- For alarm, set target as "HH:MM" (24-hour). For open_app, target is the app name. For call, target is contact name or number. For youtube, target is the search query.
""".trimIndent()

        val contents = JSONArray()
        for ((role, msg) in history) {
            contents.put(JSONObject().apply {
                put("role", role)
                put("parts", JSONArray().put(JSONObject().put("text", msg)))
            })
        }
        contents.put(JSONObject().apply {
            put("role", "user")
            put("parts", JSONArray().put(JSONObject().put("text", userText)))
        })

        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put("contents", contents)
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.4)
            })
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent"
        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", key)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            http.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return JarvisReply("My link to Gemini returned an error, Sir. Please verify your API key.")
                }
                val root = JSONObject(raw)
                val text = root.getJSONArray("candidates")
                    .getJSONObject(0)
                    .getJSONObject("content")
                    .getJSONArray("parts")
                    .getJSONObject(0)
                    .getString("text")
                    .trim()
                val parsed = JSONObject(text)
                val reply = parsed.optString("reply", "Right away, Sir.").replace(Regex("[*_`#]"), "").trim()
                val action = parsed.optString("action", "none").trim().lowercase()
                val target = parsed.optString("target", "").trim()

                history.addLast("user" to userText)
                history.addLast("model" to reply)
                while (history.size > 10) history.removeFirst()

                JarvisReply(reply, action, target)
            }
        } catch (_: Exception) {
            JarvisReply("I am unable to reach the server right now, Sir.")
        }
    }
}
