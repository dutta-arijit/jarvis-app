package com.jarvis.assistant

import android.content.Context

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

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
