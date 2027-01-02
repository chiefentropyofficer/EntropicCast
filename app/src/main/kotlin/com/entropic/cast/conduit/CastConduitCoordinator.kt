package com.entropic.cast.conduit

import android.content.Context
import com.entropic.cast.codec.CodecToolbox
import com.entropic.cast.log.SessionTimeline
import com.entropic.cast.model.ActiveWifiLink
import com.entropic.cast.model.ProbeLevel
import com.entropic.cast.model.ProbeLogEntry
import com.entropic.cast.probe.WarningSeverity
import java.util.concurrent.Executors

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

    /**
     * Terminal stop outcomes, grouped in their own nested sealed hierarchy: a plain
     * `is FeedbackOutcome.Blocked ->` branch keeps matching every Blocked variant, so adding
     * new stop outcomes (like [SealFailed]) never breaks exhaustive `when`s.
     */
    sealed class Blocked : FeedbackOutcome() {
        abstract val snapshot: ConduitUiSnapshot
        abstract val reason: String
        abstract val diagnosis: String

        data class Generic(
            override val snapshot: ConduitUiSnapshot,
            override val reason: String,
            override val diagnosis: String
        ) : Blocked()

        /**
         * Low-17 (honest seal-failure outcome): the CRISP verdict could not be persisted.
         * The stream keeps running, but the 1-tap sealed Primary (plus its .prev rollback
         * and Master Blueprint) was NOT saved — previously this misreported as NoActive
         * ("no target") while the UI showed a generic deck with a stuck "Casting..." entry.
         */
        data class SealFailed(
            override val snapshot: ConduitUiSnapshot,
            override val reason: String,
            override val diagnosis: String
        ) : Blocked()
    }

    data object NoActive : FeedbackOutcome()
}

/**
 * R4-9: honest workbench rollback outcome — the refusal reason distinguishes "no .prev
 * saved", "already rolled back once", "failed validation", and "primary write failed",
 * which the old null return collapsed into one misleading toast.
 */
sealed class ConduitRollbackResult {
    data class Restored(val snapshot: ConduitUiSnapshot) : ConduitRollbackResult()
    data class Refused(val reason: String) : ConduitRollbackResult()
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
    val deck: List<CandidateDeckEntry> = emptyList(),
    /** M-7(c): true when any active (non-expired) quarantine currently constrains this sink — surfaced for Settings. */
    val degraded: Boolean = false,
    val degradedDetail: String = ""
)

/**
 * Single orchestrator wiring Stack Probe v3 -> DisplayFeatureVector (SinkVector)
 * -> 8-slot CastCubeCompiler -> CastPipelineIR -> CastEliminationChamber
 * -> MasterLogSelfHealer -> SinkGlovebox -> CastAdapterStore (Primary + Stack Blueprints).
 *
 * H-1 concurrency contract: every state mutation commits IN-MEMORY under [lock] FIRST
 * (bumping the monotonic [conduitRev]), and only then persists. A mutation that computed on
 * a snapshot taken before somebody else committed RE-APPLIES itself onto the latest state
 * via [ConduitRevisionGate] instead of wholesale-replacing it, so a pre-heal transient
 * snapshot committed post-heal can never erase the heal's quarantines from memory or disk.
 * Disk persists happen inside the commit lock (B-14 commit-order serialization) through the
 * merge-aware applyAndSave stores (H-1c), which hold a java.nio FileLock on the sidecar
 * `<file>.lock` so the second coordinator instance (CastBridgeRuntime) can never be
 * last-writer-wins clobbered either.
 */
