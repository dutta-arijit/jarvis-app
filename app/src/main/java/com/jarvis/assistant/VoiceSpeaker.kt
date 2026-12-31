package com.jarvis.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

class VoiceSpeaker(
    private val ctx: Context,
    private val prefs: Prefs,
    private val onReady: (() -> Unit)? = null
) : TextToSpeech.OnInitListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .build()

    private var tts: TextToSpeech? = TextToSpeech(ctx, this)
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private var pendingStart: (() -> Unit)? = null
    private var pendingDone: (() -> Unit)? = null
    @Volatile private var seq = 0
    @Volatile var lastElevenError: String = ""

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale.UK
            tts?.setSpeechRate(prefs.speechRate)
            tts?.setPitch(prefs.speechPitch)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post { pendingStart?.invoke() }
                }
                override fun onDone(utteranceId: String?) {
                    val cb = pendingDone
                    pendingDone = null
                    mainHandler.post { cb?.invoke() }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    val cb = pendingDone
                    pendingDone = null
                    mainHandler.post { cb?.invoke() }
                }
            })
            ttsReady = true
            mainHandler.post { onReady?.invoke() }
        }
    }

    fun stop() {
        seq++
        pendingStart = null
        pendingDone = null
        try { tts?.stop() } catch (_: Exception) {}
        releasePlayer()
    }

    fun shutdown() {
        stop()
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
    }

    fun speak(text: String, onStart: (() -> Unit)? = null, onDone: (() -> Unit)? = null) {
        stop()
        val mySeq = seq
        val key = prefs.elevenKey
        if (key.isEmpty()) {
            speakOffline(text, onStart, onDone)
            return
        }

        val voiceId = prefs.elevenVoiceId
        Thread {
            val mp3 = fetchElevenLabsMp3(text, key, voiceId)
            if (mySeq != seq) return@Thread
            if (mp3 != null) {
                mainHandler.post {
                    if (mySeq != seq) return@post
                    playMp3(mp3, onStart, onDone) {
                        speakOffline(text, onStart, onDone)
                    }
                }
            } else {
                mainHandler.post {
                    if (mySeq != seq) return@post
                    Toast.makeText(ctx, "ElevenLabs: $lastElevenError", Toast.LENGTH_SHORT).show()
                    onDone?.invoke()
                }
            }
        }.start()
    }

    private fun fetchElevenLabsMp3(text: String, apiKey: String, voiceId: String): File? {
        val models = listOf("eleven_flash_v2_5", "eleven_multilingual_v2", "eleven_turbo_v2_5")
        for (m in models) {
            try {
                val bodyJson = JSONObject().apply {
                    put("text", text)
                    put("model_id", m)
                    put("voice_settings", JSONObject().apply {
                        put("stability", 0.55)
                        put("similarity_boost", 0.80)
                    })
                }
                val url = "https://api.elevenlabs.io/v1/text-to-speech/$voiceId?output_format=mp3_44100_128"
                val req = Request.Builder()
                    .url(url)
                    .addHeader("xi-api-key", apiKey)
                    .addHeader("Accept", "audio/mpeg")
                    .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
                    .build()

                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string()?.take(120).orEmpty()
                        lastElevenError = "HTTP ${resp.code}: $errBody"
                        if (resp.code == 401 || resp.code == 404) return null
                        return@use
                    }
                    val out = File(ctx.cacheDir, "jarvis_tts_${System.currentTimeMillis()}.mp3")
                    resp.body?.byteStream()?.use { input ->
                        FileOutputStream(out).use { fos -> input.copyTo(fos) }
                    }
                    if (out.length() > 500) {
                        lastElevenError = "OK"
                        return out
                    }
                }
            } catch (e: Exception) {
                lastElevenError = e.message ?: "Network error"
            }
        }
        return null
    }

    fun testElevenLabs(onResult: (String) -> Unit) {
        val key = prefs.elevenKey
        if (key.isEmpty()) {
            onResult("ElevenLabs API Key is empty")
            return
        }
        val vid = prefs.elevenVoiceId
        Thread {
            val f = fetchElevenLabsMp3("Voice systems online, Sir.", key, vid)
            mainHandler.post {
                if (f != null) {
                    onResult("ElevenLabs Connected!")
                    playMp3(f, null, null) {}
                } else {
                    onResult("ElevenLabs Failed: $lastElevenError")
                }
            }
        }.start()
    }

    private fun playMp3(file: File, onStart: (() -> Unit)?, onDone: (() -> Unit)?, onFail: () -> Unit) {
        try {
            releasePlayer()
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnPreparedListener {
                onStart?.invoke()
                it.start()
            }
            mp.setOnCompletionListener {
                releasePlayer()
                file.delete()
                onDone?.invoke()
            }
            mp.setOnErrorListener { _, _, _ ->
                releasePlayer()
                file.delete()
                onFail()
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (_: Exception) {
            releasePlayer()
            file.delete()
            onFail()
        }
    }

    private fun speakOffline(text: String, onStart: (() -> Unit)?, onDone: (() -> Unit)?) {
        if (!ttsReady) {
            mainHandler.post { onDone?.invoke() }
            return
        }
        pendingStart = onStart
        pendingDone = onDone
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "JARVIS_${System.currentTimeMillis()}")
    }

    private fun releasePlayer() {
        try {
            player?.stop()
        } catch (_: Exception) {}
        try {
            player?.release()
        } catch (_: Exception) {}
        player = null
    }
}
