package com.example.rokudirect

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.inputmethod.InputMethodManager
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.view.WindowManager
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.URLEncoder
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var connectedText: TextView
    private lateinit var ipField: EditText
    private lateinit var movieText: TextView
    private lateinit var serverText: TextView

    private val executor = Executors.newSingleThreadExecutor()

    // PROTOTYPE (local only, not in the public release): Samsung
    // TV support. Brand lives in prefs ("tv_brand", default
    // "roku"); long-press the connected indicator to toggle it
    // for testing. Roku behaviour is unchanged when brand is
    // "roku", which is the default.
    private val samsungTv = SamsungTv()

    // v3.30: connected indicator — polls the TV every few seconds
    // while the app is on screen and colours the dot under the
    // title green (reachable) or red (not reachable).
    private val uiHandler = Handler(Looper.getMainLooper())
    // Its own thread: a slow connection check must never sit in
    // front of a keypress on the shared executor.
    private val connectExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var lastConnected: Boolean? = null
    private val connectedPoll = object : Runnable {
        override fun run() {
            checkConnected()
            uiHandler.postDelayed(this, 5000)
        }
    }

    // v1.7 Voice control
    private var speechRecognizer: SpeechRecognizer? = null

    // v3.5 Private listening (real audio)
    // v3.17: the session is owned by PrivateListeningService
    // (a foreground service), not by this activity — see
    // togglePrivateListening below. This receiver hears the
    // service's status broadcasts so the status line and the
    // headphones button stay in sync while it runs.
    private val plStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != PrivateListeningService.ACTION_PL_STATUS) return
            val running = intent.getBooleanExtra(
                PrivateListeningService.EXTRA_PL_RUNNING, false)
            val text = intent.getStringExtra(PrivateListeningService.EXTRA_PL_STATUS)
            if (text != null) setStatus(text)
            updatePrivateListeningButton(running)
        }
    }

    // v3.29: hear the movie-sharing service's status broadcasts
    // so the status line and server text stay in sync while it
    // runs (including with the screen off).
    private val msStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != MediaServerService.ACTION_MS_STATUS) return
            val text = intent.getStringExtra(MediaServerService.EXTRA_MS_STATUS)
            if (text != null) setStatus(text)
            updateServerText()
        }
    }

    @Volatile private var targetIp: String? = null

    // ---- Play Movie (v2) --------------------------------------------------
    // No new Gradle dependencies: the HTTP + DLNA servers below are pure
    // Java/Kotlin stdlib, so there is nothing extra for GitHub Actions
    // to download or fail on. Cling / jUPnP was considered and rejected:
    // it is heavy, pulls many transitive deps, and its Android support
    // is unmaintained — a minimal custom server is far more likely to
    // compile and run on this project.


    private val pickedMovies = mutableListOf<PickedMovie>()

    // ---- Auto-discovery (v3.0) -------------------------------------------
    // Finds every Roku TV / stick on this Wi-Fi (or phone hotspot) so
    // the app works for anyone, not just one TV at one IP. SSDP
    // M-SEARCH with ST roku:ecp is the standard Roku discovery;
    // the subnet sweep is the fallback for links where multicast
    // does not reach the TV (e.g. phone-as-hotspot).
    // PROTOTYPE: brand ("roku" / "samsung") rides along so a
    // found/remembered TV reconnects in the right mode.
    private data class RokuDevice(
        val name: String, val ip: String, val brand: String = "roku")

    private lateinit var foundDevicesLayout: LinearLayout
    private lateinit var scanStatusText: TextView
    private val foundDevices = mutableListOf<RokuDevice>()
    private val discoveryExecutor = Executors.newCachedThreadPool()
    private val subnetExecutor = Executors.newFixedThreadPool(32)
    @Volatile private var scanning = false



    private val pickMoviesLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) {
                toast("No file chosen.")
                return@registerForActivityResult
            }
            var added = 0
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: Exception) {
                    // Permission may already be held; not fatal.
                }
                val name = fileNameOf(uri)
                val mime = mimeOf(uri, name)
                val size = fileSizeOf(uri)
                val info = videoInfoOf(uri)
                if (pickedMovies.none { it.uri == uri }) {
                    pickedMovies.add(PickedMovie(uri, name, mime, size,
                                                     info.first, info.second, info.third))
                    added++
                }
            }
            updateMovieText()
            toast("Added $added movie(s).")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        connectedText = findViewById(R.id.connectedText)
        // PROTOTYPE: long-press the connected indicator to switch
        // the remote between Roku and Samsung for testing.
        connectedText.setOnLongClickListener {
            val next = if (tvBrand() == "samsung") "roku" else "samsung"
            prefs().edit().putString("tv_brand", next).apply()
            if (next == "roku") samsungTv.disconnect()
            toast("PROTOTYPE: TV brand is now $next")
            lastConnected = null
            checkConnected()
            true
        }
        ipField = findViewById(R.id.ipField)
        movieText = findViewById(R.id.movieText)
        serverText = findViewById(R.id.serverText)
        foundDevicesLayout = findViewById(R.id.foundDevicesLayout)
        scanStatusText = findViewById(R.id.scanStatusText)

        // v3.30: the Wi-Fi Direct test is removed for good. It was
        // tested thoroughly (v3.22-v3.27): the direct link comes up
        // and the phone can send traffic over it, but the TV does
        // not expose remote control (ECP) on that link. The hotspot
        // and home Wi-Fi paths below are how the app works.

        // Remote buttons: key name is the ECP key value.
        bindKey(R.id.powerButton, "PowerOff")   // toggles via TV; see note below
        bindKey(R.id.homeButton, "Home")
        bindKey(R.id.backButton, "Back")
        bindKey(R.id.upButton, "Up")
        bindKey(R.id.downButton, "Down")
        bindKey(R.id.leftButton, "Left")
        bindKey(R.id.rightButton, "Right")
        bindKey(R.id.selectButton, "Select")
        bindKey(R.id.playButton, "Play")
        bindKey(R.id.rewindButton, "Rev")
        bindKey(R.id.forwardButton, "Fwd")
        bindKey(R.id.volUpButton, "VolumeUp")
        bindKey(R.id.volDownButton, "VolumeDown")
        bindKey(R.id.muteButton, "VolumeMute")
        // v3.1: the two physical-remote buttons that were missing.
        bindKey(R.id.optionsButton, "Info")
        bindKey(R.id.replayButton, "InstantReplay")

        findViewById<Button>(R.id.netflixButton).setOnClickListener { launchApp(12) }
        findViewById<Button>(R.id.disneyButton).setOnClickListener { launchApp(291097) }
        findViewById<Button>(R.id.youtubeButton).setOnClickListener { launchApp(837) }
        findViewById<Button>(R.id.paramountButton).setOnClickListener { launchApp(31440) }
        findViewById<Button>(R.id.liveTvButton).setOnClickListener { launchApp("tvinput.dtv") }

        // Play Movie (v2) — unchanged remote buttons above; these are new.
        findViewById<Button>(R.id.pickMovieButton).setOnClickListener {
            pickMoviesLauncher.launch(arrayOf("video/*"))
        }
        findViewById<Button>(R.id.dlnaButton).setOnClickListener { startDlna() }
        findViewById<Button>(R.id.stopServerButton).setOnClickListener { stopServers() }
        findViewById<Button>(R.id.mediaPlayerButton).setOnClickListener { launchApp(2213) }
                // v1.9: Play on TV button and While playing row removed —
        // Play on Roku is dead on OS 16, and Back 10s / Pause-Play /
        // Seek never worked on DLNA movies. The main remote's Play /
        // Rev / Fwd buttons do pause and seek now.
        // v2.0: touchpad removed entirely. Two small icon buttons under
        // the volume controls: mic = voice, keyboard = type to the TV.
        // Status / TV IP and Play Movie are hidden behind toggle buttons.
        setupKeyboard()
        findViewById<ImageButton>(R.id.voiceIconButton).setOnClickListener { startVoice() }
        // v3.5: headphones button — toggles REAL private listening
        // (TV audio on the phone, see togglePrivateListening below).
        // If the TV does not support it, the status says so honestly.
        findViewById<ImageButton>(R.id.privateListeningButton).setOnClickListener { togglePrivateListening() }
        // v3.0: the keyboard button is now a toggle — tap again to
        // hide the typing box and put the phone keyboard away.
        findViewById<ImageButton>(R.id.keyboardIconButton).setOnClickListener {
            val input = findViewById<EditText>(R.id.keyboardInput)
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (input.visibility == View.VISIBLE) {
                input.visibility = View.GONE
                input.clearFocus()
                imm.hideSoftInputFromWindow(input.windowToken, 0)
            } else {
                input.visibility = View.VISIBLE
                input.requestFocus()
                imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        // v3.0: auto-discovery — Find Rokus scans for Roku TVs/sticks,
        // Scan the network sweeps the subnet as a fallback.
        findViewById<Button>(R.id.findRokusButton).setOnClickListener { startRokuScan() }
        findViewById<Button>(R.id.scanNetworkButton).setOnClickListener { startSubnetScan() }
        // v3.30: Help button — built-in instructions, no internet needed.
        findViewById<Button>(R.id.helpButton).setOnClickListener { showHelp() }
        // v3.28: support button — opens the Ko-fi tip page in the browser.
        findViewById<Button>(R.id.supportButton).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://ko-fi.com/louischartrand")))
            } catch (e: Exception) {
                setStatus("Could not open the support page.")
            }
        }
        loadSavedDevices()
        val statusPanel = findViewById<LinearLayout>(R.id.statusPanel)
        findViewById<Button>(R.id.statusToggleButton).setOnClickListener {
            val show = statusPanel.visibility != View.VISIBLE
            statusPanel.visibility = if (show) View.VISIBLE else View.GONE
            (it as Button).text = if (show) "Hide status & TV IP"
            else "Show status & TV IP"
        }
        val playMoviePanel = findViewById<LinearLayout>(R.id.playMoviePanel)
        findViewById<Button>(R.id.playMovieToggleButton).setOnClickListener {
            val show = playMoviePanel.visibility != View.VISIBLE
            playMoviePanel.visibility = if (show) View.VISIBLE else View.GONE
            (it as Button).text = if (show) "▼  Play Movie"
            else "▶  Play Movie"
        }
        // v3.30: rotation fix. Rotating the phone rebuilds this
        // activity, which used to empty the chosen-movie list
        // ("No movie chosen yet") even though sharing kept going
        // in the service. Restore the list from the saved state,
        // or from the sharing service if it is running.
        if (savedInstanceState != null) {
            restoreMovies(savedInstanceState)
            targetIp = savedInstanceState.getString("target_ip")
            if (savedInstanceState.getBoolean("status_panel_open", false)) {
                statusPanel.visibility = View.VISIBLE
                findViewById<Button>(R.id.statusToggleButton).text =
                    "Hide status & TV IP"
            }
            if (savedInstanceState.getBoolean("movie_panel_open", false)) {
                playMoviePanel.visibility = View.VISIBLE
                findViewById<Button>(R.id.playMovieToggleButton).text =
                    "▼  Play Movie"
            }
        }
        if (pickedMovies.isEmpty() && MediaServerService.isRunning) {
            pickedMovies.addAll(MediaServerService.currentMovies)
        }
        // Reconnect fix: if Android killed the app while it was
        // in the background, targetIp and the IP field come back
        // empty and the remote looks disconnected until the TV
        // button is tapped again. The widget/lock-screen controls
        // kept working because they read the saved tv_ip pref.
        // Restore from that same pref so the app reconnects on
        // its own when reopened.
        if (targetIp.isNullOrEmpty()) {
            val savedIp = prefs().getString("tv_ip", null)
            if (!savedIp.isNullOrEmpty()) {
                targetIp = savedIp
                if (ipField.text.isNullOrEmpty()) ipField.setText(savedIp)
            }
        }
        updateMovieText()
        updateServerText()

        // v3.30: lock-screen controls. The notification needs the
        // notifications permission on Android 13+ to show at all,
        // so ask once here; the service runs either way.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 77)
        }
        RemoteControlsService.start(this)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList("movie_uris",
            ArrayList(pickedMovies.map { it.uri.toString() }))
        outState.putStringArrayList("movie_names",
            ArrayList(pickedMovies.map { it.name }))
        outState.putStringArrayList("movie_mimes",
            ArrayList(pickedMovies.map { it.mime }))
        outState.putLongArray("movie_sizes",
            LongArray(pickedMovies.size) { pickedMovies[it].size })
        outState.putLongArray("movie_durations",
            LongArray(pickedMovies.size) { pickedMovies[it].durationMs })
        outState.putIntArray("movie_widths",
            IntArray(pickedMovies.size) { pickedMovies[it].width })
        outState.putIntArray("movie_heights",
            IntArray(pickedMovies.size) { pickedMovies[it].height })
        outState.putString("target_ip", targetIp)
        outState.putBoolean("status_panel_open",
            findViewById<LinearLayout>(R.id.statusPanel).visibility == View.VISIBLE)
        outState.putBoolean("movie_panel_open",
            findViewById<LinearLayout>(R.id.playMoviePanel).visibility == View.VISIBLE)
    }

    private fun restoreMovies(state: Bundle) {
        val uris = state.getStringArrayList("movie_uris") ?: return
        val names = state.getStringArrayList("movie_names") ?: return
        val mimes = state.getStringArrayList("movie_mimes") ?: return
        val sizes = state.getLongArray("movie_sizes") ?: LongArray(0)
        val durations = state.getLongArray("movie_durations") ?: LongArray(0)
        val widths = state.getIntArray("movie_widths") ?: IntArray(0)
        val heights = state.getIntArray("movie_heights") ?: IntArray(0)
        pickedMovies.clear()
        for (i in uris.indices) {
            pickedMovies.add(PickedMovie(
                Uri.parse(uris[i]),
                names.getOrElse(i) { "movie" },
                mimes.getOrElse(i) { "video/mp4" },
                sizes.getOrElse(i) { -1L },
                durations.getOrElse(i) { 0L },
                widths.getOrElse(i) { 0 },
                heights.getOrElse(i) { 0 }
            ))
        }
    }

    override fun onResume() {
        super.onResume()
        // v3.30: keep the connected dot honest while on screen.
        uiHandler.removeCallbacks(connectedPoll)
        uiHandler.post(connectedPoll)
        // v3.17: hear the private-listening service's status
        // broadcasts, and sync the headphones button with
        // whether the service is actually running.
        // v3.18: must use ContextCompat with RECEIVER_NOT_EXPORTED —
        // the plain 2-arg registerReceiver throws SecurityException
        // on Android 14+ for our own custom broadcast action, which
        // crashed the app on open in v3.17.
        ContextCompat.registerReceiver(
            this,
            plStatusReceiver,
            IntentFilter(PrivateListeningService.ACTION_PL_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        updatePrivateListeningButton(PrivateListeningService.isRunning)
        // v3.29: same for the movie-sharing service.
        ContextCompat.registerReceiver(
            this,
            msStatusReceiver,
            IntentFilter(MediaServerService.ACTION_MS_STATUS),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        updateServerText()
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(connectedPoll)
        try {
            unregisterReceiver(plStatusReceiver)
        } catch (e: IllegalArgumentException) {
            // Was never registered (onResume did not run) — fine.
        }
        try {
            unregisterReceiver(msStatusReceiver)
        } catch (e: IllegalArgumentException) {
            // Was never registered (onResume did not run) — fine.
        }
    }

    override fun onDestroy() {
        // v3.17: the private-listening service is NOT stopped
        // here — it outlives the activity by design, so
        // rotating the phone (or the system recreating the
        // activity) does not kill the audio. Stop it with the
        // headphones button or the notification's Stop action.
        // v3.29: movie sharing is NOT stopped here either — the
        // service outlives the activity, so locking the phone or
        // rotating it does not stop the movie. Stop it with
        // 'Stop sharing' or the notification's Stop action.
        speechRecognizer?.destroy()
        super.onDestroy()
    }
    private fun isRoku(ip: String): Boolean {
        return try {
            val conn = URL("http://$ip:8060/query/device-info")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 1500
            conn.readTimeout = 1500
            conn.requestMethod = "GET"
            val body = conn.inputStream.bufferedReader().readText()
            conn.responseCode == 200 && body.contains("device-info")
        } catch (e: Exception) {
            false
        }
    }

    // ---- Connected indicator (v3.30) ---------------------------------------

    /** Ask the TV if it is there and colour the dot under the
     *  title. Runs on the executor; only touches the UI when the
     *  answer changes, so the dot does not flicker. */
    private fun checkConnected() {
        val ip = targetIp ?: ipField.text?.toString()?.trim()
        if (ip.isNullOrEmpty()) {
            showConnected(false)
            return
        }
        connectExecutor.execute {
            // PROTOTYPE: in Samsung mode the dot asks the Samsung
            // info endpoint instead of Roku ECP.
            val samsung = tvBrand() == "samsung"
            val ok = if (samsung) SamsungTv.isSamsung(ip) else isRoku(ip)
            if (ok && !samsung) {
                // Remember the working TV address for the
                // lock-screen controls.
                prefs().edit().putString("tv_ip", ip).apply()
            }
            runOnUiThread { showConnected(ok) }
        }
    }

    private fun showConnected(connected: Boolean) {
        if (lastConnected == connected) return
        lastConnected = connected
        if (connected) {
            connectedText.text = "● Connected"
            connectedText.setTextColor(
                ContextCompat.getColor(this, R.color.success_green))
        } else {
            connectedText.text = "● Not connected"
            connectedText.setTextColor(
                android.graphics.Color.parseColor("#FFCDD2"))
        }
    }

    // ---- Help (v3.30) ------------------------------------------------------

    /** Built-in instructions, so a new user is not stuck without
     *  anyone to ask. Plain language, no internet needed. */
    private fun showHelp() {
        val text = TextView(this).apply {
            text = HELP_TEXT
            textSize = 15f
            setPadding(48, 32, 48, 32)
        }
        val scroll = ScrollView(this).apply { addView(text) }
        AlertDialog.Builder(this)
            .setTitle("Help")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .show()
    }

    // ---- Auto-discovery (v3.0) -------------------------------------------

    private fun prefs() =
        getSharedPreferences("roku_direct", Context.MODE_PRIVATE)

    /** Saved Rokus from earlier scans, shown again so the user can
     *  tap to reconnect without scanning every time. */
    private fun loadSavedDevices() {
        foundDevices.clear()
        // PROTOTYPE: Samsung TVs persist under their own key in
        // the same name\u001fip format, so the existing
        // saved_rokus entries load exactly as before.
        for ((key, brand) in listOf("saved_rokus" to "roku",
                "saved_samsungs" to "samsung")) {
            val saved = prefs().getStringSet(key, emptySet()) ?: emptySet()
            for (entry in saved) {
                val sep = entry.indexOf('\u001f')
                if (sep > 0) {
                    val name = entry.substring(0, sep)
                    val ip = entry.substring(sep + 1)
                    if (ip.isNotEmpty() && foundDevices.none { it.ip == ip }) {
                        foundDevices.add(RokuDevice(name, ip, brand))
                    }
                }
            }
        }
        foundDevices.sortBy { it.name }
        refreshFoundDevicesList()
        if (foundDevices.isNotEmpty()) {
            scanStatusText.text = if (tvBrand() == "samsung") {
                "Saved TV(s) — tap one to connect, or scan again."
            } else {
                "Saved Roku(s) — tap one to connect, or Find Rokus to scan again."
            }
        }
    }

    private fun saveDevice(device: RokuDevice) {
        val existing = foundDevices.indexOfFirst { it.ip == device.ip }
        if (existing >= 0) foundDevices[existing] = device
        else foundDevices.add(device)
        foundDevices.sortBy { it.name }
        // PROTOTYPE: each brand saves to its own key; the
        // saved_rokus format is unchanged.
        val rokus = foundDevices.filter { it.brand != "samsung" }
            .map { "${it.name}\u001f${it.ip}" }.toSet()
        val samsungs = foundDevices.filter { it.brand == "samsung" }
            .map { "${it.name}\u001f${it.ip}" }.toSet()
        prefs().edit()
            .putStringSet("saved_rokus", rokus)
            .putStringSet("saved_samsungs", samsungs)
            .apply()
        refreshFoundDevicesList()
    }

    private fun addFoundDevice(device: RokuDevice) {
        val existing = foundDevices.indexOfFirst { it.ip == device.ip }
        if (existing >= 0) {
            if (foundDevices[existing].name != device.name ||
                foundDevices[existing].brand != device.brand) saveDevice(device)
        } else {
            saveDevice(device)
        }
    }

    /** Rebuilds the tap-to-connect buttons in the Status & TV IP panel. */
    private fun refreshFoundDevicesList() {
        runOnUiThread {
            foundDevicesLayout.removeAllViews()
            val density = resources.displayMetrics.density
            val height = (56 * density).toInt()
            val topMargin = (8 * density).toInt()
            for (device in foundDevices) {
                val b = Button(this@MainActivity).apply {
                    text = "${device.name} — ${device.ip}"
                    isAllCaps = false
                    setTextColor(ContextCompat.getColor(
                        this@MainActivity, R.color.text_primary))
                    textSize = 15f
                    setBackgroundResource(R.drawable.btn_sunset_purple)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, height).apply {
                        this.topMargin = topMargin
                    }
                    setOnClickListener { selectDevice(device) }
                }
                foundDevicesLayout.addView(b)
            }
        }
    }

    /** Use this TV from now on: set the IP, remember it, hide the panel. */
    private fun selectDevice(device: RokuDevice) {
        targetIp = device.ip
        ipField.setText(device.ip)
        // PROTOTYPE: brand follows the tapped device. tv_ip is
        // only saved for Roku, so the lock-screen/widget
        // controls (Roku ECP) never point at a Samsung.
        val edit = prefs().edit().putString("tv_brand", device.brand)
        if (device.brand != "samsung") edit.putString("tv_ip", device.ip)
        edit.apply()
        lastConnected = null
        checkConnected()
        saveDevice(device)
        setStatus("Connected to ${device.name} (${device.ip}) — remote buttons are live.")
        findViewById<LinearLayout>(R.id.statusPanel).visibility = View.GONE
        findViewById<Button>(R.id.statusToggleButton).text = "Show status & TV IP"
    }

    /** GET /query/device-info and pull the friendly name + model out
     *  of the XML. Returns null if this address is not a Roku. */
    private fun fetchRokuName(ip: String, timeoutMs: Int = 2000): String? {
        return try {
            val conn = URL("http://$ip:8060/query/device-info")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().readText()
            if (!body.contains("device-info")) return null
            val name = Regex("<friendly-device-name>([^<]+)</friendly-device-name>")
                .find(body)?.groupValues?.get(1)?.trim()
            val model = Regex("<model-name>([^<]+)</model-name>")
                .find(body)?.groupValues?.get(1)?.trim()
            when {
                !name.isNullOrEmpty() && !model.isNullOrEmpty() -> "$name ($model)"
                !name.isNullOrEmpty() -> name
                !model.isNullOrEmpty() -> "Roku $model"
                else -> "Roku TV"
            }
        } catch (e: Exception) {
            null
        }
    }

    /** SSDP M-SEARCH with ST roku:ecp, sent on the same interface
     *  the TV is on (same pattern as startSsdp in v1.3: bind the
     *  multicast socket to the hotspot / Wi-Fi interface, not the
     *  mobile-data default). Listens ~4 seconds for replies. */
    private fun startRokuScan() {
        // PROTOTYPE: SSDP here only speaks Roku; Samsung TVs are
        // found by the subnet sweep probing port 8001.
        if (tvBrand() == "samsung") { startSubnetScan(); return }
        if (scanning) { toast("Already scanning…"); return }
        scanning = true
        scanStatusText.text = "Scanning…"
        discoveryExecutor.execute {
            var lock: WifiManager.MulticastLock? = null
            var socket: MulticastSocket? = null
            try {
                val wifi = applicationContext.getSystemService(
                    Context.WIFI_SERVICE) as WifiManager
                lock = wifi.createMulticastLock("roku-discovery")
                lock.setReferenceCounted(true)
                lock.acquire()
                val myIp = serverIp()
                val iface = try {
                    if (myIp != null) NetworkInterface.getByInetAddress(
                        InetAddress.getByName(myIp)) else null
                } catch (e: Exception) { null }
                socket = MulticastSocket()
                socket.reuseAddress = true
                try { socket.timeToLive = 2 } catch (ignored: Exception) {}
                if (iface != null) {
                    try { socket.networkInterface = iface } catch (ignored: Exception) {}
                }
                socket.soTimeout = 1200
                val msg = ("M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ns=01\"\r\n" +
                    "MX: 3\r\n" +
                    "ST: roku:ecp\r\n\r\n").toByteArray(Charsets.UTF_8)
                val group = InetAddress.getByName("239.255.255.250")
                val foundIps = mutableSetOf<String>()
                val deadline = System.currentTimeMillis() + 4000
                var sent = 0
                while (System.currentTimeMillis() < deadline) {
                    if (sent < 3) {
                        try {
                            socket.send(DatagramPacket(msg, msg.size, group, 1900))
                            sent++
                        } catch (ignored: Exception) {}
                    }
                    try {
                        val buf = ByteArray(2048)
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        val loc = Regex("LOCATION:\\s*http://([0-9.]+):8060/?",
                            RegexOption.IGNORE_CASE)
                            .find(text)?.groupValues?.get(1)
                        if (loc != null && foundIps.add(loc)) {
                            val name = fetchRokuName(loc) ?: "Roku ($loc)"
                            addFoundDevice(RokuDevice(name, loc))
                            runOnUiThread {
                                scanStatusText.text =
                                    "Found ${foundDevices.size} Roku(s) — tap one to connect."
                            }
                        }
                    } catch (e: java.net.SocketTimeoutException) {
                        // No reply in this window; loop until the deadline.
                    } catch (ignored: Exception) {
                    }
                }
                runOnUiThread {
                    scanStatusText.text = if (foundDevices.isEmpty()) {
                        "No Rokus found — check the TV is on and on the " +
                            "same Wi-Fi, or enter the IP below."
                    } else {
                        "Found ${foundDevices.size} Roku(s) — tap one to connect."
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { scanStatusText.text = "Scan failed: ${e.message}" }
            } finally {
                scanning = false
                try { socket?.close() } catch (ignored: Exception) {}
                try { lock?.release() } catch (ignored: Exception) {}
            }
        }
    }

    /** Fallback for links where multicast does not reach the TV
     *  (e.g. phone-as-hotspot): sweep the phone's /24 subnet and
     *  list every address answering on port 8060. */
    private fun startSubnetScan() {
        if (scanning) { toast("Already scanning…"); return }
        val baseIp = serverIp()
            ?: ipField.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        if (baseIp.isNullOrEmpty()) {
            scanStatusText.text =
                "No network to scan — connect to Wi-Fi or the hotspot first."
            return
        }
        val prefix = baseIp.substringBeforeLast('.', "")
        if (prefix.isEmpty()) {
            scanStatusText.text =
                "No network to scan — connect to Wi-Fi or the hotspot first."
            return
        }
        scanning = true
        // PROTOTYPE: in Samsung mode the sweep probes port 8001
        // (Samsung /api/v2/) instead of Roku ECP; same threads
        // and 300 ms timeout, Roku scan unchanged.
        val brand = tvBrand()
        val label = if (brand == "samsung") "Samsung TV(s)" else "Roku(s)"
        scanStatusText.text = "Scanning $prefix.1 – $prefix.254…"
        val remaining = AtomicInteger(254)
        for (last in 1..254) {
            val ip = "$prefix.$last"
            subnetExecutor.execute {
                try {
                    val name = if (brand == "samsung") {
                        SamsungTv.fetchName(ip, 300)
                    } else {
                        fetchRokuName(ip, 300)
                    }
                    if (name != null) {
                        addFoundDevice(RokuDevice(name, ip, brand))
                        runOnUiThread {
                            scanStatusText.text =
                                "Found ${foundDevices.count { it.brand == brand }} $label — tap one to connect."
                        }
                    }
                } catch (ignored: Exception) {
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        scanning = false
                        runOnUiThread {
                            scanStatusText.text = if (
                                foundDevices.none { it.brand == brand }) {
                                "No $label found on this network — check the TV is on " +
                                    "and on the same Wi-Fi, or enter the IP below."
                            } else {
                                "Network scan finished — found " +
                                    "${foundDevices.count { it.brand == brand }} $label. Tap one to connect."
                            }
                        }
                    }
                }
            }
        }
    }

    private fun bindKey(buttonId: Int, key: String) {
        // v3.17: View, not Button — the icon-only buttons are
        // ImageButtons now (same click behaviour, centred icon).
        findViewById<View>(buttonId).setOnClickListener { sendKey(key) }
    }

    private fun sendKey(key: String) {
        val ip = targetIp ?: ipField.text?.toString()?.trim()
        if (ip.isNullOrEmpty()) { toast("No TV IP yet — enter it above."); return }
        // PROTOTYPE: Samsung mode sends the mapped KEY_* over the
        // Samsung WebSocket instead of Roku ECP.
        if (tvBrand() == "samsung") { samsungSendKey(key, ip); return }
        post("/keypress/$key", ip)
    }

    // ---- PROTOTYPE: Samsung TV -------------------------------------------

    private fun tvBrand(): String =
        prefs().getString("tv_brand", "roku") ?: "roku"

    private fun samsungSendKey(rokuKey: String, ip: String) {
        if (samsungTv.isConnected && samsungTv.connectedIp == ip) {
            if (!samsungTv.sendRokuKey(rokuKey)) {
                setStatus("Samsung: key $rokuKey not sent (no mapping or dropped).")
            }
            return
        }
        // Not connected yet: pair/connect first, then send the
        // key once the TV confirms. First pairing shows an
        // Allow prompt on the TV.
        setStatus("Samsung: connecting to $ip… (accept the prompt on the TV if shown)")
        val token = prefs().getString("samsung_token_$ip", null)
        samsungTv.connect(ip, token,
            onToken = { fresh ->
                prefs().edit().putString("samsung_token_$ip", fresh).apply()
            },
            onStatus = { status ->
                runOnUiThread {
                    when (status) {
                        "paired" -> {
                            setStatus("Samsung: paired with $ip.")
                            samsungTv.sendRokuKey(rokuKey)
                        }
                        "connected" ->
                            setStatus("Samsung: connected to $ip, waiting for pairing…")
                        "unauthorized" ->
                            setStatus("Samsung: TV refused pairing — check its Device Connection Manager setting.")
                        "disconnected" ->
                            setStatus("Samsung: disconnected.")
                        else -> setStatus("Samsung: $status")
                    }
                }
            })
    }

    private fun samsungLaunchApp(rokuId: String, ip: String) {
        val appId = SamsungTv.APP_MAP[rokuId]
        if (appId == null) {
            toast("PROTOTYPE: that app button has no Samsung mapping yet.")
            return
        }
        samsungTv.launchApp(ip, appId) { code ->
            runOnUiThread { setStatus("Samsung: launch app $appId — HTTP $code") }
        }
    }

    // v3.5: private listening — REAL TV audio on the phone. The
    // headphones button toggles it: a WebSocket ECP session
    // (ws://<TV>:8060/ecp-session, subprotocol ecp-2), challenge
    // auth, set-audio-output telling the TV where to send RTP,
    // Opus decode with MediaCodec, playback through AudioTrack
    // (so it comes out of the earphones). See PrivateListening.kt
    // for the protocol notes. Still experimental — v3.5 proved
    // set-audio-output is accepted (the TV shows its headphone
    // icon) but no RTP arrived, so v3.6 tries Roam's NCLI-first
    // flow. Only a real test on the TV proves it.
    // The headphones button shows whether private listening
    // is on — orange while listening, pink when off (v3.30
    // sunset look). Called when the service starts/stops,
    // when it ends on its own (via the status broadcast), and
    // in onResume to sync with the service's real state.
    private fun updatePrivateListeningButton(listening: Boolean) {
        findViewById<ImageButton>(R.id.privateListeningButton)
            .setBackgroundResource(
                if (listening) R.drawable.btn_sunset_orange
                else R.drawable.btn_sunset_pink
            )
    }

    private fun togglePrivateListening() {
        if (PrivateListeningService.isRunning) {
            stopService(Intent(this, PrivateListeningService::class.java))
            setStatus("Private listening stopped.")
            updatePrivateListeningButton(false)
            return
        }
        val ip = targetIp ?: ipField.text?.toString()?.trim()
        if (ip.isNullOrEmpty()) { toast("No TV IP yet — enter it above."); return }
        setStatus("Checking if this TV supports private listening…")
        executor.execute {
            val supported: Boolean? = try {
                val conn = URL("http://$ip:8060/query/device-info")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = "GET"
                if (conn.responseCode != 200) null
                else {
                    val body = conn.inputStream.bufferedReader().readText()
                    when {
                        body.contains("<supports-private-listening>true</supports-private-listening>") -> true
                        body.contains("<supports-private-listening>false</supports-private-listening>") -> false
                        else -> null
                    }
                }
            } catch (e: Exception) { null }
            if (supported == false) {
                runOnUiThread { setStatus("This TV doesn't support private listening.") }
                return@execute
            }
            val phoneIp = serverIp()
            if (phoneIp == null) {
                runOnUiThread { setStatus("Couldn't find this phone's IP — turn the hotspot on and try again.") }
                return@execute
            }
            if (PrivateListeningService.isRunning) return@execute
            // v3.17: the session now lives in the foreground
            // service, not in this activity — it keeps playing
            // with the screen off / locked.
            runOnUiThread {
                PrivateListeningService.start(this, ip, phoneIp)
                updatePrivateListeningButton(true)
            }
        }
    }
    // ---- v2.0 Keyboard / Voice -----------------------------------------
    // Touchpad removed in v2.0 (no real use for it). The keyboard sends
    // Roku Lit_ keys, one character at a time, which is what the TV's
    // search boxes expect. Voice uses Android speech recognition: a
    // known command runs it, anything else is typed as text.

        // v1.9: live typing, ported from the other agent's build.
    // Every character goes to the TV as you type it, and deleting
    // a character sends Backspace — so there are no Send, Backspace
    // or Enter buttons any more.
    private fun setupKeyboard() {
        val input = findViewById<EditText>(R.id.keyboardInput)
        var lastText = ""
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val newText = s?.toString() ?: ""
                val oldText = lastText
                lastText = newText
                var common = 0
                while (common < oldText.length && common < newText.length &&
                    oldText[common] == newText[common]) common++
                val deletions = oldText.length - common
                val additions = newText.substring(common)
                if (deletions == 0 && additions.isEmpty()) return
                executor.execute {
                    repeat(deletions) {
                        val ip = targetIp ?: ipField.text?.toString()?.trim()
                            ?: return@execute
                        postCode("/keypress/Backspace", ip)
                        Thread.sleep(60)
                    }
                    for (ch in additions) {
                        val ip = targetIp ?: ipField.text?.toString()?.trim()
                            ?: continue
                        val enc = URLEncoder.encode(ch.toString(), "UTF-8")
                            .replace("+", "%20")
                        postCode("/keypress/Lit_$enc", ip)
                        Thread.sleep(60)
                    }
                }
            }
        })
    }

    private fun sendTypedText(text: String) {
        executor.execute {
            for (ch in text) {
                val ip = targetIp ?: ipField.text?.toString()?.trim() ?: continue
                val enc = URLEncoder.encode(ch.toString(), "UTF-8").replace("+", "%20")
                postCode("/keypress/Lit_$enc", ip)
                Thread.sleep(60)
            }
            runOnUiThread { setStatus("Typed \"${text.take(40)}\" to TV") }
        }
    }

    private fun startVoice() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
            toast("Allow the microphone, then tap Voice again.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            toast("Voice recognition is not available on this phone.")
            return
        }
        try {
            speechRecognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = sr
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            sr.setRecognitionListener(object: RecognitionListener {
                override fun onReadyForSpeech(p: Bundle?) {
                    setStatus("Listening — speak now…")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(v: Float) {}
                override fun onBufferReceived(b: ByteArray?) {}
                override fun onEndOfSpeech() {
                    setStatus("Heard you — working on it…")
                }
                override fun onError(e: Int) {
                    setStatus("Voice did not hear that (error $e) — try again.")
                }
                override fun onPartialResults(r: Bundle?) {}
                override fun onEvent(type: Int, p: Bundle?) {}
                override fun onResults(r: Bundle?) {
                    val heard = r?.getStringArrayList(
                        SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
                    if (heard.isBlank()) {
                        setStatus("Voice did not hear anything.")
                        return
                    }
                    setStatus("Heard: \"$heard\"")
                    handleVoiceCommand(heard)
                }
            })
            sr.startListening(intent)
        } catch (e: Exception) {
            toast("Voice failed: ${e.message}")
        }
    }

        // v1.9: voice now opens 11 apps. App IDs are the Roku channel
    // IDs; Live TV is the TV tuner input (tvinput.dtv). Crave's
    // channel ID was not published anywhere I could find, so voice
    // opens Roku Search and types "Crave" instead — pick it on the
    // TV. Paramount+ is 31440 in most listings; if it does not open,
    // tell me and I will switch it to 57665.
    // v2.0: voice volume numbers. Roku ECP has no set-volume command,
    // only VolumeUp/VolumeDown steps, so "set volume to N" goes down to
    // 0 (100 downs) then up N steps; "volume up/down N" repeats N times.
    private fun repeatKey(key: String, n: Int) {
        val count = n.coerceIn(1, 100)
        executor.execute {
            repeat(count) {
                val ip = targetIp ?: ipField.text?.toString()?.trim()
                    ?: return@execute
                postCode("/keypress/$key", ip)
                Thread.sleep(80)
            }
        }
    }

    private fun setVolume(n: Int) {
        val target = n.coerceIn(0, 100)
        executor.execute {
            val ip = targetIp ?: ipField.text?.toString()?.trim()
                ?: return@execute
            repeat(100) { postCode("/keypress/VolumeDown", ip); Thread.sleep(50) }
            repeat(target) { postCode("/keypress/VolumeUp", ip); Thread.sleep(50) }
            runOnUiThread { setStatus("Volume set to $target") }
        }
    }

    private fun handleVoiceCommand(heard: String) {
        val s = heard.lowercase(Locale.getDefault()).trim()
        val num = Regex("\\d+").find(s)?.value?.toIntOrNull()
        when {
            num != null && s.contains("volume") && (s.contains("to") || s.contains("set")) ->
                setVolume(num)
            num != null && s.contains("volume up") -> repeatKey("VolumeUp", num)
            num != null && s.contains("volume down") -> repeatKey("VolumeDown", num)
            s.contains("live tv") || s.contains("tv guide") || s == "guide" ->
                launchApp("tvinput.dtv")
            s.contains("media player") -> launchApp(2213)
            s.contains("roku channel") -> launchApp(151908)
            s.contains("netflix") -> launchApp(12)
            s.contains("apple tv") -> launchApp(551012)
            s.contains("crave") -> searchForApp("Crave")
            s.contains("paramount") -> launchApp(31440)
            s.contains("youtube") -> launchApp(837)
            s.contains("tubi") -> launchApp(41468)
            s.contains("disney") -> launchApp(291097)
            s.contains("prime") -> launchApp(13)
            s.contains("volume up") || s == "louder" -> sendKey("VolumeUp")
            s.contains("volume down") || s == "quieter" -> sendKey("VolumeDown")
            s.contains("mute") -> sendKey("VolumeMute")
            s.contains("home") -> sendKey("Home")
            s.contains("back") -> sendKey("Back")
            s.contains("pause") || s.contains("play") -> sendKey("Play")
            s.contains("rewind") -> sendKey("Rev")
            s.contains("fast forward") -> sendKey("Fwd")
            s.contains("up") -> sendKey("Up")
            s.contains("down") -> sendKey("Down")
            s.contains("left") -> sendKey("Left")
            s.contains("right") -> sendKey("Right")
            s.contains("ok") || s.contains("select") || s.contains("enter") ->
                sendKey("Select")
            else -> sendTypedText(heard)
        }
    }

        private fun searchForApp(name: String) {
        sendKey("Search")
        executor.execute {
            Thread.sleep(900)
            for (ch in name) {
                val ip = targetIp ?: ipField.text?.toString()?.trim() ?: continue
                val enc = URLEncoder.encode(ch.toString(), "UTF-8").replace("+", "%20")
                postCode("/keypress/Lit_$enc", ip)
                Thread.sleep(60)
            }
        }
        }

            private fun launchApp(id: String) {
        val ip = targetIp ?: ipField.text?.toString()?.trim()
        if (ip.isNullOrEmpty()) { toast("No TV IP yet — enter it above."); return }
        // PROTOTYPE: Samsung mode launches by Samsung app id.
        if (tvBrand() == "samsung") { samsungLaunchApp(id, ip); return }
        post("/launch/$id", ip)
            }

    private fun launchApp(id: Int) {
        val ip = targetIp ?: ipField.text?.toString()?.trim()
        if (ip.isNullOrEmpty()) { toast("No TV IP yet — enter it above."); return }
        // PROTOTYPE: Samsung mode launches by Samsung app id.
        if (tvBrand() == "samsung") { samsungLaunchApp(id.toString(), ip); return }
        post("/launch/$id", ip)
    }

    private fun post(path: String, ip: String) {
        executor.execute {
            try {
                val conn = URL("http://$ip:8060$path")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(ByteArray(0)) }
                val code = conn.responseCode
                runOnUiThread { setStatus("Sent $path to $ip — HTTP $code") }
            } catch (e: Exception) {
                runOnUiThread {
                    setStatus("Failed $path to $ip: ${e.message}. " +
                        "Target unreachable on this link.")
                }
            }
        }
    }

    private fun postCode(path: String, ip: String): Int {
        return try {
            val conn = URL("http://$ip:8060$path")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.outputStream.use { it.write(ByteArray(0)) }
            conn.responseCode
        } catch (e: Exception) {
            -1
        }
    }

    private fun setStatus(text: String) { statusText.text = text }
    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    // ---- Play Movie (v2) ---------------------------------------------------
    //
    // DLNA pull: this phone is a DLNA media server; open Roku
    // Media Player on the TV, pick this phone, and play the movie
    // there. Roku has NO AVTransport DLNA renderer, so a DLNA
    // *push* will not work — do not try it. (Path A, Play on Roku,
    // was locked down in OS 11.5 and its dead code was removed in
    // v3.29.) Since v3.29 the server runs in MediaServerService,
    // a foreground service, so sharing survives the screen
    // locking — see startDlna below.

    // v1.5: Roku Media Player needs to know a file's length before
        // it will enable pause / seek at all. Our DLNA listing gave it
        // no duration, so Roku treated the stream as live / unknown
        // length and ignored Play, Rev, Fwd, Right and InstantReplay.
        // MediaMetadataRetriever reads duration + resolution from the
        // file itself, and we now send both in the DIDL <res> element.
        private fun videoInfoOf(uri: Uri): Triple<Long, Int, Int> {
            return try {
                val retriever = MediaMetadataRetriever()
                retriever.setDataSource(this, uri)
            val dur = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val w = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            retriever.release()
            Triple(dur, w, h)
            } catch (e: Exception) {
            Triple(0L, 0, 0)
            }
        }

    private fun fileNameOf(uri: Uri): String {
        var name = uri.lastPathSegment ?: "movie"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) {
                    name = c.getString(idx) ?: name
                }
            }
        } catch (e: Exception) {
            // Fall back to the last path segment.
        }
        return name
    }

    private fun fileSizeOf(uri: Uri): Long {
        return try {
            var size = -1L
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && c.moveToFirst()) size = c.getLong(idx)
            }
            if (size <= 0) {
                // v1.6: the SIZE column can be -1/0 for some files.
                // Without a real size we send no Content-Length and
                // Roku treats the stream as live, with no progress
                // bar and no pause/seek. statSize is reliable.
                try {
                    contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        size = pfd.statSize
                    }
                } catch (ignored: Exception) {
                }
            }
            size
        } catch (e: Exception) {
            -1L
        }
    }

    private fun mimeOf(uri: Uri, name: String): String {
        val byExt = when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "webm" -> "video/webm"
            "ts", "m2ts" -> "video/mp2t"
            "wmv" -> "video/x-ms-wmv"
            else -> null
        }
        if (byExt != null) return byExt
        return try {
            contentResolver.getType(uri) ?: "video/mp4"
        } catch (e: Exception) {
            "video/mp4"
        }
    }


    private fun updateMovieText() {
        movieText.text = if (pickedMovies.isEmpty()) {
            "No movie chosen yet."
        } else {
            pickedMovies.mapIndexed { i, m ->
                val dur = if (m.durationMs > 0) " (${m.durationMs / 60000} min)" else ""
                "${i + 1}. ${m.name} (${m.mime})$dur"
            }.joinToString("\n")
        }
    }

    private fun updateServerText() {
        serverText.text = if (MediaServerService.isRunning) {
            val ip = MediaServerService.currentIp ?: serverIp()
            "Sharing on http://$ip:${MediaServerService.httpPort}/  •  DLNA server: ON\n" +
                "You can lock the phone — sharing keeps going. Stop with 'Stop sharing'."
        } else {
            val ip = serverIp()
            "Server: off. Phone IP the TV can reach: ${ip ?: "unknown — turn the hotspot on"}"
        }
    }

    // The IP the TV can reach (see serverIpFor in
    // MediaServerService.kt), preferring the TV's subnet.
    private fun serverIp(): String? =
        serverIpFor(targetIp ?: ipField.text?.toString()?.trim())

    // v3.29: sharing runs in MediaServerService (a foreground
    // service), not in this activity — so the movie keeps
    // playing when the screen goes off and the phone locks.
    // Status comes back through msStatusReceiver.
    private fun startDlna() {
        if (pickedMovies.isEmpty()) {
            toast("Choose a movie file first.")
            return
        }
        val tvIp = targetIp ?: ipField.text?.toString()?.trim()
        MediaServerService.start(this, pickedMovies, tvIp)
    }

    private fun stopServers() {
        MediaServerService.stop(this)
    }

    companion object {
        private val HELP_TEXT = """
            GETTING CONNECTED

            This app talks straight to your Roku TV over your local network. No account, no internet needed. It works two ways:

            1. Phone hotspot (no home Wi-Fi): turn on your phone's hotspot, connect the TV to it (TV Settings, then Network), then open this app.
            2. Home Wi-Fi: connect the phone and the TV to the same Wi-Fi.

            Then tap "Show status & TV IP" and "Find Rokus". Tap your TV in the list and the remote is live. The dot under the title turns green when the app can reach the TV.

            One TV setting matters: on the TV, go to Settings, then System, then Advanced system settings, then "Control by mobile apps", and set it to Enabled. If it is off, the buttons will not work.

            THE REMOTE

            Power, Home, Back, the arrow pad with OK in the middle, volume, mute, play/pause, rewind, fast-forward, instant replay and options all work like the physical remote. The app buttons open Netflix, Disney+, YouTube and Paramount+ on the TV. Live TV opens the TV tuner.

            VOICE AND KEYBOARD

            Tap the microphone and speak: "Netflix", "volume up", "set volume to 20", "pause", "home" and more. Anything it does not recognise gets typed into the TV's search box.

            Tap the keyboard button to type on the TV. Letters go to the TV as you type them. Tap the keyboard button again to hide it.

            PLAY MOVIE

            Play a movie file from this phone on the TV, with no mirroring and no internet:

            1. Tap "Play Movie", then "Choose movie file(s)" and pick your movie.
            2. Tap "Share as DLNA server".
            3. On the TV, open Roku Media Player, pick "Roku Direct Remote Media Server", and play the movie.

            You can lock the phone while the movie plays — sharing keeps going. The remote's Play, Rev and Fwd buttons pause and seek. Stop with "Stop sharing".

            PRIVATE LISTENING

            Tap the headphones button and the TV sound plays through your phone instead — good with earphones at night. Tap it again to stop. It keeps playing with the phone locked.

            LOCK SCREEN CONTROLS

            While the app is open, a notification puts Mute, Volume, and Play/Pause buttons on your lock screen. Tap Stop on that notification to remove them; reopening the app brings them back.

            IF SOMETHING DOES NOT WORK

            TV not found: make sure the TV is on and on the same hotspot or Wi-Fi as the phone, then tap Find Rokus again. "Scan the network instead" is a slower backup scan.

            Buttons do nothing: check the dot is green, and check "Control by mobile apps" is Enabled on the TV (see above).

            Movie not showing on the TV: make sure you tapped "Share as DLNA server" first, then look in Roku Media Player under "Roku Direct Remote Media Server".

            The official Roku app cannot do the hotspot trick — that is why this app exists.

            If the app saves you buying a remote, the coffee button at the bottom is appreciated.
        """.trimIndent()
    }
}
