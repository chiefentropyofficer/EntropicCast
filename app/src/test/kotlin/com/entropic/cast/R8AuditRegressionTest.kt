package com.entropic.cast

import com.entropic.cast.conduit.CastPipelineIrCompiler
import com.entropic.cast.conduit.CastRecipeRegistry
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.CastCubeCompiler
import com.entropic.cast.conduit.CompileRequest
import com.entropic.cast.conduit.SinkGlovebox
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.model.PortProbeResult
import com.entropic.cast.model.PortVerdict
import com.entropic.cast.model.SSID_REDACTED
import com.entropic.cast.model.buildLinkInfoBlock
import com.entropic.cast.probe.VpnHeuristics
import com.entropic.cast.probe.VpnVerdict

/**
 * Plain-JVM R8 regression gate for the 2027-01-02 audit round's pure-logic fixes:
 *  - R8-M1: the Settings link-info block redacts the SSID for the stored/logged twin
 *    (the raw text reaches the public /Downloads master log via manual export and the
 *    audit ENV header — M-20 privacy wall).
 *  - R8-M3: VpnHeuristics.deadHttpProbeCount counts the accept-then-FIN interceptor shape
 *    (TCP_ONLY_SILENT) as "no usable HTTP reply", so a mostly-FIN interceptor with >=1
 *    reset classifies VPN_BLOCKED instead of escaping the classifier.
 *  - R8-L2: the solver's 64-candidate cap reports truncated_by_candidate_cap:<N> instead
 *    of silently dropping the ranked tail (node-cap reasons stay pinned first).
 *  - R8-L5: a freshly compiled scorecard is never "VERIFIED" — sightGatePassed is false
 *    until the seal path rewrites it (dead constant-false parameter removed).
 *  - R8-L6: ENC_PULL_TS_1080P30_CBR actually encodes CBR (params match the id/token claim).
 *  - R8-L7: the 1 Mbps bitrate floor never overrides a real sub-floor hard cap (encoder
 *    ceiling wins at 600 kbps); the floor still applies when only the base profile is
 *    sub-1M; the 2.5 Mbps encoder-ceiling clamp is unchanged.
 */
private var r8Failures = 0

private fun assertR8(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { r8Failures++; println("FAIL  $name  $detail") }
}

private fun httpProbe(port: Int, verdict: PortVerdict, summary: String): PortProbeResult =
    PortProbeResult(port, "HTTP", verdict, summary, 12L)

