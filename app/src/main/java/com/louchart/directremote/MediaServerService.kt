package com.louchart.directremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors

// A movie the user picked to share. Top-level since v3.29 so both
// MainActivity (picking) and MediaServerService (serving) use it.
data class PickedMovie(
    val uri: Uri,
    val name: String,
    val mime: String,
    val size: Long,
    val durationMs: Long = 0,
    val width: Int = 0,
    val height: Int = 0
)

/** All non-loopback IPv4 addresses on this phone, with the interface name. */
fun phoneIpsWithIface(): List<Pair<String, String>> {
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
fun phoneIps(): List<String> = phoneIpsWithIface().map { it.second }

// Cellular interfaces (mobile data) — a carrier CGNAT address
// can coincidentally share the TV's /24, so serverIp() prefers
// a Wi-Fi/hotspot interface for the same subnet.
fun isCellularIface(name: String): Boolean {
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
fun serverIpFor(tvIp: String?): String? {
    val ips = phoneIpsWithIface()
    if (ips.isEmpty()) return null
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

// v3.29: the DLNA / HTTP movie server as a foreground service
// (mediaPlayback), mirroring PrivateListeningService. Before this
// the servers were plain threads held by MainActivity: once the
// screen went off and the phone locked, Doze suspended the app
// and the movie stopped mid-show. The service owns the servers,
// holds a partial wake lock, a Wi-Fi lock and the multicast lock
// while sharing, and shows a persistent notification with a Stop
// action — so sharing keeps going with the phone locked. The
// server protocol itself is untouched (moved verbatim from
// MainActivity, where it lived since v2).
class MediaServerService : Service() {

    companion object {
        const val ACTION_START = "com.louchart.directremote.MS_START"
        const val ACTION_STOP = "com.louchart.directremote.MS_STOP"

        // Broadcast the service sends when sharing state or
        // status text changes, so MainActivity can update its
        // status line and server text.
        const val ACTION_MS_STATUS = "com.louchart.directremote.MS_STATUS"
        const val EXTRA_MS_RUNNING = "ms_running"
        const val EXTRA_MS_STATUS = "ms_status"

        private const val EXTRA_TV_IP = "tv_ip"
        private const val EXTRA_URIS = "uris"
        private const val EXTRA_NAMES = "names"
        private const val EXTRA_MIMES = "mimes"
        private const val EXTRA_SIZES = "sizes"
        private const val EXTRA_DURATIONS = "durations"
        private const val EXTRA_WIDTHS = "widths"
        private const val EXTRA_HEIGHTS = "heights"

        private const val NOTIF_ID = 2
        private const val CHANNEL_ID = "movie_sharing"

        // True while the service is sharing. MainActivity reads
        // these in onResume / updateServerText to show the real
        // state even after the activity was recreated.
        @Volatile var isRunning = false
            private set
        @Volatile var currentIp: String? = null
            private set
        @Volatile var httpPort: Int = 8080
            private set

        // v3.30: the movies being shared, so MainActivity can
        // restore its chosen-movie list after rotation or
        // recreation instead of saying "No movie chosen yet"
        // while sharing is still running.
        @Volatile var currentMovies: List<PickedMovie> = emptyList()
            private set

        fun start(context: Context, movies: List<PickedMovie>, tvIp: String?) {
            currentMovies = movies
            val intent = Intent(context, MediaServerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TV_IP, tvIp)
                putStringArrayListExtra(
                    EXTRA_URIS, ArrayList(movies.map { it.uri.toString() }))
                putStringArrayListExtra(
                    EXTRA_NAMES, ArrayList(movies.map { it.name }))
                putStringArrayListExtra(
                    EXTRA_MIMES, ArrayList(movies.map { it.mime }))
                putExtra(EXTRA_SIZES, LongArray(movies.size) { movies[it].size })
                putExtra(EXTRA_DURATIONS,
                    LongArray(movies.size) { movies[it].durationMs })
                putExtra(EXTRA_WIDTHS, IntArray(movies.size) { movies[it].width })
                putExtra(EXTRA_HEIGHTS, IntArray(movies.size) { movies[it].height })
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            currentMovies = emptyList()
            val intent = Intent(context, MediaServerService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    @Volatile private var movies: List<PickedMovie> = emptyList()
    @Volatile private var tvIpHint: String? = null
    private val executor = Executors.newCachedThreadPool()

    @Volatile private var httpServer: ServerSocket? = null
    @Volatile private var httpRunning: Boolean = false
    @Volatile private var ssdpSocket: MulticastSocket? = null
    @Volatile private var ssdpRunning: Boolean = false
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var notificationManager: NotificationManager? = null

    private val deviceUuid: String by lazy {
        val prefs = getSharedPreferences("roku_direct", Context.MODE_PRIVATE)
        val existing = prefs.getString("dlna_uuid", null)
        if (existing != null) existing else {
            val fresh = UUID.randomUUID().toString()
            prefs.edit().putString("dlna_uuid", fresh).apply()
            fresh
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSharing("Movie sharing stopped.")
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val parsed = parseMovies(intent)
                if (parsed.isEmpty()) {
                    if (!isRunning) stopSelf()
                    return START_NOT_STICKY
                }
                movies = parsed
                tvIpHint = intent.getStringExtra(EXTRA_TV_IP)
                if (isRunning) {
                    // Already sharing: the list was just refreshed
                    // (user picked more movies and tapped share
                    // again). Re-announce so the TV sees them.
                    executor.execute { repeat(3) { sendNotifyAlive() } }
                    broadcastStatus(sharingStatusText())
                    return START_NOT_STICKY
                }
                startSharing()
            }
        }
        return START_NOT_STICKY
    }

    private fun parseMovies(intent: Intent): List<PickedMovie> {
        val uris = intent.getStringArrayListExtra(EXTRA_URIS) ?: return emptyList()
        val names = intent.getStringArrayListExtra(EXTRA_NAMES) ?: emptyList()
        val mimes = intent.getStringArrayListExtra(EXTRA_MIMES) ?: emptyList()
        val sizes = intent.getLongArrayExtra(EXTRA_SIZES)
        val durations = intent.getLongArrayExtra(EXTRA_DURATIONS)
        val widths = intent.getIntArrayExtra(EXTRA_WIDTHS)
        val heights = intent.getIntArrayExtra(EXTRA_HEIGHTS)
        return uris.mapIndexed { i, u ->
            PickedMovie(
                Uri.parse(u),
                names.getOrElse(i) { "movie" },
                mimes.getOrElse(i) { "video/mp4" },
                sizes?.getOrElse(i) { -1L } ?: -1L,
                durations?.getOrElse(i) { 0L } ?: 0L,
                widths?.getOrElse(i) { 0 } ?: 0,
                heights?.getOrElse(i) { 0 } ?: 0
            )
        }
    }

    private fun sharingStatusText(): String =
        "DLNA server is on. On the TV, open Roku Media Player, " +
            "pick 'Roku Direct Remote Media Server', and play the movie or photo there. " +
            "You can lock the phone — sharing keeps going."

    private fun startSharing() {
        notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
        // Foreground within onStartCommand: startForegroundService
        // must be followed promptly or the system kills the app.
        // The 3-arg startForeground needs API 29+; minSdk is 26.
        val notification = buildNotification("Sharing media…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }

        // Keep the CPU on and the Wi-Fi radio awake while
        // sharing, so Doze cannot suspend the stream when the
        // screen goes off. Released in stopSharing / onDestroy.
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "RokuDirectRemote:MovieSharing"
        ).apply { acquire() }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL
        }
        wifiLock = wm.createWifiLock(
            lockMode,
            "RokuDirectRemote:MovieSharing"
        ).apply { acquire() }

        if (!startHttpServer()) {
            // startHttpServer already broadcast the failure.
            stopSharing(null)
            return
        }
        startSsdp()
        isRunning = true
        currentIp = serverIpFor(tvIpHint)
        try {
            notificationManager?.notify(
                NOTIF_ID,
                buildNotification(
                    "Sharing ${movies.size} file(s) — tap Stop to end"))
        } catch (e: Exception) {
        }
        broadcastStatus(sharingStatusText())
    }

    private fun stopSharing(statusText: String?) {
        httpRunning = false
        ssdpRunning = false
        isRunning = false
        try { httpServer?.close() } catch (ignored: Exception) {}
        httpServer = null
        try {
            ssdpSocket?.leaveGroup(InetAddress.getByName("239.255.255.250"))
        } catch (ignored: Exception) {}
        try { ssdpSocket?.close() } catch (ignored: Exception) {}
        ssdpSocket = null
        try { multicastLock?.release() } catch (ignored: Exception) {}
        multicastLock = null
        try { wifiLock?.release() } catch (ignored: Exception) {}
        wifiLock = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (ignored: Exception) {}
        wakeLock = null
        broadcastStatus(statusText)
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (ignored: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        // Belt and braces: if the system kills the service,
        // close the servers and release the locks too.
        httpRunning = false
        ssdpRunning = false
        isRunning = false
        try { httpServer?.close() } catch (ignored: Exception) {}
        httpServer = null
        try { ssdpSocket?.close() } catch (ignored: Exception) {}
        ssdpSocket = null
        try { multicastLock?.release() } catch (ignored: Exception) {}
        multicastLock = null
        try { wifiLock?.release() } catch (ignored: Exception) {}
        wifiLock = null
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (ignored: Exception) {}
        wakeLock = null
        super.onDestroy()
    }

    // The IP the TV can reach, preferring the TV's subnet.
    // Also refreshes the companion copy MainActivity displays.
    private fun currentServerIp(): String? {
        val ip = serverIpFor(tvIpHint)
        if (ip != null) currentIp = ip
        return ip
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Movie sharing",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows while movies are shared to the TV"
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
            Intent(this, MediaServerService::class.java).apply {
                action = ACTION_STOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_play_pause)
            .setContentTitle("Sharing media")
            .setContentText(status)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopIntent)
            .setOngoing(true)
            .build()
    }

    private fun broadcastStatus(text: String?) {
        val intent = Intent(ACTION_MS_STATUS).apply {
            setPackage(packageName)
            putExtra(EXTRA_MS_RUNNING, isRunning)
            if (text != null) putExtra(EXTRA_MS_STATUS, text)
        }
        sendBroadcast(intent)
    }

    // ---- Server code moved verbatim from MainActivity (v2-v1.6) ----
    // Only renames: pickedMovies -> movies, movieExecutor ->
    // executor, serverIp() -> currentServerIp(), and UI status
    // updates -> broadcastStatus().

    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return "%d:%02d:%02d.000".format(h, m, s)
    }

    private fun mediaUrl(index: Int): String? {
        val ip = currentServerIp() ?: return null
        val movie = movies.getOrNull(index) ?: return null
        // v1.6: the URL must end in .mp4 / .mkv like a real file.
        // Roku uses the extension to work out the format; our old
        // /media/0 URL with no extension left it guessing, and it
        // played the file as a generic stream with no progress bar.
        val ext = movie.name.substringAfterLast('.', "").lowercase()
            .takeIf { it.isNotEmpty() && it.length <= 5 }
            ?: if (isPhoto(movie)) "jpg" else "mp4"
        return "http://$ip:$httpPort/media/$index.$ext"
    }

    // v1.6: full DLNA protocol info. FLAGS 0170... tells Roku the
    // stream supports time-based and byte-based seeking; the PN
    // tells it the exact MP4 profile. Without these Roku ignored
    // the duration we sent in v1.5 and showed no progress bar.
    // v3.33: photos are shared alongside movies.
    private fun isPhoto(movie: PickedMovie): Boolean =
        movie.mime.startsWith("image/")

    private fun dlnaProtocolInfo(movie: PickedMovie): String {
        // Photos: plain image protocol info. Roku Media Player
        // lists them as photos from the DIDL class below.
        if (isPhoto(movie)) return "http-get:*:${movie.mime}:*"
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
            executor.execute {
                while (httpRunning) {
                    try {
                        val socket = server.accept()
                        executor.execute { handleHttp(socket) }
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
                executor.execute {
                    while (httpRunning) {
                        try {
                            val socket = server.accept()
                            executor.execute { handleHttp(socket) }
                        } catch (ignored: Exception) {
                        }
                    }
                }
                true
            } catch (e2: Exception) {
                httpRunning = false
                broadcastStatus("Could not start the sharing server: ${e2.message}")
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
                    val movie = if (idx != null && idx in movies.indices) movies[idx] else null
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
            if (isPhoto(movie)) {
                // v3.33: images are interactive, not streamed.
                head.append("transferMode.dlna.org: Interactive\r\n")
            } else {
                head.append("ContentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0\r\n")
                head.append("transferMode.dlna.org: Streaming\r\n")
            }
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
            val myIp = currentServerIp()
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
            executor.execute {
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
            executor.execute {
                repeat(3) { sendNotifyAlive() }
                while (ssdpRunning) {
                    try { Thread.sleep(45_000) } catch (ignored: InterruptedException) { break }
                    if (ssdpRunning) sendNotifyAlive()
                }
            }
        } catch (e: Exception) {
            broadcastStatus("DLNA announce failed: ${e.message}")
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
        val ip = currentServerIp() ?: return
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
        val ip = currentServerIp() ?: return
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

    private fun xmlEscape(s: String): String {
        return s.replace("&", "&amp;").replace("<", "&lt;")
            .replace(">", "&gt;").replace("\"", "&quot;")
    }

    private fun deviceDescXml(): String {
        val ip = currentServerIp() ?: "127.0.0.1"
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
      <Source>http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_HP_HD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000,http-get:*:video/mp4:DLNA.ORG_PN=AVC_MP4_MP_SD_AAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000,http-get:*:video/x-matroska:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000,http-get:*:image/jpeg:*,http-get:*:image/png:*</Source>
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
        val movie = movies[idx]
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
        // v3.33: photos get the photo class and live under the
        // Photos container; movies are unchanged.
        val parent = if (isPhoto(movie)) "photo" else "video"
        val upnpClass = if (isPhoto(movie)) "object.item.imageItem.photo"
            else "object.item.videoItem.movie"
        return """<item id="movie-$idx" parentID="$parent" restricted="1"><dc:title>${xmlEscape(movie.name)}</dc:title><upnp:class>$upnpClass</upnp:class><res protocolInfo="${dlnaProtocolInfo(movie)}"$attrs>${xmlEscape(url)}</res></item>"""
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
                objectId == "photo" -> {
                    didl.append(didlContainer("photo", "0", "Photos"))
                    count = 1
                }
                objectId.startsWith("movie-") -> {
                    val idx = objectId.removePrefix("movie-").toIntOrNull()
                    if (idx != null && idx in movies.indices) {
                        didl.append(didlItem(idx))
                        count = 1
                    }
                }
            }
        } else if (objectId == "0") {
            // v3.33: a Videos container and/or a Photos
            // container, whichever kinds were picked.
            if (movies.any { !isPhoto(it) }) {
                didl.append(didlContainer("video", "0", "Videos"))
                count++
            }
            if (movies.any { isPhoto(it) }) {
                didl.append(didlContainer("photo", "0", "Photos"))
                count++
            }
        } else if (objectId == "video" || objectId == "photo") {
            val wantPhoto = objectId == "photo"
            for (i in movies.indices) {
                if (isPhoto(movies[i]) == wantPhoto) {
                    didl.append(didlItem(i))
                    count++
                }
            }
        } else if (objectId.startsWith("movie-")) {
            val idx = objectId.removePrefix("movie-").toIntOrNull()
            if (idx != null && idx in movies.indices) {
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
}
