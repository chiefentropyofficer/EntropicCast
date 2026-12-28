package com.entropic.cast.stream

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Single source of truth for the UDP ports our RTSP SETUP advertises, so the
 * Transport header and this responder's bind can never drift apart
 * (moved out of AirPlayRtspClient's private companion).
 */
object AirPlayPorts {
    const val CONTROL = 42030
    const val TIMING = 42031

    /** Classic mirroring: the receiver NTP-polls the sender on this UDP port (spec 8.3). */
    const val MIRROR_TIMING = 7010
}

/**
 * Answers the AirPlay receiver timing (NTP-style) polls on the UDP ports our
 * RTSP SETUP advertises: control_port=42030, timing_port=42031.
 *
 * Built against verified receiver behavior (UxPlay lib/raop_ntp.c, RPiPlay,
 * openairplay spec 8.3): after SETUP/RECORD the receiver polls the advertised
 * timing port - a burst of 8 requests 250 ms apart, then one every 3 s. A
 * 32-byte request 80 D2 00 07 carries its send time at offset 24; a valid reply
 * is >= 32 bytes, 80 D3 00 07, echoing that timestamp at offset 8 (validated
 * against the ring of the last 8 values the receiver sent), with our receive
 * time at 16 and transmit time at 24. Classic receivers send 48/64-byte NTP v4
 * requests; a 64-byte request carries 16 extension bytes that are echoed back.
 * Classic MIRRORING (spec 8.3) is the odd one out: the receiver polls the sender's
 * UDP 7010 with a SHORT 32-byte NTP v4 client packet (flags 0x23, transmit at
 * 24-31); that short form gets the same 48-byte v4 server reply, origin = their
 * transmit.
 * The clock epoch is arbitrary: receivers self-calibrate against the first
 * reply. The 3 s poll doubles as a liveness check - with zero valid replies the
 * receiver never calibrates and tears the session down.
 *
 * The responder is deliberately dumb: no session state, no protocol
 * negotiation, no coupling to the video pipeline. Every inbound datagram is
 * logged (first 8 per port in full hex, every 100th after that) so one field
 * session closes the remaining unknowns (which request lengths the dongle
 * sends, whether it also polls the control port).
 */
class AirPlayTimingResponder(
    private val timingPort: Int = AirPlayPorts.TIMING,
    /** Null = timing-only (the classic audit route binds just its advertised port). */
    private val controlPort: Int? = AirPlayPorts.CONTROL,
    /** Session clock: monotonic nanoseconds (System.nanoTime - positive on Android/Linux). */
    private val clock: () -> Long = { System.nanoTime() },
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val answered = AtomicLong(0)
    private val ignored = AtomicLong(0)
    /** Highest Q32.32 transmit word ever stamped; guarantees reply transmits stay distinct. */
    private val lastXmitQ = AtomicLong(Long.MIN_VALUE)

    @Volatile private var timingSocket: DatagramSocket? = null
    @Volatile private var controlSocket: DatagramSocket? = null

    /** Binds both ports before SETUP advertises them. Timing failure is fatal; control failure degrades. */
    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        answered.set(0)
        ignored.set(0)
        lastXmitQ.set(Long.MIN_VALUE)
        val timing = bindWithRetry(timingPort, "timing") ?: return false
        val control = if (controlPort != null) bindWithRetry(controlPort, "control") else null
        if (controlPort != null && control == null) {
            log(ProbeLevel.WARN, "AIRTIMING", "control port $controlPort unavailable - degrading to timing-only")
        }
        timingSocket = timing
        controlSocket = control
        running.set(true)
        thread(name = "airplay-timing-udp") { serveLoop(timing, "TIMING") }
        if (control != null) {
            thread(name = "airplay-control-udp") { serveLoop(control, "CONTROL") }
        }
        log(ProbeLevel.OK, "AIRTIMING",
            "Responder up: timing=$timingPort control=${controlPort?.toString() ?: "none"}")
        return true
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { timingSocket?.close() }
        runCatching { controlSocket?.close() }
        timingSocket = null
        controlSocket = null
        log(ProbeLevel.INFO, "AIRTIMING",
            "Responder stopped (answered=${answered.get()} ignored=${ignored.get()})")
    }

    fun isRunning(): Boolean = running.get()

    /** SO_REUSEADDR with retry: five attempts, 100 ms doubling backoff. */
    private fun bindWithRetry(port: Int, role: String, attempts: Int = 5): DatagramSocket? {
        var backoffMs = 100L
        repeat(attempts) {
            try {
                return DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
            } catch (e: SocketException) {
                log(ProbeLevel.WARN, "AIRTIMING",
                    "$role port $port bind failed (${e.message}); retry in $backoffMs ms")
                runCatching { Thread.sleep(backoffMs) }
                backoffMs *= 2
            }
        }
        return null
    }

    private fun serveLoop(socket: DatagramSocket, role: String) {
        val buf = ByteArray(2048)
        var logged = 0
        while (running.get() && !socket.isClosed) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                socket.receive(pkt)
            } catch (e: Exception) {
                if (running.get()) { runCatching { Thread.sleep(50) }; continue } else break
            }
            val request = ByteArray(pkt.length)
            System.arraycopy(buf, 0, request, 0, pkt.length)
            // Read, stamp, build, send - all on this thread (R7): the receiver's
            // process-time estimate (transmit minus receive) stays sub-millisecond
            // and its dispersion filter is not polluted by queue hops.
            val recvQ = q3232(clock())
            val xmitQ = nextXmitQ(recvQ)
            val reply = buildReply(request, pkt.length, recvQ, xmitQ)
            val rxDump = com.entropic.cast.log.SessionTimeline.formatHexAndText(request, 0, pkt.length, 64)
            com.entropic.cast.log.SessionTimeline.rx("AIRTIMING_$role", "from=${pkt.address.hostAddress}:${pkt.port} $rxDump")
            if (reply != null) {
                val sent = runCatching {
                    socket.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                    true
                }.getOrDefault(false)
                if (sent) {
                    answered.incrementAndGet()
                    val txDump = com.entropic.cast.log.SessionTimeline.formatHexAndText(reply, 0, reply.size, 64)
                    com.entropic.cast.log.SessionTimeline.tx("AIRTIMING_$role", "to=${pkt.address.hostAddress}:${pkt.port} $txDump")
                } else {
                    ignored.incrementAndGet()
                }
            } else {
                ignored.incrementAndGet()
            }
            logged++
            if (logged <= 8 || logged % 100 == 0) logPacket(role, logged, pkt, request, reply)
        }
    }

    /**
     * Distinct transmit stamp: at least [recvQ] and strictly greater than every
     * transmit word already used, so a receiver's duplicate-echo rejection ring
     * (UxPlay raop_ntp.c L729-740) never sees the same value twice.
     */
    internal fun nextXmitQ(recvQ: Long): Long {
        var prev = lastXmitQ.get()
        while (true) {
            val next = if (recvQ > prev) recvQ else prev + 1
            if (lastXmitQ.compareAndSet(prev, next)) return next
            prev = lastXmitQ.get()
        }
    }

    /**
     * Pure reply builder - unit-tested with byte fixtures, no sockets.
     * Returns null for anything that is not a timing request.
     */
    internal fun buildReply(request: ByteArray, length: Int, recvQ: Long, xmitQ: Long): ByteArray? {
        // Modern RAOP short form: exactly 32 bytes, header 80 D2 00 07.
        if (length == RAOP_LEN && u8(request[0]) == 0x80 && u8(request[1]) == 0xD2) {
            val r = ByteArray(RAOP_LEN)
            r[0] = 0x80.toByte(); r[1] = 0xD3.toByte(); r[2] = 0x00.toByte(); r[3] = 0x07.toByte()
            System.arraycopy(request, 4, r, 4, 4)    // sequence/protocol cookie echo
            System.arraycopy(request, 24, r, 8, 8)   // THE echo: their send time, verbatim
            putBe64(r, 16, recvQ)                    // our receive time (t2)
            putBe64(r, 24, xmitQ)                    // our transmit time (t3)
            return r
        }
        // Classic MIRRORING NTP (spec 8.3): short 32-byte v4 client poll against our 7010.
        if (length == RAOP_LEN && isNtpV4Client(request)) {
            return buildNtpReply(request, transmitOffset = 24, recvQ, xmitQ)
        }
        // Classic NTP v4 (AppleTV3,2 lineage): 48 bytes, or 64 with extension.
        if (length >= NTP_CLASSIC_LEN) {
            return buildNtpReply(request, transmitOffset = 40, recvQ, xmitQ)
        }
        return null
    }

    /** Flags byte says NTP v4, mode 3 (client) - the form receivers poll us with. */
    private fun isNtpV4Client(request: ByteArray): Boolean {
        val flags = u8(request[0])
        return (flags and 0x07) == 3 && ((flags shr 3) and 0x07) == 4
    }

    /** 48/64-byte NTP v4 server reply, origin = their transmit at [transmitOffset]. */
    private fun buildNtpReply(request: ByteArray, transmitOffset: Int, recvQ: Long, xmitQ: Long): ByteArray {
        val replyLen = if (request.size >= NTP_EXT_LEN) NTP_EXT_LEN else NTP_CLASSIC_LEN
        val r = ByteArray(replyLen)
        r[0] = 0x24.toByte()   // LI=0, VN=4, mode=4 (server)
        r[1] = 0x01.toByte()   // stratum: primary
        r[2] = 0x02.toByte()   // poll interval (3 s)
        r[3] = 0x00.toByte()   // precision
        r[12] = 0x41.toByte(); r[13] = 0x49.toByte()   // reference ID: AIRP
        r[14] = 0x52.toByte(); r[15] = 0x50.toByte()
        System.arraycopy(request, transmitOffset, r, 24, 8)   // origin: their transmit
        putBe64(r, 32, recvQ)                     // our receive time
        putBe64(r, 40, xmitQ)                     // our transmit timestamp
        if (replyLen == NTP_EXT_LEN) {
            System.arraycopy(request, 48, r, 48, 16)   // extension echo, verbatim
        }
        return r
    }

    private fun logPacket(role: String, n: Int, pkt: DatagramPacket, req: ByteArray, reply: ByteArray?) {
        val head = req.take(minOf(64, req.size)).joinToString(" ") { "%02X".format(u8(it)) }
        log(ProbeLevel.INFO, "AIRTIMING",
            "$role #$n ${pkt.length}B from ${pkt.address.hostAddress}:${pkt.port} [$head] -> ${reply?.size ?: 0}B reply")
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    private fun putBe64(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = ((v ushr (56 - 8 * i)) and 0xFF).toByte()
    }

    private fun u8(x: Byte): Int = x.toInt() and 0xFF

    companion object {
        private const val RAOP_LEN = 32
        private const val NTP_CLASSIC_LEN = 48
        private const val NTP_EXT_LEN = 64

        /** Nanoseconds -> 64-bit big-endian Q32.32 timestamp word (epoch arbitrary). */
        internal fun q3232(nanos: Long): Long {
            val secs = nanos / 1_000_000_000L
            val frac = ((nanos % 1_000_000_000L) shl 32) / 1_000_000_000L
            return (secs shl 32) or frac
        }
    }
}
