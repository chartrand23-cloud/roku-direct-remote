package com.louchart.directremote

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

// ---- v3.5 Private listening (real TV audio on the phone) ------------------
//
// Reverse-engineered, undocumented Roku protocol — NOT part of the
// documented HTTP ECP API. Pieced together from the user's own
// research plus the Roam blog (scottdriggers.com, which captured the
// official Roku iOS app's traffic) and the full RPListening /
// roku-audio-receiver sources:
//
//   1. WebSocket to ws://<TV>:8060/ecp-session, subprotocol "ecp-2",
//      with Origin / Sec-WebSocket-Origin "Android" headers.
//   2. The TV sends {"notify":"authenticate",
//      "param-challenge":"<base64>","timestamp":"..."}.
//   3. Reply {"request":"authenticate","request-id":"1",
//      "param-response":"<base64( SHA-1( challenge + AUTH_KEY ) )>",
//      "param-has-microphone":"false",
//      "param-client-friendly-name":"Roku Direct Remote"}.
//      AUTH_KEY is the single settled key "F3A278B8-1C6F-44A9-9D89-
//      F1979CA4C6F1" — the char-transformed form (roku-audio-receiver's
//      char_transform: each hex value v becomes the hex digit for
//      (24 - v) & 15) of Roku's constant
//      "95E610D0-7C29-44EF-FB0F-97F1FCE4C297". The key the user found
//      pasted in IS that transformed form; there was never a second
//      key, so no fallback chain is needed.
//   4. TV answers {"response":"authenticate","response-id":"1",
//      "status":"200","status-msg":"OK"}.
//   5. Send {"request":"set-audio-output","request-id":"1",
//      "param-audio-output":"datagram",
//      "param-devname":"<phoneIp>:6970:97:960"} and WAIT for the
//      reply: {"response":"set-audio-output","status":"200",...}.
//      The missing "param-audio-output":"datagram" was the reason
//      v3.4 got no audio — the TV accepted the session but never
//      started streaming. (97 = jitter-buffer latency ms, 960 =
//      samples per 20 ms Opus frame at 48 kHz.)
//   6. v3.6: NCLI-first (Roam's flow). v3.5 did all of the above
//      and the TV showed its own private-listening icon — so
//      set-audio-output WAS accepted — but no RTP ever arrived.
//      The official iOS app sends an NCLI RTCP APP packet first
//      to initiate the stream, so v3.6 sends NCLI to TV port
//      5150 right after set-audio-output, then listens on UDP
//      port 6971 for the TV's NCLI/XDLY replies. When the TV's
//      XDLY arrives, VDLY goes out with the TV's delay value;
//      if no XDLY arrives within ~3 s, VDLY goes out with
//      500 ms anyway, then CVER (as four ASCII digits,
//      0x30303032) and a Receiver Report —
//      all to TV port 5150, from the UDP socket bound to 6970.
//      If RTP starts first, the same handshake goes out then.
//      Then a Receiver Report every 5 s to keep the stream alive.
//      Diagnostics: the session counts UDP packets on 6970,
//      RTP packets, and whether the TV's NCLI arrived, and the
//      failure status reports those numbers. (v3.13: the
//      client-side NCLI send is removed — neither reference
//      implementation sends it, and this TV never answered
//      it. See item 13.)
//
//   7. v3.7: the TV DOES send audio — v3.6's test showed 1068 RTP
//      packets arriving — but the user heard nothing and the
//      session still failed with "no audio". So the break is
//      downstream of the network, in decode/playback: the
//      decoder produced zero output buffers. v3.7 fixes that
//      path: RTP padding is stripped, multi-frame Opus packets
//      are split (RFC 7587 — MediaCodec wants one Opus packet
//      per input buffer), every decoder/AudioTrack error is
//      recorded instead of swallowed, each stage is counted
//      (fed / decoded / bytes written), and the decoder is
//      recreated once if 200 packets produce no output. The
//      failure status now names the exact stage that produced
//      nothing, so the next test is diagnostic from the text
//      alone. "Audio arrived" now means PCM bytes were actually
//      written to the AudioTrack — not just that a packet showed
//      up. (The OpusHead itself was checked and is correct:
//      19 bytes, RFC 7845 layout, little-endian.)
//
//   8. v3.8: the decoder is silently eating valid-looking input.
//      v3.7's test fed all 1359 RTP packets to the decoder, the
//      decoder was restarted once, and it produced ZERO output
//      buffers — with no decoder error recorded at all. So either
//      the decoder's configuration is wrong for this stream
//      (wrong OpusHead pre-skip, missing csd-1/csd-2, or similar)
//      or the payload is not raw Opus as the decoder expects.
//      v3.8 does two things: it inspects the first RTP payload
//      (first 8 bytes as hex, Opus TOC decoded, payload length
//      stats) and reports it in the failure status, and it runs a
//      decoder-config fallback chain — A: csd-0 OpusHead pre-skip
//      0 (current); B: csd-0 OpusHead pre-skip 312; C: csd-0
//      pre-skip 312 + csd-1 (pre-skip as 8-byte little-endian
//      long) + csd-2 (empty); D: no csd buffers at all — giving
//      each config 200 packets to prove itself. The watchdog is
//      60 s so all four configs get a fair trial.
//
//   9. v3.9: config C DOES decode — v3.8's test reached "Private
//      listening on (decoder config C)" — but the user heard only
//      ~1 s of scrambled audio, then the TV took the audio back,
//      while the status stayed stuck on "on". Defects found by
//      reading the playback path line by line:
//      (a) drainOutput ignored BufferInfo.offset when copying
//      PCM — the classic MediaCodec scrambling bug: reading from
//      position 0 of a buffer whose data starts at offset > 0
//      shifts every frame by stale bytes.
//      (b) The AudioTrack was built on assumed 48 kHz stereo
//      and only re-synced on INFO_OUTPUT_FORMAT_CHANGED (channels
//      only, never the sample rate, never on the first output
//      buffer). Mono PCM into a stereo track sounds scrambled.
//      v3.9 syncs the track to the decoder's REPORTED output
//      format (rate + channels) on the first output buffer and
//      on every format change.
//      (c) splitOpusFrames fed code-3 packets (arbitrary frame
//      count) whole — TOC + count + size bytes as "frame data" —
//      and code-2 only handled the 1-byte length form. v3.9
//      parses code 3 and the 2-byte extended length form
//      (RFC 7587 §4.2 / RFC 6716 §3.2.1).
//      (d) Presentation timestamps used the raw random 32-bit
//      RTP timestamp (up to ~10^13 us). v3.9 uses timestamps
//      relative to the first packet, with 32-bit wrap handling.
//      (e) The decoder-config chain now starts at C (proven on
//      this TV), then A, B, D.
//      (f) A dead session could never clear the "on" status:
//      the silence watchdog only ran on a socket timeout and
//      took 60 s, nothing watched for "RTP flowing but no PCM
//      written", and nobody watched the WebSocket. v3.9 adds a
//      playback-stall watchdog (30 s of RTP silence, or 10 s
//      with no PCM written, once audio was playing) that fails
//      with the full stage counts, and a WebSocket health check
//      that fails honestly if the TV closes the control
//      connection (and re-authenticates if the TV sends a fresh
//      challenge). The RTCP Receiver Report now uses SSRC 0,
//      like RPListening's verified-working packets.
//
//  11. v3.11: v3.10's test proved the PCM is structured audio,
//      not white noise — peak 20392/32767 (62% of full scale)
//      with 7% exact-zero samples (pure noise would have ~0%
//      exact zeros) — yet the user still hears static, and the
//      TV still stops RTP after ~3.7 s (367 packets). Two things
//      were never checked, so v3.11 checks them both. (a) The
//      decoder's PCM ENCODING: syncTrackToDecoder only ever read
//      rate + channels from the output format, never
//      KEY_PCM_ENCODING. If this Samsung decoder outputs
//      PCM_FLOAT, the float bytes played as int16 sound exactly
//      like harsh static — and the stats cannot rule it out,
//      because silent float samples are exactly 0.0f (a show
//      with ~7% silence gives ~7% zero int16 pairs). v3.11 reads
//      the encoding, converts float (and 8-bit) output to int16
//      before the track, and reports the encoding in the status.
//      A new "mean step" PCM diagnostic (mean |sample[i+1] -
//      sample[i]| as % of peak) tells smooth audio (<15%) from
//      noise / byte-swapped audio (>30%) from the status alone.
//      Byte order was verified little-endian end to end, and
//      drainOutput already copies exactly info.size fresh bytes
//      per buffer — no stale-byte read — but partial AudioTrack
//      writes were silently dropped, so v3.11 loops until all
//      bytes are written (or an error is recorded). (b) The TV
//      still stops after ~3.7 s despite the v3.10 exact-RR fix —
//      but note the status DOES show "XDLY 500 ms", and xdlyUs
//      is only set when the TV's XDLY packet arrives on UDP
//      6971: the TV answers our RTCP (it just never sends NCLI).
//      So the RTCP path is not dead; v3.11 adds proof to the
//      status instead of guessing — counts of every RTCP packet
//      actually sent (NCLI/VDLY/CVER/RR + last-RR age + send
//      errors), a second VDLY/CVER/RR burst ~1 s after the
//      first, and the Receiver Report back to BOTH TV port 5150
//      and the TV's RTP source port (the v3.9 behaviour — the
//      v3.10 removal to 5150-only did not change the outcome).
//      (v3.13: the second burst and the extra RR destination
//      are both removed — the reference sends the burst once
//      and RR to 5150 only. See item 13.)
//      First RTP packet of the v3.10 test (80 61 00 00 00 00
//      00 10 00 00 00 00, headerLen 12: V2, PT 97, seq 0, ts 16,
//      SSRC 0) is parsed correctly by the code — those are the
//      TV's stream-start values, not an error.
//
//  12. v3.12: v3.11's test proved the fault moved — the PCM is
//      smooth, clean audio, NOT noise: mean step 8% of peak
//      (smooth real audio is a few %; noise / byte-swapped
//      audio is tens of %), and the decoder does not report
//      KEY_PCM_ENCODING ("PCM?"), so the float conversion never
//      triggered — and the mean step proves it was not needed.
//      The fault is downstream, in DELIVERY: the TV sends 10 ms
//      Opus frames = 100 packets/s, but every version processed
//      only ~30-45/s over wall-clock time (v3.11: 436 packets
//      in ~14 s). The receive loop was too slow: drainOutput()
//      blocked up to 10 ms per packet on dequeueOutputBuffer's
//      timeout, dequeueInputBuffer() up to another 10 ms, and
//      AudioTrack.write() blocks when the track buffer is full —
//      so the loop fell behind real-time, the UDP socket buffer
//      (never enlarged) overflowed, and the OS dropped most
//      packets before the app read them: the user's "missing
//      pieces" (and the AudioTrack starving between bursts).
//      v3.12 never blocks the loop on the decoder or the track:
//      non-blocking drain (timeout 0, output picked up on the
//      next pass), non-blocking input with a bounded pending-
//      frame queue (8 frames), non-blocking AudioTrack writes
//      with a bounded PCM FIFO (~1 s), and a 1 MB UDP receive
//      buffer. RTP sequence tracking (first/highest/received /
//      lost % / packets-per-second) in the failure status proves
//      loss vs the TV actually stopping.
//
//  13. v3.13: v3.12's test proved the speed fix worked — 101
//      packets/s, 0% loss, seq 0..1619 consecutive, 1620 packets
//      = 16.2 s of audio received, all 1619 frames decoded, and
//      the user heard the audio CLEARLY for a few seconds — then
//      the TV stopped the stream entirely, even though our RTCP
//      keep-alive was flowing the whole time (RR 13, last 0 s
//      ago) and the TV answers XDLY. The app did everything
//      right; the TV ended the stream at ~16 s. So v3.13 audits
//      the handshake against RPListening / roku-audio-receiver /
//      Roam and REMOVES every deviation we added as a hedge,
//      because one of them may be what makes OS 16 end the
//      stream: (a) our NCLI send is gone — neither reference
//      sends NCLI from the client, and this TV never answered
//      it; the 6971 listener stays (the TV's XDLY arrives there
//      and proves our RTCP reaches it; the TV never sends NCLI,
//      noted here, not chased); the ~3 s handshake fallback is
//      now keyed off session start instead of our NCLI. (b) The
//      second VDLY/CVER/RR burst ~1 s after the first is gone —
//      the reference sends the burst ONCE, after the first RTP
//      packet. (The XDLY-triggered VDLY re-send with the TV's
//      delay value is kept: it is a value correction, not a
//      duplicate burst, and it has never fired — the TV's XDLY
//      is always 500 ms, our default.) (c) The Receiver Report
//      goes to TV port 5150 ONLY again — the extra copy to the
//      RTP source port is gone, exactly like RPListening.
//      Two session-maintenance additions: a WebSocket ping every
//      10 s while listening (the TV may have a ~15-20 s WS idle
//      timeout, matching the ~16 s cutoff), counted in the
//      status; and stall auto-recovery — when RTP has been
//      silent for 10 s and the WebSocket is still open, re-send
//      set-audio-output ONCE and wait 15 s more for the TV to
//      resume, reporting whether it resumed or not. The failure
//      status now also says whether the WebSocket was open or
//      closed when the failure fired (a closed WS is the cause,
//      stated plainly) and always shows the decoded-audio drop
//      counts (frames dropped pending, PCM bytes dropped), so
//      the next test can tell whether any decoded audio was
//      lost after decoding. Mean step rose 8% -> 20% in v3.12's
//      test; that may just be louder content, and the drop
//      counts will say whether the new write path roughened it.
//
//  14. v3.14: v3.13's test proved the app is perfect on its side
//      and the TV still ends the stream — mean step 4% of peak
//      (smooth clean audio), WS open the whole time (pings 4),
//      0% loss, 0 frames/bytes dropped, and the auto-recovery
//      WORKS (the stream resumed after re-set-audio-output,
//      then stopped again). Two streams arrived: seq 0..991
//      (~992 packets, ~10 s), then after the retry a second
//      stream (~561 packets, ~5.6 s) — stream lengths vary, so
//      there is no fixed ~16 s timeout; the TV just ends the
//      stream after a while and a fresh set-audio-output
//      restarts it. Three changes: (a) the Receiver Report now
//      reports the TRUTH per RFC 3550 — the TV's SSRC (0, from
//      the RTP header), fraction lost, cumulative packets lost,
//      and the extended highest sequence number actually
//      received — instead of RPListening's fixed all-zero bytes
//      (81 C9 00 07 + 28 zeros). The v3.10 note that blamed the
//      fuller RR for the ~3.6 s stop was wrong: that stop was
//      the slow loop (fixed in v3.12), not the RR — and OS 16
//      may read an all-zero RR as "this client receives
//      nothing" and end the stream after a grace period, which
//      matches every test. Same 32-byte layout, same header,
//      same destination (TV:5150 only), same 5 s interval.
//      (b) Faster, repeated auto-recovery: retry after 2 s of
//      RTP silence (was 10 s — the TV sends continuously at
//      100 packets/s even in quiet scenes, so 2 s of silence
//      means the stream ended), up to 10 retries per session
//      (was 1), at most one retry per 15 s window unless the
//      previous retry already brought RTP back; fail only when
//      the WebSocket closes, retries run out, or no RTP arrives
//      for 30 s after the last retry. The status reports
//      "retries: N" and how many retries resumed the stream.
//      (c) Per-stream sequence/loss tracking and decoded-vs-
//      written accounting. The v3.13 status also exposed an
//      accounting gap: 1552 frames decoded but only 1067520
//      bytes written (556 frames' worth) with 0 dropped — and
//      the counter is NEVER reset anywhere in the code (only
//      the declaration and +=), so the gap is real but was
//      invisible from the status (the failure reason proves the
//      written bytes came almost entirely from the second
//      stream; the first stream's ~991 decoded frames are
//      unaccounted for). v3.14 counts decoded PCM bytes
//      separately (sum of MediaCodec output sizes) and
//      snapshots decoded/written per stream, so the next test
//      is decisive about where the bytes go; it also resets
//      the presentation-timestamp anchor when a new stream
//      starts (a stale anchor from stream 1 would make stream
//      2's timestamps wrap to ~2^32 and confuse the decoder).
//      Loss is now summed over each stream's span instead of
//      one global range.
//
//  15. v3.15: v3.14's test (video) proved the truthful RR did
//      NOT stop the TV ending the stream — the audio still
//      bounces TV<->phone, the TV ends the stream after a few
//      seconds and the app's retry brings it back. Fresh
//      research into Roam's current protocol doc
//      (audio-protocol.md) and RTCP.swift found the RTCP
//      handshake is SEQUENTIAL with waits, and CVER is an
//      integer — not the ASCII digits v3.6–v3.14 sent (packed
//      as 0x30303032). Roam's exact sequence: (1) VDLY 600000 µs
//      to TV:5150; (2) wait for XDLY echoing exactly 600000
//      (retry VDLY after 1 s); (3) only then CVER = 2 as a
//      32-bit big-endian integer; (4) wait for NCLI (retry
//      CVER after 1 s); (5) once NCLI arrives the handshake is
//      complete and the client sends an EMPTY 8-byte receiver
//      report (PT 201, RC 0, SSRC 0) every 1 s. NCLI is the
//      TV's acknowledgement of CVER, sent by the TV only —
//      our TV has NEVER sent NCLI while it DOES send XDLY,
//      which fits exactly: our VDLY step works, our CVER step
//      fails. With the handshake uncompleted the TV starts the
//      stream anyway but kills it after a short grace period;
//      a fresh set-audio-output restarts the cycle. The older
//      references used the ASCII CVER and the burst; Roam's
//      change to integer 2 is evidence the old value stopped
//      eliciting NCLI on newer TVs. The RR content is NOT the
//      cause (three references use three different RRs, all
//      reportedly working), the WS needs no keep-alive, and
//      there is no documented stream timeout. v3.15 replaces
//      the burst with this sequential state machine (VDLY ->
//      XDLY -> CVER -> NCLI -> empty RR 1 s), each step
//      retrying every 1 s for ~6 s; if NCLI never arrives the
//      session falls back to the v3.14 behaviour (truthful
//      32-byte RR every 5 s) and keeps reporting "TV NCLI:
//      no" — the audio never waits on the handshake. Outgoing
//      RTCP now leaves from a separate ephemeral socket (Roam:
//      pinning it to the listener port made the kernel deliver
//      replies to the outbound socket); the TV sends its
//      replies to 6971 by convention (RTP+1), so XDLY
//      reception is unaffected. Diagnostics bundled in: every
//      RTCP packet type arriving on 6971 is counted (SR/BYE/
//      APP by name) so a TV BYE is caught; a read-only
//      query-device-capabilities after auth reports whether
//      "mobile-sas" is listed (SAS is NOT started — it is a
//      much bigger build and the swift-roku-sas code is GPL,
//      which matters for selling the app); the live "on" and
//      interim statuses now carry the running totals (NCLI,
//      handshake state, streams, packets, loss, retries,
//      RR cadence, RTCP rx counts), refreshed every 5 s while
//      playing, because v3.14 never reached its failure status
//      and the user could not screenshot any numbers.
//
//  16. v3.16: v3.15's test proved the sequential handshake
//      never even started — VDLY was sent 6 times (the 1 s
//      retries over the ~6 s budget) but CVER was sent ZERO
//      times, and "RTCP rx: XDLY 0": the TV sent NOTHING to
//      our 6971 listener all session, though it answered XDLY
//      in every version from v3.6 to v3.14. The prime suspect
//      is the v3.15 RTCP source-port change — the only other
//      change touching the TV's replies. v3.15 moved outgoing
//      RTCP to a separate ephemeral socket (this session: src
//      :48305), following Roam's note, but this Philips TV
//      evidently replies to (source port + 1), not to 6971 by
//      convention: old setup (source 6970) -> replies to 6971,
//      where our listener is (proven by v3.6–v3.14); new setup
//      (source 48305) -> replies to 48306, where nothing
//      listens — so XDLY is lost and the handshake stalls in
//      HS_VDLY forever. The VDLY value (600000 vs the old
//      500000) is NOT changed here, so the port is the single
//      isolated variable. v3.16 reverts outgoing RTCP to the
//      6970 RTP socket (rtcpSendSocket()); the sequential
//      handshake itself is untouched, so integer CVER should
//      finally be sent and the next test will show whether the
//      TV answers NCLI. The SAS probe also settled that:
//      "SAS: not listed" — mobile-SAS is not available on this
//      TV, the datagram path is the only one; do not pursue
//      SAS. If NCLI still never arrives after CVER is actually
//      sent, the handshake hypothesis is falsified and the
//      next step is a different investigation, not another
//      handshake tweak.
//
// "Control by mobile apps" does NOT need to be Permissive — Enabled
// is enough on the same LAN (the user tested Permissive: same
// result), so no failure message mentions it any more.
//
// No new Gradle dependencies: the WebSocket client below is a
// minimal hand-rolled one over java.net.Socket, and Opus decoding
// uses Android's built-in MediaCodec ("audio/opus").

