package com.entropic.cast

import com.entropic.cast.bridge.ActiveCastArbiter
import com.entropic.cast.conduit.CastCubeCompiler
import com.entropic.cast.conduit.CastEliminationChamber
import com.entropic.cast.conduit.CastEliminationChamberState
import com.entropic.cast.conduit.CastPipelineIrCompiler
import com.entropic.cast.conduit.CastSlot
import com.entropic.cast.conduit.CompileRequest
import com.entropic.cast.conduit.LogCausalAnalyzer
import com.entropic.cast.conduit.SinkGlovebox
import com.entropic.cast.conduit.SinkVector
import com.entropic.cast.conduit.VisualFeedback
import com.entropic.cast.conduit.WireSymptom
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.probe.LanPrefix
import com.entropic.cast.probe.MdnsServiceRecord
import com.entropic.cast.probe.NetworkDiscovery
import com.entropic.cast.probe.PortSweep
import com.entropic.cast.stream.BinaryPlist
import com.entropic.cast.ui.QrMatrixEncoder
import java.io.ByteArrayOutputStream

/**
 * Pure-JVM regression suite for the full-repo audit fixes:
 * - ActiveCastArbiter NO_CLAIM (-1L) vs UNCONDITIONAL_RELEASE sentinel separation
 * - BinaryPlist.parse Long overflow guard on hostile trailer
 * - NetworkDiscovery.mergeMdnsRecord same-size TXT key updates
 * - NetworkDiscovery.parseDnsResponse meta-query PTR filtering & case-insensitive correlation
 * - LanPrefix.ipv4Bytes strict digit-only parsing (rejects +1 / -0)
 * - PortSweep.probePortsParallel fast InterruptedException cancellation
 * - SessionTimeline.formatHexAndText negative offset safety
 * - CastEliminationChamber.recordFailure multi-slot alternative quarantine
 * - CastPipelineIrCompiler hlsWindowSize >= hlsStartSegments when healed
 * - LogCausalAnalyzer headEvidenceWrapped guard on CONTROL_LAUNCH_FAILED
 * - QrMatrix structural equals/hashCode
 */
private var passed = 0
private var failed = 0

private fun check(name: String, cond: Boolean, detail: String = "") {
    if (cond) {
        passed++
        println("PASS  $name")
    } else {
        failed++
        println("FAIL  $name${if (detail.isNotBlank()) " :: $detail" else ""}")
    }
}

private fun dnsLabels(name: String): ByteArray {
    val out = ByteArrayOutputStream()
    for (part in name.split('.')) {
        if (part.isEmpty()) continue
        val b = part.toByteArray(Charsets.UTF_8)
        out.write(b.size)
        out.write(b)
    }
    out.write(0)
    return out.toByteArray()
}

private fun writeU16(out: ByteArrayOutputStream, v: Int) {
    out.write((v ushr 8) and 0xFF)
    out.write(v and 0xFF)
}

private fun writeU32(out: ByteArrayOutputStream, v: Int) {
    out.write((v ushr 24) and 0xFF)
    out.write((v ushr 16) and 0xFF)
    out.write((v ushr 8) and 0xFF)
    out.write(v and 0xFF)
}

