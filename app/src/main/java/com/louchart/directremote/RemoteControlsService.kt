package com.louchart.directremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * v3.30: simple lock-screen controls.
 *
 * A small foreground service with a media session, so Android
 * puts a proper media card on the lock screen — like a radio
 * app — with Mute, Volume down, Play/Pause, Volume up and
 * Stop buttons that work without unlocking. (A plain
 * notification's buttons hide on the lock screen; the media
 * card is the one that shows.)
 *
 * MainActivity starts it when the app opens. It stays until
 * Stop is tapped; reopening the app brings it back. The TV
 * address is read from the "tv_ip" preference at tap time,
 * so it always aims at the TV the app last connected to.
 */
class RemoteControlsService : Service() {

    private val executor = Executors.newSingleThreadExecutor()
    private var mediaSession: MediaSession? = null

    // What the card's play/pause symbol shows. The TV does not
    // report its real state, so this flips on every press —
    // pause becomes play and back, like a music player.
    @Volatile private var uiPlaying = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        mediaSession = MediaSession(this, "DirectRemoteControls").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = togglePlay()
                override fun onPause() = togglePlay()
                override fun onStop() = stopControls()
            })
            setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE,
                        "Direct Remote for Roku TV")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST,
                        "Lock screen controls")
                    .build()
            )
            isActive = true
        }
        updatePlaybackState()
    }

    /** Push the current play/pause state to the card so its
     *  symbol flips. No skip actions: they render as music
     *  skip buttons, which is not what volume buttons are. */
    private fun updatePlaybackState() {
        mediaSession?.setPlaybackState(
            PlaybackState.Builder()
                .setState(
                    if (uiPlaying) PlaybackState.STATE_PLAYING
                    else PlaybackState.STATE_PAUSED, 0, 1f)
                .setActions(
                    PlaybackState.ACTION_PLAY or
                        PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_STOP
                )
                .build()
        )
    }

    private fun togglePlay() {
        uiPlaying = !uiPlaying
        updatePlaybackState()
        sendKey("Play")
        // Refresh the card so the symbol flips right away.
        val manager = getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        manager.notify(NOTIF_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KEY -> {
                val key = intent.getStringExtra(EXTRA_KEY)
                if (key == "Play") togglePlay()
                else if (!key.isNullOrEmpty()) sendKey(key)
            }
            ACTION_STOP -> {
                stopControls()
                return START_NOT_STICKY
            }
        }
        // Foreground within onStartCommand: startForegroundService
        // requires it promptly. The 3-arg startForeground needs
        // API 29+; minSdk is 26.
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
        return START_STICKY
    }

    private fun stopControls() {
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        super.onDestroy()
    }

    private fun sendKey(key: String) {
        val ip = getSharedPreferences("roku_direct", Context.MODE_PRIVATE)
            .getString("tv_ip", null)?.trim()
        if (ip.isNullOrEmpty()) return
        executor.execute {
            try {
                val conn = URL("http://$ip:8060/keypress/$key")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(ByteArray(0)) }
                conn.responseCode
                conn.disconnect()
            } catch (e: Exception) {
                // TV unreachable — the connected dot in the app
                // shows the state; nothing useful to do here.
            }
        }
    }

    private fun keyAction(icon: Int, label: String, key: String, requestCode: Int):
            Notification.Action {
        val intent = Intent(this, RemoteControlsService::class.java).apply {
            action = ACTION_KEY
            putExtra(EXTRA_KEY, key)
        }
        val pending = PendingIntent.getService(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Action.Builder(icon, label, pending).build()
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Lock screen controls",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Remote buttons on the lock screen"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 5,
            Intent(this, RemoteControlsService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val style = Notification.MediaStyle()
            .setShowActionsInCompactView(0, 1, 3)
        mediaSession?.let { style.setMediaSession(it.sessionToken) }

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play_pause)
            .setContentTitle("Direct Remote for Roku TV")
            .setContentText("Lock screen controls")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setStyle(style)
            .addAction(keyAction(
                R.drawable.ic_volume_mute, "Mute", "VolumeMute", 1))
            .addAction(keyAction(
                R.drawable.ic_volume_down, "Vol −", "VolumeDown", 2))
            .addAction(keyAction(
                R.drawable.ic_play_pause, "Play/Pause", "Play", 3))
            .addAction(keyAction(
                R.drawable.ic_volume_up, "Vol +", "VolumeUp", 4))
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Stop", stopIntent).build())
            .build()
    }

    companion object {
        private const val NOTIF_ID = 3
        private const val CHANNEL_ID = "remote_controls"
        private const val ACTION_KEY = "com.louchart.directremote.REMOTE_KEY"
        private const val ACTION_STOP = "com.louchart.directremote.REMOTE_STOP"
        private const val EXTRA_KEY = "key"

        fun start(context: Context) {
            val intent = Intent(context, RemoteControlsService::class.java)
            context.startForegroundService(intent)
        }
    }
}
