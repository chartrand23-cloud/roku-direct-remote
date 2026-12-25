package com.louchart.directremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

// v3.17: private listening as a foreground service (mediaPlayback)
// so it keeps playing with the screen off / locked. Before this
// the session was plain threads held by MainActivity: once the
// screen went off, Doze suspended the network, the RTCP
// keep-alives stopped, and the TV ended the stream within
// minutes. The service owns the PrivateListeningSession, holds
// a partial wake lock and a Wi-Fi lock for the session, and
// shows a persistent notification with a Stop action. It stops
// itself when the session ends on its own (TV ends the stream
// or it fails). The session protocol is untouched — see
// PrivateListening.kt.
class PrivateListeningService : Service() {

    companion object {
        const val ACTION_START = "com.louchart.directremote.PL_START"
        const val ACTION_STOP = "com.louchart.directremote.PL_STOP"

        // Broadcast the service sends when private-listening
        // state or status text changes, so MainActivity can
        // update its status line and the headphones button.
        const val ACTION_PL_STATUS = "com.louchart.directremote.PL_STATUS"
        const val EXTRA_PL_RUNNING = "pl_running"
        const val EXTRA_PL_STATUS = "pl_status"

        const val EXTRA_TV_IP = "tv_ip"
        const val EXTRA_PHONE_IP = "phone_ip"

        private const val NOTIF_ID = 1
        private const val CHANNEL_ID = "private_listening"

        // True while the service owns a live session. MainActivity
        // reads this in onResume to sync the headphones button.
        @Volatile var isRunning = false
            private set

        fun start(context: Context, tvIp: String, phoneIp: String) {
            val intent = Intent(context, PrivateListeningService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TV_IP, tvIp)
                putExtra(EXTRA_PHONE_IP, phoneIp)
            }
            context.startForegroundService(intent)
        }
    }

    private var session: PrivateListeningSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var notificationManager: NotificationManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSession("Private listening stopped.")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val tvIp = intent.getStringExtra(EXTRA_TV_IP)
                val phoneIp = intent.getStringExtra(EXTRA_PHONE_IP)
                if (tvIp.isNullOrEmpty() || phoneIp.isNullOrEmpty()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (session != null) return START_NOT_STICKY
                startSession(tvIp, phoneIp)
            }
        }
        return START_NOT_STICKY
    }

    private fun startSession(tvIp: String, phoneIp: String) {
        notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
        // Foreground within onStartCommand: startForegroundService
        // must be followed promptly or the system kills the app.
        // The 3-arg startForeground needs API 29+; minSdk is 26.
        val notification = buildNotification("Connecting to TV…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
        isRunning = true

        // Keep the CPU on and the Wi-Fi radio awake for the
        // session, so Doze cannot suspend the RTP / RTCP flow
        // while the screen is off. Both are released in
        // stopSession / onDestroy. (The locks die with the
        // process if the system kills it, so they cannot leak
        // past a kill.)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "RokuDirectRemote:PrivateListening"
        ).apply { acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // WIFI_MODE_FULL_LOW_LATENCY needs API 29+; below that
        // the (deprecated but working) WIFI_MODE_FULL.
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL
        }
        wifiLock = wm.createWifiLock(
            lockMode,
            "RokuDirectRemote:PrivateListening"
        ).apply { acquire() }

        val s = PrivateListeningSession(
            applicationContext, tvIp, phoneIp,
            { text ->
                // Runs on the session thread: refresh the
                // notification and tell the activity.
                try {
                    notificationManager?.notify(NOTIF_ID, buildNotification(text))
                } catch (e: Exception) {
                }
                broadcastStatus(text)
            },
            {
                // Session ended on its own (TV ended the stream
                // or it failed): stop the service, which also
                // turns the headphones button off.
                stopSession(null)
            }
        )
        session = s
        s.start()
        broadcastStatus("Private listening on")
    }

    private fun stopSession(statusText: String?) {
        val s = session
        session = null
        try {
            s?.stop()
        } catch (e: Exception) {
        }
        isRunning = false
        broadcastStatus(statusText)
        try {
            wifiLock?.release()
        } catch (e: Exception) {
        }
        wifiLock = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
        }
        wakeLock = null
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        // Belt and braces: if the system kills the service,
        // end the session too instead of leaving it streaming.
        val s = session
        session = null
        try {
            s?.stop()
        } catch (e: Exception) {
        }
        isRunning = false
        try {
            wifiLock?.release()
        } catch (e: Exception) {
        }
        wifiLock = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
        }
        wakeLock = null
        super.onDestroy()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Private listening",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows while TV audio plays on this phone"
        }
        notificationManager?.createNotificationChannel(channel)
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, PrivateListeningService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_headphones)
            .setContentTitle("Private listening")
            .setContentText(status)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun broadcastStatus(text: String?) {
        val intent = Intent(ACTION_PL_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_PL_RUNNING, isRunning)
            if (text != null) putExtra(EXTRA_PL_STATUS, text)
        }
        sendBroadcast(intent)
    }
}
