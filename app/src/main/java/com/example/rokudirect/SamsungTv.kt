package com.example.rokudirect

import android.util.Base64
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * PROTOTYPE (2026-12-12, local only — not in the public release):
 * Samsung Tizen TV remote client, hand-rolled like
 * PrivateListening.kt so the app needs no new dependencies.
 *
 * Protocol (from open-source docs: samsungtvws and friends):
 *  - Device info: GET http://<ip>:8001/api/v2/ returns JSON with
 *    device.name / modelName / wifiMac / PowerState.
 *  - Control: wss://<ip>:8002/api/v2/channels/samsung.remote.control
 *    ?name=<base64 app name>[&token=<token>]. The TV uses a
 *    self-signed certificate, so this client trusts any cert
 *    for this connection only.
 *  - First connect without a token: the TV shows an Allow
 *    prompt. On accept it sends
 *    {"event":"ms.channel.connect","data":{"token":"12345678",...}}
 *    Persist that token and pass it on later connects; no
 *    prompt then. "ms.channel.unauthorized" means the user
 *    denied the prompt or the TV blocks this phone.
 *  - Send a key as one JSON text frame:
 *    {"method":"ms.remote.control","params":{"Cmd":"Click",
 *     "DataOfCmd":"KEY_VOLUP","Option":"false",
 *     "TypeOfRemote":"SendRemoteKey"}}
 *  - Launch an app: POST http://<ip>:8001/api/v2/applications/<id>
 *
 * Threading: connect() does its network work on its own thread
 * and keeps a read loop there. Callbacks (onToken / onStatus)
 * fire on that background thread — hop to the UI thread before
 * touching views. sendKey() is thread-safe and non-blocking
 * for small frames; it returns false when not connected.
 */
class SamsungTv(private val appName: String = "Direct Remote") {

    @Volatile private var socket: SSLSocket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile var connectedIp: String? = null
        private set
    @Volatile private var open = false

    private val writeLock = Any()
    private val httpExecutor = Executors.newSingleThreadExecutor()
    private val random = SecureRandom()

    val isConnected: Boolean get() = open && socket?.isClosed == false

    /**
     * Connect (or reconnect) to the TV at [ip]. [token] is the
     * saved pairing token for this TV, or null on first pairing
     * (the TV will show its Allow prompt; the wait can take as
     * long as the user takes to accept, so no short read
     * timeout is set). [onToken] fires with a fresh token to
     * persist. [onStatus] fires with human-readable state
     * changes: "connected", "unauthorized", "disconnected",
     * or "error: ...".
     */
    fun connect(
        ip: String,
        token: String?,
        onToken: (String) -> Unit,
        onStatus: (String) -> Unit
    ) {
        disconnect()
        Thread {
            try {
                val ssl = trustAllContext()
                val sock = ssl.socketFactory.createSocket() as SSLSocket
                sock.connect(InetSocketAddress(ip, 8002), 5000)
                sock.startHandshake()
                val nameB64 = Base64.encodeToString(
                    appName.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                val path = StringBuilder(
                    "/api/v2/channels/samsung.remote.control?name=$nameB64")
                if (!token.isNullOrEmpty()) path.append("&token=$token")
                val key = Base64.encodeToString(
                    ByteArray(16).also { random.nextBytes(it) },
                    Base64.NO_WRAP)
                val request = "GET $path HTTP/1.1\r\n" +
                    "Host: $ip:8002\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\n\r\n"
                val output = sock.outputStream
                output.write(request.toByteArray(Charsets.US_ASCII))
                output.flush()

                val input = BufferedInputStream(sock.inputStream)
                val headers = readHttpHeaders(input)
                if (!headers.contains(" 101")) {
                    onStatus("error: TV refused the connection " +
                        "(${headers.lineSequence().firstOrNull() ?: "no reply"})")
                    sock.close()
                    return@Thread
                }
                socket = sock
                out = output
                connectedIp = ip
                open = true
                // Note: "connected" here means the socket is up.
                // On first pairing the TV may still be showing
                // its Allow prompt; keys sent before acceptance
                // may be ignored by the TV. The token event is
                // the real "paired" signal.
                onStatus("connected")
                readLoop(input, onToken, onStatus)
            } catch (e: Exception) {
                onStatus("error: ${e.message}")
            } finally {
                // Only clear shared state if a newer connect()
                // has not already replaced this socket.
                if (socket != null && connectedIp == ip) {
                    open = false
                    connectedIp = null
                    try { socket?.close() } catch (e: Exception) { }
                    socket = null
                    out = null
                }
            }
        }.apply { isDaemon = true; name = "samsung-tv" }.start()
    }

    /** Send one Samsung KEY_* name. False if not connected. */
    fun sendKey(samsungKey: String): Boolean {
        if (!isConnected) return false
        val json = "{\"method\":\"ms.remote.control\",\"params\":{" +
            "\"Cmd\":\"Click\",\"DataOfCmd\":\"$samsungKey\"," +
            "\"Option\":\"false\",\"TypeOfRemote\":\"SendRemoteKey\"}}"
        return writeFrame(0x1, json.toByteArray(Charsets.UTF_8))
    }

    /** Send one of the app's existing Roku key names, mapped. */
    fun sendRokuKey(rokuKey: String): Boolean {
        val mapped = KEY_MAP[rokuKey] ?: return false
        return sendKey(mapped)
    }

    /** Launch a Samsung app by its numeric app id (HTTP, port
     *  8001). Runs on a background thread; [onResult] gets the
     *  HTTP status code, or -1 on failure. */
    fun launchApp(ip: String, appId: String, onResult: (Int) -> Unit = {}) {
        httpExecutor.execute {
            val code = try {
                val conn = URL("http://$ip:8001/api/v2/applications/$appId")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(ByteArray(0)) }
                conn.responseCode
            } catch (e: Exception) {
                -1
            }
            onResult(code)
        }
    }

