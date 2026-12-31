package com.jarvis.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

class JarvisWakeService : Service() {
    companion object {
        const val CHANNEL_ID = "jarvis_standby_channel"
        const val EXTRA_WAKE = "extra_wake"
        const val ACTION_PAUSE = "com.jarvis.assistant.PAUSE_WAKE"
        const val ACTION_RESUME = "com.jarvis.assistant.RESUME_WAKE"
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
        private const val GRAMMAR = """["hello jarvis","hey jarvis","hi jarvis","ok jarvis","[unk]"]"""
        @Volatile var isMainActive = false
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private val runningLoop = AtomicBoolean(false)
    private val pausedByOtherApp = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var voskModel: Model? = null

    private val recCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            val count = configs?.size ?: 0
            val inCall = audioManager.mode == AudioManager.MODE_IN_CALL ||
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
            val busy = inCall || count > (if (runningLoop.get()) 1 else 0)
            if (busy) {
                pausedByOtherApp.set(true)
                stopAudioLoop()
            } else if (pausedByOtherApp.getAndSet(false)) {
                mainHandler.postDelayed({ if (!isMainActive) startAudioLoop() }, 1500)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioRecordingCallback(recCallback, mainHandler)
        startForegroundNotification("Standby • Preparing offline wake engine...")
        Thread { initModelAndStart() }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> stopAudioLoop()
            ACTION_RESUME -> if (!isMainActive) startAudioLoop()
            else -> if (!isMainActive && voskModel != null) startAudioLoop()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        try { audioManager.unregisterAudioRecordingCallback(recCallback) } catch (_: Exception) {}
        stopAudioLoop()
        try { voskModel?.close() } catch (_: Exception) {}
        voskModel = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundNotification(statusText: String) {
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
            .setContentText(statusText)
            .setSmallIcon(R.drawable.ic_jarvis_orb)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(101, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(101, notif)
        }
    }

    private fun initModelAndStart() {
        try {
            val modelDir = ensureModelReady()
            voskModel = Model(modelDir.absolutePath)
            mainHandler.post {
                startForegroundNotification("Standby • Say Hello Jarvis")
                if (!isMainActive) startAudioLoop()
            }
        } catch (_: Exception) {
            mainHandler.post {
                startForegroundNotification("Standby • Model download needed (connect internet)")
            }
        }
    }

    private fun ensureModelReady(): File {
        val root = File(filesDir, "vosk_en_in")
        val nested = File(root, "vosk-model-small-en-in-0.4")
        if (File(nested, "conf/mfcc.conf").exists()) return nested
        if (File(root, "conf/mfcc.conf").exists()) return root

        mainHandler.post { startForegroundNotification("Downloading offline wake model (36 MB)...") }
        root.mkdirs()
        val zipFile = File(cacheDir, "vosk_model.zip")
        val http = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
        http.newCall(Request.Builder().url(MODEL_URL).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed")
            resp.body!!.byteStream().use { input ->
                FileOutputStream(zipFile).use { output -> input.copyTo(output) }
            }
        }
        ZipInputStream(zipFile.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val outFile = File(root, entry.name)
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        zipFile.delete()
        return if (File(nested, "conf/mfcc.conf").exists()) nested else root
    }

    private fun startAudioLoop() {
        if (isMainActive || pausedByOtherApp.get() || !Prefs(this).bgWakeEnabled) return
        val model = voskModel ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!runningLoop.compareAndSet(false, true)) return

        workerThread = Thread {
            var recorder: AudioRecord? = null
            var rec: Recognizer? = null
            try {
                val sampleRate = 16000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    runningLoop.set(false)
                    return@Thread
                }
                rec = Recognizer(model, sampleRate.toFloat(), GRAMMAR)
                val buf = ShortArray(2048)
                recorder.startRecording()

                while (runningLoop.get() && !isMainActive && !pausedByOtherApp.get()) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val isFinal = rec.acceptWaveForm(buf, read)
                        val json = if (isFinal) rec.result else rec.partialResult
                        val low = json.lowercase()
                        if (low.contains("hello jarvis") || low.contains("hey jarvis") ||
                            low.contains("hi jarvis") || low.contains("ok jarvis")
                        ) {
                            runningLoop.set(false)
                            mainHandler.post { wakeMainApp() }
                            break
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                runningLoop.set(false)
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                try { rec?.close() } catch (_: Exception) {}
            }
        }.apply { start() }
    }

    private fun stopAudioLoop() {
        runningLoop.set(false)
        try { workerThread?.join(400) } catch (_: Exception) {}
        workerThread = null
    }

    private fun wakeMainApp() {
        val launch = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            putExtra(EXTRA_WAKE, true)
        }
        startActivity(launch)
    }
}