fun main() {
    // ---- R8-M1: SSID redaction in the link-info block ----
    val link = ActiveWifiLink(
        connected = true,
        ssid = "HomeNet5G",
        phoneIp = "192.168.1.42",
        gatewayIp = "192.168.1.1",
        dhcpServerIp = "192.168.1.1",
        linkSpeedMbps = 866,
        rssiDbm = -52,
        frequencyMhz = 5180,
        hasInternet = true,
        internetClaimed = true
    )
    val loggedBlock = buildLinkInfoBlock(link, redactSsid = true, permsLine = "Perms: fine=true · nearby=true · loc=true")
    assertR8(
        "R8-M1: logged link block redacts the SSID",
        SSID_REDACTED in loggedBlock && "HomeNet5G" !in loggedBlock,
        loggedBlock
    )
    assertR8(
        "R8-M1: logged link block keeps the non-sensitive diagnostics lines",
        "Internet=true" in loggedBlock && "866 Mbps" in loggedBlock && "-52 dBm" in loggedBlock && "192.168.1.42" in loggedBlock,
        loggedBlock
    )
    assertR8(
        "R8-M1: logged block carries the perms tail without a trailing newline",
        loggedBlock.endsWith("loc=true") && !loggedBlock.endsWith("\n"),
        loggedBlock
    )
    val displayBlock = buildLinkInfoBlock(link, redactSsid = false)
    assertR8(
        "R8-M1: display twin keeps the raw SSID (screen-only path)",
        "HomeNet5G" in displayBlock && SSID_REDACTED !in displayBlock,
        displayBlock
    )
    val offlineBlock = buildLinkInfoBlock(link.copy(connected = false), redactSsid = true)
    assertR8(
        "R8-M1: disconnected link logs 'Not connected' (no SSID question at all)",
        "Not connected" in offlineBlock,
        offlineBlock
    )

    // ---- R8-M3: silent-FIN probes count as dead for the VPN classifier ----
    val mixedProbes = listOf(
        httpProbe(8001, PortVerdict.TCP_ONLY_SILENT, "0 bytes"),
        httpProbe(8008, PortVerdict.TCP_ONLY_SILENT, "0 bytes"),
        httpProbe(8060, PortVerdict.TCP_ONLY_SILENT, "0 bytes"),
        httpProbe(8554, PortVerdict.TCP_ONLY_SILENT, "0 bytes"),
        httpProbe(9000, PortVerdict.TCP_ONLY_SILENT, "0 bytes"),
        httpProbe(7236, PortVerdict.TCP_ONLY_SILENT, "0 bytes"),
        httpProbe(554, PortVerdict.TCP_ONLY_SILENT, "0 bytes"),
        httpProbe(5000, PortVerdict.TCP_ONLY_SILENT, "0 bytes"),
        httpProbe(36669, PortVerdict.CLOSED_OR_REFUSED, "reset"),
        httpProbe(6467, PortVerdict.CLOSED_OR_REFUSED, "reset")
    )
    assertR8(
        "R8-M3: deadHttpProbeCount counts TCP_ONLY_SILENT as dead",
        VpnHeuristics.deadHttpProbeCount(mixedProbes) == 10 && VpnHeuristics.deadHttpProbeCount(mixedProbes) >= mixedProbes.size,
        "dead=${VpnHeuristics.deadHttpProbeCount(mixedProbes)}"
    )
    assertR8(
        "R8-M3: OPEN_SERVICE probes are never dead",
        VpnHeuristics.deadHttpProbeCount(listOf(httpProbe(8001, PortVerdict.OPEN_SERVICE, "200 OK"))) == 0
    )
    assertR8(
        "R8-M3: mostly-FIN interceptor with >=1 reset now classifies VPN_BLOCKED (was OK before the fix)",
        VpnHeuristics.classify(
            openPortCount = 12,
            httpProbedCount = mixedProbes.size,
            httpDeadCount = VpnHeuristics.deadHttpProbeCount(mixedProbes),
            httpResetCount = 2
        ) == VpnVerdict.VPN_BLOCKED
    )
    assertR8(
        "R8-M3: FIN-only interceptor with ZERO resets still stays OK (the >=1 reset stays the corroborating kill signal)",
        VpnHeuristics.classify(openPortCount = 12, httpProbedCount = 10, httpDeadCount = 10, httpResetCount = 0) == VpnVerdict.OK
    )

    // ---- Solver fixture: HTTP-only UPnP TV (same shape the archetype matrix test uses) ----
    val jvcHttp = SinkVector(
        fingerprint = "sink_r8_http",
        displayLabel = "TV-KD2",
        targetHost = "192.0.2.142",
        wifiConnected = true,
        hasInternet = true,
        frequencyMhz = 2437,
        openPorts = listOf(49152),
        ssdpServerHeader = "Android/11 UPnP/1.0 Cling/2.0",
        upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
        avTransportControlUrl = "http://192.0.2.142:49152/dev/avt/control",
        dlnaSinkSchemes = listOf("http-get"),
        dlnaSinkMimes = listOf("video/mp2t", "video/mp4", "application/vnd.apple.mpegurl"),
        encoderMaxWidth = 1920,
        encoderMaxHeight = 1080
    )
    val fullRes = CastCubeCompiler.compile(CompileRequest(jvcHttp))
    assertR8(
        "R8 fixture: the HTTP-only UPnP vector solves multiple candidates",
        fullRes.candidates.size >= 3,
        "n=${fullRes.candidates.size}"
    )

    // ---- R8-L2: candidate-cap truncation is reported ----
    val cappedRes = CastCubeCompiler.compile(CompileRequest(jvcHttp, maxCandidates = 1))
    assertR8(
        "R8-L2: maxCandidates=1 keeps exactly one candidate",
        cappedRes.candidates.size == 1,
        "n=${cappedRes.candidates.size}"
    )
    assertR8(
        "R8-L2: the candidate-cap truncation reason is surfaced",
        "truncated_by_candidate_cap:1" in cappedRes.rejectedReasons,
        "reasons=${cappedRes.rejectedReasons}"
    )
    assertR8(
        "R8-L2: no candidate-cap reason when the space fits the cap",
        fullRes.rejectedReasons.none { it.startsWith("truncated_by_candidate_cap:") },
        "reasons=${fullRes.rejectedReasons}"
    )

    // ---- R8-L5: a fresh scorecard is never VERIFIED ----
    assertR8(
        "R8-L5: freshly compiled candidates carry sightGatePassed=false",
        fullRes.candidates.all { !it.scorecard.sightGatePassed } &&
            fullRes.candidates.all { c -> c.scorecard.entries.none { it.status == "VERIFIED" } }
    )

    // ---- R8-L6: the 1080p CBR recipe encodes CBR ----
    val enc1080 = CastRecipeRegistry.findById("ENC_PULL_TS_1080P30_CBR", jvcHttp)
    val enc720 = CastRecipeRegistry.findById("ENC_PULL_TS_720P30_CBR", jvcHttp)
    assertR8(
        "R8-L6: ENC_PULL_TS_1080P30_CBR exists and params say cbr (was vbr)",
        enc1080 != null && enc1080.params["bitrateMode"] == "cbr",
        "params=${enc1080?.params}"
    )
    assertR8(
        "R8-L6: ENC_PULL_TS_720P30_CBR still says cbr",
        enc720 != null && enc720.params["bitrateMode"] == "cbr"
    )

    // ---- R8-L7: bitrate floor vs sub-floor hard caps ----
    val topAdapter = fullRes.candidates.first()
    val lowEncVec = jvcHttp.copy(encoderMaxBitrateBps = 600_000)
    val lowEncIr = CastPipelineIrCompiler.compileIr(topAdapter, lowEncVec, SinkGlovebox(lowEncVec.fingerprint))
    assertR8(
        "R8-L7: a 600 kbps encoder ceiling WINS over the 1 Mbps floor (was floored up to 1M)",
        lowEncIr.video.bitrateBps == 600_000,
        "bps=${lowEncIr.video.bitrateBps}"
    )
    val subFloorBaseRecipe = requireNotNull(topAdapter.recipes[CastSlot.VIDEO])
    val tweakedAdapter = topAdapter.copy(
        recipes = topAdapter.recipes + (
            CastSlot.VIDEO to subFloorBaseRecipe.copy(
                params = subFloorBaseRecipe.params + mapOf("bitrateBps" to "800000")
            )
        )
    )
    val subFloorIr = CastPipelineIrCompiler.compileIr(tweakedAdapter, jvcHttp, SinkGlovebox(jvcHttp.fingerprint))
    assertR8(
        "R8-L7: a sub-1M BASE profile with no sub-floor caps still floors to 1 Mbps",
        subFloorIr.video.bitrateBps == 1_000_000,
        "bps=${subFloorIr.video.bitrateBps}"
    )
    val clampVec = jvcHttp.copy(encoderMaxBitrateBps = 2_500_000)
    val clampIr = CastPipelineIrCompiler.compileIr(topAdapter, clampVec, SinkGlovebox(clampVec.fingerprint))
    assertR8(
        "R8-L7: the 2.5 Mbps encoder-ceiling clamp still applies exactly",
        clampIr.video.bitrateBps == 2_500_000,
        "bps=${clampIr.video.bitrateBps}"
    )

    println(if (r8Failures == 0) "R8_AUDIT_REGRESSION G0: ALL PASS" else "R8_AUDIT_REGRESSION G0: $r8Failures FAILURE(S)")
    if (r8Failures > 0) kotlin.system.exitProcess(1)
}
