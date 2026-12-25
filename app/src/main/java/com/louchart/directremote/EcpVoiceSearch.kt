package com.louchart.directremote

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.ConcurrentLinkedQueue

// v3.46 TEST final voice probe round.
// Facts: ecp-2 mic requests all 404, no notify (v3.44/45);
// query-audio-device destinations include wifi-remote,
// datagram, mobile-sas, wifi-remote-sas; UDP 7700 unicast
// to TV LAN IP no ack; official app voice Wi-Fi only.
// Probe: (1) voice-remote signal packet via broadcast /
// multicast destinations (TV may accept dst it would not
// accept unicast-to-LAN), listen 600ms each on 7700.
// (2) ecp-2 auth, set-audio-output mobile-sas/datagram,
// key-down Search, send UDP PCM/RTP-ish datagrams to TV
// 6970/5150/7700, log any notify/RX. ~8s total.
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

    private fun signalPacket(seq: Long): ByteArray {
        val mac = byteArrayOf(0x02,0x44,0x52,0x10,0xde.toByte(),0xef.toByte())
        val payload = byteArrayOf(0xff.toByte(),0xff.toByte(),0xff.toByte(),0xd8.toByte()) // -40 dB
        val total = 18 + payload.size
        val p = ByteArray(total)
        p[0] = (total shr 8).toByte(); p[1] = total.toByte()
        mac.copyInto(p, 2)
        p[8] = 0; p[9] = 0x03 // TYPE_SIGNAL
        for (k in 0..3) p[10+k] = (seq shr (24-8*k)).toByte()
        payload.copyInto(p, 18)
        return p
    }

    private fun broadcastProbe() {
        val subnet = tvIp.substringBeforeLast('.') + ".255"
        val dests = listOf(subnet, "255.255.255.255",
            "239.255.255.250", "224.0.0.1")
        var seq = 100L
        for (dest in dests) {
            try {
                DatagramSocket(null).use { sock ->
                    sock.reuseAddress = true
                    sock.broadcast = true
                    sock.bind(InetSocketAddress(7700))
                    val pkt = signalPacket(++seq)
                    sock.send(DatagramPacket(pkt, pkt.size,
                        InetSocketAddress(dest, 7700)))
                    note("BCAST $dest:7700 sent seq=$seq, listening 600ms")
                    val until = System.currentTimeMillis() + 600
                    var got = 0
                    while (System.currentTimeMillis() < until) {
                        sock.soTimeout = (until - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                        val buf = ByteArray(2048)
                        val rp = DatagramPacket(buf, buf.size)
                        try { sock.receive(rp) } catch (e: Exception) { break }
                        got++
                        val hex = buf.take(rp.length).joinToString(" ") {
                            "%02x".format(it.toInt() and 0xFF) }
                        note("BCAST $dest RX from ${rp.address.hostAddress}:${rp.port} " +
                            "len=${rp.length} hex=${hex.take(120)}")
                    }
                    if (got == 0) note("BCAST $dest -> no reply")
                }
            } catch (e: Exception) {
                note("BCAST $dest error ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun run() {
        var ws: EcpWebSocket? = null
        try {
            capturing = true
            Thread({ captureLoop() }, "ecp-voice-mic").apply { isDaemon = true; start() }
            note("v3.46 final voice probe: broadcast/multicast + mobile-sas reverse")
            broadcastProbe()
            note("connecting ws://$tvIp:8060/ecp-session …")
            val sock = EcpWebSocket(tvIp); ws = sock
            if (!sock.connect()) { note("WS connect failed"); return }
            val ip = localIp()
            note("WS connected, phoneIp=$ip")
            var challenge: String? = null
            val end = System.currentTimeMillis() + 5000
            while (System.currentTimeMillis() < end && challenge == null) {
                val m = sock.pollMessage(500) ?: continue
                note("RX: ${m.take(200)}"); challenge = json(m, "param-challenge")
            }
            if (challenge == null) { note("no auth challenge"); return }
            val md = MessageDigest.getInstance("SHA-1")
            md.update(challenge.toByteArray(Charsets.UTF_8))
            md.update(AUTH_KEY.toByteArray(Charsets.UTF_8))
            val resp = Base64.encodeToString(md.digest(), Base64.NO_WRAP)
            sock.sendText("{\"request\":\"authenticate\",\"request-id\":\"${++reqId}\"," +
                "\"param-response\":\"$resp\",\"param-has-microphone\":\"true\"," +
                "\"param-microphone-sample-rates\":\"1600\"," +
                "\"param-client-friendly-name\":\"Roku\"}")
            var authOk = false
            val aUntil = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < aUntil) {
                val m = sock.pollMessage(aUntil - System.currentTimeMillis()) ?: break
                note("auth RX: ${m.take(200)}")
                if (json(m, "response") == "authenticate") {
                    authOk = json(m, "status") == "200"; break
                }
            }
            note("auth ok=$authOk")
            // set-audio-output variants (mobile-sas first).
            probe(sock, "set-audio-output",
                ",\"param-audio-output\":\"mobile-sas\",\"param-devname\":\"$ip:6970:97:960\"", 600)
            probe(sock, "set-audio-output",
                ",\"param-audio-output\":\"datagram\",\"param-devname\":\"$ip:6970:97:960\"", 600)
            // Hold Search, blast UDP audio datagrams reverse.
            sock.sendText("{\"request\":\"key-down\",\"request-id\":\"${++reqId}\",\"param-key\":\"Search\"}")
            note("sent key-down Search; sending UDP PCM/RTP to TV 6970/5150/7700")
            val udp = DatagramSocket()
            var frames = 0; var rtpSeq = 0
            val blastUntil = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < blastUntil) {
                val frame = audioQueue.poll() ?: ByteArray(FRAME_BYTES)
                for (port in listOf(6970, 5150, 7700)) {
                    try {
                        udp.send(DatagramPacket(frame, frame.size,
                            InetSocketAddress(tvIp, port)))
                        // RTP-ish: PT97 header + frame
                        val rtp = ByteArray(12 + frame.size)
                        rtp[0] = 0x80.toByte(); rtp[1] = 97
                        rtp[2] = (rtpSeq shr 8).toByte(); rtp[3] = rtpSeq.toByte()
                        frame.copyInto(rtp, 12)
                        udp.send(DatagramPacket(rtp, rtp.size,
                            InetSocketAddress(tvIp, port)))
                    } catch (e: Exception) {
                        note("UDP $port error ${e.message}")
                    }
                }
                rtpSeq++; frames++
                // Drain any WS notify without blocking long.
                val m = sock.pollMessage(5)
                if (m != null) note("blast RX: ${m.take(220)}")
                Thread.sleep(15)
            }
            udp.close()
            note("blasted $frames rounds x3 ports (PCM+RTP) mic queued=$queuedFrames peak=$peak")
            drain(sock, 800, "post-blast")
            sock.sendText("{\"request\":\"key-up\",\"request-id\":\"${++reqId}\",\"param-key\":\"Search\"}")
            note("sent key-up Search")
            drain(sock, 1200, "keyup")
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
