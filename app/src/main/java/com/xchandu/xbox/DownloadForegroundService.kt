package com.xchandu.xbox

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

class DownloadForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "xbox_dl_channel"
        private const val NOTIF_ID = 3101
        private const val ACT_UPDATE = "com.xchandu.xbox.DL_UPDATE"
        private const val ACT_STOP = "com.xchandu.xbox.DL_STOP"

        fun update(ctx: Context, title: String, pct: Int, status: String, activeCount: Int) {
            if (activeCount <= 0) {
                stop(ctx)
                return
            }
            val i = Intent(ctx.applicationContext, DownloadForegroundService::class.java).apply {
                action = ACT_UPDATE
                putExtra("title", title)
                putExtra("pct", pct)
                putExtra("status", status)
                putExtra("count", activeCount)
            }
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.applicationContext.startForegroundService(i)
                else ctx.applicationContext.startService(i)
            } catch (_: Exception) {}
        }

        fun stop(ctx: Context) {
            try {
                val i = Intent(ctx.applicationContext, DownloadForegroundService::class.java).apply {
                    action = ACT_STOP
                }
                ctx.applicationContext.startService(i)
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "Xbox Downloads", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACT_STOP) {
            stopClean()
            return START_NOT_STICKY
        }
        val title = intent.getStringExtra("title") ?: "Downloading..."
        val pct = intent.getIntExtra("pct", 0).coerceIn(0, 100)
        val status = intent.getStringExtra("status") ?: "Downloading"
        val count = intent.getIntExtra("count", 1)
        val header = if (count > 1) "$title (+${count - 1} more)" else title

        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
        else @Suppress("DEPRECATION") Notification.Builder(this)

        val notif = b.setContentTitle(header)
            .setContentText(status)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, pct, pct <= 0)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {}

        return START_NOT_STICKY
    }

    private fun stopClean() {
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        } catch (_: Exception) {}
        stopSelf()
    }
}
