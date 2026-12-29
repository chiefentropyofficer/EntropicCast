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
    private var lastVector: SinkVector? = null
    private var lastCandidates: List<CompiledCastAdapter> = emptyList()
    private var selectedIndex: Int = 0
    private var lastChamber: CastEliminationChamberState? = null
    private var lastGlovebox: SinkGlovebox? = null
    private var lastSealed: ResolvedCastAdapter? = null
    private var lastBlockedByDrm: Boolean = false

    fun onProbeSnapshot(snap: SinkProbeSnapshot, link: ActiveWifiLink): ConduitUiSnapshot {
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
            hasHwAvcEncoder = enc != null,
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

        SessionTimeline.state("CONDUIT_PROBE", vec.compactSummary())
        log(ProbeLevel.INFO, "CONDUIT_PROBE", vec.compactSummary())

        return resolveInternal(vec, chamber, glovebox, sealed)
    }

    fun clearCurrentTarget(label: String = ""): ConduitUiSnapshot {
        synchronized(lock) {
            lastVector = null
            lastCandidates = emptyList()
            selectedIndex = 0
            lastChamber = null
            lastGlovebox = null
            lastSealed = null
            lastBlockedByDrm = false
        }
        return ConduitUiSnapshot(
            label = label,
            activeSummary = if (label.isNotBlank()) "Probing $label..." else "Not probed yet"
        )
    }

    fun resolveForCurrent(): ConduitUiSnapshot {
        val vec: SinkVector
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        val sealed: ResolvedCastAdapter?
        synchronized(lock) {
            vec = lastVector ?: return uiSnapshotLocked()
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
            sealed = lastSealed ?: CastAdapterStore.loadPrimary(context, vec.fingerprint)
        }
        return resolveInternal(vec, chamber, glovebox, sealed)
    }

    private fun resolveInternal(
        vec: SinkVector,
        chamber: CastEliminationChamberState,
        glovebox: SinkGlovebox,
        sealed: ResolvedCastAdapter?
    ): ConduitUiSnapshot {
        val compiled = CastCubeCompiler.compile(CompileRequest(vector = vec, chamber = chamber))
        synchronized(lock) {
            lastVector = vec
            lastChamber = chamber
            lastGlovebox = glovebox
            lastSealed = sealed
            lastCandidates = compiled.candidates
            selectedIndex = 0
            lastBlockedByDrm = compiled.blockedByDrmWall
        }

        val top = compiled.candidates.firstOrNull()
        val msg = if (top != null) {
            "fp=${vec.fingerprint} candidates=${compiled.candidates.size} top=${top.shortLabel()} quarantined=${chamber.quarantined.size} elapsedMs=${compiled.elapsedMs}"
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

    fun markLaunching(cand: CompiledCastAdapter) {
        val (fp, rank, total) = synchronized(lock) {
            Triple(cand.fingerprint, selectedIndex + 1, lastCandidates.size)
        }
        val tuple = CastSlot.ordered.joinToString(",") { cand.chosenRecipeIds[it] ?: "?" }
        val msg = "fp=$fp rank=$rank/$total tuple=[$tuple]"
        SessionTimeline.state("CONDUIT_EXEC", msg)
        log(ProbeLevel.STEP, "CONDUIT_EXEC", msg)
    }

    /** Records a visual marker against the active candidate; CRISP seals Primary, defects quarantine & re-solve. */
    fun onVisualFeedback(stateName: String, detail: String = ""): ConduitUiSnapshot? {
        val feedback = VisualFeedback.fromMarkerState(stateName) ?: return null
        val vec: SinkVector
        val cand: CompiledCastAdapter
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        synchronized(lock) {
            vec = lastVector ?: return null
            cand = lastCandidates.getOrNull(selectedIndex) ?: return null
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
        }

        if (feedback == VisualFeedback.CRISP) {
            return sealCandidate(vec, cand, chamber, glovebox, source = "sight_gate")
        }

        val (updatedChamber, entry) = CastEliminationChamber.recordFailure(chamber, cand, vec, feedback, detail)
        CastEliminationChamber.save(context, updatedChamber)
        val recompiled = CastCubeCompiler.compile(CompileRequest(vector = vec, chamber = updatedChamber))
        val nextCand = recompiled.candidates.firstOrNull()
        val msg = buildString {
            append("fp=${vec.fingerprint} feedback=${feedback.name}")
            if (entry != null) append(" attrSlot=${entry.slot.name} quarantined=${entry.recipeId}")
            else append(" quarantined=none")
            append(" nextRank=${if (nextCand != null) "1/${recompiled.candidates.size}" else "0"}")
        }
        SessionTimeline.state("CONDUIT_CHAMBER", msg)
        log(ProbeLevel.WARN, "CONDUIT_CHAMBER", msg)

        return synchronized(lock) {
            lastChamber = updatedChamber
            lastCandidates = recompiled.candidates
            selectedIndex = 0
            lastBlockedByDrm = recompiled.blockedByDrmWall
            uiSnapshotLocked()
        }
    }

    fun sealCurrentManual(): ConduitUiSnapshot? {
        val vec: SinkVector
        val cand: CompiledCastAdapter
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        synchronized(lock) {
            vec = lastVector ?: return null
            cand = lastCandidates.getOrNull(selectedIndex) ?: return null
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
        }
        return sealCandidate(vec, cand, chamber, glovebox, source = "manual")
    }

    private fun sealCandidate(
        vec: SinkVector,
        cand: CompiledCastAdapter,
        chamber: CastEliminationChamberState,
        glovebox: SinkGlovebox,
        source: String
    ): ConduitUiSnapshot {
        val updatedChamber = CastEliminationChamber.recordVerified(chamber, cand)
        CastEliminationChamber.save(context, updatedChamber)
        val resolved = cand.toResolved(vec, source = source, sightGatePassed = true)
        val (saved, rotated) = CastAdapterStore.saveAsPrimary(context, resolved)
        if (saved) {
            val msg = "fp=${vec.fingerprint} primary=${resolved.scorecard.percentage}% latency=${resolved.latencyClass.name} source=$source prevRotated=$rotated"
            SessionTimeline.state("CONDUIT_SEAL", msg)
            log(ProbeLevel.OK, "CONDUIT_SEAL", msg)
        }
        return synchronized(lock) {
            lastChamber = updatedChamber
            lastGlovebox = glovebox
            if (saved) lastSealed = resolved
            uiSnapshotLocked()
        }
    }

    fun recordTransientCooldown(reason: String, detail: String) {
        val vec: SinkVector
        val chamber: CastEliminationChamberState
        val box: SinkGlovebox
        synchronized(lock) {
            vec = lastVector ?: return
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            box = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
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
            lastChamber = nextChamber
            lastGlovebox = nextBox
        }
        SessionTimeline.state("CONDUIT_TRANSIENT", "fp=${vec.fingerprint} reason=$reason detail=$detail")
    }

    fun rollbackPrevious(): ConduitUiSnapshot? {
        val fp = synchronized(lock) { lastVector?.fingerprint } ?: return null
        val restored = CastAdapterStore.rollbackToPrevious(context, fp) ?: return null
        val msg = "fp=$fp restoredFromPrev=true key=${restored.adapterKey}"
        SessionTimeline.state("CONDUIT_ROLLBACK", msg)
        log(ProbeLevel.OK, "CONDUIT_ROLLBACK", msg)
        return synchronized(lock) {
            lastSealed = restored
            uiSnapshotLocked()
        }
    }

    fun resetChamber(): ConduitUiSnapshot? {
        val fp = synchronized(lock) { lastVector?.fingerprint } ?: return null
        val clean = CastEliminationChamber.clear(context, fp)
        SessionTimeline.state("CONDUIT_CHAMBER", "fp=$fp reset=true")
        log(ProbeLevel.INFO, "CONDUIT_CHAMBER", "Cleared all quarantines for $fp")
        val vec: SinkVector
        val box: SinkGlovebox
        val sealed: ResolvedCastAdapter?
        synchronized(lock) {
            vec = lastVector ?: return null
            box = lastGlovebox ?: SinkGloveboxStore.load(context, fp)
            sealed = lastSealed
        }
        return resolveInternal(vec, clean, box, sealed)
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
            hasPrev = CastAdapterStore.hasPrevious(context, vec.fingerprint),
            blockedByDrmWall = lastBlockedByDrm
        )
    }

    private fun log(level: ProbeLevel, tag: String, msg: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))
    }
}
