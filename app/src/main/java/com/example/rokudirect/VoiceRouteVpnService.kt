package com.example.rokudirect

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.PortUnreachableException
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * v3.41 TEST: VPN route for Roku TV voice search (TCP proxy
 * proven in v3.39; UDP relay added in v3.40).
 *
 * v3.37 failed on Louis's hotspot (2026-12-21): probe socket was
 * captured by the TUN (source 10.99.0.2) but connect timed out.
 * Likely causes fixed here:
 *  1. SYN retransmits each spawned a fresh upstream connect with
 *     a different ISN, racing/overwriting each other. Now the
 *     connection is registered on the FIRST SYN, SYN-ACK is sent
 *     immediately with one fixed ISN, retransmits just resend it,
 *     and early payload is buffered until upstream connects.
 *  2. protect() alone binds the upstream socket to the VPN's
 *     underlying network (cellular/Wi-Fi), which cannot reach a
 *     hotspot client TV. Now we first try binding the upstream
 *     socket to the network whose subnet contains tv_ip (the
 *     tether/hotspot interface), falling back to protect() only.
 *  3. Diagnostics counters (packets/SYN/upstream/writes/errors)
 *     are exposed via diag() and shown in the probe result.
 */
class VoiceRouteVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.rokudirect.VOICE_ROUTE_START"
        const val ACTION_STOP = "com.example.rokudirect.VOICE_ROUTE_STOP"
        const val ACTION_RESET_UDP = "com.example.rokudirect.VOICE_ROUTE_RESET_UDP"
        @Volatile var udpUpstreamPort = 0
        @Volatile var diagUdpNote: String = ""
            private set
        internal fun udpNote(s: String) { diagUdpNote = (diagUdpNote + " | " + s).takeLast(600) }
        const val EXTRA_TV_IP = "tv_ip"
        const val VOICE_IP = "172.29.243.225"
        @Volatile var running = false
            private set
        @Volatile var lastError: String? = null
            private set

        // Diagnostics, reset on each start.
        val diagPackets = AtomicInteger(0)
        val diagSyn = AtomicInteger(0)
        val diagSynAckSent = AtomicInteger(0)
        val diagUpstreamTries = AtomicInteger(0)
        val diagUpstreamOk = AtomicInteger(0)
        val diagTunWrites = AtomicInteger(0)
        val diagPayloadBytes = AtomicInteger(0)
        @Volatile var diagNote: String = ""
            private set
        @Volatile var diagFirst: String = ""
            private set
        @Volatile var ready = false
            private set
        val diagZeroReads = AtomicInteger(0)
        val diagUdpOut = AtomicInteger(0)
        val diagUdpIn = AtomicInteger(0)

        fun diag(): String =
            "diag: packets=${diagPackets.get()} syn=${diagSyn.get()} " +
                "synAck=${diagSynAckSent.get()} " +
                "upstream=${diagUpstreamOk.get()}/${diagUpstreamTries.get()} " +
                "tunWrites=${diagTunWrites.get()} " +
                "payload=${diagPayloadBytes.get()}B" +
                " zeroReads=${diagZeroReads.get()}" +
                " udp=${diagUdpOut.get()}/${diagUdpIn.get()}" +
                (if (diagFirst.isNotEmpty()) " first=[$diagFirst]" else "") +
                (if (diagNote.isNotEmpty()) " note=$diagNote" else "") + (if (diagUdpNote.isNotEmpty()) " udpNote=[$diagUdpNote]" else "")

        internal fun resetDiag() {
            diagPackets.set(0); diagSyn.set(0); diagSynAckSent.set(0)
            diagUpstreamTries.set(0); diagUpstreamOk.set(0)
            diagTunWrites.set(0); diagPayloadBytes.set(0); diagNote = ""; diagFirst = ""; diagZeroReads.set(0)
            diagUdpOut.set(0); diagUdpIn.set(0); diagUdpNote = ""; ready = false
        }
        @Synchronized
        internal fun note(s: String) {
            diagNote = if (diagNote.isEmpty()) s else "$diagNote | $s"
        }
    }

    private var tun: ParcelFileDescriptor? = null
    private var tunOut: FileOutputStream? = null
    private val writeLock = Any()
    @Volatile private var active = false
    private var tvIp: String = ""
    private val pool = Executors.newCachedThreadPool()
    private val conns = mutableMapOf<Int, Conn>()
    // v3.40: UDP relay sockets keyed by client source port, in
    // case the voice protocol (or anything else on the voice
    // address) speaks UDP. Each relays to tvIp:<dst port> and
    // synthesizes replies from VOICE_IP.
    private val udpConns = mutableMapOf<Int, DatagramSocket>()

    private inner class Conn(
        val clientPort: Int,
        val serverPort: Int,
        val clientIp: ByteArray,
        var clientSeq: Long,
        val isn: Long,
        var serverSeq: Long,
        var upstream: Socket
    ) {
        @Volatile var upstreamReady = false
        @Volatile var finSent = false
        @Volatile var finPending = false
        val pending = ByteArrayOutputStream()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopVpn(); stopSelf(); return START_NOT_STICKY }
            ACTION_RESET_UDP -> {
                synchronized(udpConns) {
                    udpConns.values.forEach { try { it.close() } catch (_: Exception) {} }
                    udpConns.clear()
                }
                udpNote("udp reset, upstreamPort=$udpUpstreamPort")
                return START_NOT_STICKY
            }
            else -> {
                tvIp = intent?.getStringExtra(EXTRA_TV_IP).orEmpty()
                if (!active) startVpn()
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() { stopVpn(); super.onRevoke() }
    override fun onDestroy() { stopVpn(); super.onDestroy() }

    private fun startVpn() {
        try {
            resetDiag()
            val builder = Builder()
                .setSession("Direct Remote voice route test")
                .setMtu(1500)
                .addAddress("10.99.0.2", 32)
                .addRoute(VOICE_IP, 32)
                .addAllowedApplication(packageName)
                .setBlocking(true)
            tun = builder.establish()
                ?: throw IllegalStateException("VPN permission not granted")
            tunOut = FileOutputStream(tun!!.fileDescriptor)
            active = true; running = true; lastError = null
            note("tun up, tv=$tvIp")
            pool.execute { readLoop() }
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            note("start failed: $lastError")
            running = false
        }
    }

    private fun stopVpn() {
        active = false; running = false; ready = false
        synchronized(conns) {
            conns.values.forEach { try { it.upstream.close() } catch (_: Exception) {} }
            conns.clear()
        }
        synchronized(udpConns) {
            udpConns.values.forEach { try { it.close() } catch (_: Exception) {} }
            udpConns.clear()
        }
        try { tun?.close() } catch (_: Exception) {}
        tun = null; tunOut = null
    }

    private fun readLoop() {
        val input = FileInputStream(tun!!.fileDescriptor)
        val buf = ByteArray(65535)
        ready = true
        note("tun read loop ready")
        while (active) {
            val n = try { input.read(buf) } catch (e: Exception) {
                if (active) note("tun read error: ${e.javaClass.simpleName} ${e.message}")
                -1
            }
            if (n == 0) {
                // Non-blocking TUN returns 0 when no packet is
                // waiting (v3.38 bug: loop broke here after 1
                // packet). setBlocking(true) should prevent it;
                // if it still happens, wait briefly and continue.
                diagZeroReads.incrementAndGet()
                try { Thread.sleep(20) } catch (_: Exception) {}
                continue
            }
            if (n < 0) {
                if (active) note("tun read EOF n=$n")
                break
            }
            if (diagPackets.incrementAndGet() == 1) {
                diagFirst = summarize(buf, n)
            }
            try { handlePacket(buf.copyOf(n)) } catch (e: Exception) {
                note("packet error: ${e.javaClass.simpleName} ${e.message}")
            }
        }
        ready = false
    }

    /** Header summary of a packet, for diag (first packet only). */
    private fun summarize(p: ByteArray, n: Int): String {
        val hex = (0 until minOf(n, 20)).joinToString(" ") {
            "%02x".format(p[it].toInt() and 0xFF)
        }
        if (n < 20) return "len=$n hex=$hex"
        val ver = p[0].toInt() shr 4
        if (ver != 4) return "len=$n ver=$ver hex=$hex"
        fun ip(o: Int) = (0..3).joinToString(".") {
            (p[o + it].toInt() and 0xFF).toString()
        }
        val ihl = (p[0].toInt() and 0x0F) * 4
        var extra = ""
        if (p[9].toInt() == 6 && n >= ihl + 14) {
            extra = " sport=${u16(p, ihl)} dport=${u16(p, ihl + 2)}" +
                " flags=0x${"%02x".format(p[ihl + 13].toInt() and 0xFF)}"
        }
        return "len=$n ver=4 ihl=$ihl proto=${p[9].toInt() and 0xFF} " +
            "src=${ip(12)} dst=${ip(16)} totalLen=${u16(p, 2)}$extra hex=$hex"
    }

    // ---- IPv4/TCP parsing -------------------------------------------

    private fun handlePacket(p: ByteArray) {
        if (p.size < 28) { note("short packet ${p.size}"); return }
        if ((p[0].toInt() shr 4) != 4) { note("not ipv4"); return }
        val ihl = (p[0].toInt() and 0x0F) * 4
        if (p[9].toInt() == 17) { handleUdp(p, ihl); return }
        if (p.size < 40) { note("short tcp packet ${p.size}"); return }
        if (p[9].toInt() != 6) { note("not tcp proto=${p[9]}"); return }
        val srcIp = p.copyOfRange(12, 16)
        val dstIp = p.copyOfRange(16, 20)
        if (!dstIp.contentEquals(ipBytes(VOICE_IP))) {
            note("wrong dst ${dstIp.joinToString(".") { (it.toInt() and 0xFF).toString() }}")
            return
        }
        val tcp = ihl
        val srcPort = u16(p, tcp)
        val dstPort = u16(p, tcp + 2)
        val seq = u32(p, tcp + 4)
        val dataOff = ((p[tcp + 12].toInt() shr 4) and 0x0F) * 4
        val flags = p[tcp + 13].toInt() and 0x3F
        val payloadOff = tcp + dataOff
        val totalLen = u16(p, 2)
        val payloadLen = maxOf(0, totalLen - payloadOff)
        val syn = flags and 0x02 != 0
        val ackF = flags and 0x10 != 0
        val fin = flags and 0x01 != 0
        val rst = flags and 0x04 != 0

        if (rst) { closeConn(srcPort); return }

        if (syn && !ackF) {
            diagSyn.incrementAndGet()
            // Register on FIRST SYN so retransmits reuse the same
            // ISN instead of racing duplicate upstream connects.
            val (conn, isNew) = synchronized(conns) {
                val existing = conns[srcPort]
                if (existing != null) existing to false
                else {
                    val isn = Random.nextInt(1, Int.MAX_VALUE).toLong()
                    val c = Conn(srcPort, dstPort, srcIp, seq + 1,
                        isn, isn + 1, Socket())
                    conns[srcPort] = c
                    c to true
                }
            }
            // SYN-ACK immediately; upstream connects in parallel
            // and early payload is buffered (see below).
            sendTcp(conn, 0x12, ByteArray(0), conn.isn)
            diagSynAckSent.incrementAndGet()
            if (isNew) pool.execute { connectUpstream(conn) }
            return
        }

        val conn = synchronized(conns) { conns[srcPort] }
        if (conn == null) { note("no conn for port $srcPort flags=$flags"); return }
        if (payloadLen > 0) {
            val skip = (conn.clientSeq - seq).toInt()
            if (skip < payloadLen) {
                val from = payloadOff + maxOf(0, skip)
                val data = p.copyOfRange(from, payloadOff + payloadLen)
                diagPayloadBytes.addAndGet(data.size)
                synchronized(conn.pending) {
                    if (conn.upstreamReady) {
                        try {
                            conn.upstream.getOutputStream().write(data)
                            conn.upstream.getOutputStream().flush()
                        } catch (e: Exception) {
                            note("upstream write: ${e.message}")
                            closeConn(srcPort); return
                        }
                    } else {
                        conn.pending.write(data)
                    }
                }
                conn.clientSeq = seq + payloadLen
            }
            sendTcp(conn, 0x10, ByteArray(0), conn.serverSeq)
        }
        if (fin) {
            conn.clientSeq = maxOf(conn.clientSeq, seq + payloadLen + 1)
            sendTcp(conn, 0x10, ByteArray(0), conn.serverSeq)
            synchronized(conn.pending) {
                if (conn.upstreamReady) {
                    try { conn.upstream.shutdownOutput() } catch (_: Exception) {}
                } else conn.finPending = true
            }
        }
    }

    /** Network whose subnet contains tvIp (hotspot/tether iface). */
    private fun networkForTv(): Network? {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            val tv = ipBytes(tvIp)
            for (net in cm.allNetworks) {
                val lp = cm.getLinkProperties(net) ?: continue
                for (la in lp.linkAddresses) {
                    val addr = la.address
                    if (addr !is Inet4Address) continue
                    val a = addr.address
                    val prefix = la.prefixLength
                    if (prefix in 1..32 && sameSubnet(a, tv, prefix)) {
                        note("upstream via ${lp.interfaceName} " +
                            "${addr.hostAddress}/$prefix")
                        return net
                    }
                }
            }
            note("no subnet network for $tvIp; protect() only")
            null
        } catch (e: Exception) {
            note("network lookup: ${e.message}")
            null
        }
    }

    /** Local address on interface whose subnet contains tvIp. */
    private fun localAddrForTv(
        diagnostic: ((String) -> Unit)? = null
    ): Inet4Address? {
        return try {
            val tv = ipBytes(tvIp)
            val ifaces = NetworkInterface.getNetworkInterfaces()
            val candidates = mutableListOf<Triple<NetworkInterface, Inet4Address, Int>>()
            val seen = mutableListOf<String>()
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address
                    if (addr !is Inet4Address) continue
                    val prefix = ia.networkPrefixLength.toInt()
                    seen.add("${ni.name}:${addr.hostAddress}/$prefix")
                    candidates.add(Triple(ni, addr, prefix))
                }
            }
            val exact = candidates.firstOrNull { (_, addr, prefix) ->
                prefix in 1..32 && sameSubnet(addr.address, tv, prefix)
            }
            if (exact != null) {
                val (ni, addr, prefix) = exact
                val message = "upstream bind ${ni.name} ${addr.hostAddress}/$prefix"
                note(message)
                diagnostic?.invoke(message)
                return addr
            }
            val fallback = candidates.firstOrNull { (_, addr, _) ->
                sameSubnet(addr.address, tv, 24)
            }
            if (fallback != null) {
                val (ni, addr, prefix) = fallback
                val message = "upstream bind ${ni.name} ${addr.hostAddress}/$prefix (fallback /24)"
                note(message)
                diagnostic?.invoke(message)
                return addr
            }
            val message = "no local iface for $tvIp; seen=[${seen.joinToString(", ")}]"
            note(message)
            diagnostic?.invoke(message)
            null
        } catch (e: Exception) {
            val message = "iface lookup: ${e.message}"
            note(message)
            diagnostic?.invoke(message)
            null
        }
    }

    private fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        var bits = prefix
        for (i in 0..3) {
            if (bits <= 0) return true
            val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
            bits -= 8
        }
        return true
    }

    private fun connectUpstream(conn: Conn) {
        // Try tether-subnet-bound socket first, then plain
        // protect() socket. Fresh socket per attempt.
        val net = networkForTv()
        val local = localAddrForTv()
        // label to (network, localBindAddress)
        val attempts = mutableListOf<Pair<String, Pair<Network?, Inet4Address?>>>()
        if (net != null) attempts.add("bound" to (net to null))
        if (local != null) attempts.add("ifacebind" to (null to local))
        attempts.add("protect" to (null to null))
        var lastErr: Exception? = null
        for ((label, bind) in attempts) {
            diagUpstreamTries.incrementAndGet()
            val socket = Socket()
            try {
                protect(socket)
                if (bind.first != null) bind.first!!.bindSocket(socket)
                if (bind.second != null) {
                    socket.bind(InetSocketAddress(bind.second, 0))
                }
                socket.connect(InetSocketAddress(tvIp, conn.serverPort), 4000)
                socket.tcpNoDelay = true
                // Swap the placeholder socket for the connected one.
                synchronized(conn.pending) {
                    try { conn.upstream.close() } catch (_: Exception) {}
                    conn.upstream = socket
                    conn.upstreamReady = true
                    val buffered = conn.pending.toByteArray()
                    conn.pending.reset()
                    if (buffered.isNotEmpty()) {
                        socket.getOutputStream().write(buffered)
                        socket.getOutputStream().flush()
                    }
                    if (conn.finPending) {
                        try { socket.shutdownOutput() } catch (_: Exception) {}
                    }
                }
                diagUpstreamOk.incrementAndGet()
                note("upstream ok via $label to $tvIp:${conn.serverPort}")
                pool.execute { pumpUpstream(conn) }
                return
            } catch (e: Exception) {
                lastErr = e
                note("upstream $label failed: ${e.javaClass.simpleName} ${e.message}")
                try { socket.close() } catch (_: Exception) {}
            }
        }
        lastError = "connect $tvIp:${conn.serverPort}: ${lastErr?.message}"
        sendTcp(conn, 0x14, ByteArray(0), conn.serverSeq) // RST+ACK
        closeConn(conn.clientPort)
    }

    private fun pumpUpstream(conn: Conn) {
        val buf = ByteArray(8192)
        try {
            val input = conn.upstream.getInputStream()
            while (active) {
                val n = input.read(buf)
                if (n < 0) break
                var off = 0
                while (off < n) {
                    val chunk = minOf(1200, n - off)
                    sendTcp(conn, 0x18, buf.copyOfRange(off, off + chunk), conn.serverSeq)
                    conn.serverSeq += chunk
                    off += chunk
                }
            }
        } catch (e: Exception) {
            if (active) note("pump: ${e.javaClass.simpleName} ${e.message}")
        }
        if (!conn.finSent) {
            conn.finSent = true
            sendTcp(conn, 0x11, ByteArray(0), conn.serverSeq) // FIN+ACK
            conn.serverSeq += 1
        }
    }


    // ---- IPv4/UDP relay (v3.40) -------------------------------------
    // Same idea as the TCP proxy: a datagram addressed to
    // VOICE_IP:<port> is relayed to tvIp:<port> over a protected
    // (and, where possible, tether-subnet-bound) DatagramSocket;
    // replies are wrapped in synthesized IPv4/UDP packets from
    // VOICE_IP so the client sees them coming from the voice
    // address. Checksums are computed properly (UDP checksum is
    // optional in IPv4, but some stacks drop zero-checksum
    // replies, so we always fill it in).
    private fun handleUdp(p: ByteArray, ihl: Int) {
        val srcIp = p.copyOfRange(12, 16)
        val dstIp = p.copyOfRange(16, 20)
        if (!dstIp.contentEquals(ipBytes(VOICE_IP))) {
            note("udp wrong dst")
            return
        }
        if (p.size < ihl + 8) { note("short udp packet"); return }
        val srcPort = u16(p, ihl)
        val dstPort = u16(p, ihl + 2)
        val udpLen = u16(p, ihl + 4)
        val payloadLen = maxOf(0, minOf(udpLen - 8, p.size - ihl - 8))
        val payload = p.copyOfRange(ihl + 8, ihl + 8 + payloadLen)
        val sock = synchronized(udpConns) {
            udpConns[srcPort] ?: run {
                val created = openUdpUpstream(dstPort) ?: return
                udpConns[srcPort] = created
                pool.execute { pumpUdp(created, srcIp, srcPort, dstPort) }
                created
            }
        }
        try {
            sock.send(DatagramPacket(payload, payload.size))
            diagUdpOut.incrementAndGet()
        } catch (e: Exception) {
            udpNote("udp send: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun openUdpUpstream(dstPort: Int): DatagramSocket? {
        // Prefer tether-interface bind: network bind can force
        // cellular and silently drop hotspot-client traffic.
        val local = localAddrForTv { udpNote(it) }
        val attempts = mutableListOf<Pair<String, Inet4Address?>>()
        if (local != null) attempts.add("ifacebind" to local)
        attempts.add("protect" to null)
        for ((label, bindAddr) in attempts) {
            try {
                val sock = DatagramSocket(null)
                sock.reuseAddress = true
                protect(sock)
                if (bindAddr != null) {
                    sock.bind(InetSocketAddress(bindAddr, udpUpstreamPort))
                } else if (udpUpstreamPort != 0) {
                    sock.bind(InetSocketAddress(udpUpstreamPort))
                }
                sock.connect(InetSocketAddress(tvIp, dstPort))
                udpNote("upstream $label local=${sock.localSocketAddress} -> $tvIp:$dstPort")
                return sock
            } catch (e: Exception) {
                udpNote("upstream $label failed: ${e.javaClass.simpleName} ${e.message}")
            }
        }
        return null
    }

    private fun pumpUdp(
        sock: DatagramSocket, clientIp: ByteArray,
        clientPort: Int, serverPort: Int
    ) {
        val buf = ByteArray(65535)
        try {
            while (active && !sock.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                val payload = buf.copyOf(pkt.length)
                sendUdp(clientIp, clientPort, serverPort, payload)
                diagUdpIn.incrementAndGet()
            }
        } catch (e: Exception) {
            val diagnostic = if (e is PortUnreachableException) {
                " (ICMP unreachable = no listener at tvIp:7700)"
            } else ""
            udpNote("udp pump ended: ${e.javaClass.simpleName} ${e.message}$diagnostic")
        }
    }

    private fun sendUdp(
        clientIp: ByteArray, clientPort: Int,
        serverPort: Int, payload: ByteArray
    ) {
        val udpLen = 8 + payload.size
        val total = 20 + udpLen
        val p = ByteArray(total)
        p[0] = 0x45
        put16(p, 2, total)
        put16(p, 4, Random.nextInt(65536))
        p[6] = 0x40 // don't fragment
        p[8] = 64   // TTL
        p[9] = 17   // UDP
        ipBytes(VOICE_IP).copyInto(p, 12)
        clientIp.copyInto(p, 16)
        put16(p, 10, checksum(p, 0, 20))
        val u = 20
        put16(p, u, serverPort)
        put16(p, u + 2, clientPort)
        put16(p, u + 4, udpLen)
        payload.copyInto(p, u + 8)
        val pseudo = ByteArray(12 + udpLen)
        ipBytes(VOICE_IP).copyInto(pseudo, 0)
        clientIp.copyInto(pseudo, 4)
        pseudo[9] = 17
        put16(pseudo, 10, udpLen)
        p.copyInto(pseudo, 12, u, total)
        var csum = checksum(pseudo, 0, pseudo.size)
        if (csum == 0) csum = 0xFFFF // 0 means "no checksum" in UDP
        put16(p, u + 6, csum)
        synchronized(writeLock) {
            try {
                tunOut?.write(p); tunOut?.flush()
                diagTunWrites.incrementAndGet()
            } catch (e: Exception) {
                note("tun udp write: ${e.javaClass.simpleName} ${e.message}")
            }
        }
    }

    private fun closeConn(clientPort: Int) {
        val c = synchronized(conns) { conns.remove(clientPort) }
        try { c?.upstream?.close() } catch (_: Exception) {}
    }

    // ---- packet building --------------------------------------------

    private fun sendTcp(
        conn: Conn, flags: Int, payload: ByteArray, seq: Long,
        ackOverride: Long? = null
    ) {
        val ack = ackOverride ?: conn.clientSeq
        val isSynAck = flags == 0x12
        val tcpLen = if (isSynAck) 24 else 20 // + MSS option
        val total = 20 + tcpLen + payload.size
        val p = ByteArray(total)
        p[0] = 0x45
        put16(p, 2, total)
        put16(p, 4, Random.nextInt(65536))
        p[6] = 0x40 // don't fragment
        p[8] = 64   // TTL
        p[9] = 6    // TCP
        ipBytes(VOICE_IP).copyInto(p, 12)
        conn.clientIp.copyInto(p, 16)
        put16(p, 10, checksum(p, 0, 20))
        val t = 20
        put16(p, t, conn.serverPort)
        put16(p, t + 2, conn.clientPort)
        put32(p, t + 4, seq)
        put32(p, t + 8, ack)
        p[t + 12] = ((tcpLen / 4) shl 4).toByte()
        p[t + 13] = flags.toByte()
        put16(p, t + 14, 65535) // window
        if (isSynAck) {
            p[t + 20] = 2; p[t + 21] = 4 // MSS option
            put16(p, t + 22, 1460)
        }
        payload.copyInto(p, t + tcpLen)
        val pseudo = ByteArray(12 + tcpLen + payload.size)
        ipBytes(VOICE_IP).copyInto(pseudo, 0)
        conn.clientIp.copyInto(pseudo, 4)
        pseudo[9] = 6
        put16(pseudo, 10, tcpLen + payload.size)
        p.copyInto(pseudo, 12, t, total)
        put16(p, t + 16, checksum(pseudo, 0, pseudo.size))
        synchronized(writeLock) {
            try {
                tunOut?.write(p); tunOut?.flush()
                diagTunWrites.incrementAndGet()
            } catch (e: Exception) {
                note("tun write: ${e.javaClass.simpleName} ${e.message}")
            }
        }
    }

    private fun checksum(data: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = off
        while (i + 1 < off + len) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < off + len) sum += (data[i].toInt() and 0xFF) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum.inv() and 0xFFFF).toInt()
    }

    private fun ipBytes(ip: String): ByteArray =
        ip.split(".").map { it.toInt().toByte() }.toByteArray()

    private fun u16(p: ByteArray, o: Int) =
        ((p[o].toInt() and 0xFF) shl 8) or (p[o + 1].toInt() and 0xFF)

    private fun u32(p: ByteArray, o: Int): Long =
        ((p[o].toLong() and 0xFF) shl 24) or ((p[o + 1].toLong() and 0xFF) shl 16) or
            ((p[o + 2].toLong() and 0xFF) shl 8) or (p[o + 3].toLong() and 0xFF)

    private fun put16(p: ByteArray, o: Int, v: Int) {
        p[o] = (v shr 8).toByte(); p[o + 1] = v.toByte()
    }

    private fun put32(p: ByteArray, o: Int, v: Long) {
        p[o] = (v shr 24).toByte(); p[o + 1] = (v shr 16).toByte()
        p[o + 2] = (v shr 8).toByte(); p[o + 3] = v.toByte()
    }
}
