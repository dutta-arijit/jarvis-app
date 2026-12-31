package com.jarvis.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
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
    private val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(18, TimeUnit.SECONDS)
        .build()

    private val cacheablePhrases = setOf(
        "Yes, Sir?",
        "Yes, Sir. What can I do for you?",
        "Standing by, Sir.",
        "Online, Sir."
    )

    private var tts: TextToSpeech? = TextToSpeech(ctx, this)
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private var pendingStart: (() -> Unit)? = null
    private var pendingDone: (() -> Unit)? = null
    @Volatile private var seq = 0
    @Volatile var lastElevenError: String = ""
    @Volatile var lastElevenCode: Int = 0

    init {
        // Clean stale temporary MP3 files on startup
        try {
            ctx.cacheDir.listFiles { f -> f.name.startsWith("jarvis_tts_") && f.name.endsWith(".mp3") }
                ?.forEach { it.delete() }
        } catch (_: Exception) {}
    }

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
                    abandonAudioFocus()
                    val cb = pendingDone
                    pendingDone = null
                    mainHandler.post { cb?.invoke() }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    abandonAudioFocus()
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
        abandonAudioFocus()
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
        val cached = getCachedPhraseFile(text, voiceId)
        if (cached != null && cached.exists() && cached.length() > 500) {
            playMp3(cached, deleteAfter = false, onStart = onStart, onDone = onDone) {
                speakOffline(text, onStart, onDone)
            }
            return
        }

        Thread {
            val mp3 = fetchElevenLabsMp3(text, key, voiceId, saveToCache = cached)
            if (mySeq != seq) return@Thread
            if (mp3 != null) {
                val isPermCache = cached != null && mp3.absolutePath == cached.absolutePath
                mainHandler.post {
                    if (mySeq != seq) return@post
                    playMp3(mp3, deleteAfter = !isPermCache, onStart = onStart, onDone = onDone) {
                        speakOffline(text, onStart, onDone)
                    }
                }
            } else {
                mainHandler.post {
                    if (mySeq != seq) return@post
                    if (lastElevenCode == 401) {
                        Toast.makeText(ctx, "ElevenLabs: $lastElevenError", Toast.LENGTH_SHORT).show()
                    }
                    speakOffline(text, onStart, onDone)
                }
            }
        }.start()
    }

    private fun getCachedPhraseFile(text: String, voiceId: String): File? {
        if (text !in cacheablePhrases) return null
        val dir = File(ctx.filesDir, "voice_cache").apply { mkdirs() }
        val safeHash = text.hashCode().toUInt().toString(16)
        return File(dir, "${voiceId}_$safeHash.mp3")
    }

    private fun fetchElevenLabsMp3(text: String, apiKey: String, voiceId: String, saveToCache: File?): File? {
        val models = listOf("eleven_flash_v2_5", "eleven_multilingual_v2", "eleven_turbo_v2_5")
        lastElevenCode = 0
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
                    lastElevenCode = resp.code
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string()?.take(120).orEmpty()
                        lastElevenError = "HTTP ${resp.code}: $errBody"
                        if (resp.code == 401 || resp.code == 404) return null
                        return@use
                    }
                    val out = saveToCache ?: File(ctx.cacheDir, "jarvis_tts_${System.currentTimeMillis()}.mp3")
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

    private fun requestAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener {}
                    .build()
                focusRequest = req
                audioManager.requestAudioFocus(req)
            }
        } catch (_: Exception) {}
    }

    private fun abandonAudioFocus() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                focusRequest = null
            }
        } catch (_: Exception) {}
    }

    private fun playMp3(
        file: File,
        deleteAfter: Boolean,
        onStart: (() -> Unit)?,
        onDone: (() -> Unit)?,
        onFail: () -> Unit
    ) {
        try {
            releasePlayer()
            requestAudioFocus()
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
                abandonAudioFocus()
                if (deleteAfter) file.delete()
                onDone?.invoke()
            }
            mp.setOnErrorListener { _, _, _ ->
                releasePlayer()
                abandonAudioFocus()
                if (deleteAfter) file.delete()
                onFail()
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (_: Exception) {
            releasePlayer()
            abandonAudioFocus()
            if (deleteAfter) file.delete()
            onFail()
        }
    }

    private fun speakOffline(text: String, onStart: (() -> Unit)?, onDone: (() -> Unit)?) {
        if (!ttsReady) {
            mainHandler.post { onDone?.invoke() }
            return
        }
        requestAudioFocus()
        pendingStart = onStart
        pendingDone = onDone
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "JARVIS_${System.currentTimeMillis()}")
    }

    private fun releasePlayer() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
    }
}
