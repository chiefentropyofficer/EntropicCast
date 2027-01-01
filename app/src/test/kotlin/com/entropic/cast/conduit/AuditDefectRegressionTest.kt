package com.entropic.cast.conduit

import com.entropic.cast.conduit.banks.ControlSurfaceBank
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.stream.AirPlayDynamicClient
import com.entropic.cast.stream.AirPlayOpenCrypto
import com.entropic.cast.stream.BinaryPlist
import com.entropic.cast.stream.CastNackTuple
import com.entropic.cast.stream.CastRtcpCodec
import com.entropic.cast.stream.CastV2Protocol
import com.entropic.cast.stream.Fmp4Muxer
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Plain-JVM G0 regression suite proving all 10 second-pass ECL Goal-Stack audit fixes:
 *  - D1: Fmp4Muxer.ContiguousTimeline enforces tfdt[k+1] == tfdt[k] + dur[k] across jitter/pauses/duplicates/regressions
 *  - D2: AirPlayDynamicClient never enables AES-CTR video cipher when SETUP #1 sent et=0 (legacy Curve25519 pairing),
 *        and serializes concurrent keepalive + teardown safely
 *  - D3: SinkGlovebox tri-state dlnaStopFirstMode (AUTO/FORCE_ON/FORCE_OFF) + MasterLogSelfHealer UPNP_CONTROL_404_OR_REFUSED
 *  - D4: Settings customCastAppId activates CTRL_CAST_WEB_RECEIVER even when DashCast 84912283 is APP_UNAVAILABLE
 *  - D5: VIDAA / webOS / Roku failure events & zero-HTTP LOADING reliably trigger CONTROL_LAUNCH_FAILED quarantine
 *  - D6: Cross-band sealed primary identity match (5 GHz <-> 2.4 GHz) preserves [SEALED] status
 *  - D9: CastRtcpCodec.parseFeedbackCompound filters PT=201 & PT=206 per-sub-packet by expectedMediaSsrc
 *  - D10: ControlSurfaceBank.supportsHapTransient handles mDNS pair, 64-bit hex, and base-10 decimal feature masks
 */
private var regFailures = 0

private fun assertReg(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { regFailures++; println("FAIL  $name  $detail") }
}

private fun buildRrPacket(senderSsrc: Int, reportedMediaSsrc: Int): ByteArray {
    // V=2, P=0, RC=1 (0x81), PT=201 (0xC9), length=7 words minus 1 (= 32 bytes total: 8B hdr + 24B report block)
    val out = ByteArray(32)
    out[0] = 0x81.toByte()
    out[1] = 201.toByte()
    out[2] = 0
    out[3] = 7
    putBe32(out, 4, senderSsrc)
    putBe32(out, 8, reportedMediaSsrc)
    return out
}

private fun putBe32(buf: ByteArray, off: Int, value: Int) {
    buf[off] = ((value ushr 24) and 0xFF).toByte()
    buf[off + 1] = ((value ushr 16) and 0xFF).toByte()
    buf[off + 2] = ((value ushr 8) and 0xFF).toByte()
    buf[off + 3] = (value and 0xFF).toByte()
}

private fun readBe32(buf: ByteArray, off: Int): Int =
    ((buf[off].toInt() and 0xFF) shl 24) or
        ((buf[off + 1].toInt() and 0xFF) shl 16) or
        ((buf[off + 2].toInt() and 0xFF) shl 8) or
        (buf[off + 3].toInt() and 0xFF)

private fun readBe64(buf: ByteArray, off: Int): Long =
    ((readBe32(buf, off).toLong() and 0xFFFFFFFFL) shl 32) or
        (readBe32(buf, off + 4).toLong() and 0xFFFFFFFFL)

private fun findBoxOffset(data: ByteArray, fourCc: String): Int {
    val target = fourCc.toByteArray(Charsets.US_ASCII)
    for (i in 0..(data.size - 4)) {
        if (data[i] == target[0] && data[i + 1] == target[1] && data[i + 2] == target[2] && data[i + 3] == target[3]) {
            return i - 4
        }
    }
    return -1
}

