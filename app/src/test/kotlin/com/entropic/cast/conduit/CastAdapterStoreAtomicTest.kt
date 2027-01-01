package com.entropic.cast.conduit

import com.entropic.cast.log.SessionTimeline
import java.io.File
import java.nio.file.Files

/**
 * M-5/M-6 regression gate for CastAdapterStore's File-based core (plain-JVM main() runner,
 * temp dirs only — the Context versions delegate to these exact functions):
 *  - M-5: a failed tmp->dst rename NEVER touches the sealed destination (the old non-atomic
 *          copyTo fallback truncated conduit-adapter.json on a full disk).
 *  - M-5: a corrupt/unreadable Primary falls back to the sealed .prev rollback copy (loudly).
 *  - M-6: rollbackToPrevious retires the rolled-back-from adapter's Master Blueprint so a
 *          same-model TV can never clone the user-rejected adapter.
 */
private var failures = 0

private fun assertStore(name: String, cond: Boolean, detail: String = "") {
    if (cond) println("PASS  $name")
    else { failures++; println("FAIL  $name  $detail") }
}

// ---------------- JVM-test codec (hand-rolled, controlled format) ----------------
// The SDK's android.jar stubs every org.json method at plain-JVM runtime ("Stub!"), so the
// suite swaps CastAdapterStore's internal codec for this minimal one. It round-trips exactly
// the fields the store's own logic consumes (keys, fingerprint, blueprint key, source,
// sight-gate, seal time); the store's atomicity/rotation/fallback/retirement logic is fully
// exercised while Android's real org.json glue stays untouched in production.
private fun jsonStr(text: String, key: String): String =
    Regex("\"$key\":\"([^\"]*)\"").find(text)?.groupValues?.getOrNull(1).orEmpty()

private fun jsonLong(text: String, key: String): Long =
    Regex("\"$key\":(\\d+)").find(text)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

private fun jsonBool(text: String, key: String): Boolean = "\"$key\":true" in text

private fun installTestAdapterCodec() {
    CastAdapterStore.AdapterJsonCodec.encode = { a ->
        buildString {
            append("{\"schema_version\":3")
            append(",\"adapter_key\":\"").append(a.adapterKey).append("\"")
            append(",\"fingerprint\":\"").append(a.fingerprint).append("\"")
            append(",\"stack_blueprint_key\":\"").append(a.stackBlueprintKey).append("\"")
            append(",\"source\":\"").append(a.source).append("\"")
            append(",\"sealed_at_ms\":").append(a.sealedAtMs)
            append(",\"sight_gate_passed\":").append(a.scorecard.sightGatePassed)
            append("}")
        }
    }
    CastAdapterStore.AdapterJsonCodec.decode = { text ->
        val t = text.trim()
        if (!t.startsWith("{") || !t.endsWith("}")) null
        else {
            val key = jsonStr(t, "adapter_key")
            val fp = jsonStr(t, "fingerprint")
            if (key.isBlank() || fp.isBlank()) null
            else ResolvedCastAdapter(
                schemaVersion = ResolvedCastAdapter.CURRENT_SCHEMA_VERSION,
                adapterKey = key,
                fingerprint = fp,
                stackBlueprintKey = jsonStr(t, "stack_blueprint_key"),
                sealedAtMs = jsonLong(t, "sealed_at_ms"),
                source = jsonStr(t, "source"),
                sink = SinkVector(fingerprint = fp, displayLabel = "Test Sink", targetHost = "192.0.2.99"),
                chosenRecipeIds = mapOf(CastSlot.LINK to "TEST"),
                compiledParams = emptyMap(),
                latencyClass = LatencyClass.VIEWING_FLOOR,
                scorecard = CapabilityScorecard(
                    potentialTotal = 8,
                    actualTotal = 8,
                    percentage = 100,
                    sightGatePassed = jsonBool(t, "sight_gate_passed"),
                    latencyClass = LatencyClass.VIEWING_FLOOR,
                    entries = emptyList()
                )
            )
        }
    }
}

