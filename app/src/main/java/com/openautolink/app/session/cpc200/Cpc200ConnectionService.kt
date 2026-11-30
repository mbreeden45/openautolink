// SPDX-License-Identifier: GPL-3.0-or-later
//
// Foreground service that keeps the CPC200 session's process alive while the screen is covered
// (reverse camera, GM overlays, another app). Types: connectedDevice + mediaPlayback, plus
// microphone once RECORD_AUDIO is granted (needed for the mic uplink while not in front).
package com.openautolink.app.session.cpc200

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
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.openautolink.app.ui.cpc200.Cpc200Activity

class Cpc200ConnectionService : Service() {
    companion object {
        private const val CHANNEL = "cpc200_connection"
        private const val NOTIFICATION_ID = 0xC200

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, Cpc200ConnectionService::class.java))
            } catch (t: Throwable) {
                Cpc200Session.log("[SERVICE] start failed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Cpc200Session.init(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "CarPlay dongle", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, Cpc200Activity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n: Notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("CarPlay dongle")
            .setContentText("Keeping the USB connection to the dongle")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        // Microphone type only once RECORD_AUDIO is granted. It must be (re)started while the
        // activity is visible, or Android silences capture for a background app.
        val micGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (micGranted) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        try {
            startForeground(NOTIFICATION_ID, n, types)
            Cpc200Session.log("[SERVICE] foreground connectedDevice|mediaPlayback${if (micGranted) "|microphone" else " (no microphone: permission not granted yet)"}")
        } catch (t: Throwable) {
            Cpc200Session.log("[SERVICE] startForeground($types) failed ${t.javaClass.simpleName}: ${t.message} - retrying as connectedDevice")
            runCatching { startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
        }
        Cpc200Session.ensureRunning("service")
        return START_STICKY
    }
}