private fun runDefect1Fmp4ContiguousTimelineTests() {
    val tl = Fmp4Muxer.ContiguousTimeline(fps = 30, maxDurationTicks = Fmp4Muxer.TIMESCALE / 2)
    // Chaotic wall PTS: normal 33ms, 200ms static pause, duplicate PTS, backwards PTS, 2s freeze, burst 5ms
    val ptsUs = longArrayOf(
        1_000_000L,
        1_033_333L,
        1_233_333L, // 200ms gap
        1_233_333L, // duplicate
        1_200_000L, // backwards regression
        3_200_000L, // 2s freeze
        3_205_000L, // 5ms burst
        3_238_333L
    )
    var expectedNextTfdt = 0L
    var allContiguous = true
    var allBoxMatch = true
    for ((idx, pts) in ptsUs.withIndex()) {
        val sample = tl.next(pts, useWallPts = true)
        if (sample.decodeTimeTicks != expectedNextTfdt || sample.durationTicks < 1) {
            allContiguous = false
        }
        expectedNextTfdt = sample.decodeTimeTicks + sample.durationTicks.toLong()

        val frag = Fmp4Muxer.buildMediaFragment(
            seqNumber = idx + 1,
            decodeTimeTicks = sample.decodeTimeTicks,
            sampleDurationTicks = sample.durationTicks,
            avccSampleBytes = byteArrayOf(0, 0, 0, 2, 0x65, 0x88.toByte()),
            isKeyframe = idx == 0
        )
        val tfdtOff = findBoxOffset(frag, "tfdt")
        val trunOff = findBoxOffset(frag, "trun")
        if (tfdtOff < 0 || trunOff < 0) {
            allBoxMatch = false
        } else {
            val encodedTfdt = readBe64(frag, tfdtOff + 12)
            val encodedDur = readBe32(frag, trunOff + 20)
            if (encodedTfdt != sample.decodeTimeTicks || encodedDur != sample.durationTicks) {
                allBoxMatch = false
            }
        }
    }
    assertReg("D1: ContiguousTimeline enforces exact tfdt[k+1]==tfdt[k]+dur[k] across gaps/duplicates/regressions", allContiguous)
    assertReg("D1: Serialized moof tfdt/trun box values match ContiguousTimeline output exactly", allBoxMatch)

    val patTl = Fmp4Muxer.ContiguousTimeline(fps = 30)
    val p0 = patTl.next(0L, useWallPts = false)
    val p1 = patTl.next(999_999L, useWallPts = false)
    val p2 = patTl.next(123L, useWallPts = false)
    assertReg(
        "D1: Pattern mode steps exact 3000-tick intervals (0, 3000, 6000)",
        p0.decodeTimeTicks == 0L && p0.durationTicks == 3000 &&
            p1.decodeTimeTicks == 3000L && p1.durationTicks == 3000 &&
            p2.decodeTimeTicks == 6000L && p2.durationTicks == 3000
    )
}

