package com.jarvis.assistant

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class JarvisNotificationService : NotificationListenerService() {
    companion object {
        @Volatile
        var instance: JarvisNotificationService? = null

        fun getSummary(): String {
            val svc = instance ?: return "Notification access is not enabled yet, Sir. Please enable it in Settings."
            val list: Array<StatusBarNotification> = try {
                svc.activeNotifications ?: emptyArray()
            } catch (_: Exception) {
                emptyArray()
            }
            val items = mutableListOf<String>()
            for (sbn in list) {
                if (sbn.packageName == "com.jarvis.assistant") continue
                val extras = sbn.notification.extras
                val title = extras.getCharSequence("android.title")?.toString()?.trim().orEmpty()
                val text = extras.getCharSequence("android.text")?.toString()?.trim().orEmpty()
                if (title.isNotEmpty() || text.isNotEmpty()) {
                    val app = sbn.packageName.substringAfterLast('.')
                    items.add("$app: $title ${if (text.isNotEmpty()) "- $text" else ""}".trim())
                }
                if (items.size >= 5) break
            }
            if (items.isEmpty()) return "You have no unread notifications, Sir."
            return "You have ${items.size} recent notifications, Sir. " + items.joinToString(". ")
        }

        fun clearAll(): String {
            val svc = instance ?: return "Notification access is not enabled yet, Sir."
            return try {
                svc.cancelAllNotifications()
                "All notifications have been cleared, Sir."
            } catch (_: Exception) {
                "I could not clear notifications, Sir."
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instance = null
    }
}
