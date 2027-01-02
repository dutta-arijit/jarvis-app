package com.jarvis.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private lateinit var prefs: Prefs
    private lateinit var phone: PhoneController
    private lateinit var gemini: GeminiClient
    private lateinit var speaker: VoiceSpeaker
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var isListening = false
    private var pendingCommandHandled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemUI()

        prefs = Prefs(this)
        phone = PhoneController(this)
        gemini = GeminiClient(prefs)
        speaker = VoiceSpeaker(this, prefs) {
            ttsReady = true
            if (prefs.apiKey.isNotEmpty()) {
                val fromWake = intent?.getBooleanExtra(JarvisWakeService.EXTRA_WAKE, false) == true
                intent?.removeExtra(JarvisWakeService.EXTRA_WAKE)
                speak(if (fromWake) "Yes, Sir. What can I do for you?" else "Online, Sir.", listenAfter = true)
            }
        }

        webView = WebView(this).apply {
            setBackgroundColor(0xFF000000.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            addJavascriptInterface(OrbBridge(), "AndroidBridge")
            loadUrl("file:///android_asset/orb.html")
        }
        setContentView(webView)

        requestNeededPermissions()
        if (prefs.apiKey.isEmpty()) {
            mainHandler.postDelayed({ showSettingsDialog() }, 700)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(JarvisWakeService.EXTRA_WAKE, false)) {
            speak("Yes, Sir. What can I do for you?", listenAfter = true)
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemUI()
        webView.onResume()
        webView.resumeTimers()
        JarvisWakeService.isMainActive = true
        stopServiceIfNeededForMic()
        if (ttsReady && prefs.apiKey.isNotEmpty()) {
            val fromWake = intent?.getBooleanExtra(JarvisWakeService.EXTRA_WAKE, false) == true
            intent?.removeExtra(JarvisWakeService.EXTRA_WAKE)
            val greet = if (fromWake) "Yes, Sir. What can I do for you?" else "Online, Sir."
            speak(greet, listenAfter = true)
        }
    }

    override fun onPause() {
        super.onPause()
        stopListening()
        webView.onPause()
        webView.pauseTimers()
        JarvisWakeService.isMainActive = false
        if (prefs.bgWakeEnabled && hasMicPermission()) {
            startWakeService()
        }
    }

    override fun onDestroy() {
        stopListening()
        speaker.shutdown()
        super.onDestroy()
    }

    private fun speak(text: String, listenAfter: Boolean = false, standbyAfter: Boolean = false) {
        stopListening()
        speaker.speak(
            text = text,
            onStart = { setOrbState("speaking") },
            onDone = {
                setOrbState("idle")
                if (standbyAfter) {
                    enterStandby()
                } else if (listenAfter && JarvisWakeService.isMainActive) {
                    startListening()
                }
            }
        )
    }

    private fun startListening() {
        if (!hasMicPermission() || isListening) return
        stopListening()
        pendingCommandHandled = false
        setOrbState("listening")

        try {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { isListening = true }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {
                        val lvl = ((rmsdB + 2f) / 12f).coerceIn(0.1f, 1.0f)
                        setOrbLevel(lvl)
                    }
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { isListening = false }
                    override fun onError(error: Int) {
                        isListening = false
                        setOrbState("idle")
                        if (!pendingCommandHandled && JarvisWakeService.isMainActive) {
                            mainHandler.postDelayed({ startListening() }, 900)
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                        val low = text.lowercase()
                        if (!pendingCommandHandled && low.endsWith("jarvis") && low.length > 7) {
                            val clean = text.replace(Regex("(?i)\\bjarvis\\b[.!?]*$"), "").trim()
                            if (clean.isNotEmpty()) {
                                pendingCommandHandled = true
                                stopListening()
                                handleCommand(clean)
                            }
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        isListening = false
                        if (pendingCommandHandled) return
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            pendingCommandHandled = true
                            handleCommand(text)
                        } else if (JarvisWakeService.isMainActive) {
                            mainHandler.postDelayed({ startListening() }, 500)
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            isListening = true
            recognizer?.startListening(intent)
        } catch (_: Exception) {
            isListening = false
            setOrbState("idle")
        }
    }

    private fun stopListening() {
        isListening = false
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {}
        recognizer = null
    }

    private fun handleCommand(raw: String) {
        val cleaned = raw.replace(Regex("(?i)^(hey|hello|hi|ok)\\s+jarvis[,\\s]*"), "")
            .replace(Regex("(?i)[,\\s]*jarvis[.!?]*$"), "")
            .trim()
        val low = cleaned.lowercase()

        if (low.isEmpty()) {
            speak("Yes, Sir. What can I do for you?", listenAfter = true)
            return
        }

        if (low.contains("standby") || low.contains("stand by") || low.contains("go to sleep")) {
            speak("Standing by, Sir.", standbyAfter = true)
            return
        }
        if (low == "stop" || low == "cancel" || low == "thank you" || low == "that's all") {
            speak("Very well, Sir.", standbyAfter = true)
            return
        }

        // Instant local fast-paths for zero latency
        if (low.startsWith("open ")) {
            val res = phone.openApp(cleaned.substring(5))
            speak(res, listenAfter = false)
            return
        }
        if (low.startsWith("call ") || low.startsWith("please call ")) {
            val target = cleaned.replace(Regex("(?i)^(please\\s+)?call\\s+"), "").trim()
            val res = phone.callContact(target)
            speak(res, listenAfter = false)
            return
        }
        if (low.contains("time") && (low.contains("what") || low == "time" || low.contains("tell me"))) {
            speak(phone.getCurrentTime(), listenAfter = true)
            return
        }
        if (low.contains("date") && (low.contains("what") || low.contains("today"))) {
            speak(phone.getCurrentDate(), listenAfter = true)
            return
        }
        if (low.contains("flashlight on") || low.contains("torch on")) {
            speak(phone.setFlashlight(true), listenAfter = true)
            return
        }
        if (low.contains("unlock") && (low.contains("phone") || low.contains("screen"))) {
            speak(phone.wakeScreen(), listenAfter = true)
            return
        }
        if (low.contains("lock") && (low.contains("phone") || low.contains("screen"))) {
            speak(phone.lockPhone(), standbyAfter = true)
            return
        }
        if (low.contains("flashlight off") || low.contains("torch off")) {
            speak(phone.setFlashlight(false), listenAfter = true)
            return
        }
        if (low.contains("clear") && low.contains("notification")) {
            speak(JarvisNotificationService.clearAll(), listenAfter = true)
            return
        }
        if (low.contains("notification")) {
            speak(JarvisNotificationService.getSummary(), listenAfter = true)
            return
        }

        setOrbState("thinking")
        scope.launch {
            val reply = withContext(Dispatchers.IO) { gemini.ask(cleaned) }
            executeGeminiAction(reply)
        }
    }

    private fun executeGeminiAction(r: JarvisReply) {
        when (r.action) {
            "standby" -> speak("Standing by, Sir.", standbyAfter = true)
            "open_app" -> speak(phone.openApp(r.target), listenAfter = false)
            "call" -> speak(phone.callContact(r.target), listenAfter = false)
            "torch_on" -> speak(phone.setFlashlight(true), listenAfter = true)
            "torch_off" -> speak(phone.setFlashlight(false), listenAfter = true)
            "vol_up" -> speak(phone.adjustVolume("up"), listenAfter = true)
            "vol_down" -> speak(phone.adjustVolume("down"), listenAfter = true)
            "vol_mute" -> speak(phone.adjustVolume("mute"), listenAfter = true)
            "vol_max" -> speak(phone.adjustVolume("max"), listenAfter = true)
            "notifications" -> speak(JarvisNotificationService.getSummary(), listenAfter = true)
            "clear_notifications" -> speak(JarvisNotificationService.clearAll(), listenAfter = true)
            "good_night" -> speak(phone.setGoodNightAlarms(), standbyAfter = true)
            "youtube" -> speak(phone.playYouTube(r.target), listenAfter = false)
            "alarm" -> {
                val parts = r.target.split(":")
                val h = parts.getOrNull(0)?.toIntOrNull() ?: 7
                val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
                speak(phone.setAlarm(h, m), listenAfter = true)
            }
            "lock_phone" -> speak(phone.lockPhone(), standbyAfter = true)
            "unlock_phone" -> speak(phone.wakeScreen(), listenAfter = true)
            "battery" -> speak(phone.getBatteryStatus(), listenAfter = true)
            "whatsapp" -> speak(phone.sendWhatsApp(r.target), listenAfter = false)
            "cancel_timer" -> speak(phone.cancelTimer(), listenAfter = true)
            "focus_mode" -> {
                phone.adjustVolume("mute")
                val msg = phone.startTimer(1500, "Focus mode") {
                    mainHandler.post { speak("Focus session complete, Sir.", listenAfter = true) }
                }
                speak(msg, standbyAfter = true)
            }
            "timer" -> {
                val secs = r.target.toIntOrNull() ?: 300
                val msg = phone.startTimer(secs, "Timer") {
                    mainHandler.post { speak("Your timer is complete, Sir.", listenAfter = true) }
                }
                speak(msg, listenAfter = true)
            }
            "morning_briefing" -> {
                scope.launch {
                    val b = withContext(Dispatchers.IO) { phone.getMorningBriefing() }
                    speak(b, listenAfter = true)
                }
            }
            "weather" -> {
                scope.launch {
                    val w = withContext(Dispatchers.IO) { phone.getWeatherKolkata() }
                    speak(w, listenAfter = true)
                }
            }
            else -> speak(r.reply, listenAfter = true)
        }
    }

    private fun enterStandby() {
        stopListening()
        webView.onPause()
        webView.pauseTimers()
        JarvisWakeService.isMainActive = false
        if (prefs.bgWakeEnabled && hasMicPermission()) {
            startWakeService()
        }
        moveTaskToBack(true)
    }

    private fun startWakeService() {
        val intent = Intent(this, JarvisWakeService::class.java).setAction(JarvisWakeService.ACTION_RESUME)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopServiceIfNeededForMic() {
        if (JarvisWakeService.isRunning) {
            startService(Intent(this, JarvisWakeService::class.java).setAction(JarvisWakeService.ACTION_PAUSE))
        }
    }

    private fun setOrbState(s: String) {
        mainHandler.post { webView.evaluateJavascript("window.setOrbState && window.setOrbState('$s')", null) }
    }

    private fun setOrbLevel(v: Float) {
        mainHandler.post { webView.evaluateJavascript("window.setOrbLevel && window.setOrbLevel($v)", null) }
    }

    inner class OrbBridge {
        @JavascriptInterface
        fun onOrbTap() {
            mainHandler.post {
                speaker.stop()
                startListening()
            }
        }

        @JavascriptInterface
        fun onOrbLongPress() {
            mainHandler.post { showSettingsDialog() }
        }
    }

    private fun startVoiceEnrollment() {
        if (!hasMicPermission()) {
            Toast.makeText(this, "Microphone permission required", Toast.LENGTH_SHORT).show()
            requestNeededPermissions()
            return
        }
        stopListening()
        speaker.stop()
        val cancelled = AtomicBoolean(false)
        val dlg = AlertDialog.Builder(this)
            .setTitle("Voice Lock Setup")
            .setMessage("Preparing offline voice biometric model...")
            .setCancelable(false)
            .setNegativeButton("Cancel") { d, _ ->
                cancelled.set(true)
                d.dismiss()
                startListening()
            }
            .show()

        SpeakerVerifier.enrollThreeSamples(
            ctx = this,
            cancelled = cancelled,
            onStatus = { status ->
                mainHandler.post { if (!cancelled.get()) dlg.setMessage(status) }
            },
            onComplete = { ok, msg ->
                mainHandler.post {
                    if (dlg.isShowing) dlg.dismiss()
                    if (!cancelled.get()) {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        if (ok) {
                            speak("Voice biometric profile saved, Sir. Only your voice will wake me now.", listenAfter = true)
                        } else {
                            startListening()
                        }
                    }
                }
            }
        )
    }

    private fun showSettingsDialog() {
        stopListening()
        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }
        scroll.addView(box)

        val keyInput = EditText(this).apply {
            hint = "Paste Gemini API Key"
            setText(prefs.apiKey)
        }
        val elevenKeyInput = EditText(this).apply {
            hint = "ElevenLabs API Key (optional, sk_...)"
            setText(prefs.elevenKey)
        }
        val elevenVoiceInput = EditText(this).apply {
            hint = "ElevenLabs Voice ID (default: Daniel)"
            setText(prefs.elevenVoiceId)
        }
        val ownerInput = EditText(this).apply {
            hint = "Owner Name (e.g. Arijit Dutta)"
            setText(prefs.ownerName)
        }
        val bgCheck = CheckBox(this).apply {
            text = "Background \"Hello Jarvis\" Standby Service"
            isChecked = prefs.bgWakeEnabled
        }
        val voiceLockCheck = CheckBox(this).apply {
            text = "Only My Voice (Speaker Lock)"
            isChecked = prefs.voiceLockEnabled && prefs.voicePrint.isNotEmpty()
        }
        val overlayBtn = Button(this).apply {
            text = "1. Allow Display Over Other Apps"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        val notifBtn = Button(this).apply {
            text = "2. Allow Notification Access (Read/Clear)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
        val batBtn = Button(this).apply {
            text = "3. Allow Unrestricted Battery"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            }
        }
        val lockBtn = Button(this).apply {
            text = "4. Allow Screen Lock (Accessibility)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        var settingsDialog: AlertDialog? = null
        val enrollBtn = Button(this).apply {
            text = if (prefs.voicePrint.isNotEmpty()) "5. Re-Enroll My Voice (Enrolled ✓)" else "5. Enroll My Voice (3x)"
            setOnClickListener {
                settingsDialog?.dismiss()
                startVoiceEnrollment()
            }
        }

        box.addView(keyInput)
        box.addView(elevenKeyInput)
        box.addView(elevenVoiceInput)
        box.addView(ownerInput)
        box.addView(bgCheck)
        box.addView(voiceLockCheck)
        box.addView(overlayBtn)
        box.addView(notifBtn)
        box.addView(batBtn)
        box.addView(lockBtn)
        box.addView(enrollBtn)

        settingsDialog = AlertDialog.Builder(this)
            .setTitle("J.A.R.V.I.S. Control Panel")
            .setView(scroll)
            .setPositiveButton("Save") { _, _ ->
                prefs.apiKey = keyInput.text.toString()
                prefs.elevenKey = elevenKeyInput.text.toString()
                prefs.elevenVoiceId = elevenVoiceInput.text.toString()
                prefs.ownerName = ownerInput.text.toString()
                prefs.bgWakeEnabled = bgCheck.isChecked
                if (voiceLockCheck.isChecked && prefs.voicePrint.isEmpty()) {
                    prefs.voiceLockEnabled = false
                    Toast.makeText(this, "Tap '5. Enroll My Voice (3x)' first to activate Voice Lock.", Toast.LENGTH_LONG).show()
                } else {
                    prefs.voiceLockEnabled = voiceLockCheck.isChecked
                }
                if (!prefs.bgWakeEnabled) stopService(Intent(this, JarvisWakeService::class.java))
                speak("Settings updated, Sir.", listenAfter = true)
            }
            .setNegativeButton("Close") { _, _ -> startListening() }
            .show()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1001)
        }
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUI() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
    }
}