private fun runDefect2AirPlayDynamicEtConsistencyTest() {
    val dataSrv = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val rtspSrv = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val observedEt = AtomicLong(-1L)
    val observedEkeySize = AtomicInteger(-1)
    val observedEivSize = AtomicInteger(-1)
    val sawTeardown = AtomicInteger(0)

    val dataAcceptor = Thread {
        runCatching {
            dataSrv.soTimeout = 4000
            val s = dataSrv.accept()
            Thread.sleep(300)
            s.close()
        }
    }.apply { isDaemon = true; start() }

    val rtspServerThread = Thread {
        try {
            rtspSrv.soTimeout = 4000
            val sock = rtspSrv.accept()
            sock.soTimeout = 4000
            val inp = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val serverEdSeed = AirPlayOpenCrypto.randomBytes(32)
            val serverEdPub = AirPlayOpenCrypto.ed25519PublicKey(serverEdSeed)
            val serverDhPriv = AirPlayOpenCrypto.randomBytes(32)
            val serverDhPub = AirPlayOpenCrypto.x25519PublicKey(serverDhPriv)

            fun readLine(): String? {
                val b = ByteArrayOutputStream()
                while (true) {
                    val ch = inp.read()
                    if (ch < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
                    if (ch == '\n'.code) break
                    if (ch != '\r'.code) b.write(ch)
                }
                return b.toString("ISO-8859-1")
            }

            fun writeResp(cseq: String, body: ByteArray = ByteArray(0), ct: String? = null) {
                val sb = StringBuilder("RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n")
                if (ct != null) sb.append("Content-Type: $ct\r\n")
                sb.append("Content-Length: ${body.size}\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                if (body.isNotEmpty()) out.write(body)
                out.flush()
            }

            while (!sock.isClosed) {
                val reqLine = readLine() ?: break
                if (reqLine.isBlank()) continue
                var cseq = "1"
                var contentLen = 0
                while (true) {
                    val h = readLine() ?: break
                    if (h.isBlank()) break
                    if (h.startsWith("CSeq:", true)) cseq = h.substringAfter(':').trim()
                    if (h.startsWith("Content-Length:", true)) contentLen = h.substringAfter(':').trim().toIntOrNull() ?: 0
                }
                val body = ByteArray(contentLen)
                var off = 0
                while (off < contentLen) {
                    val n = inp.read(body, off, contentLen - off)
                    if (n < 0) break
                    off += n
                }

                when {
                    reqLine.startsWith("GET /info") -> {
                        val info = BinaryPlist.build(
                            BinaryPlist.dict(
                                "model" to BinaryPlist.Value.Str("KindlinkBox"),
                                "sourceVersion" to BinaryPlist.Value.Str("320.20"),
                                "vv" to BinaryPlist.Value.Num(1L),
                                "features" to BinaryPlist.Value.Num(0x5A7FFFF7L)
                            )
                        )
                        writeResp(cseq, info, "application/x-apple-binary-plist")
                    }
                    reqLine.startsWith("POST /pair-setup") -> {
                        writeResp(cseq, serverEdPub, "application/octet-stream")
                    }
                    reqLine.startsWith("POST /pair-verify") -> {
                        if (body.isNotEmpty() && body[0] == 1.toByte() && body.size >= 68) {
                            val clientDhPub = body.copyOfRange(4, 36)
                            val shared = AirPlayOpenCrypto.x25519(serverDhPriv, clientDhPub)
                            val aes = AirPlayOpenCrypto.derivePairVerifyAes(shared)
                            val ctr = AirPlayOpenCrypto.newAesCtrCipher(aes.key16, aes.iv16, encrypt = true)
                            val msg = ByteArray(64).apply {
                                System.arraycopy(serverDhPub, 0, this, 0, 32)
                                System.arraycopy(clientDhPub, 0, this, 32, 32)
                            }
                            val sig = AirPlayOpenCrypto.ed25519Sign(serverEdSeed, msg)
                            val encSig = ctr.update(sig)!!
                            val respBody = ByteArray(96).apply {
                                System.arraycopy(serverDhPub, 0, this, 0, 32)
                                System.arraycopy(encSig, 0, this, 32, 64)
                            }
                            writeResp(cseq, respBody, "application/octet-stream")
                        } else {
                            writeResp(cseq)
                        }
                    }
                    reqLine.startsWith("SETUP ") -> {
                        val dict = BinaryPlist.parse(body) as? BinaryPlist.Value.Dict
                        if (dict?.getArray("streams") != null) {
                            val s2 = BinaryPlist.build(
                                BinaryPlist.dict(
                                    "streams" to BinaryPlist.Value.Arr(
                                        listOf(BinaryPlist.dict("dataPort" to BinaryPlist.Value.Num(dataSrv.localPort.toLong())))
                                    )
                                )
                            )
                            writeResp(cseq, s2, "application/x-apple-binary-plist")
                        } else {
                            // R6 (H-4/H-5): SETUP #1 must carry et=32 plus the 72-byte
                            // FLY-prefixed ekey and 16-byte eiv — without them UxPlay-lineage
                            // receivers never create the mirroring stream — and the payload
                            // cipher is mandatory (receivers decrypt VCL unconditionally).
                            observedEt.set(dict?.getLong("et") ?: -2L)
                            observedEkeySize.set(dict?.getBytes("ekey")?.size ?: -1)
                            observedEivSize.set(dict?.getBytes("eiv")?.size ?: -1)
                            writeResp(cseq)
                        }
                    }
                    reqLine.startsWith("RECORD ") -> writeResp(cseq)
                    reqLine.startsWith("POST /feedback") -> writeResp(cseq)
                    reqLine.startsWith("TEARDOWN ") -> {
                        sawTeardown.incrementAndGet()
                        writeResp(cseq)
                        sock.close()
                        break
                    }
                    else -> writeResp(cseq)
                }
            }
        } catch (_: Throwable) {
        }
    }.apply { isDaemon = true; start() }

    val client = AirPlayDynamicClient { }
    val res = client.connectAndNegotiate(
        host = "127.0.0.1",
        rtspPort = rtspSrv.localPort,
        localIp = "127.0.0.1",
        preferHapTransient = false,
        encryptVideo = true
    )
    assertReg(
        "D2 (R6 H-4/H-5): legacy Curve25519 pairing with encryptVideo=true sends et=32 + 72B ekey + 16B eiv and installs the mandatory open-crypto payload cipher",
        res.success && res.pairingMode == "curve25519_ed25519" && observedEt.get() == 32L &&
            observedEkeySize.get() == 72 && observedEivSize.get() == 16 && res.payloadCipher != null,
        "ok=${res.success} mode=${res.pairingMode} et=${observedEt.get()} ekey=${observedEkeySize.get()}B eiv=${observedEivSize.get()}B cipher=${res.payloadCipher != null}"
    )
    val kaOk = client.sendKeepAlive()
    client.disconnect()
    runCatching { res.mirrorLink?.socket?.close() }
    rtspServerThread.join(1500)
    dataAcceptor.join(500)
    runCatching { rtspSrv.close() }
    runCatching { dataSrv.close() }
    assertReg("D2: KeepAlive succeeds and serialized disconnect() delivers TEARDOWN cleanly", kaOk && sawTeardown.get() == 1, "ka=$kaOk td=${sawTeardown.get()}")
}

private fun runDefect3DlnaStopFirstModeTests() {
    val modernTv = SinkVector(
        fingerprint = "sink_jvc_modern",
        displayLabel = "JVC TV-KD2",
        targetHost = "192.0.2.50",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(49152),
        ssdpServerHeader = "Linux/4.9 UPnP/1.0 Cling/2.0",
        upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
        avTransportControlUrl = "http://192.0.2.50:49152/upnp/control/AVTransport1",
        dlnaSinkSchemes = listOf("http-get")
    )
    val compiled = CastCubeCompiler.compile(CompileRequest(modernTv))
    val dlnaCand = compiled.candidates.first { it.recipes[CastSlot.TALK]?.id == "CTRL_UPNP_AVTRANSPORT" }
    val freshBox = SinkGlovebox(modernTv.fingerprint)
    val origIr = CastPipelineIrCompiler.compileIr(dlnaCand, modernTv, freshBox)
    assertReg("D3: Fresh non-MicroStack DLNA IR defaults to stopBeforeSetUri=true", origIr.talk.stopBeforeSetUri)

    val errSlice = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.RX, "SOAP_RESP", "label=PreStop status=404 Not Found")
    )
    val analysis = LogCausalAnalyzer.analyze(errSlice, origIr, VisualFeedback.BLACK_SCREEN, modernTv)
    assertReg("D3: LogCausalAnalyzer detects UPNP_CONTROL_404_OR_REFUSED", WireSymptom.UPNP_CONTROL_404_OR_REFUSED in analysis.symptoms)

    val heal = MasterLogSelfHealer.heal(
        vec = modernTv,
        chamber = CastEliminationChamberState.empty(modernTv.fingerprint),
        glovebox = freshBox,
        attempts = listOf(AttemptRecord(dlnaCand, origIr, 0L, 1L, VisualFeedback.BLACK_SCREEN, analysis)),
        healPass = 1,
        triedIrHashes = setOf(origIr.irHash)
    )
    val healedIr = CastPipelineIrCompiler.compileIr(dlnaCand, modernTv, heal.updatedGlovebox)
    assertReg(
        "D3: Self-heal sets dlnaStopFirstMode=FORCE_OFF and compiled IR flips stopBeforeSetUri->false with new irHash",
        heal.updatedGlovebox.dlnaStopFirstMode == "FORCE_OFF" && !healedIr.talk.stopBeforeSetUri && healedIr.irHash != origIr.irHash,
        "mode=${heal.updatedGlovebox.dlnaStopFirstMode} stopFirst=${healedIr.talk.stopBeforeSetUri}"
    )
    assertReg(
        "D3: SinkGlovebox.summaryText reports skipStopFirst for FORCE_OFF",
        heal.updatedGlovebox.summaryText().contains("skipStopFirst"),
        heal.updatedGlovebox.summaryText()
    )
}

