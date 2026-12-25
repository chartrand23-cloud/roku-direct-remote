package com.louchart.directremote

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

/**
 * v3.49: the phone-side voice phrase handling, extracted from
 * MainActivity so both the in-app mic button and the
 * lock-screen voice listener run exactly the same
 * commands. The caller supplies the TV address (MainActivity:
 * the selected TV / IP field; v3.50's VoiceListenService:
 * the saved "tv_ip" preference) and where status text
 * should go.
 *
 * All ECP posts run on this object's single-thread executor,
 * so a command queued here still completes after
 * VoiceListenService stops and the phone stays locked.
 */
object VoiceCommands {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** The TV address the app last connected to, if any. */
    fun savedTvIp(context: Context): String? =
        context.getSharedPreferences("roku_direct", Context.MODE_PRIVATE)
            .getString("tv_ip", null)?.trim()?.takeIf { it.isNotEmpty() }

    private fun status(onStatus: (String) -> Unit, text: String) {
        // Status callbacks touch UI; always deliver on main.
        if (Looper.myLooper() == Looper.getMainLooper()) onStatus(text)
        else mainHandler.post { onStatus(text) }
    }

    /**
     * Run one heard phrase. [onDispatchDone] fires once the
     * command has been dispatched (for private listening, once
     * the start/stop decision is made) — VoiceListenService
     * uses it to know when it may stop.
     */
    fun execute(
        context: Context,
        heard: String,
        ip: String?,
        ipMissingMessage: String,
        onStatus: (String) -> Unit,
        onToast: (String) -> Unit,
        onDispatchDone: () -> Unit = {}
    ) {
        val appContext = context.applicationContext
        var asyncDone = false

        fun sendKey(key: String) {
            if (ip.isNullOrEmpty()) { onToast(ipMissingMessage); return }
            post("/keypress/$key", ip, onStatus)
        }

        fun repeatKey(key: String, n: Int) {
            val count = n.coerceIn(1, 100)
            executor.execute {
                if (ip.isNullOrEmpty()) return@execute
                repeat(count) {
                    postCode("/keypress/$key", ip)
                    Thread.sleep(80)
                }
            }
        }

        fun setVolume(n: Int) {
            val target = n.coerceIn(0, 100)
            executor.execute {
                if (ip.isNullOrEmpty()) return@execute
                // v3.32: hold test verdict (Louis's TV, 2026-12-12):
                // asked 15, landed 8 — the TV's hold ramp is slower
                // than tapping, so holds are out. Fast taps instead:
                // same exact count as before, much shorter pause
                // between presses.
                repeat(100) { postCode("/keypress/VolumeDown", ip); Thread.sleep(10) }
                repeat(target) { postCode("/keypress/VolumeUp", ip); Thread.sleep(10) }
                status(onStatus, "Volume set to $target")
            }
        }

        fun sendTypedText(text: String) {
            executor.execute {
                if (ip.isNullOrEmpty()) return@execute
                for (ch in text) {
                    val enc = URLEncoder.encode(ch.toString(), "UTF-8")
                        .replace("+", "%20")
                    postCode("/keypress/Lit_$enc", ip)
                    Thread.sleep(60)
                }
                status(onStatus, "Typed \"${text.take(40)}\" to TV")
            }
        }

        fun searchForApp(name: String) {
            sendKey("Search")
            executor.execute {
                if (ip.isNullOrEmpty()) return@execute
                Thread.sleep(900)
                for (ch in name) {
                    val enc = URLEncoder.encode(ch.toString(), "UTF-8")
                        .replace("+", "%20")
                    postCode("/keypress/Lit_$enc", ip)
                    Thread.sleep(60)
                }
            }
        }

        // v3.47: Roku cross-app search. ECP POST
        // /search/browse?keyword=<title> opens Roku Search with
        // results across apps. If the TV rejects it, fall back
        // to opening Search and typing the title.
        fun searchTitle(title: String) {
            if (ip.isNullOrEmpty()) { onToast(ipMissingMessage); return }
            val enc = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
            executor.execute {
                val code = postCode("/search/browse?keyword=$enc", ip)
                if (code in 200..299)
                    status(onStatus, "Searching the TV for \"$title\" — HTTP $code")
                else {
                    status(onStatus, "Search browse HTTP $code — typing it instead.")
                    searchForApp(title)
                }
            }
        }

        fun launchApp(id: String) {
            if (ip.isNullOrEmpty()) { onToast(ipMissingMessage); return }
            recordChannelLaunch(appContext, id)
            post("/launch/$id", ip, onStatus)
        }

        // v3.47: expanded phone-side voice phrases (Gemini's
        // suggestions, relayed by Louis): resume/replay, unmute,
        // softer, options/info/star, switch to/go to/put on an
        // app, turn on/off, subtitles, headphones, and
        // search/find/watch <title> via Roku cross-app search.
        // Order matters: "unmute" contains "mute", "turn on
        // subtitles" is not power, "volume down" is not Down.
        // App IDs are the Roku channel IDs; Live TV is the TV
        // tuner input (tvinput.dtv). Crave's channel ID was not
        // published anywhere I could find, so voice opens Roku
        // Search and types "Crave" instead. Paramount+ is 31440
        // in most listings; if it does not open, switch to 57665.
        val s = heard.lowercase(Locale.getDefault()).trim()
            .trimEnd('.', '!', '?')
        val num = Regex("\\d+").find(s)?.value?.toIntOrNull()
        // search/find/watch/play <title>: cross-app search,
        // unless the title is just a known app ("watch
        // Netflix" opens Netflix, handled below).
        val titleQuery = Regex(
            "^(?:please )?(?:search for|search|find|look for|watch|play)\\s+(.+)$")
            .find(s)?.groupValues?.get(1)?.trim()
        val knownApps = listOf("live tv", "media player", "roku channel",
            "netflix", "apple tv", "crave", "paramount", "youtube",
            "tubi", "disney", "prime")
        when {
            num != null && s.contains("volume") && (s.contains("to") || s.contains("set")) ->
                setVolume(num)
            num != null && (s.contains("volume up") || s.contains("louder")) ->
                repeatKey("VolumeUp", num)
            num != null && (s.contains("volume down") || s.contains("quieter") ||
                s.contains("softer")) -> repeatKey("VolumeDown", num)
            // Captions / headphones before power: "turn on
            // subtitles" and "turn off headphones" are not TV power.
            s.contains("subtitle") || s.contains("caption") ||
                s.contains("closed caption") -> sendKey("ClosedCaption")
            s.contains("headphone") || s.contains("private listening") -> {
                val wantOff = s.contains("off") || s.contains("stop")
                val wantOn = s.contains(" on") || s.contains("start")
                if ((!wantOff && !wantOn) ||
                    (wantOff && PrivateListeningService.isRunning) ||
                    (wantOn && !PrivateListeningService.isRunning)) {
                    asyncDone = true
                    togglePrivateListening(
                        appContext, ip, ipMissingMessage, onStatus, onToast,
                        onDone = onDispatchDone)
                } else status(onStatus, "Private listening already " +
                    if (wantOff) "off." else "on.")
            }
            s.contains("turn on") || s.contains("power on") ||
                s == "tv on" -> sendKey("PowerOn")
            s.contains("turn off") || s.contains("power off") ||
                s == "tv off" -> sendKey("PowerOff")
            // Apps: also covers "switch to / go to / put on X".
            s.contains("live tv") || s.contains("tv guide") || s == "guide" ->
                launchApp("tvinput.dtv")
            s.contains("media player") -> launchApp("2213")
            s.contains("roku channel") -> launchApp("151908")
            s.contains("netflix") -> launchApp("12")
            s.contains("apple tv") -> launchApp("551012")
            s.contains("crave") -> searchForApp("Crave")
            s.contains("paramount") -> launchApp("31440")
            s.contains("youtube") -> launchApp("837")
            s.contains("tubi") -> launchApp("41468")
            s.contains("disney") -> launchApp("291097")
            s.contains("prime") -> launchApp("13")
            !titleQuery.isNullOrBlank() &&
                knownApps.none { titleQuery.contains(it) } ->
                searchTitle(titleQuery)
            s.contains("volume up") || s.contains("louder") ||
                s.contains("turn it up") || s.contains("turn up") ->
                sendKey("VolumeUp")
            s.contains("volume down") || s.contains("quieter") ||
                s.contains("softer") || s.contains("turn it down") ||
                s.contains("turn down") -> sendKey("VolumeDown")
            // Unmute before mute: the TV only has a mute toggle,
            // so this presses it — correct when muted, which is
            // when anyone says "unmute".
            s.contains("unmute") -> sendKey("VolumeMute")
            s.contains("mute") -> sendKey("VolumeMute")
            s.contains("options") || s.contains("info") ||
                s == "star" || s.contains("star button") -> sendKey("Info")
            s.contains("replay") -> sendKey("InstantReplay")
            s.contains("resume") || s.contains("pause") ||
                s.contains("play") -> sendKey("Play")
            s.contains("rewind") -> sendKey("Rev")
            s.contains("fast forward") -> sendKey("Fwd")
            s.contains("home") -> sendKey("Home")
            s.contains("back") -> sendKey("Back")
            s == "up" || s.contains("go up") || s.contains("move up") ->
                sendKey("Up")
            s == "down" || s.contains("go down") || s.contains("move down") ->
                sendKey("Down")
            s.contains("left") -> sendKey("Left")
            s.contains("right") -> sendKey("Right")
            s.contains("ok") || s.contains("select") || s.contains("enter") ->
                sendKey("Select")
            else -> sendTypedText(heard)
        }
        if (!asyncDone) onDispatchDone()
    }

