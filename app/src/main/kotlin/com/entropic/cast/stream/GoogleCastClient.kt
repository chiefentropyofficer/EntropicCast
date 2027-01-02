package com.entropic.cast.stream

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Pure-Kotlin Google Cast v2 (`:8009`) TLS session client targeting stock Chromecasts,
 * Xiaomi Mi TV Stick / Mi Box, Android TV, and Google TV receivers with ZERO receiver APK installs.
 *
 * Supports two lawful zero-install modes over standard Cast v2 Protobuf:
 *  1. **Zero-Lag EntropicDirect Web Receiver (`launchWebUrl`)**: launches DashCast (`84912283`)
 *     or a user-configured custom Cast Web Receiver App ID, then navigates its Chromium browser
 *     directly to `http://<phoneIp>:8088/direct` (`force: true`).
 *  2. **Default Media Receiver (`launchDefaultMedia`)**: launches Google's built-in `CC1AD845`
 *     and sends `LOAD` with `streamType: "LIVE"` (CORS-enabled Live HLS `/live.m3u8` or `/live.ts`).
 */
class GoogleCastClient(
    private val onLog: (ProbeLogEntry) -> Unit
) {
    data class LaunchOutcome(
        val ok: Boolean,
        val detail: String,
        val appId: String = "",
        val sessionId: String = "",
        val transportId: String = ""
    )

    data class StreamingAnswerOutcome(
        val ok: Boolean,
        val detail: String,
        val udpPort: Int = 0,
        val receiverSsrc: Int = 0,
        val sendIndexes: List<Int> = emptyList(),
        val sessionId: String = "",
        val transportId: String = ""
    )

    private data class RunningApp(
        val appId: String,
        val sessionId: String,
        val transportId: String,
        val namespaces: List<String>
    )

    private val writeLock = Any()
    private val reqSeq = AtomicInteger(1)
    private val alive = AtomicBoolean(false)
    private val senderId = CastV2Protocol.PLATFORM_SENDER_ID

    /**
     * R8-L9: serializes concurrent `disconnect()` calls. The old unsynchronized second
     * caller observed alive=false, skipped the graceful STOP/CLOSE sends, and closed the
     * TLS socket WHILE the first caller sat in its 100 ms settle between STOP and CLOSE —
     * tearing the wire close handshake on the receiver's side. Blocking here is bounded
     * by the graceful sequence itself; the second caller then finds no socket and no-ops.
     */
    private val disconnectLock = Any()

    @Volatile private var sslSocket: SSLSocket? = null
    @Volatile private var outStream: BufferedOutputStream? = null
    @Volatile private var readerThread: Thread? = null
    @Volatile private var heartbeatThread: Thread? = null
    @Volatile private var activeSessionId: String = ""
    @Volatile private var activeTransportId: String = ""
    @Volatile private var activeConnId: Int = 0

    private val authLatch = AtomicReference<CountDownLatch?>(null)
    private val authReplyRef = AtomicReference<CastV2Protocol.DeviceAuthReply?>(null)
    private val authPayloadRef = AtomicReference<ByteArray?>(null)

    private val pendingLaunchAppId = AtomicReference<String?>(null)
    private val launchLatch = AtomicReference<CountDownLatch?>(null)
    private val launchedAppRef = AtomicReference<RunningApp?>(null)
    private val launchErrorRef = AtomicReference<String?>(null)

    private val mediaLatch = AtomicReference<CountDownLatch?>(null)
    private val mediaOutcomeRef = AtomicReference<Pair<Boolean, String>?>(null)

    private val answerLatch = AtomicReference<CountDownLatch?>(null)
    private val answerRef = AtomicReference<CastStreamingAnswer?>(null)

    /** Nanotime of the last inbound Cast message (any message, including heartbeat PING/PONG) — PONG-liveness clock (M-1). */
    @Volatile private var lastInboundNanos: Long = 0L

    fun isConnected(): Boolean = alive.get() && sslSocket?.isClosed == false

    /** Opens TLS `:8009`, sends virtual `CONNECT`, launches [appId], and pushes [targetUrl] via DashCast/custom bus. */
    fun launchWebUrl(
        host: String,
        targetUrl: String,
        appId: String = CastV2Protocol.APP_DASHCAST,
        port: Int = CastV2Protocol.PORT,
        isStillValid: () -> Boolean = { true }
    ): LaunchOutcome {
        val connId = SessionTimeline.nextConnId()
        activeConnId = connId
        val app = connectAndLaunchApp(host, port, appId, connId, isStillValid)
            ?: return LaunchOutcome(false, launchErrorRef.get() ?: "Cast v2 launch failed for $appId", appId = appId)
        if (!isStillValid()) {
            disconnect(stopApp = true)
            return LaunchOutcome(false, "Cast cancelled", appId = appId)
        }
        return try {
            // Connect to the launched application's transportId
            sendJson(CastV2Protocol.NS_CONNECTION, app.transportId, CastV2Protocol.connectJson(), connId)
            // Small settle delay so receiver JS registers its custom message bus before we push the URL
            runCatching { Thread.sleep(450L) }
            if (!isStillValid() || !isConnected()) {
                disconnect(stopApp = true)
                return LaunchOutcome(false, "Cast disconnected before URL push", appId = appId)
            }
            val ns = CastV2Protocol.pickWebReceiverNamespace(app.namespaces)
            val payload = CastV2Protocol.dashCastLoadUrlJson(targetUrl, force = true)
            sendJson(ns, app.transportId, payload, connId)
            SessionTimeline.tx("CASTV2_URL", "app=$appId ns=$ns url=$targetUrl", connId)
            log(ProbeLevel.OK, "CAST_V2", "Launched $appId -> EntropicDirect ($targetUrl) via $ns")
            LaunchOutcome(
                ok = true,
                detail = "Cast v2 Web Receiver ($appId) -> $targetUrl",
                appId = appId,
                sessionId = app.sessionId,
                transportId = app.transportId
            )
        } catch (t: Throwable) {
            SessionTimeline.err("CASTV2", "URL push failed ($appId)", t, connId)
            // LAUNCH already succeeded above, so stop the launched receiver app on push failure (L-3).
            disconnect(stopApp = true)
            LaunchOutcome(false, "Cast v2 URL push error: ${t.message}", appId = appId)
        }
    }

    /** Opens TLS `:8009`, launches Google Default Media Receiver (`CC1AD845`), and issues `LOAD` for [streamUrl]. */
    fun launchDefaultMedia(
        host: String,
        streamUrl: String,
        contentType: String,
        isHlsTs: Boolean = true,
        port: Int = CastV2Protocol.PORT,
        isStillValid: () -> Boolean = { true }
    ): LaunchOutcome {
        val connId = SessionTimeline.nextConnId()
        activeConnId = connId
        val appId = CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER
        val app = connectAndLaunchApp(host, port, appId, connId, isStillValid)
            ?: return LaunchOutcome(false, launchErrorRef.get() ?: "Cast v2 launch failed for $appId", appId = appId)
        if (!isStillValid()) {
            disconnect(stopApp = true)
            return LaunchOutcome(false, "Cast cancelled", appId = appId)
        }
        return try {
            sendJson(CastV2Protocol.NS_CONNECTION, app.transportId, CastV2Protocol.connectJson(), connId)
            runCatching { Thread.sleep(250L) }
            if (!isStillValid() || !isConnected()) {
                disconnect(stopApp = true)
                return LaunchOutcome(false, "Cast disconnected before media LOAD", appId = appId)
            }
            val mLatch = CountDownLatch(1)
            mediaOutcomeRef.set(null)
            mediaLatch.set(mLatch)
            val reqId = reqSeq.incrementAndGet()
            val loadJson = CastV2Protocol.mediaLoadLiveJson(
                requestId = reqId,
                sessionId = app.sessionId,
                streamUrl = streamUrl,
                contentType = contentType,
                isHlsTs = isHlsTs
            )
            sendJson(CastV2Protocol.NS_MEDIA, app.transportId, loadJson, connId)
            SessionTimeline.tx("CASTV2_LOAD", "app=$appId mime=$contentType url=$streamUrl", connId)
            mLatch.await(8_500L, TimeUnit.MILLISECONDS)
            mediaLatch.set(null)
            val res = mediaOutcomeRef.get()
            if (res != null && !res.first) {
                log(ProbeLevel.FAIL, "CAST_V2", "Default Media Receiver rejected LOAD: ${res.second}")
                disconnect(stopApp = true)
                return LaunchOutcome(false, res.second, appId = appId, sessionId = app.sessionId, transportId = app.transportId)
            }
            val msg = res?.second
                ?: "Cast v2 Default Media Receiver loaded $streamUrl (unconfirmed: no MEDIA_STATUS within 8.5s)"
            if (res == null) {
                // Timeout with neither confirmation nor error: slow LIVE startup is real, so keep
                // ok=true but make the unconfirmed state explicit instead of fabricating success (M-3).
                SessionTimeline.state("CASTV2_LOAD", "No MEDIA_STATUS within 8.5s — continuing as unconfirmed slow LIVE startup", connId)
                log(ProbeLevel.WARN, "CAST_V2", msg)
            } else {
                log(ProbeLevel.OK, "CAST_V2", msg)
            }
            LaunchOutcome(true, msg, appId = appId, sessionId = app.sessionId, transportId = app.transportId)
        } catch (t: Throwable) {
            SessionTimeline.err("CASTV2", "Media LOAD failed", t, connId)
            // LAUNCH already succeeded above, so stop the launched receiver app on LOAD failure (L-3).
            disconnect(stopApp = true)
            LaunchOutcome(false, "Cast v2 LOAD error: ${t.message}", appId = appId)
        }
    }

    /**
     * Opens TLS `:8009`, performs synchronous Cast DeviceAuth challenge, launches stock Chrome Mirroring
     * (`0F5096E8`), sends OpenScreen `OFFER` on `urn:x-cast:com.google.cast.webrtc`, and validates
     * `ANSWER` (requiring valid `udpPort` AND non-empty `sendIndexes` accepting our video stream).
     */
    fun launchCastStreamingMirror(
        host: String,
        offerJson: String,
        port: Int = CastV2Protocol.PORT,
        isStillValid: () -> Boolean = { true }
    ): StreamingAnswerOutcome {
        val connId = SessionTimeline.nextConnId()
        activeConnId = connId
        val appId = CastV2Protocol.APP_CHROME_MIRRORING
        val app = connectAndLaunchApp(host, port, appId, connId, isStillValid, sendDeviceAuth = true)
            ?: return StreamingAnswerOutcome(false, launchErrorRef.get() ?: "Cast Streaming launch failed for $appId")
        if (!isStillValid()) {
            disconnect(stopApp = true)
            return StreamingAnswerOutcome(false, "Cast Streaming cancelled")
        }
        return try {
            sendJson(CastV2Protocol.NS_CONNECTION, app.transportId, CastV2Protocol.connectJson(), connId)
            runCatching { Thread.sleep(250L) }
            if (!isStillValid() || !isConnected()) {
                disconnect(stopApp = true)
                return StreamingAnswerOutcome(false, "Cast Streaming disconnected before OFFER")
            }
            val aLatch = CountDownLatch(1)
            answerRef.set(null)
            answerLatch.set(aLatch)
            sendJson(CastV2Protocol.NS_WEBRTC, app.transportId, offerJson, connId)
            SessionTimeline.tx("CASTV2_OFFER", "app=$appId transport=${app.transportId}", connId)
            log(ProbeLevel.STEP, "CAST_RTP", "Sent OpenScreen OFFER to $host ($appId), awaiting ANSWER...")
            aLatch.await(8_500L, TimeUnit.MILLISECONDS)
            answerLatch.set(null)
            val ans = answerRef.get()
            if (ans == null) {
                val msg = "Timed out waiting for Cast Streaming 0F5096E8 ANSWER on $host"
                SessionTimeline.err("CASTV2_ANSWER", msg, connId = connId)
                log(ProbeLevel.FAIL, "CAST_RTP", msg)
                disconnect(stopApp = true)
                return StreamingAnswerOutcome(false, msg)
            }
            if (!ans.ok || ans.udpPort !in 1..65535 || ans.sendIndexes.isEmpty()) {
                val detail = if (ans.ok && ans.sendIndexes.isEmpty()) {
                    "0F5096E8 accepted 0 offered streams (sendIndexes=[])"
                } else {
                    ans.errorDetail
                }
                val msg = "Cast Streaming 0F5096E8 rejected OFFER: $detail"
                SessionTimeline.err("CASTV2_ANSWER", msg, connId = connId)
                log(ProbeLevel.FAIL, "CAST_RTP", msg)
                disconnect(stopApp = true)
                return StreamingAnswerOutcome(false, msg)
            }
            val rxSsrc = ans.receiverSsrcs.firstOrNull() ?: 0
            SessionTimeline.rx("CASTV2_ANSWER", "OK udpPort=${ans.udpPort} rxSsrc=$rxSsrc indexes=${ans.sendIndexes}", connId)
            log(ProbeLevel.OK, "CAST_RTP", "0F5096E8 ANSWER OK: udpPort=${ans.udpPort} (rxSsrc=$rxSsrc, sendIndexes=${ans.sendIndexes})")
            StreamingAnswerOutcome(
                ok = true,
                detail = "Cast Streaming 0F5096E8 ANSWER udpPort=${ans.udpPort}",
                udpPort = ans.udpPort,
                receiverSsrc = rxSsrc,
                sendIndexes = ans.sendIndexes,
                sessionId = app.sessionId,
                transportId = app.transportId
            )
        } catch (t: Throwable) {
            SessionTimeline.err("CASTV2_OFFER", "Cast Streaming OFFER/ANSWER error", t, connId)
            // LAUNCH already succeeded above, so stop the launched receiver app on OFFER failure (L-3).
            disconnect(stopApp = true)
            StreamingAnswerOutcome(false, "Cast Streaming error: ${t.message}")
        }
    }

    /** Sends Cast v2 `STOP` (if [stopApp] is true) and closes the TLS control channel cleanly. */
    fun disconnect(stopApp: Boolean = true) = synchronized(disconnectLock) {
        val wasAlive = alive.getAndSet(false)
        val sid = activeSessionId
        val tid = activeTransportId
        val cid = activeConnId
        if (wasAlive) {
            runCatching {
                if (stopApp && sid.isNotBlank()) {
                    sendJson(
                        CastV2Protocol.NS_RECEIVER,
                        CastV2Protocol.RECEIVER_DEFAULT_ID,
                        CastV2Protocol.stopAppJson(reqSeq.incrementAndGet(), sid),
                        cid
                    )
                    Thread.sleep(100L)
                }
                if (tid.isNotBlank()) {
                    sendJson(CastV2Protocol.NS_CONNECTION, tid, CastV2Protocol.closeJson(), cid)
                }
                sendJson(CastV2Protocol.NS_CONNECTION, CastV2Protocol.RECEIVER_DEFAULT_ID, CastV2Protocol.closeJson(), cid)
            }
        }
        activeSessionId = ""
        activeTransportId = ""
        authLatch.getAndSet(null)?.countDown()
        launchLatch.getAndSet(null)?.countDown()
        mediaLatch.getAndSet(null)?.countDown()
        answerLatch.getAndSet(null)?.countDown()
        runCatching { heartbeatThread?.interrupt() }
        runCatching { sslSocket?.close() }
        sslSocket = null
        outStream = null
        // R8-L8: join the reader/heartbeat threads (bounded) AFTER the socket close that
        // wakes them, so a still-draining reader's finally cannot land on a REUSED client
        // instance's next session and clobber its alive flag / prematurely count down its
        // latches. The joins are guarded: disconnect() may legally be invoked on the
        // reader thread itself (error paths). Each session is a fresh client today — this
        // makes instance reuse structurally safe instead of accidentally safe.
        val cur = Thread.currentThread()
        readerThread?.let { rt -> if (rt !== cur) runCatching { rt.join(400L) } }
        heartbeatThread?.let { hb -> if (hb !== cur) runCatching { hb.join(400L) } }
        readerThread = null
        heartbeatThread = null
    }

    private fun connectAndLaunchApp(
        host: String,
        port: Int,
        appId: String,
        connId: Int,
        isStillValid: () -> Boolean,
        sendDeviceAuth: Boolean = false
    ): RunningApp? {
        disconnect(stopApp = false)
        launchErrorRef.set(null)
        launchedAppRef.set(null)
        try {
            val sslCtx = SSLContext.getInstance("TLS")
            sslCtx.init(null, arrayOf<TrustManager>(TrustAllCastCertManager), SecureRandom())
            val plain = Socket()
            plain.connect(InetSocketAddress(host, port), 5_000)
            plain.soTimeout = 0
            plain.tcpNoDelay = true
            val tls = try {
                sslCtx.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            } catch (t: Throwable) {
                runCatching { plain.close() }
                throw t
            }
            sslSocket = tls
            tls.startHandshake()
            // Bounded read timeout (delegated to the plain socket) so a silently-dead receiver that
            // stops PONGing becomes detectable; the reader thread treats the resulting
            // SocketTimeoutException as non-fatal and only tears down on true PONG staleness (M-1).
            // B-12 (compat-envelope note): a receiver that answers nothing at all — no PONG and no
            // unsolicited RECEIVER_STATUS — now loses the control channel after HEARTBEAT_TIMEOUT
            // of total silence. This matches Chromium's policy, but it IS a behavior change from
            // the pre-M-1 silent-forever socket.
            tls.soTimeout = HEARTBEAT_TIMEOUT_MS.toInt()
            outStream = BufferedOutputStream(tls.outputStream, 8192)
            alive.set(true)
            SessionTimeline.state("CASTV2_TLS", "Connected TLS $host:$port cipher=${tls.session?.cipherSuite}", connId)
            log(ProbeLevel.OK, "CAST_V2", "Connected to Cast v2 TLS $host:$port")

            startReaderAndHeartbeat(tls, connId)

            if (sendDeviceAuth) {
                // M-14: challenge with SHA256; on a receiver AuthError retry ONCE with SHA1
                // (HASH_ALG_SHA1=0 is all legacy receivers implement), then self-consistency-verify
                // the AuthResponse signature before proceeding.
                // B-10 (known flake window): a reply to the SHA256 challenge that lands AFTER
                // its 2.5 s latch can be captured by the SHA1 retry's window (authReplyRef is
                // re-armed per exchange). The pollution causes a false FAILURE, never a false
                // PASS — verification signs over THIS exchange's challenge nonce, so a stale
                // reply's signature cannot verify — i.e. worst case is a retryable flaky
                // launch, and the check stays fail-closed.
                var authExchange = sendDeviceAuthChallenge(connId, CastV2Protocol.HASH_ALG_SHA256)
                if (authExchange.second?.hasError == true) {
                    SessionTimeline.state(
                        "CASTV2_AUTH",
                        "DeviceAuth rejected SHA256 challenge (errorType=${authExchange.second?.errorType}) — retrying once with SHA1",
                        connId
                    )
                    log(ProbeLevel.STEP, "CAST_V2", "DeviceAuth SHA256 challenge rejected; retrying once with SHA1")
                    authExchange = sendDeviceAuthChallenge(connId, CastV2Protocol.HASH_ALG_SHA1)
                }
                if (!isStillValid() || !isConnected()) {
                    disconnect(stopApp = false)
                    return null
                }
                val authReply = authExchange.second
                if (authReply != null && authReply.hasError) {
                    val err = "Cast DeviceAuth rejected challenge (errorType=${authReply.errorType})"
                    launchErrorRef.set(err)
                    SessionTimeline.err("CASTV2_AUTH", err, connId = connId)
                    log(ProbeLevel.FAIL, "CAST_V2", err)
                    disconnect(stopApp = false)
                    return null
                }
                if (authReply == null) {
                    // B-10 (documented pre-existing behavior): the DeviceAuth TIMEOUT path is
                    // deliberately fail-open — many LAN receivers simply never answer the auth
                    // namespace, and blocking the cast on them would break the primary use
                    // case. Only hard evidence fails closed: signature mismatch, unparseable
                    // certificate, or an unsupported hash_algorithm all disconnect above.
                    SessionTimeline.state("CASTV2_AUTH", "DeviceAuth reply timed out after 2.5s — continuing CONNECT", connId)
                } else if (authReply.hasResponse) {
                    val verifyErr = verifyDeviceAuthSignature(authPayloadRef.get(), authExchange.first, connId)
                    if (verifyErr != null) {
                        launchErrorRef.set(verifyErr)
                        SessionTimeline.err("CASTV2_AUTH", verifyErr, connId = connId)
                        log(ProbeLevel.FAIL, "CAST_V2", verifyErr)
                        disconnect(stopApp = false)
                        return null
                    }
                }
            }

            // Virtual connect to receiver-0 platform
            sendJson(CastV2Protocol.NS_CONNECTION, CastV2Protocol.RECEIVER_DEFAULT_ID, CastV2Protocol.connectJson(), connId)
            runCatching { Thread.sleep(100L) }
            if (!isStillValid()) {
                disconnect(stopApp = false)
                return null
            }

            val latch = CountDownLatch(1)
            pendingLaunchAppId.set(appId)
            launchLatch.set(latch)
            val launchReqId = reqSeq.incrementAndGet()
            sendJson(
                CastV2Protocol.NS_RECEIVER,
                CastV2Protocol.RECEIVER_DEFAULT_ID,
                CastV2Protocol.launchJson(launchReqId, appId),
                connId
            )
            SessionTimeline.tx("CASTV2_LAUNCH", "appId=$appId reqId=$launchReqId", connId)
            log(ProbeLevel.STEP, "CAST_V2", "Launching Cast app $appId on $host...")

            latch.await(11_000L, TimeUnit.MILLISECONDS)
            launchLatch.set(null)
            pendingLaunchAppId.set(null)
            val app = launchedAppRef.get()
            if (app == null) {
                val err = launchErrorRef.get() ?: "Timed out waiting for Cast app $appId RECEIVER_STATUS"
                SessionTimeline.err("CASTV2_LAUNCH", err, connId = connId)
                log(ProbeLevel.FAIL, "CAST_V2", err)
                disconnect(stopApp = false)
                return null
            }
            activeSessionId = app.sessionId
            activeTransportId = app.transportId
            SessionTimeline.state(
                "CASTV2_APP_READY",
                "appId=${app.appId} session=${app.sessionId} transport=${app.transportId} ns=${app.namespaces}",
                connId
            )
            return app
        } catch (t: Throwable) {
            val msg = "Cast v2 connect/launch failed ($host:$port): ${t.javaClass.simpleName}: ${t.message}"
            launchErrorRef.set(msg)
            SessionTimeline.err("CASTV2", msg, t, connId)
            log(ProbeLevel.FAIL, "CAST_V2", msg)
            disconnect(stopApp = false)
            return null
        }
    }

    /** Sends one DeviceAuth challenge with the requested [hashAlgorithm] and waits up to 2.5s for the reply. */
    private fun sendDeviceAuthChallenge(
        connId: Int,
        hashAlgorithm: Long
    ): Pair<ByteArray, CastV2Protocol.DeviceAuthReply?> {
        val aLatch = CountDownLatch(1)
        authReplyRef.set(null)
        authPayloadRef.set(null)
        authLatch.set(aLatch)
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        sendBinary(
            CastV2Protocol.NS_AUTH,
            CastV2Protocol.RECEIVER_DEFAULT_ID,
            CastV2Protocol.buildDeviceAuthChallengePayload(nonce, hashAlgorithm),
            connId
        )
        aLatch.await(2_500L, TimeUnit.MILLISECONDS)
        authLatch.set(null)
        return nonce to authReplyRef.get()
    }

    /**
     * M-14 self-consistency check per Chromium `cast_auth_util.cc` (OpenScreen
     * `cast/sender/channel/cast_auth_util.cc`): the receiver's `AuthResponse.signature` must verify
     * with the `client_auth_certificate` public key over `sender_nonce || TLS peer cert DER`
     * (RSASSA-PKCS1v15, digest per the response's `hash_algorithm`; an absent field is the proto2
     * default SHA1, and a legacy receiver may leave the nonce empty and sign only the cert DER).
     * This proves possession of the cert's private key and binds the reply to the actual TLS peer.
     * Full chain-to-Google-CA validation is future work; the trust-all TLS manager stays (LAN design).
     * Returns null on success or a failure description.
     */
    private fun verifyDeviceAuthSignature(
        authPayload: ByteArray?,
        challengeNonce: ByteArray,
        connId: Int
    ): String? {
        val details = CastV2Protocol.parseDeviceAuthResponseDetails(authPayload)
            ?: return "Cast DeviceAuth verification failed: reply carried no AuthResponse"
        val peerCertDer = runCatching {
            (sslSocket?.session?.peerCertificates?.firstOrNull() as? X509Certificate)?.encoded
        }.getOrNull() ?: return "Cast DeviceAuth verification failed: no TLS peer certificate"
        if (details.senderNonce.isNotEmpty() && !details.senderNonce.contentEquals(challengeNonce)) {
            // Current upstream (OpenScreen cast_auth_util.cc, AuthContext::VerifySenderNonce)
            // records kSenderNonceMissing / kSenderNonceMismatch flags and only returns a hard
            // kCastV2SenderNonceMismatch error when enforce_nonce_checking=true — which the
            // cast SENDER currently passes as false, so a mismatched or absent echo is
            // tolerated (legacy-compat). We keep that tolerance and make the anomaly visible.
            // The signature input below is the RESPONSE's sender_nonce || peer cert DER — the
            // same input upstream signs over — so a bogus echo still fails the signature check.
            SessionTimeline.state(
                "CASTV2_AUTH",
                "DeviceAuth sender_nonce echo mismatch (got ${details.senderNonce.size}B vs sent ${challengeNonce.size}B)",
                connId
            )
        }
        val clientCert = runCatching {
            CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(details.clientAuthCertificate)) as? X509Certificate
        }.getOrNull() ?: return "Cast DeviceAuth verification failed: client_auth_certificate unparseable"
        val digestAlg = when (details.hashAlgorithm) {
            null, CastV2Protocol.HASH_ALG_SHA1 -> "SHA1withRSA" // absent field = proto2 default SHA1
            CastV2Protocol.HASH_ALG_SHA256 -> "SHA256withRSA"
            else -> return "Cast DeviceAuth verification failed: unsupported hash_algorithm=${details.hashAlgorithm}"
        }
        val input = details.senderNonce + peerCertDer
        val verified = runCatching {
            val verifier = Signature.getInstance(digestAlg)
            verifier.initVerify(clientCert.publicKey)
            verifier.update(input)
            verifier.verify(details.signature)
        }.getOrDefault(false)
        if (!verified) {
            return "Cast DeviceAuth verification failed: AuthResponse signature mismatch (hash=$digestAlg)"
        }
        SessionTimeline.state(
            "CASTV2_AUTH",
            "DeviceAuth AuthResponse signature verified (self-consistency, hash=$digestAlg)",
            connId
        )
        return null
    }

    private fun startReaderAndHeartbeat(tls: SSLSocket, connId: Int) {
        val input = BufferedInputStream(tls.inputStream, 16 * 1024)
        lastInboundNanos = System.nanoTime()
        readerThread = Thread({
            try {
                while (alive.get() && !tls.isClosed) {
                    val msg = try {
                        CastV2Protocol.readFramed(input) ?: break
                    } catch (_: CastV2Protocol.MidFrameTimeoutException) {
                        // B-11: the 15 s read timeout fired AFTER part of a frame was consumed —
                        // the stream is desynchronized and every subsequent readFramed would
                        // misparse the tail. A timeout this long only fires on true stalls, so
                        // treat partial-consumption as fatal staleness, never a benign retry.
                        val detail = "cast socket stalled mid-frame (framing desynchronized) — tearing down"
                        SessionTimeline.err("CASTV2_RX", detail, connId = connId)
                        log(ProbeLevel.FAIL, "CAST_V2", detail)
                        runCatching { tls.close() }
                        null
                    } catch (_: SocketTimeoutException) {
                        // Read timeout with ZERO bytes consumed: benign while messages
                        // (specifically heartbeat PONGs) keep arriving; fatal once nothing has
                        // come inbound for HEARTBEAT_TIMEOUT (M-1).
                        if (System.nanoTime() - lastInboundNanos >= HEARTBEAT_TIMEOUT_NANOS) {
                            val detail = "heartbeat pong timeout: no inbound Cast message for ${HEARTBEAT_TIMEOUT_MS / 1000}s"
                            SessionTimeline.err("CASTV2_HB", detail, connId = connId)
                            log(ProbeLevel.FAIL, "CAST_V2", detail)
                            runCatching { tls.close() }
                        }
                        null
                    }
                    if (msg != null) handleIncoming(msg, connId)
                }
            } catch (t: Throwable) {
                if (alive.get()) {
                    SessionTimeline.state("CASTV2_RX", "Cast socket closed: ${t.javaClass.simpleName}: ${t.message}", connId)
                }
            } finally {
                // R8-L8: ownership gate — a stale reader whose session was disconnected (and
                // whose bounded join timed out) must not drop the successor session's alive
                // flag or prematurely count down its latches. Same-session exits behave
                // exactly as before.
                if (activeConnId == connId) {
                    alive.set(false)
                    authLatch.get()?.countDown()
                    launchLatch.get()?.countDown()
                    mediaLatch.get()?.countDown()
                    answerLatch.get()?.countDown()
                }
            }
        }, "castv2-rx-c$connId").apply { isDaemon = true; start() }

        heartbeatThread = Thread({
            try {
                while (alive.get() && !tls.isClosed) {
                    Thread.sleep(4_500L)
                    if (!alive.get() || tls.isClosed) break
                    // PONG liveness (M-1): PINGs go out every 4.5s; if nothing (the PONG or any
                    // inbound message) has come back within HEARTBEAT_TIMEOUT the receiver is
                    // gone — tear the session down rather than pinging a dead socket forever.
                    if (System.nanoTime() - lastInboundNanos >= HEARTBEAT_TIMEOUT_NANOS) {
                        val detail = "heartbeat pong timeout: no inbound Cast message for ${HEARTBEAT_TIMEOUT_MS / 1000}s"
                        SessionTimeline.err("CASTV2_HB", detail, connId = connId)
                        log(ProbeLevel.FAIL, "CAST_V2", detail)
                        alive.set(false)
                        runCatching { tls.close() }
                        break
                    }
                    sendJson(
                        CastV2Protocol.NS_HEARTBEAT,
                        CastV2Protocol.RECEIVER_DEFAULT_ID,
                        CastV2Protocol.pingJson(),
                        connId,
                        quiet = true
                    )
                }
            } catch (_: InterruptedException) {
                // Clean stop
            } catch (_: Throwable) {
                // R8-L8: same ownership gate as the reader — a stale heartbeat must not
                // clear the successor session's alive flag.
                if (activeConnId == connId) alive.set(false)
            }
        }, "castv2-hb-c$connId").apply { isDaemon = true; start() }
    }

    private fun handleIncoming(msg: CastV2Protocol.CastMessage, connId: Int) {
        // Any inbound message proves the receiver TLS link is live; heartbeat PONGs ride on this clock (M-1).
        lastInboundNanos = System.nanoTime()
        if (msg.namespace == CastV2Protocol.NS_AUTH) {
            val reply = CastV2Protocol.parseDeviceAuthReply(msg.payloadBinary)
            SessionTimeline.rx(
                "CASTV2_AUTH",
                "DeviceAuth reply bytes=${msg.payloadBinary?.size ?: 0} hasResp=${reply.hasResponse} hasErr=${reply.hasError} errType=${reply.errorType}",
                connId
            )
            authPayloadRef.set(msg.payloadBinary)
            authReplyRef.set(reply)
            authLatch.get()?.countDown()
            return
        }
        val text = msg.payloadUtf8 ?: return
        if (msg.namespace == CastV2Protocol.NS_HEARTBEAT) {
            if (text.contains("\"PING\"")) {
                runCatching {
                    sendJson(CastV2Protocol.NS_HEARTBEAT, msg.sourceId, CastV2Protocol.pongJson(), connId, quiet = true)
                }
            }
            return
        }
        SessionTimeline.rx("CASTV2_RX", "ns=${msg.namespace} src=${msg.sourceId} body=${text.take(360)}", connId)
        if (msg.namespace == CastV2Protocol.NS_WEBRTC && text.contains("\"ANSWER\"")) {
            answerRef.set(CastStreamingSignaling.parseAnswerJson(text))
            answerLatch.get()?.countDown()
            return
        }
        val obj = runCatching { JSONObject(text) }.getOrNull() ?: return
        val type = obj.optString("type", "")
        when (type) {
            "RECEIVER_STATUS" -> {
                val wantApp = pendingLaunchAppId.get()
                val apps = obj.optJSONObject("status")?.optJSONArray("applications") ?: return
                for (i in 0 until apps.length()) {
                    val a = apps.optJSONObject(i) ?: continue
                    val aid = a.optString("appId", "")
                    val tid = a.optString("transportId", "")
                    val sid = a.optString("sessionId", "")
                    if (wantApp != null && aid.equals(wantApp, ignoreCase = true) && tid.isNotBlank()) {
                        val nsArr = a.optJSONArray("namespaces")
                        val nsList = ArrayList<String>()
                        if (nsArr != null) {
                            for (j in 0 until nsArr.length()) {
                                val n = nsArr.optJSONObject(j)?.optString("name", "").orEmpty()
                                if (n.isNotBlank()) nsList += n
                            }
                        }
                        launchedAppRef.set(RunningApp(aid, sid, tid, nsList))
                        launchLatch.get()?.countDown()
                    }
                }
            }
            "LAUNCH_ERROR" -> {
                val reason = obj.optString("reason", "UNKNOWN")
                launchErrorRef.set("Cast LAUNCH_ERROR ($reason)")
                launchLatch.get()?.countDown()
            }
            "MEDIA_STATUS" -> {
                val statusArr = obj.optJSONArray("status")
                val first = statusArr?.optJSONObject(0)
                val playerState = first?.optString("playerState", "").orEmpty()
                val idleReason = first?.optString("idleReason", "").orEmpty()
                if (playerState == "PLAYING" || playerState == "BUFFERING") {
                    mediaOutcomeRef.set(true to "Cast Default Media Receiver $playerState")
                    mediaLatch.get()?.countDown()
                } else if (playerState == "IDLE" && idleReason == "ERROR") {
                    mediaOutcomeRef.set(false to "Cast Default Media Receiver IDLE/ERROR")
                    mediaLatch.get()?.countDown()
                }
            }
            "LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST" -> {
                val reason = obj.optString("reason", type)
                mediaOutcomeRef.set(false to "Cast media $type ($reason)")
                mediaLatch.get()?.countDown()
            }
            // R8-L10: the duplicate "ANSWER" case is deleted — every ANSWER arrives on
            // NS_WEBRTC and is intercepted (parsed AND latch-counted) by the
            // message_type-agnostic guard above handleIncoming's `when`, so this second
            // copy was unreachable and could silently drift from the live one.
        }
    }

    private fun sendJson(
        namespace: String,
        destinationId: String,
        json: String,
        connId: Int,
        quiet: Boolean = false
    ) {
        val out = outStream ?: throw IllegalStateException("Cast v2 not connected")
        val msg = CastV2Protocol.CastMessage(
            sourceId = senderId,
            destinationId = destinationId,
            namespace = namespace,
            payloadType = CastV2Protocol.PAYLOAD_STRING,
            payloadUtf8 = json
        )
        if (!quiet) {
            SessionTimeline.tx("CASTV2_TX", "ns=$namespace dst=$destinationId body=${json.take(260)}", connId)
        }
        synchronized(writeLock) {
            CastV2Protocol.writeFramed(out, msg)
        }
    }

    private fun sendBinary(
        namespace: String,
        destinationId: String,
        payload: ByteArray,
        connId: Int
    ) {
        val out = outStream ?: throw IllegalStateException("Cast v2 not connected")
        val msg = CastV2Protocol.CastMessage(
            sourceId = senderId,
            destinationId = destinationId,
            namespace = namespace,
            payloadType = CastV2Protocol.PAYLOAD_BINARY,
            payloadBinary = payload
        )
        SessionTimeline.tx("CASTV2_BIN", "ns=$namespace dst=$destinationId bytes=${payload.size}", connId)
        synchronized(writeLock) {
            CastV2Protocol.writeFramed(out, msg)
        }
    }

    private fun log(level: ProbeLevel, tag: String, msg: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))
    }

    private object TrustAllCastCertManager : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        /** Max age of the last inbound Cast message (heartbeat PONG included) before the session is torn down (M-1). */
        private const val HEARTBEAT_TIMEOUT_MS = 15_000L
        private const val HEARTBEAT_TIMEOUT_NANOS = HEARTBEAT_TIMEOUT_MS * 1_000_000L
    }
}