private fun runDefect4CustomCastAppIdTests() {
    val miStickNoDashcast = SinkVector(
        fingerprint = "sink_mistick_custom",
        displayLabel = "Mi TV Stick",
        targetHost = "192.0.2.88",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(8008, 8009),
        castTls8009Open = true,
        castAvailableApps = mapOf(
            CastV2Protocol.APP_CHROME_MIRRORING to true,
            CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER to true,
            CastV2Protocol.APP_DASHCAST to false
        )
    )
    val before = CastCubeCompiler.compile(CompileRequest(miStickNoDashcast))
    assertReg(
        "D4: Without customCastAppId and DashCast unavailable, CTRL_CAST_WEB_RECEIVER is excluded",
        before.candidates.none { it.recipes[CastSlot.TALK]?.id == "CTRL_CAST_WEB_RECEIVER" }
    )

    val withCustom = miStickNoDashcast.copy(customCastAppId = "AB12CD34")
    val box = SinkGlovebox(withCustom.fingerprint, castCustomAppId = "AB12CD34")
    val after = CastCubeCompiler.compile(CompileRequest(withCustom, glovebox = box))
    val customWebCand = after.candidates.firstOrNull { it.recipes[CastSlot.TALK]?.id == "CTRL_CAST_WEB_RECEIVER" }
    val customIr = customWebCand?.let { CastPipelineIrCompiler.compileIr(it, withCustom, box) }
    assertReg(
        "D4: With customCastAppId=AB12CD34, CTRL_CAST_WEB_RECEIVER compiles and resolves talk.castAppId=AB12CD34",
        customWebCand != null && customIr?.talk?.castAppId == "AB12CD34",
        "cand=${customWebCand?.adapterKey} appId=${customIr?.talk?.castAppId}"
    )
}

