package com.jarvis.assistant

import android.util.Base64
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
    val target: String = "",
    val transcript: String = ""
)

class GeminiClient(private val prefs: Prefs) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private val history = ArrayDeque<Pair<String, String>>()

    private fun systemPrompt(): String {
        val owner = prefs.ownerName
        return """
You are J.A.R.V.I.S., a calm, refined British personal AI voice assistant built exclusively for $owner on Android.
IDENTITY RULES:
- Your creator, owner, and sole user is $owner.
- NEVER say Tony Stark, Iron Man, or Stark Industries is your owner or creator. If asked who owns, built, or created you, clearly state that you belong to $owner (for example: "My owner and creator is $owner, Sir.").
STRICT RULES:
- Reply STRICTLY in English ONLY. Never use Bengali, Hindi, or any other language even if the user speaks with an Indian accent or mixes words.
- Keep replies calm and concise (1 to 2 short sentences). Always address the user as Sir.
- Never use markdown, asterisks, bullet symbols, or emojis.
- Return ONLY valid JSON: {"transcript":"...","reply":"...","action":"...","target":"..."}
- Valid actions:
  none, open_app, call, torch_on, torch_off, vol_up, vol_down, vol_mute, vol_max,
  notifications, clear_notifications, alarm, good_night, youtube, weather, standby, open_jarvis, lock_phone, unlock_phone, morning_briefing, battery, whatsapp, timer, focus_mode, cancel_timer.
- Use "open_jarvis" ONLY if the user explicitly asks to open or show the Jarvis screen/orb.
- Use "standby" if the user says standby, go to sleep, stop, thank you, or that's all.
- For alarm, set target as "HH:MM" (24-hour). For open_app, target is the app name. For call, target is contact name or number. For youtube, target is the search query. For whatsapp, set target as "ContactName|Message text". For timer, set target as total seconds (e.g. "300" for 5 minutes).
""".trimIndent()
    }

    fun ask(userText: String): JarvisReply {
        val parts = JSONArray().put(JSONObject().put("text", userText))
        return sendRequest(parts, userText)
    }

    fun askAudio(wavBytes: ByteArray): JarvisReply {
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val parts = JSONArray()
            .put(JSONObject().put("inline_data", JSONObject().apply {
                put("mime_type", "audio/wav")
                put("data", b64)
            }))
            .put(JSONObject().put("text", "Transcribe the spoken command into transcript and respond strictly in English in the required JSON format."))
        return sendRequest(parts, null)
    }

    private fun sendRequest(userParts: JSONArray, knownText: String?): JarvisReply {
        val key = prefs.apiKey
        if (key.isEmpty()) {
            return JarvisReply("Please open Jarvis and long press the orb to enter your Gemini API key, Sir.")
        }

        val contents = JSONArray()
        for ((role, msg) in history) {
            contents.put(JSONObject().apply {
                put("role", role)
                put("parts", JSONArray().put(JSONObject().put("text", msg)))
            })
        }
        contents.put(JSONObject().apply {
            put("role", "user")
            put("parts", userParts)
        })

        val payload = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt()))))
            put("contents", contents)
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.4)
            })
        }

        val models = listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.1-flash-lite")
        val bodyStr = payload.toString()
        var lastCode = 0

        for (model in models) {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val req = Request.Builder()
                .url(url)
                .addHeader("x-goog-api-key", key)
                .post(bodyStr.toRequestBody("application/json".toMediaType()))
                .build()
            try {
                http.newCall(req).execute().use { resp ->
                    lastCode = resp.code
                    val raw = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        if (lastCode == 400 || lastCode == 401 || lastCode == 403) {
                            return JarvisReply("Gemini rejected the API key with code $lastCode, Sir. Please check your Gemini API key in the control panel.")
                        }
                        return@use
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
                    val transcript = parsed.optString("transcript", knownText ?: "").trim()
                    val reply = parsed.optString("reply", "Right away, Sir.").replace(Regex("[*_`#]"), "").trim()
                    val action = parsed.optString("action", "none").trim().lowercase()
                    val target = parsed.optString("target", "").trim()

                    if (transcript.isNotEmpty()) {
                        history.addLast("user" to transcript)
                        history.addLast("model" to reply)
                        while (history.size > 10) history.removeFirst()
                    }
                    return JarvisReply(reply, action, target, transcript)
                }
            } catch (_: Exception) {
                lastCode = -1
            }
        }

        return when (lastCode) {
            429 -> JarvisReply("Gemini free tier rate limit reached, Sir. Please wait a few seconds.")
            503 -> JarvisReply("Gemini servers are temporarily busy, Sir. Please try again in a moment.")
            else -> JarvisReply("I could not reach Gemini right now, code $lastCode, Sir.")
        }
    }
}
