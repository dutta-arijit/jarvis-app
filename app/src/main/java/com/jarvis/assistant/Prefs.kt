package com.jarvis.assistant

import android.content.Context

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

    var elevenKey: String
        get() = sp.getString("eleven_key", "") ?: ""
        set(v) {
            val clean = v.trim().let { if (it.startsWith("Sk_")) "sk_" + it.substring(3) else it }
            sp.edit().putString("eleven_key", clean).apply()
        }

    var elevenVoiceId: String
        get() = sp.getString("eleven_voice_id", "onwK4e9ZLuTAKqWW03F9")?.ifBlank { "onwK4e9ZLuTAKqWW03F9" } ?: "onwK4e9ZLuTAKqWW03F9"
        set(v) {
            val t = v.trim()
            val fixed = if (t.equals("onwK4e9ZLuTAKqWW03F9", ignoreCase = true) || t.isEmpty()) "onwK4e9ZLuTAKqWW03F9" else t
            sp.edit().putString("eleven_voice_id", fixed).apply()
        }

    var bgWakeEnabled: Boolean
        get() = sp.getBoolean("bg_wake", true)
        set(v) = sp.edit().putBoolean("bg_wake", v).apply()

    var speechRate: Float
        get() = sp.getFloat("speech_rate", 1.02f)
        set(v) = sp.edit().putFloat("speech_rate", v).apply()

    var speechPitch: Float
        get() = sp.getFloat("speech_pitch", 0.92f)
        set(v) = sp.edit().putFloat("speech_pitch", v).apply()
}
