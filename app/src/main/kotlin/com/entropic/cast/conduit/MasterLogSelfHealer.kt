package com.entropic.cast.conduit

import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.stream.MuxProfile
import java.util.Locale

/**
 * Wire-level failure classes parsed deterministically from the in-memory Master Log
 * ([SessionTimeline.TimelineEvent] slices) for an individual casting attempt.
 */
enum class WireSymptom(val label: String, val causalSlots: List<CastSlot>) {
    VPN_INTERCEPT(
        "Local VPN/proxy intercepted receiver traffic",
        listOf(CastSlot.LINK)
    ),
    CLOSED_DRM_WALL(
        "Receiver enforces FairPlay/closed DRM with no open lane",
        listOf(CastSlot.TRUST)
    ),
    TAIL_RANGE_SEEK_STORM(
        "Receiver issued non-zero HTTP Range tail seeks (416/seek loop)",
        listOf(CastSlot.PACK, CastSlot.SEND)
    ),
    UPNP_714_OR_402(
        "UPnP rejected MIME/DIDL metadata (error 714/402)",
        listOf(CastSlot.PACK, CastSlot.TALK)
    ),
    UPNP_701_BUSY(
        "UPnP renderer refused transition while busy (error 701/716)",
        listOf(CastSlot.TALK)
    ),
    UPNP_CONTROL_404_OR_REFUSED(
        "UPnP control URL returned 404 or refused connection",
        listOf(CastSlot.TALK, CastSlot.LINK)
    ),
    ZERO_HTTP_FETCH_AFTER_PLAY(
        "Receiver accepted Play but never fetched stream over HTTP",
        listOf(CastSlot.TALK, CastSlot.PACK, CastSlot.SEND)
    ),
    EARLY_CLIENT_FIN_RST(
        "Receiver opened stream then closed early (FIN/RST)",
        listOf(CastSlot.VIDEO, CastSlot.PACK, CastSlot.SEND)
    ),
    HLS_PLAYLIST_WITHHELD_OR_STALL(
        "HLS playlist withheld (503) or segment fetch missed",
        listOf(CastSlot.PACK, CastSlot.VIDEO)
    ),
    SLOW_OR_STALLED_STREAM(
        "Stream bytes flowed but receiver stayed loading/black",
        listOf(CastSlot.VIDEO, CastSlot.PACK, CastSlot.SEND)
    ),
    AIRPLAY_7100_NO_PICTURE(
        "AirPlay 7100 accepted socket/frames with no visible picture",
        listOf(CastSlot.VIDEO, CastSlot.PACK, CastSlot.SUSTAIN)
    ),
    RTSP_ECONNREFUSED_COOLDOWN(
        "AirPlay RTSP refused connection (receiver cooldown/busy)",
        listOf(CastSlot.TALK, CastSlot.SUSTAIN)
    ),
    RTSP_REJECTED(
        "DLNA receiver rejected or did not connect to rtsp:// stream",
        listOf(CastSlot.PACK, CastSlot.SEND)
    ),
    CAST_STREAMING_FAILED(
        "Google Cast Streaming (0F5096E8) failed OFFER/ANSWER or UDP lock; fall back to CC1AD845",
        listOf(CastSlot.TALK, CastSlot.SURFACE, CastSlot.PACK)
    ),
    CAST_DASHCAST_FAILED(
        "Google Cast Web Receiver (DashCast) failed to launch; fall back to CC1AD845",
        listOf(CastSlot.TALK, CastSlot.PACK)
    ),
    CONTROL_LAUNCH_FAILED(
        "Control protocol failed to launch receiver surface",
        listOf(CastSlot.TALK, CastSlot.TRUST)
    ),
    BROWSER_DIRECT_FAILED(
        "Browser EntropicDirect canvas failed; fall back to Browser MSE / MJPEG",
        listOf(CastSlot.PACK, CastSlot.SEND)
    ),
    CAPTURE_OR_ENCODER_ERROR(
        "Local capture or H.264 encoder threw an error",
        listOf(CastSlot.VIDEO)
    )
}

data class CausalAnalysis(
    val symptoms: List<WireSymptom>,
    val causalSlots: List<CastSlot>,
    val httpReqCount: Int,
    val nonZeroRangeCount: Int,
    val soapPlayOk: Boolean,
    val soapErrorCodes: List<String>,
    val tcpBytesSent: Long,
    val earlyClientFin: Boolean,
    val playlistWithheldCount: Int,
    val summary: String
)

data class AttemptRecord(
    val adapter: CompiledCastAdapter,
    val ir: CastPipelineIR,
    val startSeq: Long,
    val endSeq: Long,
    val feedback: VisualFeedback,
    val analysis: CausalAnalysis,
    val recordedAtMs: Long = System.currentTimeMillis(),
    /**
     * M-15: true when this attempt outlived the SessionTimeline ring — the causal slice was
     * missing [eventsLostToWrap] opening events, so the analysis ran on the retained tail
     * only. The healer consumes these as evidence-completeness flags, never silently.
     */
    val sliceWrapped: Boolean = false,
    val eventsLostToWrap: Long = 0L
)

enum class HealStatus { HEALED, HARD_BLOCKED, EXHAUSTED }

data class HealResult(
    val status: HealStatus,
    val healPass: Int,
    val updatedGlovebox: SinkGlovebox,
    val updatedChamber: CastEliminationChamberState,
    val healedCandidates: List<CompiledCastAdapter>,
    val mutations: List<String>,
    val summary: String,
    val blockerReason: String = ""
)

/**
 * Audits a single casting attempt's Master Log event slice and attributes the failure
 * to concrete wire symptoms and ConduitCube slots.
 */
object LogCausalAnalyzer {

