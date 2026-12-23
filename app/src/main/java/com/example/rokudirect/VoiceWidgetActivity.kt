package com.example.rokudirect

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.util.Locale

/**
 * v3.49: lock-screen voice (Gemini's hub suggestion). The mic
 * widget used to open MainActivity, which forced an unlock
 * before listening. This dedicated minimal activity is
 * declared showWhenLocked / turnScreenOn in the manifest, so
 * it appears over the lock screen, listens with
 * SpeechRecognizer directly (no RecognizerIntent popup, which
 * also forces unlock), runs the shared VoiceCommands handling
 * against the saved TV address, and finishes — the phone
 * stays locked throughout.
 *
 * Scope is strictly voice commands: nothing here opens the
 * rest of the app, and tapping anywhere cancels.
 *
 * Caveat (Gemini's, kept honest): some Samsung One UI builds
 * restrict the cloud SpeechRecognizer while locked, so this
 * needs a real test on Louis's phone.
 */
class VoiceWidgetActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private var recognizer: SpeechRecognizer? = null
    private val handler = Handler(Looper.getMainLooper())
    private var finished = false
    private var handled = false

    // If the recognizer never answers (locked-device quirks),
    // do not sit on the lock screen forever.
    private val watchdog = Runnable {
        showStatus("Voice did not answer — try again.")
        finishSoon(1200)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Belt and braces with the manifest attributes:
        // setShowWhenLocked/setTurnScreenOn are API 27+,
        // the window flags cover API 26.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
        )
        setContentView(R.layout.activity_voice_widget)
        statusText = findViewById(R.id.voiceWidgetStatus)
        findViewById<android.view.View>(R.id.voiceWidgetRoot)
            .setOnClickListener { cancelAndFinish() }

        // A permission dialog over the lock screen would force
        // an unlock (or fail), so do not request it here —
        // point at the one-time grant in the app instead.
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            showStatus("Microphone permission needed — open " +
                "Direct Remote and tap Voice once to allow it.")
            toast("Allow the microphone in Direct Remote first.")
            finishSoon(2500)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            showStatus("Voice recognition is not available on this phone.")
            finishSoon(2000)
            return
        }
        // Short delay so the activity is fully foreground over
        // the lock screen before the recognizer starts.
        handler.postDelayed({ startListening() }, 300)
    }

    private fun startListening() {
        if (finished || isFinishing) return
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
                    showStatus("Listening… speak now")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {
                    showStatus("Heard you — working on it…")
                }
                override fun onError(e: Int) {
                    if (handled) return
                    handled = true
                    handler.removeCallbacks(watchdog)
                    val message = when (e) {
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
                    }
                    showStatus(message)
                    toast(message)
                    finishSoon(1600)
                }
                override fun onPartialResults(r: Bundle?) {
                    val partial = r?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!partial.isNullOrBlank())
                        showStatus("Listening… \"$partial\"")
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
                        showStatus("Voice did not hear anything.")
                        finishSoon(1400)
                        return
                    }
                    showStatus("Heard: \"$heard\"")
                    val ip = VoiceCommands.savedTvIp(this@VoiceWidgetActivity)
                    if (ip == null) {
                        val message = "No TV saved yet — open Direct " +
                            "Remote and connect to your TV first."
                        showStatus(message)
                        toast(message)
                        finishSoon(2200)
                        return
                    }
                    VoiceCommands.execute(
                        context = this@VoiceWidgetActivity,
                        heard = heard,
                        ip = ip,
                        ipMissingMessage = "No TV saved yet — open " +
                            "Direct Remote and connect to your TV first.",
                        onStatus = { text ->
                            if (!finished && !isFinishing) showStatus(text)
                        },
                        onToast = { text -> toast(text) },
                        onDispatchDone = {
                            // Brief pause so "Heard: …" is
                            // readable, then back to the lock
                            // screen. The command itself runs
                            // on VoiceCommands' executor.
                            finishSoon(1100)
                        }
                    )
                    // Safety net: never sit on the lock screen
                    // if a dispatch path stalls (e.g. the
                    // private-listening support check).
                    finishSoon(8000)
                }
            })
            handler.postDelayed(watchdog, 12000)
            sr.startListening(intent)
        } catch (e: Exception) {
            handler.removeCallbacks(watchdog)
            showStatus("Voice failed: ${e.message}")
            toast("Voice failed: ${e.message}")
            finishSoon(1800)
        }
    }

    private fun cancelAndFinish() {
        try { recognizer?.cancel() } catch (e: Exception) { }
        finishNow()
    }

    private fun showStatus(text: String) {
        if (::statusText.isInitialized) statusText.text = text
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun finishSoon(delayMs: Long) {
        if (finished) return
        handler.postDelayed({ finishNow() }, delayMs)
    }

    private fun finishNow() {
        if (finished) return
        finished = true
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.destroy() } catch (e: Exception) { }
        recognizer = null
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.destroy() } catch (e: Exception) { }
        recognizer = null
        super.onDestroy()
    }
}
