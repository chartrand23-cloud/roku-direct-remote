package com.louchart.directremote

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random

// v3.41 TEST: TV voice search — the TV does the recognising.
//
// How it works (protocol facts from Roam, msdrigg/roam, found
// 2026-12-21; clean-room implementation, no Roam code copied):
// a Roku TV listens for its Wi-Fi voice-remote protocol on UDP
// port 7700 at its Wi-Fi Direct address 172.29.243.225 — the
// same address on every Roku — and nowhere else. If traffic to
// that address is routed to the TV (our VPN route, proven in
// v3.39), the TV treats the sender as a voice remote: hold
// Search, the TV asks for microphone audio, stream clear
// 16 kHz mono PCM s16le in 20 ms frames, release Search, and
// the TV runs the search itself.
//
// LICENCE NOTE: Roam is source-available (PolyForm
// Noncommercial); its author offers the protocol code for free,
// even commercially, only with written permission by email.
// That permission has NOT been obtained yet — get it before
// publishing any build containing this feature. Test only.
//
// Wire format (all multi-byte fields big-endian):
//   header 18 bytes: u16 total length, 6-byte remote MAC
//   (zero from TV), u16 message type, u32 sequence (echoed by
//   acks), then 4 bytes: direction flag (0 remote / 1 TV),
//   reserved, audio cipher selector (0 = clear), reserved.
//   Types: 0x0001 version, 0x0003 signal, 0x0004 key,
//   0x0006 battery, 0x000c time, 0x3001 microphone audio;
//   from TV: 0x1000 ack, 0x1001 request-report,
//   0x1006 microphone command (payload[0]: 1 start, 0 stop).
//   Search key code 0x40; release is key code 0x00.
//   Version report (104-byte payload): firmware string at 0,
//   serial at 0x20 (must be non-empty; TV applies feature bits
//   only when the serial changes), MAC at 0x38, feature word
//   at 0x48 — bit 0x4 is voice capture, without which the TV
//   shows its listening overlay but never asks for audio.
//
// Replies come from the TV's LAN address, addressed to port
// 7700 on the sender. Through our VPN relay they may arrive
// synthesized as from 172.29.243.225, or directly from the
// TV's LAN address to our bound 7700 socket — so the socket
// is deliberately NOT connected, and both sources are
// accepted. No pairing or crypto handshake.
class TvVoiceSearchSession(
    private val context: Context,
    private val tvIp: String,
    private val onStatus: (String) -> Unit,
    private val onDone: (String) -> Unit
) {
    companion object {
        private const val VOICE_PORT = 7700
        private const val SAMPLE_RATE = 16000
        private const val FRAME_BYTES = 640 // 20 ms of 16 kHz mono s16le
        private const val MAX_MS = 15_000L

        private const val TYPE_VERSION = 0x0001
        private const val TYPE_SIGNAL = 0x0003
        private const val TYPE_KEY = 0x0004
        private const val TYPE_BATTERY = 0x0006
        private const val TYPE_TIME = 0x000c
        private const val TYPE_AUDIO = 0x3001
        private const val TYPE_ACK = 0x1000
        private const val TYPE_REQUEST_REPORT = 0x1001
        private const val TYPE_MICROPHONE = 0x1006

        private const val KEY_SEARCH = 0x40
        private const val KEY_RELEASE = 0x00
    }

    @Volatile var running = false
        private set
    @Volatile private var stopRequested = false
    @Volatile private var micOpen = false
    @Volatile private var micStoppedByTv = false
    @Volatile private var lastAckSeq = -1L
    @Volatile private var lastRxAt = 0L
    private val log = StringBuilder()
    private val rxCounts = mutableMapOf<Int, Int>()

    private var socket: DatagramSocket? = null
    @Volatile private var destIp: String = VoiceRouteVpnService.VOICE_IP
    @Volatile private var strategy = "none"
    private val sendLock = Any()
    private var sequence = 0L
    @Volatile private var lastPacketHex = ""
    private lateinit var mac: ByteArray

    // Microphone frames captured while the link is being set
    // up, so the first words are not lost; drained in order
    // once the TV asks for audio.
    private val audioQueue = ConcurrentLinkedQueue<ByteArray>()
    @Volatile private var capturing = false
    @Volatile private var peak = 0

    fun start() {
        if (running) return
        running = true
        Thread({ run() }, "tv-voice-search").apply {
            isDaemon = true
            start()
        }
    }

    fun requestStop() {
        stopRequested = true
    }

    private fun note(s: String) {
        synchronized(log) { log.append(s).append('\n') }
    }

    private fun run() {
        var recorder: AudioRecord? = null
        var framesSent = 0
        var searchHeld = false
        try {
            mac = loadOrCreateMac()
            note("Remote identity MAC " +
                mac.joinToString(":") { "%02x".format(it.toInt() and 0xFF) })

            // 1. VPN route to the voice address.
            onStatus("TV voice search: starting voice route…")
            context.startService(
                Intent(context, VoiceRouteVpnService::class.java).apply {
                    action = VoiceRouteVpnService.ACTION_START
                    putExtra(VoiceRouteVpnService.EXTRA_TV_IP, tvIp)
                })
            var waited = 0
            while ((!VoiceRouteVpnService.running || !VoiceRouteVpnService.ready) &&
                waited < 5000) {
                Thread.sleep(150); waited += 150
            }
            if (!VoiceRouteVpnService.running || !VoiceRouteVpnService.ready) {
                note("VPN route failed to start: " +
                    (VoiceRouteVpnService.lastError ?: "no error reported"))
                note("Fallback: use the normal voice button " +
                    "(phone does the recognising).")
                return
            }
            note("VPN route up (tv=$tvIp)")

            // Start capturing now; frames buffer until the TV
            // asks for audio.
            recorder = startRecorder()
            if (recorder == null) {
                note("Microphone could not be opened.")
                return
            }
            capturing = true
            Thread({ captureLoop(recorder) }, "tv-voice-mic").apply {
                isDaemon = true
                start()
            }

            // 2. UDP socket on port 7700 (TV replies to 7700).
            val sock = DatagramSocket(null)
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(VOICE_PORT))
            sock.soTimeout = 200
            socket = sock
            Thread({ receiveLoop(sock) }, "tv-voice-rx").apply {
                isDaemon = true
                start()
            }

            // 3. Probe: signal report, wait for its ack. The TV
            // may then request version/battery/time reports;
            // receiveLoop answers those. Settle until quiet.
            onStatus("TV voice search: contacting TV…")
            if (!probe()) {
                note("TV did not acknowledge the voice-remote probe. " +
                    "Route or protocol not accepted.")
                return
            }
            note("TV acknowledged; reports answered, link settled.")

            // 4. Hold Search and wait for the TV to ask for audio.
            sendPacket(TYPE_KEY, byteArrayOf(0, KEY_SEARCH.toByte(), 0, 0))
            searchHeld = true
            note("Search held; waiting for TV microphone request…")
            val micDeadline = System.currentTimeMillis() + 1500
            while (!micOpen && System.currentTimeMillis() < micDeadline) {
                Thread.sleep(20)
            }
            if (!micOpen) {
                note("TV never asked for microphone audio " +
                    "(listening overlay may still have shown).")
                return
            }
            onStatus("TV voice search: listening — speak now, release when done.")
            note("TV asked for audio; streaming.")

            // 5. Stream buffered + live frames, paced at 20 ms.
            val streamDeadline = System.currentTimeMillis() + MAX_MS
            var nextSendAt = System.currentTimeMillis()
            while (!stopRequested && !micStoppedByTv &&
                System.currentTimeMillis() < streamDeadline) {
                val frame = audioQueue.poll()
                if (frame == null) {
                    Thread.sleep(5)
                    continue
                }
                val now = System.currentTimeMillis()
                if (nextSendAt > now) Thread.sleep(nextSendAt - now)
                sendPacket(TYPE_AUDIO, frame)
                framesSent++
                nextSendAt += 20
                if (nextSendAt < System.currentTimeMillis() - 100) nextSendAt = System.currentTimeMillis()
            }
            if (micOpen && !micStoppedByTv) {
                // Final silence frame so the TV hears the end.
                sendPacket(TYPE_AUDIO, ByteArray(FRAME_BYTES))
                framesSent++
            }
            note("Streamed $framesSent audio frames, peak level $peak" +
                if (peak < 500) " (very quiet — mic may not have heard you)" else "")
            if (micStoppedByTv) note("TV ended the microphone itself.")
        } catch (e: Exception) {
            note("Failed: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            capturing = false
            if (searchHeld) {
                try {
                    sendPacket(TYPE_KEY,
                        byteArrayOf(0, KEY_RELEASE.toByte(), 0, 0))
                    note("Search released.")
                } catch (e: Exception) {
                    note("Search release failed: ${e.message}")
                }
                // Give the TV up to a second to close the mic.
                val deadline = System.currentTimeMillis() + 1000
                while (micOpen && !micStoppedByTv &&
                    System.currentTimeMillis() < deadline) {
                    Thread.sleep(50)
                }
            }
            try { recorder?.stop() } catch (_: Exception) {}
            try { recorder?.release() } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            synchronized(rxCounts) {
                if (rxCounts.isNotEmpty()) {
                    note("Received from TV: " + rxCounts.entries.joinToString {
                        "type 0x%04x x%d".format(it.key, it.value)
                    })
                } else {
                    note("Received nothing from TV.")
                }
            }
            try {
                context.startService(
                    Intent(context, VoiceRouteVpnService::class.java).apply {
                        action = VoiceRouteVpnService.ACTION_STOP
                    })
            } catch (_: Exception) {}
            // Let the VPN diag settle before reading it.
            Thread.sleep(200)
            note(VoiceRouteVpnService.diag())
            running = false
            onDone(synchronized(log) { log.toString().trim() })
        }
    }

    // Signal-report probe with ack wait, then settle: a newly
    // seen remote gets report requests; answer them (in
    // receiveLoop) and wait for 150 ms of quiet, 1.5 s cap.
    // v3.41: multi-strategy probe. v3.40 got no ack via relay
    // (dst rewritten 172.29.243.225 -> tv LAN IP). TV may only
    // accept dst=172... (Roam static route preserves dst), or
    // reply only to sender port 7700, or need version first.
    // Try each, log which acked.
    private fun probe(): Boolean {
        val strategies = listOf(
            Triple("A relay src7700 long", VoiceRouteVpnService.VOICE_IP, 7700),
            Triple("B direct tvIp", tvIp, 0),
            Triple("C relay version-first", VoiceRouteVpnService.VOICE_IP, 7700)
        )
        for ((name, dest, upstreamPort) in strategies) {
            strategy = name; destIp = dest
            VoiceRouteVpnService.udpUpstreamPort = upstreamPort
            try {
                context.startService(Intent(context,
                    VoiceRouteVpnService::class.java).apply {
                    action = VoiceRouteVpnService.ACTION_RESET_UDP
                })
            } catch (_: Exception) {}
            Thread.sleep(150)
            note("Probe strategy $name dest=$dest upstreamPort=$upstreamPort")
            if (name.startsWith("C")) {
                sendPacket(TYPE_VERSION, versionPayload())
                Thread.sleep(300)
                if (lastAckSeq > 0) { note("Acked by $name (version)"); return settle() }
            }
            for (attempt in 1..4) {
                val seq = sendPacket(TYPE_SIGNAL, int32be(-40))
                if (attempt == 1) note("Probe packet hex: " + lastPacketHex)
                val deadline = System.currentTimeMillis() + 500
                while (System.currentTimeMillis() < deadline) {
                    if (lastAckSeq == seq) {
                        note("ACK via strategy $name attempt $attempt")
                        return settle()
                    }
                    Thread.sleep(10)
                }
                note("Strategy $name attempt $attempt: no ack in 500 ms.")
                if (stopRequested) return false
            }
        }
        return false
    }

    private fun settle(): Boolean {
        val cap = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < cap) {
            if (System.currentTimeMillis() - lastRxAt >= 150) break
            Thread.sleep(20)
        }
        return true
    }

    private fun receiveLoop(sock: DatagramSocket) {
        val buf = ByteArray(2048)
        while (running && !sock.isClosed) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                sock.receive(pkt)
            } catch (e: Exception) {
                if (sock.isClosed) break
                continue // timeout: loop and re-check
            }
            if (pkt.length < 18) continue
            val src = pkt.address?.hostAddress
            if (src != VoiceRouteVpnService.VOICE_IP && src != tvIp) { note("Rx from unexpected $src:${pkt.port} len=${pkt.length}"); continue }
            note("Rx from $src:${pkt.port} type=0x%04x".format(u16(buf, 8)))
            val type = u16(buf, 8)
            val seq = u32(buf, 10)
            val payload = buf.copyOfRange(18, pkt.length)
            lastRxAt = System.currentTimeMillis()
            synchronized(rxCounts) {
                rxCounts[type] = (rxCounts[type] ?: 0) + 1
            }
            when (type) {
                TYPE_ACK -> lastAckSeq = seq
                TYPE_REQUEST_REPORT -> {
                    if (payload.size >= 2) {
                        answerReport(u16(payload, 0))
                    }
                }
                TYPE_MICROPHONE -> {
                    if (payload.isNotEmpty() && payload[0].toInt() == 1) {
                        micOpen = true
                        note("TV microphone command: start " +
                            payload.joinToString(" ") {
                                "%02x".format(it.toInt() and 0xFF)
                            })
                    } else {
                        micOpen = false
                        micStoppedByTv = true
                        note("TV microphone command: stop")
                    }
                }
                else -> note("TV sent unknown type 0x%04x".format(type))
            }
        }
    }

    private fun answerReport(wanted: Int) {
        when (wanted) {
            TYPE_VERSION -> {
                sendPacket(TYPE_VERSION, versionPayload())
                note("Answered version report (voice-capture feature set).")
            }
            TYPE_BATTERY -> sendPacket(
                TYPE_BATTERY, byteArrayOf(0, 2, 0, 0) + u16be(3100))
            TYPE_TIME -> sendPacket(
                TYPE_TIME, int64be(System.currentTimeMillis()))
            else -> note("TV requested unknown report 0x%04x".format(wanted))
        }
    }

    private fun versionPayload(): ByteArray {
        val payload = ByteArray(0x68)
        val firmware = "rtn.4052".toByteArray(Charsets.UTF_8)
        firmware.copyInto(payload, 0)
        val serial = ("DR" + mac.joinToString("") {
            "%02X".format(it.toInt() and 0xFF)
        }).toByteArray(Charsets.UTF_8)
        serial.copyInto(payload, 0x20, 0, minOf(serial.size, 16))
        mac.copyInto(payload, 0x38)
        int32be(0x4).copyInto(payload, 0x48) // voice-capture feature bit
        return payload
    }

    // Returns the sequence number used.
    private fun sendPacket(type: Int, payload: ByteArray): Long {
        val sock = socket ?: throw IllegalStateException("no socket")
        synchronized(sendLock) {
            sequence += 1
            val seq = sequence
            val total = 18 + payload.size
            val p = ByteArray(total)
            put16(p, 0, total)
            mac.copyInto(p, 2)
            put16(p, 8, type)
            put32(p, 10, seq)
            // bytes 14..17 zero: from remote, clear audio.
            payload.copyInto(p, 18)
            lastPacketHex = p.joinToString(" ") {
                "%02x".format(it.toInt() and 0xFF) }
            sock.send(DatagramPacket(p, p.size,
                InetSocketAddress(destIp, VOICE_PORT)))
            return seq
        }
    }

    private fun captureLoop(recorder: AudioRecord) {
        val buf = ByteArray(FRAME_BYTES)
        while (capturing) {
            val n = try {
                recorder.read(buf, 0, buf.size)
            } catch (e: Exception) {
                -1
            }
            if (n > 0) {
                val frame = ByteArray(FRAME_BYTES)
                buf.copyInto(frame, 0, 0, n) // silence-pad partial
                peak = maxOf(peak, peakOf(frame))
                // Cap the buffer at ~3 s; drop oldest beyond that.
                while (audioQueue.size > 150) audioQueue.poll()
                audioQueue.offer(frame)
            } else if (n < 0) {
                note("Microphone read error $n.")
                break
            }
        }
    }

    @SuppressLint("MissingPermission") // caller checks RECORD_AUDIO first
    private fun startRecorder(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return null
        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            maxOf(minBuf, FRAME_BYTES * 4)
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return null
        }
        rec.startRecording()
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            rec.release()
            return null
        }
        return rec
    }

    // Persistent locally-administered MAC: the TV keeps one
    // remote entry per MAC until it restarts.
    private fun loadOrCreateMac(): ByteArray {
        val prefs = context.getSharedPreferences(
            "roku_direct", Context.MODE_PRIVATE)
        val saved = prefs.getString("wifi_remote_mac", null)
        if (saved != null) {
            val parts = saved.split(":")
            if (parts.size == 6) {
                return ByteArray(6) {
                    parts[it].toIntOrNull(16)?.toByte() ?: 0
                }
            }
        }
        val created = byteArrayOf(
            0x02, 0x44, 0x52, // locally administered, "DR"
            Random.nextInt(256).toByte(),
            Random.nextInt(256).toByte(),
            Random.nextInt(256).toByte()
        )
        prefs.edit().putString("wifi_remote_mac",
            created.joinToString(":") { "%02x".format(it.toInt() and 0xFF) })
            .apply()
        return created
    }

    private fun peakOf(buf: ByteArray): Int {
        var p = 0
        var i = 0
        while (i + 1 < buf.size) {
            val v = (buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)
            val a = kotlin.math.abs(v.toShort().toInt())
            if (a > p) p = a
            i += 2
        }
        return p
    }

    private fun u16(p: ByteArray, o: Int) =
        ((p[o].toInt() and 0xFF) shl 8) or (p[o + 1].toInt() and 0xFF)

    private fun u32(p: ByteArray, o: Int): Long =
        ((p[o].toLong() and 0xFF) shl 24) or
            ((p[o + 1].toLong() and 0xFF) shl 16) or
            ((p[o + 2].toLong() and 0xFF) shl 8) or
            (p[o + 3].toLong() and 0xFF)

    private fun put16(p: ByteArray, o: Int, v: Int) {
        p[o] = (v shr 8).toByte(); p[o + 1] = v.toByte()
    }

    private fun put32(p: ByteArray, o: Int, v: Long) {
        p[o] = (v shr 24).toByte(); p[o + 1] = (v shr 16).toByte()
        p[o + 2] = (v shr 8).toByte(); p[o + 3] = v.toByte()
    }

    private fun u16be(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())

    private fun int32be(v: Int): ByteArray {
        val b = ByteArray(4); put32(b, 0, v.toLong()); return b
    }

    private fun int64be(v: Long): ByteArray {
        val b = ByteArray(8)
        for (i in 0..7) b[i] = (v shr (56 - 8 * i)).toByte()
        return b
    }
}