fun main() {
    // 1. ActiveCastArbiter sentinel separation
    run {
        val arbiter = ActiveCastArbiter()
        val snapIdle = arbiter.currentClaimTokenOf("bridge")
        check("arbiter: currentClaimTokenOf idle returns NO_CLAIM (-1L)", snapIdle == ActiveCastArbiter.NO_CLAIM)
        val liveTok = arbiter.claim("bridge") {}
        arbiter.release("bridge", snapIdle)
        check(
            "arbiter: releasing with NO_CLAIM (-1L) does not drop live claim",
            arbiter.currentOwner() == "bridge" && arbiter.currentClaimTokenOf("bridge") == liveTok
        )
        arbiter.release("bridge")
        check("arbiter: 1-arg unconditional release drops claim", arbiter.currentOwner() == null)
    }

    // 2. BinaryPlist Long overflow guard
    run {
        val hostile = ByteArray(40)
        "bplist00".toByteArray(Charsets.US_ASCII).copyInto(hostile, 0)
        val trailer = 8
        hostile[trailer + 6] = 1 // offsetSize
        hostile[trailer + 7] = 1 // refSize
        // numObjects = 10
        hostile[trailer + 15] = 10
        // topObject = 0
        // offsetTableOffset = 0x7FFFFFFFFFFFFFFC (Long.MAX_VALUE - 3)
        hostile[trailer + 24] = 0x7F
        for (i in 25..30) hostile[trailer + i] = 0xFF.toByte()
        hostile[trailer + 31] = 0xFC.toByte()
        val parsed = runCatching { BinaryPlist.parse(hostile) }
        check(
            "bplist: hostile overflow trailer returns null without throwing",
            parsed.isSuccess && parsed.getOrNull() == null,
            detail = "result=$parsed"
        )
    }

    // 3. NetworkDiscovery.mergeMdnsRecord same-size TXT key updates
    run {
        val existing = MdnsServiceRecord(
            hostIp = "192.168.1.50",
            serviceType = "_airplay._tcp",
            instanceName = "LivingRoom",
            port = 7000,
            txt = mapOf("model" to "TV", "srcvers" to "220.68"),
            rawLine = ""
        )
        val incoming = existing.copy(txt = mapOf("et" to "3,4"))
        val merged = NetworkDiscovery.mergeMdnsRecord(existing, incoming)
        check(
            "mdns merge: adds new TXT key even when incoming.txt.size <= existing.txt.size",
            merged != null && merged.txt["et"] == "3,4" && merged.txt["model"] == "TV"
        )
    }

    // 4. NetworkDiscovery.parseDnsResponse skips _services._dns-sd._udp.local & correlates case-insensitively
    run {
        val pkt = ByteArrayOutputStream()
        // Header: id=0, flags=0x8400, qd=0, an=4, ns=0, ar=0
        writeU16(pkt, 0); writeU16(pkt, 0x8400); writeU16(pkt, 0); writeU16(pkt, 4); writeU16(pkt, 0); writeU16(pkt, 0)
        // RR1: meta-query PTR _services._dns-sd._udp.local -> _airplay._tcp.local (must be ignored)
        pkt.write(dnsLabels("_services._dns-sd._udp.local"))
        writeU16(pkt, 12); writeU16(pkt, 1); writeU32(pkt, 120)
        val r1 = dnsLabels("_airplay._tcp.local")
        writeU16(pkt, r1.size); pkt.write(r1)
        // RR2: PTR _airplay._tcp.local -> LivingRoom._airplay._tcp.local
        pkt.write(dnsLabels("_airplay._tcp.local"))
        writeU16(pkt, 12); writeU16(pkt, 1); writeU32(pkt, 120)
        val r2 = dnsLabels("LivingRoom._airplay._tcp.local")
        writeU16(pkt, r2.size); pkt.write(r2)
        // RR3: SRV livingroom._airplay._tcp.local (different case) -> port 7000
        pkt.write(dnsLabels("livingroom._airplay._tcp.local"))
        writeU16(pkt, 33); writeU16(pkt, 1); writeU32(pkt, 120)
        val srvTarget = dnsLabels("livingroom.local")
        writeU16(pkt, 6 + srvTarget.size)
        writeU16(pkt, 0); writeU16(pkt, 0); writeU16(pkt, 7000); pkt.write(srvTarget)
        // RR4: TXT LIVINGROOM._airplay._tcp.local -> et=0
        pkt.write(dnsLabels("LIVINGROOM._airplay._tcp.local"))
        writeU16(pkt, 16); writeU16(pkt, 1); writeU32(pkt, 120)
        val txtEntry = "et=0".toByteArray(Charsets.UTF_8)
        writeU16(pkt, 1 + txtEntry.size); pkt.write(txtEntry.size); pkt.write(txtEntry)

        val records = NetworkDiscovery.parseDnsResponse(pkt.toByteArray(), 0, pkt.size(), "192.168.1.50")
        check(
            "mdns parse: ignores meta-query PTR and merges mixed-case PTR/SRV/TXT into 1 record",
            records.size == 1 &&
                records[0].instanceName == "LivingRoom" &&
                records[0].port == 7000 &&
                records[0].txt["et"] == "0",
            detail = "records=$records"
        )
    }

    // 5. LanPrefix.ipv4Bytes rejects signed octets
    run {
        check("lanPrefix: rejects +1 octet", LanPrefix.ipv4Bytes("192.168.+1.1") == null)
        check("lanPrefix: rejects -0 octet", LanPrefix.ipv4Bytes("10.0.-0.1") == null)
        val ok = LanPrefix.ipv4Bytes("192.168.1.42")
        check(
            "lanPrefix: parses valid IPv4 literal",
            ok != null && ok.size == 4 && (ok[0].toInt() and 0xFF) == 192 && (ok[3].toInt() and 0xFF) == 42
        )
    }

    // 6. PortSweep fast cancellation on interrupt
    run {
        var interruptedFlagPreserved = false
        val t0 = System.nanoTime()
        val worker = Thread {
            PortSweep.probePortsParallel(listOf(8001, 8002, 8008, 8009), deadlineMs = 10_000L) {
                Thread.sleep(10_000L)
                true
            }
            interruptedFlagPreserved = Thread.currentThread().isInterrupted
        }
        worker.start()
        Thread.sleep(80L)
        worker.interrupt()
        worker.join(2_000L)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        check(
            "portSweep: exits immediately on interrupt and preserves interrupt flag",
            !worker.isAlive && interruptedFlagPreserved && elapsedMs < 1_500L,
            detail = "alive=${worker.isAlive} interrupted=$interruptedFlagPreserved elapsedMs=$elapsedMs"
        )
    }

    // 7. SessionTimeline.formatHexAndText negative offset safety
    run {
        val dumped = runCatching { SessionTimeline.formatHexAndText(byteArrayOf(0x41, 0x42), offset = -5, length = 2) }
        check("timeline: formatHexAndText handles negative offset safely", dumped.isSuccess)
    }

    // 8. CastEliminationChamber.recordFailure quarantines multi-slot TALK/PACK recipes
    run {
        val vec = SinkVector(
            fingerprint = "test_cast_r12",
            displayLabel = "Test Cast TV",
            targetHost = "192.168.1.77",
            wifiConnected = true,
            hasInternet = true,
            phoneIp = "192.168.1.10",
            openPorts = listOf(8008, 8009),
            castTls8009Open = true,
            castAvailableApps = mapOf("0F5096E8" to true, "CC1AD845" to true)
        )
        val compiled = CastCubeCompiler.compile(CompileRequest(vector = vec, maxCandidates = 8))
        val top = compiled.candidates.firstOrNull()
        val (nextState, qEntry) = CastEliminationChamber.recordFailure(
            state = CastEliminationChamberState(vec.fingerprint),
            vec = vec,
            adapter = top!!,
            feedback = VisualFeedback.BLACK_SCREEN,
            detail = "Cast Streaming failed",
            causalSlots = listOf(CastSlot.TALK)
        )
        check(
            "chamber: recordFailure quarantines TALK recipe when multi-slot fallback (CC1AD845) exists",
            qEntry != null && qEntry.slot == CastSlot.TALK && nextState.isQuarantined(CastSlot.TALK, top.recipes[CastSlot.TALK]!!.id),
            detail = "qEntry=$qEntry"
        )
    }

    // 9. CastPipelineIrCompiler raises hlsWindowSize >= hlsStartSegments
    run {
        val vec = SinkVector(
            fingerprint = "test_hls_r12",
            displayLabel = "Test Cast HLS TV",
            targetHost = "192.168.1.88",
            wifiConnected = true,
            hasInternet = true,
            phoneIp = "192.168.1.10",
            openPorts = listOf(8008, 8009),
            castTls8009Open = true,
            castAvailableApps = mapOf("CC1AD845" to true)
        )
        val compiled = CastCubeCompiler.compile(
            CompileRequest(
                vector = vec,
                pinnedByUser = mapOf(CastSlot.PACK to "CONT_HLS_FAST_1S"),
                maxCandidates = 4
            )
        )
        val hlsAdapter = compiled.candidates.firstOrNull { it.recipes[CastSlot.PACK]?.id == "CONT_HLS_FAST_1S" }
        check("ir: found CONT_HLS_FAST_1S candidate", hlsAdapter != null)
        if (hlsAdapter != null) {
            val healedBox = SinkGlovebox(vec.fingerprint, hlsSegmentSecOverride = 2, hlsStartSegmentsOverride = 4)
            val ir = CastPipelineIrCompiler.compileIr(hlsAdapter, vec, healedBox)
            check(
                "ir: hlsWindowSize >= hlsStartSegments when healed",
                ir.pack.hlsStartSegments == 4 && ir.pack.hlsWindowSize >= 4,
                detail = "start=${ir.pack.hlsStartSegments} win=${ir.pack.hlsWindowSize}"
            )
        }
    }

    // 10. LogCausalAnalyzer suppresses CONTROL_LAUNCH_FAILED when headEvidenceWrapped=true
    run {
        val vec = SinkVector(
            fingerprint = "test_tizen_r12",
            displayLabel = "Test Tizen TV",
            targetHost = "192.168.1.99",
            wifiConnected = true,
            hasInternet = true,
            phoneIp = "192.168.1.10",
            openPorts = listOf(8001, 8002),
            tizenOs = "Tizen 4.0",
            tizenTokenAuth = true
        )
        val compiled = CastCubeCompiler.compile(CompileRequest(vector = vec, maxCandidates = 8))
        val directAdapter = compiled.candidates.first()
        val ir = CastPipelineIrCompiler.compileIr(directAdapter, vec, SinkGlovebox(vec.fingerprint))
        val analysis = LogCausalAnalyzer.analyze(
            events = emptyList(),
            ir = ir,
            feedback = VisualFeedback.BLACK_SCREEN,
            vec = vec,
            headEvidenceWrapped = true
        )
        check(
            "healer: headEvidenceWrapped suppresses false CONTROL_LAUNCH_FAILED",
            WireSymptom.CONTROL_LAUNCH_FAILED !in analysis.symptoms,
            detail = "symptoms=${analysis.symptoms}"
        )
    }

    // 11. QrMatrix structural equals/hashCode
    run {
        val a = QrMatrixEncoder.encode("http://192.168.1.10:8088/direct")
        val b = QrMatrixEncoder.encode("http://192.168.1.10:8088/direct")
        check("qr: QrMatrix structural equals & hashCode", a == b && a.hashCode() == b.hashCode())
    }

    println("R12AuditRegressionTest: passed=$passed failed=$failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
