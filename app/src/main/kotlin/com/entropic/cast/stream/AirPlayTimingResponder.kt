package com.entropic.cast.stream

import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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
 */
class AirPlayTimingResponder(
    private val timingPort: Int = AirPlayPorts.TIMING,
    /** Null = timing-only (the classic audit route binds just its advertised port). */
    private val controlPort: Int? = AirPlayPorts.CONTROL,
    /** Session clock: monotonic nanoseconds (callers on Android pass elapsedRealtimeNanos). */
    private val clock: () -> Long = { System.nanoTime() },
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val lifecycleLock = Any()
    private val running = AtomicBoolean(false)
    private val startGen = AtomicLong(0)
    private val answered = AtomicLong(0)
    private val ignored = AtomicLong(0)
    /** Highest Q32.32 transmit word ever stamped; guarantees reply transmits stay distinct. */
    private val lastXmitQ = AtomicLong(Long.MIN_VALUE)

    @Volatile private var timingSocket: DatagramSocket? = null
    @Volatile private var controlSocket: DatagramSocket? = null

    /** Binds both ports before SETUP advertises them. Timing failure is fatal; control failure degrades. */
    fun start(): Boolean {
        val myGen: Long
        synchronized(lifecycleLock) {
            if (running.get()) return true
            myGen = startGen.incrementAndGet()
            answered.set(0)
            ignored.set(0)
            lastXmitQ.set(Long.MIN_VALUE)
        }
        val shouldContinue = { startGen.get() == myGen }
        val timing = bindWithRetry(timingPort, "timing", shouldContinue) ?: return false
        if (!shouldContinue()) {
            runCatching { timing.close() }
            releasePortOwnership(timingPort, null)
            return false
        }
        val control = if (controlPort != null) bindWithRetry(controlPort, "control", shouldContinue) else null
        if (!shouldContinue()) {
            runCatching { timing.close() }
            runCatching { control?.close() }
            releasePortOwnership(timingPort, if (control != null) controlPort else null)
            return false
        }
        if (controlPort != null && control == null) {
            log(ProbeLevel.WARN, "AIRTIMING", "control port $controlPort unavailable - degrading to timing-only")
        }
        synchronized(lifecycleLock) {
            if (startGen.get() != myGen) {
                runCatching { timing.close() }
                runCatching { control?.close() }
                releasePortOwnership(timingPort, if (control != null) controlPort else null)
                return false
            }
            timingSocket = timing
            controlSocket = control
            running.set(true)
        }
        thread(name = "airplay-timing-udp", isDaemon = true) { serveLoop(timing, "TIMING") }
        if (control != null) {
            thread(name = "airplay-control-udp", isDaemon = true) { serveLoop(control, "CONTROL") }
        }
        log(ProbeLevel.OK, "AIRTIMING",
            "Responder up: timing=$timingPort control=${if (control != null) controlPort else "none"}")
        return true
    }

    fun stop() {
        val ts: DatagramSocket?
        val cs: DatagramSocket?
        val wasRunning: Boolean
        synchronized(lifecycleLock) {
            startGen.incrementAndGet() // cancels any in-flight bindWithRetry immediately
            wasRunning = running.getAndSet(false)
            ts = timingSocket
            cs = controlSocket
            timingSocket = null
            controlSocket = null
        }
        runCatching { ts?.close() }
        runCatching { cs?.close() }
        // L-10: release process-wide ownership of the ports this instance actually held,
        // so the next responder can bind them.
        if (ts != null) portOwned.remove(timingPort)
        if (cs != null && controlPort != null) portOwned.remove(controlPort)
        if (wasRunning) {
            log(ProbeLevel.INFO, "AIRTIMING",
                "Responder stopped (answered=${answered.get()} ignored=${ignored.get()})")
        }
    }

    fun isRunning(): Boolean = running.get()

    /**
     * SO_REUSEADDR with retry: five attempts, 100 ms doubling backoff, sliced for prompt
     * cancel. The port is reserved process-wide up front (L-10) and released again on
     * every path that does not leave a live bound socket behind.
     */
    private fun bindWithRetry(
        port: Int,
        role: String,
        shouldContinue: () -> Boolean,
        attempts: Int = 5
    ): DatagramSocket? {
        if (portOwned.putIfAbsent(port, true) != null) {
            log(ProbeLevel.WARN, "AIRTIMING",
                "another responder owns UDP $port; this session's timing polls will go unanswered")
            return null
        }
        var backoffMs = 100L
        repeat(attempts) {
            if (!shouldContinue()) {
                portOwned.remove(port)
                return null
            }
            var sock: DatagramSocket? = null
            try {
                val ds = DatagramSocket(null)
                sock = ds
                ds.reuseAddress = true
                ds.bind(InetSocketAddress(port))
                return ds
            } catch (e: SocketException) {
                runCatching { sock?.close() }
                log(ProbeLevel.WARN, "AIRTIMING",
                    "$role port $port bind failed (${e.message}); retry in $backoffMs ms")
                var remaining = backoffMs
                while (remaining > 0L && shouldContinue()) {
                    val step = minOf(remaining, 50L)
                    runCatching { Thread.sleep(step) }
                    remaining -= step
                }
                backoffMs *= 2
            } catch (t: Throwable) {
                runCatching { sock?.close() }
                portOwned.remove(port)
                throw t
            }
        }
        portOwned.remove(port) // gave up after all attempts: free the reservation
        return null
    }

    /** Frees the process-wide reservation of the ports this instance actually bound (L-10). */
    private fun releasePortOwnership(timingPort: Int, controlPort: Int?) {
        portOwned.remove(timingPort)
        if (controlPort != null) portOwned.remove(controlPort)
    }

    private fun serveLoop(socket: DatagramSocket, role: String) {
        val buf = ByteArray(2048)
        var logged = 0
        // Timeline dumps are already prefix-capped at 64B; also rate-limit to
        // ~30 dump lines/s per socket - surplus collapses into one count line.
        var dumpWindowStartMs = 0L
        var dumpsThisWindow = 0
        var suppressedDumps = 0
        fun flushSuppressedDumps() {
            if (suppressedDumps > 0) {
                com.entropic.cast.log.SessionTimeline.rx("AIRTIMING_$role", "...(+$suppressedDumps more polls, hex dump suppressed)")
                suppressedDumps = 0
            }
        }
        fun dumpBudgetAllows(): Boolean {
            val nowMs = System.currentTimeMillis()
            if (dumpWindowStartMs == 0L || nowMs - dumpWindowStartMs >= 1000L) {
                flushSuppressedDumps()
                dumpWindowStartMs = nowMs
                dumpsThisWindow = 0
            }
            return if (dumpsThisWindow < MAX_TIMELINE_DUMPS_PER_SEC) {
                dumpsThisWindow++
                true
            } else {
                suppressedDumps++
                false
            }
        }
        while (running.get() && !socket.isClosed) {
            val pkt = DatagramPacket(buf, buf.size)
            try {
                socket.receive(pkt)
            } catch (e: Exception) {
                if (running.get() && !socket.isClosed) { runCatching { Thread.sleep(50) }; continue } else break
            }
            val request = ByteArray(pkt.length)
            System.arraycopy(buf, 0, request, 0, pkt.length)
            val recvQ = q3232(clock())
            val xmitQ = nextXmitQ(recvQ)
            val reply = buildReply(request, pkt.length, recvQ, xmitQ)
            if (dumpBudgetAllows()) {
                val rxDump = com.entropic.cast.log.SessionTimeline.formatHexAndText(request, 0, pkt.length, 64)
                com.entropic.cast.log.SessionTimeline.rx("AIRTIMING_$role", "from=${pkt.address?.hostAddress}:${pkt.port} $rxDump")
            }
            if (reply != null) {
                val sent = runCatching {
                    socket.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port))
                    true
                }.getOrDefault(false)
                if (sent) {
                    answered.incrementAndGet()
                    if (dumpBudgetAllows()) {
                        val txDump = com.entropic.cast.log.SessionTimeline.formatHexAndText(reply, 0, reply.size, 64)
                        com.entropic.cast.log.SessionTimeline.tx("AIRTIMING_$role", "to=${pkt.address?.hostAddress}:${pkt.port} $txDump")
                    }
                } else {
                    ignored.incrementAndGet()
                }
            } else {
                ignored.incrementAndGet()
            }
            logged++
            if (logged <= 8 || logged % 100 == 0) logPacket(role, logged, pkt, request, reply)
        }
        flushSuppressedDumps()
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
        if (length <= 0 || length > request.size) return null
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
            return buildNtpReply(request, length, transmitOffset = 24, recvQ, xmitQ)
        }
        // Classic NTP v4 (AppleTV3,2 lineage): 48 bytes, or 64 with extension.
        if (length >= NTP_CLASSIC_LEN && isNtpV4Client(request)) {
            return buildNtpReply(request, length, transmitOffset = 40, recvQ, xmitQ)
        }
        return null
    }

    /** Flags byte says NTP v4, mode 3 (client) - the form receivers poll us with. */
    private fun isNtpV4Client(request: ByteArray): Boolean {
        val flags = u8(request[0])
        return (flags and 0x07) == 3 && ((flags shr 3) and 0x07) == 4
    }

    /** 48/64-byte NTP v4 server reply, origin = their transmit at [transmitOffset]. */
    private fun buildNtpReply(
        request: ByteArray,
        length: Int,
        transmitOffset: Int,
        recvQ: Long,
        xmitQ: Long
    ): ByteArray {
        val replyLen = if (length >= NTP_EXT_LEN) NTP_EXT_LEN else NTP_CLASSIC_LEN
        val r = ByteArray(replyLen)
        r[0] = 0x24.toByte()   // LI=0, VN=4, mode=4 (server)
        r[1] = 0x01.toByte()   // stratum: primary
        r[2] = 0x02.toByte()   // poll interval (2^2 = 4 s)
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
        val head = req.take(minOf(64, req.size)).joinToString(" ") { "%02X".format(Locale.ROOT, u8(it)) }
        log(ProbeLevel.INFO, "AIRTIMING",
            "$role #$n ${pkt.length}B from ${pkt.address?.hostAddress}:${pkt.port} [$head] -> ${reply?.size ?: 0}B reply")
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

        /** Timeline hex-dump budget per responder socket (rx + tx combined). */
        private const val MAX_TIMELINE_DUMPS_PER_SEC = 30

        /**
         * Process-wide per-port ownership (L-10): keys are UDP ports currently held by
         * a live responder's bound socket. SO_REUSEADDR would let a second instance
         * co-bind the same port silently and then go deaf, so binding is refused instead.
         * Keyed per port - separate responders legitimately own 42031/42030 and 7010
         * at the same time (classic mirroring runs both).
         */
        private val portOwned = ConcurrentHashMap<Int, Boolean>()

        /** Nanoseconds -> 64-bit big-endian Q32.32 timestamp word (clamped non-negative; epoch arbitrary). */
        internal fun q3232(nanos: Long): Long {
            val safe = nanos.coerceAtLeast(0L)
            val secs = safe / 1_000_000_000L
            val frac = ((safe % 1_000_000_000L) shl 32) / 1_000_000_000L
            return (secs shl 32) or (frac and 0xFFFFFFFFL)
        }
    }
}
