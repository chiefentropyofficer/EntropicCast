package com.entropic.cast.conduit

import android.content.Context
import com.entropic.cast.codec.CodecToolbox
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.WarningSeverity

enum class CandidateStatus(val badge: String) {
    READY("Ready"),
    CASTING("Casting..."),
    FAILED_BLACK("Black"),
    FAILED_LOADING("Loading"),
    FAILED_OTHER("Failed"),
    HEALED("Healed"),
    SEALED("Sealed")
}

data class CandidateDeckEntry(
    val index: Int,
    val adapter: CompiledCastAdapter,
    val ir: CastPipelineIR,
    val status: CandidateStatus = CandidateStatus.READY,
    val isSealed: Boolean = false,
    val isHealed: Boolean = false,
    val lastDiagnosis: String = ""
)

data class PreparedLaunch(
    val deckIndex: Int,
    val adapter: CompiledCastAdapter,
    val ir: CastPipelineIR,
    val glovebox: SinkGlovebox,
    val startSeq: Long
)

sealed class FeedbackOutcome {
    data class Sealed(
        val snapshot: ConduitUiSnapshot,
        val adapter: CompiledCastAdapter,
        val summary: String
    ) : FeedbackOutcome()

    data class AdvanceToCandidate(
        val snapshot: ConduitUiSnapshot,
        val nextIndex: Int,
        val nextEntry: CandidateDeckEntry,
        val diagnosis: String
    ) : FeedbackOutcome()

    data class SelfHealed(
        val snapshot: ConduitUiSnapshot,
        val healResult: HealResult,
        val nextIndex: Int,
        val nextEntry: CandidateDeckEntry,
        val diagnosis: String
    ) : FeedbackOutcome()

    data class Blocked(
        val snapshot: ConduitUiSnapshot,
        val reason: String,
        val diagnosis: String
    ) : FeedbackOutcome()

    data object NoActive : FeedbackOutcome()
}

data class ConduitUiSnapshot(
    val fingerprint: String = "",
    val label: String = "",
    val targetHost: String = "",
    val stackArchetype: String = "",
    val candidateCount: Int = 0,
    val selectedRank: Int = 0,
    val activeSummary: String = "Not probed yet",
    val sealedSummary: String = "None",
    val hasSealedPrimary: Boolean = false,
    val blueprintMatched: Boolean = false,
    val quarantinedCount: Int = 0,
    val hasPrev: Boolean = false,
    val blockedByDrmWall: Boolean = false,
    val proxyIntercepted: Boolean = false,
    val warningSeverity: WarningSeverity = WarningSeverity.NONE,
    val warningBadge: String = "",
    val warningDetail: String = "",
    val solved: Boolean = false,
    val healPassCount: Int = 0,
    val lastHealSummary: String = "",
    val blockerReason: String = "",
    val deck: List<CandidateDeckEntry> = emptyList()
)

