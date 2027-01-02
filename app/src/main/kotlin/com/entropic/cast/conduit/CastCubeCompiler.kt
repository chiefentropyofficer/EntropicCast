package com.entropic.cast.conduit

import com.entropic.cast.stream.CastV2Protocol

data class ConflictCheckResult(
    val valid: Boolean,
    val errors: List<String>
)

/**
 * Live per-slot telemetry emitted during ConduitCube compilation (mirroring
 * EntropicLinux's `SlotBuildUpdate`), streamed to the Master Log console.
 */
data class CastSlotBuildUpdate(
    val slot: CastSlot,
    val state: String, // "PASS" | "ELIMINATED" | "BLOCKED"
    val recipeId: String,
    val detail: String
)

data class CompileRequest(
    val vector: SinkVector,
    val chamber: CastEliminationChamberState = CastEliminationChamberState.empty(vector.fingerprint),
    val glovebox: SinkGlovebox? = null,
    val pinnedByUser: Map<CastSlot, String> = emptyMap(),
    val extraBannedIds: Set<String> = emptySet(),
    val excludedIrHashes: Set<String> = emptySet(),
    val ignoreFailedAdaptersIfIrNovel: Boolean = false,
    val captureSource: CaptureSource = CaptureSource.LIVE_SCREEN,
    val maxCandidates: Int = 64,
    val onSlotUpdate: ((CastSlotBuildUpdate) -> Unit)? = null
)

data class CompileResult(
    val candidates: List<CompiledCastAdapter>,
    val rejectedReasons: List<String>,
    val blockedByDrmWall: Boolean,
    val elapsedMs: Long
)

/**
 * Deterministic 8-slot algebraic DFS backtracking compiler (modeled directly after
 * EntropicLinux's GPU `ConduitCubeCompiler`).
 *
 * Key properties:
 *  - Threads orthogonal constructors across Slots 0..7 (`LINK -> AUTH -> CTRL -> SURF -> ENC -> CONT -> TX -> LIFE`).
 *  - Runs silent build-time micro-kernels (`W0..W3`) during solve so invalid constructors are
 *    eliminated immediately and locally without disturbing the TV screen.
 *  - Ranks adapters strictly by honest physical DeliveryTier + hardware decode + orderHint +
 *    AutomationTier (zero fabricated numeric scores).
 */
object CastCubeCompiler {
    private const val MAX_VISITED_NODES = 4096

    fun validateSelection(
        vec: SinkVector,
        selected: Map<CastSlot, CastRecipe>
    ): ConflictCheckResult {
        val errors = ArrayList<String>()
        val activeCaps = LinkedHashSet<CastCapToken>()
        val chosen = ArrayList<CastRecipe>()

        for (slot in CastSlot.ordered) {
            val r = selected[slot]
            if (r == null) {
                errors += "Missing recipe for ${slot.label}"
                continue
            }
            if (r.slot != slot) {
                errors += "Recipe ${r.id} belongs to ${r.slot.shortTag}, not ${slot.shortTag}"
            }
            if (r.id == "TRUST_REFUSE_DRM_WALL") {
                errors += "Blocked by DRM/auth wall"
            }
            for (prev in chosen) {
                if (r.id in prev.conflictsWith || prev.id in r.conflictsWith) {
                    errors += "Conflict: ${prev.title} <-> ${r.title}"
                }
            }
            if (!r.requires(vec, activeCaps)) {
                errors += "Unmet precondition for ${r.id} on ${slot.shortTag}"
            }
            val kernelErr = runSilentBuildKernel(r, vec)
            if (kernelErr != null) {
                errors += "Kernel ${r.probeKernel.name} rejected ${r.id}: $kernelErr"
            }
            chosen += r
            activeCaps += r.provides
        }
        return ConflictCheckResult(errors.isEmpty(), errors)
    }