    /**
     * Private listening toggle, shared by the headphones button
     * and the voice phrases. [onChanged] reports the new
     * running state for button colouring; [onDone] fires when
     * the start/stop decision has been made.
     */
    fun togglePrivateListening(
        context: Context,
        ip: String?,
        ipMissingMessage: String,
        onStatus: (String) -> Unit,
        onToast: (String) -> Unit,
        onChanged: (Boolean) -> Unit = {},
        onDone: () -> Unit = {}
    ) {
        val appContext = context.applicationContext
        if (PrivateListeningService.isRunning) {
            appContext.stopService(
                Intent(appContext, PrivateListeningService::class.java))
            status(onStatus, "Private listening stopped.")
            onChanged(false)
            onDone()
            return
        }
        if (ip.isNullOrEmpty()) {
            onToast(ipMissingMessage)
            onDone()
            return
        }
        status(onStatus, "Checking if this TV supports private listening…")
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
                status(onStatus, "This TV doesn't support private listening.")
                mainHandler.post { onDone() }
                return@execute
            }
            val phoneIp = serverIpFor(ip)
            if (phoneIp == null) {
                status(onStatus,
                    "Couldn't find this phone's IP — turn the hotspot on and try again.")
                mainHandler.post { onDone() }
                return@execute
            }
            if (PrivateListeningService.isRunning) {
                mainHandler.post { onDone() }
                return@execute
            }
            // The session lives in the foreground service, not in
            // an activity — it keeps playing with the screen off
            // / locked. Start it from the main thread while the
            // calling activity is still in the foreground.
            mainHandler.post {
                try {
                    PrivateListeningService.start(appContext, ip, phoneIp)
                    onChanged(true)
                } catch (e: Exception) {
                    status(onStatus, "Private listening could not start: ${e.message}")
                }
                onDone()
            }
        }
    }

    private fun recordChannelLaunch(context: Context, id: String) {
        if (id.startsWith("tvinput")) return
        val prefs = context.getSharedPreferences("roku_direct", Context.MODE_PRIVATE)
        prefs.edit()
            .putInt("channel_count_$id", prefs.getInt("channel_count_$id", 0) + 1)
            .apply()
    }

    private fun post(path: String, ip: String, onStatus: (String) -> Unit) {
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
                status(onStatus, "Sent $path to $ip — HTTP $code")
            } catch (e: Exception) {
                status(onStatus, "Failed $path to $ip: ${e.message}. " +
                    "Target unreachable on this link.")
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
}
