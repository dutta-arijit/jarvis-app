package com.jarvis.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat

class JarvisWakeService : Service() {
    companion object {
        const val CHANNEL_ID = "jarvis_standby_channel"
        const val EXTRA_WAKE = "extra_wake"
        @Volatile var isMainActive = false
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private lateinit var audioManager: AudioManager
    private var otherAppUsingMic = false
    private var listening = false

    private val recCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            val activeCount = configs?.size ?: 0
            val busy = activeCount > (if (listening) 1 else 0) ||
                audioManager.mode == AudioManager.MODE_IN_CALL ||
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
            otherAppUsingMic = busy
            if (busy && listening) {
                mainHandler.post { stopListening() }
            } else if (!busy && !isMainActive && !listening) {
                mainHandler.postDelayed({ startListeningIfReady() }, 1800)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioRecordingCallback(recCallback, mainHandler)
        startForegroundNotification()
        mainHandler.postDelayed({ startListeningIfReady() }, 600)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isMainActive) {
            mainHandler.postDelayed({ startListeningIfReady() }, 400)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        try { audioManager.unregisterAudioRecordingCallback(recCallback) } catch (_: Exception) {}
        stopListening()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "J.A.R.V.I.S. Standby", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S.")
            .setContentText("Standby • Say \"Hello Jarvis\"")
            .setSmallIcon(R.drawable.ic_jarvis_orb)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(101, notif)
        }
    }

    private fun startListeningIfReady() {
        if (isMainActive || otherAppUsingMic || listening || !Prefs(this).bgWakeEnabled) return
        if (audioManager.mode == AudioManager.MODE_IN_CALL || audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
            mainHandler.postDelayed({ startListeningIfReady() }, 2500)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return

        try {
            stopListening()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { listening = true }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { listening = false }
                    override fun onError(error: Int) {
                        listening = false
                        val delay = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_AUDIO) 2200L else 700L
                        mainHandler.postDelayed({ startListeningIfReady() }, delay)
                    }
                    override fun onResults(results: Bundle?) {
                        listening = false
                        checkWake(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        checkWake(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION))
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            listening = true
            recognizer?.startListening(intent)
        } catch (_: Exception) {
            listening = false
            mainHandler.postDelayed({ startListeningIfReady() }, 2000)
        }
    }

    private fun checkWake(matches: List<String>?) {
        val hit = matches?.any { m ->
            val low = m.lowercase()
            low.contains("hello jarvis") || low.contains("hey jarvis") ||
                low.contains("hi jarvis") || low.contains("ok jarvis") || low.trim() == "jarvis"
        } == true

        if (hit) {
            stopListening()
            val launch = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                putExtra(EXTRA_WAKE, true)
            }
            startActivity(launch)
        } else if (!listening && !isMainActive) {
            mainHandler.postDelayed({ startListeningIfReady() }, 400)
        }
    }

    private fun stopListening() {
        listening = false
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }
}