    /**
     * Picks up to [maxCount] strongest genuinely distinct candidates:
     *  1. First takes the #1 ranked adapter from each distinct compositional
     *     [CompiledCastAdapter.diversityGroupKey] (`CTRL:CONT`).
     *  2. Fills any remaining slots with the strongest alternate profiles not yet chosen.
     */
    fun pickTopDistinct(candidates: List<CompiledCastAdapter>, maxCount: Int = 3): List<CompiledCastAdapter> {
        if (candidates.size <= maxCount) return candidates
        val picked = ArrayList<CompiledCastAdapter>(maxCount)
        val seenGroups = HashSet<String>()
        val seenKeys = HashSet<String>()
        for (c in candidates) {
            if (picked.size >= maxCount) break
            if (seenGroups.add(c.diversityGroupKey()) && seenKeys.add(c.adapterKey)) {
                picked += c
            }
        }
        for (c in candidates) {
            if (picked.size >= maxCount) break
            if (seenKeys.add(c.adapterKey)) {
                picked += c
            }
        }
        return picked
    }

    fun compile(req: CompileRequest): CompileResult {
        val t0 = System.nanoTime()
        val vec = req.vector
        val chamber = req.chamber
        val box = req.glovebox ?: SinkGlovebox(vec.fingerprint)
        val rejected = ArrayList<String>()
        val results = ArrayList<CompiledCastAdapter>()
        val chosen = arrayOfNulls<CastRecipe>(CastSlot.ordered.size)
        val reportedSlots = HashSet<String>()
        var visited = 0
        var drmBlocked = vec.drmWallDetected

        fun emitOnce(slot: CastSlot, state: String, recipeId: String, detail: String) {
            val cb = req.onSlotUpdate ?: return
            if (reportedSlots.add("${slot.index}:$state:$recipeId")) {
                cb(CastSlotBuildUpdate(slot, state, recipeId, detail))
            }
        }

        var nodeCapRecorded = false
        fun dfs(depth: Int, activeCaps: Set<CastCapToken>) {
            if (visited >= MAX_VISITED_NODES) {
                // Surface the truncation instead of silently dropping the tail of the
                // candidate space (exploration order is deterministic, so results stay
                // reproducible — but the caller should know the cap was hit).
                if (!nodeCapRecorded) {
                    nodeCapRecorded = true
                    rejected += "truncated_by_node_cap:$MAX_VISITED_NODES"
                }
                return
            }
            visited++

            if (depth == CastSlot.ordered.size) {
                val list = chosen.filterNotNull()
                val recipeIds = list.joinToString("|") { "${it.slot.name}:${it.id}" }
                val adapterKey = SinkFingerprint.sha256Hex(recipeIds).take(16)
                val hasPin = req.pinnedByUser.isNotEmpty()
                val allowNovelRetry = req.ignoreFailedAdaptersIfIrNovel && req.excludedIrHashes.isNotEmpty()
                if (!hasPin && !allowNovelRetry && chamber.isAdapterFailed(adapterKey)) {
                    rejected += "skipped_failed_adapter:$adapterKey"
                    return
                }
                val map = LinkedHashMap<CastSlot, CastRecipe>()
                val params = LinkedHashMap<String, String>()
                var orderSum = 0
                var latency: LatencyClass? = null
                var automation = AutomationTier.ZERO_TOUCH
                var hwDecoded = false
                for (r in list) {
                    map[r.slot] = r
                    params.putAll(r.params)
                    orderSum += r.orderHint
                    r.automationTier?.let { at ->
                        if (at.rank > automation.rank) automation = at
                    }
                    if (r.slot == CastSlot.PACK) {
                        hwDecoded = r.isHardwareDecoded
                    }
                    r.latencyClass?.let { lc ->
                        // R6: a serial 8-slot pipeline runs at its SLOWEST stage — take the
                        // worst (max-rank) latency, exactly like the automation aggregation
                        // takes the worst tier. The old min-rank aggregation let a single
                        // realtime recipe label an HLS-paced chain "Realtime HW" (no current
                        // bank pairing mixes classes, but one new recipe away from a lie).
                        if (latency == null || lc == LatencyClass.BLOCKED ||
                            (latency != LatencyClass.BLOCKED && lc.rank > latency!!.rank)
                        ) {
                            latency = lc
                        }
                    }
                }
                val latencyFinal = latency ?: LatencyClass.VIEWING_FLOOR
                val deliveryTier = classifyDeliveryTier(latencyFinal, automation, hwDecoded)
                // R8-L5: sightGatePassed was a constant-false parameter at this only call
                // site — the "VERIFIED" status branch was unreachable dead code. A fresh
                // compile can only ever say PROBED/COMPILED; VERIFIED materializes solely
                // via the seal path's toResolved rewrite.
                val scorecard = computeScorecard(list, latencyFinal)
                val candidate = CompiledCastAdapter(
                    adapterKey = adapterKey,
                    fingerprint = vec.fingerprint,
                    recipes = map,
                    compiledParams = params,
                    orderHintSum = orderSum,
                    deliveryTier = deliveryTier,
                    automationTier = automation,
                    isHardwareDecoded = hwDecoded,
                    latencyClass = latencyFinal,
                    scorecard = scorecard
                )
                if (!hasPin && req.excludedIrHashes.isNotEmpty()) {
                    val ir = CastPipelineIrCompiler.compileIr(candidate, vec, box, req.captureSource)
                    if (ir.irHash in req.excludedIrHashes) {
                        rejected += "skipped_tried_ir:${ir.irHash}"
                        return
                    }
                }
                results += candidate
                return
            }

            val slot = CastSlot.ordered[depth]
            val pinnedId = req.pinnedByUser[slot]
            val slotRecipes = CastRecipeRegistry.candidatesForSlot(slot, vec)
            val eligible = ArrayList<CastRecipe>(slotRecipes.size)

            for (cand in slotRecipes) {
                if (cand.id in req.extraBannedIds) continue
                if (pinnedId != null && cand.id != pinnedId) continue
                if (pinnedId == null && chamber.isQuarantined(slot, cand.id)) {
                    emitOnce(slot, "ELIMINATED", cand.id, "quarantined by Elimination Chamber")
                    continue
                }
                if (!cand.requires(vec, activeCaps)) continue
                val conflict = (0 until depth).any { i ->
                    val prev = chosen[i]
                    prev != null && (cand.id in prev.conflictsWith || prev.id in cand.conflictsWith)
                }
                if (conflict) continue

                if (cand.id == "TRUST_REFUSE_DRM_WALL") {
                    drmBlocked = true
                    rejected += "drm_wall_detected"
                    emitOnce(slot, "BLOCKED", cand.id, "Closed FairPlay / DRM wall")
                    continue
                }

                val kernelErr = runSilentBuildKernel(cand, vec)
                if (kernelErr != null) {
                    rejected += "kernel_${cand.probeKernel.name}:${cand.id}:$kernelErr"
                    emitOnce(slot, "ELIMINATED", cand.id, kernelErr)
                    continue
                }

                emitOnce(slot, "PASS", cand.id, cand.shortLabelTag)
                eligible += cand
            }

            val candidates = if (slot == CastSlot.LINK && pinnedId == null) {
                eligible.take(1)
            } else {
                eligible
            }

            if (candidates.isEmpty()) {
                if (depth <= 3) rejected += "no_candidate:${slot.shortTag}"
                return
            }

            for (cand in candidates) {
                chosen[depth] = cand
                dfs(depth + 1, activeCaps + cand.provides)
                chosen[depth] = null
                if (visited >= MAX_VISITED_NODES) {
                    // R6: this post-recursion abort was SILENT — when the cap's 4096th
                    // visited node is a leaf (the common case in wide trees), every
                    // ancestor returns here without dfs ever being *called* at
                    // visited == MAX, so the entry check above never fired and the
                    // truncation never surfaced. Record it on EVERY abort path so the
                    // "capped at 4096 nodes and reports truncation" contract holds.
                    if (!nodeCapRecorded) {
                        nodeCapRecorded = true
                        rejected += "truncated_by_node_cap:$MAX_VISITED_NODES"
                    }
                    return
                }
            }
        }

        dfs(0, emptySet())

        // R8-L2: the 64-candidate cap truncated SILENTLY — unlike the node cap, no reason
        // was recorded, so a kitchen-sink multi-protocol TV producing >maxCandidates
        // complete assignments never disclosed that the ranked tail was dropped.
        val sortedAll = results.sortedWith(
            compareBy<CompiledCastAdapter> { it.deliveryTier.rank }
                .thenByDescending { it.isHardwareDecoded }
                .thenByDescending { it.orderHintSum }
                .thenBy { it.automationTier.rank }
        )
        val candidateCapRecorded = sortedAll.size > req.maxCandidates
        val sorted = sortedAll.take(req.maxCandidates)

        // The node-cap truncation reason is appended once (flag-guarded) deep in the DFS;
        // on busy solves distinct().take(16) over insertion order could evict it, so pin
        // it first whenever it was recorded. R8-L2: the candidate-cap reason is pinned the
        // same way.
        val distinct = rejected.distinct()
        val pinnedCaps = mutableListOf<String>()
        if (nodeCapRecorded) pinnedCaps += "truncated_by_node_cap:$MAX_VISITED_NODES"
        if (candidateCapRecorded) pinnedCaps += "truncated_by_candidate_cap:${req.maxCandidates}"
        val surfacedReasons = (pinnedCaps +
            distinct.filterNot { it.startsWith("truncated_by_node_cap:") || it.startsWith("truncated_by_candidate_cap:") })
            .take(16)

        return CompileResult(
            candidates = sorted,
            rejectedReasons = surfacedReasons,
            blockedByDrmWall = drmBlocked && sorted.isEmpty(),
            elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
        )
    }