// Minimal WebSocket client (RFC 6455) over a plain TCP socket.
// Android has no built-in WebSocket client, and this app takes no
// new dependencies on purpose.
internal class EcpWebSocket(private val host: String, private val port: Int = 8060) {

    private var socket: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private val messages = LinkedBlockingQueue<String>()
    @Volatile private var readerRunning = false
    private var readerThread: Thread? = null
    private val writeLock = Any()

    private data class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    /** HTTP Upgrade handshake. Returns true on a 101 response. */
    fun connect(): Boolean {
        val keyBytes = ByteArray(16).also { Random.nextBytes(it) }
        val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val sock = Socket()
        sock.connect(InetSocketAddress(host, port), 5000)
        sock.soTimeout = 3000
        socket = sock
        output = sock.getOutputStream()
        val req = "GET /ecp-session HTTP/1.1\r\n" +
            "Host: $host:$port\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "Sec-WebSocket-Protocol: ecp-2\r\n" +
            "Sec-WebSocket-Origin: Android\r\n" +
            "Origin: Android\r\n" +
            "\r\n"
        output!!.write(req.toByteArray(Charsets.UTF_8))
        output!!.flush()
        input = sock.getInputStream()
        val headers = readHttpHeaders(input!!) ?: return false
        if (!headers.contains("101")) return false
        val accept = headerValue(headers, "Sec-WebSocket-Accept")
        if (accept != null) {
            val md = MessageDigest.getInstance("SHA-1")
            md.update((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.UTF_8))
            val expected = Base64.encodeToString(md.digest(), Base64.NO_WRAP)
            if (expected != accept.trim()) return false
        }
        readerRunning = true
        readerThread = Thread({ readLoop() }, "ecp-ws-reader").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun sendText(text: String) {
        sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
    }

    // v3.44: binary WS frame (opcode 0x2) for ecp-2 mic probe.
    fun sendBinary(data: ByteArray) { sendFrame(0x2, data) }


    // v3.13: WebSocket ping (RFC 6455 opcode 0x9, empty payload).
    // The TV answers with a pong (handled in readLoop). Sent
    // every 10 s while listening — if the TV has a WS idle
    // timeout (~15-20 s would match the ~16 s stream cutoff),
    // this keeps the control connection alive.
    fun sendPing() {
        sendFrame(0x9, ByteArray(0))
    }

    /** Next complete text message, or null after timeoutMs. */
    fun pollMessage(timeoutMs: Long): String? {
        return try {
            messages.poll(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            null
        }
    }

    // v3.9: true while the reader thread is alive and the socket
    // is open — the session checks this while streaming, so a TV
    // that closes the control connection is reported instead of
    // leaving a stale "Private listening on" status.
    fun isAlive(): Boolean {
        val s = socket
        return readerRunning && s != null && s.isConnected && !s.isClosed
    }

    fun close() {
        readerRunning = false
        try {
            sendFrame(0x8, ByteArray(0))
        } catch (e: Exception) {
            // Already gone; nothing to close gracefully.
        }
        try {
            socket?.close()
        } catch (e: Exception) {
        }
        socket = null
    }

    private fun readHttpHeaders(inp: InputStream): String? {
        val sb = StringBuilder()
        val one = ByteArray(1)
        while (sb.length < 8192) {
            val n = try {
                inp.read(one)
            } catch (e: Exception) {
                return null
            }
            if (n <= 0) return null
            sb.append((one[0].toInt() and 0xFF).toChar())
            if (sb.length >= 4 && sb.substring(sb.length - 4) == "\r\n\r\n") {
                return sb.toString()
            }
        }
        return null
    }

    private fun headerValue(headers: String, name: String): String? {
        for (line in headers.split("\r\n")) {
            val idx = line.indexOf(':')
            if (idx > 0 && line.substring(0, idx).trim().equals(name, ignoreCase = true)) {
                return line.substring(idx + 1).trim()
            }
        }
        return null
    }

    private fun readLoop() {
        val inp = input ?: return
        val acc = ByteArrayOutputStream()
        var inMessage = false
        while (readerRunning) {
            val frame = try {
                readFrame(inp)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                break
            } ?: break
            when (frame.opcode) {
                0x8 -> {
                    try {
                        sendFrame(0x8, ByteArray(0))
                    } catch (e: Exception) {
                    }
                    break
                }
                0x9 -> {
                    // Ping: answer with a pong carrying the same payload.
                    try {
                        sendFrame(0xA, frame.payload)
                    } catch (e: Exception) {
                    }
                }
                0xA -> {
                    // Pong: nothing to do.
                }
                0x1 -> {
                    acc.reset()
                    acc.write(frame.payload)
                    inMessage = true
                    if (frame.fin) {
                        messages.offer(String(acc.toByteArray(), Charsets.UTF_8))
                        inMessage = false
                    }
                }
                0x0 -> {
                    if (inMessage) {
                        acc.write(frame.payload)
                        if (frame.fin) {
                            messages.offer(String(acc.toByteArray(), Charsets.UTF_8))
                            inMessage = false
                        }
                    }
                }
                else -> {
                    // Binary / other opcodes: not used by ECP.
                }
            }
        }
        readerRunning = false
    }

    private fun readByteOrNull(inp: InputStream): Int? {
        val b = inp.read()
        return if (b < 0) null else b
    }

    private fun readExact(inp: InputStream, n: Int): ByteArray? {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(out, off, n - off)
            if (r < 0) return null
            off += r
        }
        return out
    }

    private fun readFrame(inp: InputStream): WsFrame? {
        val b0 = readByteOrNull(inp) ?: return null
        val b1 = readByteOrNull(inp) ?: return null
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val ext = readExact(inp, 2) ?: return null
            len = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (len == 127L) {
            val ext = readExact(inp, 8) ?: return null
            var v = 0L
            for (b in ext) v = (v shl 8) or (b.toInt() and 0xFF).toLong()
            len = v
        }
        if (len < 0 || len > 4 * 1024 * 1024) return null
        val mask = if (masked) readExact(inp, 4) else null
        val payload = readExact(inp, len.toInt()) ?: return null
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor (mask[i % 4].toInt() and 0xFF)).toByte()
            }
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            val out = output ?: throw IllegalStateException("not connected")
            val mask = ByteArray(4).also { Random.nextBytes(it) }
            val header = ByteArrayOutputStream()
            header.write(0x80 or opcode)
            val len = payload.size
            when {
                len < 126 -> header.write(0x80 or len)
                len < 65536 -> {
                    header.write(0x80 or 126)
                    header.write(len shr 8)
                    header.write(len and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    for (i in 7 downTo 0) {
                        header.write(((len.toLong() shr (8 * i)).toInt()) and 0xFF)
                    }
                }
            }
            header.write(mask)
            out.write(header.toByteArray())
            val masked = ByteArray(payload.size)
            for (i in payload.indices) {
                masked[i] = (payload[i].toInt() xor (mask[i % 4].toInt() and 0xFF)).toByte()
            }
            out.write(masked)
            out.flush()
        }
    }
}

