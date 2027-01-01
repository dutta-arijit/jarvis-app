package com.jarvis.assistant

import android.content.Context

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)

    private fun readSecret(key: String): String {
        val raw = sp.getString(key, "") ?: ""
        if (raw.isEmpty()) return ""
        if (raw.startsWith("enc:")) return KeystoreCrypto.decrypt(raw)
        // Migrate legacy plaintext key seamlessly
        sp.edit().putString(key, KeystoreCrypto.encrypt(raw)).apply()
        return raw
    }

    private fun writeSecret(key: String, value: String) {
        sp.edit().putString(key, KeystoreCrypto.encrypt(value)).apply()
    }

    var apiKey: String
        get() = readSecret("api_key")
        set(v) = writeSecret("api_key", v.trim())

    var elevenKey: String
        get() = readSecret("eleven_key")
        set(v) {
            val clean = v.trim().let { if (it.startsWith("Sk_")) "sk_" + it.substring(3) else it }
            writeSecret("eleven_key", clean)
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

    var voiceLockEnabled: Boolean
        get() = sp.getBoolean("voice_lock_enabled", false)
        set(v) = sp.edit().putBoolean("voice_lock_enabled", v).apply()

    var voicePrint: String
        get() = sp.getString("voice_print", "") ?: ""
        set(v) = sp.edit().putString("voice_print", v).apply()

    var voiceThreshold: Float
        get() = sp.getFloat("voice_threshold", 0.48f)
        set(v) = sp.edit().putFloat("voice_threshold", v).apply()

    var ownerName: String
        get() = sp.getString("owner_name", "Arijit Dutta")?.ifBlank { "Arijit Dutta" } ?: "Arijit Dutta"
        set(v) = sp.edit().putString("owner_name", v.trim().ifEmpty { "Arijit Dutta" }).apply()

    var speechRate: Float
        get() = sp.getFloat("speech_rate", 1.02f)
        set(v) = sp.edit().putFloat("speech_rate", v).apply()

    var speechPitch: Float
        get() = sp.getFloat("speech_pitch", 0.92f)
        set(v) = sp.edit().putFloat("speech_pitch", v).apply()
}