    fun disconnect() {
        open = false
        try { socket?.close() } catch (e: Exception) { }
        socket = null
        out = null
        connectedIp = null
    }

    // ---- WebSocket framing ---------------------------------------------

    private fun readLoop(
        input: BufferedInputStream,
        onToken: (String) -> Unit,
        onStatus: (String) -> Unit
    ) {
        var fragment = StringBuilder()
        while (open) {
            val b0 = input.read()
            if (b0 < 0) break
            val b1 = input.read()
            if (b1 < 0) break
            val fin = b0 and 0x80 != 0
            val opcode = b0 and 0x0F
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                len = ((input.read() shl 8) or input.read()).toLong()
            } else if (len == 127L) {
                len = 0
                repeat(8) { len = (len shl 8) or input.read().toLong() }
            }
            val masked = b1 and 0x80 != 0
            val mask = if (masked) ByteArray(4) { input.read().toByte() }
                       else null
            val payload = ByteArray(len.toInt())
            var read = 0
            while (read < payload.size) {
                val n = input.read(payload, read, payload.size - read)
                if (n < 0) break
                read += n
            }
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor
                        mask[i % 4].toInt()).toByte()
                }
            }
            when (opcode) {
                0x9 -> writeFrame(0xA, payload) // ping -> pong
                0x8 -> { open = false; break }  // close
                0x1, 0x0 -> {                   // text / continuation
                    fragment.append(String(payload, Charsets.UTF_8))
                    if (fin) {
                        handleEvent(fragment.toString(), onToken, onStatus)
                        fragment = StringBuilder()
                    }
                }
                // binary and pong frames: ignore
            }
        }
        onStatus("disconnected")
    }

    private fun handleEvent(
        text: String,
        onToken: (String) -> Unit,
        onStatus: (String) -> Unit
    ) {
        when {
            text.contains("ms.channel.connect") -> {
                val token = Regex("\"token\"\\s*:\\s*\"([^\"]+)\"")
                    .find(text)?.groupValues?.get(1)
                if (!token.isNullOrEmpty()) onToken(token)
                onStatus("paired")
            }
            text.contains("ms.channel.unauthorized") ->
                onStatus("unauthorized")
            text.contains("ms.channel.timeOut") ->
                onStatus("error: pairing prompt timed out on the TV")
            // Other events (ms.channel.ready etc.) need no action.
        }
    }

    /** Write one masked client frame. Thread-safe. */
    private fun writeFrame(opcode: Int, payload: ByteArray): Boolean {
        val output = out ?: return false
        synchronized(writeLock) {
            return try {
                val mask = ByteArray(4).also { random.nextBytes(it) }
                val header = mutableListOf<Byte>()
                header.add((0x80 or opcode).toByte())
                when {
                    payload.size < 126 ->
                        header.add((0x80 or payload.size).toByte())
                    payload.size <= 0xFFFF -> {
                        header.add((0x80 or 126).toByte())
                        header.add((payload.size shr 8).toByte())
                        header.add(payload.size.toByte())
                    }
                    else -> {
                        header.add((0x80 or 127).toByte())
                        for (shift in 56 downTo 0 step 8) {
                            header.add((payload.size.toLong() shr shift).toByte())
                        }
                    }
                }
                header.addAll(mask.toList())
                val masked = ByteArray(payload.size) { i ->
                    (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
                output.write(header.toByteArray())
                output.write(masked)
                output.flush()
                true
            } catch (e: Exception) {
                open = false
                false
            }
        }
    }

    private fun readHttpHeaders(input: BufferedInputStream): String {
        val sb = StringBuilder()
        var matched = 0
        val end = "\r\n\r\n"
        while (matched < 4) {
            val c = input.read()
            if (c < 0) break
            sb.append(c.toChar())
            matched = if (c.toChar() == end[matched]) matched + 1
                      else if (c.toChar() == '\r') 1 else 0
            if (sb.length > 16384) break
        }
        return sb.toString()
    }

    private fun trustAllContext(): SSLContext {
        // The TV presents a self-signed certificate. Trusting
        // any cert is scoped to this Samsung connection only;
        // the app makes no other TLS connections with it.
        val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<out X509Certificate>?, authType: String?) { }
            override fun checkServerTrusted(
                chain: Array<out X509Certificate>?, authType: String?) { }
            override fun getAcceptedIssuers(): Array<X509Certificate> =
                emptyArray()
        })
        return SSLContext.getInstance("TLS").apply {
            init(null, trustAll, SecureRandom())
        }
    }

    companion object {
        /** App (Roku) key name -> Samsung KEY_* name.
         *  Notes: Play maps to KEY_PLAY only — the trusted key
         *  lists (samsungtvws COMMANDS.md) have separate
         *  KEY_PLAY / KEY_PAUSE and no KEY_PLAY_PAUSE toggle,
         *  and the TV does not report playback state here, so
         *  pause needs its own handling in a real build.
         *  PowerOff maps to the KEY_POWER toggle to match the
         *  existing button's behaviour (KEY_POWEROFF also
         *  exists). InstantReplay maps to KEY_INSTANT_REPLAY,
         *  which is in the media key list. */
        val KEY_MAP: Map<String, String> = mapOf(
            "PowerOff" to "KEY_POWER",
            "VolumeUp" to "KEY_VOLUP",
            "VolumeDown" to "KEY_VOLDOWN",
            "VolumeMute" to "KEY_MUTE",
            "Home" to "KEY_HOME",
            "Back" to "KEY_RETURN",
            "Select" to "KEY_ENTER",
            "Up" to "KEY_UP",
            "Down" to "KEY_DOWN",
            "Left" to "KEY_LEFT",
            "Right" to "KEY_RIGHT",
            "Play" to "KEY_PLAY",
            "Rev" to "KEY_REWIND",
            "Fwd" to "KEY_FF",
            "InstantReplay" to "KEY_INSTANT_REPLAY",
            "Options" to "KEY_INFO",
            "Info" to "KEY_INFO"
        )

        /** Samsung app ids for the shortcut buttons that exist
         *  on both platforms, keyed by the app's Roku channel
         *  id. Disney+/Paramount+/Live TV/Media Player have no
         *  verified Samsung id here, so they are not mapped. */
        val APP_MAP: Map<String, String> = mapOf(
            "12" to "3201907018807",   // Netflix
            "837" to "111299001912",   // YouTube
            "13" to "3201910019365"    // Prime Video
        )

        /** Blocking check: does a Samsung TV answer at [ip]?
         *  Call from a background thread. */
        fun isSamsung(ip: String): Boolean = fetchName(ip, 1500) != null

        /** PROTOTYPE discovery probe: GET /api/v2/ on port 8001
         *  and pull the TV's name + model out of the JSON.
         *  Returns a display label like
         *  "Samsung — Living Room TV (QN55Q80C)", or null if
         *  this address is not a Samsung TV. Blocking; call
         *  from a background thread. Short timeout so the
         *  subnet sweep stays fast. */
        fun fetchName(ip: String, timeoutMs: Int = 300): String? {
            return try {
                val conn = URL("http://$ip:8001/api/v2/")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.requestMethod = "GET"
                if (conn.responseCode != 200) return null
                val body = conn.inputStream.bufferedReader().readText()
                if (!body.contains("modelName")) return null
                val name = Regex("\"name\"\\s*:\\s*\"([^\"]+)\"")
                    .find(body)?.groupValues?.get(1)?.trim()
                val model = Regex("\"modelName\"\\s*:\\s*\"([^\"]+)\"")
                    .find(body)?.groupValues?.get(1)?.trim()
                when {
                    !name.isNullOrEmpty() && !model.isNullOrEmpty() ->
                        "Samsung — $name ($model)"
                    !name.isNullOrEmpty() -> "Samsung — $name"
                    !model.isNullOrEmpty() -> "Samsung — $model"
                    else -> "Samsung TV"
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}
