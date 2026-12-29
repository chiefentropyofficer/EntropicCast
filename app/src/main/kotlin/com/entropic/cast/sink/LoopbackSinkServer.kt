package com.entropic.cast.sink

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Android-Native UDP H.264 Receiver & Decoder (Loopback / Phone-to-Phone Sink).
 * When [surface] is null, runs in monitor-only mode (counts datagrams without decoding).
 */
class LoopbackSinkServer(
    private val context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "loopback-sink-rx").apply { isDaemon = true }
    }
    private val lifecycleLock = Any()
    private val sessionGen = AtomicLong(0)
    private val running = AtomicBoolean(false)
    @Volatile private var datagramSocket: DatagramSocket? = null
    @Volatile var localPort: Int = 5004
        private set

    @Volatile private var receivedFrames = 0L
    @Volatile private var lastLatencyMs = 0L

    fun isRunning(): Boolean = running.get()
    fun frameCount(): Long = receivedFrames
    fun latestLatencyMs(): Long = lastLatencyMs

    fun startReceiver(
        surface: Surface?,
        port: Int = 5004,
        onStateChanged: ((running: Boolean) -> Unit)? = null
    ) {
        val myGen: Long
        synchronized(lifecycleLock) {
            if (running.get()) return
            running.set(true)
            myGen = sessionGen.incrementAndGet()
            localPort = port
            receivedFrames = 0L
            lastLatencyMs = 0L
        }

        runCatching {
            executor.execute {
                var codec: MediaCodec? = null
                var sock: DatagramSocket? = null
                try {
                    val bound = DatagramSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                        soTimeout = 3000
                    }
                    sock = bound
                    synchronized(lifecycleLock) {
                        if (sessionGen.get() != myGen) {
                            runCatching { bound.close() }
                            return@execute
                        }
                        datagramSocket = bound
                    }
                    val modeText = if (surface != null) "decoder active" else "monitor-only (no Surface)"
                    log(ProbeLevel.OK, "SINK", "UDP Receiver active on port $localPort ($modeText)")
                    onStateChanged?.invoke(true)

                    if (surface != null) {
                        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
                        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        codec.configure(format, surface, null, 0)
                        codec.start()
                        log(ProbeLevel.OK, "SINK", "MediaCodec H.264 decoder active (720p Surface)")
                    }

                    val buf = ByteArray(65535)
                    val bufferInfo = MediaCodec.BufferInfo()

                    while (running.get() && sessionGen.get() == myGen) {
                        val pkt = DatagramPacket(buf, buf.size)
                        try {
                            bound.receive(pkt)
                            receivedFrames++

                            val baseOff = pkt.offset
                            val dataLen = pkt.length
                            val srcIp = pkt.address?.hostAddress ?: "unknown"

                            // Strip 8-byte elapsedRealtimeNanos prefix only when followed by Annex-B start code.
                            var payloadOff = baseOff
                            var payloadLen = dataLen
                            if (dataLen > 12 && hasAnnexBStart(buf, baseOff + 8, dataLen - 8)) {
                                val timestampNs = ByteBuffer.wrap(buf, baseOff, 8).long
                                val nowNs = SystemClock.elapsedRealtimeNanos()
                                if (timestampNs in 100_000L..nowNs) {
                                    lastLatencyMs = (nowNs - timestampNs) / 1_000_000L
                                }
                                payloadOff = baseOff + 8
                                payloadLen = dataLen - 8
                            }

                            if (receivedFrames % 30L == 0L) {
                                log(ProbeLevel.INFO, "SINK", "RX pkt #$receivedFrames from $srcIp (${dataLen}B, lag=${lastLatencyMs}ms)")
                            }

                            codec?.let { dec ->
                                val inIndex = dec.dequeueInputBuffer(5000)
                                if (inIndex >= 0) {
                                    val inBuf = dec.getInputBuffer(inIndex)
                                    if (inBuf != null && payloadLen > 0 && payloadLen <= inBuf.remaining()) {
                                        inBuf.clear()
                                        inBuf.put(buf, payloadOff, payloadLen)
                                        dec.queueInputBuffer(inIndex, 0, payloadLen, SystemClock.elapsedRealtime() * 1000, 0)
                                    } else {
                                        if (inBuf != null && payloadLen > inBuf.remaining()) {
                                            log(ProbeLevel.WARN, "SINK", "Dropped oversized UDP payload (${payloadLen}B > ${inBuf.remaining()}B)")
                                        }
                                        dec.queueInputBuffer(inIndex, 0, 0, 0, 0)
                                    }
                                }

                                var outIndex = dec.dequeueOutputBuffer(bufferInfo, 0)
                                while (outIndex >= 0) {
                                    dec.releaseOutputBuffer(outIndex, true)
                                    outIndex = dec.dequeueOutputBuffer(bufferInfo, 0)
                                }
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            // Keep waiting
                        }
                    }
                } catch (t: Throwable) {
                    if (running.get() && sessionGen.get() == myGen) {
                        log(ProbeLevel.FAIL, "SINK", "Receiver error: ${t.message}")
                    }
                } finally {
                    runCatching { codec?.stop() }
                    runCatching { codec?.release() }
                    runCatching { sock?.close() }
                    val stillMine = synchronized(lifecycleLock) {
                        if (sessionGen.get() == myGen) {
                            running.set(false)
                            datagramSocket = null
                            true
                        } else {
                            false
                        }
                    }
                    if (stillMine) {
                        log(ProbeLevel.INFO, "SINK", "UDP Receiver stopped")
                        onStateChanged?.invoke(false)
                    }
                }
            }
        }.onFailure { t ->
            synchronized(lifecycleLock) {
                if (sessionGen.get() == myGen) {
                    running.set(false)
                    datagramSocket = null
                }
            }
            log(ProbeLevel.FAIL, "SINK", "Receiver start failed: ${t.message}")
            onStateChanged?.invoke(false)
        }
    }

    fun stopReceiver() {
        val sock: DatagramSocket?
        synchronized(lifecycleLock) {
            sessionGen.incrementAndGet()
            running.set(false)
            sock = datagramSocket
            datagramSocket = null
        }
        runCatching { sock?.close() }
    }

    fun shutdown() {
        stopReceiver()
        executor.shutdownNow()
    }

    private fun hasAnnexBStart(data: ByteArray, off: Int, len: Int): Boolean {
        if (len < 3) return false
        val is3 = data[off] == 0.toByte() && data[off + 1] == 0.toByte() && data[off + 2] == 1.toByte()
        val is4 = len >= 4 && data[off] == 0.toByte() && data[off + 1] == 0.toByte() && data[off + 2] == 0.toByte() && data[off + 3] == 1.toByte()
        return is3 || is4
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }
}
