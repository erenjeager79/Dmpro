package com.dmpro.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import ir.amirab.downloader.downloaditem.DownloadStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel // SpeedPass2 S6
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service: keeps downloads alive with an honest aggregate status.
 * Holds a partial wake lock + WiFi lock while downloads run — without them
 * Android's power saving throttles the radio when the screen turns off and
 * big downloads silently decay in speed.
 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var loopRunning = false // SpeedPass2 S6: one polling loop per service, not per start

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel("dmpro-dl", "Downloads", NotificationManager.IMPORTANCE_LOW)
            )
        }
        startForeground(1, buildNotification("Working…"))
        acquireLocks()
        // SpeedPass2 S6: onStartCommand fires on EVERY startService() call
        // (i.e. every download start) — without this guard each call added
        // another permanent polling loop.
        if (loopRunning) return START_STICKY
        loopRunning = true
        scope.launch {
            var lastText = ""
            while (true) {
                val items = runCatching { EngineRepo.dlDb.getAll() }.getOrDefault(emptyList())
                val active = items.count {
                    it.status == DownloadStatus.Downloading || it.status == DownloadStatus.Added
                } + StreamJobRegistry.activeCount() + StreamJobRegistry.queuedCount()
                if (active == 0) {
                    loopRunning = false
                    releaseLocks()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    break
                }
                val text = "$active downloading"
                if (text != lastText) {
                    lastText = text
                    nm.notify(1, buildNotification(text))
                }
                delay(2000) // SpeedPass2 S6: was 1000 — the notification does not need 1Hz
            }
        }
        return START_STICKY
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dmpro:download").apply {
                setReferenceCounted(false)
                acquire(12 * 60 * 60 * 1000L) // safety timeout: 12 h
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "dmpro:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        wifiLock = null
    }

    override fun onDestroy() {
        loopRunning = false
        scope.cancel()
        releaseLocks()
        super.onDestroy()
    }

    private fun buildNotification(text: String): android.app.Notification {
        val pauseIntent = android.app.PendingIntent.getBroadcast(
            this, 1, Intent(this, NotificationActions::class.java).setAction("com.dmpro.app.PAUSE_ALL"),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val resumeIntent = android.app.PendingIntent.getBroadcast(
            this, 2, Intent(this, NotificationActions::class.java).setAction("com.dmpro.app.RESUME_ALL"),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, "dmpro-dl")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("DMPro")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(0, "Pause all", pauseIntent)
            .addAction(0, "Resume all", resumeIntent)
            .build()
    }
}