    private val rangeRegex = Regex("""range:\s*bytes=(\d+)-""", RegexOption.IGNORE_CASE)
    private val soapErrRegex = Regex("""errorCode=(\d+)""", RegexOption.IGNORE_CASE)
    private val upnpErrTagRegex = Regex("""<errorCode>\s*(\d+)\s*</errorCode>""", RegexOption.IGNORE_CASE)
    private val totalBytesRegex = Regex("""totalBytes=(\d+)""")

    /**
     * A real seek storm is a LOOP: several far-from-EOF seeks and/or 416 responses in one
     * session. The verified Andowl/Q-713 sized-TS baseline instead issues exactly one or two
     * legal tail probes (EOF-188KB / EOF-512KB) per session, which must never count.
     */
    private const val TAIL_RANGE_STORM_THRESHOLD = 3

    /** Tail probes legally land within 512 KiB + alignment of the declared sized-TS EOF. */
    private const val TAIL_PROBE_WINDOW_BYTES = 600_000L

    /** RTSP wire tags emitted by the classic/dynamic AirPlay clients (not the local DLNA RTSP server). */
    private val rtspWireTags = setOf("RTSP", "AIRPLAY_PAIR", "AIRPLAY_RTSP")

    fun analyze(
        events: List<SessionTimeline.TimelineEvent>,
        ir: CastPipelineIR,
        feedback: VisualFeedback,
        vec: SinkVector,
        /**
         * R6: true when the attempt's causal slice lost its OPENING events to ring
         * wraparound (see [AttemptRecord.sliceWrapped]). Absence-of-early-evidence
         * symptoms (ZERO_HTTP_FETCH_AFTER_PLAY) are then suppressed — the Play-200 and
         * the receiver's first HTTP fetches may have been evicted from the ring, so
         * "no fetch after play" would fire on incomplete evidence and drive permanent
         * glovebox mutations from a misdiagnosis.
         */
        headEvidenceWrapped: Boolean = false
    ): CausalAnalysis {
        val symptoms = LinkedHashSet<WireSymptom>()
        val soapErrors = LinkedHashSet<String>()

        var httpReqCount = 0
        var nonZeroRangeCount = 0
        var stormRangeCount = 0
        var soapPlayOk = false
        var soap404OrRefused = false
        var sawNoFetch = false
        var maxTcpBytes = 0L
        var sawTcpClose = false
        var earlyClientFin = false
        // R6: mid-stream receiver FIN/RST observed on TCP_RX — recorded but NOT decided
        // here: at that point maxTcpBytes is still 0 (TCP_CLOSE carries the authoritative
        // final totalBytes), so the old code set earlyClientFin unconditionally and the
        // 1 MiB "closed early" threshold never applied on the primary path.
        var receiverFinOrRstSeen = false
        var playlistWithheld = 0
        var sawAirPlayWriteOrRx = false
        var sawRtspRefused = false
        var sawRtspRejected = false
        var sawCastStreamingFailed = false
        var sawCastDashcastFailed = false
        var sawControlLaunchFailed = false
        var sawBrowserDirectFailed = false
        var sawEncoderErr = false
        var sawVpnIntercept = vec.proxyIntercepted
        var sawFairPlay = false

        for (e in events) {
            val d = e.detail
            val dl = d.lowercase(Locale.ROOT)
            val tag = e.tag

            // M-14: VPN classification lives in the probe layer (CastProbeEngine link-aware
            // heuristic feeding vec.proxyIntercepted, plus the structured vpnIntercept=true
            // summary field). Raw log-text IP sniffing is GONE: a TV legitimately numbered in
            // 100.64.0.0/10 whose own IP appeared in a connect-error line used to false-positive
            // VPN_INTERCEPT and hard-block self-heal for a non-VPN network.
            if ("vpnintercept=true" in dl) {
                sawVpnIntercept = true
            }
            if ("fairplay" in dl || "drm_wall" in dl || (tag in rtspWireTags && ("403" in d || "470" in d))) {
                sawFairPlay = true
            }
            if ("did not connect to rtsp://" in dl || "rejected rtsp://" in dl) {
                sawRtspRejected = true
            }

            when (tag) {
                "HTTP_REQ" -> {
                    httpReqCount++
                    val m = rangeRegex.find(d)
                    val startByte = m?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                    if (startByte > 0L) {
                        nonZeroRangeCount++
                        // The sized-TS baseline's legal tail duration probe (one seek near EOF)
                        // must never count toward a storm; only far-from-EOF seeks do.
                        val isBaselineTailProbe = ir.pack.container == PackContainer.MPEG_TS_SIZED_1H &&
                            startByte >= (MuxProfile.MPEG_TS.declaredContentLengthBytes ?: 0L) - TAIL_PROBE_WINDOW_BYTES
                        if (!isBaselineTailProbe) stormRangeCount++
                    }
                }
                "HTTP_RESP" -> {
                    if ("playlist withheld" in dl || "503 " in d) {
                        playlistWithheld++
                    }
                    if ("416 " in d) {
                        nonZeroRangeCount++
                        stormRangeCount++
                    }
                }
                "RTSP_NO_CLIENT" -> {
                    sawRtspRejected = true
                }
                "CASTV2_ANSWER", "CASTV2_OFFER", "CAST_RTP", "CAST_RTP_ENC" -> {
                    if (ir.talk.protocol == TalkProtocol.GOOGLE_CAST_STREAMING &&
                        (e.dir == SessionTimeline.Dir.ERR || "rejected offer" in dl || "timed out" in dl || "failed" in dl)
                    ) {
                        sawCastStreamingFailed = true
                    }
                }
                "CASTV2_AUTH", "CASTV2", "CASTV2_RX", "CASTV2_LAUNCH", "CASTV2_HB" -> {
                    if (ir.talk.protocol == TalkProtocol.GOOGLE_CAST_STREAMING &&
                        (e.dir == SessionTimeline.Dir.ERR || "launch_error" in dl || "launch failed" in dl)
                    ) {
                        sawCastStreamingFailed = true
                    }
                    if (ir.talk.recipeId == "CTRL_CAST_WEB_RECEIVER" &&
                        (e.dir == SessionTimeline.Dir.ERR || "launch_error" in dl || "launch failed" in dl || "not_found" in dl)
                    ) {
                        sawCastDashcastFailed = true
                    }
                }
                "SOAP_RESP", "DLNA_STATE" -> {
                    if ("label=play" in dl && "status=200" in dl) {
                        soapPlayOk = true
                    }
                    if ("status=404" in dl) {
                        soap404OrRefused = true
                    }
                    soapErrRegex.findAll(d).forEach { soapErrors += it.groupValues[1] }
                    upnpErrTagRegex.findAll(d).forEach { soapErrors += it.groupValues[1] }
                }
                "SOAP_ERR" -> {
                    if ("econnrefused" in dl || "connectexception" in dl || "filenotfound" in dl || "404" in d) {
                        soap404OrRefused = true
                    }
                }
                "DLNA_NO_FETCH" -> {
                    sawNoFetch = true
                }
                "TCP_CLOSE" -> {
                    sawTcpClose = true
                    val b = totalBytesRegex.find(d)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                    if (b > maxTcpBytes) maxTcpBytes = b
                    // R6: decide "closed early" HERE, against the authoritative final byte
                    // count — the receiver may stream tens of MB and only then close.
                    if (("receiver_fin" in dl || "receiver_rst" in dl || receiverFinOrRstSeen) && b < 1_048_576L) {
                        earlyClientFin = true
                    }
                }
                "TCP_STAT" -> {
                    // R6: periodic throughput stats carry the running totalBytes — keep
                    // maxTcpBytes fresh so the summary's txBytes reflects the whole session.
                    val b = totalBytesRegex.find(d)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                    if (b > maxTcpBytes) maxTcpBytes = b
                }
                "TCP_RX" -> {
                    if ("fin (eof)" in dl || "reset" in dl) {
                        receiverFinOrRstSeen = true
                    }
                }
                "AIRPLAY_7100_RX", "AIRPLAY_DYN_RX", "AIRPLAY_CODEC", "AIRPLAY_STREAM" -> {
                    sawAirPlayWriteOrRx = true
                    if (e.dir == SessionTimeline.Dir.ERR && ("mediacodec" in dl || "encoder" in dl)) {
                        sawEncoderErr = true
                    }
                }
                "AIRPLAY_DRM_GATE" -> {
                    sawFairPlay = true
                }
                "CONDUIT_TRANSIENT", "RTSP", "RTSP_CONN", "RTSP_TX", "AIRMIRROR", "AIRPLAY_DYN", "AIRPLAY_DYN_INFO" -> {
                    // R8-L4: "AIRPLAY_DYN_RX" was listed here too, but the first-match-wins
                    // branch above already consumes it — the second entry was dead and a
                    // latent trap if tag usage ever shifted.
                    if ("econnrefused" in dl || "connection refused" in dl || "cooldown" in dl) {
                        sawRtspRefused = true
                    }
                }
                "WS_DIRECT" -> {
                    if (e.dir == SessionTimeline.Dir.ERR) {
                        sawBrowserDirectFailed = true
                    }
                }
                "HLS", "HLS_ENC_FMT", "MPEG_TS", "CAPTURE", "CAPTURE_HUB", "CAPTURE_SVC", "EGL_PACER", "ENC_CFG", "ENC_FMT", "WS_MSE", "RTSP_ENC", "FMP4_HTTP" -> {
                    if (e.dir == SessionTimeline.Dir.ERR) {
                        sawEncoderErr = true
                    }
                }
                "TIZEN_WS", "WEBOS_SSAP", "VIDAA_MQTT", "ROKU_ECP" -> {
                    if (e.dir == SessionTimeline.Dir.ERR ||
                        "unauthorized" in dl ||
                        "fail:" in dl ||
                        "failed" in dl ||
                        "rejected" in dl ||
                        "did not accept" in dl ||
                        "error:" in dl ||
                        "timed out" in dl
                    ) {
                        sawControlLaunchFailed = true
                    }
                }
                // Low-15: the exact-tag "DLNA" analyzer branch was dead — no emitter produces
                // that tag (the ~40 other consumed tags are verified against emitters). The
                // SOAP error paths that matter all arrive on SOAP_RESP/SOAP_ERR/DLNA_STATE.
            }
        }

        if (sawVpnIntercept) symptoms += WireSymptom.VPN_INTERCEPT
        if (sawFairPlay && !vec.hasAnyAutomatedOpenLane) {
            symptoms += WireSymptom.CLOSED_DRM_WALL
        }
        if (sawRtspRejected || (ir.pack.container == PackContainer.RTSP_RTP_H264 && (feedback == VisualFeedback.BLACK_SCREEN || feedback == VisualFeedback.NO_DISPLAY || feedback == VisualFeedback.ERROR))) {
            symptoms += WireSymptom.RTSP_REJECTED
        }
        if (sawCastStreamingFailed || (ir.talk.protocol == TalkProtocol.GOOGLE_CAST_STREAMING && (feedback == VisualFeedback.BLACK_SCREEN || feedback == VisualFeedback.NO_DISPLAY || feedback == VisualFeedback.ERROR))) {
            symptoms += WireSymptom.CAST_STREAMING_FAILED
        }
        if (sawCastDashcastFailed) {
            symptoms += WireSymptom.CAST_DASHCAST_FAILED
        }
        val isAutomatedControlLaunch = ir.talk.protocol == TalkProtocol.TIZEN_BROWSER_MSE ||
            ir.talk.protocol == TalkProtocol.LG_WEBOS_SSAP ||
            ir.talk.protocol == TalkProtocol.HISENSE_VIDAA_MQTT ||
            ir.talk.protocol == TalkProtocol.ROKU_ECP
        if (sawControlLaunchFailed ||
            (!headEvidenceWrapped && isAutomatedControlLaunch && httpReqCount == 0 && !sawBrowserDirectFailed &&
                feedback in setOf(VisualFeedback.BLACK_SCREEN, VisualFeedback.LOADING, VisualFeedback.NO_DISPLAY, VisualFeedback.ERROR))
        ) {
            symptoms += WireSymptom.CONTROL_LAUNCH_FAILED
        }
        val directBrowserSurfaceReached = httpReqCount > 0 || headEvidenceWrapped
        if (sawBrowserDirectFailed ||
            (ir.pack.container == PackContainer.DIRECT_FRAME_WS &&
                directBrowserSurfaceReached &&
                feedback in setOf(VisualFeedback.BLACK_SCREEN, VisualFeedback.LOADING, VisualFeedback.ERROR))
        ) {
            symptoms += WireSymptom.BROWSER_DIRECT_FAILED
        }
        // A single non-zero Range is NOT a storm: the verified sized-TS baseline legally
        // tail-probes once per session. Require a real loop (repeated far-from-EOF seeks
        // and/or 416s) before the symptom — and the permanent sized-TS quarantine it triggers —
        // can ever fire (protects the "preserve verified baselines" wall).
        if (stormRangeCount >= TAIL_RANGE_STORM_THRESHOLD) symptoms += WireSymptom.TAIL_RANGE_SEEK_STORM
        if ("714" in soapErrors || "402" in soapErrors || "704" in soapErrors) {
            symptoms += WireSymptom.UPNP_714_OR_402
        }
        if ("701" in soapErrors || "716" in soapErrors) {
            symptoms += WireSymptom.UPNP_701_BUSY
        }
        if (soap404OrRefused) {
            symptoms += WireSymptom.UPNP_CONTROL_404_OR_REFUSED
        }
        if (ir.talk.protocol == TalkProtocol.UPNP_AVTRANSPORT && ir.pack.container != PackContainer.RTSP_RTP_H264 &&
            !headEvidenceWrapped && (sawNoFetch || (soapPlayOk && httpReqCount == 0))
        ) {
            // (headEvidenceWrapped gates the absence-of-early-evidence form: with the
            // slice's opening events evicted, httpReqCount==0 proves nothing.)
            symptoms += WireSymptom.ZERO_HTTP_FETCH_AFTER_PLAY
        }
        if (earlyClientFin && ir.talk.protocol == TalkProtocol.UPNP_AVTRANSPORT) {
            symptoms += WireSymptom.EARLY_CLIENT_FIN_RST
        }
        if (playlistWithheld > 0 && ir.pack.container == PackContainer.HLS_LIVE) {
            symptoms += WireSymptom.HLS_PLAYLIST_WITHHELD_OR_STALL
        }
        if (ir.talk.protocol == TalkProtocol.UPNP_AVTRANSPORT &&
            httpReqCount > 0 &&
            !earlyClientFin &&
            (feedback == VisualFeedback.LOADING || feedback == VisualFeedback.BLACK_SCREEN || feedback == VisualFeedback.BUFFERING)
        ) {
            symptoms += WireSymptom.SLOW_OR_STALLED_STREAM
        }
        if (ir.talk.protocol == TalkProtocol.AIRPLAY_CLASSIC || ir.talk.protocol == TalkProtocol.AIRPLAY_DYNAMIC) {
            if (sawRtspRefused) symptoms += WireSymptom.RTSP_ECONNREFUSED_COOLDOWN
            if (sawAirPlayWriteOrRx || feedback == VisualFeedback.BLACK_SCREEN || feedback == VisualFeedback.LOADING) {
                symptoms += WireSymptom.AIRPLAY_7100_NO_PICTURE
            }
        }
        if (sawEncoderErr) {
            symptoms += WireSymptom.CAPTURE_OR_ENCODER_ERROR
        }

        val orderedSlots = LinkedHashSet<CastSlot>()
        for (s in symptoms) orderedSlots += s.causalSlots
        orderedSlots += feedback.attributionSlots

        val symText = if (symptoms.isEmpty()) {
            "no explicit wire fault (events=${events.size}, httpReqs=$httpReqCount, bytes=$maxTcpBytes)"
        } else {
            symptoms.joinToString("; ") { it.name }
        }
        val summary = buildString {
            append("${ir.pack.container.name} -> ${feedback.wireName}: $symText")
            if (soapErrors.isNotEmpty()) append(" soapErr=$soapErrors")
            if (httpReqCount > 0) append(" httpReqs=$httpReqCount")
            if (nonZeroRangeCount > 0) append(" rangeSeeks=$nonZeroRangeCount")
            if (stormRangeCount > 0) append(" stormSeeks=$stormRangeCount")
            if (sawTcpClose || maxTcpBytes > 0L) append(" txBytes=$maxTcpBytes")
        }

        return CausalAnalysis(
            symptoms = symptoms.toList(),
            causalSlots = orderedSlots.toList(),
            httpReqCount = httpReqCount,
            nonZeroRangeCount = nonZeroRangeCount,
            soapPlayOk = soapPlayOk,
            soapErrorCodes = soapErrors.toList(),
            tcpBytesSent = maxTcpBytes,
            earlyClientFin = earlyClientFin,
            playlistWithheldCount = playlistWithheld,
            summary = summary
        )
    }
}

