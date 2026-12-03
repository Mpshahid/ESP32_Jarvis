package com.jarvis.tab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Keeps Sofia able to hear "Hey Sofia" while another app is on the Tab's screen. Android lets an app use the microphone
 * from the background only through a foreground service of type "microphone", started while the app is on screen, and
 * it must show a notification. The listening itself stays in MainActivity (same process): this service only holds that
 * right. Tapping its notification brings Sofia back.
 */
class ListenService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Listening for “Hey Sofia”", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Sofia can hear her wake word with another app on screen"; setShowBadge(false)
            })
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Sofia is listening")
            .setContentText("Say “Hey Sofia”, even with another app open. Tap to open Sofia.")
            .setContentIntent(open).setOngoing(true).setShowWhen(false)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(ID, n)
        }.onFailure { Log.w("Jarvis", "listening service couldn't start: ${it.message}"); stopSelf() }
        return START_NOT_STICKY                       // if the app dies, it starts this again when she is back on screen
    }

    companion object {
        private const val CHANNEL = "listening"
        private const val ID = 7

        /** Only while Sofia is on screen: Android refuses a microphone service started from the background. */
        fun start(c: Context) = runCatching { c.startForegroundService(Intent(c, ListenService::class.java)) }
            .onFailure { Log.w("Jarvis", "listening service not allowed now: ${it.message}") }

        fun stop(c: Context) { runCatching { c.stopService(Intent(c, ListenService::class.java)) } }
    }
}
