package com.jarvis.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

class JarvisTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val prefs = Prefs(this)
        if (JarvisWakeService.isRunning) {
            prefs.bgWakeEnabled = false
            stopService(Intent(this, JarvisWakeService::class.java))
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            prefs.bgWakeEnabled = true
            val svc = Intent(this, JarvisWakeService::class.java).setAction(JarvisWakeService.ACTION_RESUME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        }
        updateTile()
    }

    private fun updateTile() {
        qsTile?.apply {
            state = if (JarvisWakeService.isRunning) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            label = "J.A.R.V.I.S."
            updateTile()
        }
    }
}
