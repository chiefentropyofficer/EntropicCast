package com.entropic.cast.stream

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.wifi.WifiManager
import com.entropic.cast.capture.ScreenCaptureHub
import com.entropic.cast.conduit.CastPipelineIR
import com.entropic.cast.conduit.RangePolicy
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.CastProbeEngine
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Local HTTP stream server serving live screen-capture & test-pattern streams
 * for HLS (/live.m3u8), Legacy Sized MPEG-TS (/stream.ts), and Endless Live MPEG-TS (/live.ts).
 */
class TestStreamServer(
    private val context: Context,
    /**
     * R6 (audit H-3 discipline): the active Wi-Fi network every diagnostic lane that
     * lives inside this server (DLNA GENA/SOAP monitor, audit SOAP polls) must pin its
     * sockets and HTTP fetches to — mirrors the provider already plumbed into the
     * scanner/probe/Roku lanes. Default `{ null }` = default-route fallback.
     */
    private val wifiNetworkProvider: () -> android.net.Network? = { null },
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val executor = ThreadPoolExecutor(
        4, 24, 30L, TimeUnit.SECONDS, SynchronousQueue(),
        { r -> Thread(r, "cast-http-worker").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
    private val lifecycleLock = Any()
    private val tsHandoffLock = ReentrantLock()
    private val tsHandoffCond = tsHandoffLock.newCondition()
    // C-1/H-2/Low-7: the monotonic lease hands the stop authorization to whichever session
    // started OR REUSED the server last; the epoch guards only the accept-loop/bind-thread
    // identity, so a same-port lease handoff never disturbs the running listener.
    private val serverLease = ServerLease()
    private val serverEpoch = AtomicLong(0)
    private val running = AtomicBoolean(false)
    private val tsEncoderBusy = AtomicBoolean(false)
    private val clientFetchCount = AtomicLong(0L)
    private val activeClientSockets = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()

    @Volatile private var activeTsSocket: Socket? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var bindLatch: CountDownLatch? = null
    @Volatile private var activePipelineIr: CastPipelineIR? = null
    @Volatile private var activeCaptureHub: ScreenCaptureHub? = null
    @Volatile var localPort: Int = 8088
        private set

    private val frameSeq = AtomicLong(0)

    private val hls = HlsStreamProducer(
        executor = executor,
        isServerRunning = { running.get() },
        onLog = onLog
    )

    private val rtspServer = RtspH264LiveServer(
        drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
        onLog = onLog
    )

    private val dlna = DlnaControl(
        executor = executor,
        isServerRunning = { running.get() || rtspServer.isRunning() },
        wifiNetwork = { activeWifiNetwork() },
        ensureServerRunning = { desiredPort ->
            if (running.get() && localPort != desiredPort) stopServer()
            // C-1 + R3-C1: always (re)enter startServer — same-port reuse atomically hands
            // the lease to this session, and the generation is captured AT acquire time
            // (returned by startServer). Never re-read currentGen() after a latch await:
            // a preemption landing during the await would hand back the successor's token.
            val startGen = startServer(desiredPort).second
            val latch = bindLatch
            if (latch != null) {
                runCatching { latch.await(2_000, TimeUnit.MILLISECONDS) }
            }
            startGen
        },
        stopServerIfGen = { gen -> stopServerIfGen(gen) },
        acquireServerGen = { acquireServerGen() },
        getLocalPort = { localPort },
        getLocalIpForTarget = { target -> getLocalIpAddressForTarget(target) },
        getClientFetchCount = { clientFetchCount.get() },
        hls = hls,
        onLog = onLog,
        refreshAvTransportUrl = { target ->
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) CastProbeEngine.refreshAvTransportControlUrl(wm, target, onLog) else null
        },
        startRtspServer = { ip, port, videoPlan, capHub ->
            rtspServer.start(ip, port, videoPlan, capHub)
        },
        stopRtspIfGen = { gen -> rtspServer.stopIfGen(gen) },
        getRtspClientConnectCount = { rtspServer.clientConnectCount() }
    )

    fun isRunning(): Boolean = running.get() || rtspServer.isRunning()

    /** R6: the Wi-Fi network for diagnostic lanes that must not route through a VPN (H-3). */
    fun activeWifiNetwork(): android.net.Network? = runCatching { wifiNetworkProvider() }.getOrNull()

    fun drawTestPattern(canvas: Canvas, width: Int, height: Int, seq: Long, paint: Paint) {
        hls.drawLiveTestPattern(canvas, width, height, seq, paint)
    }

    fun startServer(port: Int = 8088): Pair<String, Long> {
        val myGen: Long
        val myEpoch: Long
        val myLatch: CountDownLatch?
        val reuse: Boolean
        synchronized(lifecycleLock) {
            if (running.get() && localPort == port) {
                // C-1: a caller REUSING the already-running same-port server must still
                // atomically bump the lease — the preempting session now owns a strictly
                // newer generation than the session it preempted, so that session's
                // deferred stopServerIfGen(oldGen) no-ops instead of killing this
                // still-running server out from under the live cast. The accept loop and
                // bind latch are untouched (a reuser may await an in-flight bind).
                //
                // R3-C1: the acquired generation is RETURNED to the caller — callers must
                // never re-read currentGen() after this returns, because a multi-second
                // prepare (HLS live-start warm-up, bind-latch await) can span a further
                // preemption, and a late read captures the SUCCESSOR's token.
                //
                // R3-M4: taking over the lease also stops the previous holder's HLS
                // producer — otherwise the preempted session's segmenter (and its
                // hardware encoder) keeps running for the entire new cast on the
                // inherited lease.
                myGen = serverLease.acquire()
                myEpoch = -1L
                myLatch = null
                reuse = true
            } else {
                running.set(true)
                myGen = serverLease.acquire()
                myEpoch = serverEpoch.incrementAndGet()
                myLatch = CountDownLatch(1)
                bindLatch = myLatch
                localPort = port
                reuse = false
            }
            // R4-2: the takeover reset runs INSIDE the lock. reset() is fast local work
            // (flag flips + list clear under hls.startLock) and the lock order here is
            // one-way (lifecycleLock -> hls.startLock, the same order
            // stopServerUnderLifecycleLock already uses for hls.stop()). With the reset
            // outside the lock, a reuser descheduled between monitorexit and reset could
            // resume AFTER a newer session's ensureStarted and kill its live producer —
            // the exact hazard class R3-M3 closed for hls.stop(), reintroduced by R3-M4.
            // Inside the lock, reset order == lease-acquisition order, so the newest
            // generation always resets last.
            hls.reset()
        }
        if (reuse) {
            return getLocalIpAddress() to myGen
        }
        // Fresh path only — the reuse path publishes no latch. The fallback dummy is
        // unreachable (the fresh branch always assigns a real latch) but keeps the
        // captured val non-null for the executor lambda below.
        val latch = myLatch ?: CountDownLatch(0)
        runCatching {
            executor.execute {
                var ss: ServerSocket? = null
                try {
                    val bound = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(port))
                    }
                    ss = bound
                    synchronized(lifecycleLock) {
                        if (serverEpoch.get() != myEpoch) {
                            runCatching { bound.close() }
                            return@execute
                        }
                        serverSocket = bound
                    }
                    latch.countDown()
                    log(ProbeLevel.OK, "HTTP_SRV", "Stream server listening on port $localPort")
                    while (running.get() && serverEpoch.get() == myEpoch) {
                        val client = runCatching { bound.accept() }.getOrNull() ?: break
                        val dispatched = runCatching {
                            executor.execute { handleClient(client) }
                        }.isSuccess
                        if (!dispatched) {
                            runCatching { client.close() }
                        }
                    }
                } catch (t: Throwable) {
                    if (running.get() && serverEpoch.get() == myEpoch) {
                        SessionTimeline.err("HTTP_SRV", "Server error", t)
                        log(ProbeLevel.FAIL, "HTTP_SRV", "Server error: ${t.message}")
                    }
                } finally {
                    latch.countDown()
                    runCatching { ss?.close() }
                    synchronized(lifecycleLock) {
                        if (serverEpoch.get() == myEpoch) {
                            running.set(false)
                            serverSocket = null
                        }
                    }
                }
            }
        }.onFailure { t ->
            latch.countDown()
            synchronized(lifecycleLock) {
                if (serverEpoch.get() == myEpoch) {
                    running.set(false)
                    serverSocket = null
                }
            }
            log(ProbeLevel.FAIL, "HTTP_SRV", "Failed to start server: ${t.message}")
        }
        return getLocalIpAddress() to myGen
    }

    /**
     * Hands the HTTP server lease to the calling session WITHOUT starting or disturbing
     * the server (H-2: DLNA-RTSP sessions take it over before starting the :8554 listener
     * so a preempted HTTP session's deferred stopServerIfGen no-ops, and their own
     * deferred stop still owns the HTTP server lifecycle they inherited).
     */
    fun acquireServerGen(): Long = synchronized(lifecycleLock) { serverLease.acquire() }

    /** Stops the RTSP listener + hardware encoder iff [gen] is still its current generation (H-2). */
    fun stopRtspIfGen(gen: Long) {
        rtspServer.stopIfGen(gen)
    }

    fun stopDlnaMonitoringOnly() {
        dlna.stopMonitoring()
    }

    fun sendDlnaStopSync(
        targetHost: String,
        targetPort: Int = 60099,
        controlUrlOverride: String? = null,
        bumpGen: Boolean = true
    ) = dlna.sendDlnaStopSync(targetHost, targetPort, controlUrlOverride, bumpGen)

    fun stopServerIfGen(expectedGen: Long) {
        // Low-7/C-1: the generation check and the stop's lifecycle transition are ONE
        // atomic lifecycleLock section — no window in which a concurrent start installs a
        // fresh server that this stale check then kills.
        stopServerUnderLifecycleLock { serverLease.invalidateIfCurrent(expectedGen) }
    }

    fun stopServer() {
        stopServerUnderLifecycleLock { serverLease.acquire(); true }
    }

    private fun stopServerUnderLifecycleLock(decideUnderLock: () -> Boolean) {
        val wasRunning: Boolean
        synchronized(lifecycleLock) {
            if (!decideUnderLock()) return
            wasRunning = running.getAndSet(false)
            val ss = serverSocket
            serverSocket = null
            serverEpoch.incrementAndGet()
            bindLatch?.countDown()
            // R3-M3: the whole teardown runs INSIDE the lifecycle lock. Previously the
            // heavy parts ran after releasing it, so a concurrent fresh startServer could
            // install a new producer/socket and then be killed by this stop's hls.stop()
            // landing last (dead playlist 503s forever), or hit a BindException against
            // the not-yet-closed old ServerSocket. Everything below is fast local work
            // (flag flips, socket closes) except dlna.stopMonitoring()'s bounded
            // UNSUBSCRIBE — a rare, once-per-stop cost that startServer may briefly wait
            // for. Lock order is one-way (lifecycleLock -> tsHandoffLock); no path takes
            // them in the opposite order.
            hls.stop()
            rtspServer.stop()
            dlna.stopMonitoring()
            activePipelineIr = null
            activeCaptureHub = null
            runCatching { ss?.close() }
            val clients = activeClientSockets.toList()
            activeClientSockets.clear()
            for (c in clients) runCatching { c.close() }
            tsHandoffLock.withLock {
                activeTsSocket = null
                tsHandoffCond.signalAll()
            }
        }
        if (wasRunning) {
            log(ProbeLevel.INFO, "HTTP_SRV", "Stream server stopped")
        }
    }

    fun shutdown() {
        stopServer()
        dlna.shutdown()
        executor.shutdownNow()
    }

    fun sendDlnaStop(targetHost: String, targetPort: Int = 60099, controlUrlOverride: String? = null) =
        dlna.sendDlnaStop(targetHost, targetPort, controlUrlOverride)

    /** Starts the local HTTP/WS server for Browser mirroring (/direct, /cast, /live.mjpeg) and returns `(url, serverGen)`. */
    fun prepareBrowserMseServer(ir: CastPipelineIR, captureHub: ScreenCaptureHub?): Pair<String, Long>? {
        val phoneIp = getLocalIpAddressForTarget(ir.link.targetHost)
        if (phoneIp.isBlank()) return null
        val desiredPort = ir.send.httpPort
        if (running.get() && localPort != desiredPort) stopServer()
        // C-1 + R3-C1: always (re)enter startServer — same-port reuse atomically hands the
        // lease to this session; the gen is captured AT acquire time (returned by
        // startServer) and is what this session's deferred stopServerIfGen will use, so a
        // preemption during the latch await below can no longer make us capture the
        // successor's token.
        val startGen = startServer(desiredPort).second
        bindLatch?.let { runCatching { it.await(2_000, TimeUnit.MILLISECONDS) } }
        if (!running.get() || serverLease.currentGen() != startGen) return null
        activePipelineIr = ir
        activeCaptureHub = captureHub
        val path = ir.pack.streamPath.takeIf { it == "/direct" || it == "/cast" || it == "/live.mjpeg" } ?: "/direct"
        val url = "http://${com.entropic.cast.probe.hostHeader(phoneIp, localPort)}$path"
        return url to startGen
    }

    /** Starts the local HTTP server + HLS segmenter for Cast v2 (CC1AD845) / Roku ECP and returns `(streamUrl, serverGen)`. */
    fun prepareMediaPullServer(ir: CastPipelineIR, captureHub: ScreenCaptureHub?): Pair<String, Long>? {
        val phoneIp = getLocalIpAddressForTarget(ir.link.targetHost)
        if (phoneIp.isBlank()) return null
        val desiredPort = ir.send.httpPort
        if (running.get() && localPort != desiredPort) stopServer()
        // C-1 + R3-C1: always (re)enter startServer — same-port reuse atomically hands the
        // lease to this session; the gen is captured AT acquire time (returned by
        // startServer), BEFORE the multi-second HLS live-start warm-up below. A
        // preemption landing during that warm-up leaves our token stale, so our cleanup
        // no-ops instead of capturing the successor's token and killing its server.
        val startGen = startServer(desiredPort).second
        bindLatch?.let { runCatching { it.await(2_000, TimeUnit.MILLISECONDS) } }
        if (!running.get() || serverLease.currentGen() != startGen) return null
        activePipelineIr = ir
        activeCaptureHub = captureHub
        if (ir.pack.container == com.entropic.cast.conduit.PackContainer.HLS_LIVE) {
            hls.ensureStarted(
                videoPlan = ir.video,
                segmentDurationSec = ir.pack.hlsSegmentSec,
                startSegments = ir.pack.hlsStartSegments,
                windowSize = ir.pack.hlsWindowSize,
                captureHub = captureHub
            )
            hls.waitForLiveStartWindow()
            if (!running.get() || serverLease.currentGen() != startGen) return null
        }
        val path = ir.pack.streamPath.ifBlank { "/live.m3u8" }
        return "http://${com.entropic.cast.probe.hostHeader(phoneIp, localPort)}$path" to startGen
    }

    fun pushPipelineCast(
        ir: CastPipelineIR,
        captureHub: ScreenCaptureHub?,
        onServerGenOwned: ((Long) -> Unit)? = null,
        onRtspGenOwned: ((Long) -> Unit)? = null,
        onDone: (Boolean, String) -> Unit
    ) {
        activePipelineIr = ir
        activeCaptureHub = captureHub
        dlna.pushPipelineCast(ir, captureHub, onServerGenOwned, onRtspGenOwned, onDone)
    }

    fun pushDlnaTestCast(
        targetHost: String,
        targetPort: Int = 60099,
        mode: String = "hls",
        controlUrlOverride: String? = null,
        onServerGenOwned: ((Long) -> Unit)? = null,
        onDone: (Boolean, String) -> Unit
    ) {
        activePipelineIr = null
        activeCaptureHub = null
        dlna.pushDlnaTestCast(targetHost, targetPort, mode, controlUrlOverride, onServerGenOwned, onDone)
    }

    private fun readAsciiLine(input: java.io.InputStream): String? {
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

    private fun handleClient(client: Socket) {
        val connId = SessionTimeline.nextConnId()
        val remote = client.inetAddress?.hostAddress ?: "unknown"
        val srcPort = client.port
        SessionTimeline.state("HTTP_CONN", "OPEN remote=$remote srcPort=$srcPort", connId)
        try {
            client.use { sock ->
                sock.soTimeout = 8000
                sock.tcpNoDelay = true
                val input = java.io.BufferedInputStream(sock.getInputStream(), 4096)
                val reqLine = readAsciiLine(input) ?: return
                val parts = reqLine.trim().split(WHITESPACE_RX)
                val method = parts.getOrNull(0)?.uppercase(Locale.ROOT).orEmpty()
                val rawTarget = parts.getOrNull(1).orEmpty()
                // Low-8: RFC 7230 §5.3.2 absolute-form request targets (some UPnP stacks
                // emit "GET http://host:8088/live.ts HTTP/1.1") — strip scheme+authority
                // and keep path+query; origin-form targets pass through untouched.
                val normalizedTarget = if (rawTarget.startsWith("http://", ignoreCase = true) ||
                    rawTarget.startsWith("https://", ignoreCase = true)
                ) {
                    val afterAuthority = rawTarget.substringAfter("://").substringAfter('/', "")
                    "/$afterAuthority"
                } else {
                    rawTarget
                }
                val path = normalizedTarget.substringBefore('?')
                val isHead = method == "HEAD"
                clientFetchCount.incrementAndGet()
                log(ProbeLevel.OK, "HTTP_SRV", "Client $remote:$srcPort requested: $reqLine")
                var rangeStart = -1L
                var rangeEnd = -1L
                var suffixRangeLen = -1L
                var wsKey = ""
                var wsVersion = ""
                var isWsUpgrade = false
                var isConnectionUpgrade = false
                val headers = StringBuilder()
                while (true) {
                    val x = readAsciiLine(input) ?: break
                    if (x.isEmpty()) break
                    headers.append(x).append(" | ")
                    if (x.startsWith("Range:", ignoreCase = true)) {
                        val rangeValue = x.substringAfter(':').trim()
                        // R5-8: reset ALL range state on entry to EVERY Range header, so
                        // successive headers cannot leave mixed state. The old per-branch
                        // clears (R3-Low2 multi, R4-14 unparseable) missed the two parseable
                        // branches: `Range: bytes=5-99` then `Range: bytes=-500` kept the
                        // stale byte start (416 on a live stream), and `Range: bytes=-500`
                        // then `Range: bytes=100000-` kept the stale suffix — which is
                        // checked FIRST at serving and hijacked the resume into a bogus 206
                        // synthetic EOF tail.
                        rangeStart = -1L
                        rangeEnd = -1L
                        suffixRangeLen = -1L
                        if (rangeValue.contains(',')) {
                            // Low-9: multi-range requests are not supported — ignore the
                            // Range entirely and answer 200 full (RFC 7233-lenient).
                            // R3-Low2: "ignore" now also means the entry reset above, so
                            // `Range: bytes=5-99` followed by a multi-Range header cannot
                            // be served as a stale resume from byte 5.
                        } else {
                            val m = RANGE_START_RX.find(rangeValue)
                            val suffix = RANGE_SUFFIX_RX.find(rangeValue)
                            if (m != null) {
                                rangeStart = m.groupValues[1].toLongOrNull() ?: -1L
                                rangeEnd = m.groupValues.getOrNull(2)?.takeIf { it.isNotEmpty() }?.toLongOrNull() ?: -1L
                            } else if (suffix != null) {
                                // Low-9: suffix range `bytes=-N` — served as a 206 synthetic
                                // tail slice when the declared length is known and N fits the
                                // synthetic-tail window; otherwise ignored (200 full).
                                suffixRangeLen = suffix.groupValues[1].toLongOrNull() ?: -1L
                            } else {
                                // R4-14: an unparseable single-Range header (no comma, matches
                                // neither regex) leaves the entry reset in place — the
                                // sibling hole of R3-Low2 stays closed.
                            }
                        }
                    } else if (x.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                        wsKey = x.substringAfter(':').trim()
                    } else if (x.startsWith("Sec-WebSocket-Version:", ignoreCase = true)) {
                        wsVersion = x.substringAfter(':').trim()
                    } else if (x.startsWith("Upgrade:", ignoreCase = true) && x.contains("websocket", ignoreCase = true)) {
                        isWsUpgrade = true
                    } else if (x.startsWith("Connection:", ignoreCase = true) &&
                        x.substringAfter(':').split(',').any { it.trim().equals("upgrade", ignoreCase = true) }
                    ) {
                        // R6: RFC 6455 §4.2.1 requires BOTH `Upgrade: websocket` AND a
                        // `Connection` header carrying the `Upgrade` token — the old gate
                        // checked only the Upgrade header.
                        isConnectionUpgrade = true
                    }
                    log(ProbeLevel.INFO, "HTTP_HDR", x)
                }
                SessionTimeline.rx("HTTP_REQ", "remote=$remote srcPort=$srcPort req=[$reqLine] headers=[$headers]", connId)
                val out = sock.getOutputStream()
                if (method == "OPTIONS") {
                    val corsResp = "HTTP/1.1 204 No Content\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                        "Access-Control-Allow-Headers: Range, Origin, Accept, Content-Type\r\n" +
                        "Access-Control-Max-Age: 86400\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(corsResp.toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                if (method != "GET" && method != "HEAD") {
                    out.write("HTTP/1.1 405 Method Not Allowed\r\nAllow: GET, HEAD, OPTIONS\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }
                val ir = activePipelineIr
                val capHub = activeCaptureHub
                when {
                    path == "/direct" || path == "/d" -> serveBrowserDirectPage(out, isHead)
                    path == "/live.mjpeg" -> {
                        if (!isHead && !acquireTsEncoderSlot(sock, "$remote:$srcPort", path, connId)) {
                            out.write("HTTP/1.1 503 Service Unavailable\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (!isHead) {
                            activeTsSocket = sock
                            activeClientSockets.add(sock)
                        }
                        try {
                            DirectFrameWsRunner.serveMjpeg(
                                sock = sock,
                                out = out,
                                isHeadOnly = isHead,
                                remote = "$remote:$srcPort",
                                connId = connId,
                                isServerRunning = { running.get() },
                                drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
                                onLog = onLog,
                                captureHub = capHub
                            )
                        } finally {
                            if (!isHead) {
                                activeClientSockets.remove(sock)
                                tsHandoffLock.withLock {
                                    if (activeTsSocket === sock) activeTsSocket = null
                                    tsEncoderBusy.set(false)
                                    tsHandoffCond.signalAll()
                                }
                            }
                        }
                    }
                    path == "/ws/direct" -> {
                        if (!isWsUpgrade || !isConnectionUpgrade || wsKey.isBlank()) {
                            out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (wsVersion.isNotBlank() && wsVersion != "13") {
                            // RFC 6455 §4.2.1: only version 13 is supported — decline older draft
                            // clients with 426 + the supported version instead of upgrading.
                            out.write("HTTP/1.1 426 Upgrade Required\r\nSec-WebSocket-Version: 13\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (!acquireTsEncoderSlot(sock, "$remote:$srcPort", path, connId)) {
                            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nRetry-After: 1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        activeTsSocket = sock
                        activeClientSockets.add(sock)
                        try {
                            DirectFrameWsRunner.serve(
                                sock = sock,
                                input = input,
                                out = out,
                                secWebSocketKey = wsKey,
                                remote = "$remote:$srcPort",
                                connId = connId,
                                isServerRunning = { running.get() },
                                drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
                                onLog = onLog,
                                videoPlan = ir?.video,
                                captureHub = capHub
                            )
                        } finally {
                            activeClientSockets.remove(sock)
                            tsHandoffLock.withLock {
                                if (activeTsSocket === sock) activeTsSocket = null
                                tsEncoderBusy.set(false)
                                tsHandoffCond.signalAll()
                            }
                        }
                    }
                    path == "/cast" -> serveBrowserMsePage(out, isHead)
                    path == "/ws/cast" -> {
                        if (!isWsUpgrade || !isConnectionUpgrade || wsKey.isBlank()) {
                            out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (wsVersion.isNotBlank() && wsVersion != "13") {
                            // RFC 6455 §4.2.1: only version 13 is supported — decline older draft
                            // clients with 426 + the supported version instead of upgrading.
                            out.write("HTTP/1.1 426 Upgrade Required\r\nSec-WebSocket-Version: 13\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (!acquireTsEncoderSlot(sock, "$remote:$srcPort", path, connId)) {
                            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nRetry-After: 1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        activeTsSocket = sock
                        activeClientSockets.add(sock)
                        try {
                            Fmp4WsStreamRunner.serve(
                                sock = sock,
                                input = input,
                                out = out,
                                secWebSocketKey = wsKey,
                                remote = "$remote:$srcPort",
                                connId = connId,
                                isServerRunning = { running.get() },
                                drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
                                onLog = onLog,
                                videoPlan = ir?.video,
                                captureHub = capHub
                            )
                        } finally {
                            activeClientSockets.remove(sock)
                            tsHandoffLock.withLock {
                                if (activeTsSocket === sock) activeTsSocket = null
                                tsEncoderBusy.set(false)
                                tsHandoffCond.signalAll()
                            }
                        }
                    }
                    path == "/live.mp4" -> {
                        if (!isHead && !acquireTsEncoderSlot(sock, "$remote:$srcPort", path, connId)) {
                            out.write("HTTP/1.1 503 Service Unavailable\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (!isHead) {
                            activeTsSocket = sock
                            activeClientSockets.add(sock)
                        }
                        try {
                            LiveFmp4HttpRunner.serve(
                                sock = sock,
                                out = out,
                                isHeadOnly = isHead,
                                remote = "$remote:$srcPort",
                                connId = connId,
                                isServerRunning = { running.get() },
                                drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
                                onLog = onLog,
                                videoPlan = ir?.video,
                                captureHub = capHub
                            )
                        } finally {
                            if (!isHead) {
                                activeClientSockets.remove(sock)
                                tsHandoffLock.withLock {
                                    if (activeTsSocket === sock) activeTsSocket = null
                                    tsEncoderBusy.set(false)
                                    tsHandoffCond.signalAll()
                                }
                            }
                        }
                    }
                    path == "/live.m3u8" -> hls.servePlaylist(out, connId, isHead)
                    path.startsWith("/segment_") -> hls.serveSegment(path, out, isHead, connId)
                    path == MuxProfile.MPEG_TS.streamPath || path == MuxProfile.MPEG_TS_LIVE.streamPath -> {
                        val profile = when {
                            ir?.pack?.muxProfile != null && ir.pack.streamPath == path -> ir.pack.muxProfile
                            path == MuxProfile.MPEG_TS_LIVE.streamPath -> MuxProfile.MPEG_TS_LIVE
                            else -> MuxProfile.MPEG_TS
                        }
                        val declaredLen = profile.declaredContentLengthBytes
                        if (suffixRangeLen > 0L && declaredLen != null &&
                            suffixRangeLen <= declaredLen && suffixRangeLen <= MAX_SYNTHETIC_TAIL_BYTES
                        ) {
                            // Low-9: suffix Range `bytes=-N` with a known declared length and N
                            // inside the synthetic-tail window — serve the 206 slice
                            // [declaredLen-N, declaredLen). Otherwise the Range is ignored
                            // (200 full, RFC 7233-lenient).
                            serveSyntheticTsRange(
                                out = out,
                                isHead = isHead,
                                rangeStart = declaredLen - suffixRangeLen,
                                effectiveEnd = declaredLen - 1L,
                                declaredLen = declaredLen,
                                path = path,
                                remote = remote,
                                srcPort = srcPort,
                                connId = connId
                            )
                            return
                        }
                        if (rangeStart > 0L) {
                            // Android Stagefright (TV-KD2) & Android 4.1 NuPlayer (Andowl) unconditionally probe
                            // the last 188KB-512KB of sized /stream.ts to calculate duration; serve a fast
                            // synthetic 206 tail with PAT/PMT/1h PCR so they start live playback instead of looping 416.
                            val isTailDurationProbe = declaredLen != null &&
                                rangeStart < declaredLen &&
                                (declaredLen - rangeStart) <= MAX_SYNTHETIC_TAIL_BYTES
                            if (isTailDurationProbe && declaredLen != null) {
                                val effectiveEnd = if (rangeEnd >= rangeStart) {
                                    minOf(rangeEnd, declaredLen - 1L)
                                } else {
                                    declaredLen - 1L
                                }
                                serveSyntheticTsRange(
                                    out = out,
                                    isHead = isHead,
                                    rangeStart = rangeStart,
                                    effectiveEnd = effectiveEnd,
                                    declaredLen = declaredLen,
                                    path = path,
                                    remote = remote,
                                    srcPort = srcPort,
                                    connId = connId
                                )
                                return
                            }
                            val isSizedLiveResume = declaredLen != null && rangeStart < declaredLen
                            val rangePolicy = ir?.send?.rangePolicy ?: RangePolicy.REJECT_NONZERO_416
                            val outOfBounds = declaredLen != null && rangeStart >= declaredLen
                            if (outOfBounds || (!isSizedLiveResume && rangePolicy == RangePolicy.REJECT_NONZERO_416)) {
                                log(ProbeLevel.INFO, "MPEG_TS", "Rejected mid-stream/seek Range bytes=$rangeStart- from $remote:$srcPort with 416 (live non-seekable stream)")
                                val contentRange = declaredLen
                                    ?.let { "Content-Range: bytes */$it\r\n" }.orEmpty()
                                val resp = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                                    "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
                                    "Access-Control-Allow-Origin: *\r\n" +
                                    "Accept-Ranges: none\r\n" +
                                    contentRange +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                                SessionTimeline.tx("HTTP_RESP", "416 Range Not Satisfiable rangeStart=$rangeStart path=$path remote=$remote:$srcPort", connId)
                                out.write(resp.toByteArray(Charsets.US_ASCII))
                                out.flush()
                                return
                            }
                        }
                        if (!isHead && !acquireTsEncoderSlot(sock, "$remote:$srcPort", path, connId)) {
                            log(ProbeLevel.WARN, "MPEG_TS", "Rejecting concurrent $path request from $remote:$srcPort (encoder busy after handoff timeout)")
                            out.write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nRetry-After: 1\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            out.flush()
                            return
                        }
                        if (!isHead) {
                            activeTsSocket = sock
                            activeClientSockets.add(sock)
                        }
                        try {
                            val resumeOffset = if (declaredLen != null && rangeStart > 0L && rangeStart < declaredLen) {
                                rangeStart
                            } else {
                                0L
                            }
                            TsStreamRunner.serve(
                                sock = sock,
                                out = out,
                                isHeadOnly = isHead,
                                remote = "$remote:$srcPort",
                                connId = connId,
                                profile = profile,
                                isServerRunning = { running.get() },
                                drawPattern = { c, w, h, seq, p -> hls.drawLiveTestPattern(c, w, h, seq, p) },
                                onLog = onLog,
                                videoPlan = ir?.video,
                                captureHub = capHub,
                                rangeStart = resumeOffset
                            )
                        } finally {
                            if (!isHead) {
                                activeClientSockets.remove(sock)
                                tsHandoffLock.withLock {
                                    if (activeTsSocket === sock) activeTsSocket = null
                                    tsEncoderBusy.set(false)
                                    tsHandoffCond.signalAll()
                                }
                            }
                        }
                    }
                    path == "/photo.jpg" -> serveJpegPhoto(out, isHead)
                    else -> serveIndexPage(out, isHead)
                }
            }
        } catch (t: Throwable) {
            SessionTimeline.err("HTTP_CONN", "Error handling $remote:$srcPort", t, connId)
        } finally {
            SessionTimeline.state("HTTP_CONN", "CLOSE remote=$remote srcPort=$srcPort", connId)
        }
    }

    /**
     * Acquires the single live hardware encoder slot (shared across MPEG-TS and Browser MSE WS).
     * Many DLNA players (e.g. Android 4.1 Andowl, Samsung Tizen) close an initial probe GET
     * and immediately open the playback GET 10-40 ms later while the prior MediaCodec.release()
     * is still finishing. Supersedes any prior socket and waits up to 1.5s for clean handoff
     * instead of returning an immediate 503 storm.
     */
    private fun acquireTsEncoderSlot(newSock: Socket, remote: String, path: String, connId: Int): Boolean {
        if (tsEncoderBusy.compareAndSet(false, true)) return true
        SessionTimeline.state("MPEG_TS_HANDOFF", "Waiting for prior encoder handoff for $remote ($path)", connId)
        val deadlineMs = System.currentTimeMillis() + 1_500L
        tsHandoffLock.withLock {
            val prev = activeTsSocket
            if (prev != null && prev !== newSock) {
                runCatching { prev.close() }
            }
            while (running.get()) {
                if (tsEncoderBusy.compareAndSet(false, true)) {
                    SessionTimeline.state("MPEG_TS_HANDOFF", "Acquired encoder slot cleanly for $remote", connId)
                    return true
                }
                val rem = deadlineMs - System.currentTimeMillis()
                if (rem <= 0L) return false
                runCatching { tsHandoffCond.await(minOf(rem, 100L), TimeUnit.MILLISECONDS) }
            }
        }
        return false
    }

    /**
     * Serves a fast synthetic 206 Partial Content slice of the sized MPEG-TS stream
     * (PAT/PMT/1h PCR structure, no encoder spin-up) for Android Stagefright/NuPlayer
     * tail duration probes (Low-9: also suffix `bytes=-N` ranges).
     */
    private fun serveSyntheticTsRange(
        out: OutputStream,
        isHead: Boolean,
        rangeStart: Long,
        effectiveEnd: Long,
        declaredLen: Long,
        path: String,
        remote: String,
        srcPort: Int,
        connId: Int
    ) {
        val respLen = effectiveEnd - rangeStart + 1L
        val header = "HTTP/1.1 206 Partial Content\r\n" +
            "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
            "Content-Type: video/mp2t\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Content-Range: bytes $rangeStart-$effectiveEnd/$declaredLen\r\n" +
            "Content-Length: $respLen\r\n" +
            "TransferMode.dlna.org: Streaming\r\n" +
            "Connection: close\r\n\r\n"
        SessionTimeline.tx(
            "HTTP_RESP",
            "206 Synthetic Tail Probe range=$rangeStart-$effectiveEnd/$declaredLen len=$respLen path=$path remote=$remote:$srcPort",
            connId
        )
        log(
            ProbeLevel.OK,
            "MPEG_TS",
            "Served 206 synthetic duration tail ($respLen B @ bytes=$rangeStart-) to $remote:$srcPort"
        )
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHead) {
            MpegTsMuxer.writeSyntheticTailRange(out, rangeStart, effectiveEnd)
        } else {
            out.flush()
        }
    }

    private fun serveBrowserDirectPage(out: OutputStream, isHeadOnly: Boolean) {
        val bytes = BROWSER_DIRECT_HTML.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "ENTROPIC_DIRECT", "Served /direct zero-buffer receiver page (${bytes.size}B)")
    }

    private fun serveBrowserMsePage(out: OutputStream, isHeadOnly: Boolean) {
        val bytes = BROWSER_MSE_HTML.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/html; charset=utf-8\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(bytes)
        out.flush()
        log(ProbeLevel.OK, "BROWSER_MSE", "Served /cast MSE receiver page (${bytes.size}B)")
    }

    private fun serveJpegPhoto(out: OutputStream, isHeadOnly: Boolean) {
        val jpegBytes = generateTestFrameJpeg(frameSeq.incrementAndGet())
        val header = "HTTP/1.1 200 OK\r\n" +
            "Server: POSIX, UPnP/1.0, Intel MicroStack/1.0.2777\r\n" +
            "Content-Type: image/jpeg\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Content-Length: ${jpegBytes.size}\r\n" +
            "Accept-Ranges: bytes\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(jpegBytes)
        out.flush()
        log(ProbeLevel.OK, "DLNA_PHOTO", "Served photo.jpg (${jpegBytes.size}B)")
    }

    private fun generateTestFrameJpeg(seq: Long): ByteArray {
        val w = 1280; val h = 720
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        hls.drawLiveTestPattern(canvas, w, h, seq, paint)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun serveIndexPage(out: OutputStream, isHeadOnly: Boolean) {
        val html = "<html><body><h2>EntropicCast Stream Server</h2><p><a href='/direct'>EntropicDirect Zero-Buffer Mirror</a> · <a href='/cast'>Low-Lat MSE Mirror</a> · <a href='/live.m3u8'>HLS Playlist</a> · <a href='/live.ts'>Live TS</a></p></body></html>"
        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (!isHeadOnly) out.write(bytes)
        out.flush()
    }

    private fun isRfc1918(addr: ByteArray): Boolean {
        if (addr.size != 4) return false
        val b0 = addr[0].toInt() and 0xFF
        val b1 = addr[1].toInt() and 0xFF
        return b0 == 10 || (b0 == 172 && b1 in 16..31) || (b0 == 192 && b1 == 168)
    }

    private fun getLocalIpAddress(): String = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        for (intf in interfaces) {
            if (intf.isLoopback || !intf.isUp) continue
            for (addr in intf.inetAddresses) {
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address && isRfc1918(addr.address)) {
                    return@runCatching addr.hostAddress ?: continue
                }
            }
        }
        ""
    }.getOrDefault("")

    internal fun getLocalIpAddressForTarget(targetHost: String): String = runCatching {
        val target = InetAddress.getByName(targetHost).address
        if (target.size != 4) return@runCatching getLocalIpAddress()
        var fallback: String? = null
        val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        for (intf in interfaces) {
            if (intf.isLoopback || !intf.isUp) continue
            for (ia in intf.interfaceAddresses) {
                val a = ia.address ?: continue
                if (a !is java.net.Inet4Address || a.isLoopbackAddress || !isRfc1918(a.address)) continue
                val host = a.hostAddress ?: continue
                if (fallback == null) fallback = host
                val rawPrefix = ia.networkPrefixLength.toInt()
                val prefix = if (rawPrefix in 1..30) rawPrefix else 24
                if (sameSubnet(a.address, target, prefix)) return@runCatching host
            }
        }
        fallback ?: ""
    }.getOrDefault("")

    internal fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        if (a.size != 4 || b.size != 4 || prefix !in 1..32) return false
        val full = prefix / 8
        for (i in 0 until full) if (a[i] != b[i]) return false
        val rem = prefix % 8
        if (rem == 0) return true
        val mask = (0xFF shl (8 - rem)) and 0xFF
        return (a[full].toInt() and mask) == (b[full].toInt() and mask)
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private val WHITESPACE_RX = Regex("\\s+")
        private val RANGE_START_RX = Regex("bytes\\s*=\\s*(\\d+)\\s*-\\s*(\\d*)", RegexOption.IGNORE_CASE)

        // Low-9: RFC 7233 §2.1 suffix range `bytes=-N` (last N bytes).
        private val RANGE_SUFFIX_RX = Regex("bytes\\s*=\\s*-\\s*(\\d+)", RegexOption.IGNORE_CASE)
        private const val MAX_SYNTHETIC_TAIL_BYTES = 1_048_576L

        // Pure ES5 zero-buffer Canvas Paint-ACK receiver for EntropicDirect v2 (Tizen 4.0+ Chrome 56, Cast Chromium, webOS, VIDAA, all TV browsers).
        // Auto-negotiates WebP for crisp HD text & falls back to JPEG seamlessly; never touches <video>/MSE.
        private val BROWSER_DIRECT_HTML = """
<!doctype html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>EntropicDirect Mirror</title>
<style>
html,body{margin:0;padding:0;width:100vw;height:100vh;overflow:hidden;background:#000;color:#eceae4;font-family:monospace;}
#wrap{position:fixed;left:0;top:0;width:100vw;height:100vh;overflow:hidden;background:#000;}
canvas{position:fixed;left:50%;top:50%;-webkit-transform:translate(-50%,-50%);transform:translate(-50%,-50%);display:block;background:#000;image-rendering:auto;}
#st{position:fixed;left:18px;top:18px;padding:8px 12px;background:rgba(17,18,20,0.88);border:1px solid #e05a2b;font-size:16px;z-index:9;}
</style>
</head>
<body>
<div id="wrap"><canvas id="c" width="16" height="16"></canvas></div>
<div id="st">EntropicDirect: connecting...</div>
<script>
(function(){
  var c=document.getElementById('c');
  var ctx=c.getContext('2d');
  var st=document.getElementById('st');
  var ws=null,decoding=false,pendingFull=null,pendingTiles=[],firstPainted=false,hasWebp=false;
  var ackBuf=new Uint8Array(4);
  ackBuf[0]=0x41;
  function setSt(t,hide){st.textContent=t;st.style.display=hide?'none':'block';}
  function sendText(s){try{if(ws&&ws.readyState===1)ws.send(s);}catch(e){}}
  function sendAck(fid,decMs){
    try{
      if(!ws||ws.readyState!==1)return;
      ackBuf[1]=(fid>>8)&255;
      ackBuf[2]=fid&255;
      ackBuf[3]=decMs<0?0:(decMs>255?255:decMs);
      ws.send(ackBuf.buffer);
    }catch(e){}
  }
  function fitCanvas(w,h){
    if(w<=0||h<=0)return;
    if(c.width!==w||c.height!==h){
      c.width=w;
      c.height=h;
      pendingTiles=[];
    }
    var vw=window.innerWidth||1920,vh=window.innerHeight||1080;
    var sc=Math.min(vw/w,vh/h);
    c.style.width=Math.max(1,Math.round(w*sc))+'px';
    c.style.height=Math.max(1,Math.round(h*sc))+'px';
  }
  window.addEventListener('resize',function(){fitCanvas(c.width,c.height);});
  function probeWebp(cb){
    var img=new Image();
    img.onload=function(){hasWebp=(img.width>0&&img.height>0);cb();};
    img.onerror=function(){hasWebp=false;cb();};
    img.src='data:image/webp;base64,UklGRh4AAABXRUJQVlA4TBEAAAAvAAAAAAfQ//73v/+BiOh/AAA=';
  }
  function decodeJob(job){
    decoding=true;
    var t0=Date.now();
    var mime=(job.type===3||job.type===4)?'image/webp':'image/jpeg';
    var isFull=(job.type===1||job.type===3);
    var blob=new Blob([job.data],{type:mime});
    var url=URL.createObjectURL(blob);
    var img=new Image();
    img.onload=function(){
      var decMs=Date.now()-t0;
      var paint=function(){
        var nw=img.naturalWidth||img.width||job.w;
        var nh=img.naturalHeight||img.height||job.h;
        if(isFull){
          if(c.width!==nw||c.height!==nh){fitCanvas(nw,nh);}
          ctx.drawImage(img,0,0,nw,nh);
        }else if(job.x+nw<=c.width&&job.y+nh<=c.height){
          ctx.drawImage(img,job.x,job.y,nw,nh);
        }
        URL.revokeObjectURL(url);
        sendAck(job.fid,decMs);
        if(!firstPainted){
          firstPainted=true;
          setSt('',true);
          sendText('first_paint:'+nw+'x'+nh+' decMs='+decMs+' mime='+mime);
        }
        decoding=false;
        drainNext();
      };
      if(window.requestAnimationFrame){window.requestAnimationFrame(paint);}else{paint();}
    };
    img.onerror=function(){
      URL.revokeObjectURL(url);
      sendAck(job.fid,255);
      decoding=false;
      drainNext();
    };
    img.src=url;
  }
  function drainNext(){
    if(decoding)return;
    if(pendingFull){
      var f=pendingFull;
      pendingFull=null;
      pendingTiles=[];
      decodeJob(f);
      return;
    }
    if(pendingTiles.length>0){
      decodeJob(pendingTiles.shift());
    }
  }
  function connect(){
    decoding=false;pendingFull=null;pendingTiles=[];firstPainted=false;
    var proto=(location.protocol==='https:')?'wss://':'ws://';
    ws=new WebSocket(proto+location.host+'/ws/direct');
    ws.binaryType='arraybuffer';
    ws.onopen=function(){
      setSt('EntropicDirect: HD zero-buffer ready',false);
      var hasRtc=!!(window.RTCPeerConnection||window.webkitRTCPeerConnection||window.mozRTCPeerConnection);
      var hasBmp=(typeof window.createImageBitmap==='function');
      sendText(JSON.stringify({
        type:'hello',
        ua:(navigator.userAgent||'').slice(0,96),
        vw:window.innerWidth||0,
        vh:window.innerHeight||0,
        dpr:window.devicePixelRatio||1,
        webp:hasWebp,
        webrtc:hasRtc,
        bitmap:hasBmp
      }));
    };
    ws.onmessage=function(ev){
      if(typeof ev.data==='string'){
        try{
          var m=JSON.parse(ev.data);
          if(m.type==='meta'&&m.w&&m.h){fitCanvas(m.w,m.h);}
        }catch(e){}
        return;
      }
      var buf=ev.data;
      if(!buf||buf.byteLength<13)return;
      var dv=new DataView(buf);
      if(dv.getUint8(0)!==0x45)return;
      var tp=dv.getUint8(1);
      var job={
        type:tp,
        fid:dv.getUint16(2,false),
        x:dv.getUint16(4,false),
        y:dv.getUint16(6,false),
        w:dv.getUint16(8,false),
        h:dv.getUint16(10,false),
        data:new Uint8Array(buf,12)
      };
      if(!decoding){
        decodeJob(job);
      }else if(tp===1||tp===3){
        if(pendingFull){sendAck(pendingFull.fid,0);}
        while(pendingTiles.length>0){sendAck(pendingTiles.shift().fid,0);}
        pendingFull=job;
      }else{
        if(pendingTiles.length>=2){sendAck(pendingTiles.shift().fid,0);}
        pendingTiles.push(job);
      }
    };
    ws.onclose=function(){setSt('EntropicDirect: stream stopped',false);setTimeout(connect,2000);};
    ws.onerror=function(){setSt('EntropicDirect: reconnecting...',false);};
  }
  probeWebp(connect);
})();
</script>
</body>
</html>
""".trimIndent()

        // Hardened Pure ES5 HTML5 MSE player compatible with Tizen 4.0 (Chromium M56+) and modern TV browsers.
        // Never drops init segment, avoids aggressive AVPlay live-seek crashes, and auto-falls back to /direct on fatal video error.
        private val BROWSER_MSE_HTML = """
<!doctype html>
<html>
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1">
<title>EntropicCast Mirror</title>
<style>
html,body{margin:0;padding:0;width:100vw;height:100vh;overflow:hidden;background:#000;color:#eceae4;font-family:monospace;}
video{position:fixed;left:0;top:0;width:100vw;height:100vh;object-fit:contain;background:#000;display:block;}
#st{position:fixed;left:18px;top:18px;padding:8px 12px;background:rgba(17,18,20,0.88);border:1px solid #e05a2b;font-size:16px;z-index:9;}
</style>
</head>
<body>
<video id="v" autoplay muted playsinline></video>
<div id="st">EntropicCast: connecting...</div>
<script>
(function(){
  var v=document.getElementById('v');
  var st=document.getElementById('st');
  var ws=null,ms=null,sb=null,q=[],initChunk=null,initAppended=false,lastTrim=0,playingSent=false,errCount=0,objUrl=null;
  function setSt(t,hide){st.textContent=t;st.style.display=hide?'none':'block';}
  function sendInfo(m){try{if(ws&&ws.readyState===1)ws.send(m);}catch(e){}}
  function fallbackDirect(reason){
    sendInfo('mse_fallback_direct:'+reason);
    setSt('MSE unsupported ('+reason+') — switching to EntropicDirect...',false);
    setTimeout(function(){location.replace('/direct');},350);
  }
  function pump(){
    if(!sb||sb.updating||!ms||ms.readyState!=='open')return;
    var now=Date.now();
    if(initAppended&&now-lastTrim>4000&&v.buffered&&v.buffered.length>0){
      try{
        var bs=v.buffered.start(0);
        var te=v.currentTime-3.0;
        if(te>bs+1.5){lastTrim=now;sb.remove(bs,te);return;}
      }catch(e){}
    }
    if(!initAppended&&initChunk){
      try{sb.appendBuffer(initChunk);initAppended=true;return;}
      catch(e){sendInfo('init_err:'+e.message);fallbackDirect('init');return;}
    }
    if(q.length===0)return;
    var chunk=q.shift();
    try{
      sb.appendBuffer(chunk);
    }catch(e){
      sendInfo('append_err:'+e.message);
      if(e.name==='QuotaExceededError'&&v.buffered&&v.buffered.length>0){
        try{sb.remove(v.buffered.start(0),Math.max(v.buffered.start(0)+1.0,v.currentTime-0.5));}catch(e2){}
      }else if(++errCount>=3){
        fallbackDirect('append');
      }
    }
  }
  function chaseLive(){
    if(!sb||sb.updating||!v.buffered||v.buffered.length===0)return;
    try{
      var last=v.buffered.length-1;
      var sLast=v.buffered.start(last);
      var end=v.buffered.end(last);
      if(v.paused&&end-sLast>=0.15){var p=v.play();if(p&&p.catch)p.catch(function(){});}
      if(v.readyState<2)return;
      var lag=end-v.currentTime;
      if(lag>1.8){
        v.currentTime=Math.max(sLast,end-0.3);
        v.playbackRate=1.0;
      }else if(lag>0.5){
        v.playbackRate=1.06;
      }else if(lag<0.2){
        v.playbackRate=1.0;
      }
    }catch(e){}
  }
  v.addEventListener('playing',function(){
    setSt('',true);
    if(!playingSent){playingSent=true;sendInfo('playing:'+v.videoWidth+'x'+v.videoHeight);}
  });
  v.addEventListener('error',function(){
    var c=v.error?v.error.code:'?';
    sendInfo('video_err:'+c);
    fallbackDirect('video_'+c);
  });
  function setupMse(codec){
    var MS=window.MediaSource||window.WebKitMediaSource;
    if(!MS){fallbackDirect('no_mse');return;}
    var mime='video/mp4; codecs="'+codec+'"';
    if(!MS.isTypeSupported(mime)){
      mime='video/mp4; codecs="avc1.4D401F"';
      if(!MS.isTypeSupported(mime))mime='video/mp4; codecs="avc1.42E01E"';
    }
    if(!MS.isTypeSupported(mime)){fallbackDirect('codec');return;}
    sendInfo('mse_mime:'+mime);
    if(objUrl){try{URL.revokeObjectURL(objUrl);}catch(e){}}
    ms=new MS();
    objUrl=URL.createObjectURL(ms);
    v.src=objUrl;
    ms.addEventListener('sourceopen',function(){
      try{
        sb=ms.addSourceBuffer(mime);
        try{sb.mode='segments';}catch(e){}
        sb.addEventListener('updateend',pump);
        pump();
      }catch(e){
        sendInfo('sb_err:'+e.message);
        fallbackDirect('sb');
      }
    });
  }
  function connect(){
    playingSent=false;initAppended=false;initChunk=null;q=[];sb=null;ms=null;errCount=0;
    var proto=(location.protocol==='https:')?'wss://':'ws://';
    ws=new WebSocket(proto+location.host+'/ws/cast');
    ws.binaryType='arraybuffer';
    ws.onopen=function(){
      setSt('EntropicCast: MSE stream ready...',false);
      sendInfo('ws_open:ua='+navigator.userAgent.slice(0,72));
    };
    ws.onmessage=function(ev){
      if(typeof ev.data==='string'){
        try{
          var m=JSON.parse(ev.data);
          if(m.type==='init'){setSt('EntropicCast '+m.w+'x'+m.h,false);setupMse(m.codec||'avc1.4D401F');}
        }catch(e){}
        return;
      }
      var bytes=new Uint8Array(ev.data);
      if(!initChunk){initChunk=bytes;pump();return;}
      if(q.length>24){q.length=0;sendInfo('{"type":"idr"}');}
      q.push(bytes);
      pump();
    };
    ws.onclose=function(){setSt('EntropicCast: stream stopped',false);setTimeout(connect,2500);};
    ws.onerror=function(){setSt('EntropicCast: reconnecting...',false);};
  }
  setInterval(chaseLive,500);
  connect();
})();
</script>
</body>
</html>
""".trimIndent()
    }
}
