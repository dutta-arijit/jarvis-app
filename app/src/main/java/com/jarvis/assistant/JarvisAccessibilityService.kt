package com.jarvis.assistant

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.view.accessibility.AccessibilityEvent

class JarvisAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null

        fun lockScreen(): String {
            val svc = instance
                ?: return "Please enable Jarvis Lock Service under Accessibility in settings, Sir."
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val ok = svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                if (ok) "Locking your phone now, Sir." else "I could not lock the screen, Sir."
            } else {
                "Screen locking requires Android 9 or newer, Sir."
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }
}