private fun andowlVec(): SinkVector = SinkVector(
    fingerprint = "sink_store_atomic",
    displayLabel = "Andowl Q-713",
    targetHost = "192.0.2.1",
    wifiConnected = true,
    hasInternet = false,
    phoneIp = "192.0.2.2",
    gatewayIp = "192.0.2.1",
    openPorts = listOf(7000, 7100, 60099),
    ssdpServerHeader = "Android/4.4 UPnP/1.0 MicroStack/1.0",
    upnpServices = listOf("AVTransport:1", "ConnectionManager:1"),
    avTransportControlUrl = "http://192.0.2.1:60099/AVTransport/control",
    airPlayPort = 7000,
    airPlayRtspResponded = true,
    port7100DirectXmlOk = true,
    encoderMaxWidth = 1920,
    encoderMaxHeight = 1080
)

fun main() {
    installTestAdapterCodec()
    val root = Files.createTempDirectory("conduit-store-atomic").toFile()

    // ---------------- A1 (M-5): rename failure returns false and NEVER touches dst.
    // dst is an existing DIRECTORY: tmp.renameTo(dst) fails on POSIX (EISDIR), and the old
    // copyTo(overwrite=true) fallback would have tried to truncate-and-stream into it — the
    // exact "never touch dst on rename failure" contract is observable here.
    val dirA1 = File(root, "a1").apply { mkdirs() }
    val sealedDst = File(dirA1, "sealed.json")
    sealedDst.mkdirs()
    val sealedMarker = File(sealedDst, "marker.txt").apply { writeText("ORIGINAL-SEALED-CONTENT-NEVER-TOUCHED") }
    val a1ok = CastAdapterStore.atomicWriteText(sealedDst, "REPLACEMENT")
    assertStore(
        "A1: failed rename returns false (no copyTo fallback)",
        !a1ok,
        "ok=$a1ok"
    )
    assertStore(
        "A1b: the sealed destination is intact after the failed write",
        sealedDst.isDirectory && sealedMarker.readText() == "ORIGINAL-SEALED-CONTENT-NEVER-TOUCHED",
        "dir=${sealedDst.isDirectory} content=${if (sealedMarker.isFile) sealedMarker.readText() else "<gone>"}"
    )
    assertStore(
        "A1c: tmp file cleaned up after the failed rename",
        dirA1.listFiles().orEmpty().none { it.isFile && it.name.endsWith(".tmp") },
        "files=${dirA1.listFiles()?.map { it.name }}"
    )

    // A1 sanity arm: a healthy rename succeeds and lands the content.
    val goodDst = File(dirA1, "good.json")
    assertStore(
        "A1d: healthy tmp->dst rename still succeeds",
        CastAdapterStore.atomicWriteText(goodDst, "GOOD") && goodDst.readText() == "GOOD"
    )

    // ---------------- A2: seal two adapters, corrupt the Primary, .prev fallback serves it
    val vec = andowlVec()
    val top = CastCubeCompiler.pickTopDistinct(CastCubeCompiler.compile(CompileRequest(vec)).candidates, 2)
    assertStore("A2: fixture TV produced two distinct candidates", top.size >= 2 && top[0].adapterKey != top[1].adapterKey, "n=${top.size}")
    val candA = top[0]
    val candB = top[1]
    val sealedA = candA.toResolved(vec, source = "sight_gate", sightGatePassed = true)
    val sealedB = candB.toResolved(vec, source = "sight_gate", sightGatePassed = true)
    val fp = vec.fingerprint
    val bpFile = CastAdapterStore.blueprintFile(root, vec.stackBlueprintKey)

    val (okA, rotA) = CastAdapterStore.saveAsPrimary(root, sealedA)
    assertStore(
        "A2a: first seal lands the Primary, no .prev yet, blueprint written",
        okA && !rotA &&
            CastAdapterStore.loadPrimary(root, fp)?.adapterKey == sealedA.adapterKey &&
            !CastAdapterStore.hasPrevious(root, fp) &&
            bpFile.isFile,
        "ok=$okA rot=$rotA bp=${bpFile.isFile}"
    )
    val (okB, rotB) = CastAdapterStore.saveAsPrimary(root, sealedB)
    assertStore(
        "A2b: second seal rotates the old Primary into .prev (rotation order preserved)",
        okB && rotB &&
            CastAdapterStore.loadPrimary(root, fp)?.adapterKey == sealedB.adapterKey &&
            CastAdapterStore.hasPrevious(root, fp),
        "ok=$okB rot=$rotB"
    )
    val prevAdapter = CastAdapterStore.AdapterJsonCodec.decode(
        CastAdapterStore.previousFile(root, fp).readText(Charsets.UTF_8)
    )
    assertStore(
        "A2c: the .prev copy is the previously sealed adapter A",
        prevAdapter?.adapterKey == sealedA.adapterKey,
        "prev=${prevAdapter?.adapterKey} want=${sealedA.adapterKey}"
    )

    // Corrupt the Primary: the .prev rollback copy must be served (M-5), loudly.
    CastAdapterStore.primaryFile(root, fp).writeText("<<<CORRUPTED NOT JSON{{{ trailing garbage >>>")
    val fromPrev = CastAdapterStore.loadPrimary(root, fp)
    assertStore(
        "A2d (M-5): corrupt Primary falls back to the sealed .prev copy",
        fromPrev?.adapterKey == sealedA.adapterKey,
        "got=${fromPrev?.adapterKey}"
    )
    assertStore(
        "A2e: the .prev fallback is logged loudly as a CONDUIT_STORE error",
        SessionTimeline.recentEvents(50).any { it.tag == "CONDUIT_STORE" && it.detail.contains("unreadable/corrupt") },
        "events=${SessionTimeline.recentEvents(50).filter { it.tag == "CONDUIT_STORE" }.map { it.detail }}"
    )

    // Corrupt the .prev too: nothing usable remains -> honest null.
    CastAdapterStore.previousFile(root, fp).writeText("<<<CORRUPTED PREV TOO{{{>>>")
    assertStore(
        "A2f: both Primary and .prev corrupt -> honest null (no fabricated adapter)",
        CastAdapterStore.loadPrimary(root, fp) == null
    )

    // ---------------- A3 (M-6): rollback retires the rolled-back-from adapter's blueprint
    // A2f corrupted both files, so re-establish a clean state with TWO seals: the first
    // rotates the corrupt text out of .prev, the second restores primary=B with prev=A.
    CastAdapterStore.saveAsPrimary(root, sealedA)
    CastAdapterStore.saveAsPrimary(root, sealedB)
    assertStore(
        "A3: fixture re-sealed (primary=B, prev=A, blueprint present again)",
        bpFile.isFile &&
            CastAdapterStore.AdapterJsonCodec.decode(CastAdapterStore.previousFile(root, fp).readText(Charsets.UTF_8))
                ?.adapterKey == sealedA.adapterKey,
        "bp=${bpFile.isFile} prev=${CastAdapterStore.AdapterJsonCodec.decode(CastAdapterStore.previousFile(root, fp).readText(Charsets.UTF_8))?.adapterKey}"
    )
    val restored = CastAdapterStore.rollbackToPrevious(root, fp)
    assertStore(
        "A3a (M-6): rollback restores the .prev adapter A as Primary (source=rollback)",
        restored != null && restored.adapterKey == sealedA.adapterKey && restored.source == "rollback" &&
            CastAdapterStore.loadPrimary(root, fp)?.adapterKey == sealedA.adapterKey,
        "restored=${restored?.adapterKey}"
    )
    assertStore(
        "A3b (M-6): the rolled-back-from adapter's Master Blueprint file is GONE (same-model TV B cannot clone the rejected adapter)",
        !bpFile.isFile,
        "bp=${bpFile.absolutePath} exists=${bpFile.isFile}"
    )
    assertStore(
        "A3c: rollback still rotates .prev (the bad primary is recoverable) and reports hasPrevious",
        CastAdapterStore.hasPrevious(root, fp) &&
            CastAdapterStore.AdapterJsonCodec.decode(
                CastAdapterStore.previousFile(root, fp).readText(Charsets.UTF_8)
            )?.adapterKey == sealedB.adapterKey,
        "prevKey=${CastAdapterStore.AdapterJsonCodec.decode(CastAdapterStore.previousFile(root, fp).readText(Charsets.UTF_8))?.adapterKey}"
    )
    // Re-sealing after the rollback regenerates the blueprint (retirement is not permanent damage).
    val (okReseal, _) = CastAdapterStore.saveAsPrimary(root, sealedA)
    assertStore(
        "A3d: re-seal after rollback regenerates the Master Blueprint",
        okReseal && bpFile.isFile
    )

    runCatching { root.deleteRecursively() }
    println("----")
    println(if (failures == 0) "ALL CAST ADAPTER STORE ATOMIC CHECKS PASSED" else "$failures CAST ADAPTER STORE ATOMIC FAILURES")
    if (failures > 0) kotlin.system.exitProcess(1)
}
