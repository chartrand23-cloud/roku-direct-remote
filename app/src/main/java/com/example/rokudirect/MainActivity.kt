package com.example.rokudirect

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.inputmethod.InputMethodManager
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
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
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private lateinit var manager: WifiP2pManager
    private lateinit var channel: WifiP2pManager.Channel
    private lateinit var statusText: TextView
    private lateinit var ipField: EditText
    private lateinit var movieText: TextView
    private lateinit var serverText: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private val peers = mutableListOf<WifiP2pDevice>()
    // v3.23: the peer picker dialog — kept so a refresh dismisses the
    // old one instead of stacking a new dialog on top of it.
    private var peerPickerDialog: AlertDialog? = null
    // v3.24: true only while we are waiting for the user to pick a
    // peer. Without it, every peer-list refresh re-opens the picker
    // — after a tap, after the TV drops the group, forever.
    private var pickingPeer = false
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

    @Volatile private var groupOwnerIp: String? = null
    @Volatile private var targetIp: String? = null

    // ---- Play Movie (v2) --------------------------------------------------
    // No new Gradle dependencies: the HTTP + DLNA servers below are pure
    // Java/Kotlin stdlib, so there is nothing extra for GitHub Actions
    // to download or fail on. Cling / jUPnP was considered and rejected:
    // it is heavy, pulls many transitive deps, and its Android support
    // is unmaintained — a minimal custom server is far more likely to
    // compile and run on this project.

    private data class PickedMovie(
        val uri: Uri,
        val name: String,
        val mime: String,
        val size: Long,
        val durationMs: Long = 0,
        val width: Int = 0,
        val height: Int = 0
    )

    private val pickedMovies = mutableListOf<PickedMovie>()
    private val movieExecutor = Executors.newCachedThreadPool()

    // ---- Auto-discovery (v3.0) -------------------------------------------
    // Finds every Roku TV / stick on this Wi-Fi (or phone hotspot) so
    // the app works for anyone, not just one TV at one IP. SSDP
    // M-SEARCH with ST roku:ecp is the standard Roku discovery;
    // the subnet sweep is the fallback for links where multicast
    // does not reach the TV (e.g. phone-as-hotspot).
    private data class RokuDevice(val name: String, val ip: String)

    private lateinit var foundDevicesLayout: LinearLayout
    private lateinit var scanStatusText: TextView
    private val foundDevices = mutableListOf<RokuDevice>()
    private val discoveryExecutor = Executors.newCachedThreadPool()
    private val subnetExecutor = Executors.newFixedThreadPool(32)
    @Volatile private var scanning = false

    @Volatile private var httpServer: ServerSocket? = null
    @Volatile private var httpPort: Int = 8080
    @Volatile private var httpRunning: Boolean = false
    @Volatile private var ssdpSocket: MulticastSocket? = null
    @Volatile private var ssdpRunning: Boolean = false
    private var multicastLock: WifiManager.MulticastLock? = null

    private val deviceUuid: String by lazy {
        val prefs = getSharedPreferences("roku_direct", Context.MODE_PRIVATE)
        val existing = prefs.getString("dlna_uuid", null)
        if (existing != null) existing else {
            val fresh = UUID.randomUUID().toString()
            prefs.edit().putString("dlna_uuid", fresh).apply()
            fresh
        }
    }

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

    private val peerListListener = WifiP2pManager.PeerListListener { list ->
        peers.clear()
        peers.addAll(list.deviceList)
        if (peers.isEmpty()) {
            setStatus("Discovery finished: no Wi-Fi Direct peers found. " +
                "Is the TV on? Try again standing in the same room.")
        } else if (pickingPeer) {
            // v3.25: only touch the status while we are waiting for a
            // choice. After a tap the list keeps refreshing, and this
            // line used to overwrite the probe result with
            // "Found N peer(s)" — so the test result never stayed on
            // screen. When a test is running, the status belongs to it.
            setStatus("Found ${peers.size} peer(s). Tap one to connect:")
            showPeerPicker()
        }
    }

    private val connectionListener = WifiP2pManager.ConnectionInfoListener { info ->
        peerPickerDialog?.dismiss()
        if (info.groupFormed) {
            groupOwnerIp = info.groupOwnerAddress?.hostAddress
            setStatus("Wi-Fi Direct group formed. " +
                "Group owner: $groupOwnerIp, this phone is owner: ${info.isGroupOwner}. " +
                "Probing for Roku ECP...")
            probe()
        } else if (groupOwnerIp == null) {
            // v3.24: no group ever formed in this test, so it is safe
            // to say so. If a group formed and then dropped (e.g. Stop
            // pressed on the TV), leave the probe result on screen.
            setStatus("Wi-Fi Direct group not formed (yet).")
        }
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(
                        WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        setStatus("Wi-Fi Direct is OFF. Turn Wi-Fi on and try again.")
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (hasP2pPermission()) {
                        manager.requestPeers(channel, peerListListener)
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    manager.requestConnectionInfo(channel, connectionListener)
                }
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    // Our own device details changed; nothing to do.
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        ipField = findViewById(R.id.ipField)
        movieText = findViewById(R.id.movieText)
        serverText = findViewById(R.id.serverText)
        foundDevicesLayout = findViewById(R.id.foundDevicesLayout)
        scanStatusText = findViewById(R.id.scanStatusText)

        manager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        channel = manager.initialize(this, mainLooper, null)

                // v1.9: Wi-Fi Direct Discover / Probe buttons removed — they
        // never worked (the probe used the default network, so the
        // traffic never went over the direct link). v3.22 restores the
        // flow as a "Test direct link" button that binds to the
        // Wi-Fi Direct network first.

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
        findViewById<Button>(R.id.testDirectLinkButton).setOnClickListener { testDirectLink() }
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
        updateMovieText()
        updateServerText()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        registerReceiver(receiver, filter)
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
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(receiver)
        try {
            unregisterReceiver(plStatusReceiver)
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
        speechRecognizer?.destroy()
        super.onDestroy()
        stopServers()
    }
    // ---- Permissions -------------------------------------------------------

    private fun hasP2pPermission(): Boolean {
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.NEARBY_WIFI_DEVICES
        else
            Manifest.permission.ACCESS_FINE_LOCATION
        return ContextCompat.checkSelfPermission(this, perm) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissionThen(action: () -> Unit) {
        if (hasP2pPermission()) { action(); return }
        val perm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            Manifest.permission.NEARBY_WIFI_DEVICES
        else
            Manifest.permission.ACCESS_FINE_LOCATION
        // Result is not awaited: user taps Discover again after granting.
        ActivityCompat.requestPermissions(this, arrayOf(perm), 42)
        toast("Grant the nearby devices / location permission, then tap Discover again.")
    }

    // ---- Wi-Fi Direct ------------------------------------------------------

    private fun discover() {
        if (!hasP2pPermission()) return
        setStatus("Discovering Wi-Fi Direct peers...")
        manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { setStatus("Discovery started...") }
            override fun onFailure(reason: Int) {
                setStatus("Discovery failed (reason $reason). " +
                    "2 = busy/P2P unsupported, 0 = internal error. " +
                    "Toggle Wi-Fi off/on and retry.")
            }
        })
    }

    private fun showPeerPicker() {
        val names = peers.map {
            "${it.deviceName}  [${it.deviceAddress}] status=${it.status}"
        }.toTypedArray()
        // v3.23: the peer list refreshes on every status change (a tap
        // flips the peer to INVITED), and the old code opened a fresh
        // dialog each time — stacking pop-ups. Dismiss the old one
        // first, and close it as soon as a peer is tapped.
        peerPickerDialog?.dismiss()
        peerPickerDialog = AlertDialog.Builder(this)
            .setTitle("Tap the TV to connect")
            .setItems(names) { _, which ->
                pickingPeer = false
                peerPickerDialog?.dismiss()
                connectTo(peers[which])
            }
            .setNegativeButton("Cancel") { _, _ -> pickingPeer = false }
            .show()
    }

    private fun connectTo(device: WifiP2pDevice) {
        if (!hasP2pPermission()) return
        // v3.26: if the TV is already connected, a second connect()
        // does nothing — no state change, so the connection listener
        // never fires and the probe never runs. Go straight to the
        // connection info, which hands the formed group to probe().
        if (device.status == WifiP2pDevice.CONNECTED) {
            setStatus("Already connected to ${device.deviceName} — probing...")
            manager.requestConnectionInfo(channel, connectionListener)
            return
        }
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = 0 // prefer the TV as group owner
        }
        setStatus("Connecting to ${device.deviceName}...")
        manager.connect(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                setStatus("Connect request sent. The TV may show a " +
                    "mirroring screen instead of a prompt — leave it, " +
                    "the test runs on its own in a few seconds.")
            }
            override fun onFailure(reason: Int) {
                setStatus("Connect failed (reason $reason). " +
                    "This is the expected result if the TV only accepts its own remote.")
            }
        })
    }
    // ---- Roku ECP ----------------------------------------------------------

    // v3.22: direct-link test. The v1.9 attempt failed because
    // isRoku()/post() use the default network, so traffic to
    // 192.168.49.x went out over mobile data ("from /192.0.0.4 ...
    // Target unreachable"). This version first grabs the Wi-Fi
    // Direct link and sends every probe through it, then proves
    // the link with a real keypress.
    //
    // v3.26: the link formed by DeX does not always show up as a
    // framework Network, so findP2pNetwork() missed it. The probe
    // now finds the link by its network interface instead — a p2p*
    // interface, or any interface holding a 192.168.49.x address —
    // and sends the HTTP over a socket bound to that address when
    // no Network object is available.
    private fun probe() {
        setStatus("Direct-link test: looking for the Wi-Fi Direct link...")
        executor.execute {
            val target = findP2pTarget()
            if (target == null) {
                runOnUiThread {
                    setStatus("No Wi-Fi Direct link found. Interfaces I can " +
                        "see: ${describeInterfaces()}. Turn the mirror " +
                        "(DeX) on first, then test again — or wait while " +
                        "the app discovers the TV directly.")
                    pickingPeer = true
                    discover()
                }
                return@execute
            }
            val myAddr = target.localIp.hostAddress ?: "?"
            // v3.27: the TV is the group owner and runs DHCP, so it
            // hands the phone an address on ITS subnet — on this TV
            // 172.29.243.x, not the usual 192.168.49.x. The TV itself
            // is almost certainly the .1 of that subnet (also the DHCP
            // server when the framework exposes one), so try that
            // first. The 192.168.49 guesses stay as fallbacks.
            val gateway = gatewayOf(target.localIp)
            val dhcpServer = try {
                target.network?.let {
                    (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                        .getLinkProperties(it)?.dhcpServerAddress?.hostAddress
                }
            } catch (e: Exception) {
                null
            }
            val candidates = listOfNotNull(
                groupOwnerIp,
                dhcpServer,
                gateway,
                "192.168.49.1",
                "192.168.49.2",
                ipField.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ).distinct()
            for (ip in candidates) {
                if (isRokuOn(ip, target)) {
                    targetIp = ip
                    val code = postOn("/keypress/VolumeUp", ip, target)
                    runOnUiThread {
                        setStatus("DIRECT LINK WORKS — Roku answered at " +
                            "$ip:8060 (this phone's direct address: " +
                            "$myAddr). Test keypress VolumeUp returned " +
                            "HTTP $code. Watch the TV volume.")
                        toast("Direct link works: $ip")
                    }
                    return@execute
                }
            }
            runOnUiThread {
                setStatus("Direct link is up (this phone: $myAddr) but " +
                    "no Roku answered on port 8060 at: " +
                    candidates.joinToString(", ") +
                    ". The TV does not expose remote control on the " +
                    "direct link.")
            }
        }
    }

    /** The .1 of the same subnet as the given address — the group
     *  owner's address when the TV runs DHCP for the direct link. */
    private fun gatewayOf(ip: InetAddress): String? {
        val parts = ip.hostAddress?.split(".") ?: return null
        if (parts.size != 4) return null
        return "${parts[0]}.${parts[1]}.${parts[2]}.1"
    }

    /** What the probe sends its traffic over: the phone's address on
     *  the direct link, plus the framework Network when one exists. */
    private data class P2pTarget(val localIp: InetAddress, val network: Network?)

    /** Find the direct link: first as a framework Network (interface
     *  p2p*, or holding a 192.168.49.x address), then as a raw network
     *  interface — the DeX-formed group is not always exposed as a
     *  Network. Null when no direct link is up. */
    private fun findP2pTarget(): P2pTarget? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        for (n in cm.allNetworks) {
            val lp = cm.getLinkProperties(n) ?: continue
            val iface = lp.interfaceName ?: ""
            val addrs = lp.linkAddresses.mapNotNull { it.address }
                .filterIsInstance<Inet4Address>()
            val local = addrs.firstOrNull() ?: continue
            if (iface.startsWith("p2p") ||
                addrs.any { it.hostAddress?.startsWith("192.168.49.") == true }) {
                return P2pTarget(local, n)
            }
        }
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                val addrs = ni.inetAddresses.asSequence()
                    .filterIsInstance<Inet4Address>().toList()
                val local = addrs.firstOrNull() ?: continue
                if (ni.name.startsWith("p2p") ||
                    addrs.any { it.hostAddress?.startsWith("192.168.49.") == true }) {
                    return P2pTarget(local, null)
                }
            }
        } catch (e: Exception) {
        }
        return null
    }

    /** One-line list of the phone's network interfaces and their IPv4
     *  addresses, for the "no link found" message. */
    private fun describeInterfaces(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().asSequence()
                .map { ni ->
                    ni.name + ":" + ni.inetAddresses.asSequence()
                        .filterIsInstance<Inet4Address>()
                        .joinToString(",") { it.hostAddress ?: "?" }
                }
                .joinToString(" | ")
                .ifEmpty { "none" }
        } catch (e: Exception) {
            "unknown"
        }
    }

    /** device-info check sent over the direct link, not the default. */
    private fun isRokuOn(ip: String, target: P2pTarget): Boolean {
        return if (target.network != null) {
            try {
                val url = URL("http://$ip:8060/query/device-info")
                val conn = target.network.openConnection(url) as HttpURLConnection
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                conn.requestMethod = "GET"
                val body = conn.inputStream.bufferedReader().readText()
                conn.responseCode == 200 && body.contains("device-info")
            } catch (e: Exception) {
                false
            }
        } else {
            val (code, body) = httpRaw(ip, "GET", "/query/device-info", target.localIp)
            code == 200 && body.contains("device-info")
        }
    }

    /** One keypress sent over the direct link. Returns the HTTP code,
     *  or -1 when the connection itself failed. */
    private fun postOn(path: String, ip: String, target: P2pTarget): Int {
        return if (target.network != null) {
            try {
                val url = URL("http://$ip:8060$path")
                val conn = target.network.openConnection(url) as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(ByteArray(0)) }
                conn.responseCode
            } catch (e: Exception) {
                -1
            }
        } else {
            httpRaw(ip, "POST", path, target.localIp).first
        }
    }

    /** Plain HTTP over a socket bound to the direct link's address.
     *  Used when the framework exposes no Network for the link (as
     *  with a DeX-formed group). Returns (status code, body). */
    private fun httpRaw(
        ip: String,
        method: String,
        path: String,
        localIp: InetAddress
    ): Pair<Int, String> {
        return try {
            val sock = Socket()
            sock.bind(InetSocketAddress(localIp, 0))
            sock.connect(InetSocketAddress(ip, 8060), 3000)
            sock.soTimeout = 3000
            val req = "$method $path HTTP/1.1\r\n" +
                "Host: $ip:8060\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
            sock.getOutputStream().write(req.toByteArray(Charsets.UTF_8))
            val body = sock.getInputStream().bufferedReader().readText()
            sock.close()
            val code = Regex("HTTP/1\\.1 (\\d+)").find(body)
                ?.groupValues?.getOrNull(1)?.toIntOrNull() ?: -1
            code to body
        } catch (e: Exception) {
            -1 to ""
        }
    }

    /** Entry point for the "Test direct link" button. */
    private fun testDirectLink() {
        ensurePermissionThen { probe() }
    }

    private fun isRoku(ip: String): Boolean {
        return try {
            val conn = URL("http://$ip:8060/query/device-info")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 2500
            conn.readTimeout = 2500
            conn.requestMethod = "GET"
            val body = conn.inputStream.bufferedReader().readText()
            conn.responseCode == 200 && body.contains("device-info")
        } catch (e: Exception) {
            false
        }
    }

    // ---- Auto-discovery (v3.0) -------------------------------------------

    private fun prefs() =
        getSharedPreferences("roku_direct", Context.MODE_PRIVATE)

    /** Saved Rokus from earlier scans, shown again so the user can
     *  tap to reconnect without scanning every time. */
    private fun loadSavedDevices() {
        foundDevices.clear()
        val saved = prefs().getStringSet("saved_rokus", emptySet()) ?: emptySet()
        for (entry in saved) {
            val sep = entry.indexOf('\u001f')
            if (sep > 0) {
                val name = entry.substring(0, sep)
                val ip = entry.substring(sep + 1)
                if (ip.isNotEmpty() && foundDevices.none { it.ip == ip }) {
                    foundDevices.add(RokuDevice(name, ip))
                }
            }
        }
        foundDevices.sortBy { it.name }
        refreshFoundDevicesList()
        if (foundDevices.isNotEmpty()) {
            scanStatusText.text =
                "Saved Roku(s) — tap one to connect, or Find Rokus to scan again."
        }
    }

    private fun saveDevice(device: RokuDevice) {
        val existing = foundDevices.indexOfFirst { it.ip == device.ip }
        if (existing >= 0) foundDevices[existing] = device
        else foundDevices.add(device)
        foundDevices.sortBy { it.name }
        val set = foundDevices.map { "${it.name}\u001f${it.ip}" }.toSet()
        prefs().edit().putStringSet("saved_rokus", set).apply()
        refreshFoundDevicesList()
    }

    private fun addFoundDevice(device: RokuDevice) {
        val existing = foundDevices.indexOfFirst { it.ip == device.ip }
        if (existing >= 0) {
            if (foundDevices[existing].name != device.name) saveDevice(device)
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
                    setBackgroundResource(R.drawable.btn_dark)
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

    /** Use this Roku from now on: set the IP, remember it, hide the panel. */
    private fun selectDevice(device: RokuDevice) {
        targetIp = device.ip
        ipField.setText(device.ip)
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
        scanStatusText.text = "Scanning $prefix.1 – $prefix.254…"
        val remaining = AtomicInteger(254)
        for (last in 1..254) {
            val ip = "$prefix.$last"
            subnetExecutor.execute {
                try {
                    val name = fetchRokuName(ip, 300)
                    if (name != null) {
                        addFoundDevice(RokuDevice(name, ip))
                        runOnUiThread {
                            scanStatusText.text =
                                "Found ${foundDevices.size} Roku(s) — tap one to connect."
                        }
                    }
                } catch (ignored: Exception) {
                } finally {
                    if (remaining.decrementAndGet() == 0) {
                        scanning = false
                        runOnUiThread {
                            scanStatusText.text = if (foundDevices.isEmpty()) {
                                "No Rokus found on this network — check the TV is on " +
                                    "and on the same Wi-Fi, or enter the IP below."
                            } else {
                                "Network scan finished — found " +
                                    "${foundDevices.size} Roku(s). Tap one to connect."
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
        post("/keypress/$key", ip)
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
    // v3.17: the headphones button shows whether private
    // listening is on — purple while listening, dark grey
    // when off. Called when the service starts/stops, when
    // it ends on its own (via the status broadcast), and in
    // onResume to sync with the service's real state.
    private fun updatePrivateListeningButton(listening: Boolean) {
        findViewById<ImageButton>(R.id.privateListeningButton)
            .setBackgroundResource(
                if (listening) R.drawable.btn_primary else R.drawable.btn_dark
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
        post("/launch/$id", ip)
            }

    private fun launchApp(id: Int) {
        val ip = targetIp ?: ipField.text?.toString()?.trim()
        if (ip.isNullOrEmpty()) { toast("No TV IP yet — enter it above."); return }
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
    // Two paths, in order. Neither uses screen mirroring.
    //  Path A — "Play on TV (try Play on Roku)": POST the video URL to
    //    Roku's Play on Roku app (15985). Roku locked this down in
    //    OS 11.5, so on OS 16 it may open then exit immediately.
    //  Path B — DLNA pull (reliable): this phone is a DLNA media
    //    server; open Roku Media Player on the TV, pick this phone,
    //    and play the movie there. Roku has NO AVTransport DLNA
    //    renderer, so a DLNA *push* will not work — do not try it.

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

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return "%d:%02d:%02d.000".format(h, m, s)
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

    private fun videoFormatOf(name: String): String {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "mkv" -> "mkv"
            "mov" -> "mov"
            "webm" -> "webm"
            else -> "mp4"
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
        val ip = serverIp()
        serverText.text = if (httpRunning) {
            val dlna = if (ssdpRunning) "DLNA server: ON" else "DLNA server: off"
            "Sharing on http://$ip:$httpPort/  •  $dlna\n" +
                "Keep this app open. Stop with 'Stop sharing'."
        } else {
            "Server: off. Phone IP the TV can reach: ${ip ?: "unknown — turn the hotspot on"}"
        }
    }

    /** All non-loopback IPv4 addresses on this phone, with the interface name. */
    private fun phoneIpsWithIface(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        out.add(iface.name to (a.hostAddress ?: continue))
                    }
                }
            }
        } catch (e: Exception) {
            // Ignore; caller handles an empty list.
        }
        return out.distinct()
    }

    /** All non-loopback IPv4 addresses on this phone. */
    private fun phoneIps(): List<String> = phoneIpsWithIface().map { it.second }

    // Cellular interfaces (mobile data) — a carrier CGNAT address
    // can coincidentally share the TV's /24, so serverIp() prefers
    // a Wi-Fi/hotspot interface for the same subnet.
    private fun isCellularIface(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("rmnet") || n.startsWith("ccmni") ||
            n.startsWith("wwan") || n.startsWith("ppp")
    }

    /**
     * The IP the TV can reach. NOT 127.0.0.1. When this phone is the
     * hotspot host, this is the hotspot gateway address (usually the
     * same /24 as the TV, e.g. 10.213.212.x). Prefer an address in the
     * same subnet as the TV, then any 10.x / 192.168.x address.
     */
    private fun serverIp(): String? {
        val ips = phoneIpsWithIface()
        if (ips.isEmpty()) return null
        val tvIp = targetIp ?: ipField.text?.toString()?.trim()
        if (!tvIp.isNullOrEmpty()) {
            val prefix = tvIp.substringBeforeLast('.', "")
            // Same /24 as the TV, preferring a non-cellular
            // (Wi-Fi/hotspot) interface: a carrier CGNAT address
            // can coincidentally share the /24, and the TV can
            // only reach the hotspot address.
            ips.firstOrNull { it.second.startsWith("$prefix.") && !isCellularIface(it.first) }
                ?.let { return it.second }
            ips.firstOrNull { it.second.startsWith("$prefix.") }?.let { return it.second }
        }
        val addrs = ips.map { it.second }
        val nonCell = ips.filter { !isCellularIface(it.first) }.map { it.second }
        return nonCell.firstOrNull { it.startsWith("10.") }
            ?: addrs.firstOrNull { it.startsWith("10.") }
            ?: nonCell.firstOrNull { it.startsWith("192.168.") }
            ?: addrs.firstOrNull { it.startsWith("192.168.") }
            ?: nonCell.firstOrNull { !it.startsWith("192.168.49.") }
            ?: addrs.firstOrNull { !it.startsWith("192.168.49.") }
            ?: addrs.firstOrNull()
    }

    private fun mediaUrl(index: Int): String? {
        val ip = serverIp() ?: return null
        val movie = pickedMovies.getOrNull(index) ?: return null
        // v1.6: the URL must end in .mp4 / .mkv like a real file.
        // Roku uses the extension to work out the format; our old
        // /media/0 URL with no extension left it guessing, and it
        // played the file as a generic stream with no progress bar.
        val ext = movie.name.substringAfterLast('.', "").lowercase()
            .takeIf { it.isNotEmpty() } ?: "mp4"
        return "http://$ip:$httpPort/media/$index.$ext"
    }

    // v1.6: full DLNA protocol info. FLAGS 0170... tells Roku the
    // stream supports time-based and byte-based seeking; the PN
    // tells it the exact MP4 profile. Without these Roku ignored
    // the duration we sent in v1.5 and showed no progress bar.
    private fun dlnaProtocolInfo(movie: PickedMovie): String {
        val flags = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;" +
            "DLNA.ORG_FLAGS=01700000000000000000000000000000"
        val pn = when (movie.mime) {
            "video/mp4" -> if (movie.height >= 720)
                "DLNA.ORG_PN=AVC_MP4_HP_HD_AAC" else "DLNA.ORG_PN=AVC_MP4_MP_SD_AAC"
            else -> null
        }
        return if (pn != null) "http-get:*:${movie.mime}:$pn;$flags"
        else "http-get:*:${movie.mime}:$flags"
    }
    // Serves the chosen file(s) with Range / partial-content support,
    // which Roku needs to seek. Also serves the DLNA device description
    // and ContentDirectory SOAP endpoint on the same port.

    private fun startHttpServer(): Boolean {
        if (httpRunning) return true
        val port = 8080
        return try {
            val server = ServerSocket(port)
            httpServer = server
            httpPort = port
            httpRunning = true
            movieExecutor.execute {
                while (httpRunning) {
                    try {
                        val socket = server.accept()
                        movieExecutor.execute { handleHttp(socket) }
                    } catch (e: Exception) {
                        if (httpRunning) {
                            // Accept failed; keep looping unless stopped.
                        }
                    }
                }
            }
            true
        } catch (e: Exception) {
            // Port 8080 busy — try 8081 once, so the feature still works.
            try {
                val server = ServerSocket(8081)
                httpServer = server
                httpPort = 8081
                httpRunning = true
                movieExecutor.execute {
                    while (httpRunning) {
                        try {
                            val socket = server.accept()
                            movieExecutor.execute { handleHttp(socket) }
                        } catch (ignored: Exception) {
                        }
                    }
                }
                true
            } catch (e2: Exception) {
                httpRunning = false
                runOnUiThread {
                    setStatus("Could not start the sharing server: ${e2.message}")
                }
                false
            }
        }
    }

    private fun handleHttp(socket: Socket) {
        try {
            socket.soTimeout = 15000
            val input = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = input.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val rawPath = parts[1].substringBefore('?')
            val headers = mutableMapOf<String, String>()
            var line: String?
            while (input.readLine().also { line = it } != null && line!!.isNotEmpty()) {
                val idx = line!!.indexOf(':')
                if (idx > 0) {
                    headers[line!!.substring(0, idx).trim().lowercase()] =
                        line!!.substring(idx + 1).trim()
                }
            }
            // SOAP bodies are sent after the headers; read them by length.
            var body = ""
            if (method == "POST") {
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                if (len > 0) {
                    val buf = CharArray(len)
                    var read = 0
                    while (read < len) {
                        val n = input.read(buf, read, len - read)
                        if (n < 0) break
                        read += n
                    }
                    body = String(buf, 0, read)
                }
            }
            val out = socket.getOutputStream()
            when {
                rawPath == "/devicedesc.xml" -> {
                    sendText(out, 200, "OK", deviceDescXml(), "text/xml; charset=utf-8")
                }
                rawPath == "/cds/scpd.xml" || rawPath == "/cm/scpd.xml" -> {
                    sendText(out, 200, "OK", scpdXml(rawPath), "text/xml; charset=utf-8")
                }
                rawPath == "/cds/control" -> {
                    sendText(out, 200, "OK", cdsControlResponse(body), "text/xml; charset=utf-8")
                }
                rawPath == "/cm/control" -> {
                    sendText(out, 200, "OK", connectionManagerResponse(), "text/xml; charset=utf-8")
                }
                rawPath.startsWith("/media/") -> {
                    // v1.6: URLs now end in .mp4/.mkv, so strip the
                    // extension before parsing the index.
                    val seg = rawPath.removePrefix("/media/")
                        .substringBefore('.')
                    val idx = seg.toIntOrNull()
                    val movie = if (idx != null && idx in pickedMovies.indices) pickedMovies[idx] else null
                    if (movie == null) {
                        sendText(out, 404, "Not Found", "No such movie.", "text/plain")
                    } else {
                        serveFile(out, movie, headers["range"], method == "HEAD")
                    }
                }
                else -> {
                    sendText(out, 404, "Not Found", "Roku Direct Remote sharing server.", "text/plain")
                }
            }
            out.flush()
        } catch (e: Exception) {
            // Client went away; nothing to show the user.
        } finally {
            try { socket.close() } catch (ignored: Exception) {}
        }
    }

    private fun sendText(out: java.io.OutputStream, code: Int, reason: String, body: String, mime: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
    }

    private fun serveFile(
        out: java.io.OutputStream,
        movie: PickedMovie,
        rangeHeader: String?,
        headOnly: Boolean
    ) {
        val pfd = try {
            contentResolver.openFileDescriptor(movie.uri, "r")
        } catch (e: Exception) {
            sendText(out, 500, "Internal Server Error", "Cannot open file.", "text/plain")
            return
        } ?: run {
            sendText(out, 500, "Internal Server Error", "Cannot open file.", "text/plain")
            return
        }
        pfd.use {
            val stream = java.io.FileInputStream(pfd.fileDescriptor)
            stream.use {
                val size = if (movie.size > 0) movie.size else pfd.statSize
            var start = 0L
            var end = if (size > 0) size - 1 else -1L
            var partial = false
            if (rangeHeader != null && size > 0) {
                val m = Regex("bytes=(\\d*)-(\\d*)").find(rangeHeader)
                if (m != null) {
                    val s = m.groupValues[1]
                    val e = m.groupValues[2]
                    if (s.isNotEmpty()) start = s.toLong().coerceIn(0, size - 1)
                    if (e.isNotEmpty()) end = e.toLong().coerceIn(start, size - 1)
                    partial = true
                }
            }
            val length = if (size > 0) end - start + 1 else -1L
            val head = StringBuilder()
            if (partial) {
                head.append("HTTP/1.1 206 Partial Content\r\n")
                head.append("Content-Range: bytes $start-$end/$size\r\n")
            } else {
                head.append("HTTP/1.1 200 OK\r\n")
            }
            head.append("Content-Type: ${movie.mime}\r\n")
            head.append("Accept-Ranges: bytes\r\n")
            head.append("ContentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0\r\n")
            head.append("transferMode.dlna.org: Streaming\r\n")
            if (length >= 0) head.append("Content-Length: $length\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            if (headOnly) return
                // v1.6: seek with the file channel, not InputStream.skip().
                // skip() on a SAF stream can stop short or crawl through
                // a 1GB file, so a Range request for the end of the file
                // (where the MP4 index lives) returned the wrong bytes
                // and Roku gave up on seeking.
                try {
                    stream.channel.position(start)
                } catch (ignored: Exception) {
                    var skipped = 0L
                    while (skipped < start) {
                        val n = stream.skip(start - skipped)
                        if (n <= 0) break
                        skipped += n
                    }
                }
            val buf = ByteArray(64 * 1024)
            var remaining = length
            while (true) {
                val want = if (remaining >= 0) minOf(buf.size.toLong(), remaining).toInt() else buf.size
                if (want <= 0) break
                val n = stream.read(buf, 0, want)
                if (n < 0) break
                out.write(buf, 0, n)
                if (remaining >= 0) {
                    remaining -= n
                    if (remaining <= 0) break
                }
            }
            out.flush()
            }
        }
    }

    // ---- Minimal DLNA / UPnP server ----------------------------------------
    // SSDP (UDP 1900, multicast 239.255.255.250) + ContentDirectory.
    // This is a *pull* server: Roku Media Player browses it. Roku has
    // no AVTransport renderer, so nothing here can push a file to it.

    private fun startDlna() {
        if (pickedMovies.isEmpty()) {
            toast("Choose a movie file first.")
            return
        }
        if (!startHttpServer()) return
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startSsdp()
        runOnUiThread {
            updateServerText()
            setStatus("DLNA server is on. On the TV, open Roku Media Player, " +
                "pick 'Roku Direct Remote Media Server', and play the movie there.")
        }
    }

    private fun startSsdp() {
        if (ssdpRunning) return
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("roku-dlna")
            lock.setReferenceCounted(true)
            lock.acquire()
            multicastLock = lock
            // v1.3 fix: when this phone IS the hotspot, the SSDP socket
            // must be bound to the hotspot interface (e.g. 10.213.212.23),
            // not the default interface (usually mobile data). Joining
            // the multicast group on the default interface meant the
            // TV never saw our NOTIFYs and we never saw its M-SEARCHes
            // — Roku Media Player showed no server at all.
            val myIp = serverIp()
            val iface = try {
                if (myIp != null) NetworkInterface.getByInetAddress(
                    InetAddress.getByName(myIp)) else null
            } catch (e: Exception) { null }
            val socket = MulticastSocket(1900)
            socket.reuseAddress = true
            try { socket.timeToLive = 2 } catch (ignored: Exception) {}
            if (iface != null) {
                try { socket.networkInterface = iface } catch (ignored: Exception) {}
            }
            val group = InetSocketAddress(
                InetAddress.getByName("239.255.255.250"), 1900)
            if (iface != null) {
                socket.joinGroup(group, iface)
            } else {
                socket.joinGroup(InetAddress.getByName("239.255.255.250"))
            }
            ssdpSocket = socket
            ssdpRunning = true
            movieExecutor.execute {
                while (ssdpRunning) {
                    try {
                        val buf = ByteArray(2048)
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        if (text.contains("M-SEARCH", ignoreCase = true)) {
                            respondToSearch(packet)
                        }
                    } catch (e: Exception) {
                        if (!ssdpRunning) break
                    }
                }
            }
            // Announce ourselves now, and every 45 s while running.
            movieExecutor.execute {
                repeat(3) { sendNotifyAlive() }
                while (ssdpRunning) {
                    try { Thread.sleep(45_000) } catch (ignored: InterruptedException) { break }
                    if (ssdpRunning) sendNotifyAlive()
                }
            }
        } catch (e: Exception) {
            runOnUiThread { setStatus("DLNA announce failed: ${e.message}") }
        }
    }

    private fun gmtDate(): String {
        val fmt = java.text.SimpleDateFormat(
            "EEE, dd MMM yyyy HH:mm:ss z", java.util.Locale.US)
        fmt.timeZone = java.util.TimeZone.getTimeZone("GMT")
        return fmt.format(java.util.Date())
    }

    private fun sendNotify(nt: String, usn: String) {
        val socket = ssdpSocket ?: return
        val ip = serverIp() ?: return
        val location = "http://$ip:$httpPort/devicedesc.xml"
        val msg = "NOTIFY * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "CACHE-CONTROL: max-age=1800\r\n" +
            "LOCATION: $location\r\n" +
            "NT: $nt\r\n" +
            "NTS: ssdp:alive\r\n" +
            "SERVER: Android/14 UPnP/1.0 RokuDirectRemote/1.3\r\n" +
            "USN: $usn\r\n\r\n"
        try {
            val bytes = msg.toByteArray(Charsets.UTF_8)
            val packet = DatagramPacket(
                bytes, bytes.size, InetAddress.getByName("239.255.255.250"), 1900
            )
            socket.send(packet)
        } catch (ignored: Exception) {
        }
    }

    private fun sendNotifyAlive() {
        // Send all three NOTIFY variants: some players only listen
        // for upnp:rootdevice, some only for the MediaServer type.
        sendNotify("upnp:rootdevice", "uuid:$deviceUuid::upnp:rootdevice")
        sendNotify("uuid:$deviceUuid", "uuid:$deviceUuid")
        sendNotify(
            "urn:schemas-upnp-org:device:MediaServer:1",
            "uuid:$deviceUuid::urn:schemas-upnp-org:device:MediaServer:1")
    }

    private fun sendSsdpResponse(
        address: InetAddress, port: Int, st: String, usn: String
    ) {
        val socket = ssdpSocket ?: return
        val ip = serverIp() ?: return
        val location = "http://$ip:$httpPort/devicedesc.xml"
        val msg = "HTTP/1.1 200 OK\r\n" +
            "CACHE-CONTROL: max-age=1800\r\n" +
            "DATE: ${gmtDate()}\r\n" +
            "EXT:\r\n" +
            "LOCATION: $location\r\n" +
            "SERVER: Android/14 UPnP/1.0 RokuDirectRemote/1.3\r\n" +
            "ST: $st\r\n" +
            "USN: $usn\r\n\r\n"
        try {
            val bytes = msg.toByteArray(Charsets.UTF_8)
            val packet = DatagramPacket(bytes, bytes.size, address, port)
            // Reply on the SSDP socket itself, so it goes out on the
            // hotspot interface with the right source IP. A fresh
            // DatagramSocket() picked the wrong (mobile-data) interface.
            socket.send(packet)
        } catch (ignored: Exception) {
        }
    }

    private fun respondToSearch(request: DatagramPacket) {
        val text = String(request.data, 0, request.length, Charsets.UTF_8)
        val st = Regex("ST:\\s*(.+)", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.trim()?.trimEnd('\r') ?: return
        val addr = request.address
        val port = request.port
        when {
            st == "ssdp:all" -> {
                sendSsdpResponse(addr, port, "upnp:rootdevice",
                    "uuid:$deviceUuid::upnp:rootdevice")
                sendSsdpResponse(addr, port, "uuid:$deviceUuid", "uuid:$deviceUuid")
                sendSsdpResponse(addr, port,
                    "urn:schemas-upnp-org:device:MediaServer:1",
                    "uuid:$deviceUuid::urn:schemas-upnp-org:device:MediaServer:1")
            }
            st == "upnp:rootdevice" -> sendSsdpResponse(addr, port, st,
                "uuid:$deviceUuid::upnp:rootdevice")
            st.contains("MediaServer", ignoreCase = true) -> sendSsdpResponse(
                addr, port, st,
                "uuid:$deviceUuid::urn:schemas-upnp-org:device:MediaServer:1")
            st.contains(deviceUuid, ignoreCase = true) -> sendSsdpResponse(
                addr, port, st, "uuid:$deviceUuid")
            else -> return
        }
    }

    private fun stopServers() {
        httpRunning = false
        ssdpRunning = false
        try { httpServer?.close() } catch (ignored: Exception) {}
        httpServer = null
        try { ssdpSocket?.leaveGroup(InetAddress.getByName("239.255.255.250")) } catch (ignored: Exception) {}
        try { ssdpSocket?.close() } catch (ignored: Exception) {}
        ssdpSocket = null
        try { multicastLock?.release() } catch (ignored: Exception) {}
        multicastLock = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runOnUiThread { updateServerText() }
    }

    private fun xmlEscape(s: String): String {
        return s.replace("&", "&amp;").replace("<", "&lt;")
            .replace(">", "&gt;").replace("\"", "&quot;")
    }

    private fun deviceDescXml(): String {
        val ip = serverIp() ?: "127.0.0.1"
        val base = "http://$ip:$httpPort"
        return """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
    <friendlyName>Roku Direct Remote Media Server</friendlyName>
    <manufacturer>Roku Direct Remote</manufacturer>
    <modelName>Roku Direct Remote</modelName>
    <UDN>uuid:$deviceUuid</UDN>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
        <controlURL>/cds/control</controlURL>
        <eventSubURL>/cds/event</eventSubURL>
        <SCPDURL>/cds/scpd.xml</SCPDURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <controlURL>/cm/control</controlURL>
        <eventSubURL>/cm/event</eventSubURL>
        <SCPDURL>/cm/scpd.xml</SCPDURL>
      </service>
    </serviceList>
    <presentationURL>$base/</presentationURL>
  </device>
</root>"""
    }

    private fun scpdXml(path: String): String {
        return if (path.contains("/cds/")) {
            """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>Browse</name>
      <argumentList>
        <argument><name>ObjectID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ObjectID</relatedStateVariable></argument>
        <argument><name>BrowseFlag</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_BrowseFlag</relatedStateVariable></argument>
        <argument><name>Filter</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Filter</relatedStateVariable></argument>
        <argument><name>StartingIndex</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Index</relatedStateVariable></argument>
        <argument><name>RequestedCount</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>SortCriteria</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SortCriteria</relatedStateVariable></argument>
        <argument><name>Result</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable></argument>
        <argument><name>NumberReturned</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>TotalMatches</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>UpdateID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_UpdateID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action><name>GetSearchCapabilities</name>
      <argumentList>
        <argument><name>SearchCaps</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action><name>GetSortCapabilities</name>
      <argumentList>
        <argument><name>SortCaps</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action><name>GetSystemUpdateID</name>
      <argumentList>
        <argument><name>Id</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_UpdateID</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ObjectID</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_BrowseFlag</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Filter</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Index</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Count</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SortCriteria</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Result</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_UpdateID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>SystemUpdateID</name><dataType>ui4</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""
        } else {
            """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action><name>GetProtocolInfo</name>
      <argumentList>
        <argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument>
        <argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""
        }
    }

    private fun connectionManagerResponse(): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:GetProtocolInfoResponse xmlns:u="urn:schemas-upnp-org:service:ConnectionManager:1">
      <Source>http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000,http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_MP_SD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000,http-get:*:video/x-matroska:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000</Source>
      <Sink></Sink>
    </u:GetProtocolInfoResponse>
  </s:Body>
</s:Envelope>"""
    }

    private fun cdsControlResponse(soapBody: String): String {
        // v1.3: answer the action actually asked for. Roku asks
        // GetSearchCapabilities / GetSortCapabilities during discovery;
        // answering those with a Browse response broke the handshake.
        if (soapBody.contains("GetSearchCapabilities")) {
            return soapEnvelope("u:GetSearchCapabilitiesResponse",
                "urn:schemas-upnp-org:service:ContentDirectory:1",
                "<SearchCaps></SearchCaps>")
        }
        if (soapBody.contains("GetSortCapabilities")) {
            return soapEnvelope("u:GetSortCapabilitiesResponse",
                "urn:schemas-upnp-org:service:ContentDirectory:1",
                "<SortCaps></SortCaps>")
        }
        if (soapBody.contains("GetSystemUpdateID")) {
            return soapEnvelope("u:GetSystemUpdateIDResponse",
                "urn:schemas-upnp-org:service:ContentDirectory:1",
                "<Id>1</Id>")
        }
        return browseResponse(soapBody)
    }

    private fun soapEnvelope(action: String, ns: String, inner: String): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <$action xmlns:u="$ns">
      $inner
    </$action>
  </s:Body>
</s:Envelope>"""
    }

    private fun didlContainer(id: String, parentId: String, title: String): String {
        return """<container id="$id" parentID="$parentId" restricted="1"><dc:title>${xmlEscape(title)}</dc:title><upnp:class>object.container</upnp:class></container>"""
    }

    private fun didlItem(idx: Int): String {
        val movie = pickedMovies[idx]
        val url = mediaUrl(idx) ?: ""
        val attrs = StringBuilder()
        if (movie.durationMs > 0) {
            attrs.append(" duration=\"${formatDuration(movie.durationMs)}\"")
        }
        if (movie.width > 0 && movie.height > 0) {
            attrs.append(" resolution=\"${movie.width}x${movie.height}\"")
        }
        if (movie.size > 0) {
            attrs.append(" size=\"${movie.size}\"")
        }
        return """<item id="movie-$idx" parentID="video" restricted="1"><dc:title>${xmlEscape(movie.name)}</dc:title><upnp:class>object.item.videoItem.movie</upnp:class><res protocolInfo="${dlnaProtocolInfo(movie)}"$attrs>${xmlEscape(url)}</res></item>"""
    }

    private fun browseResponse(soapBody: String): String {
        val objectId = Regex("<ObjectID>(.*?)</ObjectID>")
            .find(soapBody)?.groupValues?.get(1) ?: "0"
        val browseFlag = Regex("<BrowseFlag>(.*?)</BrowseFlag>")
            .find(soapBody)?.groupValues?.get(1) ?: "BrowseDirectChildren"
        val didl = StringBuilder()
        didl.append("""<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""")
        var count = 0
        // v1.3: DLNA browsers expect a container at the root, and a
        // container's own metadata when BrowseFlag is BrowseMetadata.
        // Returning bare items for ObjectID 0 made Roku Media Player
        // show nothing even when it did find the server.
        if (browseFlag.contains("BrowseMetadata", ignoreCase = true)) {
            when {
                objectId == "0" -> {
                    didl.append(didlContainer("0", "-1", "Roku Direct Remote"))
                    count = 1
                }
                objectId == "video" -> {
                    didl.append(didlContainer("video", "0", "Videos"))
                    count = 1
                }
                objectId.startsWith("movie-") -> {
                    val idx = objectId.removePrefix("movie-").toIntOrNull()
                    if (idx != null && idx in pickedMovies.indices) {
                        didl.append(didlItem(idx))
                        count = 1
                    }
                }
            }
        } else if (objectId == "0") {
            didl.append(didlContainer("video", "0", "Videos"))
            count = 1
        } else if (objectId == "video") {
            for (i in pickedMovies.indices) {
                didl.append(didlItem(i))
                count++
            }
        } else if (objectId.startsWith("movie-")) {
            val idx = objectId.removePrefix("movie-").toIntOrNull()
            if (idx != null && idx in pickedMovies.indices) {
                didl.append(didlItem(idx))
                count = 1
            }
        }
        didl.append("</DIDL-Lite>")
        val escaped = xmlEscape(didl.toString())
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
      <Result>$escaped</Result>
      <NumberReturned>$count</NumberReturned>
      <TotalMatches>$count</TotalMatches>
      <UpdateID>1</UpdateID>
    </u:BrowseResponse>
  </s:Body>
</s:Envelope>"""
    }

    // ---- Play on Roku (Path A) ---------------------------------------------
    // POST the video URL to Roku's Play on Roku app (15985). Roku
    // locked this down in OS 11.5, so on OS 16 it may open and then
    // exit immediately — that is expected, use DLNA (Path B) then.

    private fun playOnRoku() {
        if (pickedMovies.isEmpty()) {
            toast("Choose a movie file first.")
            return
        }
        val tvIp = targetIp ?: ipField.text?.toString()?.trim()
        if (tvIp.isNullOrEmpty()) {
            toast("No TV IP yet — enter it above.")
            return
        }
        if (!startHttpServer()) return
        val movie = pickedMovies[0]
        val url = mediaUrl(0)
        if (url == null) {
            setStatus("Could not work out this phone's hotspot IP — turn the hotspot on and try again.")
            return
        }
        val encodedUrl = URLEncoder.encode(url, "UTF-8")
        val encodedName = URLEncoder.encode(movie.name, "UTF-8")
        val format = videoFormatOf(movie.name)
        val query = "t=v&u=$encodedUrl&videoName=$encodedName&videoFormat=$format"
        executor.execute {
            val code1 = postCode("/input/15985?$query", tvIp)
            var code = code1
            var triedLaunch = false
            if (code1 != 200) {
                triedLaunch = true
                code = postCode("/launch/15985?$query", tvIp)
            }
            runOnUiThread {
                updateServerText()
                if (code == 200) {
                    setStatus("Play on Roku sent (HTTP 200)${if (triedLaunch) " via /launch" else " via /input"}. " +
                        "Watch the TV — if it opens then exits, use the DLNA server instead.")
                } else {
                    setStatus("Play on Roku did not start (HTTP $code). " +
                        "That is the known OS 11.5+ lock-down — use the DLNA server below instead.")
                }
            }
        }
    }
}