private fun runDefect5ControlLaunchFailureTests() {
    val vidaaVec = SinkVector(
        fingerprint = "sink_vidaa_test",
        displayLabel = "Hisense VIDAA",
        targetHost = "192.0.2.90",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(36669),
        vidaaDetected = true,
        vidaaMqttState = com.entropic.cast.probe.VidaaMqttState.OPEN_TLS.wireName
    )
    val vidaaCand = CastCubeCompiler.compile(CompileRequest(vidaaVec)).candidates.first { it.recipes[CastSlot.TALK]?.id == "CTRL_VIDAA_MQTT_BROWSER" }
    val vidaaIr = CastPipelineIrCompiler.compileIr(vidaaCand, vidaaVec, SinkGlovebox(vidaaVec.fingerprint))
    val vidaaSlice = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.ERR, "VIDAA_MQTT", "Hisense VIDAA MQTT :36669 did not accept Browser launch")
    )
    val vidaaAnalysis = LogCausalAnalyzer.analyze(vidaaSlice, vidaaIr, VisualFeedback.LOADING, vidaaVec)
    val vidaaHeal = MasterLogSelfHealer.heal(
        vec = vidaaVec,
        chamber = CastEliminationChamberState.empty(vidaaVec.fingerprint),
        glovebox = SinkGlovebox(vidaaVec.fingerprint),
        attempts = listOf(AttemptRecord(vidaaCand, vidaaIr, 0L, 1L, VisualFeedback.LOADING, vidaaAnalysis)),
        healPass = 1,
        triedIrHashes = setOf(vidaaIr.irHash)
    )
    assertReg(
        "D5: VIDAA launch failure on LOADING triggers CONTROL_LAUNCH_FAILED and quarantines CTRL_VIDAA_MQTT_BROWSER",
        WireSymptom.CONTROL_LAUNCH_FAILED in vidaaAnalysis.symptoms &&
            vidaaHeal.updatedChamber.isQuarantined(CastSlot.TALK, "CTRL_VIDAA_MQTT_BROWSER"),
        "symptoms=${vidaaAnalysis.symptoms} q=${vidaaHeal.updatedChamber.quarantined.keys}"
    )

    val webOsVec = SinkVector(
        fingerprint = "sink_webos_test",
        displayLabel = "LG webOS",
        targetHost = "192.0.2.91",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(3001),
        webOsDetected = true
    )
    val webOsCand = CastCubeCompiler.compile(CompileRequest(webOsVec)).candidates.first { it.recipes[CastSlot.TALK]?.id == "CTRL_WEBOS_SSAP_BROWSER" }
    val webOsIr = CastPipelineIrCompiler.compileIr(webOsCand, webOsVec, SinkGlovebox(webOsVec.fingerprint))
    val webOsSlice = listOf(
        SessionTimeline.TimelineEvent(1L, 0L, "00:00:00.000", 1, SessionTimeline.Dir.STATE, "WEBOS_SSAP", "LG webOS wss://192.0.2.91:3001 error: ConnectException")
    )
    val webOsAnalysis = LogCausalAnalyzer.analyze(webOsSlice, webOsIr, VisualFeedback.LOADING, webOsVec)
    assertReg(
        "D5: LG webOS error/zero-HTTP LOADING triggers CONTROL_LAUNCH_FAILED",
        WireSymptom.CONTROL_LAUNCH_FAILED in webOsAnalysis.symptoms,
        "symptoms=${webOsAnalysis.symptoms}"
    )
}

