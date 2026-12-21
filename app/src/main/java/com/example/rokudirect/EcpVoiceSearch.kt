package com.example.rokudirect

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import java.net.DatagramSocket
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue

// v3.45 TEST probe round 2 (ecp-2 voice).
// v3.44: auth 200, key-down Search 200, 24 audio request
// names all 404, binary WS frame -> TV closed socket.
// Official Roku app voice also only works on Wi-Fi, not
// hotspot (Louis, 2026-12-21) — so this probes whether
// ecp-2 mic exists at all on LAN/hotspot, and what the
// TV itself reports.
//
// Research facts (Roam blog capture of official iOS app):
//  auth: param-microphone-sample-rates "1600" (as captured;
//  possibly truncated), param-response b64(SHA1(challenge+
//  key)), param-client-friendly-name, param-has-microphone
//  "true". Then official app sends query-device-info and
//  query-media-player; replies carry base64 XML in
//  content-data. device-info has supports-ecs-microphone.
//  Known ecp-2 requests (simulator/Ralf): authenticate,
//  query-device-info, query-media-player, query-apps,
//  query-audio-device, query-textedit-state, key-press,
//  set-audio-output (param-audio-output "datagram",
//  param-devname "<ip>:6970:97:960") for private listening.
//  Ralf: phone-audio streaming undocumented/not implemented.
// This probe: exact-capture auth, query sweep (decode
// content-data, log relevant fields), key-down Search +
// 1.5s notify listen, set-audio-input variants modeled on
// set-audio-output. NO binary frame (kills socket).
// Test only; Roam permission needed before publishing.
class EcpVoiceSearchSession(
    private val tvIp: String,
    private val onStatus: (String) -> Unit,
    private val onDone: (String) -> Unit
) {
    companion object {
        private const val AUTH_KEY = "F3A278B8-1C6F-44A9-9D89-F1979CA4C6F1"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_BYTES = 640
    }
    @Volatile var running = false; private set
    @Volatile private var stopRequested = false
    @Volatile private var capturing = false
    @Volatile private var peak = 0
    @Volatile private var queuedFrames = 0
    @Volatile private var sessionStartMs = 0L
    private val log = StringBuilder()
    private val audioQueue = ConcurrentLinkedQueue<ByteArray>()
    private var reqId = 0
    private fun note(s: String) { synchronized(log) { log.append(s).append('\n') }; onStatus(s) }
    fun start() { if (running) return; running = true; sessionStartMs = System.currentTimeMillis()
        Thread({ run() }, "ecp-voice").apply { isDaemon = true; start() } }
    fun requestStop() { stopRequested = true; capturing = false }

    private fun json(msg: String, key: String): String? {
        val k = "\"$key\""; val i = msg.indexOf(k); if (i < 0) return null
        val c = msg.indexOf(':', i + k.length); if (c < 0) return null
        val q1 = msg.indexOf('"', c + 1); if (q1 < 0) return null
        val q2 = msg.indexOf('"', q1 + 1); if (q2 < 0) return null
        return msg.substring(q1 + 1, q2)
    }
    private fun drain(ws: EcpWebSocket, ms: Long, label: String): List<String> {
        val out = mutableListOf<String>(); val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val m = ws.pollMessage(minOf(200, end - System.currentTimeMillis())) ?: continue
            out.add(m); note("$label RX: ${m.take(220)}")
        }; return out
    }
    // Send one request, wait for its response-id, log status.
    // Returns response message or null. Other messages logged.
    private fun probe(ws: EcpWebSocket, label: String, body: String, waitMs: Long = 400): String? {
        val id = ++reqId
        ws.sendText("{\"request\":\"$label\",\"request-id\":\"$id\"$body}")
        val until = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < until) {
            val m = ws.pollMessage(until - System.currentTimeMillis()) ?: break
            if (json(m, "response-id") == id.toString()) {
                note("PROBE $label -> ${json(m,"status")} ${json(m,"status-msg")}")
                val cd = json(m, "content-data")
                if (cd != null) {
                    try {
                        val xml = String(Base64.decode(cd, Base64.DEFAULT), Charsets.UTF_8)
                        val interesting = xml.lines().map { it.trim() }.filter {
                            it.contains("microphone") || it.contains("voice") ||
                            it.contains("private-listening") || it.contains("audio") ||
                            it.contains("software-version") || it.contains("destination")
                        }
                        if (interesting.isNotEmpty())
                            note("  content: ${interesting.joinToString(" ").take(400)}")
                        else note("  content(${xml.length}B): ${xml.replace("\n"," ").take(220)}")
                    } catch (e: Exception) { note("  content-data undecodable ${cd.length}B") }
                }
                return m
            } else note("probe RX(other): ${m.take(200)}")
        }
        note("PROBE $label -> no-reply")
        return null
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val min = AudioRecord.getMinBufferSize(SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try { AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, FRAME_BYTES * 4)) }
            catch (e: Exception) { note("mic init failed: ${e.message}"); return }
        if (rec.state != AudioRecord.STATE_INITIALIZED) { note("mic not initialized"); rec.release(); return }
        rec.startRecording()
        val buf = ByteArray(FRAME_BYTES)
        while (capturing) {
            var off = 0
            while (off < FRAME_BYTES && capturing) {
                val n = rec.read(buf, off, FRAME_BYTES - off)
                if (n <= 0) break; off += n
            }
            if (off == FRAME_BYTES) {
                for (i in 0 until FRAME_BYTES step 2) {
                    val v = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF))
                    val a = kotlin.math.abs(v); if (a > peak) peak = a
                }
                if (audioQueue.size < 750) { audioQueue.offer(buf.copyOf()); queuedFrames++ }
            }
        }
        try { rec.stop() } catch (e: Exception) {}
        rec.release()
    }

    private fun localIp(): String = try {
        DatagramSocket().use { s ->
            s.connect(InetAddress.getByName(tvIp), 8060)
            s.localAddress.hostAddress ?: "0.0.0.0"
        }
    } catch (e: Exception) { "0.0.0.0" }

    private fun run() {
        var ws: EcpWebSocket? = null
        try {
            capturing = true
            Thread({ captureLoop() }, "ecp-voice-mic").apply { isDaemon = true; start() }
            note("v3.45 ecp-2 probe round 2: connecting ws://$tvIp:8060/ecp-session …")
            val sock = EcpWebSocket(tvIp); ws = sock
            if (!sock.connect()) { note("WS connect failed"); return }
            note("WS connected, phoneIp=${localIp()}")
            var challenge: String? = null
            val end = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < end && challenge == null) {
                val m = sock.pollMessage(500) ?: continue
                note("RX: ${m.take(220)}"); challenge = json(m, "param-challenge")
            }
            if (challenge == null) { note("no auth challenge"); return }
            val md = MessageDigest.getInstance("SHA-1")
            md.update(challenge.toByteArray(Charsets.UTF_8))
            md.update(AUTH_KEY.toByteArray(Charsets.UTF_8))
            val resp = Base64.encodeToString(md.digest(), Base64.NO_WRAP)
            // Exact official-capture auth: sample-rates "1600".
            sock.sendText("{\"request\":\"authenticate\",\"request-id\":\"${++reqId}\"," +
                "\"param-response\":\"$resp\",\"param-has-microphone\":\"true\"," +
                "\"param-microphone-sample-rates\":\"1600\"," +
                "\"param-client-friendly-name\":\"Roku\"}")
            var authOk = false
            val aUntil = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < aUntil) {
                val m = sock.pollMessage(aUntil - System.currentTimeMillis()) ?: break
                note("auth RX: ${m.take(220)}")
                if (json(m, "response") == "authenticate") {
                    authOk = json(m, "status") == "200"; break
                }
            }
            note("auth exact-capture (rates=1600) ok=$authOk")
            // Query sweep: known + capability candidates.
            val queries = listOf(
                "query-device-info", "query-media-player",
                "query-audio-device", "query-textedit-state",
                "query-capabilities", "query-device-capabilities",
                "query-audio-output", "get-audio-output",
                "query-microphone", "query-voice",
                "query-ecs-microphone", "query-audio-input",
                "query-input-device", "query-audio")
            for (q in queries) probe(sock, q, "")
            // Hold Search, listen for TV mic notify.
            sock.sendText("{\"request\":\"key-down\",\"request-id\":\"${++reqId}\",\"param-key\":\"Search\"}")
            note("sent key-down Search, listening 1.5s for notify…")
            drain(sock, 1500, "post-keydown")
            // set-audio-input variants modeled on set-audio-output.
            val ip = localIp()
            probe(sock, "set-audio-input",
                ",\"param-audio-input\":\"datagram\",\"param-devname\":\"$ip:6970:97:960\"")
            probe(sock, "set-audio-input",
                ",\"param-audio-input\":\"microphone\",\"param-devname\":\"$ip:6970:97:320\"")
            probe(sock, "set-microphone-input",
                ",\"param-audio-input\":\"datagram\",\"param-devname\":\"$ip:6970:97:960\"")
            // If any set-* hit 200, TV may now expect RTP/UDP
            // audio or send a notify — listen briefly.
            drain(sock, 1000, "post-set-input")
            note("mic queued=$queuedFrames peak=$peak holdStop=$stopRequested")
            sock.sendText("{\"request\":\"key-up\",\"request-id\":\"${++reqId}\",\"param-key\":\"Search\"}")
            note("sent key-up Search")
            drain(sock, 2000, "keyup")
        } catch (e: Exception) {
            note("error: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            capturing = false
            try { ws?.close() } catch (e: Exception) {}
            running = false
            onDone(synchronized(log) { log.toString() })
        }
    }
}
