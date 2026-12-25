package com.louchart.directremote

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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * v3.50: lock-screen voice, second attempt. v3.49 listened
 * in a showWhenLocked activity, but on Louis's Galaxy the
 * Good Lock lock-screen widget still demanded the passcode
 * before showing that screen (the plain remote widget works
 * locked because its buttons never open a screen). So the
 * mic widget opens no activity at all: v3.51 broadcasts the
 * tap to MicWidgetProvider (the remote widget's route, after
 * v3.50's direct getForegroundService PendingIntent still
 * demanded unlock), which starts this microphone-type
 * foreground service — what Android allows to use the mic
 * with no UI. It shows a
 * "Listening…" notification (public, so it reads on the lock
 * screen), runs the shared VoiceCommands handling against
 * the saved TV address, then stops — phone stays locked.
 *
 * Scope is strictly voice commands: nothing here opens the
 * rest of the app, and the notification's Cancel button
 * stops listening.
 */
class VoiceListenService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var handled = false
    private var stopped = false
    private var lastStartId = 0
    private var lastPartial = ""

    // If the recognizer never answers (locked-device quirks),
    // do not hold the microphone forever.
    private val watchdog = Runnable {
        if (handled) return@Runnable
        handled = true
        fail("Voice did not answer — try again.")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        if (intent?.action == ACTION_CANCEL) {
            stopNow()
            return START_NOT_STICKY
        }
        // Started via startForegroundService (from
        // MicWidgetProvider's broadcast onReceive), so
        // startForeground must happen
        // promptly on every start — even a double-tap we are
        // about to ignore, and even if a check below fails.
        try {
            startForegroundCompat(buildNotification("Listening… speak now"))
        } catch (e: Exception) {
            // Android 14+ refuses a microphone foreground
            // service without RECORD_AUDIO granted; other
            // refusals (background-start rules) get the
            // generic message.
            if (ContextCompat.checkSelfPermission(
                    this, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED) {
                toast("Allow the microphone in Direct Remote first: " +
                    "open the app and tap Voice once.")
            } else {
                toast("Voice could not start — open Direct Remote " +
                    "and tap Voice.")
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // Double-tap while already listening: keep the first
        // session, ignore this one.
        if (isListening) return START_NOT_STICKY
        stopped = false
        handled = false
        lastPartial = ""

        // No permission dialog can show without an activity,
        // so point at the one-time grant in the app instead.
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            fail("Microphone permission needed — open Direct " +
                "Remote and tap Voice once to allow it.")
            return START_NOT_STICKY
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            fail("Voice recognition is not available on this phone.")
            return START_NOT_STICKY
        }
        if (VoiceCommands.savedTvIp(this) == null) {
            fail("No TV saved yet — open Direct Remote and " +
                "connect to your TV first.")
            return START_NOT_STICKY
        }
        isListening = true
        startListening()
        return START_NOT_STICKY
    }

    // SpeechRecognizer must be created and used on the main
    // thread; onStartCommand already runs there.
    private fun startListening() {
        try {
            recognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer = sr
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE,
                    Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) {
                    updateNotification("Listening… speak now")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {
                    updateNotification("Heard you — working on it…")
                }
                override fun onError(e: Int) {
                    if (handled) return
                    handled = true
                    handler.removeCallbacks(watchdog)
                    fail(when (e) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            "Voice did not hear that — try again."
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                            "Microphone permission needed — open " +
                                "Direct Remote and tap Voice once to allow it."
                        SpeechRecognizer.ERROR_NETWORK,
                        SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
                            "Voice needs a network connection on this phone."
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY ->
                            "Voice is busy — try again in a moment."
                        else -> "Voice did not hear that (error $e) — try again."
                    })
                }
                override fun onPartialResults(r: Bundle?) {
                    val partial = r?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!partial.isNullOrBlank() && partial != lastPartial) {
                        lastPartial = partial
                        updateNotification("Listening… \"$partial\"")
                    }
                }
                override fun onEvent(type: Int, p: Bundle?) {}
                override fun onResults(r: Bundle?) {
                    if (handled) return
                    handled = true
                    handler.removeCallbacks(watchdog)
                    val heard = r?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull() ?: ""
                    if (heard.isBlank()) {
                        fail("Voice did not hear anything.")
                        return
                    }
                    updateNotification("Heard: \"$heard\"")
                    toast("Heard: \"$heard\"")
                    VoiceCommands.execute(
                        context = this@VoiceListenService,
                        heard = heard,
                        ip = VoiceCommands.savedTvIp(this@VoiceListenService),
                        ipMissingMessage = "No TV saved yet — open " +
                            "Direct Remote and connect to your TV first.",
                        onStatus = { text -> updateNotification(text) },
                        onToast = { text -> toast(text) },
                        onDispatchDone = {
                            // Brief pause so "Heard: …" is
                            // readable and the command's ECP
                            // post gets out before we stop.
                            // The command itself runs on
                            // VoiceCommands' executor.
                            finishSoon(1500)
                        }
                    )
                    // Safety net: never hold the mic if a
                    // dispatch path stalls (e.g. the
                    // private-listening support check). The
                    // earlier of the two finishSoon calls wins.
                    finishSoon(8000)
                }
            })
            handler.postDelayed(watchdog, 12000)
            sr.startListening(intent)
        } catch (e: Exception) {
            handler.removeCallbacks(watchdog)
            fail("Voice failed: ${e.message}")
        }
    }

    private fun fail(message: String) {
        updateNotification(message)
        toast(message)
        // Leave the message readable on the lock screen a
        // moment before the notification goes away.
        finishSoon(2000)
    }

    private fun finishSoon(delayMs: Long) {
        handler.postDelayed({ stopNow() }, delayMs)
    }

    private fun stopNow() {
        if (stopped) return
        stopped = true
        isListening = false
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.cancel() } catch (e: Exception) { }
        try { recognizer?.destroy() } catch (e: Exception) { }
        recognizer = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(lastStartId)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.cancel() } catch (e: Exception) { }
        try { recognizer?.destroy() } catch (e: Exception) { }
        recognizer = null
        isListening = false
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        // The microphone type exists from Android 11 (API 30);
        // older versions take the plain call.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        if (stopped) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        manager.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Voice commands",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Listening for a voice command"
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)

        val cancelIntent = PendingIntent.getService(
            this, 5001,
            Intent(this, VoiceListenService::class.java).apply {
                action = ACTION_CANCEL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // No content intent on purpose: tapping the
        // notification must not open the app and force an
        // unlock. Cancel is the only action.
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Direct Remote Voice")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancel", cancelIntent).build())
            .build()
    }

    private fun toast(text: String) {
        // VoiceCommands may call back off the main thread.
        handler.post {
            Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        private const val NOTIF_ID = 5
        private const val CHANNEL_ID = "voice_listen"
        private const val ACTION_CANCEL =
            "com.louchart.directremote.VOICE_LISTEN_CANCEL"

        @Volatile var isListening = false
            private set
    }
}