// One private-listening session: own thread, so the remote buttons
// never block while audio is streaming. Callbacks run on the
// session thread — the caller must hop to the UI thread itself.
class PrivateListeningSession(
    private val context: Context,
    private val tvIp: String,
    private val phoneIp: String,
    private val onStatus: (String) -> Unit,
    private val onEnded: () -> Unit
) {

    companion object {
        private const val RTP_PORT_FIRST = 6970 // port the official app was observed using
        private const val RTCP_PORT = 5150 // RTCP port observed in Roam's capture
        private const val RTCP_LISTEN_PORT = 6971 // TV's NCLI/XDLY replies arrive here
        // v3.15: Roam's sequential RTCP handshake (see file
        // header item 15): VDLY 500000 µs, wait for XDLY
        // echoing 500000, then CVER as integer 2, wait for
        // NCLI, then the empty 8-byte RR every 1 s. Each step
        // retries every 1 s for up to ~6 s; if the handshake
        // never completes, fall back to the v3.14 behaviour
        // (truthful 32-byte RR every 5 s). Audio never waits
        // on the handshake.
        // v3.17: VDLY was 600000 µs — the audio trailed the
        // picture very slightly, so 500000 µs is the new value.
        private const val VDLY_US = 500000
        private const val HS_STEP_TIMEOUT_MS = 6_000L
        private const val HS_RETRY_MS = 1_000L
        private const val EMPTY_RR_INTERVAL_MS = 1_000L
        private const val HS_VDLY = 0
        private const val HS_CVER = 1
        private const val HS_COMPLETE = 2
        private const val HS_FALLBACK = 3
        private const val PAYLOAD_TYPE_OPUS = 97
        private const val SAMPLE_RATE = 48000
        // Single settled key: the char-transformed form of Roku's
        // constant 95E610D0-7C29-44EF-FB0F-97F1FCE4C297 (each hex
        // digit v -> hex digit for (24 - v) & 15). Used raw.
        private const val AUTH_KEY = "F3A278B8-1C6F-44A9-9D89-F1979CA4C6F1"
        private const val NO_AUDIO_TIMEOUT_MS = 60_000L
        // v3.9: once audio was playing, the TV taking it back
        // (RTP silence) must be reported in 30 s, not 60 — and
        // RTP flowing with no PCM written for 10 s means the
        // decode/playback path has wedged.
        private const val SILENCE_TIMEOUT_MS = 30_000L
        private const val PLAYBACK_STALL_MS = 10_000L
        private const val RR_INTERVAL_MS = 5_000L
        // v3.13: WebSocket heartbeat + stall auto-recovery. Ping
        // the ecp-session every 10 s.
        // v3.14: retry after 2 s of RTP silence (was 10 s) and
        // up to 10 times per session (was once) — the TV ends
        // the stream after a while but resumes on a fresh
        // set-audio-output, and it sends continuously at 100
        // packets/s even in quiet scenes, so 2 s of silence
        // means the stream ended. At most one retry per 15 s
        // window unless the previous retry already brought RTP
        // back; fail only when the WS closes, retries run out,
        // or no RTP arrives for 30 s after the last retry.
        private const val WS_PING_INTERVAL_MS = 10_000L
        private const val RTP_STALL_RETRY_MS = 2_000L
        private const val RESUME_WAIT_MS = 15_000L
        private const val MAX_SAO_RETRIES = 10
        // v3.9: packets each decoder config gets to prove itself
        // before the chain moves on (200 packets ≈ 2 s at the
        // 100 packets/s the TV sends; 4 configs ≈ 8 s, inside
        // the 60 s watchdog). v3.12: earlier versions processed
        // only ~30-45 packets/s because the receive loop blocked
        // on the decoder — fixed in v3.12, so trials are ~2 s
        // each now.
        private const val DECODER_CONFIG_TRIAL_PACKETS = 200L
        // v3.12: bounded queues between receive -> decode ->
        // playback, so a slow stage never stalls the receive
        // loop. 8 pending Opus frames ≈ 80 ms of audio; the PCM
        // FIFO holds ~1 s (48 kHz stereo 16-bit = 192 KB/s).
        // The UDP receive buffer is 1 MB (~5000+ packets) so
        // bursts do not overflow it while the loop catches up.
        private const val MAX_PENDING_FRAMES = 8
        private const val MAX_QUEUED_PCM_BYTES = SAMPLE_RATE * 2 * 2
        private const val UDP_RX_BUF_SIZE = 1024 * 1024
        // v3.9: trial order — config C is proven to decode on
        // this TV, so the chain starts there, then A, B, D.
        private val CONFIG_ORDER = intArrayOf(2, 0, 1, 3)
    }

    @Volatile var running = false
        private set

    private var thread: Thread? = null
    private var ws: EcpWebSocket? = null
    private var udp: DatagramSocket? = null
    private var codec: MediaCodec? = null
    @Volatile private var track: AudioTrack? = null
    // v3.17: audio focus — pause the AudioTrack when a call (or
    // another app) takes focus, resume when it comes back. The
    // TV session keeps running, so a short call does not kill
    // the stream. No telephony permission: focus alone covers
    // calls. The listener runs on the main thread; AudioTrack
    // pause/play are thread-safe, and writes are non-blocking,
    // so a paused track cannot stall the receive loop.
    private val audioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setOnAudioFocusChangeListener { change -> onAudioFocusChange(change) }
            .build()
    @Volatile private var focusPaused = false
    // v3.20: set on AUDIOFOCUS_GAIN — the decode thread drops the
    // stale PCM queued while paused (~1 s) and flushes the track
    // before resuming, so playback restarts live instead of
    // behind the picture. Set here, consumed in
    // writePcmNonBlocking (decode thread) because pcmQueue is
    // only safe to touch from that thread.
    @Volatile private var dropStaleOnResume = false
    private var currentChannels = 2
    private var currentRate = SAMPLE_RATE
    // v3.9: the decoder's REPORTED output format and the track's
    // actual parameters — a mismatch here is scrambled audio, so
    // both are recorded for the status.
    @Volatile private var decoderOutputRate = 0
    @Volatile private var decoderOutputChannels = 0
    @Volatile private var trackRate = 0
    @Volatile private var trackChannels = 0
    // v3.9: set when the first PCM bytes actually reach the
    // AudioTrack; the stall watchdog keys off this.
    @Volatile private var gotAudio = false
    @Volatile private var lastPcmAt = 0L
    // v3.9: last WebSocket notify from the TV (if any), for the
    // failure text when the TV ends the session.
    @Volatile private var lastWsNotify = ""
    // v3.9: first RTP timestamp, so presentation timestamps are
    // relative to stream start instead of the raw random 32-bit
    // RTP timestamp.
    private var firstRtpTs: Long? = null
    private var rtpPort = 0
    private var waitStartMs = 0L
    private var lastRtpAt = 0L
    private var lastRrAt = 0L
    private var lastSeq = 0
    private var tvSsrc = 0
    // v3.6 diagnostics + handshake state. (v3.15: the burst
    // handshake is gone — see file header item 15. The 6971
    // listener stays: the TV's XDLY arrives there and proves
    // our RTCP reaches it, and NCLI arriving there completes
    // the handshake.)
    private var udpRtcp: DatagramSocket? = null
    private var rtcpThread: Thread? = null
    @Volatile private var tvNcliSeen = false
    @Volatile private var xdlyUs: Int? = null
    @Volatile private var saoAccepted = false
    @Volatile private var udpPackets6970 = 0
    @Volatile private var rtpPackets = 0
    @Volatile private var udpPackets6971 = 0
    // v3.15: sequential RTCP handshake state (see file header
    // item 15). The listener thread (XDLY/NCLI arrivals) and
    // the session thread (retries/timeouts) both move this
    // state — transitions hold handshakeLock.
    @Volatile private var handshakeState = HS_VDLY
    private var handshakeStepStartedAt = 0L
    private var vdlySentAt = 0L
    private var cverSentAt = 0L
    private val handshakeLock = Any()
    // v3.15: RTCP receive diagnostics — every packet type
    // arriving on UDP 6971, counted. A TV BYE (PT 203) is the
    // end-of-stream signal no reference watches for; any
    // SR/SDES/other traffic is visible here too.
    @Volatile private var rtcpRxSr = 0
    @Volatile private var rtcpRxRr = 0
    @Volatile private var rtcpRxSdes = 0
    @Volatile private var rtcpRxBye = 0
    @Volatile private var rtcpRxApp = 0
    @Volatile private var rtcpRxAppNcli = 0
    @Volatile private var rtcpRxAppXdly = 0
    @Volatile private var rtcpRxAppOther = 0
    @Volatile private var rtcpRxOther = 0
    @Volatile private var lastByeAtMs = 0L
    @Volatile private var lastSrAtMs = 0L
    // v3.15: empty-RR count (the completed-handshake
    // keep-alive) — the RR cadence is reported in
    // rtcpStatsText.
    @Volatile private var emptyRrSentCount = 0
    // v3.16: outgoing RTCP is back on the 6970 RTP socket
    // (rtcpSendSocket()) — the v3.15 ephemeral send socket is
    // gone. This Philips TV replies to (source port + 1), not
    // to 6971 by convention, so sending from an ephemeral port
    // (src :48305) sent the TV's XDLY replies to 48306, where
    // nothing listens, and the v3.15 handshake stalled in
    // HS_VDLY with CVER never sent. rtcpSendPort records the
    // actual send socket's local port for the status text, so
    // the next test can confirm it reads :6970.
    private var rtcpSendPort = 0
    // v3.15: SAS probe result (query-device-capabilities
    // after auth — read-only, never starts an SAS session).
    @Volatile private var sasStatus = "SAS: unknown"
    // v3.15: live-status refresh while playing, and the
    // decoupled WS-health check timer (see receiveLoop).
    private var lastLiveStatusAt = 0L
    private var lastWsCheckAt = 0L

    // v3.7 decode/playback diagnostics (see file header). Every
    // stage of packets -> decoder -> earphones is counted, and
    // the first decoder/AudioTrack error is kept, so the failure
    // status can name the exact stage that produced nothing.
    @Volatile private var packetsFedToDecoder = 0L
    @Volatile private var inputStarved = 0L
    @Volatile private var framesDroppedOversize = 0L
    @Volatile private var outputBuffers = 0L
    @Volatile private var pcmBytesWritten = 0L
    @Volatile private var writeErrors = 0L
    @Volatile private var lastWriteError = ""
    @Volatile private var lastDecoderError = ""
    @Volatile private var decoderRestarts = 0

    // v3.8 decoder-config fallback chain (see file header).
    // 0 = A: csd-0 OpusHead pre-skip 0 (the v3.4–v3.7 config);
    // 1 = B: csd-0 OpusHead pre-skip 312; 2 = C: csd-0 pre-skip
    // 312 + csd-1 (pre-skip as 8-byte LE long) + csd-2 (empty);
    // 3 = D: no csd buffers at all. packetsAtConfigStart is the
    // rtpPackets count when the current config started, so each
    // config gets DECODER_CONFIG_TRIAL_PACKETS packets to prove
    // itself before the chain moves on. v3.9: the chain starts
    // at C (CONFIG_ORDER[0]) — proven to decode on this TV —
    // then A, B, D; configsTriedList records the trial order
    // for the failure status.
    @Volatile private var decoderConfigIndex = CONFIG_ORDER[0]
    private var configOrderPos = 0
    private val configsTriedList = mutableListOf<Int>()
    private var packetsAtConfigStart = 0L

    // v3.8 first-payload inspection (see file header): the first
    // RTP payload's bytes, Opus TOC decoded, and payload length
    // stats. Reported in the failure status, so a payload that
    // is not raw Opus is visible from the text alone.
    @Volatile private var firstPayloadHex = ""
    @Volatile private var firstPayloadLen = 0
    @Volatile private var minPayloadLen = Int.MAX_VALUE
    @Volatile private var maxPayloadLen = 0
    @Volatile private var tocConfig = -1
    @Volatile private var tocStereo = false
    @Volatile private var tocFrameCode = -1
    @Volatile private var tocValid = false
    private var payloadInspected = false

    // v3.10 PCM sanity + first-packet RTP header (see file
    // header): peak sample level and exact-zero fraction say
    // whether the decoder outputs noise, silence or real audio;
    // the first packet's RTP header bytes say whether the
    // payload slice starts at the right byte.
    @Volatile private var pcmPeak = 0
    @Volatile private var pcmSamples = 0L
    @Volatile private var pcmZeroSamples = 0L
    @Volatile private var firstRtpHeaderHex = ""
    @Volatile private var firstHeaderLen = 0

    // v3.11: decoder PCM encoding (KEY_PCM_ENCODING from the
    // output format — 0 = unknown/absent), track rebuilds, PCM
    // step diagnostic (mean |sample[i+1]-sample[i]| as % of
    // peak: smooth audio is small, noise / byte-swapped audio
    // is huge), and RTCP send proof (counts + last-RR age +
    // send errors). The encoding matters because float PCM
    // played as int16 sounds exactly like harsh static, and
    // the v3.10 stats (peak 62%, 7% zeros) cannot rule it out:
    // silent float samples are exactly 0.0f.
    @Volatile private var decoderOutputEncoding = 0
    @Volatile private var trackRebuilds = 0
    @Volatile private var pcmStepSum = 0L
    @Volatile private var pcmStepCount = 0L
    @Volatile private var pcmMaxStep = 0
    private var pcmPrevSample = 0
    private var pcmPrevValid = false
    @Volatile private var vdlySentCount = 0
    @Volatile private var cverSentCount = 0
    @Volatile private var rrSentCount = 0
    @Volatile private var lastRrSentAt = 0L
    @Volatile private var rtcpSendErrors = 0
    @Volatile private var lastRtcpSendError = ""
    // v3.13: WebSocket heartbeat (pings sent) + stall
    // auto-recovery state.
    // v3.14: up to MAX_SAO_RETRIES re-sends of
    // set-audio-output per session (was one). saoRetryCount:
    // how many went out; saoRetryAt: when the latest went out;
    // rtpResumedAfterRetry: whether any RTP arrived after the
    // latest one (reset on every retry, set in receiveLoop);
    // resumeCount: how many retries brought RTP back.
    private var lastPingAt = 0L
    @Volatile private var pingSentCount = 0
    private var saoRetryCount = 0
    private var saoRetryAt = 0L
    @Volatile private var rtpResumedAfterRetry = false
    @Volatile private var resumeCount = 0

    // v3.12: receive-loop throughput (see file header, item
    // 12) — RTP sequence tracking (16-bit, wraps) + loop rate
    // + queue-drop counts, for the loss diagnostic in the
    // failure status. pendingFrames holds Opus frames the
    // codec had no input buffer for; pcmQueue holds PCM the
    // track could not take yet. Both are bounded and drop
    // the oldest when full — reception never waits on them.
    // v3.14: RTP sequence tracking PER STREAM (see file header,
    // item 14). The TV ends the stream after a while and a fresh
    // set-audio-output starts a new one with the sequence back
    // at 0, so one global first..highest range is meaningless
    // across restarts — loss is summed over each stream's span
    // (completedExpected/completedReceived) plus the current
    // stream's. streamSummaries holds one line per finished
    // stream for the failure status.
    private var streamCount = 0
    private var streamFirstSeq: Int? = null
    private var streamLastSeqRaw = -1
    private var streamHighestExtended = 0L
    private var streamPackets = 0
    private var completedExpected = 0L
    private var completedReceived = 0
    private var firstRtpAtMs = 0L
    // v3.14: decoded-vs-written accounting (see header item
    // 14). pcmBytesDecoded sums info.size for every output
    // buffer the decoder produced; pcmBytesWritten sums what
    // actually reached the AudioTrack. The v3.13 test showed
    // 1552 frames decoded but only 1067520 bytes written (556
    // frames' worth) with 0 dropped — and the counter is never
    // reset, so the gap is real but was invisible. Snapshotted
    // per stream, these totals make the next test decisive
    // about where the bytes go.
    @Volatile private var pcmBytesDecoded = 0L
    private var streamStartOutputBuffers = 0L
    private var streamStartPcmDecoded = 0L
    private var streamStartPcmWritten = 0L
    private val streamSummaries = mutableListOf<String>()
    @Volatile private var udpRxBufSize = 0
    @Volatile private var framesDroppedPending = 0L
    @Volatile private var pcmBytesDropped = 0L
    private val pendingFrames = ArrayDeque<Pair<ByteArray, Long>>()
    private val pcmQueue = ArrayDeque<Pair<ByteArray, Int>>()
    private var pcmQueuedBytes = 0

    // v3.17: request audio focus for the session. A failed
    // request is not fatal — the session still works, the
    // audio just will not auto-pause on a call.
    private fun requestAudioFocus() {
        try {
            audioManager.requestAudioFocus(focusRequest)
        } catch (e: Exception) {
        }
    }

    private fun abandonAudioFocus() {
        try {
            audioManager.abandonAudioFocusRequest(focusRequest)
        } catch (e: Exception) {
        }
    }

    private fun onAudioFocusChange(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                focusPaused = true
                try {
                    track?.pause()
                } catch (e: Exception) {
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                focusPaused = false
                // v3.20: don't play() here — the decode thread first
                // drops the stale PCM queued during the pause and
                // flushes the track (see writePcmNonBlocking), so
                // audio restarts live instead of ~1 s behind.
                dropStaleOnResume = true
                // v3.19: fresh watchdog window — PCM takes a moment
                // to flow again after resume, so don't let the
                // pre-pause silence trip the stall check.
                lastPcmAt = System.currentTimeMillis()
            }
            // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK is ignored:
            // it is for notifications, not calls — keep playing.
        }
    }

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runSession() }, "private-listening").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running = false
        try {
            ws?.close()
        } catch (e: Exception) {
        }
        try {
            udp?.close()
        } catch (e: Exception) {
        }
        try {
            udpRtcp?.close()
        } catch (e: Exception) {
        }
    }

    private fun fail(reason: String) {
        onStatus("Private listening failed — $reason")
    }

    private fun runSession() {
        try {
            // v3.17: take audio focus before anything plays, so
            // an incoming call pauses the track (see
            // onAudioFocusChange). The session keeps running.
            requestAudioFocus()
            val port = bindUdp()
            if (port < 0) {
                fail("couldn't open a UDP port for audio")
                return
            }
            rtpPort = port
            // v3.6: listen on 6971 for the TV's NCLI/XDLY RTCP
            // replies from the start (best effort — the session
            // works without it, just with less diagnostics).
            startRtcpListener()
            onStatus("Private listening — asking the TV to send audio to $phoneIp:$rtpPort…")
            if (!authenticate()) {
                fail("the TV rejected the login")
                return
            }
            // v3.15: probe device capabilities (read-only) —
            // is "mobile-sas" listed as an audio destination
            // on this TV? Never starts an SAS session.
            queryDeviceCapabilities()
            val saoFailure = sendSetAudioOutput()
            if (saoFailure != null) {
                fail(saoFailure)
                return
            }
            // v3.15: sequential RTCP handshake (see file header
            // item 15) — VDLY 500000 µs first, then wait for
            // XDLY echoing 500000, then CVER as integer 2, wait
            // for NCLI. Audio never waits on it: RTP flows and
            // plays while the handshake proceeds.
            waitStartMs = System.currentTimeMillis()
            lastRtpAt = waitStartMs
            startHandshake()
            receiveLoop()
        } catch (e: Throwable) {
            // v3.9: catch Throwable, not just Exception — anything
            // escaping the session thread must still update the
            // status instead of leaving "Private listening on"
            // showing after the audio died.
            if (running) {
                fail("stopped unexpectedly (${e.message ?: e.javaClass.simpleName})")
            }
        } finally {
            cleanup()
            running = false
            try {
                onEnded()
            } catch (e: Exception) {
            }
        }
    }

    private fun bindUdp(): Int {
        for (p in intArrayOf(RTP_PORT_FIRST, 5004, 5006, 0)) {
            try {
                val s = if (p == 0) DatagramSocket() else DatagramSocket(p)
                s.soTimeout = 1000
                // v3.12: the TV sends 100 packets/s; the default
                // UDP receive buffer overflows while the loop is
                // a few ms behind, and the OS then drops packets
                // before the app ever reads them. Ask for 1 MB
                // (the OS may cap it) and record what we got.
                try {
                    s.receiveBufferSize = UDP_RX_BUF_SIZE
                } catch (e: Exception) {
                }
                udpRxBufSize = s.receiveBufferSize
                udp = s
                return s.localPort
            } catch (e: Exception) {
                // Port busy — try the next one.
            }
        }
        return -1
    }

    // --- v3.6: TV RTCP replies on UDP 6971 ------------------------------
    // The TV sends its RTCP APP replies (NCLI, XDLY) on port 6971
    // (RTP port + 1, the conventional RTCP port). A second socket
    // + reader thread parses them: the TV's XDLY carries the A/V
    // sync delay, and its NCLI (v3.15) completes the handshake —
    // seeing either proves the TV is talking back over UDP at all.
    // Every packet type arriving here is counted (see
    // rtcpRxText): a TV BYE is the end-of-stream signal.
    private fun startRtcpListener() {
        val s = try {
            DatagramSocket(RTCP_LISTEN_PORT).apply { soTimeout = 1000 }
        } catch (e: Exception) {
            return // best effort — session continues without it
        }
        udpRtcp = s
        rtcpThread = Thread({ rtcpListenerLoop(s) }, "private-listening-rtcp").apply {
            isDaemon = true
            start()
        }
    }

    // v3.15: every RTCP packet type arriving on UDP 6971 is
    // counted (a TV BYE is the end-of-stream signal no
    // reference watches for). APP packets are counted by name;
    // NCLI completes the handshake, XDLY advances it (see
    // onNcliArrived / onXdlyArrived).
    private fun rtcpListenerLoop(s: DatagramSocket) {
        val buf = ByteArray(4096)
        while (running) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                s.receive(packet)
            } catch (e: SocketTimeoutException) {
                continue
            } catch (e: Exception) {
                return
            }
            udpPackets6971++
            val len = packet.length
            if (len < 2) {
                rtcpRxOther++
                continue
            }
            val b0 = buf[0].toInt() and 0xFF
            val b1 = buf[1].toInt() and 0xFF
            if ((b0 shr 6) != 2) {
                rtcpRxOther++
                continue
            }
            val now = System.currentTimeMillis()
            when (b1) {
                200 -> {
                    rtcpRxSr++
                    lastSrAtMs = now
                }
                201 -> rtcpRxRr++
                202 -> rtcpRxSdes++
                203 -> {
                    rtcpRxBye++
                    lastByeAtMs = now
                }
                204 -> {
                    rtcpRxApp++
                    if (len < 12) {
                        rtcpRxAppOther++
                        continue
                    }
                    val name = String(buf, 8, 4, Charsets.UTF_8)
                    when (name) {
                        "NCLI" -> onNcliArrived()
                        "XDLY" -> {
                            if (len < 16) {
                                rtcpRxAppOther++
                            } else {
                                rtcpRxAppXdly++
                                val data = ((buf[12].toInt() and 0xFF) shl 24) or
                                    ((buf[13].toInt() and 0xFF) shl 16) or
                                    ((buf[14].toInt() and 0xFF) shl 8) or
                                    (buf[15].toInt() and 0xFF)
                                onXdlyArrived(data)
                            }
                        }
                        else -> rtcpRxAppOther++
                    }
                }
                else -> rtcpRxOther++
            }
        }
    }

    // --- v3.15: sequential RTCP handshake (see file header
    // item 15) -------------------------------------------------------
    // Roam's exact sequence: VDLY 500000 µs -> wait for XDLY
    // echoing 500000 -> CVER as integer 2 -> wait for NCLI ->
    // empty 8-byte RR every 1 s. Each step retries every 1 s
    // for up to ~6 s; if the handshake never completes, the
    // session falls back to the v3.14 behaviour (truthful
    // 32-byte RR every 5 s) and keeps reporting "TV NCLI: no".
    // Audio never waits on the handshake: RTP flows and plays
    // while it proceeds, and the state machine is driven from
    // the receive loop (checkHandshakeProgress) plus the 6971
    // listener thread (onXdlyArrived / onNcliArrived).

    // Start the handshake: VDLY 500000 µs to TV:5150. Called
    // once, right after set-audio-output (runSession).
    private fun startHandshake() {
        synchronized(handshakeLock) {
            handshakeState = HS_VDLY
            handshakeStepStartedAt = System.currentTimeMillis()
        }
        sendVdly()
    }

    // (Re-)send VDLY 500000 µs. Records the send time for the
    // 1 s retry timer.
    private fun sendVdly() {
        vdlySentAt = System.currentTimeMillis()
        sendRtcpApp("VDLY", VDLY_US)
    }

    // Send CVER as a 32-bit big-endian INTEGER 2 (bytes
    // 00 00 00 02) — NOT the ASCII digits v3.6–v3.14 sent
    // (packed as 0x30303032). Roam's current protocol doc: the
    // TV only answers a CVER it accepts with NCLI, and it never
    // answered ours.
    private fun sendCver() {
        cverSentAt = System.currentTimeMillis()
        sendRtcpApp("CVER", 2)
    }

    // TV's XDLY arrived on 6971. In the VDLY step, only an
    // echo of exactly 500000 advances the handshake (Roam);
    // any other value means the TV answered but did not echo
    // ours, so re-send VDLY and keep waiting inside the step
    // budget.
    private fun onXdlyArrived(value: Int) {
        xdlyUs = value
        var advance = false
        var reInsist = false
        synchronized(handshakeLock) {
            if (handshakeState == HS_VDLY) {
                if (value == VDLY_US) {
                    handshakeState = HS_CVER
                    handshakeStepStartedAt = System.currentTimeMillis()
                    advance = true
                } else {
                    reInsist = true
                }
            }
        }
        if (advance) sendCver() else if (reInsist) sendVdly()
    }

    // TV's NCLI arrived on 6971 — the TV accepted our CVER.
    // The handshake is complete; from here the keep-alive is
    // the empty 8-byte Receiver Report every 1 s (Roam). Also
    // completes from FALLBACK: a late NCLI is still the TV's
    // acknowledgement of the last CVER we sent.
    private fun onNcliArrived() {
        tvNcliSeen = true
        rtcpRxAppNcli++
        synchronized(handshakeLock) {
            if (handshakeState == HS_CVER || handshakeState == HS_FALLBACK) {
                handshakeState = HS_COMPLETE
            }
        }
    }

    // Drive the handshake from the receive loop (called from
    // both branches, like checkWsHeartbeat). Retries the
    // current step's packet every 1 s; if a step runs past its
    // ~6 s budget without its answer, fall back to the v3.14
    // behaviour (truthful 32-byte RR every 5 s).
    private fun checkHandshakeProgress() {
        val now = System.currentTimeMillis()
        var toSend: String? = null
        synchronized(handshakeLock) {
            when (handshakeState) {
                HS_VDLY -> {
                    if (now - handshakeStepStartedAt > HS_STEP_TIMEOUT_MS) {
                        handshakeState = HS_FALLBACK
                    } else if (now - vdlySentAt > HS_RETRY_MS) {
                        toSend = "VDLY"
                    }
                }
                HS_CVER -> {
                    if (now - handshakeStepStartedAt > HS_STEP_TIMEOUT_MS) {
                        handshakeState = HS_FALLBACK
                    } else if (now - cverSentAt > HS_RETRY_MS) {
                        toSend = "CVER"
                    }
                }
            }
        }
        if (toSend == "VDLY") sendVdly() else if (toSend == "CVER") sendCver()
    }

    // Failure text for the no-audio timeout: report every stage,
    // so the next test tells us exactly where it stops — "nothing
    // arrived" vs "arrived but could not be decoded" vs "decoded
    // but never reached the earphones" are three different fixes.
    // v3.8 also reports which decoder configs were tried and the
    // first-payload inspection, so a payload that is not raw Opus
    // is visible from the text alone.
    private fun noAudioFailure(): String {
        val ncli = if (tvNcliSeen) "yes" else "no"
        val xdly = if (xdlyUs != null) ", XDLY ${xdlyUs!! / 1000} ms" else ""
        val accepted = if (saoAccepted) "TV accepted the request" else "TV didn't answer the request"
        val err = if (lastDecoderError.isNotEmpty()) ", last decoder error: $lastDecoderError" else ""
        // v3.9: configs tried, in trial order (chain starts at C).
        val configsTried = configsTriedList.joinToString(", ") { decoderConfigName(it) }
        val stage: String = when {
            rtpPackets == 0 -> "no packets arrived at all"
            packetsFedToDecoder == 0L ->
                "$rtpPackets packets arrived, 0 fed to the decoder (input starved $inputStarved times$err)"
            outputBuffers == 0L ->
                "$rtpPackets packets arrived, $packetsFedToDecoder fed to the decoder, 0 decoded$err (decoder configs tried: $configsTried)"
            pcmBytesWritten == 0L -> {
                val werr = if (lastWriteError.isNotEmpty()) " ($lastWriteError)" else ""
                "$rtpPackets packets arrived, $outputBuffers frames decoded, 0 bytes written to earphones$werr"
            }
            else -> "$rtpPackets packets arrived, $outputBuffers frames decoded, $pcmBytesWritten bytes written; decoder ${decoderFormatText()}; ${pcmStatsText()}${rtpHeaderText()}"
        }
        return "no audio in 60 s ($accepted; $stage; $udpPackets6970 UDP packets on :$rtpPort, TV NCLI: $ncli$xdly; ${payloadInspectionText()}; ${rtcpStatsText()}; ${wsStatsText()}; ${rtpLossText()}). " +
            "Try playing a show first, then tap the headphones button."
    }

    // v3.9: the "on" status names the winning decoder config and
    // the decoder's reported output format plus the first
    // payload's TOC — so a garbled stream is diagnostic from
    // the text alone.
    private fun playingStatusText(): String {
        val fmt = if (decoderOutputRate > 0) {
            "${decoderOutputRate / 1000} kHz ${if (decoderOutputChannels == 1) "mono" else "stereo"}"
        } else {
            "48 kHz stereo"
        }
        val toc = if (payloadInspected) ", TOC config $tocConfig, frames/code $tocFrameCode" else ""
        return "Private listening on — TV audio is playing on your phone (decoder config ${decoderConfigName(decoderConfigIndex)}; $fmt$toc). ${liveSummaryText()}"
    }

    // v3.15: running totals for the LIVE "on" / interim status —
    // v3.14 never reached its failure status (it keeps
    // restarting until the user stops it), so the user could
    // not screenshot any numbers. The live status carries the
    // diagnostics, so a mid-run screenshot is enough. Refreshed
    // every 5 s while playing (receiveLoop) and on every retry.
    private fun liveSummaryText(): String {
        val ncli = if (tvNcliSeen) "yes" else "no"
        val hs = when (handshakeState) {
            HS_COMPLETE -> "complete"
            HS_FALLBACK -> "fallback"
            HS_CVER -> "wait-NCLI"
            else -> "wait-XDLY"
        }
        val first = streamFirstSeq
        val lossPart = if (first == null) {
            "no RTP yet"
        } else {
            val expected = completedExpected + (streamHighestExtended - first + 1)
            val received = completedReceived + streamPackets
            val lost = (expected - received).coerceAtLeast(0)
            val pct = if (expected > 0) lost * 100 / expected else 0
            "lost ~$lost ($pct%)"
        }
        val retryPart = if (saoRetryCount > 0) ", retries: $saoRetryCount, resumed ${resumeCount}x" else ""
        return "NCLI: $ncli, HS: $hs, streams: $streamCount, packets: $rtpPackets, $lossPart$retryPart; ${rtcpStatsText()}; ${wsStatsText()}"
    }

    // v3.9: failure text for a stream that was playing and then
    // died — RTP silence, a wedged decoder/track, or the TV
    // closing the control connection. Names every stage, so the
    // next test tells us exactly where it stopped.
    private fun playbackStallFailure(reason: String): String {
        val ncli = if (tvNcliSeen) "yes" else "no"
        val xdly = if (xdlyUs != null) ", XDLY ${xdlyUs!! / 1000} ms" else ""
        val err = if (lastDecoderError.isNotEmpty()) ", last decoder error: $lastDecoderError" else ""
        val werr = if (lastWriteError.isNotEmpty()) ", last write error: $lastWriteError" else ""
        val wsNote = if (lastWsNotify.isNotEmpty()) ", TV said: $lastWsNotify" else ""
        val outFmt = decoderFormatText()
        val trkFmt = if (trackRate > 0) "${trackRate} Hz/${trackChannels}ch" else "unknown"
        // v3.11: how many times the AudioTrack was rebuilt
        // mid-stream — a track released and recreated while
        // writes are in flight would garble the audio, so the
        // count belongs in the status.
        val rebuilds = if (trackRebuilds > 0) ", track rebuilt ${trackRebuilds}x" else ""
        // v3.10: last-RTP age, PCM sanity and the first packet's
        // RTP header — they say whether the TV stopped sending,
        // whether the decoder outputs noise, and whether the
        // payload slice starts at the right byte.
        val rtpAgo = (System.currentTimeMillis() - lastRtpAt) / 1000
        // v3.14: the stall auto-recovery outcome across up to
        // 10 retries — how many went out, how many brought the
        // stream back, and whether the latest one did. Only
        // present when a retry was attempted.
        val resumeNote = when {
            saoRetryCount == 0 -> ""
            rtpResumedAfterRetry -> "; stream resumed after re-set-audio-output (retries: $saoRetryCount, resumed ${resumeCount}x), then stopped again"
            else -> "; TV did not resume after re-set-audio-output (retries: $saoRetryCount)"
        }
        return "$reason ($rtpPackets packets arrived, $packetsFedToDecoder fed, $outputBuffers frames decoded, $pcmBytesWritten bytes written; " +
            "decoder config ${decoderConfigName(decoderConfigIndex)}, decoder output $outFmt, track $trkFmt$rebuilds$err$werr; " +
            "${pcmStatsText()}; last RTP ${rtpAgo}s ago${rtpHeaderText()}; " +
            "TV NCLI: $ncli$xdly$wsNote; ${rtcpStatsText()}; ${wsStatsText()}$resumeNote; ${rtpLossText()}). Tap the headphones button to try again."
    }

    // v3.9: once audio was playing, a stream that goes quiet must
    // say so within seconds — never leave "Private listening on"
    // showing after the TV has taken the audio back (RTP silence)
    // or the decoder/track has wedged while RTP still arrives
    // (no PCM written). Returns true when the session must end.
    private fun checkPlaybackStall(): Boolean {
        if (!gotAudio) return false
        val now = System.currentTimeMillis()
        val rtpSilentMs = now - lastRtpAt
        // v3.14: fast, repeated auto-recovery. The TV ends the
        // stream after a while (v3.13: ~10 s, then ~5.6 s) but
        // resumes on a fresh set-audio-output — and it sends
        // continuously at 100 packets/s even in quiet scenes
        // (silence frames), so 2 s of silence means the stream
        // ended, not a pause in the show. Retry up to 10 times
        // per session: at most one retry per 15 s window while
        // the TV has not answered the last one, but as soon as
        // a retry HAS brought RTP back and the stream dies
        // again, a fresh 2 s silence earns a new retry at once
        // (the TV already answered — no need to wait out the
        // window). Only fail when the WebSocket closes, retries
        // run out, or no RTP arrives for 30 s after the last
        // retry. The failure text reports the retry/resume
        // counts (see playbackStallFailure).
        val answered = rtpResumedAfterRetry
        if (rtpSilentMs > RTP_STALL_RETRY_MS && (ws?.isAlive() == true) &&
            saoRetryCount < MAX_SAO_RETRIES &&
            (answered || now - saoRetryAt > RESUME_WAIT_MS)
        ) {
            saoRetryCount++
            saoRetryAt = now
            rtpResumedAfterRetry = false
            sendSetAudioOutputRaw()
            onStatus("Private listening — audio stopped; asking the TV to resume… ${liveSummaryText()}")
            return false
        }
        // Inside a resume window after an unanswered retry:
        // give the TV time to resume before judging the stream
        // dead.
        if (saoRetryCount > 0 && !rtpResumedAfterRetry && now - saoRetryAt <= RESUME_WAIT_MS) {
            return false // still inside the 15 s resume window
        }
        // Retries exhausted: one last 30 s grace after the
        // final retry before failing.
        if (saoRetryCount >= MAX_SAO_RETRIES && now - saoRetryAt <= SILENCE_TIMEOUT_MS) {
            return false
        }
        if (now - lastRtpAt > SILENCE_TIMEOUT_MS) {
            fail(playbackStallFailure("audio stopped arriving from the TV"))
            return true
        }
        // v3.19: while paused for audio focus (another app playing
        // sound, or a call), no PCM is expected — the track is
        // deliberately paused, so do NOT kill the session. It
        // resumes on AUDIOFOCUS_GAIN. Only a genuinely wedged
        // track (RTP flowing, focus held, still no PCM) fails here.
        if (!focusPaused && now - lastPcmAt > PLAYBACK_STALL_MS) {
            // v3.10: say which it is — RTP gone quiet (the TV
            // stopped sending) is a different fault from RTP
            // flowing while the decoder/track wedged. Never claim
            // "RTP still arriving" unless a packet arrived within
            // the last few seconds.
            if (rtpSilentMs > 3000) {
                fail(playbackStallFailure("no RTP from the TV for ${rtpSilentMs / 1000} s (last packet #$rtpPackets)"))
            } else {
                fail(playbackStallFailure("audio stopped playing — RTP still arriving but no sound reached the earphones for 10 s"))
            }
            return true
        }
        return false
    }

    // v3.8: one-line summary of the first RTP payload, for the
    // failure status. If the payload does not parse as Opus, the
    // text says so outright — that answer alone decides whether
    // the next fix is in the decoder config or in the payload
    // handling.
    private fun payloadInspectionText(): String {
        if (!payloadInspected) return "no audio payload seen"
        val validity = if (tocValid) "looks like Opus" else "payload does not look like Opus"
        val lenStats = if (minPayloadLen == Int.MAX_VALUE) {
            "payload len $firstPayloadLen bytes"
        } else {
            "payload len $firstPayloadLen bytes (min $minPayloadLen, max $maxPayloadLen)"
        }
        return "first audio bytes: $firstPayloadHex, TOC config $tocConfig, stereo ${if (tocStereo) 1 else 0}, frames/code $tocFrameCode, $lenStats — $validity"
    }

    // v3.10: PCM sanity summary for the failure status — peak
    // sample level (of 32767) and the fraction of samples that
    // are exactly zero. Clean speech/music has a high peak and
    // few exact zeros; pure noise has a high peak and almost no
    // zeros; silence has a peak near 0.
    // v3.11: also the mean sample-to-sample step as % of peak.
    // Smooth real audio changes slowly (mean step a few % of
    // peak); noise — or byte-swapped audio, where the low byte
    // becomes the high byte — jumps wildly from sample to
    // sample (mean step tens of % of peak). This is the
    // discriminator the peak/zero stats cannot give: the v3.10
    // test (peak 62%, 7% zeros) fits both real audio and
    // byte-swapped audio, because zeros stay zero under a
    // byte swap.
    private fun pcmStatsText(): String {
        if (pcmSamples == 0L) return "no PCM samples"
        val zeroPct = pcmZeroSamples * 100 / pcmSamples
        val stepPart = if (pcmStepCount > 0 && pcmPeak > 0) {
            val meanStepPct = (pcmStepSum / pcmStepCount) * 100 / pcmPeak
            ", mean step $meanStepPct% of peak"
        } else ""
        return "PCM peak $pcmPeak/32767, zero samples $zeroPct%$stepPart"
    }

    // v3.11: the decoder's PCM encoding, as reported in its
    // output format (KEY_PCM_ENCODING). 0 = the decoder did
    // not report one (treated as 16-bit). If the decoder
    // outputs float and the track is PCM_16BIT, the float bytes
    // played as int16 sound exactly like harsh static.
    private fun pcmEncodingName(enc: Int): String = when (enc) {
        AudioFormat.ENCODING_PCM_16BIT -> "PCM16"
        AudioFormat.ENCODING_PCM_FLOAT -> "PCM_FLOAT"
        AudioFormat.ENCODING_PCM_8BIT -> "PCM8"
        else -> "PCM?"
    }

    private fun decoderFormatText(): String {
        return if (decoderOutputRate > 0) {
            "${decoderOutputRate} Hz/${decoderOutputChannels}ch/${pcmEncodingName(decoderOutputEncoding)}"
        } else {
            "unknown"
        }
    }

    // v3.11: proof of what RTCP actually left the phone — counts
    // of every packet type sent, how long ago the last Receiver
    // Report went out, and any send errors (previously swallowed
    // silently, so a broken send path looked identical to a TV
    // that ignores us).
    // v3.15: also the RR cadence actually achieved (RRs sent /
    // seconds of listening), the RTCP send socket's source
    // port, and what arrived on 6971 (see rtcpRxText).
    private fun rtcpStatsText(): String {
        val rrAgo = if (lastRrSentAt > 0) {
            "${(System.currentTimeMillis() - lastRrSentAt) / 1000}s ago"
        } else {
            "never"
        }
        val cadence = if (waitStartMs > 0 && rrSentCount > 0) {
            val secs = ((System.currentTimeMillis() - waitStartMs) / 1000).coerceAtLeast(1)
            val tenths = (rrSentCount * 10 / secs).toInt()
            ", ${tenths / 10}.${tenths % 10}/s"
        } else {
            ""
        }
        // v3.16: the source port is the 6970 RTP socket's local
        // port (rtcpSendSocket() records it on every send); the
        // fallback covers the status being read before the first
        // send, so the next test can confirm it reads :6970.
        val srcPort = if (rtcpSendPort > 0) rtcpSendPort else (udp?.localPort ?: 0)
        val src = if (srcPort > 0) ", src :$srcPort" else ""
        val err = if (rtcpSendErrors > 0) {
            ", RTCP send errors: $rtcpSendErrors (last: $lastRtcpSendError)"
        } else {
            ""
        }
        // v3.13: NCLI is no longer sent (see header item 13), so
        // it is no longer counted here either.
        return "RTCP sent: VDLY $vdlySentCount, CVER $cverSentCount, RR $rrSentCount, empty $emptyRrSentCount$cadence (last $rrAgo$src)$err; ${rtcpRxText()}"
    }

    // v3.15: every RTCP packet type arriving on UDP 6971,
    // counted — a TV BYE (PT 203) is the end-of-stream signal
    // no reference watches for.
    private fun rtcpRxText(): String {
        val bye = if (lastByeAtMs > 0) {
            ", last BYE ${(System.currentTimeMillis() - lastByeAtMs) / 1000}s ago"
        } else {
            ""
        }
        val other = if (rtcpRxRr + rtcpRxSdes + rtcpRxOther > 0) {
            ", other PT: RR $rtcpRxRr/SDES $rtcpRxSdes/other $rtcpRxOther"
        } else {
            ""
        }
        return "RTCP rx: SR $rtcpRxSr, BYE $rtcpRxBye$bye, APP NCLI $rtcpRxAppNcli/XDLY $rtcpRxAppXdly/other $rtcpRxAppOther$other"
    }

    // v3.10: first packet's RTP header bytes + computed header
    // length, for the failure status — byte-level evidence for
    // whether the payload slice starts at the right byte.
    private fun rtpHeaderText(): String {
        if (firstRtpHeaderHex.isEmpty()) return ""
        return "; RTP hdr: $firstRtpHeaderHex (headerLen $firstHeaderLen)"
    }

    // v3.14: RTP loss + loop rate, summed over streams. The
    // sequence restarts at 0 on every new stream, so one global
    // range is meaningless across restarts — "seq 0..991,
    // received 1553" compared 1553 packets against a 992 span.
    // Completed streams contribute their span and received
    // count; the current stream contributes its own. If the TV
    // really stops, the highest sequence stays near the
    // received count; if the loop is too slow, the highest runs
    // far ahead — the socket buffer overflowed and the OS
    // dropped the rest before the app ever read them.
    private fun rtpLossText(): String {
        val first = streamFirstSeq ?: return "no RTP seq seen"
        val expected = completedExpected + (streamHighestExtended - first + 1)
        if (expected <= 0) return "no RTP seq seen"
        val received = completedReceived + streamPackets
        val lost = (expected - received).coerceAtLeast(0)
        val pct = lost * 100 / expected
        val spanMs = (lastRtpAt - firstRtpAtMs).coerceAtLeast(1L)
        val rate = rtpPackets * 1000 / spanMs
        val buf = if (udpRxBufSize > 0) ", UDP rx buf ${udpRxBufSize}B" else ""
        // v3.13: always show the drop counts, even when zero —
        // the next test must be able to tell whether any decoded
        // audio was lost after decoding (mean step rose 8% ->
        // 20% in v3.12's test; the counts say whether the new
        // write path roughened it).
        val drops = ", dropped: $framesDroppedPending frames pending, $pcmBytesDropped PCM bytes"
        // v3.14: decoded-vs-written accounting — the v3.13 test
        // showed 1552 frames decoded but only 1067520 bytes
        // written (556 frames' worth) with 0 dropped, and the
        // counter is never reset, so the gap is real but was
        // invisible. These two totals make the next test
        // decisive: equal totals mean every decoded byte reached
        // the track; a gap with 0 drops means decoded bytes are
        // being lost somewhere the drop counters do not see.
        val accounting = ", PCM decoded ${pcmBytesDecoded} bytes, written ${pcmBytesWritten} bytes"
        return "streams: $streamCount, received $received, lost ~$lost ($pct%), $rate pkts/s$buf$drops$accounting; ${streamBreakdown()}"
    }

    // v3.14: one line per stream for the failure status —
    // finished streams from the archive, the current stream
    // live. The per-stream decoded/written split is what makes
    // the v3.13 accounting gap diagnosable: it shows exactly
    // which stream lost bytes.
    private fun streamBreakdown(): String {
        val cur = "stream $streamCount (seq ${streamFirstSeq}..$streamHighestExtended): $streamPackets pkts, " +
            "${outputBuffers - streamStartOutputBuffers} frames, " +
            "${pcmBytesDecoded - streamStartPcmDecoded} PCM bytes decoded, " +
            "${pcmBytesWritten - streamStartPcmWritten} bytes written"
        return if (streamSummaries.isEmpty()) cur else (streamSummaries + cur).joinToString("; ")
    }

    // v3.14: start tracking a new RTP stream — the first
    // packet of the session, or a restart after the TV ended
    // the previous stream. Snapshots the decoded/written
    // counters so the new stream's split is measured on its
    // own, and resets the presentation-timestamp anchor: the
    // new stream's timestamps are its own (a stale anchor from
    // stream 1 would make stream 2's timestamps wrap to ~2^32
    // and confuse the decoder).
    private fun startNewStream(seq: Int) {
        streamCount++
        streamFirstSeq = seq
        streamLastSeqRaw = seq
        streamHighestExtended = seq.toLong()
        streamPackets = 0
        streamStartOutputBuffers = outputBuffers
        streamStartPcmDecoded = pcmBytesDecoded
        streamStartPcmWritten = pcmBytesWritten
        firstRtpTs = null
    }

    // v3.14: archive the finished stream's span and counts so
    // the loss figure stays honest across restarts. Called when
    // the first packet of the next stream arrives — by then the
    // old stream's output has been fully drained (the socket
    // timeout branch drains on every silence), so its counts
    // are final.
    private fun archiveStream() {
        val first = streamFirstSeq ?: return
        completedExpected += streamHighestExtended - first + 1
        completedReceived += streamPackets
        streamSummaries.add(
            "stream $streamCount (seq $first..$streamHighestExtended): $streamPackets pkts, " +
            "${outputBuffers - streamStartOutputBuffers} frames, " +
            "${pcmBytesDecoded - streamStartPcmDecoded} PCM bytes decoded, " +
            "${pcmBytesWritten - streamStartPcmWritten} bytes written"
        )
    }

    // v3.8: inspect one RTP payload (the first one, plus length
    // stats for every packet). Records the first 8 bytes as hex,
    // decodes the Opus TOC byte (RFC 6716 §3.1: config =
    // bits 7-3, stereo = bit 2, frame-count code = bits 1-0),
    // and checks the payload parses as Opus at all: at least 2
    // bytes, and for frame-count codes 1/2/3 the size byte(s)
    // must be in range. All Opus configs 0-31 map to a valid
    // frame size, so the config bits alone never invalidate.
    private fun inspectPayload(payload: ByteArray) {
        if (payload.isEmpty()) return
        if (payload.size < minPayloadLen) minPayloadLen = payload.size
        if (payload.size > maxPayloadLen) maxPayloadLen = payload.size
        if (payloadInspected) return
        payloadInspected = true
        firstPayloadLen = payload.size
        val n = minOf(8, payload.size)
        firstPayloadHex = payload.copyOfRange(0, n).joinToString(" ") {
            "%02X".format(it.toInt() and 0xFF)
        }
        val toc = payload[0].toInt() and 0xFF
        tocConfig = (toc shr 3) and 0x1F
        tocStereo = (toc and 0x04) != 0
        tocFrameCode = toc and 0x03
        tocValid = when {
            payload.size < 2 -> false
            tocFrameCode == 1 -> (payload.size - 1) % 2 == 0
            tocFrameCode == 2 -> {
                val n1 = payload[1].toInt() and 0xFF
                n1 in 1..251 && 2 + n1 < payload.size
            }
            tocFrameCode == 3 -> {
                // Arbitrary frame count (RFC 7587 §4.2): byte 1
                // is the frame count (1..48); the size bytes
                // follow, so at least 3 bytes must be present.
                val count = payload[1].toInt() and 0xFF
                count in 1..48 && payload.size >= 3
            }
            else -> true // code 0: single frame
        }
    }

    // --- WebSocket auth ----------------------------------------------------

    private fun authResponse(challenge: String, keyBytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(challenge.toByteArray(Charsets.UTF_8))
        md.update(keyBytes)
        return Base64.encodeToString(md.digest(), Base64.NO_WRAP)
    }

    // v3.9: the authenticate reply, shared by the first login
    // and by re-authentication if the TV sends a fresh challenge
    // while streaming (see checkWsHealth).
    private fun buildAuthJson(challenge: String): String {
        val response = authResponse(challenge, AUTH_KEY.toByteArray(Charsets.UTF_8))
        return "{\"request\":\"authenticate\",\"request-id\":\"1\"," +
            "\"param-response\":\"$response\"," +
            "\"param-has-microphone\":\"false\"," +
            "\"param-client-friendly-name\":\"Roku Direct Remote\"}"
    }

    private fun authenticate(): Boolean {
        if (!running) return false
        val sock = EcpWebSocket(tvIp)
        try {
            if (!sock.connect()) {
                sock.close()
                return false
            }
            val challenge = waitForChallenge(sock, 5000)
            if (challenge == null) {
                sock.close()
                return false
            }
            sock.sendText(buildAuthJson(challenge))
            if (waitForAuthReply(sock, 5000)) {
                ws = sock
                return true
            }
            sock.close()
        } catch (e: Exception) {
            try {
                sock.close()
            } catch (ignored: Exception) {
            }
        }
        return false
    }

    private fun waitForChallenge(sock: EcpWebSocket, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            val msg = sock.pollMessage(minOf(remaining, 1000)) ?: continue
            val ch = jsonString(msg, "param-challenge")
            if (ch != null) return ch
        }
        return null
    }

    private fun waitForAuthReply(sock: EcpWebSocket, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (running) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return false
            val msg = sock.pollMessage(minOf(remaining, 1000)) ?: continue
            if (jsonString(msg, "response") == "authenticate") {
                return jsonString(msg, "status") == "200"
            }
        }
        return false
    }

    // Send set-audio-output and wait up to 5 s for the TV's reply.
    // Returns null when the TV accepts (status 200) or when it
    // never answers (the stream starting is the real test); returns
    // a failure reason when the TV explicitly rejects the request.
    private fun sendSetAudioOutput(): String? {
        val w = ws ?: return "couldn't reach the TV"
        val json = setAudioOutputJson()
        try {
            w.sendText(json)
        } catch (e: Exception) {
            return "couldn't reach the TV"
        }
        val deadline = System.currentTimeMillis() + 5000
        while (running) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null // no reply — proceed, RTP is the real test
            val msg = try {
                w.pollMessage(minOf(remaining, 1000))
            } catch (e: Exception) {
                return null
            } ?: continue
            if (jsonValue(msg, "response") == "set-audio-output") {
                val status = jsonValue(msg, "status") ?: "?"
                if (status == "200") {
                    saoAccepted = true
                    return null
                }
                val statusMsg = jsonValue(msg, "status-msg") ?: ""
                return "set-audio-output returned $status: $statusMsg"
            }
            // Any other message (e.g. a notify) is not our reply — keep waiting.
        }
        return null
    }

    // v3.15: after WS auth, ask the TV what it can do —
    // specifically whether "mobile-sas" is listed among the
    // audio destinations. Read-only: this never starts an SAS
    // session (SAS is a much bigger build, and the
    // swift-roku-sas code is GPL — which matters because the
    // user plans to sell this app). The response is scanned
    // for the "mobile-sas" string, so any JSON shape works; a
    // missing reply leaves SAS unknown. At most ~2 s.
    private fun queryDeviceCapabilities() {
        val w = ws ?: return
        try {
            w.sendText("{\"request\":\"query-device-capabilities\",\"request-id\":\"2\"}")
        } catch (e: Exception) {
            sasStatus = "SAS: unknown (send failed)"
            return
        }
        val deadline = System.currentTimeMillis() + 2000
        while (running) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val msg = try {
                w.pollMessage(minOf(remaining, 500))
            } catch (e: Exception) {
                break
            } ?: continue
            if (msg.contains("param-challenge")) {
                // Fresh challenge mid-query — answer it, as
                // checkWsHealth does, rather than dropping it.
                val ch = jsonString(msg, "param-challenge")
                if (ch != null) {
                    try {
                        w.sendText(buildAuthJson(ch))
                    } catch (e: Exception) {
                    }
                }
                continue
            }
            if (jsonValue(msg, "response") == "query-device-capabilities") {
                sasStatus = if (msg.contains("mobile-sas")) "SAS: available" else "SAS: not listed"
                return
            }
            // Any other message is not our reply — keep waiting.
        }
        if (sasStatus == "SAS: unknown") sasStatus = "SAS: unknown (no reply)"
    }

    private fun setAudioOutputJson(): String {
        val devname = "$phoneIp:$rtpPort:97:960"
        return "{\"request\":\"set-audio-output\",\"request-id\":\"1\"," +
            "\"param-audio-output\":\"datagram\"," +
            "\"param-devname\":\"$devname\"}"
    }

    // Fire-and-forget resend of set-audio-output (the ~10 s retry
    // in receiveLoop): no reply wait, so RTP reception is not stalled.
    private fun sendSetAudioOutputRaw() {
        val w = ws ?: return
        try {
            w.sendText(setAudioOutputJson())
        } catch (e: Exception) {
        }
    }

    // v3.13: WebSocket state + ping count, for the failure
    // status. If the WS was closed when the stream died, that
    // is the cause — say so plainly — rather than blaming the
    // TV for ending the stream.
    private fun wsStatsText(): String {
        val state = if (ws?.isAlive() == true) "open" else "closed"
        return "WS: $state, pings $pingSentCount; $sasStatus"
    }

    // v3.13: WebSocket heartbeat — ping the ecp-session every
    // 10 s while listening. The TV stopped the stream at ~16 s
    // in v3.12's test with the keep-alive flowing, so a WS idle
    // timeout (~15-20 s) is a live suspect. Harmless if the TV
    // ignores pings; a dead socket is left for checkWsHealth
    // to report. Called from receiveLoop (both branches).
    private fun checkWsHeartbeat() {
        val w = ws ?: return
        val now = System.currentTimeMillis()
        if (now - lastPingAt > WS_PING_INTERVAL_MS) {
            lastPingAt = now
            try {
                w.sendPing()
                pingSentCount++
            } catch (e: Exception) {
                // Dead socket — checkWsHealth reports it.
            }
        }
    }

    // v3.9: while streaming, the TV can close the ecp-session
    // WebSocket or ask for a fresh auth challenge — either way
    // the session must not sit on a stale "Private listening on"
    // status. Poll the socket for queued messages (a fresh
    // challenge is answered in place) and check the socket is
    // still alive. Returns false when the session must end
    // (the status is already set by then).
    private fun checkWsHealth(): Boolean {
        val w = ws ?: return true
        if (!w.isAlive()) {
            fail("the TV closed the control connection")
            return false
        }
        while (true) {
            val msg = try {
                w.pollMessage(0)
            } catch (e: Exception) {
                null
            } ?: break
            if (msg.contains("param-challenge")) {
                val ch = jsonString(msg, "param-challenge")
                if (ch != null) {
                    try {
                        w.sendText(buildAuthJson(ch))
                    } catch (e: Exception) {
                    }
                }
            } else if (msg.contains("notify")) {
                lastWsNotify = msg.take(120)
            }
        }
        return true
    }

    // --- RTCP ---------------------------------------------------------------

    private fun putInt(buf: ByteArray, off: Int, value: Int) {
        buf[off] = ((value shr 24) and 0xFF).toByte()
        buf[off + 1] = ((value shr 16) and 0xFF).toByte()
        buf[off + 2] = ((value shr 8) and 0xFF).toByte()
        buf[off + 3] = (value and 0xFF).toByte()
    }

    // v3.16: the socket outgoing RTCP leaves from — the 6970
    // RTP socket, as in v3.6–v3.14. The v3.15 ephemeral send
    // socket is reverted: this TV replies to (source port +
    // 1), so an ephemeral source sent its XDLY replies to a
    // port nothing listens on and the handshake stalled in
    // HS_VDLY. rtcpSendPort records the socket's local port
    // for the status text (should read :6970).
    private fun rtcpSendSocket(): DatagramSocket? {
        val s = udp
        if (s != null) rtcpSendPort = s.localPort
        return s
    }

    // RTCP APP packet (RFC 3550), always 16 bytes: V=2, PT=204,
    // length 3 words, SSRC 0, 4-char name, 4-byte big-endian data.
    // Sent to the TV's RTCP port (5150) ONLY, from the 6970 RTP
    // socket (v3.16 revert — the v3.15 ephemeral send socket
    // lost the TV's replies; see header item 16).
    // v3.11: every send is counted and every failure recorded —
    // a broken send path used to look identical to a TV that
    // ignores us, because the exceptions were swallowed.
    private fun sendRtcpApp(name: String, data: Int) {
        val s = rtcpSendSocket()
        if (s == null) {
            rtcpSendErrors++
            lastRtcpSendError = "RTCP $name: no UDP socket"
            return
        }
        val pkt = ByteArray(16)
        pkt[0] = 0x80.toByte()
        pkt[1] = 204.toByte()
        pkt[2] = 0
        pkt[3] = 3 // length: 16 bytes = 4 words - 1
        putInt(pkt, 4, 0) // SSRC 0
        name.toByteArray(Charsets.UTF_8).copyInto(pkt, 8, 0, 4)
        putInt(pkt, 12, data)
        val tvAddr = try {
            InetAddress.getByName(tvIp)
        } catch (e: Exception) {
            rtcpSendErrors++
            lastRtcpSendError = "RTCP $name: bad TV address"
            return
        }
        try {
            s.send(DatagramPacket(pkt, pkt.size, tvAddr, RTCP_PORT))
            when (name) {
                "VDLY" -> vdlySentCount++
                "CVER" -> cverSentCount++
            }
        } catch (e: Exception) {
            rtcpSendErrors++
            lastRtcpSendError = "RTCP $name send failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    // RTCP Receiver Report (RFC 3550), 32 bytes: V=2, RC=1,
    // PT=201, length 7, sender SSRC 0, then one report block:
    // source SSRC (the TV's, from the RTP header), fraction
    // lost, cumulative packets lost (24-bit), extended highest
    // sequence number received, jitter, last-SR timestamp,
    // delay since last SR.
    // v3.14: this now reports the TRUTH instead of RPListening's
    // fixed all-zero bytes (81 C9 00 07 + 28 zeros). The v3.10
    // note that blamed the fuller RR for the ~3.6 s stop was
    // wrong — that stop was the slow loop (fixed in v3.12), not
    // the RR. OS 16 may read an all-zero RR as "this client
    // receives nothing" and end the stream after a grace
    // period, which matches every test (the TV ends the stream
    // after 5-16 s despite the keep-alive flowing). Same
    // 32-byte layout, same header, same destination (TV:5150
    // only), same 5 s interval, same call sites.
    private fun buildReceiverReport(): ByteArray {
        val pkt = ByteArray(32)
        pkt[0] = 0x81.toByte()
        pkt[1] = 201.toByte()
        pkt[2] = 0
        pkt[3] = 7 // length: 32 bytes = 8 words - 1
        putInt(pkt, 4, 0) // sender SSRC 0
        putInt(pkt, 8, tvSsrc) // source SSRC (the TV's)
        // Loss for the current stream, from the per-stream
        // tracking (v3.14): expected = span of the sequence
        // range seen, lost = expected - received (never < 0).
        // We lose ~nothing, so these are 0 in practice — but
        // they are the truth now, not a hardcoded zero.
        val (fractionLost, cumulativeLost) = currentStreamLoss()
        pkt[12] = fractionLost.toByte()
        val lost24 = cumulativeLost and 0xFFFFFF
        pkt[13] = ((lost24 shr 16) and 0xFF).toByte()
        pkt[14] = ((lost24 shr 8) and 0xFF).toByte()
        pkt[15] = (lost24 and 0xFF).toByte()
        // Extended highest sequence number received (RFC 3550:
        // cycle count in the high 16 bits, sequence in the low
        // 16). streamHighestExtended already counts up from the
        // stream's first sequence with 16-bit wrap handling, so
        // its low 32 bits are exactly this value.
        putInt(pkt, 16, streamHighestExtended.toInt())
        // Jitter, last-SR timestamp and delay since last SR: 0,
        // as RPListening sends (we compute no jitter and the TV
        // sends no Sender Reports).
        putInt(pkt, 20, 0)
        putInt(pkt, 24, 0)
        putInt(pkt, 28, 0)
        return pkt
    }

    // Current stream's loss as (fraction lost 0..255,
    // cumulative packets lost). Fraction lost is the share of
    // expected packets missing so far in this stream.
    private fun currentStreamLoss(): Pair<Int, Int> {
        val first = streamFirstSeq ?: return 0 to 0
        val expected = streamHighestExtended - first + 1
        if (expected <= 0) return 0 to 0
        val lost = (expected - streamPackets).coerceAtLeast(0)
        val fraction = ((lost * 256) / expected).coerceIn(0, 255).toInt()
        return fraction to lost.toInt()
    }

    // Receiver Report to the TV's RTCP port only. v3.13: the
    // extra copy to the RTP source port (v3.11) is removed,
    // exactly like RPListening, which sends to 5150 only. See
    // header item 13. v3.15: this 32-byte truthful RR is now
    // the FALLBACK keep-alive (see sendRrIfDue) — once NCLI
    // completes the handshake, the empty 8-byte RR goes instead.
    // v3.11: the send is counted (and failures recorded) — see
    // rtcpStatsText. A null socket or a send exception used to
    // vanish silently.
    private fun sendReceiverReportTo5150() {
        val s = rtcpSendSocket()
        if (s == null) {
            rtcpSendErrors++
            lastRtcpSendError = "RR: no UDP socket"
            return
        }
        val pkt = buildReceiverReport()
        try {
            s.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName(tvIp), RTCP_PORT))
            rrSentCount++
            lastRrSentAt = System.currentTimeMillis()
        } catch (e: Exception) {
            rtcpSendErrors++
            lastRtcpSendError = "RR send failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    // v3.15: the EMPTY Receiver Report (Roam, once NCLI
    // completes the handshake): 8 bytes, V=2, RC=0, PT=201,
    // length 0, sender SSRC 0, no report blocks — exactly
    // 80 C9 00 00 00 00 00 00. Sent every 1 s while the
    // handshake is complete (see sendRrIfDue).
    private fun buildEmptyReceiverReport(): ByteArray {
        val pkt = ByteArray(8)
        pkt[0] = 0x80.toByte() // V=2, RC=0
        pkt[1] = 201.toByte() // PT=201 Receiver Report, length 0
        return pkt
    }

    private fun sendEmptyReceiverReportTo5150() {
        val s = rtcpSendSocket()
        if (s == null) {
            rtcpSendErrors++
            lastRtcpSendError = "empty RR: no UDP socket"
            return
        }
        val pkt = buildEmptyReceiverReport()
        try {
            s.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName(tvIp), RTCP_PORT))
            rrSentCount++
            emptyRrSentCount++
            lastRrSentAt = System.currentTimeMillis()
        } catch (e: Exception) {
            rtcpSendErrors++
            lastRtcpSendError = "empty RR send failed: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    // v3.15: the keep-alive RR, driven by handshake state. Once
    // NCLI completes the handshake (Roam), the empty 8-byte RR
    // goes every 1 s; if the handshake never completes, the
    // v3.14 truthful 32-byte RR goes every 5 s. While the
    // handshake is still waiting (VDLY/CVER steps), no RR —
    // Roam sends none before NCLI.
    private fun sendRrIfDue() {
        if (rtpPackets == 0) return
        val now = System.currentTimeMillis()
        when (handshakeState) {
            HS_COMPLETE -> {
                if (now - lastRrAt > EMPTY_RR_INTERVAL_MS) {
                    sendEmptyReceiverReportTo5150()
                    lastRrAt = now
                }
            }
            HS_FALLBACK -> {
                if (now - lastRrAt > RR_INTERVAL_MS) {
                    sendReceiverReportTo5150()
                    lastRrAt = now
                }
            }
        }
    }

    // --- RTP receive + Opus decode + playback -------------------------------

    // v3.8 decoder-config fallback chain (see file header).
    // Config A (0) is the v3.4–v3.7 setup; B/C/D are the fallbacks
    // the chain tries when a config produces no output in 200
    // packets. If a config fails to start (configure throws), the
    // error is recorded and the chain moves on after the next
    // trial window — the failure status names the config.
    private fun decoderConfigName(config: Int): String = when (config) {
        0 -> "A"
        1 -> "B"
        2 -> "C"
        else -> "D"
    }

    private fun setupDecoder(config: Int = decoderConfigIndex) {
        if (!configsTriedList.contains(config)) configsTriedList.add(config)
        val format = MediaFormat.createAudioFormat("audio/opus", SAMPLE_RATE, 2)
        when (config) {
            0 -> format.setByteBuffer("csd-0", opusHead(0)) // A
            1 -> format.setByteBuffer("csd-0", opusHead(312)) // B
            2 -> {
                // C: csd-0 pre-skip 312 + csd-1 (pre-skip as an
                // 8-byte little-endian long) + csd-2 (empty) —
                // the three-buffer setup some Android Opus
                // decoders expect (ExoPlayer-style).
                format.setByteBuffer("csd-0", opusHead(312))
                val skip = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                skip.putLong(312)
                skip.flip()
                format.setByteBuffer("csd-1", skip)
                format.setByteBuffer("csd-2", ByteBuffer.allocate(0))
            }
            else -> { /* D: no csd buffers at all */ }
        }
        val c = MediaCodec.createDecoderByType("audio/opus")
        c.configure(format, null, null, 0)
        c.start()
        codec = c
        // Assumed 48 kHz stereo until the decoder reports its
        // real output format (see syncTrackToDecoder in
        // drainOutput) — the track is re-created if it differs.
        ensureTrack(SAMPLE_RATE, 2)
    }

    // OpusHead (RFC 7845) for a raw Opus stream: "OpusHead", version
    // 1, 2 channels, pre-skip, 48000 Hz, gain 0, mapping family 0.
    // Pre-skip 0 is the v3.4–v3.7 value; 312 is the standard Opus
    // encoder delay at 48 kHz (configs B/C).
    private fun opusHead(preSkip: Int): ByteBuffer {
        val b = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN)
        b.put("OpusHead".toByteArray(Charsets.UTF_8))
        b.put(1)
        b.put(2)
        b.putShort(preSkip.toShort())
        b.putInt(SAMPLE_RATE)
        b.putShort(0)
        b.put(0)
        b.flip()
        return b
    }

    // v3.9: build the AudioTrack for the sample rate and channel
    // count given — and ONLY rebuild it when either actually
    // changes, so a track is never released while writes are in
    // flight. The decoder's reported output format drives this
    // (see syncTrackToDecoder): a mono stream written into a
    // stereo track (or a wrong-rate track) sounds scrambled.
    // Called only from the session thread, so release and write
    // can never interleave.
    private fun ensureTrack(sampleRate: Int, channels: Int) {
        val rate = if (sampleRate > 0) sampleRate else SAMPLE_RATE
        val ch = if (channels == 1) 1 else 2
        if (track != null && ch == currentChannels && rate == currentRate) return
        // v3.11: count real rebuilds (an existing track released
        // and a new one created mid-stream). The first creation
        // does not count; a rebuild while writes are in flight
        // would garble the audio, so the count is in the status.
        val rebuilding = track != null
        if (rebuilding) trackRebuilds++
        try {
            track?.stop()
        } catch (e: Exception) {
        }
        try {
            track?.release()
        } catch (e: Exception) {
        }
        track = null
        currentChannels = ch
        currentRate = rate
        val channelConfig = if (currentChannels == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val minBuf = AudioTrack.getMinBufferSize(
            rate, channelConfig, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = (minBuf * 4).coerceAtLeast(minBuf)
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(channelConfig)
                    .build()
            )
            .setBufferSizeInBytes(bufSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        // v3.17: if focus was lost before the track existed
        // (a call came in while connecting), stay paused.
        if (focusPaused) {
            try {
                t.pause()
            } catch (e: Exception) {
            }
        }
        track = t
        trackRate = rate
        trackChannels = ch
    }

    // v3.9: read the decoder's actual output format and make the
    // AudioTrack match it (rate + channels). Called on the first
    // output buffer and on every INFO_OUTPUT_FORMAT_CHANGED, so
    // the track is never left playing the wrong format.
    // v3.11: also read KEY_PCM_ENCODING. The track is PCM_16BIT,
    // so if the decoder outputs PCM_FLOAT the float bytes would
    // be played as int16 — harsh static — and the v3.10 stats
    // (peak 62%, 7% zeros) cannot rule that out, because silent
    // float samples are exactly 0.0f. drainOutput converts
    // float (and 8-bit) output to int16 before the track.
    private fun syncTrackToDecoder(c: MediaCodec) {
        try {
            val fmt = c.outputFormat
            val ch = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                2
            }
            val rate = if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                SAMPLE_RATE
            }
            decoderOutputChannels = ch
            decoderOutputRate = rate
            decoderOutputEncoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                0 // not reported — treated as 16-bit
            }
            ensureTrack(rate, ch)
        } catch (e: Exception) {
            lastDecoderError = e.message ?: e.javaClass.simpleName
        }
    }

    private fun receiveLoop() {
        val socket = udp ?: return
        try {
            setupDecoder()
            packetsAtConfigStart = 0 // config C trial starts now
        } catch (e: Exception) {
            fail("this phone can't decode Opus audio")
            return
        }
        var retriedSao = false
        val buf = ByteArray(4096)
        while (running) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (e: SocketTimeoutException) {
                // v3.15: drive the sequential handshake (retries /
                // fallback) from here as well as the packet path.
                checkHandshakeProgress()
                // v3.13: WebSocket heartbeat (see checkWsHeartbeat).
                checkWsHeartbeat()
                // v3.10: Receiver Reports are the keep-alive —
                // send them on a timer even when no RTP arrives.
                // Before, the RR only went out from the packet
                // path, so the moment RTP paused the keep-alive
                // died exactly when it was needed most, and the
                // TV could take the stream as abandoned.
                // v3.15: which RR (and how often) is decided by
                // handshake state — see sendRrIfDue.
                sendRrIfDue()
                // v3.12: drain decoder output and flush queued
                // PCM even when no RTP arrives — the non-blocking
                // drain costs nothing when the decoder has
                // nothing ready, and the track must not starve
                // while the loop waits for packets.
                drainOutput(0)
                // v3.9: a dead control connection or a stalled
                // stream must be reported now, not after 60 s of
                // a stale "Private listening on" status.
                if (!checkWsHealth()) return
                val now = System.currentTimeMillis()
                if (!gotAudio) {
                    if (!retriedSao && now - waitStartMs > 10_000) {
                        retriedSao = true
                        sendSetAudioOutputRaw()
                    }
                    if (now - waitStartMs > NO_AUDIO_TIMEOUT_MS) {
                        fail(noAudioFailure())
                        return
                    }
                }
                if (checkPlaybackStall()) return
                continue
            } catch (e: Exception) {
                if (running) fail("audio connection broke (${e.message ?: "socket error"})")
                return
            }
            udpPackets6970++
            var len = packet.length
            if (len < 12) continue
            val b0 = buf[0].toInt() and 0xFF
            val b1 = buf[1].toInt() and 0xFF
            if ((b0 shr 6) != 2) continue
            val pt = b1 and 0x7F
            if (pt != PAYLOAD_TYPE_OPUS) {
                // Not RTP audio (sender reports, or NCLI/XDLY if
                // the TV sends any). Not decoded.
                continue
            }
            // v3.7: strip RTP padding (P bit) — trailing padding
            // bytes are not part of the Opus frame and would make
            // the decoder reject the whole packet.
            if ((b0 and 0x20) != 0 && len > 12) {
                val pad = buf[len - 1].toInt() and 0xFF
                if (pad in 1 until len) len -= pad
            }
            // v3.14: capture the gap since the previous packet
            // before updating lastRtpAt — a new stream is a big
            // backward sequence jump after a silence gap (see
            // the sequence block below).
            val prevRtpAtMs = lastRtpAt
            lastRtpAt = System.currentTimeMillis()
            rtpPackets++
            // v3.13: the stall auto-recovery resumed the stream
            // if this packet arrived after a re-send of
            // set-audio-output — say so on the status, so the
            // "asking the TV to resume…" message does not stay
            // up while audio is playing again.
            // v3.14: count each resume (up to 10 retries now).
            if (saoRetryCount > 0 && !rtpResumedAfterRetry) {
                rtpResumedAfterRetry = true
                resumeCount++
                lastLiveStatusAt = System.currentTimeMillis()
                onStatus(playingStatusText())
            }
            val csrcCount = b0 and 0x0F
            var headerLen = 12 + 4 * csrcCount
            if ((b0 and 0x10) != 0 && len >= headerLen + 4) {
                val extWords = ((buf[headerLen + 2].toInt() and 0xFF) shl 8) or
                    (buf[headerLen + 3].toInt() and 0xFF)
                headerLen += 4 + 4 * extWords
            }
            if (headerLen >= len) continue
            // v3.10: record the first packet's RTP header bytes
            // and computed header length — the failure status
            // reports them, so the payload slice (payload starts
            // at headerLen) can be checked byte-for-byte.
            if (rtpPackets == 1) {
                firstHeaderLen = headerLen
                val hn = minOf(12, len)
                firstRtpHeaderHex = buf.copyOfRange(0, hn).joinToString(" ") {
                    "%02X".format(it.toInt() and 0xFF)
                }
            }
            lastSeq = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
            // v3.12: RTP sequence tracking (16-bit, wraps) — the
            // loss diagnostic. delta 1..32767 advances the
            // high-water mark; 0 is a duplicate; > 32767 is a
            // late/out-of-order packet and does not advance it.
            // v3.14: per-stream sequence tracking (see
            // startNewStream/archiveStream). A new stream is a
            // big backward sequence jump after a silence gap:
            // the TV only restarts the sequence (back to ~0)
            // when it starts a new stream, while a mid-stream
            // backward jump would be a packet delayed > 327 s,
            // which cannot happen at 100 packets/s. A plain
            // forward delta advances the high-water mark; 0 is
            // a duplicate; a backward jump without a gap is a
            // late/out-of-order packet and does not advance it.
            val seq = lastSeq
            if (streamFirstSeq == null) {
                startNewStream(seq)
                firstRtpAtMs = lastRtpAt
            } else {
                val delta = (seq - streamLastSeqRaw) and 0xFFFF
                val gapMs = lastRtpAt - prevRtpAtMs
                if (delta > 32767 && gapMs > 500) {
                    archiveStream()
                    startNewStream(seq)
                } else if (delta in 1..32767) {
                    streamHighestExtended += delta
                    streamLastSeqRaw = seq
                }
            }
            // Counted here, after the stream bookkeeping above:
            // startNewStream resets the count to 0 (and
            // archiveStream reads the old stream's count), so
            // incrementing earlier would lose the first packet
            // of each stream / charge the new packet to the old
            // stream.
            streamPackets++
            val ts = ((buf[4].toInt() and 0xFF).toLong() shl 24) or
                ((buf[5].toInt() and 0xFF).toLong() shl 16) or
                ((buf[6].toInt() and 0xFF).toLong() shl 8) or
                (buf[7].toInt() and 0xFF).toLong()
            // v3.9: anchor for relative presentation timestamps.
            if (firstRtpTs == null) firstRtpTs = ts
            tvSsrc = ((buf[8].toInt() and 0xFF) shl 24) or
                ((buf[9].toInt() and 0xFF) shl 16) or
                ((buf[10].toInt() and 0xFF) shl 8) or
                (buf[11].toInt() and 0xFF)
            // v3.15: the handshake is driven by startHandshake
            // + checkHandshakeProgress + the 6971 listener — the
            // first RTP packet needs no handshake action here.
            val payload = buf.copyOfRange(headerLen, len)
            // v3.8: record the first payload's bytes / TOC /
            // length stats (and length stats for every packet) —
            // the failure status reports them.
            inspectPayload(payload)
            // v3.15: the keep-alive RR is state-driven now (see
            // sendRrIfDue) — empty 1 s once the handshake
            // completes, truthful 5 s in fallback.
            sendRrIfDue()
            // v3.9: check the control connection while RTP is
            // flowing too — the socket-timeout branch never runs
            // when packets keep arriving. (Decoupled from the RR
            // timer in v3.15: the empty RR ticks every 1 s, so
            // the old RR-interval gate would have starved this
            // check.)
            if (System.currentTimeMillis() - lastWsCheckAt > RR_INTERVAL_MS) {
                lastWsCheckAt = System.currentTimeMillis()
                if (!checkWsHealth()) return
            }
            if (decodeAndPlay(payload, ts) && !gotAudio) {
                gotAudio = true
                lastLiveStatusAt = System.currentTimeMillis()
                onStatus(playingStatusText())
            }
            // v3.8: the current decoder config has had its trial
            // window and produced nothing — move to the next
            // config in the chain (C -> A -> B -> D in v3.9). If
            // all four have been tried, the 60 s watchdog fires
            // with the full stage counts.
            if (!gotAudio && outputBuffers == 0L &&
                rtpPackets - packetsAtConfigStart >= DECODER_CONFIG_TRIAL_PACKETS
            ) {
                advanceDecoderConfig()
            }
            // v3.15: drive the sequential handshake (retries /
            // fallback) from the packet path too.
            checkHandshakeProgress()
            // v3.13: WebSocket heartbeat (see checkWsHeartbeat).
            checkWsHeartbeat()
            // v3.15: refresh the live "on" status every 5 s
            // while audio is flowing, so a mid-run screenshot
            // carries the running totals.
            if (gotAudio && System.currentTimeMillis() - lastLiveStatusAt > 5000) {
                lastLiveStatusAt = System.currentTimeMillis()
                onStatus(playingStatusText())
            }
            // v3.9: RTP can keep flowing while the decode/playback
            // path has wedged — check the stall here too, since
            // the socket-timeout branch never runs then.
            if (checkPlaybackStall()) return
        }
    }

    // v3.7: split one RTP payload into individual Opus packets
    // (RFC 7587 §4.2). MediaCodec expects exactly one Opus packet
    // per input buffer; Roku may pack two 10 ms frames into one
    // 20 ms RTP packet, and feeding both frames as one buffer is
    // malformed input the decoder silently rejects — which is the
    // prime suspect for v3.6's "1068 packets in, zero sound out".
    // Each returned frame is a complete Opus packet (TOC byte +
    // frame data). Anything we cannot parse safely falls back to
    // the whole payload as a single frame (the old behaviour).
    // v3.9: read one Opus frame length at pos (RFC 6716 §3.2.1,
    // as used by RFC 7587 §4.2): 0..251 is the length itself in
    // one byte; 252..255 means two bytes, length =
    // (b0 - 252) * 256 + b1 + 252 (max 1275). Returns
    // (length, bytesConsumed), or null if unparseable.
    private fun readOpusFrameLength(payload: ByteArray, pos: Int): Pair<Int, Int>? {
        if (pos >= payload.size) return null
        val b0 = payload[pos].toInt() and 0xFF
        if (b0 < 252) return b0 to 1
        if (pos + 1 >= payload.size) return null
        val b1 = payload[pos + 1].toInt() and 0xFF
        return ((b0 - 252) * 256 + b1 + 252) to 2
    }

    private fun splitOpusFrames(payload: ByteArray): List<ByteArray> {
        if (payload.size < 2) return listOf(payload)
        val toc = payload[0]
        return when (toc.toInt() and 0x03) {
            // v3.10: code 0 (single frame — the only code this TV
            // sends) passes the payload through BYTE-IDENTICAL:
            // the same ByteArray object, no byte added, dropped
            // or re-prefixed. Verified by inspection of this
            // path: the v3.7 splitting cannot be the corruption
            // source for this stream.
            0 -> listOf(payload)
            1 -> {
                // Two frames, equal size.
                val rest = payload.size - 1
                if (rest <= 0 || rest % 2 != 0) return listOf(payload)
                val half = rest / 2
                listOf(
                    byteArrayOf(toc) + payload.copyOfRange(1, 1 + half),
                    byteArrayOf(toc) + payload.copyOfRange(1 + half, payload.size)
                )
            }
            2 -> {
                // Two frames, different sizes: byte 1 starts the
                // length of frame 1 (1 or 2 bytes, see
                // readOpusFrameLength); frame 2 is the rest.
                val (n1, used) = readOpusFrameLength(payload, 1) ?: return listOf(payload)
                if (n1 <= 0) return listOf(payload)
                val start1 = 1 + used
                val end1 = start1 + n1
                if (end1 >= payload.size) return listOf(payload)
                listOf(
                    byteArrayOf(toc) + payload.copyOfRange(start1, end1),
                    byteArrayOf(toc) + payload.copyOfRange(end1, payload.size)
                )
            }
            else -> {
                // v3.9: code 3 (arbitrary frame count) is now
                // parsed instead of fed whole — feeding the
                // count/size bytes as frame data is malformed
                // Opus input. Layout: TOC, count (1..48), then
                // for each frame except the last a length field
                // (see readOpusFrameLength), then the frames.
                val count = payload[1].toInt() and 0xFF
                if (count < 1 || count > 48) return listOf(payload)
                var pos = 2
                val frames = mutableListOf<ByteArray>()
                for (i in 0 until count - 1) {
                    val (len, used) = readOpusFrameLength(payload, pos) ?: return listOf(payload)
                    if (len <= 0) return listOf(payload)
                    pos += used
                    if (pos + len > payload.size) return listOf(payload)
                    frames.add(byteArrayOf(toc) + payload.copyOfRange(pos, pos + len))
                    pos += len
                }
                if (pos >= payload.size) return listOf(payload)
                frames.add(byteArrayOf(toc) + payload.copyOfRange(pos, payload.size))
                frames
            }
        }
    }

    // Frame duration in microseconds from the Opus TOC config
    // byte (RFC 6716 §3.1): configs 0-11 -> 10/20/40/60 ms,
    // 12-15 -> 10/20 ms, 16-31 (CELT) -> 2.5/5/10/20 ms.
    private fun opusFrameDurationUs(toc: Int): Long {
        val config = (toc shr 3) and 0x1F
        val ms: Double = when {
            config < 12 -> doubleArrayOf(10.0, 20.0, 40.0, 60.0)[config % 4]
            config < 16 -> doubleArrayOf(10.0, 20.0)[config % 2]
            else -> doubleArrayOf(2.5, 5.0, 10.0, 20.0)[config % 4]
        }
        return (ms * 1000.0).toLong()
    }

    // v3.8: the current decoder config has had
    // DECODER_CONFIG_TRIAL_PACKETS packets and produced nothing
    // — move to the next config in the chain. v3.9: the chain
    // order is CONFIG_ORDER (C -> A -> B -> D), since C is the
    // config proven to decode on this TV. Returns true if a new
    // config was started, false when all four have been tried
    // (the 60 s watchdog then fires with the full stage counts).
    // A config that fails to start is recorded and skipped the
    // same way.
    private fun advanceDecoderConfig(): Boolean {
        if (configOrderPos >= CONFIG_ORDER.size - 1) return false
        configOrderPos++
        decoderConfigIndex = CONFIG_ORDER[configOrderPos]
        decoderRestarts++
        try {
            codec?.stop()
        } catch (e: Exception) {
        }
        try {
            codec?.release()
        } catch (e: Exception) {
        }
        codec = null
        packetsAtConfigStart = rtpPackets.toLong()
        return try {
            setupDecoder(decoderConfigIndex)
            lastDecoderError = ""
            true
        } catch (e: Exception) {
            lastDecoderError = "decoder config ${decoderConfigName(decoderConfigIndex)} failed to start: ${e.message ?: e.javaClass.simpleName}"
            false
        }
    }

    // Feed one RTP payload's Opus frame(s) to the decoder and
    // drain whatever PCM comes out. Returns true only when PCM
    // bytes were actually written to the AudioTrack — that is the
    // honest "audible sound" signal the watchdog uses. v3.6's
    // version returned true whenever the decoder produced an
    // output buffer, and swallowed every queue/dequeue exception,
    // so a dead decoder looked exactly like "no audio arrived".
    private fun decodeAndPlay(payload: ByteArray, rtpTs: Long): Boolean {
        val c = codec ?: return false
        val frames = splitOpusFrames(payload)
        // v3.9: presentation timestamps relative to the first RTP
        // packet. The raw RTP timestamp starts at a random 32-bit
        // value (up to ~10^13 us), which can confuse the decoder's
        // start-up / pre-skip handling; relative timestamps start
        // at 0 and advance by the frame duration. The 32-bit wrap
        // is handled with an unsigned difference.
        val first = firstRtpTs ?: rtpTs
        val relTs = (rtpTs - first) and 0xFFFFFFFFL
        val basePtsUs = relTs * 1_000_000L / SAMPLE_RATE
        val frameUs = if (payload.isNotEmpty()) {
            opusFrameDurationUs(payload[0].toInt() and 0xFF)
        } else {
            20_000L
        }
        // v3.12: retry frames stalled by a full codec input
        // queue before the new payload's frames — order
        // preserved, and a frame is only dropped when the
        // bounded queue (8 frames ≈ 80 ms) overflows.
        while (pendingFrames.isNotEmpty()) {
            val (f, p) = pendingFrames.first()
            if (!queueFrame(c, f, p)) break
            pendingFrames.removeFirst()
        }
        var ptsUs = basePtsUs
        for (frame in frames) {
            if (!queueFrame(c, frame, ptsUs)) {
                pendingFrames.addLast(frame to ptsUs)
                if (pendingFrames.size > MAX_PENDING_FRAMES) {
                    pendingFrames.removeFirst()
                    framesDroppedPending++
                }
            }
            ptsUs += frameUs
        }
        // v3.12: non-blocking drain — the decoder's output is
        // picked up on the next packet's pass (≤10 ms later),
        // so the receive loop never waits on the decoder. (The
        // old 10 ms timeout fired on EVERY packet: after
        // processing any ready output, dequeueOutputBuffer
        // waited out the full 10 ms before returning — so each
        // iteration cost ≥10 ms against a 10 ms budget, and the
        // loop could only sustain ~30-45 packets/s of the
        // 100/s the TV sends.)
        return drainOutput(0) > 0
    }

    // v3.12: queue one Opus frame into the decoder WITHOUT
    // blocking. Returns false when no input buffer is free
    // right now (the caller retries the frame on the next
    // pass); oversize frames are dropped and counted, never
    // retried. A codec error is recorded (never swallowed)
    // and counts as consumed, so a dead codec does not spin
    // retrying the same frame forever.
    private fun queueFrame(c: MediaCodec, frame: ByteArray, ptsUs: Long): Boolean {
        return try {
            val inIndex = c.dequeueInputBuffer(0)
            if (inIndex < 0) {
                inputStarved++
                false
            } else {
                val inBuf = c.getInputBuffer(inIndex)
                if (inBuf == null) {
                    inputStarved++
                    false
                } else {
                    inBuf.clear()
                    if (frame.size > inBuf.remaining()) {
                        framesDroppedOversize++
                        true
                    } else {
                        inBuf.put(frame)
                        c.queueInputBuffer(inIndex, 0, frame.size, ptsUs, 0)
                        packetsFedToDecoder++
                        true
                    }
                }
            }
        } catch (e: Exception) {
            lastDecoderError = e.message ?: e.javaClass.simpleName
            true
        }
    }

    // Drain decoded PCM to the AudioTrack. Returns the number of
    // PCM bytes actually written (write() > 0). Any decoder or
    // AudioTrack error is recorded, never swallowed, for the
    // diagnostic status.
    private fun drainOutput(timeoutUs: Long): Int {
        val c = codec ?: return 0
        // v3.12: flush PCM queued by earlier non-blocking
        // writes first — and count it: bytes that reached the
        // track are audible sound, even when they were queued.
        var bytesWritten = flushPendingPcm()
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIndex = try {
                c.dequeueOutputBuffer(info, timeoutUs)
            } catch (e: Exception) {
                lastDecoderError = e.message ?: e.javaClass.simpleName
                return bytesWritten
            }
            when {
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    // v3.9: sync the track to the decoder's real
                    // output format (rate + channels), not just
                    // the channel count.
                    syncTrackToDecoder(c)
                }
                outIndex >= 0 -> {
                    val outBuf = c.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0) {
                        // v3.9: on the first output buffer, sync
                        // the track to the decoder's actual output
                        // format — no format-change event is
                        // guaranteed to fire first.
                        if (outputBuffers == 0L) syncTrackToDecoder(c)
                        outputBuffers++
                        // v3.14: count the decoded PCM bytes
                        // separately from the bytes that reach
                        // the track (see pcmBytesDecoded) — the
                        // v3.13 gap (1552 frames decoded, 556
                        // frames' worth written, 0 dropped) is
                        // only diagnosable if both totals exist.
                        pcmBytesDecoded += info.size.toLong()
                        val raw = ByteArray(info.size)
                        // v3.9: honour BufferInfo.offset — the
                        // valid PCM starts at offset, not at
                        // position 0. Reading from 0 of a buffer
                        // whose data starts later shifts every
                        // frame by stale bytes: scrambled audio.
                        // (No-op when offset is 0, as usual.)
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        outBuf.get(raw)
                        // v3.11: the AudioTrack is PCM_16BIT, so
                        // the decoder's output must be int16.
                        // If this decoder outputs PCM_FLOAT (or
                        // PCM_8BIT), convert it here — float
                        // bytes played as int16 sound exactly
                        // like harsh static, and the v3.10 stats
                        // could not rule that out. The encoding
                        // is read from the output format in
                        // syncTrackToDecoder and reported in the
                        // status. Byte order is little-endian
                        // throughout (verified): the decoder
                        // outputs native order, the stats read
                        // little-endian, the track is PCM_16BIT
                        // little-endian — no byte swap anywhere.
                        val bytes: ByteArray = when (decoderOutputEncoding) {
                            AudioFormat.ENCODING_PCM_FLOAT -> {
                                val n = raw.size / 4
                                val out = ByteArray(n * 2)
                                val fb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                                var j = 0
                                while (j < n) {
                                    val f = fb.getFloat(j * 4).coerceIn(-1f, 1f)
                                    val v = (f * 32767f).toInt()
                                    out[j * 2] = (v and 0xFF).toByte()
                                    out[j * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                                    j++
                                }
                                out
                            }
                            AudioFormat.ENCODING_PCM_8BIT -> {
                                val out = ByteArray(raw.size * 2)
                                var j = 0
                                while (j < raw.size) {
                                    val v = ((raw[j].toInt() and 0xFF) - 128) shl 8
                                    out[j * 2] = (v and 0xFF).toByte()
                                    out[j * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                                    j++
                                }
                                out
                            }
                            else -> raw
                        }
                        // v3.10: PCM sanity — peak level and
                        // exact-zero fraction over the whole
                        // session. Clean speech/music: high peak,
                        // few exact zeros. Pure noise: high peak,
                        // almost no zeros. Silence: peak ~0.
                        // v3.11: also the mean sample-to-sample
                        // step (see pcmStatsText) — smooth audio
                        // changes slowly, noise jumps wildly.
                        // Reported in the failure status, so the
                        // next test says whether the decoder
                        // outputs noise, silence or real audio.
                        var i = 0
                        while (i + 1 < bytes.size) {
                            val s = (bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)
                            val mag = if (s == -32768) 32768 else if (s < 0) -s else s
                            if (mag > pcmPeak) pcmPeak = mag
                            pcmSamples++
                            if (s == 0) pcmZeroSamples++
                            if (pcmPrevValid) {
                                val step = kotlin.math.abs(s - pcmPrevSample)
                                pcmStepSum += step
                                pcmStepCount++
                                if (step > pcmMaxStep) pcmMaxStep = step
                            }
                            pcmPrevSample = s
                            pcmPrevValid = true
                            i += 2
                        }
                        // v3.12: non-blocking write — the receive
                        // loop must never stall on playback (see
                        // writePcmNonBlocking). A remainder waits
                        // in a bounded FIFO and is retried on the
                        // next pass, so reception never waits on
                        // the track.
                        val totalWritten = writePcmNonBlocking(bytes)
                        if (totalWritten > 0) {
                            pcmBytesWritten += totalWritten
                            bytesWritten += totalWritten
                            lastPcmAt = System.currentTimeMillis()
                        }
                        // (An empty frame writes nothing and is
                        // not an error; a failed write is already
                        // recorded above.)
                    }
                    try {
                        c.releaseOutputBuffer(outIndex, false)
                    } catch (e: Exception) {
                        lastDecoderError = e.message ?: e.javaClass.simpleName
                    }
                }
                else -> return bytesWritten
            }
        }
    }

    // v3.12: write PCM to the AudioTrack WITHOUT blocking the
    // receive loop. AudioTrack.write in blocking mode stalls
    // the loop whenever the track buffer is full — and a
    // stalled loop stops receiving RTP, which is exactly the
    // "missing pieces" the user hears. Non-blocking writes
    // return what fits; the remainder waits in a small FIFO
    // (bounded at ~1 s of audio; oldest bytes are dropped and
    // counted when it overflows) and is retried on the next
    // pass, so reception never waits on playback.
    private fun writePcmNonBlocking(bytes: ByteArray): Int {
        if (dropStaleOnResume) {
            dropStaleOnResume = false
            // v3.20: after an audio-focus pause, the queue holds up
            // to ~1 s of stale PCM and the track buffer holds more —
            // playing it would leave audio ~1 s behind the picture
            // indefinitely (inflow matches outflow, so the backlog
            // never drains). Drop it all and restart live. The
            // track is still paused here, so flush() is safe.
            pcmQueue.clear()
            pcmQueuedBytes = 0
            try {
                track?.flush()
            } catch (e: Exception) {
            }
            try {
                track?.play()
            } catch (e: Exception) {
            }
            lastPcmAt = System.currentTimeMillis()
        }
        var total = flushPendingPcm()
        if (pcmQueue.isNotEmpty()) {
            // Track still busy — the new frame waits its turn
            // behind the queued audio (order preserved).
            pcmQueue.addLast(bytes to 0)
            pcmQueuedBytes += bytes.size
        } else {
            val w = writeToTrack(bytes, 0, bytes.size)
            if (w > 0) total += w
            if (w < bytes.size) {
                val rem = bytes.copyOfRange(maxOf(w, 0), bytes.size)
                if (rem.isNotEmpty()) {
                    pcmQueue.addLast(rem to 0)
                    pcmQueuedBytes += rem.size
                }
            }
        }
        // Bound the queue at ~1 s of audio; drop the oldest.
        while (pcmQueuedBytes > MAX_QUEUED_PCM_BYTES && pcmQueue.isNotEmpty()) {
            val (chunk, off) = pcmQueue.removeFirst()
            val drop = chunk.size - off
            pcmQueuedBytes -= drop
            pcmBytesDropped += drop
        }
        return total
    }

    // Flush PCM queued by earlier non-blocking writes, oldest
    // first. Returns the bytes that actually reached the track.
    // A 0 return means the track buffer is full right now (not
    // an error); a negative return is a track error, recorded
    // in writeToTrack.
    private fun flushPendingPcm(): Int {
        var total = 0
        while (pcmQueue.isNotEmpty()) {
            val (chunk, off) = pcmQueue.first()
            val w = writeToTrack(chunk, off, chunk.size - off)
            if (w <= 0) break
            total += w
            pcmQueuedBytes -= w
            if (off + w >= chunk.size) {
                pcmQueue.removeFirst()
            } else {
                pcmQueue.removeFirst()
                pcmQueue.addFirst(chunk to (off + w))
                break
            }
        }
        return total
    }

    // One non-blocking AudioTrack write. Returns bytes written
    // (0 = track buffer full right now, not an error), or -1 on
    // a track error (recorded once here, never swallowed).
    private fun writeToTrack(buf: ByteArray, off: Int, len: Int): Int {
        val t = track ?: return -1
        val w = try {
            t.write(buf, off, len, AudioTrack.WRITE_NON_BLOCKING)
        } catch (e: Exception) {
            writeErrors++
            lastWriteError = e.message ?: e.javaClass.simpleName
            return -1
        }
        if (w < 0) {
            writeErrors++
            lastWriteError = "AudioTrack.write returned $w"
        }
        return w
    }

    private fun cleanup() {
        // v3.17: give audio focus back on every exit path.
        abandonAudioFocus()
        try {
            ws?.close()
        } catch (e: Exception) {
        }
        ws = null
        try {
            udp?.close()
        } catch (e: Exception) {
        }
        udp = null
        try {
            udpRtcp?.close()
        } catch (e: Exception) {
        }
        udpRtcp = null
        rtcpSendPort = 0
        try {
            codec?.stop()
        } catch (e: Exception) {
        }
        try {
            codec?.release()
        } catch (e: Exception) {
        }
        codec = null
        try {
            track?.stop()
        } catch (e: Exception) {
        }
        try {
            track?.release()
        } catch (e: Exception) {
        }
        track = null
    }

    private fun jsonString(msg: String, key: String): String? {
        val k = "\"$key\""
        val i = msg.indexOf(k)
        if (i < 0) return null
        val colon = msg.indexOf(':', i + k.length)
        if (colon < 0) return null
        val q1 = msg.indexOf('"', colon + 1)
        if (q1 < 0) return null
        val q2 = msg.indexOf('"', q1 + 1)
        if (q2 < 0) return null
        return msg.substring(q1 + 1, q2)
    }

    // Like jsonString, but also returns a bare JSON number/bool
    // (unquoted) when the value is not a string — e.g. "status"
    // may arrive as "200" or as 200.
    private fun jsonValue(msg: String, key: String): String? {
        val k = "\"$key\""
        val i = msg.indexOf(k)
        if (i < 0) return null
        val colon = msg.indexOf(':', i + k.length)
        if (colon < 0) return null
        var j = colon + 1
        while (j < msg.length && msg[j].isWhitespace()) j++
        if (j >= msg.length) return null
        if (msg[j] == '"') {
            val q2 = msg.indexOf('"', j + 1)
            if (q2 < 0) return null
            return msg.substring(j + 1, q2)
        }
        var end = j
        while (end < msg.length && msg[end] != ',' && msg[end] != '}') end++
        return msg.substring(j, end).trim()
    }
}
