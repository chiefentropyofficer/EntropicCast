package com.entropic.cast.conduit

import android.os.SystemClock

data class ConflictCheckResult(
    val valid: Boolean,
    val errors: List<String>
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
    val maxCandidates: Int = 24
)

data class CompileResult(
    val candidates: List<CompiledCastAdapter>,
    val rejectedReasons: List<String>,
    val blockedByDrmWall: Boolean,
    val elapsedMs: Long
)

/**
 * Deterministic 7-slot DFS backtracking compiler producing a ranked list of
 * viable, conflict-free candidate adapters plus Top-N distinct strategy selection.
 */
object CastCubeCompiler {
    private const val MAX_VISITED_NODES = 512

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
            chosen += r
            activeCaps += r.provides
        }
        return ConflictCheckResult(errors.isEmpty(), errors)
    }

    /**
     * Picks up to [maxCount] strongest genuinely distinct candidates:
     *  1. First takes the #1 ranked adapter from each distinct [CompiledCastAdapter.diversityGroupKey]
     *     (e.g. AirPlay Mirror, Endless Live TS, Fast HLS, Sized TS, Cushioned HLS).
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
        val t0 = SystemClock.elapsedRealtime()
        val vec = req.vector
        val chamber = req.chamber
        val box = req.glovebox ?: SinkGlovebox(vec.fingerprint)
        val rejected = ArrayList<String>()
        val results = ArrayList<CompiledCastAdapter>()
        val chosen = arrayOfNulls<CastRecipe>(CastSlot.ordered.size)
        var visited = 0
        var drmBlocked = vec.drmWallDetected

        fun dfs(depth: Int, activeCaps: Set<CastCapToken>) {
            if (results.size >= req.maxCandidates || visited >= MAX_VISITED_NODES) return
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
                var prioSum = 0
                var latency = LatencyClass.VIEWING_FLOOR
                for (r in list) {
                    map[r.slot] = r
                    params.putAll(r.params)
                    prioSum += r.priority
                    r.latencyClass?.let { lc ->
                        if (lc == LatencyClass.BLOCKED || (latency != LatencyClass.BLOCKED && lc.rank < latency.rank)) {
                            latency = lc
                        }
                    }
                }
                val scorecard = computeScorecard(list, latency, sightGatePassed = false)
                val candidate = CompiledCastAdapter(
                    adapterKey = adapterKey,
                    fingerprint = vec.fingerprint,
                    recipes = map,
                    compiledParams = params,
                    prioritySum = prioSum,
                    latencyClass = latency,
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
            val rawCandidates = CastRecipeRegistry.candidatesForSlot(slot, vec)
                .filter { it.id !in req.extraBannedIds }
                .filter { pinnedId == null || it.id == pinnedId }
                .filter { pinnedId != null || !chamber.isQuarantined(slot, it.id) }
                .filter { it.requires(vec, activeCaps) }
                .filter { cand ->
                    (0 until depth).all { i ->
                        val prev = chosen[i]
                        prev == null || (cand.id !in prev.conflictsWith && prev.id !in cand.conflictsWith)
                    }
                }

            val candidates = if (slot == CastSlot.LINK && pinnedId == null) {
                rawCandidates.take(1)
            } else {
                rawCandidates
            }

            if (candidates.isEmpty()) {
                if (depth <= 2) rejected += "no_candidate:${slot.shortTag}"
                return
            }

            for (cand in candidates) {
                if (cand.id == "TRUST_REFUSE_DRM_WALL") {
                    drmBlocked = true
                    rejected += "drm_wall_detected"
                    continue
                }
                chosen[depth] = cand
                dfs(depth + 1, activeCaps + cand.provides)
                chosen[depth] = null
                if (results.size >= req.maxCandidates || visited >= MAX_VISITED_NODES) return
            }
        }

        dfs(0, emptySet())

        val sorted = results.sortedWith(
            compareBy<CompiledCastAdapter> { it.latencyClass.rank }
                .thenByDescending { it.prioritySum }
                .thenByDescending { it.scorecard.percentage }
        )

        return CompileResult(
            candidates = sorted,
            rejectedReasons = rejected.distinct().take(12),
            blockedByDrmWall = drmBlocked && sorted.isEmpty(),
            elapsedMs = SystemClock.elapsedRealtime() - t0
        )
    }

    private fun computeScorecard(
        recipes: List<CastRecipe>,
        latency: LatencyClass,
        sightGatePassed: Boolean
    ): CapabilityScorecard {
        var potential = 0
        var actual = 0
        val entries = ArrayList<SubsystemScoreEntry>(recipes.size)
        for (r in recipes) {
            val pts = r.weightPoints.coerceAtLeast(1)
            val earned = (pts * r.realizationRatio.coerceIn(0.0, 1.0)).toInt()
            potential += pts
            actual += earned
            entries += SubsystemScoreEntry(
                slot = r.slot,
                recipeId = r.id,
                recipeTitle = r.title,
                potentialPoints = pts,
                actualPoints = earned,
                status = if (sightGatePassed) "VERIFIED" else "COMPILED",
                detail = r.description
            )
        }
        val pct = if (potential > 0) ((actual * 100) / potential).coerceIn(0, 100) else 0
        return CapabilityScorecard(
            potentialTotal = potential,
            actualTotal = actual,
            percentage = pct,
            sightGatePassed = sightGatePassed,
            latencyClass = latency,
            entries = entries
        )
    }
}
