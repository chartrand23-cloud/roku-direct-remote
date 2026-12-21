package com.example.rokudirect

import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * v3.37 TEST ONLY: VPN-route probe for Roku voice search.
 *
 * Idea (protocol fact, clean-room implementation — no Roam code):
 * a Roku TV also answers on its Wi-Fi Direct address
 * 172.29.243.225. If traffic to that address is routed to the TV,
 * an app can act like a voice remote (hold Search, stream mic).
 * Louis's phone cannot route there natively on Wi-Fi or hotspot
 * (tested 2026-12-21), so this service uses Android's VpnService
 * to claim ONLY 172.29.243.225/32 and forwards TCP connections
 * arriving on the TUN interface to the TV's normal LAN address
 * (saved tv_ip), same port. Everything else is untouched.
 *
 * Minimal userspace TCP proxy: enough for an HTTP probe
 * (GET /query/device-info on port 8060). One connection at a
 * time per source port; no window scaling, no retransmission
 * timers — the LAN/hotspot hop is reliable and the probe is
 * small. Voice streaming is NOT included yet; this only proves
 * whether the route trick makes the address answer.
 */
class VoiceRouteVpnService : VpnService() {

    companion object {
        const val ACTION_START = "com.example.rokudirect.VOICE_ROUTE_START"
        const val ACTION_STOP = "com.example.rokudirect.VOICE_ROUTE_STOP"
        const val EXTRA_TV_IP = "tv_ip"
        const val VOICE_IP = "172.29.243.225"
        @Volatile var running = false
            private set
        @Volatile var lastError: String? = null
            private set
    }

    private var tun: ParcelFileDescriptor? = null
    private var tunOut: FileOutputStream? = null
    private val writeLock = Any()
    @Volatile private var active = false
    private var tvIp: String = ""
    private val pool = Executors.newCachedThreadPool()
    private val conns = mutableMapOf<Int, Conn>()

    private inner class Conn(
        val clientPort: Int,
        val serverPort: Int,
        val clientIp: ByteArray,
        var clientSeq: Long,          // next expected from client
        var serverSeq: Long,          // next we send
        val upstream: Socket
    ) {
        @Volatile var finSent = false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopVpn(); stopSelf(); return START_NOT_STICKY }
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
            val builder = Builder()
                .setSession("Direct Remote voice route test")
                .setMtu(1500)
                .addAddress("10.99.0.2", 32)
                .addRoute(VOICE_IP, 32)
                .addAllowedApplication(packageName)
            tun = builder.establish()
                ?: throw IllegalStateException("VPN permission not granted")
            tunOut = FileOutputStream(tun!!.fileDescriptor)
            active = true; running = true; lastError = null
            pool.execute { readLoop() }
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            running = false
        }
    }

    private fun stopVpn() {
        active = false; running = false
        synchronized(conns) {
            conns.values.forEach { try { it.upstream.close() } catch (_: Exception) {} }
            conns.clear()
        }
        try { tun?.close() } catch (_: Exception) {}
        tun = null; tunOut = null
    }

    private fun readLoop() {
        val input = FileInputStream(tun!!.fileDescriptor)
        val buf = ByteArray(32767)
        while (active) {
            val n = try { input.read(buf) } catch (_: Exception) { -1 }
            if (n <= 0) break
            try { handlePacket(buf.copyOf(n)) } catch (_: Exception) { /* drop */ }
        }
    }

    // ---- IPv4/TCP parsing -------------------------------------------

    private fun handlePacket(p: ByteArray) {
        if (p.size < 40) return
        if ((p[0].toInt() shr 4) != 4) return
        val ihl = (p[0].toInt() and 0x0F) * 4
        if (p[9].toInt() != 6) return // TCP only
        val srcIp = p.copyOfRange(12, 16)
        val dstIp = p.copyOfRange(16, 20)
        if (!dstIp.contentEquals(ipBytes(VOICE_IP))) return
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
            val existing = synchronized(conns) { conns[srcPort] }
            if (existing != null) { sendTcp(existing, 0x12, ByteArray(0), existing.serverSeq - 1); return }
            pool.execute { openConn(srcPort, dstPort, srcIp, seq) }
            return
        }

        val conn = synchronized(conns) { conns[srcPort] } ?: return
        if (payloadLen > 0) {
            val skip = (conn.clientSeq - seq).toInt()
            if (skip < payloadLen) {
                val from = payloadOff + maxOf(0, skip)
                val data = p.copyOfRange(from, payloadOff + payloadLen)
                try {
                    conn.upstream.getOutputStream().write(data)
                    conn.upstream.getOutputStream().flush()
                } catch (_: Exception) { closeConn(srcPort); return }
                conn.clientSeq = seq + payloadLen
            }
            sendTcp(conn, 0x10, ByteArray(0), conn.serverSeq)
        }
        if (fin) {
            conn.clientSeq = maxOf(conn.clientSeq, seq + payloadLen + 1)
            sendTcp(conn, 0x10, ByteArray(0), conn.serverSeq)
            try { conn.upstream.shutdownOutput() } catch (_: Exception) {}
        }
    }

    private fun openConn(clientPort: Int, serverPort: Int, clientIp: ByteArray, clientIsn: Long) {
        val socket = Socket()
        try {
            protect(socket) // upstream must bypass our own VPN
            socket.connect(InetSocketAddress(tvIp, serverPort), 5000)
            socket.tcpNoDelay = true
        } catch (e: Exception) {
            lastError = "connect $tvIp:$serverPort: ${e.message}"
            // RST so the probe fails fast instead of hanging.
            val tmp = Conn(clientPort, serverPort, clientIp, clientIsn + 1, 0, socket)
            sendTcp(tmp, 0x14, ByteArray(0), 0, ackOverride = clientIsn + 1)
            try { socket.close() } catch (_: Exception) {}
            return
        }
        val isn = Random.nextInt(1, Int.MAX_VALUE).toLong()
        val conn = Conn(clientPort, serverPort, clientIp, clientIsn + 1, isn + 1, socket)
        synchronized(conns) { conns[clientPort] = conn }
        sendTcp(conn, 0x12, ByteArray(0), isn) // SYN+ACK
        pool.execute { pumpUpstream(conn) }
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
        } catch (_: Exception) { /* fall through to FIN */ }
        if (!conn.finSent) {
            conn.finSent = true
            sendTcp(conn, 0x11, ByteArray(0), conn.serverSeq) // FIN+ACK
            conn.serverSeq += 1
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
        val total = 20 + 20 + payload.size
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
        p[t + 12] = 0x50 // data offset 5
        p[t + 13] = flags.toByte()
        put16(p, t + 14, 65535) // window
        payload.copyInto(p, t + 20)
        // TCP checksum over pseudo-header + segment
        val pseudo = ByteArray(12 + 20 + payload.size)
        ipBytes(VOICE_IP).copyInto(pseudo, 0)
        conn.clientIp.copyInto(pseudo, 4)
        pseudo[9] = 6
        put16(pseudo, 10, 20 + payload.size)
        p.copyInto(pseudo, 12, t, total)
        put16(p, t + 16, checksum(pseudo, 0, pseudo.size))
        synchronized(writeLock) {
            try { tunOut?.write(p); tunOut?.flush() } catch (_: Exception) {}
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
