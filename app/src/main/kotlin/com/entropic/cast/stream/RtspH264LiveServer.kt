package com.entropic.cast.stream

import android.graphics.Canvas
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.conduit.CaptureSource
import com.entropic.cast.conduit.VideoPlan
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

/**
 * Pure-Kotlin real-time RTSP 1.0 + RFC 6184 RTP/H.264 + RFC 3550 RTCP Sender Report live server.
 *
 * Targets Android `stagefright/1.2` (`NuPlayer::RTSPSource`, e.g. JVC TV-KD2 / Skyworth / Cling DLNA
 * renderers) as well as Kodi, VLC, and `ffplay`, completely bypassing `NuCachedSource2`'s 2-5 s
 * HTTP prebuffer to deliver ~150-400 ms live H.264 mirroring over stock DLNA (`rtsp://<ip>:8554/live`).
 *
 * Supports BOTH UDP (`RTP/AVP;unicast;client_port=A-B`) and TCP Interleaved
 * (`RTP/AVP/TCP;unicast;interleaved=0-1`) seamlessly per client.
 */
class RtspH264LiveServer(
    private val drawPattern: (Canvas, Int, Int, Long, Paint) -> Unit,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private class RtspClientSession(
        val sessionId: String,
        val connId: Int,
        val socket: Socket,
        val tcpOut: BufferedOutputStream,
        val remoteAddr: InetAddress,
        val ssrc: Int
    ) {
        val writeLock = Any()
        @Volatile var isTcpInterleaved: Boolean = false
        @Volatile var rtpChannel: Int = 0
        @Volatile var rtcpChannel: Int = 1
        @Volatile var clientRtpPort: Int = 0
        @Volatile var clientRtcpPort: Int = 0
        @Volatile var udpRtpSocket: DatagramSocket? = null
        @Volatile var udpRtcpSocket: DatagramSocket? = null
        @Volatile var playing: Boolean = false
        @Volatile var waitingFirstIdr: Boolean = true
        @Volatile var seq: Int = Random.nextInt(1000, 30000)
        @Volatile var baseRtpTs: Long = Random.nextInt(10000, 900000).toLong()
        @Volatile var lastRtpTs: Long = baseRtpTs
        // L-18: actual first-dispatched RTP timestamp/seq after the IDR wait (for RTP-Info, RFC 2326 §12.33)
        @Volatile var firstRtpTsSent: Long = -1L
        @Volatile var firstSeqSent: Int = -1
        @Volatile var sentPackets: Long = 0L
        @Volatile var sentOctets: Long = 0L
        @Volatile var lastSrMs: Long = 0L

        fun closeQuietly() {
            playing = false
            runCatching { udpRtpSocket?.close() }
            runCatching { udpRtcpSocket?.close() }
            runCatching { socket.close() }
        }
    }

    private val lifecycleLock = Any()
    private val running = AtomicBoolean(false)
    private val gen = AtomicLong(0L)
    private val clientConnectCounter = AtomicInteger(0)
    private val clientPlayCounter = AtomicInteger(0)
    private val clients = CopyOnWriteArrayList<RtspClientSession>()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var encoderThread: Thread? = null
    @Volatile private var acceptThread: Thread? = null
    private val syncFrameRequested = AtomicBoolean(false)
    @Volatile private var cachedSps: ByteArray? = null
    @Volatile private var cachedPps: ByteArray? = null
    @Volatile private var csdLatch: CountDownLatch = CountDownLatch(1)
    @Volatile private var activeWidth: Int = 1280
    @Volatile private var activeHeight: Int = 720
    @Volatile private var activeFps: Int = 30
    @Volatile private var advertisedIp: String = ""
    @Volatile var boundPort: Int = 8554
        private set

    fun isRunning(): Boolean = running.get()
    fun clientConnectCount(): Int = clientConnectCounter.get()
    fun clientPlayCount(): Int = clientPlayCounter.get()

    /**
     * Starts the RTSP listener and hardware H.264 encoder, returning the live `rtsp://`
     * URL together with the generation token this start acquired (R3-M1), or null on
     * bind failure. The token is acquired under [lifecycleLock] and RETURNED — callers
     * must consume it from the return value and never re-read any live-generation
     * surface afterwards (a rival start landing in that gap would hand back its token
     * instead; the public read-back was removed in R4-15 for exactly this reason).
     */
    fun start(
        serverIp: String,
        preferredPort: Int = 8554,
        videoPlan: VideoPlan? = null,
        captureHub: ScreenCaptureHub? = null
    ): Pair<String, Long>? {
        // R3-M1: stop + token acquisition are ONE lifecycleLock section. Previously the
        // increment ran outside the lock, so a stale stopIfGen could pass its check,
        // have this increment land between the check and its own transition, and leave
        // running=true on a closed listener (zombie isRunning/isMine). With both under
        // the lock, no interleave can split a stale stopIfGen around this increment.
        val myGen: Long
        synchronized(lifecycleLock) {
            stopInternal { true }
            myGen = gen.incrementAndGet()
        }
        val ss = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(preferredPort))
            }
        }.getOrElse {
            runCatching {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(0))
                }
            }.getOrNull()
        } ?: return null

        synchronized(lifecycleLock) {
            // An unconditional stop() (or any stopIfGen told a token ≥ ours) raced this
            // start while the socket was binding: our token is no longer current, so
            // abandon the fresh socket instead of publishing onto a stopped server.
            if (gen.get() != myGen) {
                runCatching { ss.close() }
                return null
            }
            serverSocket = ss
            boundPort = ss.localPort
            advertisedIp = serverIp
            cachedSps = null
            cachedPps = null
            csdLatch = CountDownLatch(1)
            syncFrameRequested.set(false)
            clientConnectCounter.set(0)
            clientPlayCounter.set(0)
            activeWidth = (videoPlan?.width ?: 1280).coerceIn(640, 1920)
            activeHeight = (videoPlan?.height ?: 720).coerceIn(360, 1080)
            activeFps = (videoPlan?.fps ?: 30).coerceIn(15, 60)
            running.set(true)
        }

        val url = "rtsp://${com.entropic.cast.probe.hostHeader(serverIp, boundPort)}/live"
        SessionTimeline.state("RTSP_SRV", "Listening on $url (${activeWidth}x${activeHeight}@${activeFps})", 0)
        log(ProbeLevel.OK, "RTSP_SRV", "Real-time RTSP/RTP H.264 server listening on $url")

        encoderThread = Thread({
            runEncoderLoop(myGen, videoPlan, captureHub)
        }, "rtsp-h264-enc").apply { isDaemon = true; start() }

        acceptThread = Thread({
            try {
                while (running.get() && gen.get() == myGen) {
                    val sock = runCatching { ss.accept() }.getOrNull() ?: break
                    Thread({ handleRtspClient(sock, myGen) }, "rtsp-cli-${sock.port}").apply {
                        isDaemon = true
                        start()
                    }
                }
            } finally {
                runCatching { ss.close() }
            }
        }, "rtsp-accept").apply { isDaemon = true; start() }

        return url to myGen
    }

    fun stop() = stopInternal { true }

    // R4-15: the public currentGen()/currentServerGen() read-backs were removed — they
    // are the exact API shape that caused R3-C1/R3-M1 (re-reading the generation after
    // a start returns). Tokens are consumed from start()'s return value only; the raw
    // gen stays private to this class's own gen-guarded internals.

    /**
     * Stops the RTSP listener + hardware encoder iff [expectedGen] is still the current
     * RTSP generation (H-2): a preempted session's stale token no-ops instead of killing
     * the successor's live RTSP cast. The check and the stop transition are one
     * [lifecycleLock] section, so this is atomic against a concurrent [start].
     */
    fun stopIfGen(expectedGen: Long) = stopInternal { gen.get() == expectedGen }

    private fun stopInternal(decideUnderLock: () -> Boolean) {
        val wasRunning: Boolean
        val ss: ServerSocket?
        val oldEnc: Thread?
        val oldAcc: Thread?
        synchronized(lifecycleLock) {
            if (!decideUnderLock()) return
            gen.incrementAndGet()
            wasRunning = running.getAndSet(false)
            ss = serverSocket
            serverSocket = null
            oldEnc = encoderThread
            encoderThread = null
            oldAcc = acceptThread
            acceptThread = null
        }
        syncFrameRequested.set(false)
        runCatching { ss?.close() }
        for (c in clients) c.closeQuietly()
        clients.clear()
        csdLatch.countDown()
        val me = Thread.currentThread()
        if (oldEnc != null && oldEnc !== me) runCatching { oldEnc.join(1_000L) }
        if (oldAcc != null && oldAcc !== me) runCatching { oldAcc.join(500L) }
        if (wasRunning) {
            SessionTimeline.state("RTSP_SRV", "Stopped RTSP/RTP H.264 server", 0)
            log(ProbeLevel.INFO, "RTSP_SRV", "RTSP/RTP server stopped")
        }
    }

    /** Thread-safe IDR request consumed strictly on the owning `rtsp-h264-enc` encoder thread. */
    private fun requestSyncFrame() {
        syncFrameRequested.set(true)
    }

    private fun runEncoderLoop(myGen: Long, videoPlan: VideoPlan?, captureHub: ScreenCaptureHub?) {
        val connId = SessionTimeline.nextConnId()
        val width = activeWidth
        val height = activeHeight
        val fps = activeFps
        val bitrate = (videoPlan?.bitrateBps ?: 5_000_000).coerceIn(1_500_000, 8_000_000)
        val wantScreen = (videoPlan == null || videoPlan.captureSource == CaptureSource.LIVE_SCREEN) &&
            captureHub?.isActive() == true

        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var attachedToHub = false
        val revoked = AtomicBoolean(false)

        try {
            fun buildFormat(extras: Boolean): MediaFormat =
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    if (extras) {
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        // Baseline/Main L3.1-L4.1 maximizes Android stagefright RTSP decoder compatibility
                        val prof = videoPlan?.avcProfile ?: MediaCodecInfo.CodecProfileLevel.AVCProfileMain
                        val lvl = if (width > 1280 || height > 720) {
                            MediaCodecInfo.CodecProfileLevel.AVCLevel41
                        } else {
                            MediaCodecInfo.CodecProfileLevel.AVCLevel31
                        }
                        setInteger(MediaFormat.KEY_PROFILE, prof)
                        setInteger(MediaFormat.KEY_LEVEL, lvl)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            setInteger(MediaFormat.KEY_VIDEO_QP_I_MAX, 26)
                            setInteger(MediaFormat.KEY_VIDEO_QP_P_MAX, 28)
                        }
                    } else {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    if (wantScreen) {
                        setLong(
                            MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                            videoPlan?.repeatPreviousFrameAfterUs ?: 100_000L
                        )
                        setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
                    }
                }

            var enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec = enc
            try {
                enc.configure(buildFormat(extras = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Throwable) {
                runCatching { enc.release() }
                enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                codec = enc
                enc.configure(buildFormat(extras = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val surf = enc.createInputSurface()
            inputSurface = surf
            enc.start()

            val useRealScreen = if (wantScreen && captureHub != null) {
                val ok = captureHub.attachOutputSurface(
                    targetSurface = surf,
                    width = width,
                    height = height,
                    fps = fps,
                    steadyPacing = true,
                    connId = connId
                ) { revoked.set(true) }
                attachedToHub = ok
                ok
            } else false

            val info = MediaCodec.BufferInfo()
            val syncReqBundle = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val t0 = SystemClock.elapsedRealtime()
            var patternSeq = 0L
            var firstPtsUs = -1L
            var lastStatMs = t0
            var framesSinceStat = 0

            while (running.get() && gen.get() == myGen && !revoked.get()) {
                if (!useRealScreen) {
                    val due = t0 + (1000L * patternSeq) / fps
                    val wait = due - SystemClock.elapsedRealtime()
                    if (wait > 0) runCatching { Thread.sleep(wait) }
                    if (!running.get() || gen.get() != myGen) break
                    patternSeq++
                    val canvas = surf.lockHardwareCanvas()
                    drawPattern(canvas, width, height, patternSeq, paint)
                    surf.unlockCanvasAndPost(canvas)
                }

                if (syncFrameRequested.compareAndSet(true, false)) {
                    runCatching { enc.setParameters(syncReqBundle) }
                }

                // Drain ALL ready codec output buffers on the owning encoder thread
                var pollTimeoutUs = 20_000L
                while (running.get() && gen.get() == myGen) {
                    val outIdx = enc.dequeueOutputBuffer(info, pollTimeoutUs)
                    pollTimeoutUs = 0L
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = enc.outputFormat
                            SessionTimeline.state("RTSP_ENC_FMT", "$fmt", connId)
                            AirPlayPacketFramer.extractNalFromCsd(fmt, "csd-0")?.let { cachedSps = it }
                            AirPlayPacketFramer.extractNalFromCsd(fmt, "csd-1")?.let { cachedPps = it }
                            if (cachedSps != null && cachedPps != null) csdLatch.countDown()
                        }
                        outIdx >= 0 -> {
                            val buf = enc.getOutputBuffer(outIdx)
                            if (buf != null && info.size > 0) {
                                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                val raw = ByteArray(info.size)
                                buf.get(raw)
                                val nalus = RtpH264Packetizer.extractAnnexBNalus(raw)
                                for (n in nalus) {
                                    if (n.isEmpty()) continue
                                    when (n[0].toInt() and 0x1F) {
                                        7 -> cachedSps = n
                                        8 -> cachedPps = n
                                    }
                                }
                                if (cachedSps != null && cachedPps != null) csdLatch.countDown()

                                if (!isConfig && nalus.isNotEmpty() && clients.isNotEmpty()) {
                                    if (firstPtsUs < 0L) firstPtsUs = info.presentationTimeUs
                                    val relUs = (info.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                    val relTs90k = (relUs * 90L) / 1000L
                                    dispatchAccessUnit(nalus, isKey, relTs90k)
                                    framesSinceStat++
                                }
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                        }
                        else -> break
                    }
                }

                val now = SystemClock.elapsedRealtime()
                if (now - lastStatMs >= 2_000L) {
                    val activeCli = clients.count { it.playing }
                    if (activeCli > 0) {
                        val first = clients.firstOrNull { it.playing }
                        SessionTimeline.tx(
                            "RTP_STAT",
                            "clients=$activeCli fps=${"%.1f".format(Locale.US, framesSinceStat * 1000.0 / (now - lastStatMs))} " +
                                "mode=${if (first?.isTcpInterleaved == true) "TCP" else "UDP"} pkts=${first?.sentPackets ?: 0} bytes=${first?.sentOctets ?: 0}",
                            connId
                        )
                    }
                    framesSinceStat = 0
                    lastStatMs = now
                }
            }
        } catch (t: Throwable) {
            if (running.get() && gen.get() == myGen) {
                SessionTimeline.err("RTSP_ENC", "RTSP encoder error", t, connId)
            }
        } finally {
            syncFrameRequested.set(false)
            if (attachedToHub) {
                runCatching { captureHub?.detachOutputSurface(inputSurface, connId) }
            }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            csdLatch.countDown()
        }
    }

    private fun dispatchAccessUnit(nalus: List<ByteArray>, isKey: Boolean, relTs90k: Long) {
        val nowMs = SystemClock.elapsedRealtime()
        val nowEpochMs = System.currentTimeMillis()
        for (cli in clients) {
            if (!cli.playing) continue
            if (cli.waitingFirstIdr && !isKey) continue
            val firstIdrNow = cli.waitingFirstIdr && isKey
            val rtpTs = (cli.baseRtpTs + relTs90k) and 0xFFFFFFFFL
            if (firstIdrNow) {
                cli.waitingFirstIdr = false
                // L-18: remember the first actually-dispatched RTP timestamp/seq (the IDR wait
                // offsets both from the random base) so PLAY's RTP-Info matches the wire.
                cli.firstSeqSent = cli.seq
                cli.firstRtpTsSent = rtpTs
            }
            val (packets, nextSeq) = RtpH264Packetizer.packetizeAccessUnit(
                nalus = nalus,
                sps = cachedSps,
                pps = cachedPps,
                isKeyframe = isKey,
                rtpTimestamp90k = rtpTs,
                ssrc = cli.ssrc,
                seqStart = cli.seq
            )
            cli.seq = nextSeq
            cli.lastRtpTs = rtpTs

            // R7-LM1: remember which UDP sockets this dispatch actually sent on so the
            // catch can distinguish a re-SETUP swap (pair closed+replaced under us —
            // benign; the next iteration uses the new pair) from real client death.
            var usedRtpSock: DatagramSocket? = null
            var usedRtcpSock: DatagramSocket? = null
            try {
                if (cli.isTcpInterleaved) {
                    synchronized(cli.writeLock) {
                        for (pkt in packets) {
                            cli.tcpOut.write(RtpH264Packetizer.frameInterleaved(cli.rtpChannel, pkt))
                            cli.sentPackets++
                            cli.sentOctets += (pkt.size - 12).coerceAtLeast(0)
                        }
                        if (firstIdrNow || nowMs - cli.lastSrMs >= 1_000L) {
                            val (ntpS, ntpF) = RtpH264Packetizer.unixMsToNtp(nowEpochMs)
                            val sr = RtpH264Packetizer.buildRtcpSenderReport(
                                cli.ssrc, ntpS, ntpF, rtpTs, cli.sentPackets, cli.sentOctets
                            )
                            cli.tcpOut.write(RtpH264Packetizer.frameInterleaved(cli.rtcpChannel, sr))
                            cli.lastSrMs = nowMs
                        }
                        cli.tcpOut.flush()
                    }
                } else {
                    val rtpSock = cli.udpRtpSocket ?: continue
                    usedRtpSock = rtpSock
                    val dstPort = cli.clientRtpPort
                    for (pkt in packets) {
                        rtpSock.send(DatagramPacket(pkt, pkt.size, cli.remoteAddr, dstPort))
                        cli.sentPackets++
                        cli.sentOctets += (pkt.size - 12).coerceAtLeast(0)
                    }
                    if (firstIdrNow || nowMs - cli.lastSrMs >= 1_000L) {
                        val rtcpSock = cli.udpRtcpSocket
                        if (rtcpSock != null && cli.clientRtcpPort > 0) {
                            usedRtcpSock = rtcpSock
                            val (ntpS, ntpF) = RtpH264Packetizer.unixMsToNtp(nowEpochMs)
                            val sr = RtpH264Packetizer.buildRtcpSenderReport(
                                cli.ssrc, ntpS, ntpF, rtpTs, cli.sentPackets, cli.sentOctets
                            )
                            rtcpSock.send(DatagramPacket(sr, sr.size, cli.remoteAddr, cli.clientRtcpPort))
                            cli.lastSrMs = nowMs
                        }
                    }
                }
            } catch (t: Throwable) {
                // R7-LM1: a re-SETUP's assign-then-close swap (see the SETUP handler)
                // can retire the pair this dispatch was mid-send on — identity-mismatch
                // against the client's CURRENT pair means "swapped", not "dead". The
                // worst wire effect is one partial AU (the receiver's decoder drops the
                // incomplete frame); the session must survive a benign re-SETUP.
                val swappedByReSetup = !cli.isTcpInterleaved && (
                    (usedRtpSock != null && usedRtpSock !== cli.udpRtpSocket) ||
                        (usedRtcpSock != null && usedRtcpSock !== cli.udpRtcpSocket)
                    )
                if (swappedByReSetup) {
                    SessionTimeline.state(
                        "RTSP_TX",
                        "UDP pair swapped by re-SETUP mid-dispatch (client kept alive): ${t.message}",
                        cli.connId
                    )
                } else {
                    SessionTimeline.state("RTSP_TX", "Client TX closed (${cli.remoteAddr.hostAddress}): ${t.message}", cli.connId)
                    cli.closeQuietly()
                    clients.remove(cli)
                }
            }
        }
    }

    private fun handleRtspClient(sock: Socket, myGen: Long) {
        val connId = SessionTimeline.nextConnId()
        val remoteIp = sock.inetAddress?.hostAddress ?: "unknown"
        clientConnectCounter.incrementAndGet()
        SessionTimeline.state("RTSP_CONN", "OPEN remote=$remoteIp:${sock.port}", connId)
        log(ProbeLevel.OK, "RTSP_SRV", "RTSP client connected from $remoteIp:${sock.port}")

        val sessionId = "%08X".format(Locale.US, Random.nextInt())
        val ssrc = Random.nextInt()
        val tcpOut = BufferedOutputStream(sock.getOutputStream(), 32 * 1024)
        val cli = RtspClientSession(sessionId, connId, sock, tcpOut, sock.inetAddress, ssrc)

        try {
            sock.tcpNoDelay = true
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream(), 8192)
            while (running.get() && gen.get() == myGen && !sock.isClosed) {
                // Handle client-sent interleaved RTCP Receiver Reports ('$' framing) if TCP interleaved
                input.mark(1)
                val firstByte = input.read()
                if (firstByte < 0) break
                if (firstByte == '$'.code) {
                    val ch = input.read()
                    val hi = input.read()
                    val lo = input.read()
                    if (ch < 0 || hi < 0 || lo < 0) break
                    val skipLen = (hi shl 8) or lo
                    var skipped = 0
                    while (skipped < skipLen) {
                        val n = input.skip((skipLen - skipped).toLong()).toInt()
                        if (n <= 0) {
                            if (input.read() < 0) break
                            skipped++
                        } else skipped += n
                    }
                    continue
                }
                input.reset()

                val reqLine = readAsciiLine(input) ?: break
                if (reqLine.isBlank()) continue
                val parts = reqLine.trim().split(WHITESPACE_RX)
                val method = parts.getOrNull(0)?.uppercase(Locale.US).orEmpty()
                val reqUrl = parts.getOrNull(1).orEmpty()
                val headers = LinkedHashMap<String, String>()
                while (true) {
                    val line = readAsciiLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase(Locale.US)] = line.substring(idx + 1).trim()
                    }
                }
                val contentLenRaw = headers["content-length"]?.trim()
                val contentLen = if (contentLenRaw.isNullOrEmpty()) 0L else (contentLenRaw.toLongOrNull() ?: Long.MAX_VALUE)
                if (contentLen > 65536L || contentLen < 0L) {
                    val cseqErr = headers["cseq"] ?: "1"
                    val errReply = "RTSP/1.0 413 Request Entity Too Large\r\nCSeq: $cseqErr\r\nConnection: close\r\n\r\n"
                    runCatching { sendRtspReply(cli, errReply) }
                    break
                }
                if (contentLen in 1L..65536L) {
                    val bodyLen = contentLen.toInt()
                    val body = ByteArray(bodyLen)
                    var read = 0
                    while (read < bodyLen) {
                        val n = input.read(body, read, bodyLen - read)
                        if (n < 0) break
                        read += n
                    }
                }

                val cseq = headers["cseq"] ?: "1"
                SessionTimeline.rx("RTSP_REQ", "$method $reqUrl CSeq=$cseq transport=${headers["transport"].orEmpty()}", connId)

                when (method) {
                    "OPTIONS" -> {
                        sendRtspReply(
                            cli,
                            "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nPublic: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER, TEARDOWN\r\n\r\n"
                        )
                    }
                    "DESCRIBE" -> {
                        val csdTimedOut = !runCatching { csdLatch.await(1_800L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
                        val sps = cachedSps
                        val pps = cachedPps
                        if (csdTimedOut || sps == null || pps == null) {
                            // L-20: never advertise the mismatched 720p fallback SPS/PPS for the
                            // actual up-to-1080p stream — reply 503 and let the client retry once
                            // the real encoder CSD is available.
                            sendRtspReply(cli, "RTSP/1.0 503 Service Unavailable\r\nCSeq: $cseq\r\nRetry-After: 1\r\n\r\n")
                            SessionTimeline.tx("RTSP_SDP", "CSD not ready - replied 503 Service Unavailable (Retry-After: 1)", connId)
                        } else {
                            val sdp = RtpH264Packetizer.buildSdp(advertisedIp, sps, pps, activeWidth, activeHeight, activeFps)
                            val base = "rtsp://${com.entropic.cast.probe.hostHeader(advertisedIp, boundPort)}/live/"
                            val sdpBytes = sdp.toByteArray(Charsets.UTF_8)
                            val reply = "RTSP/1.0 200 OK\r\n" +
                                "CSeq: $cseq\r\n" +
                                "Content-Base: $base\r\n" +
                                "Content-Type: application/sdp\r\n" +
                                "Content-Length: ${sdpBytes.size}\r\n\r\n" +
                                sdp
                            sendRtspReply(cli, reply)
                            SessionTimeline.tx("RTSP_SDP", "Sent SDP (${sdpBytes.size}B, realCsd=${cachedSps != null})", connId)
                        }
                    }
                    "SETUP" -> {
                        val tr = RtpH264Packetizer.parseRtspTransport(headers["transport"].orEmpty())
                        val ssrcHex = "%08X".format(Locale.US, cli.ssrc)
                        val transportReply = if (tr.isTcpInterleaved) {
                            runCatching { cli.udpRtpSocket?.close() }
                            runCatching { cli.udpRtcpSocket?.close() }
                            cli.udpRtpSocket = null
                            cli.udpRtcpSocket = null
                            cli.isTcpInterleaved = true
                            cli.rtpChannel = tr.interleavedRtpChannel
                            cli.rtcpChannel = tr.interleavedRtcpChannel
                            "RTP/AVP/TCP;unicast;interleaved=${cli.rtpChannel}-${cli.rtcpChannel};ssrc=$ssrcHex"
                        } else {
                            if (tr.clientRtpPort !in 1..65535) {
                                val errReply = "RTSP/1.0 461 Unsupported Transport\r\nCSeq: $cseq\r\n\r\n"
                                sendRtspReply(cli, errReply)
                                continue
                            }
                            cli.isTcpInterleaved = false
                            cli.clientRtpPort = tr.clientRtpPort
                            cli.clientRtcpPort = tr.clientRtcpPort
                            // R6: a re-SETUP (resume after pause, redirect) replaces the
                            // previous UDP pair — the old pair leaked for the session's
                            // lifetime (closeQuietly only ever saw the latest pair).
                            // R7-LM1: ASSIGN the new pair BEFORE closing the old one. The
                            // old close-first order left a window in which the TX loop
                            // could read the still-assigned OLD (already closed) socket
                            // and its send() failure was indistinguishable from client
                            // death — killing the whole session on a benign re-SETUP.
                            // Assign-first guarantees the field never holds a closed
                            // socket, so the TX catch can detect the swap by identity.
                            val rtpSock = DatagramSocket()
                            val rtcpSock = try {
                                DatagramSocket()
                            } catch (t: Throwable) {
                                runCatching { rtpSock.close() }
                                throw t
                            }
                            val oldRtp = cli.udpRtpSocket
                            val oldRtcp = cli.udpRtcpSocket
                            cli.udpRtpSocket = rtpSock
                            cli.udpRtcpSocket = rtcpSock
                            runCatching { oldRtp?.close() }
                            runCatching { oldRtcp?.close() }
                            "RTP/AVP;unicast;client_port=${tr.clientRtpPort}-${tr.clientRtcpPort};server_port=${rtpSock.localPort}-${rtcpSock.localPort};ssrc=$ssrcHex"
                        }
                        if (cli !in clients) clients += cli
                        // L-19: socket read timeout is 30s — advertise 25 so keepalives paced at
                        // timeout/2 (~12.5s) land well inside the deadline instead of exactly on it.
                        val reply = "RTSP/1.0 200 OK\r\n" +
                            "CSeq: $cseq\r\n" +
                            "Transport: $transportReply\r\n" +
                            "Session: ${cli.sessionId};timeout=25\r\n\r\n"
                        sendRtspReply(cli, reply)
                        SessionTimeline.tx("RTSP_SETUP", transportReply, connId)
                    }
                    "PLAY" -> {
                        cli.waitingFirstIdr = true
                        cli.playing = true
                        cli.firstRtpTsSent = -1L
                        cli.firstSeqSent = -1
                        clientPlayCounter.incrementAndGet()
                        requestSyncFrame()
                        // L-18: RTP-Info (RFC 2326 §12.33) must carry the timestamp/seq of the
                        // first packet actually dispatched after this PLAY (the post-IDR-wait AU),
                        // not the random base — wait briefly for the requested IDR to go out.
                        // R6: the wait is bounded to 600ms (was 2s) and RTP-Info is OPTIONAL
                        // per RFC 2326 — while blocked here, this connection's keepalives,
                        // TEARDOWN, and interleaved RTCP ($ frames) were all unprocessed, and
                        // a strict player with a short PLAY timeout could abort. The IDR
                        // typically lands within one frame period (<=33ms @30fps) plus
                        // dispatch; if it has not arrived in 600ms the reply omits RTP-Info
                        // (players sync from the RTP timestamps themselves).
                        val playDeadlineMs = SystemClock.elapsedRealtime() + 600L
                        while (cli.firstRtpTsSent < 0L && SystemClock.elapsedRealtime() < playDeadlineMs &&
                            running.get() && gen.get() == myGen && !sock.isClosed
                        ) {
                            runCatching { Thread.sleep(20L) }
                        }
                        val trackUrl = "rtsp://${com.entropic.cast.probe.hostHeader(advertisedIp, boundPort)}/live/trackID=0"
                        val reply = if (cli.firstRtpTsSent >= 0L) {
                            "RTSP/1.0 200 OK\r\n" +
                                "CSeq: $cseq\r\n" +
                                "Session: ${cli.sessionId}\r\n" +
                                "Range: npt=0.000-\r\n" +
                                "RTP-Info: url=$trackUrl;seq=${cli.firstSeqSent};rtptime=${cli.firstRtpTsSent}\r\n\r\n"
                        } else {
                            SessionTimeline.state("RTSP_PLAY", "first IDR not dispatched within 600ms — replying without RTP-Info (optional per RFC 2326 §12.33)", connId)
                            "RTSP/1.0 200 OK\r\n" +
                                "CSeq: $cseq\r\n" +
                                "Session: ${cli.sessionId}\r\n" +
                                "Range: npt=0.000-\r\n\r\n"
                        }
                        sendRtspReply(cli, reply)
                        SessionTimeline.state(
                            "RTSP_PLAY",
                            "Streaming ${if (cli.isTcpInterleaved) "TCP" else "UDP"} RTP/H.264 to $remoteIp (seq=${cli.firstSeqSent} rtptime=${cli.firstRtpTsSent})",
                            connId
                        )
                        log(
                            ProbeLevel.OK,
                            "RTSP_SRV",
                            "Receiver PLAYING real-time RTSP/H.264 (${if (cli.isTcpInterleaved) "TCP interleaved" else "UDP :${cli.clientRtpPort}"})"
                        )
                    }
                    "GET_PARAMETER" -> {
                        sendRtspReply(cli, "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nSession: ${cli.sessionId}\r\n\r\n")
                    }
                    "TEARDOWN" -> {
                        cli.playing = false
                        sendRtspReply(cli, "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\nSession: ${cli.sessionId}\r\n\r\n")
                        break
                    }
                    else -> {
                        sendRtspReply(cli, "RTSP/1.0 501 Not Implemented\r\nCSeq: $cseq\r\n\r\n")
                    }
                }
            }
        } catch (t: Throwable) {
            if (running.get() && gen.get() == myGen) {
                SessionTimeline.state("RTSP_CONN", "Client closed ($remoteIp): ${t.message}", connId)
            }
        } finally {
            clients.remove(cli)
            cli.closeQuietly()
            SessionTimeline.state("RTSP_CONN", "CLOSE remote=$remoteIp", connId)
        }
    }

    private fun sendRtspReply(cli: RtspClientSession, text: String) {
        synchronized(cli.writeLock) {
            cli.tcpOut.write(text.toByteArray(Charsets.UTF_8))
            cli.tcpOut.flush()
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder(128)
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            if (sb.length < 4096) sb.append(b.toChar())
        }
    }

    private fun log(level: ProbeLevel, tag: String, msg: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))
    }

    companion object {
        private val WHITESPACE_RX = Regex("\\s+")
    }
}