    /**
     * Silent build-time micro-kernels (`W0..W3`): validate measured host/wire facts
     * without sending intrusive TV pairing dialogs or stealing the screen.
     * Mostly declarative over slot tokens, [TalkProtocol], and [PackContainer]
     * (with one explicit check for `CTRL_CAST_WEB_RECEIVER`).
     * Returns `null` on pass, or an explicit elimination reason string on rejection.
     */
    internal fun runSilentBuildKernel(recipe: CastRecipe, vec: SinkVector): String? {
        return when (recipe.probeKernel) {
            CastProbeKernelId.NONE -> null
            CastProbeKernelId.W0_LINK_REACH -> when {
                vec.proxyIntercepted -> "VPN/Proxy intercepting local LAN route"
                vec.targetHost.isBlank() -> "Empty target IP"
                else -> null
            }
            CastProbeKernelId.W1_PROTOCOL_FEATURE -> when (recipe.slot) {
                CastSlot.TRUST -> when {
                    CastCapToken.AUTH_CAST_TLS in recipe.provides ->
                        if (!vec.hasGoogleCast) "Google Cast :8009 not open" else null
                    CastCapToken.AUTH_AIRPLAY_CLEAR in recipe.provides ->
                        if (!vec.hasAirPlayPorts) "AirPlay 7000+7100 clear stream not confirmed" else null
                    CastCapToken.AUTH_AIRPLAY_OPEN_CRYPTO in recipe.provides ->
                        if (!vec.hasDynamicAirPlayPort) "Dynamic open AirPlay port not confirmed" else null
                    CastCapToken.AUTH_TIZEN_REMOTE in recipe.provides ->
                        if (!vec.hasTizenRemote) "Tizen LAN remote (:8001/:8002) not detected" else null
                    CastCapToken.AUTH_WEBOS_SSAP in recipe.provides ->
                        if (!vec.hasWebOsSsap) "LG webOS SSAP (:3000/:3001) not detected" else null
                    CastCapToken.AUTH_VIDAA_OPEN_MQTT in recipe.provides ->
                        if (!vec.hasVidaaOpenMqtt) "VIDAA :36669 blocked (${vec.vidaaMqttState})" else null
                    CastCapToken.AUTH_OPEN in recipe.provides ->
                        if (vec.drmWallDetected) "Closed DRM wall blocks open LAN lane" else null
                    else -> null
                }
                CastSlot.TALK -> when (recipe.talkProtocol) {
                    TalkProtocol.GOOGLE_CAST_STREAMING ->
                        if (!vec.hasCastStreaming0F5096E8) "0F5096E8 unavailable on :8009" else null
                    TalkProtocol.GOOGLE_CAST_V2 -> when {
                        recipe.id == "CTRL_CAST_WEB_RECEIVER" ->
                            if (!vec.hasCastWebReceiverOption) "DashCast 84912283 unavailable and no custom Cast App ID configured" else null
                        recipe.params["castAppId"] == CastV2Protocol.APP_DEFAULT_MEDIA_RECEIVER ->
                            if (!vec.hasCastMediaCC1AD845) "CC1AD845 unavailable on :8009" else null
                        recipe.params["castAppId"] == CastV2Protocol.APP_DASHCAST ->
                            if (!vec.hasCastWebReceiverOption) "DashCast 84912283 not available" else null
                        else -> if (!vec.hasGoogleCast) "Google Cast :8009 not open" else null
                    }
                    TalkProtocol.AIRPLAY_CLASSIC ->
                        if (!vec.hasAirPlayPorts) "AirPlay 7000+7100 clear stream not confirmed" else null
                    TalkProtocol.AIRPLAY_DYNAMIC ->
                        if (!vec.hasDynamicAirPlayPort) "Dynamic open AirPlay port not confirmed" else null
                    TalkProtocol.TIZEN_BROWSER_MSE ->
                        if (!vec.hasTizenRemote) "Tizen LAN remote (:8001/:8002) not detected" else null
                    TalkProtocol.LG_WEBOS_SSAP ->
                        if (!vec.hasWebOsSsap) "LG webOS SSAP (:3000/:3001) not detected" else null
                    TalkProtocol.HISENSE_VIDAA_MQTT ->
                        if (!vec.hasVidaaOpenMqtt) "VIDAA :36669 blocked (${vec.vidaaMqttState})" else null
                    TalkProtocol.UPNP_AVTRANSPORT ->
                        if (!vec.hasDlnaPort) "UPnP AVTransport control endpoint not detected" else null
                    TalkProtocol.ROKU_ECP ->
                        if (vec.verifiedRokuChannelId.isBlank()) "No installed Roku media channel" else null
                    TalkProtocol.UNIVERSAL_BROWSER_QR ->
                        if (vec.drmWallDetected) "Closed DRM wall" else null
                    TalkProtocol.MIRACAST_OS_HANDOFF -> null
                    null -> "Missing TalkProtocol binding"
                }
                else -> null
            }
            CastProbeKernelId.W2_ENCODER_CAP -> {
                if (!vec.hasHwAvcEncoder) return "No hardware H.264 encoder available"
                val reqW = recipe.videoProfile?.width ?: recipe.params["width"]?.toIntOrNull() ?: 0
                val reqH = recipe.videoProfile?.height ?: recipe.params["height"]?.toIntOrNull() ?: 0
                if (reqW > 0 && reqH > 0 && (reqW > vec.encoderMaxWidth || reqH > vec.encoderMaxHeight)) {
                    "Encoder cap ${vec.encoderMaxWidth}x${vec.encoderMaxHeight} < ${reqW}x${reqH}"
                } else {
                    null
                }
            }
            CastProbeKernelId.W3_ENGINE_BIND -> when (recipe.packContainer) {
                null -> "Missing PackContainer binding"
                PackContainer.CAST_RTP_AES_CTR ->
                    if (!vec.hasCastStreaming0F5096E8) "Cast Streaming 0F5096E8 not available for RTP bind" else null
                PackContainer.AIRPLAY_128_AVCC ->
                    if (!vec.hasAirPlayPorts && !vec.hasDynamicAirPlayPort) "No open AirPlay port for AVCC bind" else null
                PackContainer.RTSP_RTP_H264 ->
                    if (!vec.dlnaAdvertisesRtsp) "Receiver GetProtocolInfo did not advertise rtsp" else null
                PackContainer.MPEG_TS_LIVE_ENDLESS ->
                    if (!vec.prefersEndlessLiveTs) "Legacy MicroStack or missing DLNA blocks endless TS" else null
                PackContainer.MPEG_TS_SIZED_1H ->
                    if (!vec.hasDlnaPort) "UPnP AVTransport required for sized 1h TS" else null
                PackContainer.FMP4_HTTP_LIVE ->
                    if (!vec.hasCastMediaCC1AD845 && !vec.dlnaAdvertisesMp4) "Receiver does not advertise video/mp4 pull" else null
                PackContainer.HLS_LIVE ->
                    if (!vec.hasCastMediaCC1AD845 && !vec.hasDlnaPort && vec.verifiedRokuChannelId.isBlank()) "No HLS pull surface available" else null
                PackContainer.DIRECT_FRAME_WS,
                PackContainer.FMP4_WS_MSE,
                PackContainer.MJPEG_LIVE ->
                    if (vec.drmWallDetected) "Closed DRM wall blocks browser pipeline" else null
                PackContainer.OS_MIRACAST_WFD -> null
            }
        }
    }