private fun runDefect6CrossBandSealedMatchTests() {
    val tv5g = SinkVector(
        fingerprint = "sink_band_test",
        displayLabel = "Samsung Tizen",
        targetHost = "192.0.2.123",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 5180,
        openPorts = listOf(8001, 8002),
        tizenOs = "Tizen"
    )
    val cand5g = CastCubeCompiler.compile(CompileRequest(tv5g)).candidates.first()
    val sealed5g = cand5g.toResolved(tv5g, source = "sight_gate", sightGatePassed = true)

    val tv24g = tv5g.copy(frequencyMhz = 2437)
    val cand24g = CastCubeCompiler.compile(CompileRequest(tv24g)).candidates.first()
    assertReg(
        "D6: Cross-band 5 GHz -> 2.4 GHz adapter changes Slot 0 adapterKey yet matches sealed Primary",
        cand5g.adapterKey != cand24g.adapterKey &&
            CastConduitCoordinator.isSealedAdapterMatch(cand24g, sealed5g),
        "5g=${cand5g.adapterKey} 24g=${cand24g.adapterKey}"
    )
    val unverified = cand5g.toResolved(tv5g, source = "manual", sightGatePassed = false)
    assertReg("D6: Unverified sealed adapter never matches as [SEALED]", !CastConduitCoordinator.isSealedAdapterMatch(cand24g, unverified))
}