/**
 * Single orchestrator wiring Stack Probe v3 -> DisplayFeatureVector (SinkVector)
 * -> 8-slot CastCubeCompiler -> CastPipelineIR -> CastEliminationChamber
 * -> MasterLogSelfHealer -> SinkGlovebox -> CastAdapterStore (Primary + Stack Blueprints).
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
    private var lastBlueprintMatched: Boolean = false
    private var lastHasPrev: Boolean = false
    private var lastBlockedByDrm: Boolean = false

    // Home top-3 candidate deck & self-heal session state
    private var solvedForCurrentTarget: Boolean = false
    private var deckFromSealedFastPath: Boolean = false
    private var activeDeck: List<CandidateDeckEntry> = emptyList()
    private val triedIrHashes = LinkedHashSet<String>()
    private val attemptLedger = ArrayList<AttemptRecord>()
    private var sessionHealPass: Int = 0

    /** Monotonic per-target sequence for attempt feedback commits (lost-update guard). */
    private var feedbackSeq: Long = 0L
    private var lastHealBanner: String = ""
    private var lastBlockerReason: String = ""
    private var captureSourceMode: CaptureSource = CaptureSource.LIVE_SCREEN

    fun getCaptureSource(): CaptureSource = synchronized(lock) { captureSourceMode }

    fun setCaptureSource(source: CaptureSource): ConduitUiSnapshot {
        synchronized(lock) {
            captureSourceMode = source
            val vec = lastVector
            val box = lastGlovebox
            if (vec != null && box != null && activeDeck.isNotEmpty()) {
                activeDeck = activeDeck.map { entry ->
                    entry.copy(ir = CastPipelineIrCompiler.compileIr(entry.adapter, vec, box, source))
                }
            }
            return uiSnapshotLocked()
        }
    }

    /**
     * Ingests a Stack Probe v3 snapshot, builds the receiver DisplayFeatureVector, loads persisted
     * chamber/glovebox/sealed primary, and prepares for user-confirmed Conduit solving.
     */
    fun onProbeSnapshot(snap: SinkProbeSnapshot, link: ActiveWifiLink): ConduitUiSnapshot {
        val myGen = synchronized(lock) { ++targetGen }
        var fp = SinkFingerprint.compute(snap)
        // Fingerprint stability: a flaky probe that loses the device's stable identity
        // (SSDP/UDN and mDNS both unanswered) would re-key all per-sink persistence to a
        // host-IP fingerprint — silently orphaning the sealed Primary, Elimination Chamber
        // history, and glovebox of the same physical receiver. Reconcile to the persisted
        // identity for this host when one exists.
        var hostReconciled = false
        if (SinkFingerprint.isHostFallback(snap)) {
            val stableFp = CastAdapterStore.findStableFingerprintByHost(context, snap.targetHost)
            if (stableFp != null && stableFp != fp) {
                log(ProbeLevel.INFO, "CONDUIT_PROBE", "Fingerprint reconciled to persisted identity for ${snap.targetHost} (host-IP fallback avoided)")
                fp = stableFp
                hostReconciled = true
            }
        }
        val enc = CodecToolbox.discoverVideoEncoders(CodecToolbox.MIME_AVC, 1280, 720).firstOrNull()
        val label = snap.upnpFriendlyName
            .ifBlank { snap.tizenModel }
            .ifBlank { snap.rokuModel }
            .ifBlank { snap.upnpModelName }
            .ifBlank { "Receiver $fp" }

        val chamber = CastEliminationChamber.load(context, fp)
        var glovebox = SinkGloveboxStore.load(context, fp)
        var boxDirty = false
        if (snap.avTransportControlUrl.isNotBlank() && glovebox.avTransportControlUrl != snap.avTransportControlUrl) {
            glovebox = glovebox.copy(avTransportControlUrl = snap.avTransportControlUrl)
            boxDirty = true
        }
        if (snap.connectionManagerControlUrl.isNotBlank() && glovebox.connectionManagerControlUrl != snap.connectionManagerControlUrl) {
            glovebox = glovebox.copy(connectionManagerControlUrl = snap.connectionManagerControlUrl)
            boxDirty = true
        }
        if (snap.avTransportEventSubUrl.isNotBlank() && glovebox.avTransportEventSubUrl != snap.avTransportEventSubUrl) {
            glovebox = glovebox.copy(avTransportEventSubUrl = snap.avTransportEventSubUrl)
            boxDirty = true
        }
        if (boxDirty) {
            glovebox = glovebox.copy(updatedAtMs = System.currentTimeMillis())
            SinkGloveboxStore.save(context, glovebox)
        }

        val vec = SinkVector(
            fingerprint = fp,
            displayLabel = label,
            targetHost = snap.targetHost,
            stackArchetype = snap.stackArchetype,
            wifiConnected = link.connected,
            hasInternet = link.hasInternet,
            phoneIp = link.phoneIp,
            gatewayIp = link.gatewayIp,
            frequencyMhz = link.frequencyMhz,
            rssiDbm = link.rssiDbm,
            linkSpeedMbps = link.linkSpeedMbps,
            proxyIntercepted = snap.proxyIntercepted,
            openPorts = snap.openPorts,
            ssdpLocations = snap.ssdpLocations,
            ssdpServerHeader = snap.ssdpServerHeader,
            upnpUdn = snap.upnpUdn,
            upnpManufacturer = snap.upnpManufacturer,
            upnpServices = snap.upnpServices,
            avTransportControlUrl = snap.avTransportControlUrl,
            avTransportEventSubUrl = snap.avTransportEventSubUrl,
            connectionManagerControlUrl = snap.connectionManagerControlUrl,
            dlnaSinkSchemes = snap.dlnaSinkSchemes,
            dlnaSinkMimes = snap.dlnaSinkMimes,
            dialApplicationUrl = snap.dialApplicationUrl,
            mdnsReplies = snap.mdnsReplies,
            mdnsTxt = snap.mdnsTxt,
            airPlayPort = snap.airPlayPort,
            airPlayServerHeader = snap.airPlayServerHeader,
            airPlayStreamWidth = snap.airPlayStreamWidth,
            airPlayStreamHeight = snap.airPlayStreamHeight,
            airPlayFeaturesHex = snap.airPlayFeaturesHex,
            airPlayRequiresFairPlay = snap.airPlayRequiresFairPlay,
            airPlayHapPairable = snap.airPlayHapPairable,
            airPlayRtspResponded = snap.airPlayRtspResponded,
            port7100DirectXmlOk = snap.port7100DirectXmlOk,
            castTls8009Open = snap.castTls8009Open,
            castAvailableApps = snap.castAvailableApps,
            customCastAppId = glovebox.castCustomAppId,
            tizenOs = snap.tizenOs,
            tizenModel = snap.tizenModel,
            tizenTokenAuth = snap.tizenTokenAuth,
            webOsDetected = snap.webOsDetected,
            vidaaDetected = snap.vidaaDetected,
            vidaaMqttState = snap.vidaaMqttState,
            rokuModel = snap.rokuModel,
            rokuMediaChannels = snap.rokuMediaChannels,
            androidTvCertCn = snap.androidTvCertCn,
            msMice7250Open = snap.msMice7250Open,
            wfdMiracastPeerFound = snap.wfdMiracastPeerFound,
            hostUnreachable = snap.hostUnreachable,
            hasHwAvcEncoder = enc?.isHardware == true,
            encoderName = enc?.name.orEmpty(),
            encoderMaxWidth = enc?.maxWidth ?: 1280,
            encoderMaxHeight = enc?.maxHeight ?: 720,
            encoderMaxBitrateBps = enc?.maxBitrateBps ?: 8_000_000
        )

        val sealedRaw = CastAdapterStore.loadPrimary(context, fp)
        // B-16: a host-based reconcile matched by IP only — DHCP can seat a DIFFERENT receiver
        // at a recycled address. Keep the chamber/glovebox history but re-require the Sight
        // Gate for this session: the sealed Primary demotes to a plain candidate (no 1-tap
        // fast path, no SEALED pin) until the user re-verifies it. In-memory only — the
        // persisted Primary and its .prev rollback stay intact, so a re-verify re-seals
        // cleanly if this IS the same physical receiver.
        val sealed = if (hostReconciled && sealedRaw?.scorecard?.sightGatePassed == true) {
            log(ProbeLevel.WARN, "CONDUIT_PROBE", "Host-based reconcile: Sight Gate re-verification required before the sealed Primary can be reused")
            SessionTimeline.state("CONDUIT_PROBE", "sight_gate_recheck_required=true")
            sealedRaw.copy(scorecard = sealedRaw.scorecard.copy(sightGatePassed = false))
        } else {
            sealedRaw
        }
        val hasPrev = CastAdapterStore.hasPrevious(context, fp)

        SessionTimeline.state("CONDUIT_PROBE", vec.compactSummary())
        log(ProbeLevel.INFO, "CONDUIT_PROBE", vec.compactSummary())

        synchronized(lock) {
            if (targetGen != myGen) return uiSnapshotLocked()
            lastVector = vec
            lastChamber = chamber
            lastGlovebox = glovebox
            lastSealed = sealed
            lastBlueprintMatched = false
            lastHasPrev = hasPrev
            lastCandidates = emptyList()
            selectedIndex = 0
            lastBlockedByDrm = vec.drmWallDetected
            solvedForCurrentTarget = false
            deckFromSealedFastPath = false
            activeDeck = emptyList()
            triedIrHashes.clear()
            attemptLedger.clear()
            sessionHealPass = 0
            lastHealBanner = glovebox.lastHealSummary
            lastBlockerReason = when {
                vec.proxyIntercepted ->
                    "Local VPN/firewall proxy intercepted LAN traffic to ${vec.targetHost}. Bypass RFC1918/local LAN in your VPN app and re-probe."
                vec.hostUnreachable ->
                    "Host ${vec.targetHost} did not respond to LAN TCP probes (TV may be off or switched to Miracast/Kindlink P2P). Universal Browser QR still works if TV has a browser."
                else -> ""
            }
            return uiSnapshotLocked()
        }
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
            lastBlueprintMatched = false
            lastHasPrev = false
            lastBlockedByDrm = false
            solvedForCurrentTarget = false
            deckFromSealedFastPath = false
            activeDeck = emptyList()
            triedIrHashes.clear()
            attemptLedger.clear()
            sessionHealPass = 0
            lastHealBanner = ""
            lastBlockerReason = ""
        }
        return ConduitUiSnapshot(
            label = label,
            activeSummary = if (label.isNotBlank()) "Probing $label..." else "Not probed yet"
        )
    }

    /**
     * Solves for up to [maxCount] strongest genuinely distinct Display Adapter candidates
     * and compiles each into an executable 8-slot [CastPipelineIR].
     */
    fun solveTopCandidates(maxCount: Int = 3): ConduitUiSnapshot {
        val myGen: Long
        val vec: SinkVector
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        val sealed: ResolvedCastAdapter?
        val capSrc: CaptureSource
        synchronized(lock) {
            vec = lastVector ?: return uiSnapshotLocked()
            myGen = targetGen
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
            sealed = lastSealed ?: CastAdapterStore.loadPrimary(context, vec.fingerprint)
            capSrc = captureSourceMode
        }

        if (vec.proxyIntercepted) {
            val reason = "VPN/proxy intercept detected on ${vec.targetHost}. Disable or bypass local LAN in your VPN app, then Run Probe again."
            log(ProbeLevel.WARN, "CONDUIT_SOLVE", reason)
            SessionTimeline.state("CONDUIT_SOLVE", "fp=${vec.fingerprint} blocked=vpn_intercept")
            return synchronized(lock) {
                if (targetGen == myGen) {
                    solvedForCurrentTarget = true
                    activeDeck = emptyList()
                    lastBlockerReason = reason
                }
                uiSnapshotLocked()
            }
        }

        // Fast-path: check Master Receiver Stack Blueprint BEFORE full DFS (<3ms clone & cross-link rebind)
        var effectiveSealed = sealed
        var blueprintCloned = false
        var bpMs = 0L
        if (effectiveSealed == null || !effectiveSealed.scorecard.sightGatePassed) {
            val bpT0 = System.nanoTime()
            val bp = CastAdapterStore.loadBlueprint(context, vec.stackBlueprintKey)
            if (bp != null) {
                val cloned = CastAdapterStore.cloneBlueprintForSink(bp, vec)
                bpMs = ((System.nanoTime() - bpT0) / 1_000_000L).coerceAtLeast(0L)
                if (cloned != null) {
                    effectiveSealed = cloned.toResolved(vec, source = "blueprint_clone", sightGatePassed = true)
                    blueprintCloned = true
                    SessionTimeline.state("CONDUIT_BP", "Cloned Master Stack Blueprint ${vec.stackBlueprintKey} in ${bpMs}ms -> ${cloned.displayTitle()}")
                    log(ProbeLevel.OK, "CONDUIT_BP", "Matched Receiver Blueprint (${vec.stackBlueprintKey}, ${bpMs}ms) -> ${cloned.displayTitle()}")
                }
            }
        }

        val compiled = CastCubeCompiler.compile(
            CompileRequest(
                vector = vec,
                chamber = chamber,
                glovebox = glovebox,
                captureSource = capSrc,
                maxCandidates = 64,
                onSlotUpdate = { upd ->
                    val tag = "CTOR:${upd.slot.index}_${upd.slot.shortTag}"
                    val level = when (upd.state) {
                        "BLOCKED" -> ProbeLevel.FAIL
                        "ELIMINATED" -> ProbeLevel.WARN
                        else -> ProbeLevel.INFO
                    }
                    SessionTimeline.state(tag, "[${upd.state}] ${upd.recipeId} (${upd.detail})")
                    if (upd.state != "PASS") {
                        log(level, tag, "[${upd.state}] ${upd.recipeId}: ${upd.detail}")
                    }
                }
            )
        )

        // B-14: resetChamber() during the multi-ms DFS compile replaces lastChamber without
        // bumping targetGen — re-check under the lock so promoteSealed()'s sealed suppression
        // never decides from a pre-reset snapshot (one-solve transient staleness otherwise).
        val chamberNow = synchronized(lock) {
            if (targetGen == myGen) lastChamber ?: chamber else chamber
        }
        val ordered = promoteSealed(vec, chamberNow, glovebox, compiled.candidates, effectiveSealed, capSrc)
        val topDistinct = CastCubeCompiler.pickTopDistinct(ordered, maxCount = maxCount)
        val deck = topDistinct.mapIndexed { idx, adapter ->
            val ir = CastPipelineIrCompiler.compileIr(adapter, vec, glovebox, capSrc)
            val isSealedMatch = isSealedAdapterMatch(adapter, sealed)
            CandidateDeckEntry(
                index = idx,
                adapter = adapter,
                ir = ir,
                status = if (isSealedMatch) CandidateStatus.SEALED else CandidateStatus.READY,
                isSealed = isSealedMatch,
                isHealed = glovebox.healPassCount > 0
            )
        }

        val blocker = when {
            deck.isNotEmpty() -> ""
            compiled.blockedByDrmWall -> "Receiver enforces FairPlay/closed DRM with no open Cast, DLNA, browser, or clear AirPlay lane."
            else -> "No viable adapter found (${compiled.rejectedReasons.joinToString(", ")}). Try Reset Chamber in Settings."
        }

        val committed = synchronized(lock) {
            if (targetGen != myGen) {
                false
            } else {
                lastCandidates = ordered
                selectedIndex = 0
                activeDeck = deck
                solvedForCurrentTarget = true
                deckFromSealedFastPath = false
                lastBlueprintMatched = blueprintCloned
                lastBlockedByDrm = compiled.blockedByDrmWall && deck.isEmpty()
                lastBlockerReason = blocker
                true
            }
        }
        if (!committed) return synchronized(lock) { uiSnapshotLocked() }

        if (deck.isNotEmpty()) {
            val bpTag = if (blueprintCloned) " blueprint=${vec.stackBlueprintKey}(${bpMs}ms)" else ""
            val summary = "fp=${vec.fingerprint} top=${deck.size} of ${ordered.size} candidates (${compiled.elapsedMs}ms) quarantined=${chamberNow.quarantined.size}$bpTag"
            SessionTimeline.state("CONDUIT_SOLVE", summary)
            log(ProbeLevel.OK, "CONDUIT_SOLVE", summary)
            for (entry in deck) {
                val tag = if (entry.isSealed) " [SEALED]" else ""
                log(
                    ProbeLevel.INFO,
                    "CONDUIT_CAND",
                    "#${entry.index + 1} ${entry.adapter.displayTitle()}$tag | ${entry.adapter.displaySubtitle()} | ir=${entry.ir.irHash}"
                )
            }
        } else {
            SessionTimeline.state("CONDUIT_SOLVE", "fp=${vec.fingerprint} empty blocker=$blocker")
            log(ProbeLevel.WARN, "CONDUIT_SOLVE", blocker)
        }

        return synchronized(lock) { uiSnapshotLocked() }
    }

    /** Legacy alias kept for Settings workbench "Re-solve" button. */
    fun resolveForCurrent(): ConduitUiSnapshot = solveTopCandidates(3)

    /**
     * Records an asynchronous Wi-Fi P2P WFD Miracast peer discovery onto the active SinkVector.
     * Returns true when the flag flipped from false -> true on an already-solved target so UI can refresh.
     */
    fun markWfdPeerFound(): Boolean = synchronized(lock) {
        val vec = lastVector ?: return@synchronized false
        if (!vec.wfdMiracastPeerFound) {
            lastVector = vec.copy(wfdMiracastPeerFound = true)
            return@synchronized solvedForCurrentTarget
        }
        false
    }

    /** Returns true when the sealed Primary adapter targets Android OS Wireless Display handoff (no MediaProjection needed). */
    fun isSealedOsMiracast(): Boolean = synchronized(lock) {
        val deckSealed = activeDeck.firstOrNull { it.isSealed }
        if (deckSealed != null) {
            return@synchronized deckSealed.ir.talk.protocol == TalkProtocol.MIRACAST_OS_HANDOFF
        }
        val sealed = lastSealed ?: return@synchronized false
        sealed.chosenRecipeIds[CastSlot.TALK] == "CTRL_MIRACAST_OS_HANDOFF"
    }

    /** Prepares a specific Home deck candidate for live launch and captures the starting timeline sequence. */
    fun prepareDeckLaunch(deckIndex: Int): PreparedLaunch? {
        val launch = synchronized(lock) {
            val vec = lastVector ?: return null
            val entry = activeDeck.getOrNull(deckIndex) ?: return null
            val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
            val ir = CastPipelineIrCompiler.compileIr(entry.adapter, vec, box, captureSourceMode)
            val startSeq = SessionTimeline.currentSeq()
            activeDeck = activeDeck.mapIndexed { idx, cur ->
                if (idx == deckIndex) cur.copy(ir = ir, status = CandidateStatus.CASTING)
                else if (cur.status == CandidateStatus.CASTING) cur.copy(status = if (cur.isSealed) CandidateStatus.SEALED else CandidateStatus.READY)
                else cur
            }
            val fullIdx = lastCandidates.indexOfFirst { it.adapterKey == entry.adapter.adapterKey }
            if (fullIdx >= 0) selectedIndex = fullIdx
            PreparedLaunch(deckIndex, entry.adapter, ir, box, startSeq)
        }
        logLaunchIr(launch)
        return launch
    }

    /** Prepares the sealed Primary adapter directly (1-tap "Cast Sealed" shortcut on Home; zero-DFS fast path). */
    fun prepareSealedLaunch(): PreparedLaunch? {
        val fastDirect = synchronized(lock) {
            if (activeDeck.isNotEmpty()) return@synchronized null
            val vec = lastVector ?: return@synchronized null
            val sealed = lastSealed?.takeIf { it.scorecard.sightGatePassed } ?: return@synchronized null
            // B-6: the SAME chamber reconciliation promoteSealed() enforces — a sealed Primary
            // whose lane was later quarantined/failed must not be 1-tap launched ahead of
            // healthy candidates. Fall through to solveTopCandidates(), whose promoteSealed()
            // suppresses the dead lane and decks the best healthy alternative instead.
            val chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            val sealedRecipeEliminated = sealed.chosenRecipeIds.any { (slot, id) ->
                slot != CastSlot.LINK && chamber.isQuarantined(slot, id)
            }
            if (sealedRecipeEliminated || chamber.isAdapterFailed(sealed.adapterKey)) {
                SessionTimeline.state("CONDUIT_SEALED", "Sealed fast path skipped: lane quarantined/failed in the Elimination Chamber")
                return@synchronized null
            }
            val cloned = CastAdapterStore.cloneBlueprintForSink(sealed, vec) ?: return@synchronized null
            val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
            val ir = CastPipelineIrCompiler.compileIr(cloned, vec, box, captureSourceMode)
            val startSeq = SessionTimeline.currentSeq()
            val entry = CandidateDeckEntry(
                index = 0,
                adapter = cloned,
                ir = ir,
                status = CandidateStatus.CASTING,
                isSealed = true,
                isHealed = box.healPassCount > 0
            )
            lastCandidates = listOf(cloned)
            selectedIndex = 0
            activeDeck = listOf(entry)
            solvedForCurrentTarget = true
            deckFromSealedFastPath = true
            PreparedLaunch(0, cloned, ir, box, startSeq)
        }
        if (fastDirect != null) {
            logLaunchIr(fastDirect)
            return fastDirect
        }
        val hasDeck = synchronized(lock) { activeDeck.isNotEmpty() }
        if (!hasDeck) solveTopCandidates(3)
        val sealedIdx = synchronized(lock) {
            val idx = activeDeck.indexOfFirst { it.isSealed }
            if (idx >= 0) idx else if (activeDeck.isNotEmpty()) 0 else -1
        }
        return if (sealedIdx >= 0) prepareDeckLaunch(sealedIdx) else null
    }

    /**
     * Expands a 1-card sealed fast-path deck into up to [maxCount] distinct candidates while preserving
     * current entry statuses (e.g. CASTING / FAILED_*) and tried IR hashes.
     */
    fun ensureFullDeckSolved(maxCount: Int = 3): ConduitUiSnapshot {
        val myGen: Long
        val vec: SinkVector
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        val sealed: ResolvedCastAdapter?
        val capSrc: CaptureSource
        val existingEntries: List<CandidateDeckEntry>
        synchronized(lock) {
            if (!deckFromSealedFastPath && activeDeck.size >= maxCount) return uiSnapshotLocked()
            vec = lastVector ?: return uiSnapshotLocked()
            myGen = targetGen
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
            sealed = lastSealed ?: CastAdapterStore.loadPrimary(context, vec.fingerprint)
            capSrc = captureSourceMode
            existingEntries = activeDeck.toList()
        }
        if (vec.proxyIntercepted) return synchronized(lock) { uiSnapshotLocked() }

        val compiled = CastCubeCompiler.compile(
            CompileRequest(
                vector = vec,
                chamber = chamber,
                glovebox = glovebox,
                captureSource = capSrc,
                maxCandidates = 64
            )
        )
        // B-14: same resetChamber()-during-compile re-check as solveTopCandidates().
        val chamberNow = synchronized(lock) {
            if (targetGen == myGen) lastChamber ?: chamber else chamber
        }
        val ordered = promoteSealed(vec, chamberNow, glovebox, compiled.candidates, sealed, capSrc)
        val existingByKey = existingEntries.associateBy { it.adapter.adapterKey }
        val existingByIr = existingEntries.associateBy { it.ir.irHash }
        val mergedAdapters = ArrayList<CompiledCastAdapter>(maxCount)
        for (e in existingEntries) mergedAdapters += e.adapter
        val extra = CastCubeCompiler.pickTopDistinct(
            ordered.filterNot { cand ->
                cand.adapterKey in existingByKey ||
                    existingEntries.any { it.adapter.diversityGroupKey() == cand.diversityGroupKey() }
            },
            maxCount = (maxCount - mergedAdapters.size).coerceAtLeast(0)
        )
        mergedAdapters += extra

        val expandedDeck = mergedAdapters.take(maxCount).mapIndexed { idx, adapter ->
            val ir = CastPipelineIrCompiler.compileIr(adapter, vec, glovebox, capSrc)
            val prev = existingByKey[adapter.adapterKey] ?: existingByIr[ir.irHash]
            if (prev != null) {
                prev.copy(index = idx, adapter = adapter, ir = ir)
            } else {
                val isSealedMatch = isSealedAdapterMatch(adapter, sealed)
                CandidateDeckEntry(
                    index = idx,
                    adapter = adapter,
                    ir = ir,
                    status = if (isSealedMatch) CandidateStatus.SEALED else CandidateStatus.READY,
                    isSealed = isSealedMatch,
                    isHealed = glovebox.healPassCount > 0
                )
            }
        }

        synchronized(lock) {
            if (targetGen == myGen) {
                lastCandidates = ordered
                activeDeck = expandedDeck
                deckFromSealedFastPath = false
                solvedForCurrentTarget = true
            }
            return uiSnapshotLocked()
        }
    }

    /** Prepares whichever candidate is currently selected in the Settings workbench. */
    fun prepareCurrentWorkbenchLaunch(): PreparedLaunch? {
        val launch = synchronized(lock) {
            val vec = lastVector ?: return null
            val cand = lastCandidates.getOrNull(selectedIndex) ?: return null
            val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
            val ir = CastPipelineIrCompiler.compileIr(cand, vec, box, captureSourceMode)
            val deckIdx = activeDeck.indexOfFirst { it.adapter.adapterKey == cand.adapterKey }
            PreparedLaunch(deckIdx, cand, ir, box, SessionTimeline.currentSeq())
        }
        logLaunchIr(launch)
        return launch
    }

    private fun logLaunchIr(launch: PreparedLaunch) {
        val tuple = CastSlot.ordered.joinToString(",") { launch.adapter.chosenRecipeIds[it] ?: "?" }
        val header = "fp=${launch.ir.fingerprint} ir=${launch.ir.irHash} ${launch.adapter.displayTitle()} tuple=[$tuple]"
        SessionTimeline.state("CONDUIT_EXEC", header)
        log(ProbeLevel.STEP, "CONDUIT_EXEC", header)
        for (slotLine in launch.ir.slotSummaryLines()) {
            SessionTimeline.state("CONDUIT_IR", slotLine)
        }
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

    /**
     * Handles the Home 3-button feedback sheet:
     *  - [VisualFeedback.CRISP] ("Casting") -> seals adapter as Primary (+ .prev) & keeps streaming.
     *  - [VisualFeedback.BLACK_SCREEN] / [VisualFeedback.LOADING] -> slices Master Log since [launch.startSeq],
     *    attributes causal slots, updates Elimination Chamber, advances to the next untried candidate, OR runs
     *    [MasterLogSelfHealer] when all deck candidates displayed nothing!
     */
    fun onAttemptFeedback(
        feedback: VisualFeedback,
        launch: PreparedLaunch,
        detail: String = ""
    ): FeedbackOutcome {
        val myGen: Long
        val myFeedbackSeq: Long
        val vec: SinkVector
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        val capSrc: CaptureSource
        synchronized(lock) {
            vec = lastVector ?: return FeedbackOutcome.NoActive
            if (vec.fingerprint != launch.ir.fingerprint) return FeedbackOutcome.NoActive
            myGen = targetGen
            myFeedbackSeq = ++feedbackSeq
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
            capSrc = captureSourceMode
        }

        if (feedback == VisualFeedback.CRISP) {
            sealCandidate(myGen, vec, launch.adapter, chamber, glovebox, source = "sight_gate")
                ?: return FeedbackOutcome.NoActive
            synchronized(lock) {
                if (targetGen == myGen) {
                    activeDeck = activeDeck.mapIndexed { idx, e ->
                        if (idx == launch.deckIndex || e.adapter.adapterKey == launch.adapter.adapterKey) {
                            e.copy(status = CandidateStatus.SEALED, isSealed = true, lastDiagnosis = "Verified Casting")
                        } else {
                            e.copy(isSealed = false)
                        }
                    }
                    lastBlockerReason = ""
                }
            }
            return FeedbackOutcome.Sealed(
                snapshot = snapshot(),
                adapter = launch.adapter,
                summary = "Sealed ${launch.adapter.displayTitle()} for ${vec.displayLabel}"
            )
        }

        // Failure path: slice the Master Log for this exact attempt & perform causal wire audit
        val endSeq = SessionTimeline.currentSeq()
        val slice = SessionTimeline.sliceSince(launch.startSeq, endSeq)
        val analysis = LogCausalAnalyzer.analyze(slice, launch.ir, feedback, vec)
        val record = AttemptRecord(
            adapter = launch.adapter,
            ir = launch.ir,
            startSeq = launch.startSeq,
            endSeq = endSeq,
            feedback = feedback,
            analysis = analysis
        )

        val (updatedChamber, quarantineEntry) = CastEliminationChamber.recordFailure(
            state = chamber,
            adapter = launch.adapter,
            vec = vec,
            feedback = feedback,
            detail = detail.ifBlank { analysis.summary },
            causalSlots = analysis.causalSlots
        )
        // B-14: the disk persist happens INSIDE the commit lock below. Saving here (before the
        // commit) raced last-writer-wins against concurrent feedback commits — in-memory state
        // stayed correct via the lost-update guard, but a crash in the window could resurrect
        // a stale persisted chamber on next launch.

        val auditMsg = buildString {
            append(analysis.summary)
            if (quarantineEntry != null) {
                append(" | quarantined ${quarantineEntry.slot.shortTag}:${quarantineEntry.recipeId}")
            }
        }
        SessionTimeline.state("CONDUIT_AUDIT", auditMsg)
        log(ProbeLevel.WARN, "CONDUIT_AUDIT", auditMsg)

        val failedStatus = when (feedback) {
            VisualFeedback.BLACK_SCREEN -> CandidateStatus.FAILED_BLACK
            VisualFeedback.LOADING -> CandidateStatus.FAILED_LOADING
            else -> CandidateStatus.FAILED_OTHER
        }

        var nextCandidate: CandidateDeckEntry?
        val currentLedgerSnapshot: List<AttemptRecord>
        val triedHashesSnapshot: Set<String>
        val nextHealPass: Int
        val shouldExpandFastPath: Boolean
        var chamberCommitted = updatedChamber
        var chamberReMerged = false
        synchronized(lock) {
            if (targetGen != myGen) {
                // Target switched mid-attempt: the failure still happened on the OLD
                // fingerprint's chamber — persist it (under the lock, in order) before
                // reporting NoActive.
                CastEliminationChamber.save(context, updatedChamber)
                return FeedbackOutcome.NoActive
            }
            if (feedbackSeq != myFeedbackSeq) {
                // Lost-update guard: a concurrent feedback for this SAME target committed
                // between our snapshot and this commit. Re-apply this attempt's failure on
                // top of the newer chamber instead of clobbering its quarantines.
                val latest = lastChamber
                if (latest != null) {
                    val reapplied = CastEliminationChamber.recordFailure(
                        state = latest,
                        adapter = launch.adapter,
                        vec = vec,
                        feedback = feedback,
                        detail = detail.ifBlank { analysis.summary },
                        causalSlots = analysis.causalSlots
                    )
                    chamberCommitted = reapplied.first
                    chamberReMerged = true
                }
            }
            lastChamber = chamberCommitted
            // B-14: persist inside the commit lock so concurrent feedbacks' disk writes
            // serialize in commit order — the last bytes on disk are always the newest
            // committed chamber (atomic tmp+rename per write; no callbacks, lock-safe).
            CastEliminationChamber.save(context, chamberCommitted)
            triedIrHashes += launch.ir.irHash
            attemptLedger += record
            activeDeck = activeDeck.mapIndexed { idx, e ->
                if (idx == launch.deckIndex || e.ir.irHash == launch.ir.irHash) {
                    e.copy(status = failedStatus, lastDiagnosis = analysis.summary)
                } else e
            }
            nextCandidate = activeDeck.firstOrNull {
                it.status == CandidateStatus.READY ||
                    it.status == CandidateStatus.HEALED ||
                    (it.status == CandidateStatus.SEALED && it.ir.irHash !in triedIrHashes)
            }
            shouldExpandFastPath = (nextCandidate == null && deckFromSealedFastPath)
            currentLedgerSnapshot = attemptLedger.toList()
            triedHashesSnapshot = triedIrHashes.toSet()
            nextHealPass = sessionHealPass + 1
        }
        if (chamberReMerged) {
            SessionTimeline.state("CONDUIT_AUDIT", "Chamber re-merged after concurrent feedback (lost-update guard)")
        }

        if (shouldExpandFastPath) {
            ensureFullDeckSolved(3)
            nextCandidate = synchronized(lock) {
                if (targetGen != myGen) return FeedbackOutcome.NoActive
                activeDeck.firstOrNull {
                    it.status == CandidateStatus.READY ||
                        it.status == CandidateStatus.HEALED ||
                        (it.status == CandidateStatus.SEALED && it.ir.irHash !in triedIrHashes)
                }
            }
        }

        if (nextCandidate != null) {
            val chosen = nextCandidate!!
            log(
                ProbeLevel.STEP,
                "CONDUIT_NEXT",
                "Advancing to #${chosen.index + 1} ${chosen.adapter.displayTitle()} (${chosen.adapter.displaySubtitle()})"
            )
            return FeedbackOutcome.AdvanceToCandidate(
                snapshot = snapshot(),
                nextIndex = chosen.index,
                nextEntry = chosen,
                diagnosis = analysis.summary
            )
        }

        // All current deck candidates displayed nothing -> run MasterLogSelfHealer!
        log(
            ProbeLevel.STEP,
            "SELF_HEAL",
            "All ${activeDeck.size} candidate(s) failed — auditing Master Log (${currentLedgerSnapshot.size} attempt slices) for self-heal pass $nextHealPass/${MasterLogSelfHealer.MAX_HEAL_PASSES}..."
        )
        SessionTimeline.state("SELF_HEAL", "Starting pass=$nextHealPass attempts=${currentLedgerSnapshot.size}")

        val healResult = MasterLogSelfHealer.heal(
            vec = vec,
            chamber = chamberCommitted,
            glovebox = glovebox,
            attempts = currentLedgerSnapshot,
            healPass = nextHealPass,
            triedIrHashes = triedHashesSnapshot,
            captureSource = capSrc
        )

        SinkGloveboxStore.save(context, healResult.updatedGlovebox)
        CastEliminationChamber.save(context, healResult.updatedChamber)

        if (healResult.status == HealStatus.HEALED && healResult.healedCandidates.isNotEmpty()) {
            val healedDeck = healResult.healedCandidates.mapIndexed { idx, adapter ->
                val healedIr = CastPipelineIrCompiler.compileIr(adapter, vec, healResult.updatedGlovebox, capSrc)
                CandidateDeckEntry(
                    index = idx,
                    adapter = adapter,
                    ir = healedIr,
                    status = CandidateStatus.HEALED,
                    isSealed = false,
                    isHealed = true,
                    lastDiagnosis = "Repaired (pass ${healResult.healPass})"
                )
            }
            synchronized(lock) {
                if (targetGen != myGen) return FeedbackOutcome.NoActive
                sessionHealPass = healResult.healPass
                lastGlovebox = healResult.updatedGlovebox
                lastChamber = healResult.updatedChamber
                lastCandidates = healResult.healedCandidates
                selectedIndex = 0
                activeDeck = healedDeck
                lastHealBanner = healResult.summary
                lastBlockerReason = ""
            }
            for (m in healResult.mutations) {
                SessionTimeline.state("SELF_HEAL", "PATCH: $m")
                log(ProbeLevel.OK, "SELF_HEAL", "PATCH: $m")
            }
            log(ProbeLevel.OK, "SELF_HEAL", healResult.summary)
            return FeedbackOutcome.SelfHealed(
                snapshot = snapshot(),
                healResult = healResult,
                nextIndex = 0,
                nextEntry = healedDeck.first(),
                diagnosis = analysis.summary
            )
        } else {
            val reason = healResult.blockerReason.ifBlank { healResult.summary }
            synchronized(lock) {
                if (targetGen == myGen) {
                    sessionHealPass = healResult.healPass
                    lastGlovebox = healResult.updatedGlovebox
                    lastChamber = healResult.updatedChamber
                    lastHealBanner = healResult.summary
                    lastBlockerReason = reason
                    lastBlockedByDrm = healResult.status == HealStatus.HARD_BLOCKED && vec.drmWallDetected
                }
            }
            SessionTimeline.state("SELF_HEAL", "STOP status=${healResult.status.name} reason=$reason")
            log(ProbeLevel.FAIL, "SELF_HEAL", reason)
            return FeedbackOutcome.Blocked(
                snapshot = snapshot(),
                reason = reason,
                diagnosis = analysis.summary
            )
        }
    }

    /** Legacy TvScreenMarkerBar callback (Settings Diagnostics workbench). */
    fun onVisualFeedback(
        stateName: String,
        detail: String = "",
        expectedFingerprint: String? = null,
        expectedAdapterKey: String? = null
    ): ConduitUiSnapshot? {
        val feedback = VisualFeedback.fromMarkerState(stateName) ?: return null
        val launch = synchronized(lock) {
            val vec = lastVector ?: return null
            if (expectedFingerprint != null && vec.fingerprint != expectedFingerprint) return null
            val cand = lastCandidates.getOrNull(selectedIndex) ?: return null
            if (expectedAdapterKey != null && cand.adapterKey != expectedAdapterKey) return null
            val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
            val ir = CastPipelineIrCompiler.compileIr(cand, vec, box, captureSourceMode)
            val deckIdx = activeDeck.indexOfFirst { it.adapter.adapterKey == cand.adapterKey }
            PreparedLaunch(deckIdx, cand, ir, box, (SessionTimeline.currentSeq() - 80L).coerceAtLeast(0L))
        }
        onAttemptFeedback(feedback, launch, detail)
        return snapshot()
    }

    fun currentCandidate(): Pair<CompiledCastAdapter, SinkGlovebox>? = synchronized(lock) {
        val vec = lastVector ?: return null
        val cand = lastCandidates.getOrNull(selectedIndex) ?: activeDeck.firstOrNull()?.adapter ?: return null
        val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
        cand to box
    }

    fun currentIr(): CastPipelineIR? = synchronized(lock) {
        val vec = lastVector ?: return null
        val cand = lastCandidates.getOrNull(selectedIndex) ?: activeDeck.firstOrNull()?.adapter ?: return null
        val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
        CastPipelineIrCompiler.compileIr(cand, vec, box, captureSourceMode)
    }

    fun currentVector(): SinkVector? = synchronized(lock) { lastVector }

    fun currentGlovebox(): SinkGlovebox? = synchronized(lock) { lastGlovebox }

    fun stepCandidate(delta: Int = 1): ConduitUiSnapshot? = synchronized(lock) {
        if (lastVector == null || lastCandidates.size <= 1) return@synchronized null
        val n = lastCandidates.size
        selectedIndex = ((selectedIndex + delta) % n + n) % n
        uiSnapshotLocked()
    }

    fun sealCurrentManual(): ConduitUiSnapshot? {
        val myGen: Long
        val vec: SinkVector
        val cand: CompiledCastAdapter
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        synchronized(lock) {
            vec = lastVector ?: return null
            cand = lastCandidates.getOrNull(selectedIndex) ?: activeDeck.firstOrNull()?.adapter ?: return null
            myGen = targetGen
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
        }
        return sealCandidate(myGen, vec, cand, chamber, glovebox, source = "manual")
    }

    fun saveTizenAuthToken(fingerprint: String, token: String) {
        val clean = token.trim()
        if (fingerprint.isBlank() || clean.isBlank()) return
        val existing = synchronized(lock) {
            if (lastVector?.fingerprint == fingerprint) lastGlovebox else null
        } ?: SinkGloveboxStore.load(context, fingerprint)
        if (existing.tizenAuthToken == clean) return
        val updated = existing.copy(
            tizenAuthToken = clean,
            updatedAtMs = System.currentTimeMillis()
        )
        SinkGloveboxStore.save(context, updated)
        synchronized(lock) {
            if (lastVector?.fingerprint == fingerprint) {
                lastGlovebox = updated
            }
        }
        SessionTimeline.state("TIZEN_TOKEN", "Persisted Tizen remote token for fp=$fingerprint")
        log(ProbeLevel.OK, "TIZEN_TOKEN", "Saved TV remote pairing token (future Browser Mirror launches silently)")
    }

    fun saveWebOsClientKey(fingerprint: String, clientKey: String) {
        val clean = clientKey.trim()
        if (fingerprint.isBlank() || clean.isBlank()) return
        val existing = synchronized(lock) {
            if (lastVector?.fingerprint == fingerprint) lastGlovebox else null
        } ?: SinkGloveboxStore.load(context, fingerprint)
        if (existing.webOsClientKey == clean) return
        val updated = existing.copy(
            webOsClientKey = clean,
            updatedAtMs = System.currentTimeMillis()
        )
        SinkGloveboxStore.save(context, updated)
        synchronized(lock) {
            if (lastVector?.fingerprint == fingerprint) {
                lastGlovebox = updated
            }
        }
        SessionTimeline.state("WEBOS_KEY", "Persisted LG webOS client-key for fp=$fingerprint")
        log(ProbeLevel.OK, "WEBOS_KEY", "Saved LG webOS pairing key (future launches skip the TV prompt)")
    }

    fun saveCustomCastAppId(appId: String): ConduitUiSnapshot {
        val clean = appId.trim()
        val myGen: Long
        val vec: SinkVector
        val existing: SinkGlovebox
        synchronized(lock) {
            vec = lastVector ?: return snapshot()
            myGen = targetGen
            existing = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
        }
        val updated = existing.copy(
            castCustomAppId = clean,
            updatedAtMs = System.currentTimeMillis()
        )
        SinkGloveboxStore.save(context, updated)
        val shouldResolve: Boolean
        synchronized(lock) {
            // Generation guard (not just fingerprint): if this sink was re-probed while the
            // settings pane was open, do NOT overwrite the fresh probe vector with our stale
            // snapshot — only patch the single field we own.
            if (targetGen == myGen && lastVector?.fingerprint == vec.fingerprint) {
                lastGlovebox = updated
                lastVector = lastVector?.copy(customCastAppId = clean) ?: vec.copy(customCastAppId = clean)
                shouldResolve = solvedForCurrentTarget
            } else {
                shouldResolve = false
            }
        }
        val msg = if (clean.isNotBlank()) "Custom Cast Web Receiver App ID set to $clean" else "Reset Cast Web Receiver App ID to default (DashCast)"
        SessionTimeline.state("CAST_APP_ID", msg)
        log(ProbeLevel.OK, "CAST_APP_ID", msg)
        return if (shouldResolve) solveTopCandidates(3) else snapshot()
    }

    private fun promoteSealed(
        vec: SinkVector,
        chamber: CastEliminationChamberState,
        glovebox: SinkGlovebox,
        compiledCandidates: List<CompiledCastAdapter>,
        sealed: ResolvedCastAdapter?,
        capSrc: CaptureSource
    ): List<CompiledCastAdapter> {
        if (sealed == null || !sealed.scorecard.sightGatePassed || sealed.chosenRecipeIds.isEmpty()) {
            return compiledCandidates
        }
        // Chamber reconciliation: a sealed Primary whose own recipes were later quarantined
        // or whose adapter was marked failed must NOT be re-pinned ahead of healthy
        // candidates — otherwise a permanently broken sealed lane (firmware/network change)
        // is re-proposed at rank #1 forever, with no escape short of an app-data wipe.
        val sealedRecipeEliminated = sealed.chosenRecipeIds.any { (slot, id) ->
            slot != CastSlot.LINK && chamber.isQuarantined(slot, id)
        }
        if (sealedRecipeEliminated || chamber.isAdapterFailed(sealed.adapterKey)) {
            SessionTimeline.state("CONDUIT_SEALED", "Sealed Primary skipped: its lane is quarantined/failed in the Elimination Chamber")
            log(ProbeLevel.WARN, "CONDUIT_SEALED", "Sealed Primary not promoted (eliminated by chamber) — re-verify via Sight Gate to re-seal")
            return compiledCandidates
        }
        val existingIdx = compiledCandidates.indexOfFirst { isSealedAdapterMatch(it, sealed) }
        val target: CompiledCastAdapter = if (existingIdx >= 0) {
            compiledCandidates[existingIdx]
        } else {
            CastAdapterStore.cloneBlueprintForSink(sealed, vec) ?: CastCubeCompiler.compile(
                CompileRequest(
                    vector = vec,
                    chamber = chamber,
                    glovebox = glovebox,
                    pinnedByUser = sealed.chosenRecipeIds,
                    captureSource = capSrc,
                    maxCandidates = 1
                )
            ).candidates.firstOrNull() ?: return compiledCandidates
        }
        // Never let a slower sealed fallback (e.g. DLNA) demote an unquarantined faster DeliveryTier (e.g. Cast 0F5096E8 / AirPlay / Direct)
        val others = compiledCandidates.filterNot { it.adapterKey == target.adapterKey }
        val fasterTier = others.filter { it.deliveryTier.rank < target.deliveryTier.rank }
        val sameOrSlower = others.filter { it.deliveryTier.rank >= target.deliveryTier.rank }
        return fasterTier + listOf(target) + sameOrSlower
    }

    companion object {
        /**
         * Returns true when [adapter] matches the receiver's sight-gate-verified [sealed] Primary,
         * including when Slot 0 (`LINK`) was rebound across Wi-Fi bands (e.g. 5 GHz <-> 2.4 GHz).
         */
        fun isSealedAdapterMatch(adapter: CompiledCastAdapter, sealed: ResolvedCastAdapter?): Boolean {
            if (sealed == null || !sealed.scorecard.sightGatePassed) return false
            if (adapter.adapterKey == sealed.adapterKey) return true
            if (sealed.chosenRecipeIds.isEmpty()) return false
            return CastSlot.ordered.all { slot ->
                slot == CastSlot.LINK || adapter.chosenRecipeIds[slot] == sealed.chosenRecipeIds[slot]
            }
        }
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
        SinkGloveboxStore.save(context, glovebox.copy(updatedAtMs = System.currentTimeMillis()))
        val msg = "fp=${vec.fingerprint} primary=${cand.displayTitle()} (${resolved.scorecard.actualTotal}/${resolved.scorecard.potentialTotal} slots) tier=${resolved.deliveryTier.name} bp=${resolved.stackBlueprintKey} source=$source prevRotated=$rotated"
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
        synchronized(lock) {
            if (targetGen != myGen) return uiSnapshotLocked()
            lastSealed = restored
            lastHasPrev = CastAdapterStore.hasPrevious(context, fp)
        }
        return solveTopCandidates(3)
    }

    fun resetChamber(): ConduitUiSnapshot? {
        val myGen: Long
        val fp: String
        val vec: SinkVector
        val existingBox: SinkGlovebox
        synchronized(lock) {
            val v = lastVector ?: return null
            myGen = targetGen
            fp = v.fingerprint
            vec = v
            existingBox = lastGlovebox ?: SinkGloveboxStore.load(context, v.fingerprint)
        }
        val cleanChamber = CastEliminationChamber.clear(context, fp)
        val cleanBox = SinkGloveboxStore.clear(context, fp).copy(
            avTransportControlUrl = vec.avTransportControlUrl,
            connectionManagerControlUrl = vec.connectionManagerControlUrl,
            avTransportEventSubUrl = vec.avTransportEventSubUrl,
            tizenAuthToken = existingBox.tizenAuthToken,
            webOsClientKey = existingBox.webOsClientKey,
            castCustomAppId = existingBox.castCustomAppId,
            updatedAtMs = System.currentTimeMillis()
        )
        SinkGloveboxStore.save(context, cleanBox)
        SessionTimeline.state("CONDUIT_CHAMBER", "fp=$fp reset=true gloveboxReset=true pairingPreserved=true")
        log(ProbeLevel.INFO, "CONDUIT_CHAMBER", "Cleared chamber quarantines & self-heal overrides for $fp (kept TV pairing keys)")
        synchronized(lock) {
            if (targetGen != myGen) return uiSnapshotLocked()
            lastChamber = cleanChamber
            lastGlovebox = cleanBox
            triedIrHashes.clear()
            attemptLedger.clear()
            sessionHealPass = 0
            lastHealBanner = ""
            lastBlockerReason = ""
        }
        return solveTopCandidates(3)
    }

    fun causalLedgerSummary(): String = synchronized(lock) {
        val vec = lastVector ?: return "No receiver probed yet."
        val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
        val ch = lastChamber ?: CastEliminationChamberState.empty(vec.fingerprint)
        val ir = currentIr()
        val warn = vec.displayWarning
        buildString {
            appendLine("Receiver: ${vec.displayLabel} (${vec.targetHost}) fp=${vec.fingerprint} bp=${vec.stackBlueprintKey}")
            if (vec.stackArchetype.isNotBlank()) appendLine("Stack: ${vec.stackArchetype}")
            if (warn.hasWarning) appendLine("Warning: ${warn.badge} — ${warn.detail}")
            appendLine("Glovebox: ${box.summaryText()}")
            if (ir != null) {
                appendLine("--- Active 8-Slot CastPipelineIR (${ir.irHash}) ---")
                ir.slotSummaryLines().forEach { appendLine(it) }
            }
            val matrix = CastEliminationChamber.buildChamberMatrix(vec, ch)
            if (matrix.isNotEmpty()) {
                appendLine("--- Elimination Chamber (${ch.verifiedRecipes.size} verified / ${ch.quarantined.size} quarantined) ---")
                matrix.take(12).forEach { row ->
                    appendLine("[${row.status}] ${row.slot.shortTag}:${row.recipeId} (${row.detail})")
                }
            }
            if (attemptLedger.isNotEmpty()) {
                appendLine("--- Attempt Audit Ledger (${attemptLedger.size}) ---")
                attemptLedger.forEachIndexed { idx, rec ->
                    appendLine("#${idx + 1} [${rec.ir.irHash}] ${rec.analysis.summary}")
                }
            }
            if (lastHealBanner.isNotBlank()) {
                appendLine("Last Self-Heal: $lastHealBanner")
            }
        }.trim()
    }

    fun snapshot(): ConduitUiSnapshot = synchronized(lock) { uiSnapshotLocked() }

    private fun uiSnapshotLocked(): ConduitUiSnapshot {
        val vec = lastVector ?: return ConduitUiSnapshot()
        val top = lastCandidates.getOrNull(selectedIndex) ?: activeDeck.firstOrNull()?.adapter
        val warn = vec.displayWarning
        val active = when {
            top != null -> top.shortLabel()
            vec.proxyIntercepted -> "VPN/proxy intercept on ${vec.targetHost}"
            lastBlockedByDrm -> "Blocked by FairPlay / closed DRM"
            !solvedForCurrentTarget -> "Ready to solve (${vec.stackArchetype.ifBlank { "probed" }})"
            else -> "No viable candidate"
        }
        val sealed = lastSealed?.let { "${it.deliveryTier.label} (${it.scorecard.actualTotal}/${it.scorecard.potentialTotal}, ${it.source})" } ?: "None"
        return ConduitUiSnapshot(
            fingerprint = vec.fingerprint,
            label = vec.displayLabel,
            targetHost = vec.targetHost,
            stackArchetype = vec.stackArchetype,
            candidateCount = lastCandidates.size,
            selectedRank = if (top != null) selectedIndex + 1 else 0,
            activeSummary = active,
            sealedSummary = sealed,
            hasSealedPrimary = lastSealed != null && lastSealed!!.scorecard.sightGatePassed,
            blueprintMatched = lastBlueprintMatched,
            quarantinedCount = lastChamber?.quarantined?.size ?: 0,
            hasPrev = lastHasPrev,
            blockedByDrmWall = lastBlockedByDrm,
            proxyIntercepted = vec.proxyIntercepted,
            warningSeverity = warn.severity,
            warningBadge = warn.badge,
            warningDetail = warn.detail,
            solved = solvedForCurrentTarget,
            healPassCount = sessionHealPass,
            lastHealSummary = lastHealBanner,
            blockerReason = lastBlockerReason,
            deck = activeDeck
        )
    }

    private fun log(level: ProbeLevel, tag: String, msg: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))
    }
}