/**
 * Automated ConduitCube self-healing engine (8-slot algebraic v2).
 *
 * When all top candidates fail, inspects the Master Log causal analyses across attempts,
 * diagnoses where ConduitCube's own 8-slot construction broke against the receiver's wire
 * behavior, mutates SinkGlovebox + chamber quarantines surgically, and synthesizes strictly
 * novel CastPipelineIR candidates (capped at [MAX_HEAL_PASSES] passes; halts cleanly on hard walls).
 */
object MasterLogSelfHealer {

    const val MAX_HEAL_PASSES = 2

    fun heal(
        vec: SinkVector,
        chamber: CastEliminationChamberState,
        glovebox: SinkGlovebox,
        attempts: List<AttemptRecord>,
        healPass: Int,
        triedIrHashes: Set<String>,
        captureSource: CaptureSource = CaptureSource.LIVE_SCREEN
    ): HealResult {
        if (healPass > MAX_HEAL_PASSES) {
            return HealResult(
                status = HealStatus.EXHAUSTED,
                healPass = healPass,
                updatedGlovebox = glovebox,
                updatedChamber = chamber,
                healedCandidates = emptyList(),
                mutations = emptyList(),
                summary = "Self-heal limit reached ($MAX_HEAL_PASSES passes) across ${attempts.size} attempts.",
                blockerReason = "All automatic 8-slot repair passes exhausted. Check Master Log for exact receiver response."
            )
        }

        val allSymptoms = attempts.flatMap { it.analysis.symptoms }.toSet()

        // Hard wall #1: local VPN/firewall intercept (probe-layer link-aware heuristic;
        // M-14 removed the log-text CGNAT-IP sniffing that false-positived on receiver IPs)
        if (vec.proxyIntercepted || WireSymptom.VPN_INTERCEPT in allSymptoms) {
            val reason = "Local VPN/firewall intercepted LAN traffic to ${vec.targetHost} (probe-layer VPN intercept heuristic). Disable or bypass local LAN/RFC1918 in your VPN app, then re-probe."
            return HealResult(
                status = HealStatus.HARD_BLOCKED,
                healPass = healPass,
                updatedGlovebox = glovebox,
                updatedChamber = chamber,
                healedCandidates = emptyList(),
                mutations = emptyList(),
                summary = "Stopped self-heal: VPN/proxy intercept detected.",
                blockerReason = reason
            )
        }

        // Hard wall #2: closed DRM receiver with no open protocol lanes
        if ((vec.drmWallDetected || WireSymptom.CLOSED_DRM_WALL in allSymptoms) && !vec.hasAnyAutomatedOpenLane) {
            val reason = "Receiver ${vec.displayLabel} enforces FairPlay/closed DRM with no open Cast, DLNA, browser, or unencrypted AirPlay port."
            return HealResult(
                status = HealStatus.HARD_BLOCKED,
                healPass = healPass,
                updatedGlovebox = glovebox,
                updatedChamber = chamber,
                healedCandidates = emptyList(),
                mutations = emptyList(),
                summary = "Stopped self-heal: FairPlay/closed DRM wall.",
                blockerReason = reason
            )
        }

        var box = glovebox
        var nextChamber = chamber
        val mutations = ArrayList<String>()
        val slotsPatchedByGlovebox = LinkedHashSet<CastSlot>()

        fun pickAlternateTsMime(): String {
            val mimes = vec.dlnaSinkMimes.map { it.lowercase(Locale.ROOT) }
            val candidates = listOf("video/vnd.dlna.mpeg-tts", "video/mpeg", "video/mp2t", "video/x-mpegts")
            val cur = box.dlnaMimeOverride.lowercase(Locale.ROOT)
            for (c in candidates) {
                if (c != cur && mimes.any { it.contains(c) }) return c
            }
            return if (cur == "video/mpeg") "video/vnd.dlna.mpeg-tts" else "video/mpeg"
        }

        // 0a. DLNA RTSP rejected -> quarantine CONT_RTSP_RTP_H264 so Live TS / HLS takes over
        if (WireSymptom.RTSP_REJECTED in allSymptoms) {
            nextChamber = CastEliminationChamber.quarantineSlotRecipe(
                nextChamber, CastSlot.PACK, "CONT_RTSP_RTP_H264", "self_heal:rtsp_rejected"
            )
            mutations += "CONT quarantined CONT_RTSP_RTP_H264 (renderer ignored/rejected rtsp:// scheme)"
        }

        // 0b. Google Cast Streaming 0F5096E8 failed -> quarantine CTRL_CAST_STREAMING_0F5096E8 so CC1AD845 HLS/fMP4 takes over
        if (WireSymptom.CAST_STREAMING_FAILED in allSymptoms) {
            nextChamber = CastEliminationChamber.quarantineSlotRecipe(
                nextChamber, CastSlot.TALK, "CTRL_CAST_STREAMING_0F5096E8", "self_heal:cast_streaming_failed"
            )
            mutations += "CTRL quarantined CTRL_CAST_STREAMING_0F5096E8 (falling back to CC1AD845 CORS HLS / fMP4)"
        }

        // 0c. Google Cast DashCast launch error -> quarantine CTRL_CAST_WEB_RECEIVER so CC1AD845 takes over
        if (WireSymptom.CAST_DASHCAST_FAILED in allSymptoms) {
            nextChamber = CastEliminationChamber.quarantineSlotRecipe(
                nextChamber, CastSlot.TALK, "CTRL_CAST_WEB_RECEIVER", "self_heal:dashcast_launch_failed"
            )
            mutations += "CTRL quarantined CTRL_CAST_WEB_RECEIVER (falling back to CC1AD845)"
        }

        // 0d. Brand-blind Browser EntropicDirect canvas failed -> quarantine CONT_DIRECT_FRAME_WS so ANY browser TV heals to MSE -> MJPEG
        if (WireSymptom.BROWSER_DIRECT_FAILED in allSymptoms) {
            nextChamber = CastEliminationChamber.quarantineSlotRecipe(
                nextChamber, CastSlot.PACK, "CONT_DIRECT_FRAME_WS", "self_heal:browser_direct_failed"
            )
            mutations += "CONT quarantined CONT_DIRECT_FRAME_WS (healing browser surface to MSE / MJPEG)"
        }

        // 0e. Automated control protocol failed to launch receiver surface -> quarantine failing Slot-2 CTRL_* recipe (never manual QR/Miracast)
        if (WireSymptom.CONTROL_LAUNCH_FAILED in allSymptoms) {
            val failedCtrls = attempts
                .filter { WireSymptom.CONTROL_LAUNCH_FAILED in it.analysis.symptoms }
                .mapNotNull { it.adapter.recipes[CastSlot.TALK]?.id }
                .filter { it != "CTRL_UNIVERSAL_BROWSER_QR" && it != "CTRL_MIRACAST_OS_HANDOFF" }
                .distinct()
            for (ctrlId in failedCtrls) {
                nextChamber = CastEliminationChamber.quarantineSlotRecipe(
                    nextChamber, CastSlot.TALK, ctrlId, "self_heal:control_launch_failed"
                )
                mutations += "CTRL quarantined $ctrlId (control launch rejected/unreached; advancing to next protocol)"
            }
        }

        // 1. Tail Range seek storm -> ignore non-zero Range (return 200 live), omit DLNA.ORG_PN, quarantine sized 1h TS
        if (WireSymptom.TAIL_RANGE_SEEK_STORM in allSymptoms) {
            if (box.dlnaRangePolicy != "200_IGNORE") {
                box = box.copy(dlnaRangePolicy = "200_IGNORE")
                mutations += "TX.rangePolicy -> 200_IGNORE (suppress receiver tail seek loop)"
                slotsPatchedByGlovebox += CastSlot.SEND
            }
            if (!box.dlnaOmitOrgPn) {
                box = box.copy(dlnaOmitOrgPn = true)
                mutations += "CONT.didlMode -> LIVE_NO_PN (omit DLNA.ORG_PN)"
                slotsPatchedByGlovebox += CastSlot.PACK
            }
            val sizedAttempt = attempts.any { it.ir.pack.container == PackContainer.MPEG_TS_SIZED_1H && WireSymptom.TAIL_RANGE_SEEK_STORM in it.analysis.symptoms }
            if (sizedAttempt) {
                nextChamber = CastEliminationChamber.quarantineSlotRecipe(
                    nextChamber, CastSlot.PACK, "CONT_MPEGTS_SIZED_1H", "self_heal:tail_range_seek_storm"
                )
                mutations += "CONT quarantined CONT_MPEGTS_SIZED_1H (caused tail Range seeks)"
            }
        }

        // 2. UPnP 714/402 MIME or DIDL rejection -> omit DLNA.ORG_PN, switch MIME from GetProtocolInfo, or empty DIDL
        if (WireSymptom.UPNP_714_OR_402 in allSymptoms) {
            if (!box.dlnaOmitOrgPn) {
                box = box.copy(dlnaOmitOrgPn = true)
                mutations += "PACK.didlMode -> LIVE_NO_PN (UPnP 714/402)"
                slotsPatchedByGlovebox += CastSlot.PACK
            } else if (!box.dlnaEmptyDidl) {
                box = box.copy(dlnaEmptyDidl = true)
                mutations += "PACK.didlMode -> EMPTY_METADATA (renderer rejected DIDL-Lite XML)"
                slotsPatchedByGlovebox += CastSlot.PACK
            }
            val altMime = pickAlternateTsMime()
            if (altMime.isNotBlank() && box.dlnaMimeOverride != altMime) {
                box = box.copy(dlnaMimeOverride = altMime)
                mutations += "PACK.mimeType -> $altMime (matched receiver sink MIME)"
                slotsPatchedByGlovebox += CastSlot.PACK
            }
        }

        // 3. UPnP 701/716 busy transition -> issue Stop() before SetAVTransportURI
        if (WireSymptom.UPNP_701_BUSY in allSymptoms && box.dlnaStopFirstMode != "FORCE_ON") {
            box = box.copy(dlnaStopBeforeSetUri = true, dlnaStopFirstMode = "FORCE_ON")
            mutations += "TALK.stopBeforeSetUri -> true (UPnP 701/716 busy state)"
            slotsPatchedByGlovebox += CastSlot.TALK
        }

        // 3b. UPnP control URL returned 404 or refused connection -> reset control URL / force skip Stop(), or quarantine UPnP on pass 2
        if (WireSymptom.UPNP_CONTROL_404_OR_REFUSED in allSymptoms) {
            if (healPass >= 2) {
                nextChamber = CastEliminationChamber.quarantineSlotRecipe(
                    nextChamber, CastSlot.TALK, "CTRL_UPNP_AVTRANSPORT", "self_heal:upnp_control_404_or_refused"
                )
                mutations += "CTRL quarantined CTRL_UPNP_AVTRANSPORT (UPnP control URL refused/404 across passes)"
            } else {
                // Only reset the glovebox's cached control URL when the fresh probe actually
                // discovered one — copying a blank URL over the last-known-good endpoint would
                // leave the UPnP lane unresolvable (CastPipelineIR treats "" as dead).
                if (box.avTransportControlUrl.isNotBlank() && vec.avTransportControlUrl.isNotBlank() &&
                    box.avTransportControlUrl != vec.avTransportControlUrl
                ) {
                    box = box.copy(avTransportControlUrl = vec.avTransportControlUrl)
                    mutations += "TALK.controlUrl -> reset to probed UPnP endpoint"
                    slotsPatchedByGlovebox += CastSlot.TALK
                }
                val effectiveStopFirst = when (box.dlnaStopFirstMode) {
                    "FORCE_OFF" -> false
                    "FORCE_ON" -> true
                    else -> box.dlnaStopBeforeSetUri || !vec.hasLegacyMicroStack
                }
                if (effectiveStopFirst) {
                    box = box.copy(dlnaStopBeforeSetUri = false, dlnaStopFirstMode = "FORCE_OFF")
                    mutations += "TALK.stopBeforeSetUri -> false (skip rejected Stop call)"
                    slotsPatchedByGlovebox += CastSlot.TALK
                }
                if (!box.dlnaEmptyDidl) {
                    box = box.copy(dlnaEmptyDidl = true)
                    mutations += "PACK.didlMode -> EMPTY_METADATA (UPnP control error recovery)"
                    slotsPatchedByGlovebox += CastSlot.PACK
                }
            }
        }

        // 4. Play 200 but receiver never fetched HTTP stream -> stopFirst + empty DIDL + rotate HTTP port
        if (WireSymptom.ZERO_HTTP_FETCH_AFTER_PLAY in allSymptoms) {
            if (box.dlnaStopFirstMode != "FORCE_ON") {
                box = box.copy(dlnaStopBeforeSetUri = true, dlnaStopFirstMode = "FORCE_ON")
                mutations += "TALK.stopBeforeSetUri -> true (reset stuck AVTransport before Play)"
                slotsPatchedByGlovebox += CastSlot.TALK
            }
            if (!box.dlnaEmptyDidl) {
                box = box.copy(dlnaEmptyDidl = true)
                mutations += "PACK.didlMode -> EMPTY_METADATA (receiver ignored URI with DIDL)"
                slotsPatchedByGlovebox += CastSlot.PACK
            }
            val nextPort = when (box.dlnaHttpPortOverride) {
                0, 8088 -> 8099
                8099 -> 8188
                else -> box.dlnaHttpPortOverride
            }
            if (nextPort != box.dlnaHttpPortOverride) {
                box = box.copy(dlnaHttpPortOverride = nextPort)
                mutations += "SEND.httpPort -> $nextPort (avoid blocked/stale port 8088)"
                slotsPatchedByGlovebox += CastSlot.SEND
            }
        }

        // 5. Receiver opened stream then FIN/RST early, or stayed Loading/Black while bytes flowed -> H.264 Baseline + bitrate cap
        if (WireSymptom.EARLY_CLIENT_FIN_RST in allSymptoms || WireSymptom.SLOW_OR_STALLED_STREAM in allSymptoms) {
            if (!box.videoForceBaseline) {
                box = box.copy(videoForceBaseline = true)
                mutations += "VIDEO.avcProfile -> Baseline L3.1 (receiver decoder rejected High/Main or stalled)"
                slotsPatchedByGlovebox += CastSlot.VIDEO
            }
            val targetCap = if (box.videoBitrateCapBps in 1..2_000_000) 1_500_000 else 2_000_000
            if (box.videoBitrateCapBps == 0 || targetCap < box.videoBitrateCapBps) {
                box = box.copy(videoBitrateCapBps = targetCap)
                mutations += "VIDEO.bitrateCap -> ${targetCap / 1000}kbps"
                slotsPatchedByGlovebox += CastSlot.VIDEO
            }
            if (box.dlnaRangePolicy != "200_IGNORE") {
                box = box.copy(dlnaRangePolicy = "200_IGNORE")
                mutations += "SEND.rangePolicy -> 200_IGNORE"
                slotsPatchedByGlovebox += CastSlot.SEND
            }
        }

        // 6. HLS withheld/stall -> widen segment buffer (2s x 4 segments)
        if (WireSymptom.HLS_PLAYLIST_WITHHELD_OR_STALL in allSymptoms ||
            attempts.any { it.ir.pack.container == PackContainer.HLS_LIVE && it.feedback == VisualFeedback.LOADING }
        ) {
            if (box.hlsSegmentSecOverride < 2 || box.hlsStartSegmentsOverride < 4) {
                box = box.copy(hlsSegmentSecOverride = 2, hlsStartSegmentsOverride = 4)
                mutations += "PACK.hls -> 2s x 4 startup segments (stabilize HLS player buffer)"
                slotsPatchedByGlovebox += CastSlot.PACK
            }
        }

        // 7. AirPlay 7100 black/no picture or RTSP cooldown
        if (WireSymptom.AIRPLAY_7100_NO_PICTURE in allSymptoms) {
            if (!box.videoForceBaseline) {
                box = box.copy(videoForceBaseline = true)
                mutations += "VIDEO.avcProfile -> Baseline L3.1 (AirPlay 7100 compatibility)"
                slotsPatchedByGlovebox += CastSlot.VIDEO
            }
            if (box.mirrorLatencyMs < 150) {
                box = box.copy(mirrorLatencyMs = 150)
                mutations += "SUSTAIN.mirrorLatencyMs -> 150ms"
                slotsPatchedByGlovebox += CastSlot.SUSTAIN
            }
        }
        if (WireSymptom.RTSP_ECONNREFUSED_COOLDOWN in allSymptoms) {
            if (box.rtspCooldownMs < 8_000L || box.rtspMaxAttempts < 4) {
                box = box.copy(rtspCooldownMs = 8_000L, rtspMaxAttempts = 4)
                mutations += "TALK.rtspRetry -> 4x / 8000ms cooldown"
                slotsPatchedByGlovebox += CastSlot.TALK
            }
        }

        // 7b. Local capture or H.264 encoder error -> step down to Baseline L3.1 + conservative bitrate cap
        if (WireSymptom.CAPTURE_OR_ENCODER_ERROR in allSymptoms) {
            if (!box.videoForceBaseline) {
                box = box.copy(videoForceBaseline = true)
                mutations += "VIDEO.avcProfile -> Baseline L3.1 (MediaCodec encoder error recovery)"
                slotsPatchedByGlovebox += CastSlot.VIDEO
            }
            val targetCap = if (box.videoBitrateCapBps in 1..2_000_000) 1_500_000 else 2_000_000
            if (box.videoBitrateCapBps == 0 || targetCap < box.videoBitrateCapBps) {
                box = box.copy(videoBitrateCapBps = targetCap)
                mutations += "VIDEO.bitrateCap -> ${targetCap / 1000}kbps (encoder stability floor)"
                slotsPatchedByGlovebox += CastSlot.VIDEO
            }
        }

        // 8. Fallback construction repair if symptoms were silent (pure black screen / loading with no explicit error code)
        if (mutations.isEmpty()) {
            if (healPass == 1) {
                box = box.copy(
                    dlnaStopBeforeSetUri = true,
                    dlnaStopFirstMode = "FORCE_ON",
                    dlnaOmitOrgPn = true,
                    dlnaRangePolicy = "200_IGNORE",
                    videoForceBaseline = true,
                    videoBitrateCapBps = 2_000_000
                )
                mutations += "Pass-1 safe-floor repair: stopFirst=true, omitPN=true, range=200_IGNORE, Baseline 2Mbps"
                slotsPatchedByGlovebox += listOf(CastSlot.TALK, CastSlot.VIDEO, CastSlot.PACK, CastSlot.SEND)
            } else {
                box = box.copy(
                    dlnaStopBeforeSetUri = true,
                    dlnaStopFirstMode = "FORCE_ON",
                    dlnaEmptyDidl = true,
                    dlnaRangePolicy = "200_IGNORE",
                    dlnaHttpPortOverride = if (box.dlnaHttpPortOverride == 8099) 8188 else 8099,
                    hlsSegmentSecOverride = 2,
                    hlsStartSegmentsOverride = 4,
                    videoForceBaseline = true,
                    videoBitrateCapBps = 1_500_000
                )
                mutations += "Pass-2 minimal-compat repair: emptyDIDL=true, httpPort=${box.dlnaHttpPortOverride}, HLS 2s/4seg, Baseline 1.5Mbps"
                slotsPatchedByGlovebox += listOf(CastSlot.TALK, CastSlot.VIDEO, CastSlot.PACK, CastSlot.SEND)
            }
        }

        // R6-H1: lift ONLY the healer's OWN STALE quarantines — self_heal:* entries that
        // PREDATE this pass (reference-identical to the input chamber's entry, i.e. never
        // re-written below) on slots whose parameters the glovebox mutations just changed.
        // A stale verdict recorded against the OLD parameters must not block the repaired
        // construction. Two hard boundaries:
        //  - Explicit user/feedback eliminations (every non-self_heal reason, written by
        //    CastEliminationChamber.recordFailure) are PERMANENT per the chamber's own
        //    contract (QuarantineEntry.quarantinedAtMs KDoc + ChamberTtlTest T1b) and are
        //    NEVER lifted here — the old filter kept exactly the wrong half (it preserved
        //    the temporary self_heal:* entries and deleted the permanent user verdicts,
        //    letting the recompile re-propose the recipe the user had just rejected).
        //  - self_heal:* quarantines WRITTEN (or re-written) by THIS pass survive even on
        //    patched slots: they are this pass's surgical steering of the recompile, e.g.
        //    TAIL_RANGE_SEEK_STORM quarantines CONT_MPEGTS_SIZED_1H and patches PACK in
        //    the same breath precisely so the recompile picks Live TS / HLS instead
        //    (PostAuditRegressionTest R2b).
        val preExistingQuarantine = chamber.quarantined
        val remainingQuarantine = nextChamber.quarantined.filter { (key, entry) ->
            when {
                !entry.reason.startsWith("self_heal:") -> true  // user/feedback verdict: permanent
                preExistingQuarantine[key] === entry ->         // untouched pre-pass healer verdict…
                    entry.slot !in slotsPatchedByGlovebox       // …lift only when its slot was re-patched
                else -> true                                  // written/re-written by THIS pass: keep
            }
        }
        nextChamber = nextChamber.copy(
            quarantined = remainingQuarantine,
            updatedAtMs = System.currentTimeMillis()
        )

        val summaryLine = "pass=$healPass/${MAX_HEAL_PASSES}: ${mutations.joinToString(" | ")}"
        box = box.copy(
            healPassCount = healPass,
            lastHealSummary = summaryLine,
            updatedAtMs = System.currentTimeMillis()
        )

        val recompiled = CastCubeCompiler.compile(
            CompileRequest(
                vector = vec,
                chamber = nextChamber,
                glovebox = box,
                excludedIrHashes = triedIrHashes,
                ignoreFailedAdaptersIfIrNovel = true,
                captureSource = captureSource,
                maxCandidates = 48
            )
        )
        val novelTop = CastCubeCompiler.pickTopDistinct(recompiled.candidates, maxCount = 3)

        if (novelTop.isEmpty()) {
            return HealResult(
                status = HealStatus.EXHAUSTED,
                healPass = healPass,
                updatedGlovebox = box,
                updatedChamber = nextChamber,
                healedCandidates = emptyList(),
                mutations = mutations,
                summary = "Self-heal pass $healPass produced 0 novel untested adapters (${recompiled.rejectedReasons.joinToString(",")}).",
                blockerReason = "No novel untested 8-slot constructions remain for ${vec.displayLabel}. Save Master Log in Settings for deep review."
            )
        }

        return HealResult(
            status = HealStatus.HEALED,
            healPass = healPass,
            updatedGlovebox = box,
            updatedChamber = nextChamber,
            healedCandidates = novelTop,
            mutations = mutations,
            summary = "Self-heal pass $healPass synthesized ${novelTop.size} repaired candidate(s): ${mutations.joinToString(" | ")}"
        )
    }
}
