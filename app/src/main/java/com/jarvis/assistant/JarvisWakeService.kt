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
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class JarvisWakeService : Service() {
    companion object {
        const val CHANNEL_ID = "jarvis_standby_channel"
        const val EXTRA_WAKE = "extra_wake"
        const val ACTION_PAUSE = "com.jarvis.assistant.PAUSE_WAKE"
        const val ACTION_RESUME = "com.jarvis.assistant.RESUME_WAKE"
        private const val GRAMMAR = """["hello jarvis","hey jarvis","hi jarvis","ok jarvis","[unk]"]"""
        @Volatile var isMainActive = false
        @Volatile var isRunning = false
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var audioManager: AudioManager
    private lateinit var prefs: Prefs
    private lateinit var phone: PhoneController
    private lateinit var gemini: GeminiClient
    private lateinit var speaker: VoiceSpeaker

    private val runningLoop = AtomicBoolean(false)
    private val inBgDialog = AtomicBoolean(false)
    private val pausedByOtherApp = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var voskModel: Model? = null
    private var spkModel: SpeakerModel? = null

    private val recCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            val inCall = audioManager.mode == AudioManager.MODE_IN_CALL ||
                audioManager.mode == AudioManager.MODE_IN_COMMUNICATION
            val silenced = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                (configs?.any { it.isClientSilenced } == true)
            if (inCall || silenced) {
                pausedByOtherApp.set(true)
                inBgDialog.set(false)
                stopAudioLoop()
            } else if (pausedByOtherApp.getAndSet(false)) {
                mainHandler.postDelayed({ if (!isMainActive && !inBgDialog.get()) startAudioLoop() }, 1800)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        prefs = Prefs(this)
        phone = PhoneController(this)
        gemini = GeminiClient(prefs)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.registerAudioRecordingCallback(recCallback, mainHandler)
        speaker = VoiceSpeaker(this, prefs)
        startForegroundNotification("Preparing offline wake engine...")
        Thread { initModelAndStart() }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                inBgDialog.set(false)
                speaker.stop()
                stopAudioLoop()
            }
            ACTION_RESUME -> if (!isMainActive && !inBgDialog.get()) startAudioLoop()
            else -> if (!isMainActive && !inBgDialog.get() && voskModel != null) startAudioLoop()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        inBgDialog.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        try { audioManager.unregisterAudioRecordingCallback(recCallback) } catch (_: Exception) {}
        stopAudioLoop()
        try { speaker.shutdown() } catch (_: Exception) {}
        try { spkModel?.close() } catch (_: Exception) {}
        try { voskModel?.close() } catch (_: Exception) {}
        spkModel = null
        voskModel = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun standbyStatus(): String =
        if (prefs.voiceLockEnabled && prefs.voicePrint.isNotEmpty()) {
            "Standby • Voice Lock Active"
        } else {
            "Standby • Say Hello Jarvis"
        }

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

    private fun speakBg(text: String, nextAction: String) {
        speaker.speak(text = text, onDone = {
            when (nextAction) {
                "BG_LISTEN" -> mainHandler.postDelayed({ Thread { captureAndAnswer(isFollowUp = false) }.start() }, 250)
                "BG_FOLLOWUP" -> mainHandler.postDelayed({ Thread { captureAndAnswer(isFollowUp = true) }.start() }, 300)
                else -> {
                    inBgDialog.set(false)
                    mainHandler.postDelayed({
                        startForegroundNotification(standbyStatus())
                        if (!isMainActive) startAudioLoop()
                    }, 450)
                }
            }
        })
    }

    private fun initModelAndStart() {
        try {
            val modelDir = SpeakerVerifier.ensureAsrModelReady(this) { msg ->
                mainHandler.post { startForegroundNotification(msg) }
            }
            voskModel = Model(modelDir.absolutePath)
            if (prefs.voiceLockEnabled && prefs.voicePrint.isNotEmpty()) {
                try {
                    val spkDir = SpeakerVerifier.ensureSpkModelReady(this) { msg ->
                        mainHandler.post { startForegroundNotification(msg) }
                    }
                    spkModel = SpeakerModel(spkDir.absolutePath)
                } catch (_: Exception) {
                    spkModel = null
                }
            }
            mainHandler.post {
                startForegroundNotification(standbyStatus())
                if (!isMainActive) startAudioLoop()
            }
        } catch (e: Exception) {
            mainHandler.post {
                startForegroundNotification("Wake model error: ${e.message ?: "check internet"}")
            }
        }
    }

    private fun containsWakePhrase(low: String): Boolean =
        low.contains("hello jarvis") || low.contains("hey jarvis") || low.contains("hi jarvis") || low.contains("ok jarvis")

    private fun startAudioLoop() {
        if (isMainActive || inBgDialog.get() || pausedByOtherApp.get() || !prefs.bgWakeEnabled) return
        val model = voskModel ?: return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!runningLoop.compareAndSet(false, true)) return

        workerThread = Thread {
            var recorder: AudioRecord? = null
            var rec: Recognizer? = null
            var needRecover = false
            try {
                val savedPrint = if (prefs.voiceLockEnabled) SpeakerVerifier.parseSavedPrint(prefs.voicePrint) else null
                if (savedPrint != null && spkModel == null) {
                    try {
                        val spkDir = SpeakerVerifier.ensureSpkModelReady(this)
                        spkModel = SpeakerModel(spkDir.absolutePath)
                    } catch (_: Exception) {}
                }
                val activeSpk = spkModel
                val useVoiceLock = savedPrint != null && activeSpk != null
                val threshold = prefs.voiceThreshold

                val sampleRate = 16000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf * 2
                )
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    runningLoop.set(false)
                    mainHandler.postDelayed({ if (!isMainActive && !inBgDialog.get()) startAudioLoop() }, 2500)
                    return@Thread
                }
                rec = Recognizer(model, sampleRate.toFloat(), GRAMMAR)
                if (useVoiceLock) {
                    rec.setSpeakerModel(activeSpk!!)
                }
                val buf = ShortArray(2048)
                var partialWakeAt = 0L
                recorder.startRecording()

                while (runningLoop.get() && !isMainActive && !pausedByOtherApp.get()) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read < 0) {
                        needRecover = true
                        break
                    }
                    if (read > 0) {
                        val isFinal = rec.acceptWaveForm(buf, read)
                        if (!useVoiceLock) {
                            val json = if (isFinal) rec.result else rec.partialResult
                            if (containsWakePhrase(json.lowercase())) {
                                triggerWake()
                                break
                            }
                        } else {
                            if (isFinal) {
                                val resJson = rec.result
                                partialWakeAt = 0L
                                if (containsWakePhrase(resJson.lowercase()) &&
                                    SpeakerVerifier.matchesSavedVoice(resJson, savedPrint!!, threshold)
                                ) {
                                    triggerWake()
                                    break
                                }
                            } else {
                                val partialLow = rec.partialResult.lowercase()
                                if (containsWakePhrase(partialLow)) {
                                    if (partialWakeAt == 0L) {
                                        partialWakeAt = System.currentTimeMillis()
                                    } else if (System.currentTimeMillis() - partialWakeAt >= 850L) {
                                        val finalJson = rec.finalResult
                                        partialWakeAt = 0L
                                        if (containsWakePhrase(finalJson.lowercase()) &&
                                            SpeakerVerifier.matchesSavedVoice(finalJson, savedPrint!!, threshold)
                                        ) {
                                            triggerWake()
                                            break
                                        }
                                        rec.reset()
                                    }
                                } else {
                                    partialWakeAt = 0L
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                runningLoop.set(false)
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                try { rec?.close() } catch (_: Exception) {}
                if (needRecover && !isMainActive && !inBgDialog.get() && !pausedByOtherApp.get()) {
                    mainHandler.postDelayed({ startAudioLoop() }, 2200)
                }
            }
        }.apply { start() }
    }

    private fun triggerWake() {
        runningLoop.set(false)
        inBgDialog.set(true)
        mainHandler.post {
            startForegroundNotification("Wake heard • Listening...")
            speakBg("Yes, Sir?", "BG_LISTEN")
        }
    }

    private fun captureAndAnswer(isFollowUp: Boolean) {
        if (isMainActive || pausedByOtherApp.get() || !inBgDialog.get()) {
            inBgDialog.set(false)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            inBgDialog.set(false)
            return
        }

        mainHandler.post { startForegroundNotification("Listening for your command...") }
        val wav = recordSilenceStoppedWav(initialTimeoutMs = if (isFollowUp) 4200L else 5500L)
        if (wav == null || isMainActive || pausedByOtherApp.get()) {
            inBgDialog.set(false)
            mainHandler.post {
                startForegroundNotification(standbyStatus())
                if (!isMainActive) startAudioLoop()
            }
            return
        }

        mainHandler.post { startForegroundNotification("Thinking...") }
        val r = gemini.askAudio(wav)
        executeBackgroundReply(r)
    }

    private fun recordSilenceStoppedWav(initialTimeoutMs: Long): ByteArray? {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) return null

        val pcmOut = ByteArrayOutputStream()
        val buf = ShortArray(1600)
        var heardSpeech = false
        var silentMs = 0L
        var elapsedMs = 0L
        var noiseFloor = 150.0
        var calChunks = 0

        try {
            recorder.startRecording()
            while (inBgDialog.get() && !isMainActive && !pausedByOtherApp.get() && elapsedMs < 11000L) {
                val read = recorder.read(buf, 0, buf.size)
                if (read <= 0) continue
                val chunkMs = (read * 1000L) / sampleRate
                elapsedMs += chunkMs

                var sumSq = 0.0
                for (i in 0 until read) {
                    val v = buf[i].toInt()
                    sumSq += (v * v).toDouble()
                    pcmOut.write(v and 0xFF)
                    pcmOut.write((v shr 8) and 0xFF)
                }
                val rms = sqrt(sumSq / read)
                if (calChunks < 2) {
                    noiseFloor = (noiseFloor + rms) * 0.5
                    calChunks++
                    continue
                }
                val speechThresh = (noiseFloor * 1.7).coerceIn(180.0, 900.0)
                if (rms > speechThresh) {
                    heardSpeech = true
                    silentMs = 0L
                } else {
                    silentMs += chunkMs
                }

                if (!heardSpeech && elapsedMs >= initialTimeoutMs) return null
                if (heardSpeech && silentMs >= 1150L) break
            }
        } catch (_: Exception) {
            return null
        } finally {
            try { recorder.stop() } catch (_: Exception) {}
            try { recorder.release() } catch (_: Exception) {}
        }

        if (!heardSpeech || pcmOut.size() < 3200) return null
        return wrapPcmAsWav(pcmOut.toByteArray(), sampleRate)
    }

    private fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val totalDataLen = pcm.size + 36
        val byteRate = sampleRate * 2
        val header = ByteArray(44)
        header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
        header[4] = (totalDataLen and 0xff).toByte(); header[5] = ((totalDataLen shr 8) and 0xff).toByte()
        header[6] = ((totalDataLen shr 16) and 0xff).toByte(); header[7] = ((totalDataLen shr 24) and 0xff).toByte()
        header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
        header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
        header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0
        header[20] = 1; header[21] = 0; header[22] = 1; header[23] = 0
        header[24] = (sampleRate and 0xff).toByte(); header[25] = ((sampleRate shr 8) and 0xff).toByte()
        header[26] = ((sampleRate shr 16) and 0xff).toByte(); header[27] = ((sampleRate shr 24) and 0xff).toByte()
        header[28] = (byteRate and 0xff).toByte(); header[29] = ((byteRate shr 8) and 0xff).toByte()
        header[30] = ((byteRate shr 16) and 0xff).toByte(); header[31] = ((byteRate shr 24) and 0xff).toByte()
        header[32] = 2; header[33] = 0; header[34] = 16; header[35] = 0
        header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
        header[40] = (pcm.size and 0xff).toByte(); header[41] = ((pcm.size shr 8) and 0xff).toByte()
        header[42] = ((pcm.size shr 16) and 0xff).toByte(); header[43] = ((pcm.size shr 24) and 0xff).toByte()
        val out = ByteArray(44 + pcm.size)
        System.arraycopy(header, 0, out, 0, 44)
        System.arraycopy(pcm, 0, out, 44, pcm.size)
        return out
    }

    private fun executeBackgroundReply(r: JarvisReply) {
        val lowT = r.transcript.lowercase().replace(Regex("[^a-z0-9\\s:]"), " ").replace(Regex("\\s+"), " ").trim()
        if (r.action == "standby" || lowT.contains("standby") || lowT.contains("stand by") || lowT.contains("go to sleep")) {
            mainHandler.post { speakBg("Standing by, Sir.", "BG_STANDBY") }
            return
        }
        if (r.action == "open_jarvis" || lowT == "open jarvis" || lowT == "show jarvis") {
            inBgDialog.set(false)
            mainHandler.post { wakeMainApp() }
            return
        }

        var act = r.action
        var tgt = r.target
        if (act == "none" || act.isEmpty()) {
            when {
                lowT.contains("open ") -> { act = "open_app"; tgt = lowT.substringAfter("open ").trim() }
                lowT.contains("launch ") -> { act = "open_app"; tgt = lowT.substringAfter("launch ").trim() }
                lowT.contains("call ") -> { act = "call"; tgt = lowT.substringAfter("call ").trim() }
                lowT.contains("flashlight on") || lowT.contains("torch on") -> act = "torch_on"
                lowT.contains("flashlight off") || lowT.contains("torch off") -> act = "torch_off"
                lowT.contains("clear") && lowT.contains("notification") -> act = "clear_notifications"
                lowT.contains("notification") -> act = "notifications"
                lowT.contains("volume up") -> act = "vol_up"
                lowT.contains("volume down") -> act = "vol_down"
                lowT.contains("mute") -> act = "vol_mute"
                lowT.contains("unlock") && (lowT.contains("phone") || lowT.contains("screen")) -> act = "unlock_phone"
                lowT.contains("wake") && lowT.contains("screen") -> act = "unlock_phone"
                lowT.contains("lock") && (lowT.contains("phone") || lowT.contains("screen")) -> act = "lock_phone"
                lowT.contains("morning briefing") || lowT.contains("daily briefing") -> act = "morning_briefing"
                lowT.contains("battery") || lowT.contains("system status") -> act = "battery"
                lowT.contains("focus mode") -> act = "focus_mode"
                lowT.contains("cancel timer") -> act = "cancel_timer"
            }
        }

        val (spoken, nextMode) = when (act) {
            "open_app" -> phone.openApp(tgt, fromBackground = true) to "BG_STANDBY"
            "call" -> phone.callContact(tgt) to "BG_STANDBY"
            "torch_on" -> phone.setFlashlight(true) to "BG_FOLLOWUP"
            "torch_off" -> phone.setFlashlight(false) to "BG_FOLLOWUP"
            "vol_up" -> phone.adjustVolume("up") to "BG_FOLLOWUP"
            "vol_down" -> phone.adjustVolume("down") to "BG_FOLLOWUP"
            "vol_mute" -> phone.adjustVolume("mute") to "BG_FOLLOWUP"
            "vol_max" -> phone.adjustVolume("max") to "BG_FOLLOWUP"
            "notifications" -> JarvisNotificationService.getSummary() to "BG_FOLLOWUP"
            "clear_notifications" -> JarvisNotificationService.clearAll() to "BG_FOLLOWUP"
            "good_night" -> phone.setGoodNightAlarms() to "BG_STANDBY"
            "youtube" -> phone.playYouTube(tgt) to "BG_STANDBY"
            "alarm" -> {
                val parts = tgt.split(":")
                val h = parts.getOrNull(0)?.toIntOrNull() ?: 7
                val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
                phone.setAlarm(h, m) to "BG_FOLLOWUP"
            }
            "weather" -> phone.getWeatherKolkata() to "BG_FOLLOWUP"
            "lock_phone" -> phone.lockPhone() to "BG_STANDBY"
            "unlock_phone" -> phone.wakeScreen() to "BG_FOLLOWUP"
            "morning_briefing" -> phone.getMorningBriefing() to "BG_FOLLOWUP"
            "battery" -> phone.getBatteryStatus() to "BG_FOLLOWUP"
            "whatsapp" -> phone.sendWhatsApp(tgt) to "BG_STANDBY"
            "focus_mode" -> {
                phone.adjustVolume("mute")
                phone.startTimer(1500, "Focus mode") {
                    mainHandler.post { speakBg("Focus session complete, Sir.", "BG_STANDBY") }
                } to "BG_STANDBY"
            }
            "timer" -> {
                val secs = tgt.toIntOrNull() ?: 300
                phone.startTimer(secs, "Timer") {
                    mainHandler.post { speakBg("Your timer is complete, Sir.", "BG_STANDBY") }
                } to "BG_FOLLOWUP"
            }
            "cancel_timer" -> phone.cancelTimer() to "BG_FOLLOWUP"
            else -> r.reply to "BG_FOLLOWUP"
        }

        mainHandler.post { speakBg(spoken, nextMode) }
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
