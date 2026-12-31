package com.jarvis.assistant

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

class PhoneController(private val ctx: Context) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private var cachedWeather: String? = null
    private var weatherTs: Long = 0L

    private val pkgAliases = mapOf(
        "whatsapp" to "com.whatsapp",
        "gemini" to "com.google.android.apps.bard",
        "youtube" to "com.google.android.youtube",
        "instagram" to "com.instagram.android",
        "insta" to "com.instagram.android",
        "chatgpt" to "com.openai.chatgpt",
        "chrome" to "com.android.chrome",
        "maps" to "com.google.android.apps.maps",
        "google maps" to "com.google.android.apps.maps",
        "gmail" to "com.google.android.gm",
        "spotify" to "com.spotify.music",
        "settings" to "com.android.settings",
        "camera" to "com.android.camera",
        "telegram" to "org.telegram.messenger",
        "facebook" to "com.facebook.katana"
    )

    fun openApp(rawName: String, fromBackground: Boolean = false): String {
        val q = rawName.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\b(the|app|application|please|my|jarvis)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (q.isEmpty()) return "Which application would you like me to open, Sir?"
        if (fromBackground && !Settings.canDrawOverlays(ctx)) {
            return "Please allow Display over other apps for Jarvis in Android settings so I can open apps from the background, Sir."
        }
        val pm = ctx.packageManager

        pkgAliases[q]?.let { pkg ->
            pm.getLaunchIntentForPackage(pkg)?.let { intent ->
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                return "Opening ${rawName.trim()}, Sir."
            }
        }

        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = pm.queryIntentActivities(mainIntent, 0)
        var bestPkg: String? = null
        var bestLabel = rawName.trim()

        for (ri in apps) {
            val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
            val low = label.lowercase()
            if (low == q) {
                bestPkg = ri.activityInfo.packageName
                bestLabel = label
                break
            }
            if (low.contains(q) || q.contains(low)) {
                bestPkg = ri.activityInfo.packageName
                bestLabel = label
            }
        }

        if (bestPkg != null) {
            val launch = pm.getLaunchIntentForPackage(bestPkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(launch)
                return "Opening $bestLabel, Sir."
            }
        }
        return "I could not find $rawName installed on your phone, Sir."
    }

    fun callContact(rawTarget: String): String {
        val q = rawTarget.trim()
        if (q.isEmpty()) return "Who would you like me to call, Sir?"

        val digitsOnly = q.replace(Regex("[^0-9+]"), "")
        var phoneNumber: String? = if (digitsOnly.length >= 6) digitsOnly else null
        var matchedName = q

        if (phoneNumber == null) {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                return "Please grant Contacts permission so I can look up $q, Sir."
            }
            val cursor = ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )
            cursor?.use { c ->
                val lowQ = q.lowercase()
                var partialNum: String? = null
                var partialName: String? = null
                while (c.moveToNext()) {
                    val name = c.getString(0)?.trim().orEmpty()
                    val num = c.getString(1)?.trim().orEmpty()
                    val lowName = name.lowercase()
                    if (lowName == lowQ) {
                        phoneNumber = num
                        matchedName = name
                        break
                    }
                    if (partialNum == null && (lowName.contains(lowQ) || lowQ.contains(lowName))) {
                        partialNum = num
                        partialName = name
                    }
                }
                if (phoneNumber == null && partialNum != null) {
                    phoneNumber = partialNum
                    matchedName = partialName ?: q
                }
            }
        }

        val finalNum = phoneNumber ?: return "I could not find $q in your contacts, Sir."
        val hasCallPerm = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
        val intent = Intent(action, Uri.parse("tel:$finalNum")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
        return "Calling $matchedName now, Sir."
    }

    fun setFlashlight(on: Boolean): String {
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = cm.cameraIdList.firstOrNull() ?: return "No flashlight found, Sir."
            cm.setTorchMode(camId, on)
            if (on) "Flashlight enabled, Sir." else "Flashlight turned off, Sir."
        } catch (_: Exception) {
            "I could not toggle the flashlight, Sir."
        }
    }

    fun adjustVolume(mode: String): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return when (mode) {
            "up" -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (cur + max / 5).coerceAtMost(max), 0)
                "Volume increased, Sir."
            }
            "down" -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, (cur - max / 5).coerceAtLeast(0), 0)
                "Volume lowered, Sir."
            }
            "mute" -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                "Audio muted, Sir."
            }
            "max" -> {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
                "Volume set to maximum, Sir."
            }
            else -> "Volume adjusted, Sir."
        }
    }

    fun setAlarm(hour: Int, minute: Int, label: String = "J.A.R.V.I.S. Alarm"): String {
        return try {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                putExtra(AlarmClock.EXTRA_MESSAGE, label)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
            String.format("Alarm set for %02d:%02d, Sir.", hour, minute)
        } catch (_: Exception) {
            "I could not set the alarm, Sir."
        }
    }

    fun setGoodNightAlarms(baseHour: Int = 7, baseMin: Int = 0): String {
        for (i in 0..2) {
            val total = baseHour * 60 + baseMin + i * 5
            setAlarm((total / 60) % 24, total % 60, "Wake Up ${i + 1}")
        }
        return String.format("Good night, Sir. I have set three wake alarms starting at %02d:%02d.", baseHour, baseMin)
    }

    fun playYouTube(query: String): String {
        val q = query.trim()
        val intent = Intent(Intent.ACTION_SEARCH).apply {
            setPackage("com.google.android.youtube")
            putExtra("query", q)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(intent)
            "Searching YouTube for $q, Sir."
        } catch (_: Exception) {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(q)}")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(web)
            "Opening YouTube for $q, Sir."
        }
    }

    fun getWeatherKolkata(): String {
        val now = System.currentTimeMillis()
        if (cachedWeather != null && now - weatherTs < 600_000L) return cachedWeather!!
        return try {
            val url = "https://api.open-meteo.com/v1/forecast?latitude=22.495&longitude=88.385&current=temperature_2m&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=Asia%2FKolkata&forecast_days=1"
            val req = Request.Builder().url(url).build()
            http.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val j = JSONObject(body)
                val temp = j.getJSONObject("current").getDouble("temperature_2m").toInt()
                val daily = j.getJSONObject("daily")
                val hi = daily.getJSONArray("temperature_2m_max").getDouble(0).toInt()
                val lo = daily.getJSONArray("temperature_2m_min").getDouble(0).toInt()
                val rain = daily.getJSONArray("precipitation_probability_max").getInt(0)
                val out = "It is currently $temp degrees Celsius in Kolkata, with a high of $hi, a low of $lo, and a $rain percent chance of rain, Sir."
                cachedWeather = out
                weatherTs = now
                out
            }
        } catch (_: Exception) {
            "I could not fetch the Kolkata weather right now, Sir."
        }
    }

    fun lockPhone(): String = JarvisAccessibilityService.lockScreen()

    @Suppress("DEPRECATION")
    fun wakeScreen(): String {
        return try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "jarvis:wake_screen"
            )
            wl.acquire(4000L)
            "Waking your screen now, Sir."
        } catch (_: Exception) {
            "I could not wake the screen, Sir."
        }
    }

    fun getCurrentTime(): String {
        val t = SimpleDateFormat("h:mm a", Locale.US).format(Date())
        return "It is currently $t, Sir."
    }

    fun getCurrentDate(): String {
        val d = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).format(Date())
        return "Today is $d, Sir."
    }

    private val timerHandler = Handler(Looper.getMainLooper())
    private var activeTimer: Runnable? = null

    fun getBatteryStatus(): String {
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val charging = bm.isCharging
        val state = if (charging) "and currently charging" else "and running on battery"
        return "Battery is at $pct percent $state, Sir."
    }

    fun getMorningBriefing(): String {
        val t = SimpleDateFormat("h:mm a", Locale.US).format(Date())
        val d = SimpleDateFormat("EEEE, MMMM d", Locale.US).format(Date())
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val pct = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val weather = getWeatherKolkata().removeSuffix(" Sir.").removeSuffix(",")
        val notifs = JarvisNotificationService.getSummary()
        return "Good day, Sir. It is $t on $d. Battery is at $pct percent. $weather $notifs"
    }

    fun sendWhatsApp(rawTarget: String): String {
        val parts = rawTarget.split("|", limit = 2)
        val who = parts.getOrNull(0)?.trim().orEmpty()
        val msg = parts.getOrNull(1)?.trim().orEmpty()
        if (who.isEmpty()) return "Who would you like to message on WhatsApp, Sir?"

        var number: String? = who.replace(Regex("[^0-9+]"), "").takeIf { it.length >= 8 }
        var matchedName = who
        if (number == null && ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED) {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
                null, null, null
            )?.use { c ->
                val lowQ = who.lowercase()
                while (c.moveToNext()) {
                    val name = c.getString(0)?.trim().orEmpty()
                    val num = c.getString(1)?.trim().orEmpty()
                    if (name.lowercase() == lowQ || name.lowercase().contains(lowQ)) {
                        number = num
                        matchedName = name
                        break
                    }
                }
            }
        }
        val cleanNum = number?.replace(Regex("[^0-9]"), "").orEmpty()
        if (cleanNum.isEmpty()) return "I could not find $who in your contacts for WhatsApp, Sir."
        val fullNum = if (cleanNum.length == 10) "91$cleanNum" else cleanNum
        val url = "https://wa.me/$fullNum?text=${Uri.encode(msg)}"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(intent)
            "Opening WhatsApp chat with $matchedName, Sir."
        } catch (_: Exception) {
            val web = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            ctx.startActivity(web)
            "Opening WhatsApp for $matchedName, Sir."
        }
    }

    fun startTimer(seconds: Int, label: String, onFinished: () -> Unit): String {
        val sec = seconds.coerceIn(5, 7200)
        activeTimer?.let { timerHandler.removeCallbacks(it) }
        val r = Runnable {
            activeTimer = null
            onFinished()
        }
        activeTimer = r
        timerHandler.postDelayed(r, sec * 1000L)
        val mins = sec / 60
        val rem = sec % 60
        val desc = when {
            mins > 0 && rem > 0 -> "$mins minutes and $rem seconds"
            mins > 0 -> "$mins minutes"
            else -> "$rem seconds"
        }
        return "$label set for $desc, Sir."
    }

    fun cancelTimer(): String {
        val had = activeTimer != null
        activeTimer?.let { timerHandler.removeCallbacks(it) }
        activeTimer = null
        return if (had) "Timer cancelled, Sir." else "No active timer is running, Sir."
    }
}
