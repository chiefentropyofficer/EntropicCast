package com.entropic.cast.conduit

import android.content.Context
import com.entropic.cast.codec.CodecToolbox
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry

data class ConduitUiSnapshot(
    val fingerprint: String = "",
    val label: String = "",
    val candidateCount: Int = 0,
    val selectedRank: Int = 0,
    val activeSummary: String = "Not probed yet",
    val sealedSummary: String = "None",
    val quarantinedCount: Int = 0,
    val hasPrev: Boolean = false,
    val blockedByDrmWall: Boolean = false
)

/**
 * Single orchestrator wiring Probe -> SinkVector -> CastCubeCompiler -> CastEliminationChamber
 * -> SinkGlovebox -> CastAdapterStore -> SessionTimeline telemetry.
 */
class CastConduitCoordinator(
    private val context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val lock = Any()
    private var targetGen: Long = 0L
    private var lastVector: SinkVector? = null
    private var lastCandidates: List<CompiledCastAdapter> = emptyList()
    private var selectedIndex: Int = 0
    private var lastChamber: CastEliminationChamberState? = null
    private var lastGlovebox: SinkGlovebox? = null
    private var lastSealed: ResolvedCastAdapter? = null
    private var lastHasPrev: Boolean = false
    private var lastBlockedByDrm: Boolean = false

    fun onProbeSnapshot(snap: SinkProbeSnapshot, link: ActiveWifiLink): ConduitUiSnapshot {
        val myGen = synchronized(lock) { ++targetGen }
        val fp = SinkFingerprint.compute(snap)
        val enc = CodecToolbox.discoverVideoEncoders(CodecToolbox.MIME_AVC, 1280, 720).firstOrNull()
        val label = snap.upnpFriendlyName
            .ifBlank { snap.upnpModelName }
            .ifBlank { "Receiver $fp" }
        val vec = SinkVector(
            fingerprint = fp,
            displayLabel = label,
            targetHost = snap.targetHost,
            wifiConnected = link.connected,
            hasInternet = link.hasInternet,
            phoneIp = link.phoneIp,
            gatewayIp = link.gatewayIp,
            frequencyMhz = link.frequencyMhz,
            rssiDbm = link.rssiDbm,
            linkSpeedMbps = link.linkSpeedMbps,
            openPorts = snap.openPorts,
            upnpUdn = snap.upnpUdn,
            upnpServices = snap.upnpServices,
            avTransportControlUrl = snap.avTransportControlUrl,
            mdnsReplies = snap.mdnsReplies,
            airPlayServerHeader = snap.airPlayServerHeader,
            airPlayStreamWidth = snap.airPlayStreamWidth,
            airPlayStreamHeight = snap.airPlayStreamHeight,
            airPlayFeaturesHex = snap.airPlayFeaturesHex,
            airPlayRequiresFairPlay = snap.airPlayRequiresFairPlay,
            port7100DirectXmlOk = snap.port7100DirectXmlOk,
            castTls8009Open = snap.castTls8009Open,
            hasHwAvcEncoder = enc?.isHardware == true,
            encoderName = enc?.name.orEmpty(),
            encoderMaxWidth = enc?.maxWidth ?: 1280,
            encoderMaxHeight = enc?.maxHeight ?: 720,
            encoderMaxBitrateBps = enc?.maxBitrateBps ?: 8_000_000
        )

        val chamber = CastEliminationChamber.load(context, fp)
        var glovebox = SinkGloveboxStore.load(context, fp)
        if (snap.avTransportControlUrl.isNotBlank() && glovebox.avTransportControlUrl != snap.avTransportControlUrl) {
            glovebox = glovebox.copy(avTransportControlUrl = snap.avTransportControlUrl, updatedAtMs = System.currentTimeMillis())
            SinkGloveboxStore.save(context, glovebox)
        }
        val sealed = CastAdapterStore.loadPrimary(context, fp)
        val hasPrev = CastAdapterStore.hasPrevious(context, fp)

        SessionTimeline.state("CONDUIT_PROBE", vec.compactSummary())
        log(ProbeLevel.INFO, "CONDUIT_PROBE", vec.compactSummary())

        return resolveInternal(myGen, vec, chamber, glovebox, sealed, hasPrev)
    }

    fun clearCurrentTarget(label: String = ""): ConduitUiSnapshot {
        synchronized(lock) {
            targetGen++
            lastVector = null
            lastCandidates = emptyList()
            selectedIndex = 0
            lastChamber = null
            lastGlovebox = null
            lastSealed = null
            lastHasPrev = false
            lastBlockedByDrm = false
        }
        return ConduitUiSnapshot(
            label = label,
            activeSummary = if (label.isNotBlank()) "Probing $label..." else "Not probed yet"
        )
    }

    fun resolveForCurrent(): ConduitUiSnapshot {
        val myGen: Long
        val vec: SinkVector
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        val sealed: ResolvedCastAdapter?
        val hasPrev: Boolean
        synchronized(lock) {
            vec = lastVector ?: return uiSnapshotLocked()
            myGen = targetGen
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
            sealed = lastSealed ?: CastAdapterStore.loadPrimary(context, vec.fingerprint)
            hasPrev = lastHasPrev
        }
        return resolveInternal(myGen, vec, chamber, glovebox, sealed, hasPrev)
    }

    private fun promoteSealed(
        vec: SinkVector,
        chamber: CastEliminationChamberState,
        compiledCandidates: List<CompiledCastAdapter>,
        sealed: ResolvedCastAdapter?
    ): List<CompiledCastAdapter> {
        if (sealed == null || !sealed.scorecard.sightGatePassed || sealed.chosenRecipeIds.isEmpty()) {
            return compiledCandidates
        }
        val existingIdx = compiledCandidates.indexOfFirst { it.adapterKey == sealed.adapterKey }
        if (existingIdx == 0) return compiledCandidates
        if (existingIdx > 0) {
            val promoted = compiledCandidates[existingIdx]
            return listOf(promoted) + compiledCandidates.filterIndexed { idx, _ -> idx != existingIdx }
        }
        // Re-compile sealed recipe tuple so typed fields (videoProfile/muxProfile/q3232) stay intact.
        val pinned = CastCubeCompiler.compile(
            CompileRequest(
                vector = vec,
                chamber = chamber,
                pinnedByUser = sealed.chosenRecipeIds,
                maxCandidates = 1
            )
        ).candidates.firstOrNull() ?: return compiledCandidates
        return listOf(pinned) + compiledCandidates.filterNot { it.adapterKey == pinned.adapterKey }
    }

    private fun resolveInternal(
        myGen: Long,
        vec: SinkVector,
        chamber: CastEliminationChamberState,
        glovebox: SinkGlovebox,
        sealed: ResolvedCastAdapter?,
        hasPrev: Boolean
    ): ConduitUiSnapshot {
        val compiled = CastCubeCompiler.compile(CompileRequest(vector = vec, chamber = chamber))
        val orderedCandidates = promoteSealed(vec, chamber, compiled.candidates, sealed)
        val committed = synchronized(lock) {
            if (targetGen != myGen) {
                false
            } else {
                lastVector = vec
                lastChamber = chamber
                lastGlovebox = glovebox
                lastSealed = sealed
                lastHasPrev = hasPrev
                lastCandidates = orderedCandidates
                selectedIndex = 0
                lastBlockedByDrm = compiled.blockedByDrmWall && orderedCandidates.isEmpty()
                true
            }
        }
        if (!committed) return synchronized(lock) { uiSnapshotLocked() }

        val top = orderedCandidates.firstOrNull()
        val msg = if (top != null) {
            val sealedTag = if (sealed != null && top.adapterKey == sealed.adapterKey) " [SEALED]" else ""
            "fp=${vec.fingerprint} candidates=${orderedCandidates.size} top=${top.shortLabel()}$sealedTag quarantined=${chamber.quarantined.size} elapsedMs=${compiled.elapsedMs}"
        } else if (compiled.blockedByDrmWall) {
            "fp=${vec.fingerprint} BLOCKED by closed DRM/auth wall (${compiled.rejectedReasons.joinToString(",")})"
        } else {
            "fp=${vec.fingerprint} no valid candidate (${compiled.rejectedReasons.joinToString(",")})"
        }
        SessionTimeline.state("CONDUIT_SOLVE", msg)
        log(if (top != null) ProbeLevel.OK else ProbeLevel.WARN, "CONDUIT_SOLVE", msg)
        return synchronized(lock) { uiSnapshotLocked() }
    }

    fun currentCandidate(): Pair<CompiledCastAdapter, SinkGlovebox>? = synchronized(lock) {
        val vec = lastVector ?: return null
        val cand = lastCandidates.getOrNull(selectedIndex) ?: return null
        val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
        cand to box
    }

    fun currentVector(): SinkVector? = synchronized(lock) { lastVector }

    fun stepCandidate(delta: Int = 1): ConduitUiSnapshot? = synchronized(lock) {
        if (lastVector == null || lastCandidates.size <= 1) return@synchronized null
        val n = lastCandidates.size
        selectedIndex = ((selectedIndex + delta) % n + n) % n
        uiSnapshotLocked()
    }

    fun markLaunching(cand: CompiledCastAdapter) {
        val (fp, rank, total) = synchronized(lock) {
            Triple(cand.fingerprint, selectedIndex + 1, lastCandidates.size)
        }
        val tuple = CastSlot.ordered.joinToString(",") { cand.chosenRecipeIds[it] ?: "?" }
        val msg = "fp=$fp rank=$rank/$total tuple=[$tuple]"
        SessionTimeline.state("CONDUIT_EXEC", msg)
        log(ProbeLevel.STEP, "CONDUIT_EXEC", msg)
    }

    /** Records a visual marker against the active Conduit candidate; CRISP seals Primary, defects quarantine & re-solve. */
    fun onVisualFeedback(
        stateName: String,
        detail: String = "",
        expectedFingerprint: String? = null,
        expectedAdapterKey: String? = null
    ): ConduitUiSnapshot? {
        val feedback = VisualFeedback.fromMarkerState(stateName) ?: return null
        val myGen: Long
        val vec: SinkVector
        val cand: CompiledCastAdapter
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        val sealed: ResolvedCastAdapter?
        synchronized(lock) {
            vec = lastVector ?: return null
            if (expectedFingerprint != null && vec.fingerprint != expectedFingerprint) return null
            cand = lastCandidates.getOrNull(selectedIndex) ?: return null
            if (expectedAdapterKey != null && cand.adapterKey != expectedAdapterKey) return null
            myGen = targetGen
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
            sealed = lastSealed
        }

        if (feedback == VisualFeedback.CRISP) {
            return sealCandidate(myGen, vec, cand, chamber, glovebox, source = "sight_gate")
        }

        val (updatedChamber, entry) = CastEliminationChamber.recordFailure(chamber, cand, vec, feedback, detail)
        CastEliminationChamber.save(context, updatedChamber)
        val recompiled = CastCubeCompiler.compile(CompileRequest(vector = vec, chamber = updatedChamber))
        val keepSealed = sealed?.takeIf { it.adapterKey != cand.adapterKey }
        val nextList = promoteSealed(vec, updatedChamber, recompiled.candidates, keepSealed)
        val nextCand = nextList.firstOrNull()
        val msg = buildString {
            append("fp=${vec.fingerprint} feedback=${feedback.name}")
            if (entry != null) append(" attrSlot=${entry.slot.name} quarantined=${entry.recipeId}")
            else append(" quarantined=none")
            append(" nextRank=${if (nextCand != null) "1/${nextList.size}" else "0"}")
        }
        SessionTimeline.state("CONDUIT_CHAMBER", msg)
        log(ProbeLevel.WARN, "CONDUIT_CHAMBER", msg)

        return synchronized(lock) {
            if (targetGen == myGen) {
                lastChamber = updatedChamber
                lastCandidates = nextList
                selectedIndex = 0
                lastBlockedByDrm = recompiled.blockedByDrmWall && nextList.isEmpty()
            }
            uiSnapshotLocked()
        }
    }

    fun sealCurrentManual(): ConduitUiSnapshot? {
        val myGen: Long
        val vec: SinkVector
        val cand: CompiledCastAdapter
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        synchronized(lock) {
            vec = lastVector ?: return null
            cand = lastCandidates.getOrNull(selectedIndex) ?: return null
            myGen = targetGen
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
        }
        return sealCandidate(myGen, vec, cand, chamber, glovebox, source = "manual")
    }

    private fun sealCandidate(
        myGen: Long,
        vec: SinkVector,
        cand: CompiledCastAdapter,
        chamber: CastEliminationChamberState,
        glovebox: SinkGlovebox,
        source: String
    ): ConduitUiSnapshot? {
        val resolved = cand.toResolved(vec, source = source, sightGatePassed = true)
        val (saved, rotated) = CastAdapterStore.saveAsPrimary(context, resolved)
        if (!saved) {
            log(ProbeLevel.FAIL, "CONDUIT_SEAL", "Failed persisting sealed adapter for ${vec.fingerprint}")
            return null
        }
        val updatedChamber = CastEliminationChamber.recordVerified(chamber, cand)
        CastEliminationChamber.save(context, updatedChamber)
        val msg = "fp=${vec.fingerprint} primary=${resolved.scorecard.percentage}% latency=${resolved.latencyClass.name} source=$source prevRotated=$rotated"
        SessionTimeline.state("CONDUIT_SEAL", msg)
        log(ProbeLevel.OK, "CONDUIT_SEAL", msg)
        val hasPrevNow = CastAdapterStore.hasPrevious(context, vec.fingerprint)
        return synchronized(lock) {
            if (targetGen == myGen) {
                lastChamber = updatedChamber
                lastGlovebox = glovebox
                lastSealed = resolved
                lastHasPrev = hasPrevNow
            }
            uiSnapshotLocked()
        }
    }

    fun recordTransientCooldown(reason: String, detail: String, targetFingerprint: String? = null) {
        val myGen: Long
        val fp: String
        val chamber: CastEliminationChamberState
        val box: SinkGlovebox
        synchronized(lock) {
            val activeFp = lastVector?.fingerprint
            fp = targetFingerprint?.takeIf { it.isNotBlank() } ?: activeFp ?: return
            myGen = if (activeFp == fp) targetGen else -1L
            chamber = (if (activeFp == fp) lastChamber else null) ?: CastEliminationChamber.load(context, fp)
            box = (if (activeFp == fp) lastGlovebox else null) ?: SinkGloveboxStore.load(context, fp)
        }
        val nextChamber = CastEliminationChamber.recordTransient(chamber, reason, detail)
        CastEliminationChamber.save(context, nextChamber)
        val nextBox = box.copy(
            lastCooldownAtMs = System.currentTimeMillis(),
            cooldownCount = box.cooldownCount + 1,
            updatedAtMs = System.currentTimeMillis()
        )
        SinkGloveboxStore.save(context, nextBox)
        synchronized(lock) {
            if (myGen >= 0L && targetGen == myGen) {
                lastChamber = nextChamber
                lastGlovebox = nextBox
            }
        }
        SessionTimeline.state("CONDUIT_TRANSIENT", "fp=$fp reason=$reason detail=$detail")
    }

    fun rollbackPrevious(): ConduitUiSnapshot? {
        val (myGen, fp) = synchronized(lock) {
            val vec = lastVector ?: return null
            targetGen to vec.fingerprint
        }
        val restored = CastAdapterStore.rollbackToPrevious(context, fp) ?: return null
        val msg = "fp=$fp restoredFromPrev=true key=${restored.adapterKey}"
        SessionTimeline.state("CONDUIT_ROLLBACK", msg)
        log(ProbeLevel.OK, "CONDUIT_ROLLBACK", msg)
        val vec: SinkVector
        val chamber: CastEliminationChamberState
        val box: SinkGlovebox
        val hasPrev = CastAdapterStore.hasPrevious(context, fp)
        synchronized(lock) {
            if (targetGen != myGen) return uiSnapshotLocked()
            vec = lastVector ?: return null
            chamber = lastChamber ?: CastEliminationChamber.load(context, fp)
            box = lastGlovebox ?: SinkGloveboxStore.load(context, fp)
        }
        return resolveInternal(myGen, vec, chamber, box, restored, hasPrev)
    }

    fun resetChamber(): ConduitUiSnapshot? {
        val (myGen, fp) = synchronized(lock) {
            val vec = lastVector ?: return null
            targetGen to vec.fingerprint
        }
        val clean = CastEliminationChamber.clear(context, fp)
        SessionTimeline.state("CONDUIT_CHAMBER", "fp=$fp reset=true")
        log(ProbeLevel.INFO, "CONDUIT_CHAMBER", "Cleared all quarantines for $fp")
        val vec: SinkVector
        val box: SinkGlovebox
        val sealed: ResolvedCastAdapter?
        val hasPrev: Boolean
        synchronized(lock) {
            if (targetGen != myGen) return uiSnapshotLocked()
            vec = lastVector ?: return null
            box = lastGlovebox ?: SinkGloveboxStore.load(context, fp)
            sealed = lastSealed
            hasPrev = lastHasPrev
        }
        return resolveInternal(myGen, vec, clean, box, sealed, hasPrev)
    }

    fun snapshot(): ConduitUiSnapshot = synchronized(lock) { uiSnapshotLocked() }

    private fun uiSnapshotLocked(): ConduitUiSnapshot {
        val vec = lastVector ?: return ConduitUiSnapshot()
        val top = lastCandidates.getOrNull(selectedIndex)
        val active = when {
            top != null -> top.shortLabel()
            lastBlockedByDrm -> "Blocked by DRM/auth wall (FairPlay / Cast TLS)"
            else -> "No viable candidate"
        }
        val sealed = lastSealed?.let { "${it.latencyClass.label} (${it.scorecard.percentage}%, ${it.source})" } ?: "None"
        return ConduitUiSnapshot(
            fingerprint = vec.fingerprint,
            label = vec.displayLabel,
            candidateCount = lastCandidates.size,
            selectedRank = if (top != null) selectedIndex + 1 else 0,
            activeSummary = active,
            sealedSummary = sealed,
            quarantinedCount = lastChamber?.quarantined?.size ?: 0,
            hasPrev = lastHasPrev,
            blockedByDrmWall = lastBlockedByDrm
        )
    }

    private fun log(level: ProbeLevel, tag: String, msg: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))
    }
}