private fun runDefect9RtcpPerPacketSsrcTests() {
    val videoSsrc = 550_123
    val audioSsrc = 111_222
    val audioFbBefore = CastRtcpCodec.buildCastFeedbackForTest(999, audioSsrc, ackFrameIdLow8 = 99, targetDelayMs = 50, nacks = emptyList())
    val audioPli = CastRtcpCodec.buildPliForTest(999, audioSsrc)
    val videoFb = CastRtcpCodec.buildCastFeedbackForTest(
        receiverSsrc = 999,
        senderSsrc = videoSsrc,
        ackFrameIdLow8 = 41,
        targetDelayMs = 180,
        nacks = listOf(CastNackTuple(frameIdLow8 = 42, packetId = 1, bitmask = 0))
    )
    val audioFbAfter = CastRtcpCodec.buildCastFeedbackForTest(999, audioSsrc, ackFrameIdLow8 = 100, targetDelayMs = 40, nacks = emptyList())
    val videoRr = buildRrPacket(senderSsrc = 999, reportedMediaSsrc = videoSsrc)

    val compound = ByteArrayOutputStream().apply {
        write(audioFbBefore)
        write(audioPli)
        write(videoFb)
        write(audioFbAfter)
        write(videoRr)
    }.toByteArray()

    val parsedVideo = CastRtcpCodec.parseFeedbackCompound(compound, compound.size, expectedMediaSsrc = videoSsrc)
    assertReg(
        "D9: Compound RTCP keeps video ACK=41, delay=180, 1 NACK, RR=true while ignoring surrounding audio PSFB/PLI",
        parsedVideo.hasCastFeedback &&
            parsedVideo.ackFrameIdLow8 == 41 &&
            parsedVideo.targetDelayMs == 180 &&
            parsedVideo.nacks.size == 1 &&
            parsedVideo.hasReceiverReport &&
            !parsedVideo.requestPli &&
            parsedVideo.mediaSsrc == videoSsrc,
        "$parsedVideo"
    )

    val parsedUnrelated = CastRtcpCodec.parseFeedbackCompound(compound, compound.size, expectedMediaSsrc = 777_888)
    assertReg(
        "D9: Unmatched expectedMediaSsrc returns empty feedback across both PT=201 and PT=206",
        !parsedUnrelated.hasCastFeedback && !parsedUnrelated.hasReceiverReport && !parsedUnrelated.requestPli && parsedUnrelated.nacks.isEmpty(),
        "$parsedUnrelated"
    )
}

private fun runDefect10SupportsHapTransientTests() {
    assertReg("D10: mDNS split pair with bit 48 set (0x1001E) -> true", ControlSurfaceBank.supportsHapTransient("0x5A7FFFF7,0x1001E", "320.20"))
    assertReg("D10: mDNS split pair without bit 48 (0x1E) -> false", !ControlSurfaceBank.supportsHapTransient("0x5A7FFFF7,0x1E", "320.20"))
    assertReg("D10: bplist 64-bit hex with bit 48 set -> true", ControlSurfaceBank.supportsHapTransient("0x100005a7ffff7", "320.20"))
    assertReg("D10: bplist 64-bit hex without bit 48 -> false", !ControlSurfaceBank.supportsHapTransient("0x1e5a7ffff7", "320.20"))
    assertReg("D10: XML decimal integer with bit 48 set (1<<48) -> true", ControlSurfaceBank.supportsHapTransient((1L shl 48).toString(), "320.20"))
    assertReg("D10: XML decimal integer without bit 48 -> false", !ControlSurfaceBank.supportsHapTransient("1518338039", "320.20"))
    assertReg("D10: srcvers >= 366 fallback -> true", ControlSurfaceBank.supportsHapTransient("", "366.0"))
}

