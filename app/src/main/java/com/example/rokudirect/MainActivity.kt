package com.example.rokudirect

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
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
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var manager: WifiP2pManager
    private lateinit var channel: WifiP2pManager.Channel
    private lateinit var statusText: TextView
    private lateinit var ipField: EditText
    private lateinit var movieText: TextView
    private lateinit var serverText: TextView

    private val executor = Executors.newSingleThreadExecutor()
    private val peers = mutableListOf<WifiP2pDevice>()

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
        val size: Long
    )

    private val pickedMovies = mutableListOf<PickedMovie>()
    private val movieExecutor = Executors.newCachedThreadPool()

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
                if (pickedMovies.none { it.uri == uri }) {
                    pickedMovies.add(PickedMovie(uri, name, mime, size))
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
        } else {
            setStatus("Found ${peers.size} peer(s). Tap one to connect:")
            showPeerPicker()
        }
    }

    private val connectionListener = WifiP2pManager.ConnectionInfoListener { info ->
        if (info.groupFormed) {
            groupOwnerIp = info.groupOwnerAddress?.hostAddress
            setStatus("Wi-Fi Direct group formed. " +
                "Group owner: $groupOwnerIp, this phone is owner: ${info.isGroupOwner}. " +
                "Probing for Roku ECP...")
            probe()
        } else {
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

        manager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        channel = manager.initialize(this, mainLooper, null)

        findViewById<Button>(R.id.discoverButton).setOnClickListener {
            ensurePermissionThen { discover() }
        }
        findViewById<Button>(R.id.probeButton).setOnClickListener { probe() }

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

        findViewById<Button>(R.id.netflixButton).setOnClickListener { launchApp(12) }
        findViewById<Button>(R.id.primeButton).setOnClickListener { launchApp(13) }

        // Play Movie (v2) — unchanged remote buttons above; these are new.
        findViewById<Button>(R.id.pickMovieButton).setOnClickListener {
            pickMoviesLauncher.launch(arrayOf("video/*"))
        }
        findViewById<Button>(R.id.playOnRokuButton).setOnClickListener { playOnRoku() }
        findViewById<Button>(R.id.dlnaButton).setOnClickListener { startDlna() }
        findViewById<Button>(R.id.stopServerButton).setOnClickListener { stopServers() }
        findViewById<Button>(R.id.mediaPlayerButton).setOnClickListener { launchApp(2213) }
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
    }

    override fun onPause() {
        super.onPause()
        unregisterReceiver(receiver)
    }

    override fun onDestroy() {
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
        AlertDialog.Builder(this)
            .setTitle("Tap the TV to connect")
            .setItems(names) { _, which -> connectTo(peers[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun connectTo(device: WifiP2pDevice) {
        if (!hasP2pPermission()) return
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = 0 // prefer the TV as group owner
        }
        setStatus("Connecting to ${device.deviceName}...")
        manager.connect(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                setStatus("Connect request sent. Watch the TV for a prompt. " +
                    "If nothing appears in 30 seconds, the TV refused or ignored it.")
            }
            override fun onFailure(reason: Int) {
                setStatus("Connect failed (reason $reason). " +
                    "This is the expected result if the TV only accepts its own remote.")
            }
        })
    }
    // ---- Roku ECP ----------------------------------------------------------

    /** Try each candidate address for a Roku answering on port 8060. */
    private fun probe() {
        val candidates = listOfNotNull(
            groupOwnerIp,
            "192.168.49.1",
            ipField.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        ).distinct()
        executor.execute {
            for (ip in candidates) {
                if (isRoku(ip)) {
                    targetIp = ip
                    runOnUiThread {
                        setStatus("Roku found at $ip:8060. Remote buttons are live.")
                        toast("Connected target: $ip")
                    }
                    return@execute
                }
            }
            runOnUiThread {
                setStatus("No Roku answered on port 8060 at: " +
                    candidates.joinToString(", ") +
                    ". Direct connection did not reach ECP — see troubleshooting.")
            }
        }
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

    private fun bindKey(buttonId: Int, key: String) {
        findViewById<Button>(buttonId).setOnClickListener { sendKey(key) }
    }

    private fun sendKey(key: String) {
        val ip = targetIp ?: ipField.text?.toString()?.trim()
        if (ip.isNullOrEmpty()) { toast("No target IP yet — Probe first."); return }
        post("/keypress/$key", ip)
    }

    private fun launchApp(id: Int) {
        val ip = targetIp ?: ipField.text?.toString()?.trim()
        if (ip.isNullOrEmpty()) { toast("No target IP yet — Probe first."); return }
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
                "${i + 1}. ${m.name} (${m.mime})"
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

    /** All non-loopback IPv4 addresses on this phone. */
    private fun phoneIps(): List<String> {
        val out = mutableListOf<String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val addrs = ifaces.nextElement().inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress) {
                        out.add(a.hostAddress ?: continue)
                    }
                }
            }
        } catch (e: Exception) {
            // Ignore; caller handles an empty list.
        }
        return out.distinct()
    }

    /**
     * The IP the TV can reach. NOT 127.0.0.1. When this phone is the
     * hotspot host, this is the hotspot gateway address (usually the
     * same /24 as the TV, e.g. 10.213.212.x). Prefer an address in the
     * same subnet as the TV, then any 10.x / 192.168.x address.
     */
    private fun serverIp(): String? {
        val ips = phoneIps()
        if (ips.isEmpty()) return null
        val tvIp = targetIp ?: ipField.text?.toString()?.trim()
        if (!tvIp.isNullOrEmpty()) {
            val prefix = tvIp.substringBeforeLast('.', "")
            ips.firstOrNull { it.startsWith("$prefix.") }?.let { return it }
        }
        return ips.firstOrNull { it.startsWith("10.") }
            ?: ips.firstOrNull { it.startsWith("192.168.") }
            ?: ips.firstOrNull { !it.startsWith("192.168.49.") }
            ?: ips.firstOrNull()
    }

    private fun mediaUrl(index: Int): String? {
        val ip = serverIp() ?: return null
        return "http://$ip:$httpPort/media/$index"
    }

    // ---- Tiny HTTP server (port 8080) --------------------------------------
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
                    sendText(out, 200, "OK", browseResponse(body), "text/xml; charset=utf-8")
                }
                rawPath == "/cm/control" -> {
                    sendText(out, 200, "OK", connectionManagerResponse(), "text/xml; charset=utf-8")
                }
                rawPath.startsWith("/media/") -> {
                    val idx = rawPath.removePrefix("/media/").toIntOrNull()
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
        val input = try {
            contentResolver.openInputStream(movie.uri)
        } catch (e: Exception) {
            sendText(out, 500, "Internal Server Error", "Cannot open file.", "text/plain")
            return
        } ?: run {
            sendText(out, 500, "Internal Server Error", "Cannot open file.", "text/plain")
            return
        }
        input.use { stream ->
            val size = movie.size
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
            if (length >= 0) head.append("Content-Length: $length\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.UTF_8))
            out.flush()
            if (headOnly) return
            // Skip to the requested start (skip() may skip less).
            var skipped = 0L
            while (skipped < start) {
                val n = stream.skip(start - skipped)
                if (n <= 0) break
                skipped += n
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
            val socket = MulticastSocket(1900)
            socket.reuseAddress = true
            socket.joinGroup(InetAddress.getByName("239.255.255.250"))
            ssdpSocket = socket
            ssdpRunning = true
            movieExecutor.execute {
                val buf = ByteArray(2048)
                while (ssdpRunning) {
                    try {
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

    private fun sendNotifyAlive() {
        val socket = ssdpSocket ?: return
        val ip = serverIp() ?: return
        val location = "http://$ip:$httpPort/devicedesc.xml"
        val usn = "uuid:$deviceUuid::urn:schemas-upnp-org:device:MediaServer:1"
        val msg = "NOTIFY * HTTP/1.1\r\n" +
            "HOST: 239.255.255.250:1900\r\n" +
            "CACHE-CONTROL: max-age=1800\r\n" +
            "LOCATION: $location\r\n" +
            "NT: urn:schemas-upnp-org:device:MediaServer:1\r\n" +
            "NTS: ssdp:alive\r\n" +
            "SERVER: Android/14 UPnP/1.0 RokuDirectRemote/1.1\r\n" +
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

    private fun respondToSearch(request: DatagramPacket) {
        val text = String(request.data, 0, request.length, Charsets.UTF_8)
        val st = Regex("ST:\\s*(.+)", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.trim() ?: return
        val wanted = st == "ssdp:all" ||
            st == "upnp:rootdevice" ||
            st.contains("MediaServer", ignoreCase = true)
        if (!wanted) return
        val ip = serverIp() ?: return
        val location = "http://$ip:$httpPort/devicedesc.xml"
        val usn = "uuid:$deviceUuid::urn:schemas-upnp-org:device:MediaServer:1"
        val msg = "HTTP/1.1 200 OK\r\n" +
            "CACHE-CONTROL: max-age=1800\r\n" +
            "DATE: ${java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", java.util.Locale.US).format(java.util.Date())}\r\n" +
            "EXT:\r\n" +
            "LOCATION: $location\r\n" +
            "SERVER: Android/14 UPnP/1.0 RokuDirectRemote/1.1\r\n" +
            "ST: $st\r\n" +
            "USN: $usn\r\n\r\n"
        try {
            val bytes = msg.toByteArray(Charsets.UTF_8)
            val packet = DatagramPacket(bytes, bytes.size, request.address, request.port)
            // Respond on a plain socket so the reply goes back unicast.
            val reply = java.net.DatagramSocket()
            reply.send(packet)
            reply.close()
        } catch (ignored: Exception) {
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
      <Source>http-get:*:video/mp4:*,http-get:*:video/x-matroska:*</Source>
      <Sink></Sink>
    </u:GetProtocolInfoResponse>
  </s:Body>
</s:Envelope>"""
    }

    private fun browseResponse(soapBody: String): String {
        val objectId = Regex("<ObjectID>(.*?)</ObjectID>")
            .find(soapBody)?.groupValues?.get(1) ?: "0"
        val didl = StringBuilder()
        didl.append("""<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""")
        var count = 0
        if (objectId == "0") {
            for ((i, movie) in pickedMovies.withIndex()) {
                val url = mediaUrl(i) ?: continue
                didl.append("""<item id="movie-$i" parentID="0" restricted="1">""")
                didl.append("""<dc:title>${xmlEscape(movie.name)}</dc:title>""")
                didl.append("""<upnp:class>object.item.videoItem.movie</upnp:class>""")
                didl.append("""<res protocolInfo="http-get:*:${movie.mime}:*" size="${movie.size}">${xmlEscape(url)}</res>""")
                didl.append("</item>")
                count++
            }
        } else if (objectId.startsWith("movie-")) {
            val idx = objectId.removePrefix("movie-").toIntOrNull()
            if (idx != null && idx in pickedMovies.indices) {
                val movie = pickedMovies[idx]
                val url = mediaUrl(idx) ?: ""
                didl.append("""<item id="movie-$idx" parentID="0" restricted="1">""")
                didl.append("""<dc:title>${xmlEscape(movie.name)}</dc:title>""")
                didl.append("""<upnp:class>object.item.videoItem.movie</upnp:class>""")
                didl.append("""<res protocolInfo="http-get:*:${movie.mime}:*" size="${movie.size}">${xmlEscape(url)}</res>""")
                didl.append("</item>")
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
            toast("No target IP yet — Probe first.")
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
