package com.example.rokudirect

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue

// v3.44 TEST (v3.42 streamed 0 frames: fixed drains
// delayed streaming ~5.1s and release set stopRequested
// before the loop ran; now drains exit on reply and the
// queue drains after release): TV voice search via ecp-2 WebSocket (LAN IP).
//
// Why: v3.41 UDP 7700 voice-remote probe got no ack in any
// strategy — TV likely only accepts dst 172.29.243.225
// preserved, which Android/hotspot can't do without root.
// ecp-2 runs on the TV LAN IP:8060 (private listening already
// proves auth there), so no Wi-Fi Direct address needed.
//
// Known facts (public captures/blog, facts only):
//  - ws://<TV>:8060/ecp-session, subprotocol ecp-2; TV sends
//    notify authenticate + param-challenge; reply request
//    authenticate, param-response = b64(SHA1(challenge+key)),
//    official app also sends param-has-microphone "true" and
//    param-microphone-sample-rates (captured as "1600").
//  - key events: {"request":"key-press","param-key":"Power"}
//    captured; key-down/key-up are the analogous hold forms
//    (unverified), Search hold = Roku Voice listening (ECP doc).
//  - device-info flag supports-ecs-microphone indicates ECS
//    mic support. Audio framing is NOT publicly documented;
//    base64 PCM in JSON param-audio-data is a prior report,
//    unverified. This build streams that best-effort and logs
//    every TV message so one test shows the real stage reached.
// Licence: test only; Roam permission still needed before
// publishing protocol-based features.
class EcpVoiceSearchSession(
    private val tvIp: String,
    private val onStatus: (String) -> Unit,
    private val onDone: (String) -> Unit
) {
    companion object {
        private const val AUTH_KEY = "F3A278B8-1C6F-44A9-9D89-F1979CA4C6F1"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_BYTES = 640
        private const val MAX_MS = 15_000L
    }
    @Volatile var running = false; private set
    @Volatile private var stopRequested = false
    @Volatile private var capturing = false
    @Volatile private var peak = 0
    @Volatile private var queuedFrames = 0
    @Volatile private var sessionStartMs = 0L
    @Volatile private var stopAtMs = 0L
    private val log = StringBuilder()
    private val audioQueue = ConcurrentLinkedQueue<ByteArray>()
    private var reqId = 0
    private fun note(s: String) { synchronized(log) { log.append(s).append('\n') }; onStatus(s) }
    fun start() { if (running) return; running = true; sessionStartMs = System.currentTimeMillis()
        Thread({ run() }, "ecp-voice").apply { isDaemon = true; start() } }
    fun requestStop() { if (!stopRequested) stopAtMs = System.currentTimeMillis()
        stopRequested = true; capturing = false }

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

    private fun drainUntil(ws: EcpWebSocket, ms: Long, label: String,
                           done: (String) -> Boolean): List<String> {
        val out = mutableListOf<String>(); val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            val m = ws.pollMessage(minOf(150, end - System.currentTimeMillis())) ?: continue
            out.add(m); note("$label RX: ${m.take(220)}")
            if (done(m)) break
        }; return out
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

    private fun run() {
        var ws: EcpWebSocket? = null
        try {
            capturing = true
            Thread({ captureLoop() }, "ecp-voice-mic").apply { isDaemon = true; start() }
            note("ecp-2 voice: connecting ws://$tvIp:8060/ecp-session …")
            val sock = EcpWebSocket(tvIp); ws = sock
            if (!sock.connect()) { note("WS connect failed"); return }
            note("WS connected")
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
            sock.sendText("{\"request\":\"authenticate\",\"request-id\":\"${++reqId}\"," +
                "\"param-response\":\"$resp\",\"param-has-microphone\":\"true\"," +
                "\"param-microphone-sample-rates\":\"16000\"," +
                "\"param-client-friendly-name\":\"Roku Direct Remote\"}")
            val auth = drainUntil(sock, 3000, "auth") { json(it, "response") == "authenticate" }
            if (auth.none { json(it, "response") == "authenticate" && json(it, "status") == "200" }) {
                note("auth not confirmed 200 — continuing anyway")
            } else note("auth OK (has-microphone=true)")
            note("v3.44 candidate-name discovery probe")
            // Hold Search over ecp-2.
            sock.sendText("{\"request\":\"key-down\",\"request-id\":\"${++reqId}\",\"param-key\":\"Search\"}")
            note("sent key-down Search")
            val kd = drainUntil(sock, 900, "keydown") { json(it, "response") == "key-down" }
            drain(sock, 350, "post-keydown") // mic-request notify, if any
            if (kd.any { (json(it, "status") ?: "200") != "200" }) {
                note("key-down rejected; trying key-press Search")
                sock.sendText("{\"request\":\"key-press\",\"request-id\":\"${++reqId}\",\"param-key\":\"Search\"}")
                drain(sock, 600, "keypress")
            }
            // v3.44 discovery probe: v3.43 got 404 for
            // microphone-audio and audio-data. Try candidate
            // request names, one frame each, log status each.
            note("probe start: queued=$queuedFrames setupMs=${System.currentTimeMillis() - sessionStartMs}")
            val frame = audioQueue.poll() ?: ByteArray(FRAME_BYTES)
            val b64 = Base64.encodeToString(frame, Base64.NO_WRAP)
            val candidates = listOf(
                "microphone-data", "mic-audio", "mic-data",
                "send-audio", "audio", "voice-audio", "voice-data",
                "speech-audio", "start-microphone", "microphone-start",
                "open-microphone", "request-microphone", "ecs-microphone",
                "private-listening-audio", "set-audio-input",
                "set-microphone", "microphone", "voice-search",
                "send-microphone-audio", "audio-input", "input-audio",
                "stream-audio", "record-audio", "microphone-stream")
            var hit: String? = null
            for (name in candidates) {
                val id = ++reqId
                sock.sendText("{\"request\":\"$name\",\"request-id\":\"$id\"," +
                    "\"param-audio-data\":\"$b64\",\"param-data\":\"$b64\"," +
                    "\"content-data\":\"$b64\",\"param-sample-rate\":\"16000\"," +
                    "\"param-audio-sample-rate\":\"16000\",\"param-format\":\"pcm\"," +
                    "\"param-state\":\"start\",\"param-enabled\":\"true\"," +
                    "\"param-port\":\"6970\"}")
                var status = "no-reply"
                val until = System.currentTimeMillis() + 250
                while (System.currentTimeMillis() < until) {
                    val m = sock.pollMessage(until - System.currentTimeMillis()) ?: break
                    if (json(m, "response-id") == id.toString()) {
                        status = (json(m, "status") ?: "?") + " " + (json(m, "status-msg") ?: "")
                        break
                    } else note("probe RX(other): ${m.take(180)}")
                }
                note("CANDIDATE $name -> $status")
                if (status.startsWith("200")) { hit = name; break }
            }
            if (hit == null) {
                // Notify-style (no request-id expected) + binary frame.
                sock.sendText("{\"notify\":\"microphone-audio\"," +
                    "\"param-audio-data\":\"$b64\",\"param-sample-rate\":\"16000\"}")
                note("CANDIDATE notify:microphone-audio -> sent")
                drain(sock, 400, "notify-probe")
                try {
                    sock.sendBinary(frame)
                    note("CANDIDATE binary-ws-pcm -> sent ${frame.size}B")
                } catch (e: Exception) { note("binary send failed: ${e.message}") }
                drain(sock, 600, "binary-probe")
            } else {
                note("HIT $hit — streaming queued audio with it")
                var frames = 0
                val t0 = System.currentTimeMillis(); var nextAt = t0
                while ((!stopRequested || audioQueue.isNotEmpty()) &&
                       System.currentTimeMillis() - t0 < 8000) {
                    val f = audioQueue.poll()
                    if (f == null) { Thread.sleep(5); continue }
                    val fb = Base64.encodeToString(f, Base64.NO_WRAP)
                    sock.sendText("{\"request\":\"$hit\",\"request-id\":\"${++reqId}\"," +
                        "\"param-audio-data\":\"$fb\",\"param-data\":\"$fb\"," +
                        "\"content-data\":\"$fb\",\"param-sample-rate\":\"16000\"}")
                    frames++
                    var m = sock.pollMessage(0)
                    while (m != null) { note("hit RX: ${m.take(180)}"); m = sock.pollMessage(0) }
                    nextAt += 20
                    val wait = nextAt - System.currentTimeMillis()
                    if (wait > 0) Thread.sleep(wait) else if (wait < -200) nextAt = System.currentTimeMillis()
                }
                note("hit streamed $frames frames peak=$peak")
            }
            drain(sock, 500, "pre-keyup")
            sock.sendText("{\"request\":\"key-up\",\"request-id\":\"${++reqId}\",\"param-key\":\"Search\"}")
            note("sent key-up Search")
            drain(sock, 2500, "keyup")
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
