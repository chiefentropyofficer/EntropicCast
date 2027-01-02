package com.entropic.cast.stream

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher

/**
 * Branch 1: Dynamic-port AirPlay mirroring control & open-crypto pairing client.
 *
 * Targets modern & Android-TV AirPlay receivers that advertise dynamic RTSP ports over mDNS
 * (e.g. JVC TV-KD2 Kindlink :40955, UxPlay, RPiPlay, AirPlay 2 HAP receivers) rather than
 * static classic port 7100:
 *  - Stage 1: RTSP GET /info (bplist00)
 *  - Stage 2: Open pairing using our own ephemeral keys:
 *      (a) AirPlay 2 HAP Transient Pair-Setup (SRP-6a 3072-bit PIN "3939")
 *      (b) Legacy Ed25519 / Curve25519 Pair-Setup (32B) + Pair-Verify (68B -> 96B -> 68B)
 *  - Stage 3: RTSP SETUP #1 (session metadata + ekey/eiv + NTP timing port)
 *  - Stage 4: RTSP SETUP #2 (type=110 mirroring stream -> receiver-assigned dynamic dataPort)
 *  - Stage 5: Raw TCP connection to host:dataPort + the open-crypto AES-128-CTR payload cipher
 *
 * R6 open-crypto note (verified against UxPlay's receiver sources and working reference
 * senders): this lane's receivers gate the mirroring stream on SETUP #1 carrying
 * `ekey`/`eiv`, then derive the VIDEO stream key as
 *   SHA512("AirPlayStreamKey"+id ‖ sessionKey)[:16] where sessionKey comes from the
 * receiver's FairPlay ekey transport — and when NO /fp-setup handshake ran (our stance:
 * FairPlay is refused, never circumvented), their fairplay_decrypt fails early and the
 * sessionKey degrades to openly-derivable material (16 zero bytes; hashed with the
 * pair-verify X25519 secret when pair-verify ran). They decrypt VCL mirror payloads
 * UNCONDITIONALLY, so the cipher is mandatory on this lane.
 *
 * Lawful open-crypto boundary: if a receiver rejects open pairing with 403/470 demanding
 * Apple FairPlay SAP DRM (/fp-setup), records [drmWall]=true and stops cleanly.
 */