    internal fun classifyDeliveryTier(
        latency: LatencyClass,
        automation: AutomationTier,
        isHardwareDecoded: Boolean
    ): DeliveryTier = when (latency) {
        LatencyClass.BLOCKED -> DeliveryTier.T5_BLOCKED
        LatencyClass.REALTIME_MIRROR -> when {
            automation == AutomationTier.MANUAL_ACTION -> DeliveryTier.T3_MANUAL_REALTIME
            isHardwareDecoded -> DeliveryTier.T0_AUTO_HW_REALTIME
            else -> DeliveryTier.T1_AUTO_SW_REALTIME
        }
        LatencyClass.LOW_LATENCY -> when {
            automation == AutomationTier.MANUAL_ACTION -> DeliveryTier.T4_COMPAT_FLOOR
            else -> DeliveryTier.T2_AUTO_LOW_LATENCY
        }
        LatencyClass.VIEWING_FLOOR -> DeliveryTier.T4_COMPAT_FLOOR
    }

    private fun computeScorecard(
        recipes: List<CastRecipe>,
        latency: LatencyClass
    ): CapabilityScorecard {
        val total = recipes.size.coerceAtLeast(1)
        var verified = 0
        val entries = ArrayList<SubsystemScoreEntry>(recipes.size)
        for (r in recipes) {
            val slotVerified = r.probeKernel != CastProbeKernelId.NONE
            if (slotVerified) verified++
            entries += SubsystemScoreEntry(
                slot = r.slot,
                recipeId = r.id,
                recipeTitle = r.title,
                potentialPoints = 1,
                actualPoints = if (slotVerified) 1 else 0,
                status = if (r.probeKernel != CastProbeKernelId.NONE) "PROBED" else "COMPILED",
                detail = r.description
            )
        }
        val pct = ((verified * 100) / total).coerceIn(0, 100)
        return CapabilityScorecard(
            potentialTotal = total,
            actualTotal = verified,
            percentage = pct,
            sightGatePassed = false,
            latencyClass = latency,
            entries = entries
        )
    }
}