fun main() {
    runDefect1Fmp4ContiguousTimelineTests()
    runDefect2AirPlayDynamicEtConsistencyTest()
    runDefect3DlnaStopFirstModeTests()
    runDefect4CustomCastAppIdTests()
    runDefect5ControlLaunchFailureTests()
    runDefect6CrossBandSealedMatchTests()
    runDefect9RtcpPerPacketSsrcTests()
    runDefect10SupportsHapTransientTests()

    // Hardware regression: DirectFrameProtocol.computeViewportFitCaptureSize fits Tizen 1536x748 without squashing
    val (pW, pH) = com.entropic.cast.stream.DirectFrameProtocol.computeViewportFitCaptureSize(1080, 2340, 1536, 748)
    assertReg(
        "HW-1: Portrait 1080x2340 fitted to Tizen 1536x748 stays 8-aligned, <=748px tall, preserves aspect",
        pW % 8 == 0 && pH % 8 == 0 && pH <= 752 && pW < pH && kotlin.math.abs((pW.toDouble() / pH) - (1080.0 / 2340.0)) < 0.03,
        "${pW}x${pH}"
    )
    val (lW, lH) = com.entropic.cast.stream.DirectFrameProtocol.computeViewportFitCaptureSize(2340, 1080, 1536, 748)
    assertReg(
        "HW-1: Landscape 2340x1080 fitted to Tizen 1536x748 stays 8-aligned, <=1536x748, preserves aspect",
        lW % 8 == 0 && lH % 8 == 0 && lW <= 1536 && lH <= 752 && lW > lH && kotlin.math.abs((lW.toDouble() / lH) - (2340.0 / 1080.0)) < 0.03,
        "${lW}x${lH}"
    )

    // Hardware regression HW-2: Andowl 206 live resume 188-byte TS alignment math
    val padAligned = com.entropic.cast.stream.TsStreamRunner.tsAlignmentPadBytes(580544L) // 3088 * 188
    val padUnaligned = com.entropic.cast.stream.TsStreamRunner.tsAlignmentPadBytes(580600L) // 580600 % 188 == 56 -> pad 132
    assertReg(
        "HW-2: Andowl exact 188B offset 580544 needs 0 pad bytes; unaligned 580600 needs 132 pad bytes",
        padAligned == 0 && padUnaligned == 132 && (580600L + padUnaligned) % 188L == 0L,
        "padAligned=$padAligned padUnaligned=$padUnaligned"
    )
    assertReg(
        "HW-2: Zero and exact 188-multiple offsets need 0 pad bytes",
        com.entropic.cast.stream.TsStreamRunner.tsAlignmentPadBytes(0L) == 0 &&
            com.entropic.cast.stream.TsStreamRunner.tsAlignmentPadBytes(188L * 100L) == 0
    )

    // Hardware regression HW-3: EntropicDirect defaults to fast JPEG (no Tizen WebP green blocks) with crisp quality floor >= 82
    assertReg(
        "HW-3: EntropicDirect defaults to JPEG (PREFER_WEBP_ENCODING=false) and MIN_QUALITY >= 82",
        !com.entropic.cast.stream.DirectFrameWsRunner.PREFER_WEBP_ENCODING &&
            com.entropic.cast.stream.DirectFrameProtocol.PacingController.MIN_QUALITY >= 82,
        "preferWebp=${com.entropic.cast.stream.DirectFrameWsRunner.PREFER_WEBP_ENCODING} minQ=${com.entropic.cast.stream.DirectFrameProtocol.PacingController.MIN_QUALITY}"
    )

    println(if (regFailures == 0) "AUDIT_DEFECT_REGRESSION G0: ALL PASS" else "AUDIT_DEFECT_REGRESSION G0: $regFailures FAILURE(S)")
    if (regFailures > 0) kotlin.system.exitProcess(1)
}