class AirPlayDynamicClient(
    private val onLog: (ProbeLogEntry) -> Unit
) {
    data class DynamicSessionResult(
        val success: Boolean,
        val dataPort: Int = 0,
        val mirrorLink: ClassicMirrorClient.MirrorLink? = null,
        val payloadCipher: ((ByteArray, Int, Int) -> Unit)? = null,
        val pairingMode: String = "none",
        val drmWall: Boolean = false,
        val summary: String = ""
    )

    private val ioLock = Any()
    private val connected = AtomicBoolean(false)
    /** True while a negotiation or keepalive owns the control wire (M-6: keeps teardown
     *  from splicing TEARDOWN into an in-flight request/response exchange). */
    private val ioInFlight = AtomicBoolean(false)
    /** RTSP CSeq counter, atomic: the teardown thread and a new negotiation both emit (M-6). */
    private val cseq = AtomicInteger(1)
    /** Receiver-assigned RTSP session id from the latest SETUP response (M-5). */
    @Volatile private var rtspSession: String = ""
    @Volatile private var controlSocket: Socket? = null
    @Volatile private var controlWire: ControlWire? = null
    /** Mirroring data socket, tracked so every failure/teardown path closes it (M-6). */
    @Volatile private var dataSocket: Socket? = null
    @Volatile private var rtspUri: String = ""
    @Volatile private var sessionUuid: String = ""
    @Volatile private var deviceMac: String = ""
    @Volatile private var dacpId: String = ""
    @Volatile private var activeRemote: String = ""

    fun isConnected(): Boolean = connected.get() && controlSocket?.isClosed == false

    fun connectAndNegotiate(
        host: String,
        rtspPort: Int,
        localIp: String,
        preferHapTransient: Boolean = false,
        encryptVideo: Boolean = false,
        latencyMs: Int = 90,
        onDataClosed: ((reason: String) -> Unit)? = null
    ): DynamicSessionResult = synchronized(ioLock) {
        disconnect()
        val targetHost = host.trim()
        if (targetHost.isEmpty() || rtspPort !in 1..65535) {
            return@synchronized DynamicSessionResult(false, summary = "Invalid AirPlay target $host:$rtspPort")
        }

        val connId = SessionTimeline.nextConnId()
        val randMac = AirPlayOpenCrypto.randomBytes(6)
        randMac[0] = ((randMac[0].toInt() and 0xFE) or 0x02).toByte() // locally administered unicast MAC
        val macStr = randMac.joinToString(":") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }
        val devHex = randMac.joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }
        val uuid = UUID.randomUUID().toString().uppercase(Locale.ROOT)
        val dacp = AirPlayOpenCrypto.randomBytes(8).joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xFF) }
        val remoteId = (AirPlayOpenCrypto.randomBytes(4).fold(0L) { a, b -> (a shl 8) or (b.toLong() and 0xFFL) } and 0x7FFFFFFFL).toString()
        val sessionNum = (AirPlayOpenCrypto.randomBytes(4).fold(0L) { a, b -> (a shl 8) or (b.toLong() and 0xFFL) } and 0x7FFFFFFFL).coerceAtLeast(1000L)
        val uriHost = localIp.ifBlank { "127.0.0.1" }
        val uri = "rtsp://$uriHost/$sessionNum"

        deviceMac = macStr
        sessionUuid = uuid
        dacpId = dacp
        activeRemote = remoteId
        rtspUri = uri
        cseq.set(1)
        rtspSession = ""

        // R6 (L-3) + R7-M1: CAS-claim the wire AND REMEMBER whether we hold the claim.
        // The old loop could exhaust its ~1.5 s budget without claiming and proceed
        // anyway, and the negotiation's unconditional `finally { set(false) }` then
        // released the OTHER holder's claim — reopening the exact two-writers-one-
        // stream splice window the flag exists to close. Now the release is
        // conditional on `claimed`, and a budget-exhausted start proceeds WITHOUT
        // ever touching the flag again: its fresh socket is disjoint from the
        // draining holder's stream, and a disconnect() arriving mid-flight fails its
        // CAS (the stale holder still pins the flag) and aborts us via socket close
        // instead of splicing a TEARDOWN writer into our exchange.
        var claimed = ioInFlight.compareAndSet(false, true)
        var claimTries = 0
        while (!claimed && claimTries++ < 150) {
            runCatching { Thread.sleep(10L) }
            claimed = ioInFlight.compareAndSet(false, true)
        }
        var sock: Socket? = null
        try {
            log(ProbeLevel.STEP, "AIRPLAY_DYN", "Connecting dynamic AirPlay RTSP $targetHost:$rtspPort (hap=$preferHapTransient encVid=$encryptVideo)...")
            fun openFreshControl(): Pair<Socket, ControlWire> {
                runCatching { sock?.close() }
                val ns = Socket()
                ns.tcpNoDelay = true
                ns.connect(InetSocketAddress(targetHost, rtspPort), 3_000)
                ns.soTimeout = 3_500
                val nw = ControlWire(ns)
                sock = ns
                controlSocket = ns
                controlWire = nw
                cseq.set(1)
                rtspSession = "" // fresh TCP connection = fresh RTSP session
                return ns to nw
            }
            var wire = openFreshControl().second

            // --- Stage 1: GET /info (bplist) ---
            val infoReqBody = BinaryPlist.build(
                BinaryPlist.dict(
                    "qualifier" to BinaryPlist.Value.Arr(listOf(BinaryPlist.Value.Str("txtAirPlay")))
                )
            )
            val infoResp = sendRtsp(
                wire = wire,
                method = "GET",
                target = "/info",
                contentType = "application/x-apple-binary-plist",
                body = infoReqBody,
                devHex = devHex
            )
            var receiverHasHapBit48 = false
            var receiverSrcMajor = 0
            if (infoResp != null && infoResp.statusCode in 200..299 && infoResp.body.isNotEmpty()) {
                val parsed = BinaryPlist.parse(infoResp.body) as? BinaryPlist.Value.Dict
                if (parsed != null) {
                    val receiverModel = parsed.getString("model").orEmpty()
                    val receiverSrcVer = parsed.getString("sourceVersion").orEmpty()
                    val receiverVv = parsed.getInt("vv") ?: 0
                    val feat = parsed.getLong("features") ?: 0L
                    receiverHasHapBit48 = ((feat ushr 48) and 1L) != 0L
                    receiverSrcMajor = receiverSrcVer.substringBefore('.').toIntOrNull() ?: 0
                    val summary = "model=${receiverModel.ifBlank { "?" }} srcVer=${receiverSrcVer.ifBlank { "?" }} vv=$receiverVv features=0x${java.lang.Long.toHexString(feat)} hapBit48=$receiverHasHapBit48"
                    SessionTimeline.rx("AIRPLAY_DYN_INFO", summary, connId)
                    log(ProbeLevel.OK, "AIRPLAY_DYN", "GET /info -> $summary")
                } else {
                    SessionTimeline.rx("AIRPLAY_DYN_INFO", "200 OK (${infoResp.body.size}B non-bplist)", connId)
                }
            } else {
                val st = infoResp?.statusLine ?: "no response"
                SessionTimeline.rx("AIRPLAY_DYN_INFO", "GET /info -> $st", connId)
                log(ProbeLevel.INFO, "AIRPLAY_DYN", "GET /info -> $st (continuing)")
                if (infoResp == null) wire = openFreshControl().second
            }

            // --- Stage 2: Open Pairing (Legacy Ed25519/Curve25519 for AirTunes 320.x OR HAP Transient PIN 3939 for AirPlay 2) ---
            var sharedSecret: ByteArray? = null
            var pairingMode = "none"
            val tryHapFirst = preferHapTransient || receiverHasHapBit48 || receiverSrcMajor >= 366

            if (tryHapFirst) {
                val hapRes = runHapTransientPairing(wire, devHex, connId)
                if (hapRes.ok) {
                    sharedSecret = hapRes.sharedSecret
                    pairingMode = "hap_transient_3939"
                    // R6 (M-I): do NOT upgrade the RTSP wire to the HAP ChaCha20-Poly1305
                    // framing after transient pair-setup — reference receivers of this
                    // lane (UxPlay/RPiPlay) answer transient pair-setup and then keep the
                    // RTSP channel PLAINTEXT (no Control-* session-encryption code exists
                    // on their side), so the old upgrade made them parse our encrypted
                    // SETUP block as binary garbage and 501/disconnect the very lane the
                    // successful M4 had just opened.
                    log(ProbeLevel.OK, "AIRPLAY_DYN", "HAP transient pairing (PIN 3939) succeeded — RTSP stays plaintext (UxPlay/RPiPlay transient semantics)")
                } else {
                    log(ProbeLevel.INFO, "AIRPLAY_DYN", "HAP transient pairing declined (${hapRes.detail}); reconnecting for legacy Curve25519 pair-setup")
                    wire = openFreshControl().second
                    val legRes = runLegacyCurvePairing(wire, devHex, connId)
                    if (legRes.ok) {
                        sharedSecret = legRes.sharedSecret
                        pairingMode = "curve25519_ed25519"
                        log(ProbeLevel.OK, "AIRPLAY_DYN", "Open Curve25519/Ed25519 pair-setup + pair-verify succeeded")
                    } else if (legRes.drmWall) {
                        return@synchronized failDynamic(sock, "Receiver requires Apple FairPlay DRM (${legRes.detail})", drmWall = true)
                    } else if (legRes.detail.contains("EOF")) {
                        wire = openFreshControl().second
                    }
                }
            } else {
                val legRes = runLegacyCurvePairing(wire, devHex, connId)
                if (legRes.ok) {
                    sharedSecret = legRes.sharedSecret
                    pairingMode = "curve25519_ed25519"
                    log(ProbeLevel.OK, "AIRPLAY_DYN", "Open Curve25519/Ed25519 pair-setup + pair-verify succeeded")
                } else if (legRes.tryHapFallback) {
                    log(ProbeLevel.INFO, "AIRPLAY_DYN", "Legacy pair-setup replied ${legRes.detail}; reconnecting for HAP transient PIN 3939")
                    wire = openFreshControl().second
                    val hapRes = runHapTransientPairing(wire, devHex, connId)
                    if (hapRes.ok) {
                        sharedSecret = hapRes.sharedSecret
                        pairingMode = "hap_transient_3939"
                        // R6 (M-I): same transient-pairing rule as the HAP-first path —
                        // plaintext RTSP afterwards (see the comment there).
                        log(ProbeLevel.OK, "AIRPLAY_DYN", "HAP transient pairing (PIN 3939) succeeded — RTSP stays plaintext (UxPlay/RPiPlay transient semantics)")
                    } else if (hapRes.drmWall) {
                        return@synchronized failDynamic(sock, "Receiver requires Apple FairPlay DRM (${hapRes.detail})", drmWall = true)
                    } else if (hapRes.detail.contains("EOF")) {
                        wire = openFreshControl().second
                    }
                } else if (legRes.drmWall) {
                    return@synchronized failDynamic(sock, "Receiver requires Apple FairPlay DRM (${legRes.detail})", drmWall = true)
                } else if (legRes.detail.contains("EOF")) {
                    wire = openFreshControl().second
                }
            }

            // --- Stage 3: SETUP #1 (Session + Timing/Event setup, bplist) ---
            //
            // R6 (H-4): real dynamic-AirPlay receivers (UxPlay/RPiPlay lineage — this
            // lane's named targets) gate the ENTIRE mirroring stream on SETUP #1 carrying
            // `ekey` (72B) + `eiv` (16B): without them the receiver never creates the
            // mirror listener, and SETUP #2 either fails or returns no usable dataPort.
            // The ekey uses the standard FLY-prefixed 72-byte transport shape.
            //
            // R6 (H-5): the receiver derives the VIDEO stream cipher as
            //     sessionKey = fairplay_decrypt(ekey)            [we never run /fp-setup:
            //                                                    FairPlay is refused — see the
            //                                                    class KDoc — so the receiver's
            //                                                    fairplay_decrypt FAILS EARLY and
            //                                                    leaves its session key at 16 ZERO
            //                                                    bytes]
            //     then, when pair-verify ran on the connection,
            //         sessionKey = SHA512(sessionKey ‖ pairVerifyEcdhShared)[:16]
            //     streamKey   = SHA512("AirPlayStreamKey" + id ‖ sessionKey)[:16]
            //     streamIV    = SHA512("AirPlayStreamIV"  + id ‖ sessionKey)[:16]
            // (verified against UxPlay mirror_buffer.c / raop_handlers.c and the working
            // reference senders). Because these receivers UNCONDITIONALLY decrypt VCL
            // mirror payloads regardless of the negotiated `et`, the open stream cipher
            // is MANDATORY on this lane — `encryptVideo` is honored as a recipe hint but
            // a clear VCL stream would be XOR-garbled by the receiver's decryptor. This
            // is the lane's "Open-Crypto" mode: no FairPlay handshake is performed or
            // circumvented, and receivers that demand one refuse with 403/470 and take
            // the honest DRM-wall path above.
            val streamSessionKey: ByteArray = when {
                pairingMode == "curve25519_ed25519" && sharedSecret != null ->
                    // Legacy pair-verify ran (X25519 shared secret known to both sides):
                    // SHA512(fairplayFallback16 ‖ ecdhShared)[:16], fairplayFallback = zeros.
                    AirPlayOpenCrypto.sha512(ByteArray(16), sharedSecret).copyOf(16)
                else ->
                    // No pair-verify (none / HAP transient / failed): no X25519 secret
                    // exists on the receiver either — its session key stays the 16 zero
                    // bytes from the failed fairplay_decrypt.
                    ByteArray(16)
            }
            if (!encryptVideo) {
                SessionTimeline.state(
                    "AIRPLAY_DYN_CRYPTO",
                    "encryptVideo=false recipe hint ignored: dynamic-lane receivers decrypt VCL unconditionally — using the mandatory open-crypto stream cipher (et=32)",
                    connId
                )
            }
            val setup1Entries = ArrayList<Pair<String, BinaryPlist.Value>>().apply {
                add("deviceID" to BinaryPlist.Value.Str(macStr))
                add("macAddress" to BinaryPlist.Value.Str(macStr))
                add("model" to BinaryPlist.Value.Str("iPhone14,2"))
                add("name" to BinaryPlist.Value.Str("EntropicCast"))
                add("osBuildVersion" to BinaryPlist.Value.Str("20A362"))
                add("osName" to BinaryPlist.Value.Str("iPhone OS"))
                add("osVersion" to BinaryPlist.Value.Str("16.0"))
                add("sessionUUID" to BinaryPlist.Value.Str(uuid))
                add("sourceVersion" to BinaryPlist.Value.Str("320.20"))
                add("timingPort" to BinaryPlist.Value.Num(AirPlayPorts.MIRROR_TIMING.toLong()))
                add("timingProtocol" to BinaryPlist.Value.Str("NTP"))
                add("isScreenMirroringSession" to BinaryPlist.Value.Bool(true))
                // R6 (H-4): the 72-byte FLY-prefixed ekey + 16-byte eiv — required for the
                // receiver to create the mirroring stream (their content only feeds the
                // FairPlay transport we refuse; see the derivation note above).
                add("ekey" to BinaryPlist.Value.Data(FLY_PREFIX_EKEY + AirPlayOpenCrypto.randomBytes(56)))
                add("eiv" to BinaryPlist.Value.Data(AirPlayOpenCrypto.randomBytes(16)))
                add("et" to BinaryPlist.Value.Num(32L))
            }
            val setup1Resp = sendRtsp(
                wire = wire,
                method = "SETUP",
                target = uri,
                contentType = "application/x-apple-binary-plist",
                body = BinaryPlist.build(BinaryPlist.Value.Dict(setup1Entries)),
                devHex = devHex
            ) ?: return@synchronized failDynamic(sock, "SETUP #1: no response")

            SessionTimeline.rx("AIRPLAY_DYN_SETUP1", "${setup1Resp.statusLine} body=${setup1Resp.body.size}B", connId)
            log(if (setup1Resp.statusCode in 200..299) ProbeLevel.OK else ProbeLevel.WARN, "AIRPLAY_DYN", "SETUP #1 -> ${setup1Resp.statusLine}")
            if (setup1Resp.statusCode == 403 || setup1Resp.statusCode == 470) {
                SessionTimeline.state("AIRPLAY_DRM_GATE", "SETUP #1 refused with ${setup1Resp.statusCode} (FairPlay/MFi auth required)", connId)
                return@synchronized failDynamic(sock, "SETUP #1 refused (${setup1Resp.statusLine}) — receiver requires FairPlay DRM", drmWall = true)
            }
            if (setup1Resp.statusCode !in 200..299) {
                return@synchronized failDynamic(sock, "SETUP #1 failed: ${setup1Resp.statusLine}")
            }

            // --- Stage 4: SETUP #2 (Video mirroring stream type=110 -> dynamic dataPort) ---
            val streamConnId = AirPlayOpenCrypto.randomBytes(8).fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xFFL) }
            val setup2Body = BinaryPlist.build(
                BinaryPlist.dict(
                    "streams" to BinaryPlist.Value.Arr(
                        listOf(
                            BinaryPlist.dict(
                                "latencyMs" to BinaryPlist.Value.Num(latencyMs.coerceIn(30, 500).toLong()),
                                "streamConnectionID" to BinaryPlist.Value.Num(streamConnId),
                                "type" to BinaryPlist.Value.Num(110L)
                            )
                        )
                    )
                )
            )
            val setup2Resp = sendRtsp(
                wire = wire,
                method = "SETUP",
                target = uri,
                contentType = "application/x-apple-binary-plist",
                body = setup2Body,
                devHex = devHex
            ) ?: return@synchronized failDynamic(sock, "SETUP #2 (video): no response")

            SessionTimeline.rx("AIRPLAY_DYN_SETUP2", "${setup2Resp.statusLine} body=${setup2Resp.body.size}B", connId)
            log(if (setup2Resp.statusCode in 200..299) ProbeLevel.OK else ProbeLevel.WARN, "AIRPLAY_DYN", "SETUP #2 (video) -> ${setup2Resp.statusLine}")
            if (setup2Resp.statusCode == 403 || setup2Resp.statusCode == 470) {
                SessionTimeline.state("AIRPLAY_DRM_GATE", "SETUP #2 refused with ${setup2Resp.statusCode} (FairPlay DRM required)", connId)
                return@synchronized failDynamic(sock, "SETUP #2 refused (${setup2Resp.statusLine}) — receiver requires FairPlay DRM", drmWall = true)
            }
            if (setup2Resp.statusCode !in 200..299) {
                return@synchronized failDynamic(sock, "SETUP #2 failed: ${setup2Resp.statusLine}")
            }

            val setup2Dict = BinaryPlist.parse(setup2Resp.body) as? BinaryPlist.Value.Dict
            val dataPort = extractDataPort(setup2Dict)
            val keysSummary = setup2Dict?.entries?.joinToString(",") { it.first }.orEmpty()
            SessionTimeline.state("AIRPLAY_DYN_PORT", "dataPort=$dataPort keys=[$keysSummary] pairing=$pairingMode", connId)
            if (dataPort !in 1..65535) {
                return@synchronized failDynamic(sock, "SETUP #2 returned no valid video dataPort (keys=[$keysSummary])")
            }

            // --- Stage 5: RECORD (best-effort; some AirPlay 320+ receivers start on SETUP #2 directly) ---
            val recResp = sendRtsp(wire, "RECORD", uri, null, ByteArray(0), devHex)
            if (recResp != null) {
                SessionTimeline.rx("AIRPLAY_DYN_REC", recResp.statusLine, connId)
                log(ProbeLevel.INFO, "AIRPLAY_DYN", "RECORD -> ${recResp.statusLine}")
            }

            // --- Stage 6: Open raw TCP mirroring data socket to host:dataPort ---
            val dataSock = Socket()
            dataSocket = dataSock // track before connect so failure paths close it (M-6)
            dataSock.tcpNoDelay = true
            dataSock.connect(InetSocketAddress(targetHost, dataPort), 3_000)
            dataSock.soTimeout = 0
            val dataConnId = SessionTimeline.nextConnId()
            startDataRxMonitor(dataSock, targetHost, dataPort, dataConnId, onDataClosed)

            val payloadCipher: ((ByteArray, Int, Int) -> Unit)? = run {
                // R6 (H-5): the stream cipher is mandatory on this lane (receivers decrypt
                // VCL unconditionally) and its key comes from the open session-key
                // derivation above — NOT from the SRP-6a session key K the old code used
                // (no receiver derives the video key from SRP K; every stream would have
                // decrypted to garbage).
                val aes = AirPlayOpenCrypto.deriveMirrorStreamAes(streamConnId, streamSessionKey)
                val ctr: Cipher = AirPlayOpenCrypto.newAesCtrCipher(aes.key16, aes.iv16, encrypt = true)
                SessionTimeline.state(
                    "AIRPLAY_DYN_CRYPTO",
                    "open-crypto AES-128-CTR stream cipher active (et=32, pairing=$pairingMode, pvHashed=${pairingMode == "curve25519_ed25519"})",
                    dataConnId
                )
                val encFn: (ByteArray, Int, Int) -> Unit = { buf, off, len ->
                    if (len > 0) {
                        val enc = ctr.update(buf, off, len)
                        // R6 (L-5): fail CLOSED — the JCA contract permits update() to
                        // buffer/return short output; the old silent skip transmitted the
                        // PLAINTEXT frame while the receiver XORed keystream onto it
                        // (persistent garbage video + keystream desync). CTR/NoPadding
                        // never legitimately returns short output on Android's providers.
                        if (enc == null || enc.size != len) {
                            throw IllegalStateException(
                                "AES-CTR update returned ${enc?.size ?: "null"} of $len bytes — refusing to send plaintext on the encrypted mirror lane"
                            )
                        }
                        System.arraycopy(enc, 0, buf, off, len)
                    }
                }
                encFn
            }

            connected.set(true)
            val summary = "Dynamic AirPlay active on $targetHost:$rtspPort -> dataPort=$dataPort (pairing=$pairingMode, encVid=${payloadCipher != null})"
            log(ProbeLevel.OK, "AIRPLAY_DYN", summary)
            DynamicSessionResult(
                success = true,
                dataPort = dataPort,
                mirrorLink = ClassicMirrorClient.MirrorLink(dataSock, dataSock.getOutputStream(), dataConnId),
                payloadCipher = payloadCipher,
                pairingMode = pairingMode,
                drmWall = false,
                summary = summary
            )
        } catch (t: Throwable) {
            failDynamic(sock, "Dynamic AirPlay error: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            // R7-M1: release only a claim WE hold — an unconditional set(false) here
            // would clear a concurrent holder's flag and reopen the splice window.
            if (claimed) ioInFlight.set(false)
        }
    }

    fun sendKeepAlive(): Boolean = synchronized(ioLock) {
        val wire = controlWire ?: return@synchronized false
        if (!connected.get()) return@synchronized false
        val devHex = deviceMac.replace(":", "")
        synchronized(wire) {
            if (!connected.get()) {
                false
            } else {
                // R6 (L-3): CAS-claim — a lost race means another exchange owns the wire.
                if (!ioInFlight.compareAndSet(false, true)) {
                    false
                } else {
                try {
                    runCatching {
                        val resp = sendRtsp(wire, "POST", "/feedback", null, ByteArray(0), devHex)
                            ?: return@runCatching false
                        if (resp.statusCode in 200..299) {
                            true
                        } else if (resp.statusCode == 404 || resp.statusCode == 405 || resp.statusCode == 501) {
                            val opt = sendRtsp(wire, "OPTIONS", "*", null, ByteArray(0), devHex)
                            opt != null && opt.statusCode in 200..299
                        } else {
                            false
                        }
                    }.getOrDefault(false)
                } finally {
                    ioInFlight.set(false)
                }
                }
            }
        }
    }

    fun disconnect() {
        val wasConn = connected.getAndSet(false)
        val sock = controlSocket
        val wire = controlWire
        val uri = rtspUri
        val devHex = deviceMac.replace(":", "")
        val dataSock = dataSocket
        controlSocket = null
        controlWire = null
        dataSocket = null
        // M-6: the data socket is a teardown path too; close is idempotent with the
        // session's own MirrorLink close.
        runCatching { dataSock?.close() }
        if (!wasConn && sock == null) return
        // M-6: while a negotiation/keepalive owns the wire, skip TEARDOWN entirely -
        // closing the control socket below aborts the in-flight exchange instead.
        // R6 (L-3): CAS-claim before spawning the TEARDOWN writer (the old unlocked read
        // raced a keepalive's claim and produced two unsynchronized writers on one socket).
        if (wire != null && sock != null && !sock.isClosed && ioInFlight.compareAndSet(false, true)) {
            Thread({
                synchronized(wire) {
                    try {
                        runCatching {
                            sock.soTimeout = 400
                            sendRtsp(wire, "TEARDOWN", uri.ifBlank { "/stream" }, null, ByteArray(0), devHex)
                        }
                    } finally {
                        runCatching { sock.close() }
                        ioInFlight.set(false)
                    }
                }
            }, "airplay-dyn-teardown").apply { isDaemon = true; start() }
        } else {
            runCatching { sock?.close() }
        }
    }

    // ------------------------------------------------------------ Pairing Implementations

    private data class PairingOutcome(
        val ok: Boolean,
        val sharedSecret: ByteArray? = null,
        val hapChannel: AirPlayOpenCrypto.HapChannel? = null,
        val tryHapFallback: Boolean = false,
        val drmWall: Boolean = false,
        val detail: String = ""
    )

    /** Legacy open Curve25519 + Ed25519 pairing (AppleTV3,2 / UxPlay / RPiPlay / Kindlink). */
    private fun runLegacyCurvePairing(wire: ControlWire, devHex: String, connId: Int): PairingOutcome {
        val clientEdSeed = AirPlayOpenCrypto.randomBytes(32)
        val clientEdPub = AirPlayOpenCrypto.ed25519PublicKey(clientEdSeed)

        // R6 (L-7): real senders mark the pairing dialect — legacy curve pairing is HKP 3.
        val setupResp = sendRtsp(wire, "POST", "/pair-setup", "application/octet-stream", clientEdPub, devHex, extraHeaders = mapOf("X-Apple-HKP" to "3"))
            ?: return PairingOutcome(false, detail = "pair-setup EOF")
        SessionTimeline.rx("AIRPLAY_PAIR", "legacy pair-setup -> ${setupResp.statusLine} (${setupResp.body.size}B)", connId)

        if (setupResp.statusCode == 400 || setupResp.statusCode == 470 || setupResp.body.size != 32) {
            val looksTlv = setupResp.body.size >= 2 && setupResp.body[0].toInt() == AirPlayOpenCrypto.TLV_STATE
            return PairingOutcome(
                ok = false,
                tryHapFallback = looksTlv || setupResp.statusCode == 400 || setupResp.statusCode == 470,
                drmWall = setupResp.statusCode == 403,
                detail = "${setupResp.statusLine} body=${setupResp.body.size}B"
            )
        }
        val serverEdPub = setupResp.body

        // Pair-Verify Step 1: 01 00 00 00 || clientDhPub(32) || clientEdPub(32)
        val clientDhPriv = AirPlayOpenCrypto.randomBytes(32)
        val clientDhPub = AirPlayOpenCrypto.x25519PublicKey(clientDhPriv)
        val pv1Body = ByteArray(68)
        pv1Body[0] = 1
        System.arraycopy(clientDhPub, 0, pv1Body, 4, 32)
        System.arraycopy(clientEdPub, 0, pv1Body, 36, 32)

        val pv1Resp = sendRtsp(wire, "POST", "/pair-verify", "application/octet-stream", pv1Body, devHex, extraHeaders = mapOf("X-Apple-HKP" to "3"))
            ?: return PairingOutcome(false, detail = "pair-verify #1 EOF")
        SessionTimeline.rx("AIRPLAY_PAIR", "legacy pair-verify #1 -> ${pv1Resp.statusLine} (${pv1Resp.body.size}B)", connId)
        if (pv1Resp.statusCode !in 200..299 || pv1Resp.body.size < 96) {
            return PairingOutcome(
                ok = false,
                drmWall = pv1Resp.statusCode == 403 || pv1Resp.statusCode == 470,
                detail = "pv1 ${pv1Resp.statusLine} (${pv1Resp.body.size}B)"
            )
        }

        val serverDhPub = pv1Resp.body.copyOfRange(0, 32)
        val encServerSig = pv1Resp.body.copyOfRange(32, 96)
        // L-14: x25519 aborts on an all-zero shared secret (RFC 7748 6.1, small-order
        // peer point) - treat that as a pair-verify negotiation failure, never
        // derive keys from it.
        val sharedSecret = runCatching { AirPlayOpenCrypto.x25519(clientDhPriv, serverDhPub) }
            .getOrElse { return PairingOutcome(false, detail = "pair-verify aborted: ${it.message}") }
        val aes = AirPlayOpenCrypto.derivePairVerifyAes(sharedSecret)
        val ctr = AirPlayOpenCrypto.newAesCtrCipher(aes.key16, aes.iv16, encrypt = true)

        // AirPlay uses the SAME continuous AES-128-CTR keystream: first 64B decrypts server sig, next 64B encrypts client sig
        // R6 (L-5 discipline): a null update() here must abort, not fabricate a zero
        // signature that then fails verification with a misleading reason.
        val serverSig = ctr.update(encServerSig)
            ?: return PairingOutcome(false, detail = "pair-verify server signature decrypt failed")
        val serverMsg = ByteArray(64).apply {
            System.arraycopy(serverDhPub, 0, this, 0, 32)
            System.arraycopy(clientDhPub, 0, this, 32, 32)
        }
        // R6 (M-J): pair-verify is an AUTHENTICATED exchange — a receiver whose Ed25519
        // signature does not verify over (serverDhPub ‖ clientDhPub) is either broken or
        // a MITM presenting its own keys. The old code logged the verdict and continued,
        // making the pairing (and the session key derived from it) unauthenticated.
        // pyatv hard-fails here; so do we, honestly.
        val sigValid = AirPlayOpenCrypto.ed25519Verify(serverEdPub, serverMsg, serverSig)
        SessionTimeline.state("AIRPLAY_PAIR", "serverEdSigValid=$sigValid", connId)
        if (!sigValid) {
            return PairingOutcome(
                ok = false,
                detail = "pair-verify server Ed25519 signature INVALID over (serverDhPub||clientDhPub) — MITM or broken receiver"
            )
        }

        val clientMsg = ByteArray(64).apply {
            System.arraycopy(clientDhPub, 0, this, 0, 32)
            System.arraycopy(serverDhPub, 0, this, 32, 32)
        }
        val clientSig = AirPlayOpenCrypto.ed25519Sign(clientEdSeed, clientMsg)
        val encClientSig = ctr.update(clientSig) ?: return PairingOutcome(false, detail = "AES-CTR encrypt failed")

        // Pair-Verify Step 2: 00 00 00 00 || encClientSig(64)
        val pv2Body = ByteArray(68)
        System.arraycopy(encClientSig, 0, pv2Body, 4, 64)
        val pv2Resp = sendRtsp(wire, "POST", "/pair-verify", "application/octet-stream", pv2Body, devHex, extraHeaders = mapOf("X-Apple-HKP" to "3"))
            ?: return PairingOutcome(false, detail = "pair-verify #2 EOF")
        SessionTimeline.rx("AIRPLAY_PAIR", "legacy pair-verify #2 -> ${pv2Resp.statusLine}", connId)
        if (pv2Resp.statusCode !in 200..299) {
            return PairingOutcome(
                ok = false,
                drmWall = pv2Resp.statusCode == 403 || pv2Resp.statusCode == 470,
                detail = "pv2 ${pv2Resp.statusLine}"
            )
        }
        return PairingOutcome(ok = true, sharedSecret = sharedSecret, detail = "ok")
    }

    /** AirPlay 2 HAP Transient Pair-Setup (SRP-6a 3072-bit, PIN="3939", Flags=0x10). */
    private fun runHapTransientPairing(wire: ControlWire, devHex: String, connId: Int): PairingOutcome {
        val m1 = AirPlayOpenCrypto.encodeTlv8(
            listOf(
                AirPlayOpenCrypto.TLV_METHOD to byteArrayOf(0x00),
                AirPlayOpenCrypto.TLV_STATE to byteArrayOf(0x01),
                AirPlayOpenCrypto.TLV_FLAGS to byteArrayOf(0x10, 0x00, 0x00, 0x00) // Transient flag
            )
        )
        val r2 = sendRtsp(wire, "POST", "/pair-setup", "application/octet-stream", m1, devHex, extraHeaders = mapOf("X-Apple-HKP" to "5"))
            ?: return PairingOutcome(false, detail = "HAP M1 EOF")
        SessionTimeline.rx("AIRPLAY_HAP", "HAP M1 -> ${r2.statusLine} (${r2.body.size}B)", connId)
        if (r2.statusCode !in 200..299) {
            return PairingOutcome(false, drmWall = r2.statusCode == 403 || r2.statusCode == 470, detail = r2.statusLine)
        }
        val tlv2 = AirPlayOpenCrypto.decodeTlv8(r2.body)
        val err2 = tlv2[AirPlayOpenCrypto.TLV_ERROR]?.firstOrNull()?.toInt()
        if (err2 != null && err2 != 0) {
            return PairingOutcome(false, detail = "HAP M2 error=0x${Integer.toHexString(err2 and 0xFF)}")
        }
        val salt = tlv2[AirPlayOpenCrypto.TLV_SALT]
        val serverB = tlv2[AirPlayOpenCrypto.TLV_PUBLIC_KEY]
        if (salt == null || serverB == null) {
            return PairingOutcome(false, detail = "HAP M2 missing salt/pubkey")
        }

        val srp = AirPlayOpenCrypto.computeHapSrp6a(salt, serverB, password = "3939")
            ?: return PairingOutcome(false, detail = "SRP-6a invalid server B")
        val m3 = AirPlayOpenCrypto.encodeTlv8(
            listOf(
                AirPlayOpenCrypto.TLV_STATE to byteArrayOf(0x03),
                AirPlayOpenCrypto.TLV_PUBLIC_KEY to srp.clientPublicA,
                AirPlayOpenCrypto.TLV_PROOF to srp.proofM1
            )
        )
        val r4 = sendRtsp(wire, "POST", "/pair-setup", "application/octet-stream", m3, devHex, extraHeaders = mapOf("X-Apple-HKP" to "5"))
            ?: return PairingOutcome(false, detail = "HAP M3 EOF")
        SessionTimeline.rx("AIRPLAY_HAP", "HAP M3 -> ${r4.statusLine} (${r4.body.size}B)", connId)
        if (r4.statusCode !in 200..299) {
            return PairingOutcome(false, drmWall = r4.statusCode == 403 || r4.statusCode == 470, detail = r4.statusLine)
        }
        val tlv4 = AirPlayOpenCrypto.decodeTlv8(r4.body)
        val err4 = tlv4[AirPlayOpenCrypto.TLV_ERROR]?.firstOrNull()?.toInt()
        if (err4 != null && err4 != 0) {
            return PairingOutcome(false, detail = "HAP M4 error=0x${Integer.toHexString(err4 and 0xFF)}")
        }
        val serverM2 = tlv4[AirPlayOpenCrypto.TLV_PROOF]
        if (serverM2 == null || !serverM2.contentEquals(srp.expectedServerM2)) {
            return PairingOutcome(false, detail = "HAP M4 server proof mismatch")
        }

        val ctrlSalt = "Control-Salt".toByteArray(Charsets.US_ASCII)
        val writeKey = AirPlayOpenCrypto.hkdfSha512(srp.sessionKeyK, ctrlSalt, "Control-Write-Encryption-Key".toByteArray(Charsets.US_ASCII), 32)
        val readKey = AirPlayOpenCrypto.hkdfSha512(srp.sessionKeyK, ctrlSalt, "Control-Read-Encryption-Key".toByteArray(Charsets.US_ASCII), 32)
        val shared32 = srp.sessionKeyK.copyOf(32)
        return PairingOutcome(
            ok = true,
            sharedSecret = shared32,
            hapChannel = AirPlayOpenCrypto.HapChannel(writeKey, readKey),
            detail = "hap_ok"
        )
    }

    private fun extractDataPort(dict: BinaryPlist.Value.Dict?): Int {
        if (dict == null) return 0
        dict.getInt("dataPort")?.let { if (it in 1..65535) return it }
        val streams = dict.getArray("streams").orEmpty()
        for (item in streams) {
            val sd = item as? BinaryPlist.Value.Dict ?: continue
            val dp = sd.getInt("dataPort")
            if (dp != null && dp in 1..65535) return dp
        }
        return 0
    }

    // ------------------------------------------------------------ RTSP Wire + Data Monitor

    private data class RtspResp(
        val statusCode: Int,
        val statusLine: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private fun sendRtsp(
        wire: ControlWire,
        method: String,
        target: String,
        contentType: String?,
        body: ByteArray,
        devHex: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): RtspResp? {
        val sb = StringBuilder(256)
        sb.append("$method $target RTSP/1.0\r\n")
        sb.append("CSeq: ${cseq.getAndIncrement()}\r\n")
        sb.append("X-Apple-Device-ID: 0x$devHex\r\n")
        sb.append("DACP-ID: $dacpId\r\n")
        sb.append("Active-Remote: $activeRemote\r\n")
        sb.append("User-Agent: AirPlay/320.20\r\n")
        // M-5: echo the receiver-assigned session id on the requests that carry one
        // (mirrors AirPlayRtspClient's RECORD/TEARDOWN handling).
        val session = rtspSession
        if (session.isNotEmpty() &&
            (method == "RECORD" || method == "TEARDOWN" || method == "SET_PARAMETER" ||
                (method == "POST" && target == "/feedback"))
        ) {
            sb.append("Session: $session\r\n")
        }
        if (!contentType.isNullOrBlank()) {
            sb.append("Content-Type: $contentType\r\n")
        }
        for ((k, v) in extraHeaders) {
            sb.append("$k: $v\r\n")
        }
        sb.append("Content-Length: ${body.size}\r\n\r\n")
        val headBytes = sb.toString().toByteArray(Charsets.US_ASCII)
        val full = ByteArray(headBytes.size + body.size)
        System.arraycopy(headBytes, 0, full, 0, headBytes.size)
        if (body.isNotEmpty()) System.arraycopy(body, 0, full, headBytes.size, body.size)
        wire.write(full)
        return readRtspResponse(wire, method)
    }

    private fun readRtspResponse(wire: ControlWire, method: String): RtspResp? {
        var statusLine = ""
        var blanks = 0
        while (true) {
            val raw = wire.readLine() ?: return null
            if (raw.isNotEmpty()) {
                statusLine = String(raw, Charsets.ISO_8859_1).trim()
                break
            }
            if (++blanks > 8) return null
        }
        val code = STATUS_RX.find(statusLine)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val headers = HashMap<String, String>()
        while (true) {
            val raw = wire.readLine() ?: return null
            val line = String(raw, Charsets.ISO_8859_1)
            if (line.isBlank()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] = line.substring(idx + 1).trim()
            }
        }
        val declaredLen = headers["content-length"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        if (declaredLen > MAX_BODY_BYTES.toLong()) {
            // L-13: cap raised to 1 MiB (matches AirPlayRtspClient) and truncation is loud.
            log(ProbeLevel.WARN, "AIRPLAY_DYN", "Response Content-Length $declaredLen exceeds ${MAX_BODY_BYTES}B cap; truncating body")
        }
        val contentLen = declaredLen.coerceAtMost(MAX_BODY_BYTES.toLong()).toInt()
        val body = if (contentLen > 0) wire.readExact(contentLen) ?: return null else ByteArray(0)
        // R6 (L-4): drain the REMAINDER beyond the cap — the old truncation left the
        // overflow on the socket, so the next exchange's status line was parsed from
        // body leftovers and the whole control channel desynchronized.
        var drainLeft = declaredLen - contentLen.toLong()
        while (drainLeft > 0L) {
            val chunk = wire.readExact(minOf(drainLeft, 8192L).toInt()) ?: return null
            drainLeft -= chunk.size.toLong()
        }
        // M-5: SETUP establishes the RTSP session id echoed on RECORD/feedback/SET_PARAMETER/TEARDOWN.
        // Only adopt a NON-BLANK id: a re-SETUP reply that omits the Session header (or an
        // error response) must not erase the id already in use for RECORD/TEARDOWN.
        if (method == "SETUP") {
            headers["session"]?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.let { rtspSession = it }
        }
        return RtspResp(code, statusLine, headers, body)
    }

    /** Transparently switches between clear TCP and HAP ChaCha20-Poly1305 framed RTSP I/O. */
    private class ControlWire(sock: Socket) {
        private val rawIn: InputStream = BufferedInputStream(sock.getInputStream(), 4096)
        private val rawOut: OutputStream = sock.getOutputStream()
        private var hap: AirPlayOpenCrypto.HapChannel? = null
        private var decBuf: ByteArray = ByteArray(0)
        private var decPos: Int = 0

        fun upgradeToHap(channel: AirPlayOpenCrypto.HapChannel) {
            hap = channel
            decBuf = ByteArray(0)
            decPos = 0
        }

        fun write(bytes: ByteArray) {
            val ch = hap
            if (ch != null) {
                ch.writeEncrypted(rawOut, bytes)
            } else {
                rawOut.write(bytes)
                rawOut.flush()
            }
        }

        private fun readByte(): Int {
            val ch = hap ?: return rawIn.read()
            if (decPos >= decBuf.size) {
                val block = ch.readEncryptedBlock(rawIn) ?: return -1
                decBuf = block
                decPos = 0
            }
            return decBuf[decPos++].toInt() and 0xFF
        }

        fun readLine(): ByteArray? {
            val buf = ByteArrayOutputStream(128)
            while (true) {
                val b = readByte()
                if (b < 0) return if (buf.size() == 0) null else buf.toByteArray()
                if (b == 0x0A) break
                if (b != 0x0D) buf.write(b)
            }
            return buf.toByteArray()
        }

        fun readExact(count: Int): ByteArray? {
            val out = ByteArray(count)
            var off = 0
            while (off < count) {
                val b = readByte()
                if (b < 0) return null
                out[off++] = b.toByte()
            }
            return out
        }
    }

    private fun startDataRxMonitor(
        sock: Socket,
        host: String,
        port: Int,
        connId: Int,
        onClosed: ((reason: String) -> Unit)?
    ) {
        Thread({
            val buf = ByteArray(1024)
            var reason: String? = null
            // L-15: cap wire dumps at a 64-byte prefix and ~30 timeline lines/s;
            // surplus chunks collapse into a single count line per one-second window.
            var dumpWindowStartMs = 0L
            var dumpsThisWindow = 0
            var suppressedDumps = 0
            fun flushSuppressedDumps() {
                if (suppressedDumps > 0) {
                    SessionTimeline.rx("AIRPLAY_DYN_RX", "...(+$suppressedDumps more chunks, hex dump suppressed)", connId)
                    suppressedDumps = 0
                }
            }
            fun dumpChunk(len: Int) {
                val nowMs = System.currentTimeMillis()
                if (dumpWindowStartMs == 0L || nowMs - dumpWindowStartMs >= 1000L) {
                    flushSuppressedDumps()
                    dumpWindowStartMs = nowMs
                    dumpsThisWindow = 0
                }
                if (dumpsThisWindow < MAX_WIRE_DUMPS_PER_SECOND) {
                    dumpsThisWindow++
                    SessionTimeline.rx("AIRPLAY_DYN_RX", SessionTimeline.formatHexAndText(buf, 0, len, 64), connId)
                } else {
                    suppressedDumps++
                }
            }
            try {
                val inp = sock.getInputStream()
                while (!sock.isClosed) {
                    val n = inp.read(buf)
                    if (n < 0) {
                        SessionTimeline.rx("AIRPLAY_DYN_RX", "EOF (FIN) from $host:$port", connId)
                        reason = "AirPlay dataPort $port EOF from $host"
                        break
                    }
                    if (n > 0) {
                        dumpChunk(n)
                    }
                }
            } catch (t: Throwable) {
                if (!sock.isClosed) {
                    SessionTimeline.err("AIRPLAY_DYN_RX", "Socket read ended $host:$port", t, connId)
                    reason = "AirPlay dataPort $port error: ${t.message}"
                }
            }
            flushSuppressedDumps()
            if (reason != null && !sock.isClosed) {
                runCatching { sock.close() }
                onClosed?.invoke(reason)
            }
        }, "airplay-dyn-rx-c$connId").apply { isDaemon = true; start() }
    }

    private fun failDynamic(sock: Socket?, msg: String, drmWall: Boolean = false): DynamicSessionResult {
        connected.set(false)
        controlSocket = null
        controlWire = null
        val ds = dataSocket
        dataSocket = null
        runCatching { sock?.close() }
        runCatching { ds?.close() } // M-6: the data socket leaks otherwise; close is idempotent
        log(if (drmWall) ProbeLevel.WARN else ProbeLevel.FAIL, "AIRPLAY_DYN", msg)
        return DynamicSessionResult(false, drmWall = drmWall, summary = msg)
    }

    private fun log(level: ProbeLevel, tag: String, message: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, message))
    }

    companion object {
        private val STATUS_RX = Regex("^(?:RTSP|HTTP)/\\d+\\.\\d+\\s+(\\d{3})", RegexOption.IGNORE_CASE)

        /** Response body cap (L-13): 1 MiB, matching AirPlayRtspClient's sane maximum. */
        private const val MAX_BODY_BYTES = 1_048_576

        /**
         * R6 (H-4): the standard 72-byte ekey transport shape — the 16-byte "FLY"
         * (FairPlay) prefix real senders use, followed by 56 random bytes. The dynamic
         * lane never performs the FairPlay handshake itself (see the class KDoc), so the
         * receiver's fairplay_decrypt of this blob fails early and falls to the open
         * zero-key session derivation.
         */
        private val FLY_PREFIX_EKEY = byteArrayOf(
            0x46, 0x50, 0x4C, 0x59, 0x01, 0x02, 0x01, 0x00,
            0x00, 0x00, 0x00, 0x3C, 0x00, 0x00, 0x00, 0x00
        )

        /** Timeline hex-dump budget per monitor site (L-15). */
        private const val MAX_WIRE_DUMPS_PER_SECOND = 30
    }
}