class CastConduitCoordinator(
    context: Context,
    private val onLog: (ProbeLogEntry) -> Unit
) {
    private val context: Context = context.applicationContext
    private val lock = Any()
    private var targetGen: Long = 0L

    /**
     * H-1: monotonic mutation revision, bumped under [lock] on EVERY committed state
     * mutation. Snapshots carry the rev they were taken at; a commit whose base rev no longer
     * matches re-applies its mutation onto the latest state ([ConduitRevisionGate.commit]).
     */
    private var conduitRev: Long = 0L

    /**
     * R3-M8: bumped (under [lock]) every time the user explicitly resets the chamber.
     * An in-flight heal that started BEFORE a Reset snapshots this counter; its commit
     * drops the heal's deltas when the counter moved — re-applying pre-Reset quarantine
     * conclusions onto the freshly cleaned state silently undid the recovery path the
     * Reset exists for.
     * R8-M4: the same guard now also covers the attempt-feedback failure commit and the
     * transient-cooldown commit (both used to check only targetGen, so a feedback landing
     * in the gap between the Reset's counter bump and its second lock section resurrected
     * a PERMANENT quarantine onto the freshly cleared file). @Volatile for the
     * entry-time baselines those two paths read before acquiring [lock].
     */
    @Volatile private var chamberResetCount: Long = 0L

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

    /**
     * M-9/M-15: attempt token ([SessionTimeline.beginAttempt]) of the ACTIVE launch, captured
     * under [lock] at every launch start. The legacy visual-feedback path used to fabricate
     * `currentSeq() - 80`, pulling stale events from a PREVIOUS candidate into the causal
     * window and permanently quarantining lanes on foreign evidence.
     */
    private var activeAttemptStartSeq: Long = -1L

    /** M-8: coordinator-owned background executor — solve work never runs on the caller's (UI) thread. */
    private val solveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "conduit-solve").apply { isDaemon = true }
    }

    fun shutdown() {
        solveExecutor.shutdownNow()
    }

    private var lastHealBanner: String = ""
    private var lastBlockerReason: String = ""
    private var captureSourceMode: CaptureSource = CaptureSource.LIVE_SCREEN

    fun getCaptureSource(): CaptureSource = synchronized(lock) { captureSourceMode }

    fun setCaptureSource(source: CaptureSource): ConduitUiSnapshot {
        synchronized(lock) {
            captureSourceMode = source
            conduitRev++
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

        // R8-L16: the chamber used to be loaded here (outside the lock) and wholesale-
        // replaced into lastChamber below — it is now loaded INSIDE the lock at the
        // assignment site so a concurrently committed feedback quarantine can no longer
        // be silently dropped from memory.
        var glovebox = SinkGloveboxStore.load(context, fp)
        // H-1(c): URL refresh persists merge-aware (a concurrent coordinator instance's
        // pairing-key write for the same fingerprint survives).
        val urlMutator: (SinkGlovebox) -> SinkGlovebox = { box ->
            var next = box
            if (snap.avTransportControlUrl.isNotBlank() && next.avTransportControlUrl != snap.avTransportControlUrl) {
                next = next.copy(avTransportControlUrl = snap.avTransportControlUrl)
            }
            if (snap.connectionManagerControlUrl.isNotBlank() && next.connectionManagerControlUrl != snap.connectionManagerControlUrl) {
                next = next.copy(connectionManagerControlUrl = snap.connectionManagerControlUrl)
            }
            if (snap.avTransportEventSubUrl.isNotBlank() && next.avTransportEventSubUrl != snap.avTransportEventSubUrl) {
                next = next.copy(avTransportEventSubUrl = snap.avTransportEventSubUrl)
            }
            if (next != box) next.copy(updatedAtMs = System.currentTimeMillis()) else box
        }
        val updatedBox = urlMutator(glovebox)
        if (updatedBox != glovebox) {
            glovebox = updatedBox
            SinkGloveboxStore.applyAndSave(context, fp, urlMutator)
        }

        val vec = SinkVector(
            fingerprint = fp,
            displayLabel = label,
            targetHost = snap.targetHost,
            stackArchetype = snap.stackArchetype,
            wifiConnected = link.connected,
            hasInternet = link.hasInternet,
            internetClaimed = link.internetClaimed,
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

        SessionTimeline.state("CONDUIT_PROBE", vec.compactSummary())
        log(ProbeLevel.INFO, "CONDUIT_PROBE", vec.compactSummary())

        synchronized(lock) {
            if (targetGen != myGen) return uiSnapshotLocked()
            conduitRev++
            lastVector = vec
            // R8-L16: load the chamber UNDER the lock (the old code read it at function
            // entry, then wholesale-replaced lastChamber with that stale copy — a feedback
            // commit landing between the read and this assignment was transiently lost
            // from memory despite its merge-aware disk write). A disk-fresh read here
            // includes every quarantine committed before this point, so the wholesale
            // replace is now safe by construction; feedback commits bump conduitRev, not
            // targetGen, so nothing else can interleave invisibly.
            lastChamber = CastEliminationChamber.load(context, fp)
            // R9-3.3: the glovebox twin of R8-L16 — the entry-time copy read outside the
            // lock is fine for vec construction and the merge-aware URL refresh above, but
            // wholesale-replacing lastGlovebox with it dropped any concurrently committed
            // cooldown counters from memory. A disk-fresh read here includes the URL
            // refresh (applyAndSave already persisted it) and every transient committed
            // before this point, so the replace is safe by construction.
            lastGlovebox = SinkGloveboxStore.load(context, fp)
            val freshSealedRaw = CastAdapterStore.loadPrimary(context, fp)
            val freshSealed = if (hostReconciled && freshSealedRaw?.scorecard?.sightGatePassed == true) {
                freshSealedRaw.copy(scorecard = freshSealedRaw.scorecard.copy(sightGatePassed = false))
            } else {
                freshSealedRaw
            }
            lastSealed = freshSealed
            lastBlueprintMatched = false
            lastHasPrev = CastAdapterStore.hasPrevious(context, fp)
            lastCandidates = emptyList()
            selectedIndex = 0
            lastBlockedByDrm = vec.drmWallDetected
            solvedForCurrentTarget = false
            deckFromSealedFastPath = false
            activeDeck = emptyList()
            activeAttemptStartSeq = -1L
            triedIrHashes.clear()
            attemptLedger.clear()
            sessionHealPass = 0
            lastHealBanner = lastGlovebox?.lastHealSummary.orEmpty()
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
            conduitRev++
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
            activeAttemptStartSeq = -1L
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
        var chamber: CastEliminationChamberState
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
        // M-7(a): compile-time TTL lift — expired self_heal:* quarantines stop constraining the solver.
        chamber = applySelfHealTtl(chamber, vec.fingerprint, myGen)

        if (vec.proxyIntercepted) {
            val reason = "VPN/proxy intercept detected on ${vec.targetHost}. Disable or bypass local LAN in your VPN app, then Run Probe again."
            log(ProbeLevel.WARN, "CONDUIT_SOLVE", reason)
            SessionTimeline.state("CONDUIT_SOLVE", "fp=${vec.fingerprint} blocked=vpn_intercept")
            return synchronized(lock) {
                if (targetGen == myGen) {
                    conduitRev++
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
                conduitRev++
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
            conduitRev++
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
            // M-9/M-15: first-class attempt token — every causal slice keys off the real
            // launch boundary, never a fabricated "currentSeq() - 80" window.
            val startSeq = SessionTimeline.beginAttempt()
            conduitRev++
            activeAttemptStartSeq = startSeq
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
        var liftedFingerprint: String? = null
        val fastDirect = synchronized(lock) {
            if (activeDeck.isNotEmpty()) return@synchronized null
            val vec = lastVector ?: return@synchronized null
            val sealed = lastSealed?.takeIf { it.scorecard.sightGatePassed } ?: return@synchronized null
            // B-6: the SAME chamber reconciliation promoteSealed() enforces — a sealed Primary
            // whose lane was later quarantined/failed must not be 1-tap launched ahead of
            // healthy candidates. Fall through to solveTopCandidates(), whose promoteSealed()
            // suppresses the dead lane and decks the best healthy alternative instead.
            val chamberRaw = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            // M-7(a): an expired self_heal:* quarantine no longer suppresses the sealed fast path.
            val chamber = CastEliminationChamber.liftExpiredSelfHealQuarantines(chamberRaw, System.currentTimeMillis())
            if (chamber !== chamberRaw && lastChamber != null) {
                conduitRev++
                lastChamber = chamber
                liftedFingerprint = vec.fingerprint
                SessionTimeline.state("CONDUIT_CHAMBER", "fp=${vec.fingerprint} lifted ${chamberRaw.quarantined.size - chamber.quarantined.size} expired self_heal quarantine(s) (24h TTL)")
            }
            val sealedRecipeEliminated = sealed.chosenRecipeIds.any { (slot, id) ->
                slot != CastSlot.LINK && chamber.isQuarantined(slot, id)
            }
            if (sealedRecipeEliminated || chamber.isAdapterFailed(sealed.adapterKey)) {
                SessionTimeline.state("CONDUIT_SEALED", "Sealed fast path skipped: lane quarantined/failed in the Elimination Chamber")
                return@synchronized null
            }
            val cloned = CastAdapterStore.cloneBlueprintForSink(sealed, vec) ?: return@synchronized null
            if (chamber.isAdapterFailed(cloned.adapterKey)) {
                SessionTimeline.state("CONDUIT_SEALED", "Sealed fast path skipped: rebound lane (${cloned.adapterKey}) failed in the Elimination Chamber")
                return@synchronized null
            }
            val box = lastGlovebox ?: SinkGlovebox(vec.fingerprint)
            val ir = CastPipelineIrCompiler.compileIr(cloned, vec, box, captureSourceMode)
            val startSeq = SessionTimeline.beginAttempt()
            conduitRev++
            activeAttemptStartSeq = startSeq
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
        liftedFingerprint?.let { fp ->
            // Persist TTL lift outside coordinator.lock to avoid nesting lock -> storeLock -> FileLock.
            CastEliminationChamber.applyAndSave(context, fp) {
                CastEliminationChamber.liftExpiredSelfHealQuarantines(it, System.currentTimeMillis())
            }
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
     * M-8: async variant of [prepareSealedLaunch] for MAIN-thread callers. The sealed fast
     * path AND its solveTopCandidates(3) fallback (blueprint disk reads + up-to-4096-node DFS
     * + IR compile) run on the coordinator's background executor; [onReady] is invoked on
     * that executor with the prepared launch (or null) — UI callers post back to their
     * main thread inside the callback.
     */
    fun prepareSealedLaunchAsync(onReady: (PreparedLaunch?) -> Unit) {
        solveExecutor.execute {
            val launch = runCatching { prepareSealedLaunch() }.getOrElse {
                SessionTimeline.err("CONDUIT_EXEC", "Sealed launch preparation failed", it)
                null
            }
            onReady(launch)
        }
    }

    /**
     * Expands a 1-card sealed fast-path deck into up to [maxCount] distinct candidates while preserving
     * current entry statuses (e.g. CASTING / FAILED_*) and tried IR hashes.
     */
    fun ensureFullDeckSolved(maxCount: Int = 3): ConduitUiSnapshot {
        val myGen: Long
        val vec: SinkVector
        var chamber: CastEliminationChamberState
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
        // M-7(a): compile-time TTL lift.
        chamber = applySelfHealTtl(chamber, vec.fingerprint, myGen)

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
                conduitRev++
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
            val startSeq = SessionTimeline.beginAttempt()
            conduitRev++
            activeAttemptStartSeq = startSeq
            val deckIdx = activeDeck.indexOfFirst { it.adapter.adapterKey == cand.adapterKey }
            PreparedLaunch(deckIdx, cand, ir, box, startSeq)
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
        val myBaseRev: Long
        val resetCountAtFeedbackStart: Long
        val vec: SinkVector
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        val capSrc: CaptureSource
        synchronized(lock) {
            vec = lastVector ?: return FeedbackOutcome.NoActive
            if (vec.fingerprint != launch.ir.fingerprint) return FeedbackOutcome.NoActive
            myGen = targetGen
            myBaseRev = conduitRev
            // R8-M4: baseline for the chamber-Reset guard below — same discipline the heal
            // path has had since R3-M8.
            resetCountAtFeedbackStart = chamberResetCount
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
            capSrc = captureSourceMode
        }

        if (feedback == VisualFeedback.CRISP) {
            val seal = sealCandidate(myGen, myBaseRev, vec, launch.adapter, chamber, glovebox, source = "sight_gate")
            when (seal) {
                is SealAttempt.Ok -> Unit
                is SealAttempt.Stale -> return FeedbackOutcome.NoActive
                is SealAttempt.Failed -> return FeedbackOutcome.Blocked.SealFailed(
                    snapshot = snapshot(),
                    reason = "Seal failed: ${seal.detail} — the cast keeps running, but the 1-tap Primary was NOT saved.",
                    diagnosis = seal.detail
                )
            }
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
        val slice = SessionTimeline.attemptSlice(launch.startSeq, endSeq)
        if (slice.wrapped) {
            // M-15: ring wraparound is EXPLICIT — the healer must never audit a silently
            // truncated window and "heal" on missing evidence.
            SessionTimeline.err(
                "CONDUIT_AUDIT",
                "Attempt timeline wrapped: ${slice.lostEvents} opening event(s) after seq=${launch.startSeq} were evicted from the ring before feedback — the causal audit runs on the retained tail only"
            )
        }
        val analysis = LogCausalAnalyzer.analyze(slice.events, launch.ir, feedback, vec, headEvidenceWrapped = slice.wrapped)
        val record = AttemptRecord(
            adapter = launch.adapter,
            ir = launch.ir,
            startSeq = launch.startSeq,
            endSeq = endSeq,
            feedback = feedback,
            analysis = analysis,
            sliceWrapped = slice.wrapped,
            eventsLostToWrap = slice.lostEvents
        )

        val failureDetail = detail.ifBlank { analysis.summary }
        // Re-applicable form of this failure (H-1): merged onto the LATEST state when the
        // world moved on between the entry snapshot and the commit.
        val chamberMutator: (CastEliminationChamberState) -> CastEliminationChamberState = { st ->
            CastEliminationChamber.recordFailure(st, launch.adapter, vec, feedback, failureDetail, analysis.causalSlots).first
        }
        val (updatedChamber, quarantineEntry) = CastEliminationChamber.recordFailure(
            state = chamber,
            adapter = launch.adapter,
            vec = vec,
            feedback = feedback,
            detail = failureDetail,
            causalSlots = analysis.causalSlots
        )
        // B-14: the disk persist happens INSIDE the commit lock below. Saving here (before the
        // commit) raced last-writer-wins against concurrent feedback commits — in-memory state
        // stayed correct via the lost-update guard, but a crash in the window could resurrect
        // a stale persisted chamber on next launch.

        val auditMsg = buildString {
            append(analysis.summary)
            if (slice.wrapped) append(" | timeline wrapped: ${slice.lostEvents} opening events lost (evidence incomplete)")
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
        var healGlovebox = glovebox
        var deckSizeSnapshot: Int
        var healBaseRev: Long
        var resetCountAtHealStart: Long
        synchronized(lock) {
            if (targetGen != myGen) {
                // Target switched mid-attempt: the failure still happened on the OLD
                // fingerprint's chamber — merge it into THAT fingerprint's file (H-1c
                // read-merge-write; a stale full-file write could clobber a concurrently
                // committed quarantine on the other coordinator instance).
                CastEliminationChamber.applyAndSave(context, vec.fingerprint, chamberMutator)
                return FeedbackOutcome.NoActive
            }
            if (chamberResetCount != resetCountAtFeedbackStart) {
                // R8-M4: the user reset the chamber while this attempt's feedback was in
                // flight. The failure was measured on the pre-Reset attempt, so its
                // recordFailure quarantine (permanent — non-self-heal reasons are never
                // TTL-lifted) would resurrect exactly what the Reset erased from the file.
                // Mirror commitHealResult's R3-M8 discipline: DROP the chamber effect
                // (memory mutation AND the merge-aware persist); keep the deck/ledger
                // bookkeeping so the deck still advances. The heal path below then works
                // from the current committed state instead of the failure-derived one.
                SessionTimeline.state(
                    "CONDUIT_AUDIT",
                    "Feedback chamber effect dropped — chamber was reset during the attempt (reset wins, R8-M4)"
                )
                chamberCommitted = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            } else {
                // H-1: commit IN-MEMORY FIRST under the lock, bumping the mutation revision.
                // When the world moved on since myBaseRev, RE-APPLY this failure onto the
                // LATEST chamber instead of wholesale-replacing it — a pre-heal snapshot
                // committed post-heal must never erase the heal's quarantines.
                val commit = ConduitRevisionGate.commit(
                    latestRev = conduitRev,
                    baseRev = myBaseRev,
                    latest = lastChamber ?: updatedChamber,
                    derivedFromBase = updatedChamber,
                    mutator = chamberMutator
                )
                conduitRev = commit.revAfter
                chamberCommitted = commit.state
                chamberReMerged = commit.baseWasStale
                lastChamber = chamberCommitted
                // B-14 + H-1(c): persist inside the commit lock (memory-before-disk, disk writes
                // serialize in commit order) and merge-aware across coordinator instances.
                CastEliminationChamber.applyAndSave(context, vec.fingerprint, chamberMutator)
            }
            triedIrHashes += launch.ir.irHash
            attemptLedger += record
            activeDeck = activeDeck.map { e ->
                if (e.adapter.adapterKey == launch.adapter.adapterKey || e.ir.irHash == launch.ir.irHash) {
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
            healGlovebox = lastGlovebox ?: glovebox
            deckSizeSnapshot = activeDeck.size
            healBaseRev = conduitRev
            resetCountAtHealStart = chamberResetCount
        }
        if (chamberReMerged) {
            SessionTimeline.state("CONDUIT_AUDIT", "Chamber re-merged onto a newer committed state (lost-update guard)")
        }

        if (shouldExpandFastPath) {
            ensureFullDeckSolved(3)
            nextCandidate = synchronized(lock) {
                if (targetGen != myGen) return FeedbackOutcome.NoActive
                healGlovebox = lastGlovebox ?: healGlovebox
                deckSizeSnapshot = activeDeck.size
                healBaseRev = conduitRev
                resetCountAtHealStart = chamberResetCount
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
            "All $deckSizeSnapshot candidate(s) failed — auditing Master Log (${currentLedgerSnapshot.size} attempt slices) for self-heal pass $nextHealPass/${MasterLogSelfHealer.MAX_HEAL_PASSES}..."
        )
        SessionTimeline.state("SELF_HEAL", "Starting pass=$nextHealPass attempts=${currentLedgerSnapshot.size}")

        val healResult = MasterLogSelfHealer.heal(
            vec = vec,
            chamber = chamberCommitted,
            glovebox = healGlovebox,
            attempts = currentLedgerSnapshot,
            healPass = nextHealPass,
            triedIrHashes = triedHashesSnapshot,
            captureSource = capSrc
        )

        // H-1: the heal ran outside the lock on pre-heal snapshots. Capture its effects as
        // re-applicable deltas so the commit MERGES them onto the LATEST chamber/glovebox
        // instead of swapping in the stale-derived whole state.
        val chamberDelta = ConduitRevisionGate.chamberDelta(chamberCommitted, healResult.updatedChamber)
        val gloveboxDelta = ConduitRevisionGate.gloveboxDelta(healGlovebox, healResult.updatedGlovebox)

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
            val healCommit = commitHealResult(myGen, healBaseRev, vec, healResult, chamberDelta, gloveboxDelta, resetCountAtHealStart) {
                sessionHealPass = healResult.healPass
                lastCandidates = healResult.healedCandidates
                selectedIndex = 0
                activeDeck = healedDeck
                lastHealBanner = healResult.summary
                lastBlockerReason = ""
            }
            if (healCommit == HealCommitStatus.RE_MERGED) {
                SessionTimeline.state("SELF_HEAL", "Heal re-merged onto a newer committed state (lost-update guard)")
            }
            if (healCommit != HealCommitStatus.RESET_DROPPED) {
                // RESET_DROPPED never applied these mutations — logging PATCH lines for
                // quarantine adds that were discarded with the pre-reset state would
                // claim file effects that do not exist (R4-5).
                for (m in healResult.mutations) {
                    SessionTimeline.state("SELF_HEAL", "PATCH: $m")
                    log(ProbeLevel.OK, "SELF_HEAL", "PATCH: $m")
                }
            }
            if (healCommit == HealCommitStatus.ADOPTED || healCommit == HealCommitStatus.RE_MERGED) {
                log(ProbeLevel.OK, "SELF_HEAL", healResult.summary)
                return FeedbackOutcome.SelfHealed(
                    snapshot = snapshot(),
                    healResult = healResult,
                    nextIndex = 0,
                    nextEntry = healedDeck.first(),
                    diagnosis = analysis.summary
                )
            }
            // R4-5: the healed deck was NOT adopted — the chamber was reset mid-heal
            // (deltas dropped) or the target switched mid-heal (deltas persisted to the
            // old target's files only). The old code logged "re-merged onto a newer
            // committed state" (false — nothing was merged) and still returned
            // SelfHealed, so MainActivity toasted "Self-healed! Trying repaired
            // adapter #1…" and dispatched Deck(0) — which reads activeDeck[0], the
            // post-reset fresh candidate or the switched-to target's entry, never the
            // promised repaired adapter. Emit an honest Blocked instead; the
            // `is FeedbackOutcome.Blocked` branch already renders it with its fix path.
            val supersededReason = when (healCommit) {
                HealCommitStatus.TARGET_SWITCHED ->
                    "You switched displays while the repair ran — the repair was saved to the previous display's profile, and this display was left untouched. Re-run Solve here to repair it."
                HealCommitStatus.RESET_DROPPED ->
                    "The conduit was reset while the repair ran — the repair was discarded together with the pre-reset state. Re-run Solve to repair on the clean state."
                // ADOPTED / RE_MERGED returned SelfHealed above — K2's flow typing
                // keeps this when exhaustive without an else.
            }
            SessionTimeline.state("SELF_HEAL", "HEAL_SUPERSEDED status=${healCommit.name} reason=$supersededReason")
            log(ProbeLevel.WARN, "SELF_HEAL", supersededReason)
            return FeedbackOutcome.Blocked.Generic(
                snapshot = snapshot(),
                reason = supersededReason,
                diagnosis = analysis.summary
            )
        } else {
            val reason = healResult.blockerReason.ifBlank { healResult.summary }
            val commitStatus = commitHealResult(myGen, healBaseRev, vec, healResult, chamberDelta, gloveboxDelta, resetCountAtHealStart) {
                sessionHealPass = healResult.healPass
                lastHealBanner = healResult.summary
                lastBlockerReason = reason
                lastBlockedByDrm = healResult.status == HealStatus.HARD_BLOCKED && vec.drmWallDetected
            }
            val finalReason = when (commitStatus) {
                HealCommitStatus.RESET_DROPPED -> "Reset cleared the previous self-heal state — re-run probe to continue."
                HealCommitStatus.TARGET_SWITCHED -> "Target switched during self-heal — ignoring stale result."
                HealCommitStatus.ADOPTED,
                HealCommitStatus.RE_MERGED -> reason
            }
            SessionTimeline.state("SELF_HEAL", "STOP status=${healResult.status.name} commit=$commitStatus reason=$finalReason")
            log(ProbeLevel.FAIL, "SELF_HEAL", finalReason)
            return FeedbackOutcome.Blocked.Generic(
                snapshot = snapshot(),
                reason = finalReason,
                diagnosis = analysis.summary
            )
        }
    }

    /**
     * R4-5: how a heal commit landed. The old Boolean collapsed three very different
     * endings onto two values and let the reset-guard's DROP masquerade as a re-merge —
     * the caller then logged "re-merged onto a newer committed state" and emitted
     * SelfHealed with a deck that was never adopted.
     */
    private enum class HealCommitStatus {
        /** Committed cleanly; [applyDeck] ran. */
        ADOPTED,
        /** Committed after re-merging onto a newer committed revision; [applyDeck] ran. */
        RE_MERGED,
        /** Target switched mid-heal: deltas persisted to the OLD fingerprint's files only; deck NOT adopted. */
        TARGET_SWITCHED,
        /** R3-M8 reset-guard: pre-reset deltas dropped wholesale; deck NOT adopted. */
        RESET_DROPPED
    }

    /**
     * H-1 heal commit: merges the heal's pre-computed deltas onto the LATEST committed
     * chamber + glovebox (re-apply, never wholesale replacement), bumps the revision,
     * commits memory FIRST, then persists merge-aware — all under [lock]. [applyDeck] runs
     * inside the commit ONLY on the adopted paths ([HealCommitStatus.ADOPTED] /
     * [HealCommitStatus.RE_MERGED]); TARGET_SWITCHED and RESET_DROPPED never touch the
     * session deck (R4-5: the caller must not emit SelfHealed for those).
     */
    private fun commitHealResult(
        myGen: Long,
        healBaseRev: Long,
        vec: SinkVector,
        healResult: HealResult,
        chamberDelta: ConduitRevisionGate.ChamberDelta,
        gloveboxDelta: ConduitRevisionGate.GloveboxDelta,
        resetCountAtStart: Long,
        applyDeck: () -> Unit
    ): HealCommitStatus {
        val chamberMutator = { st: CastEliminationChamberState -> ConduitRevisionGate.applyChamberDelta(st, chamberDelta) }
        val boxMutator = { st: SinkGlovebox -> ConduitRevisionGate.applyGloveboxDelta(st, gloveboxDelta) }
        synchronized(lock) {
            if (chamberResetCount != resetCountAtStart) {
                // R3-M8: the user reset the chamber while this heal was running. The heal's
                // deltas were derived from the pre-Reset state the user explicitly discarded
                // — re-applying them (quarantine adds, self-heal glovebox overrides) would
                // silently resurrect what the Reset erased. Drop them and report the base
                // as stale so the caller knows the heal did not land as-is.
                SessionTimeline.state(
                    "SELF_HEAL",
                    "Chamber was reset while the heal ran — dropping its pre-reset deltas (re-solve picks up the clean state)"
                )
                log(ProbeLevel.WARN, "SELF_HEAL", "Heal discarded: chamber reset landed mid-heal")
                return HealCommitStatus.RESET_DROPPED
            }
            if (targetGen != myGen) {
                // Target switched mid-heal: the heal's effects still belong to the OLD
                // fingerprint's files — merge them there without touching the new target.
                SessionTimeline.state(
                    "SELF_HEAL",
                    "Target switched while the heal ran — heal deltas persisted to the previous target's files; current target untouched"
                )
                CastEliminationChamber.applyAndSave(context, vec.fingerprint, chamberMutator)
                SinkGloveboxStore.applyAndSave(context, vec.fingerprint, boxMutator)
                return HealCommitStatus.TARGET_SWITCHED
            }
            val commit = ConduitRevisionGate.commit(
                latestRev = conduitRev,
                baseRev = healBaseRev,
                latest = (lastChamber ?: healResult.updatedChamber) to (lastGlovebox ?: healResult.updatedGlovebox),
                derivedFromBase = healResult.updatedChamber to healResult.updatedGlovebox,
                mutator = { (ch, box) -> chamberMutator(ch) to boxMutator(box) }
            )
            conduitRev = commit.revAfter
            lastChamber = commit.state.first
            lastGlovebox = commit.state.second
            applyDeck()
            // memory-before-disk; merge-aware persist under the lock (B-14 commit order).
            CastEliminationChamber.applyAndSave(context, vec.fingerprint, chamberMutator)
            SinkGloveboxStore.applyAndSave(context, vec.fingerprint, boxMutator)
            return if (commit.baseWasStale) HealCommitStatus.RE_MERGED else HealCommitStatus.ADOPTED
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
            // M-9/M-15: slice from the STORED token of the ACTIVE attempt. The old
            // `currentSeq() - 80` fabrication pulled stale events from a previous candidate
            // into this attempt's causal window (false TAIL_RANGE_SEEK_STORM quarantines).
            // No launch has started yet -> the honest window starts NOW (empty slice), never
            // someone else's history.
            val attemptStart = if (activeAttemptStartSeq >= 0L) activeAttemptStartSeq else SessionTimeline.beginAttempt()
            PreparedLaunch(deckIdx, cand, ir, box, attemptStart)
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
        val myBaseRev: Long
        val vec: SinkVector
        val cand: CompiledCastAdapter
        val chamber: CastEliminationChamberState
        val glovebox: SinkGlovebox
        synchronized(lock) {
            vec = lastVector ?: return null
            cand = lastCandidates.getOrNull(selectedIndex) ?: activeDeck.firstOrNull()?.adapter ?: return null
            myGen = targetGen
            myBaseRev = conduitRev
            chamber = lastChamber ?: CastEliminationChamber.load(context, vec.fingerprint)
            glovebox = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
        }
        return when (val seal = sealCandidate(myGen, myBaseRev, vec, cand, chamber, glovebox, source = "manual")) {
            is SealAttempt.Ok -> seal.snapshot
            is SealAttempt.Failed -> {
                log(ProbeLevel.FAIL, "CONDUIT_SEAL", "Manual seal failed: ${seal.detail}")
                null
            }
            SealAttempt.Stale -> null
        }
    }

    fun saveTizenAuthToken(fingerprint: String, token: String) {
        val clean = token.trim()
        if (fingerprint.isBlank() || clean.isBlank()) return
        val mutator: (SinkGlovebox) -> SinkGlovebox = { st ->
            if (st.tizenAuthToken == clean) st
            else st.copy(tizenAuthToken = clean, updatedAtMs = System.currentTimeMillis())
        }
        if (commitGloveboxMutation(fingerprint, mutator)) {
            SessionTimeline.state("TIZEN_TOKEN", "Persisted Tizen remote token for fp=$fingerprint")
            log(ProbeLevel.OK, "TIZEN_TOKEN", "Saved TV remote pairing token (future Browser Mirror launches silently)")
        }
    }

    fun saveWebOsClientKey(fingerprint: String, clientKey: String) {
        val clean = clientKey.trim()
        if (fingerprint.isBlank() || clean.isBlank()) return
        val mutator: (SinkGlovebox) -> SinkGlovebox = { st ->
            if (st.webOsClientKey == clean) st
            else st.copy(webOsClientKey = clean, updatedAtMs = System.currentTimeMillis())
        }
        if (commitGloveboxMutation(fingerprint, mutator)) {
            SessionTimeline.state("WEBOS_KEY", "Persisted LG webOS client-key for fp=$fingerprint")
            log(ProbeLevel.OK, "WEBOS_KEY", "Saved LG webOS pairing key (future launches skip the TV prompt)")
        }
    }

    /**
     * H-1 lost-update-safe glovebox field mutation: the whole read-modify-write commits under
     * [lock] (no stale snapshot window at all — the pre-fix code snapshotted outside, saved
     * to disk, then committed memory guarded only by targetGen), and the persist goes through
     * merge-aware [SinkGloveboxStore.applyAndSave] so the OTHER coordinator instance's
     * concurrent field writes for the same fingerprint survive. Returns true when the value
     * actually changed (no-op values never touch disk or logs).
     */
    private fun commitGloveboxMutation(fingerprint: String, mutator: (SinkGlovebox) -> SinkGlovebox): Boolean = synchronized(lock) {
        val active = lastVector?.fingerprint == fingerprint
        var changed = false
        if (active) {
            val latest = lastGlovebox ?: SinkGloveboxStore.load(context, fingerprint)
            val next = mutator(latest)
            if (next != latest) {
                conduitRev++
                lastGlovebox = next
                changed = true
            }
        } else {
            // Different (or no) active target: still merge the field into THIS fingerprint's file.
            val diskLatest = SinkGloveboxStore.load(context, fingerprint)
            changed = mutator(diskLatest) != diskLatest
        }
        if (changed) {
            SinkGloveboxStore.applyAndSave(context, fingerprint, mutator)
        }
        changed
    }

    fun saveCustomCastAppId(appId: String): ConduitUiSnapshot {
        val clean = appId.trim()
        val myGen: Long
        val myBaseRev: Long
        val vec: SinkVector
        val existing: SinkGlovebox
        synchronized(lock) {
            vec = lastVector ?: return snapshot()
            myGen = targetGen
            myBaseRev = conduitRev
            existing = lastGlovebox ?: SinkGloveboxStore.load(context, vec.fingerprint)
        }
        val mutator = { st: SinkGlovebox -> st.copy(castCustomAppId = clean, updatedAtMs = System.currentTimeMillis()) }
        var committed = false
        val shouldResolve: Boolean
        synchronized(lock) {
            // Generation guard (not just fingerprint): if this sink was re-probed while the
            // settings pane was open, do NOT overwrite the fresh probe vector with our stale
            // snapshot — only patch the single field we own. H-1: the glovebox commit is
            // rev-checked and re-applied onto the latest state when the world moved on.
            if (targetGen == myGen && lastVector?.fingerprint == vec.fingerprint) {
                val commit = ConduitRevisionGate.commit(
                    latestRev = conduitRev,
                    baseRev = myBaseRev,
                    latest = lastGlovebox ?: existing,
                    derivedFromBase = mutator(existing),
                    mutator = mutator
                )
                conduitRev = commit.revAfter
                lastGlovebox = commit.state
                lastVector = lastVector?.copy(customCastAppId = clean) ?: vec.copy(customCastAppId = clean)
                SinkGloveboxStore.applyAndSave(context, vec.fingerprint, mutator)
                committed = true
                shouldResolve = solvedForCurrentTarget
            } else {
                shouldResolve = false
            }
        }
        if (committed) {
            val msg = if (clean.isNotBlank()) "Custom Cast Web Receiver App ID set to $clean" else "Reset Cast Web Receiver App ID to default (DashCast)"
            SessionTimeline.state("CAST_APP_ID", msg)
            log(ProbeLevel.OK, "CAST_APP_ID", msg)
        } else {
            val msg = "Custom Cast Web Receiver App ID change ignored — target switched or re-probed"
            SessionTimeline.state("CAST_APP_ID", msg)
            log(ProbeLevel.WARN, "CAST_APP_ID", msg)
        }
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
            val cloned = CastAdapterStore.cloneBlueprintForSink(sealed, vec) ?: CastCubeCompiler.compile(
                CompileRequest(
                    vector = vec,
                    chamber = chamber,
                    glovebox = glovebox,
                    pinnedByUser = sealed.chosenRecipeIds,
                    captureSource = capSrc,
                    maxCandidates = 1
                )
            ).candidates.firstOrNull() ?: return compiledCandidates
            if (chamber.isAdapterFailed(cloned.adapterKey)) {
                SessionTimeline.state("CONDUIT_SEALED", "Sealed Primary skipped: rebound lane (${cloned.adapterKey}) failed in the Elimination Chamber")
                return compiledCandidates
            }
            cloned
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

    /** Outcome of a seal attempt (Low-17: persistence failure is a DISTINCT outcome, never a silent NoActive). */
    private sealed interface SealAttempt {
        data class Ok(val snapshot: ConduitUiSnapshot) : SealAttempt
        data class Failed(val detail: String) : SealAttempt
        data object Stale : SealAttempt
    }

    private fun sealCandidate(
        myGen: Long,
        myBaseRev: Long,
        vec: SinkVector,
        cand: CompiledCastAdapter,
        chamber: CastEliminationChamberState,
        glovebox: SinkGlovebox,
        source: String
    ): SealAttempt {
        val resolved = cand.toResolved(vec, source = source, sightGatePassed = true)
        // Re-applicable mutations (H-1): the verified-recipes mark + glovebox touch.
        val chamberMutator = { st: CastEliminationChamberState -> CastEliminationChamber.recordVerified(st, cand) }
        val boxMutator = { st: SinkGlovebox -> st.copy(updatedAtMs = System.currentTimeMillis()) }
        var rotated = false
        var reMerged = false
        val saved: Boolean
        synchronized(lock) {
            if (targetGen != myGen) return SealAttempt.Stale
            // R3-Low11: remember the pre-seal in-memory sealed Primary. On a persist
            // failure the revert must restore THIS value — reverting to null made the
            // session snapshot claim "no sealed primary" while disk still holds the
            // previous one (the flip-flop resurfaced on the next probe load).
            val preSeal = lastSealed
            // H-1: commit IN-MEMORY FIRST (rev-checked; re-applied onto the latest state when
            // the world moved on since the entry snapshot), THEN persist. The pre-fix order
            // (disk first, memory guarded only by targetGen) let a pre-seal snapshot erase a
            // concurrently committed heal's quarantines.
            val commit = ConduitRevisionGate.commit(
                latestRev = conduitRev,
                baseRev = myBaseRev,
                latest = (lastChamber ?: chamber) to (lastGlovebox ?: glovebox),
                derivedFromBase = chamberMutator(chamber) to boxMutator(glovebox),
                mutator = { (ch, box) -> chamberMutator(ch) to boxMutator(box) }
            )
            reMerged = commit.baseWasStale
            conduitRev = commit.revAfter
            lastChamber = commit.state.first
            lastGlovebox = commit.state.second
            lastSealed = resolved
            // Persist inside the commit lock (B-14 commit-order serialization); the store's
            // sidecar FileLocks make each write cross-instance merge-aware (H-1c).
            val (primarySaved, prevRotated) = CastAdapterStore.saveAsPrimary(context, resolved)
            saved = primarySaved
            rotated = prevRotated
            // The verified-recipes mark and glovebox touch are true empirical facts
            // independent of the Primary persist — merge them into the on-disk files either way.
            CastEliminationChamber.applyAndSave(context, vec.fingerprint, chamberMutator)
            SinkGloveboxStore.applyAndSave(context, vec.fingerprint, boxMutator)
            if (saved) {
                lastHasPrev = CastAdapterStore.hasPrevious(context, vec.fingerprint)
            } else {
                // Honest failure (Low-17): the Primary (plus .prev rollback + Blueprint) never
                // persisted — revert the in-memory seal to the PRE-SEAL value so the session
                // view matches disk truth (R3-Low11: disk still holds the previous primary).
                conduitRev++
                lastSealed = preSeal
            }
        }
        if (!saved) {
            log(ProbeLevel.FAIL, "CONDUIT_SEAL", "Seal persistence FAILED for ${vec.fingerprint} — Primary NOT sealed (cast keeps running)")
            return SealAttempt.Failed(detail = "could not persist the sealed Primary to disk")
        }
        if (reMerged) {
            SessionTimeline.state("CONDUIT_SEAL", "Seal re-merged onto a newer committed chamber (lost-update guard)")
        }
        val msg = "fp=${vec.fingerprint} primary=${cand.displayTitle()} (${resolved.scorecard.actualTotal}/${resolved.scorecard.potentialTotal} slots) tier=${resolved.deliveryTier.name} bp=${resolved.stackBlueprintKey} source=$source prevRotated=$rotated"
        SessionTimeline.state("CONDUIT_SEAL", msg)
        log(ProbeLevel.OK, "CONDUIT_SEAL", msg)
        return SealAttempt.Ok(snapshot())
    }

    fun recordTransientCooldown(reason: String, detail: String, targetFingerprint: String? = null) {
        val chamberMutator: (CastEliminationChamberState) -> CastEliminationChamberState = { st ->
            CastEliminationChamber.recordTransient(st, reason, detail)
        }
        val boxMutator: (SinkGlovebox) -> SinkGlovebox = { st ->
            val now = System.currentTimeMillis()
            st.copy(lastCooldownAtMs = now, cooldownCount = st.cooldownCount + 1, updatedAtMs = now)
        }
        var fp = ""
        // R8-M4: baseline for the chamber-Reset guard — read before the lock so the guard
        // catches a Reset that lands between the transient event and this commit (the
        // entry read is a @Volatile load; a stale read merely leaves the tiny pre-R8
        // window open for that one commit, it never drops a legitimate post-Reset one).
        val resetCountAtTransientStart = chamberResetCount
        // H-1: the whole read-modify-write commits under the lock (the pre-fix code snapshotted
        // at entry, saved to disk OUTSIDE the lock, then committed memory guarded only by
        // targetGen — a pre-heal snapshot committed post-heal erased the heal's quarantines
        // from memory AND disk). Memory commits FIRST, then the merge-aware persist.
        var droppedForReset = false
        synchronized(lock) {
            val activeFp = lastVector?.fingerprint
            val targetFp = targetFingerprint?.takeIf { it.isNotBlank() } ?: activeFp ?: return
            fp = targetFp
            val resetDuringTransient = chamberResetCount != resetCountAtTransientStart && targetFp == activeFp
            droppedForReset = resetDuringTransient
            if (resetDuringTransient) {
                // R8-M4: a Reset for THIS fingerprint landed while the transient was in
                // flight — its cooldown counters would resurrect onto the freshly cleared
                // files. Drop it (trivial data; the reset wins), same as the feedback path.
            } else {
                if (activeFp == targetFp) {
                    val latestChamber = lastChamber ?: CastEliminationChamber.load(context, targetFp)
                    val latestBox = lastGlovebox ?: SinkGloveboxStore.load(context, targetFp)
                    conduitRev++
                    lastChamber = chamberMutator(latestChamber)
                    lastGlovebox = boxMutator(latestBox)
                }
                // Merge-aware persist — covers the inactive-target case too: the transient still
                // happened on THIS fingerprint's files.
                CastEliminationChamber.applyAndSave(context, targetFp, chamberMutator)
                SinkGloveboxStore.applyAndSave(context, targetFp, boxMutator)
            }
        }
        SessionTimeline.state(
            "CONDUIT_TRANSIENT",
            "fp=$fp reason=$reason detail=$detail" + if (droppedForReset) " (cooldown dropped — chamber reset won, R8-M4)" else ""
        )
    }

    /**
     * R4-9: honest rollback outcome. The old null return collapsed every refusal into
     * one UI toast ("No .prev rollback saved") that was false for the second-tap
     * refusal — the .prev file exists and holds the adapter the user just rejected —
     * and for a failed primary write. [ConduitRollbackResult.Refused.reason] is
     * user-facing plain English.
     */
    fun rollbackPrevious(): ConduitRollbackResult {
        val (myGen, fp) = synchronized(lock) {
            val vec = lastVector ?: return ConduitRollbackResult.Refused("no active display — solve a connection first")
            targetGen to vec.fingerprint
        }
        val attempt = CastAdapterStore.rollbackToPreviousDetailed(context, fp)
        val restored = attempt.restored ?: return ConduitRollbackResult.Refused(attempt.refusalReason)
        val msg = "fp=$fp restoredFromPrev=true key=${restored.adapterKey}"
        SessionTimeline.state("CONDUIT_ROLLBACK", msg)
        log(ProbeLevel.OK, "CONDUIT_ROLLBACK", msg)
        synchronized(lock) {
            if (targetGen != myGen) {
                return ConduitRollbackResult.Refused("Target changed while rolling back previous adapter")
            }
            conduitRev++
            lastSealed = restored
            lastHasPrev = CastAdapterStore.hasPrevious(context, fp)
        }
        return ConduitRollbackResult.Restored(solveTopCandidates(3))
    }

    fun resetChamber(): ConduitUiSnapshot? {
        val myGen: Long
        val fp: String
        val vec: SinkVector
        synchronized(lock) {
            val v = lastVector ?: return null
            myGen = targetGen
            fp = v.fingerprint
            vec = v
            // R5-17: bump the reset counter in the FIRST lock section, BEFORE the file
            // clears — a heal committing in the gap between the clears and the second
            // section used to see the old count, ADOPT, and persist pre-reset deltas
            // onto the freshly cleared files (transient memory/disk divergence).
            chamberResetCount++
        }
        val cleanChamber = CastEliminationChamber.clear(context, fp)
        // Intentional FULL-STATE reset (preserving any concurrently saved pairing keys):
        // applyAndSave serializes under the sidecar file lock and reads the latest disk state.
        val cleanBox = SinkGloveboxStore.applyAndSave(context, fp) { latest ->
            SinkGlovebox(
                fingerprint = fp,
                avTransportControlUrl = vec.avTransportControlUrl,
                connectionManagerControlUrl = vec.connectionManagerControlUrl,
                avTransportEventSubUrl = vec.avTransportEventSubUrl,
                tizenAuthToken = latest.tizenAuthToken,
                webOsClientKey = latest.webOsClientKey,
                castCustomAppId = latest.castCustomAppId,
                updatedAtMs = System.currentTimeMillis()
            )
        }
        SessionTimeline.state("CONDUIT_CHAMBER", "fp=$fp reset=true gloveboxReset=true pairingPreserved=true")
        log(ProbeLevel.INFO, "CONDUIT_CHAMBER", "Cleared chamber quarantines & self-heal overrides for $fp (kept TV pairing keys)")
        synchronized(lock) {
            if (targetGen != myGen) return uiSnapshotLocked()
            conduitRev++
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

    /**
     * M-7(a): compile-time TTL lift for a long-lived in-memory chamber. When anything lifted,
     * the cleaned state is re-derived from the LATEST committed chamber under [lock],
     * committed (rev bump), and persisted so the recovery sticks.
     */
    private fun applySelfHealTtl(
        chamber: CastEliminationChamberState,
        fingerprint: String,
        myGen: Long
    ): CastEliminationChamberState {
        val now = System.currentTimeMillis()
        val cleaned = CastEliminationChamber.liftExpiredSelfHealQuarantines(chamber, now)
        if (cleaned === chamber) return chamber
        synchronized(lock) {
            if (targetGen != myGen) return cleaned
            val latest = lastChamber
            if (latest != null) {
                val cleanedLatest = CastEliminationChamber.liftExpiredSelfHealQuarantines(latest, now)
                if (cleanedLatest !== latest) {
                    conduitRev++
                    lastChamber = cleanedLatest
                    // R3-M5: merge-aware persist (see the prepareSealedLaunch TTL site).
                    CastEliminationChamber.applyAndSave(context, fingerprint) {
                        CastEliminationChamber.liftExpiredSelfHealQuarantines(it, now)
                    }
                    val lifted = latest.quarantined.size - cleanedLatest.quarantined.size
                    SessionTimeline.state("CONDUIT_CHAMBER", "fp=$fingerprint lifted $lifted expired self_heal quarantine(s) (24h TTL)")
                    log(ProbeLevel.OK, "CONDUIT_CHAMBER", "Lifted $lifted expired self-heal quarantine(s) for $fingerprint (24h TTL elapsed)")
                }
            }
        }
        return cleaned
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
        // M-7(c): the degraded signal counts ACTIVE (non-expired) quarantines for this sink.
        val activeQuarantines = lastChamber?.let {
            CastEliminationChamber.liftExpiredSelfHealQuarantines(it, System.currentTimeMillis()).quarantined
        } ?: emptyMap()
        val degradedDetail = activeQuarantines.values.take(3).joinToString("; ") { entry ->
            "${entry.slot.shortTag}:${entry.recipeId} (${entry.reason})"
        }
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
            quarantinedCount = activeQuarantines.size,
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
            deck = activeDeck,
            degraded = activeQuarantines.isNotEmpty(),
            degradedDetail = degradedDetail
        )
    }

    private fun log(level: ProbeLevel, tag: String, msg: String) {
        onLog(ProbeLogEntry(System.currentTimeMillis(), level, tag, msg))
    }
}
