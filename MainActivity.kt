package com.example.rokudirect

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var manager: WifiP2pManager
    private lateinit var channel: WifiP2pManager.Channel
    private lateinit var statusText: TextView
    private lateinit var ipField: EditText

    private val executor = Executors.newSingleThreadExecutor()
    private val peers = mutableListOf<WifiP2pDevice>()

    @Volatile private var groupOwnerIp: String? = null
    @Volatile private var targetIp: String? = null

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

    private fun setStatus(text: String) { statusText.text = text }
    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
