package com.louchart.directremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * v3.36: sleep timer.
 *
 * A foreground service (same mediaPlayback pattern as the
 * lock-screen controls) counts down and sends PowerOff to
 * the saved TV when time is up. Foreground + a Handler on
 * the main looper keeps it alive with the screen off; the
 * notification shows the minutes left and a Cancel button.
 * The end time is kept in prefs so the app can show what
 * is left after being reopened. If Android kills the
 * service anyway, the timer is lost — the notification
 * disappearing is the tell.
 */
class SleepTimerService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    @Volatile private var endAtMs = 0L

    private val tick = object : Runnable {
        override fun run() {
            val left = endAtMs - System.currentTimeMillis()
            if (left <= 0) {
                fire()
                return
            }
            val manager = getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            manager.notify(NOTIF_ID, buildNotification(left))
            handler.postDelayed(this, 30_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            cancel()
            return START_NOT_STICKY
        }
        val minutes = intent?.getIntExtra(EXTRA_MINUTES, 0) ?: 0
        if (minutes <= 0) {
            stopSelf()
            return START_NOT_STICKY
        }
        endAtMs = System.currentTimeMillis() + minutes * 60_000L
        prefs().edit().putLong(PREF_END_AT, endAtMs).apply()
        isRunning = true
        val notification = buildNotification(minutes * 60_000L)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 30_000)
        return START_STICKY
    }

    private fun fire() {
        val ip = prefs().getString("tv_ip", null)?.trim()
        if (!ip.isNullOrEmpty()) {
            executor.execute {
                try {
                    val conn = URL("http://$ip:8060/keypress/PowerOff")
                        .openConnection() as HttpURLConnection
                    conn.connectTimeout = 3000
                    conn.readTimeout = 3000
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.outputStream.use { it.write(ByteArray(0)) }
                    conn.responseCode
                    conn.disconnect()
                } catch (e: Exception) {
                    // TV unreachable; nothing useful to do.
                }
            }
        }
        finish()
    }

    private fun cancel() = finish()

    private fun finish() {
        handler.removeCallbacks(tick)
        prefs().edit().remove(PREF_END_AT).apply()
        isRunning = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        isRunning = false
        super.onDestroy()
    }

    private fun prefs() =
        getSharedPreferences("roku_direct", Context.MODE_PRIVATE)

    private fun buildNotification(leftMs: Long): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sleep timer",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Counts down, then turns the TV off"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this, 1,
            Intent(this, SleepTimerService::class.java).apply {
                action = ACTION_CANCEL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val mins = ((leftMs + 59_999) / 60_000).toInt()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_power)
            .setContentTitle("Sleep timer")
            .setContentText("TV turns off in $mins min")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Cancel", cancelIntent).build())
            .build()
    }

    companion object {
        private const val NOTIF_ID = 4
        private const val CHANNEL_ID = "sleep_timer"
        private const val ACTION_CANCEL = "com.louchart.directremote.SLEEP_CANCEL"
        private const val EXTRA_MINUTES = "minutes"
        const val PREF_END_AT = "sleep_timer_end_at"

        @Volatile var isRunning = false
            private set

        fun start(context: Context, minutes: Int) {
            val intent = Intent(context, SleepTimerService::class.java)
                .putExtra(EXTRA_MINUTES, minutes)
            context.startForegroundService(intent)
        }

        fun cancel(context: Context) {
            val intent = Intent(context, SleepTimerService::class.java)
                .apply { action = ACTION_CANCEL }
            context.startService(intent)
        }

        /** Minutes left, or 0 if no timer is set. */
        fun minutesLeft(context: Context): Int {
            val endAt = context
                .getSharedPreferences("roku_direct", Context.MODE_PRIVATE)
                .getLong(PREF_END_AT, 0L)
            val left = endAt - System.currentTimeMillis()
            return if (left <= 0) 0 else ((left + 59_999) / 60_000).toInt()
        }
    }
}
